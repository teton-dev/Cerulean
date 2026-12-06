// Small readers and writers for the game's layout files, shared by the runtime's layout patches (runtime/hle/catch_button.c,
// runtime/hle/caught_icon.c): a growing byte buffer, SARC archives, BFLYT sections and append-only FlatBuffers edits
// (the layout_setting / uikit_setting files).
#pragma once
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

typedef struct { uint8_t *p; size_t n, cap; } Buf;

static inline void put(Buf *b, const void *d, size_t n) {
    if (b->n + n > b->cap) {
        b->cap = (b->n + n) * 2 + 4096;
        b->p = realloc(b->p, b->cap);
    }
    if (d) memcpy(b->p + b->n, d, n);
    else memset(b->p + b->n, 0, n);
    b->n += n;
}
static inline void pad(Buf *b, size_t a, size_t mod) { while (b->n % a != mod) put(b, NULL, 1); }
static inline uint32_t rd32(const uint8_t *p) { uint32_t v; memcpy(&v, p, 4); return v; }
static inline uint16_t rd16(const uint8_t *p) { uint16_t v; memcpy(&v, p, 2); return v; }
static inline uint64_t rd64(const uint8_t *p) { uint64_t v; memcpy(&v, p, 8); return v; }
static inline void wr32(uint8_t *p, uint32_t v) { memcpy(p, &v, 4); }
static inline void wrf(uint8_t *p, float v) { memcpy(p, &v, 4); }
static inline float rdf(const uint8_t *p) { float v; memcpy(&v, p, 4); return v; }

// a new 64-bit hash for an added pane, button or animation: FNV-1a 64 of the old one as "%016x:<salt>" (the game only
// compares them)
static inline uint64_t lyt_derive(uint64_t h, const char *salt) {
    char s[64];
    snprintf(s, sizeof s, "%016llx:%s", (unsigned long long)h, salt);
    uint64_t r = 0xcbf29ce484222645ull;
    for (const char *c = s; *c; c++) r = (r ^ (uint8_t)*c) * 0x100000001b3ull;
    return r;
}

// ---------------------------------------------------------------- SARC
typedef struct { char name[128]; uint8_t *data; size_t size; bool own; } SFile;

static inline int sarc_read(const uint8_t *d, size_t n, SFile *out, int max, uint32_t *key) {
    if (n < 0x20 || memcmp(d, "SARC", 4)) return -1;
    uint32_t dataoff = rd32(d + 0xc);
    int cnt = rd16(d + 0x1a);
    *key = rd32(d + 0x1c);
    const uint8_t *names = d + 0x20 + 16 * cnt + 8;
    if (cnt > max) return -1;
    for (int i = 0; i < cnt; i++) {
        const uint8_t *e = d + 0x20 + 16 * i;
        uint32_t attr = rd32(e + 4), s = rd32(e + 8), t = rd32(e + 12);
        snprintf(out[i].name, sizeof out[i].name, "%s", (const char *)names + (attr & 0xffffff) * 4);
        out[i].data = (uint8_t *)d + dataoff + s, out[i].size = t - s, out[i].own = false;
    }
    return cnt;
}

static inline uint32_t sarc_hash(const char *s, uint32_t key) {
    uint32_t h = 0;
    for (; *s; s++) h = h * key + (uint8_t)*s;
    return h;
}

static inline int ent_cmp(const void *a, const void *b) {
    uint32_t x = ((const uint32_t *)a)[0], y = ((const uint32_t *)b)[0];
    return x < y ? -1 : x > y;
}

static inline void sarc_write(Buf *o, SFile *f, int n, uint32_t key) {
    Buf names = {0}, blob = {0};
    uint32_t (*ent)[4] = malloc(sizeof *ent * n);  // hash, name offset / 4, data start, end
    for (int i = 0; i < n; i++) {
        ent[i][0] = sarc_hash(f[i].name, key), ent[i][1] = (uint32_t)(names.n / 4);
        put(&names, f[i].name, strlen(f[i].name) + 1);
        pad(&names, 4, 0);
        size_t a = strstr(f[i].name, ".bntx") || strstr(f[i].name, ".bnsh") ? 0x1000 : 0x10;
        pad(&blob, a, 0);
        ent[i][2] = (uint32_t)blob.n;
        put(&blob, f[i].data, f[i].size);
        ent[i][3] = (uint32_t)blob.n;
    }
    qsort(ent, n, sizeof *ent, ent_cmp);
    size_t hdr = 0x14 + 0xc + 16 * (size_t)n + 8 + names.n, dataoff = (hdr + 0xfff) & ~(size_t)0xfff;
    uint8_t h[0x20] = "SARC";
    uint16_t v16[4] = {0x14, 0xfeff, 0, 0};
    memcpy(h + 4, v16, 4);
    wr32(h + 0xc, (uint32_t)dataoff);
    v16[0] = 0x100;
    memcpy(h + 0x10, v16, 4);
    memcpy(h + 0x14, "SFAT", 4);
    v16[0] = 0xc, v16[1] = (uint16_t)n;
    memcpy(h + 0x18, v16, 4);
    wr32(h + 0x1c, key);
    put(o, h, 0x20);
    for (int i = 0; i < n; i++) {
        uint32_t e[4] = {ent[i][0], 0x01000000u | ent[i][1], ent[i][2], ent[i][3]};
        put(o, e, 16);
    }
    uint8_t sfnt[8] = "SFNT";
    v16[0] = 8, v16[1] = 0;
    memcpy(sfnt + 4, v16, 4);
    put(o, sfnt, 8);
    put(o, names.p, names.n);
    put(o, NULL, dataoff - o->n);
    put(o, blob.p, blob.n);
    wr32(o->p + 8, (uint32_t)o->n);
    free(names.p), free(blob.p), free(ent);
}

// ---------------------------------------------------------------- BFLYT
typedef struct { const uint8_t *p; uint32_t size; } Sec;

static inline int lyt_sections(const uint8_t *d, size_t n, Sec *s, int max) {
    if (n < 0x14 || memcmp(d, "FLYT", 4)) return -1;
    uint16_t hsz = rd16(d + 6), cnt = rd16(d + 0x10);
    size_t o = hsz;
    if (cnt > max) return -1;
    for (int i = 0; i < cnt; i++) {
        if (o + 8 > n) return -1;
        s[i].p = d + o, s[i].size = rd32(d + o + 4);
        o += s[i].size;
    }
    return cnt;
}

static inline void lyt_join(Buf *o, const uint8_t *head, Sec *s, int n) {
    uint16_t hsz = rd16(head + 6);
    put(o, head, hsz);
    for (int i = 0; i < n; i++) put(o, s[i].p, s[i].size);
    wr32(o->p + 0xc, (uint32_t)o->n);
    uint16_t c = (uint16_t)n;
    memcpy(o->p + 0x10, &c, 2);
}

static inline bool is_pane(const Sec *s, const char *name) {
    static const char *const kinds[] = {"pan1", "prt1", "pic1", "bnd1"};
    for (int k = 0; k < 4; k++)
        if (!memcmp(s->p, kinds[k], 4)) return !strncmp((const char *)s->p + 0xc, name, 0x18);
    return false;
}


// ---------------------------------------------------------------- FlatBuffers (append only)
typedef struct { Buf b; } FB;
enum { RAW, STR, STRS };
typedef struct { int field; int kind; uint8_t raw[8]; int width; char *str; char **strs; int nstrs; } FVal;
typedef struct { uint32_t like; FVal v[16]; int n; } FTable;

static inline uint32_t fb_u32(FB *f, size_t o) { return rd32(f->b.p + o); }
static inline size_t fb_ref(FB *f, size_t a) { return a + fb_u32(f, a); }
static inline size_t fb_vt(FB *f, size_t t) { int32_t s; memcpy(&s, f->b.p + t, 4); return (size_t)((int64_t)t - s); }
static inline int fb_fields(FB *f, size_t t, size_t *at, int max) {  // at[i] = address of field i, 0 if absent
    size_t vt = fb_vt(f, t);
    int n = (rd16(f->b.p + vt) - 4) / 2;
    for (int i = 0; i < max; i++) at[i] = i < n && rd16(f->b.p + vt + 4 + 2 * i) ? t + rd16(f->b.p + vt + 4 + 2 * i) : 0;
    return n;
}
static inline int fb_vec(FB *f, size_t a, size_t *out, int max) {
    size_t t = fb_ref(f, a);
    int n = (int)fb_u32(f, t);
    for (int i = 0; i < n && i < max; i++) out[i] = t + 4 + 4 * i + fb_u32(f, t + 4 + 4 * i);
    return n;
}
static inline char *fb_string(FB *f, size_t a) {
    size_t t = fb_ref(f, a);
    uint32_t n = fb_u32(f, t);
    char *s = malloc(n + 1);
    memcpy(s, f->b.p + t + 4, n);
    s[n] = 0;
    return s;
}

// table t's values: kinds[field] STR / STRS, others raw (the bytes up to the next field, 8 / 4 / less)
static inline void fb_read(FB *f, size_t t, const int *kinds, FTable *out) {
    size_t at[16];
    fb_fields(f, t, at, 16);
    size_t size = rd16(f->b.p + fb_vt(f, t) + 2);
    out->like = (uint32_t)t, out->n = 0;
    for (int i = 0; i < 16; i++) {
        if (!at[i]) continue;
        FVal *v = &out->v[out->n++];
        memset(v, 0, sizeof *v);
        v->field = i, v->kind = kinds ? kinds[i] : RAW;
        if (v->kind == STR) v->str = fb_string(f, at[i]);
        else if (v->kind == STRS) {
            size_t e[16];
            v->nstrs = fb_vec(f, at[i], e, 16);
            v->strs = malloc(sizeof *v->strs * (v->nstrs ? v->nstrs : 1));
            for (int k = 0; k < v->nstrs; k++) {
                uint32_t n = fb_u32(f, e[k]);
                v->strs[k] = malloc(n + 1);
                memcpy(v->strs[k], f->b.p + e[k] + 4, n);
                v->strs[k][n] = 0;
            }
        } else {
            size_t end = t + size;
            for (int j = 0; j < 16; j++) if (at[j] > at[i] && at[j] < end) end = at[j];
            v->width = end - at[i] >= 8 ? 8 : end - at[i] >= 4 ? 4 : (int)(end - at[i]);
            memcpy(v->raw, f->b.p + at[i], v->width);
        }
    }
}
static inline void fb_free(FTable *t) {
    for (int i = 0; i < t->n; i++) {
        free(t->v[i].str);
        for (int k = 0; k < t->v[i].nstrs; k++) free(t->v[i].strs[k]);
        free(t->v[i].strs);
    }
}
static inline FVal *fb_val(FTable *t, int field) {
    for (int i = 0; i < t->n; i++) if (t->v[i].field == field) return &t->v[i];
    return NULL;
}

static inline void fb_set_off(FB *f, size_t slot, size_t target) { wr32(f->b.p + slot, (uint32_t)(target - slot)); }
static inline size_t fb_put_string(FB *f, const char *s) {
    pad(&f->b, 4, 0);
    size_t at = f->b.n;
    uint32_t n = (uint32_t)strlen(s);
    put(&f->b, &n, 4);
    put(&f->b, s, n + 1);
    return at;
}
static inline size_t fb_put_vector(FB *f, int n) {
    pad(&f->b, 4, 0);
    size_t at = f->b.n;
    uint32_t c = (uint32_t)n;
    put(&f->b, &c, 4);
    put(&f->b, NULL, 4 * (size_t)n);
    return at;
}
static inline size_t fb_put_table(FB *f, FTable *t) {
    size_t vt = fb_vt(f, t->like), size = rd16(f->b.p + vt + 2);
    pad(&f->b, 8, t->like % 8);
    size_t at = f->b.n;
    put(&f->b, NULL, size);
    int32_t so = (int32_t)((int64_t)at - (int64_t)vt);
    memcpy(f->b.p + at, &so, 4);
    size_t fa[16];
    fb_fields(f, at, fa, 16);
    for (int i = 0; i < t->n; i++)
        if (t->v[i].kind == RAW && fa[t->v[i].field]) memcpy(f->b.p + fa[t->v[i].field], t->v[i].raw, t->v[i].width);
    for (int i = 0; i < t->n; i++) {
        FVal *v = &t->v[i];
        if (v->kind == STR) {
            size_t s = fb_put_string(f, v->str);
            fb_set_off(f, fa[v->field], s);
        } else if (v->kind == STRS) {
            size_t vec = fb_put_vector(f, v->nstrs);
            for (int k = 0; k < v->nstrs; k++) {
                size_t s = fb_put_string(f, v->strs[k]);
                fb_set_off(f, vec + 4 + 4 * k, s);
            }
            fb_set_off(f, fa[v->field], vec);
        }
    }
    return at;
}
static inline void fb_regrow(FB *f, size_t slot, FTable *t, int n) {
    size_t vec = fb_put_vector(f, n);
    for (int i = 0; i < n; i++) {
        size_t at = fb_put_table(f, &t[i]);
        fb_set_off(f, vec + 4 + 4 * i, at);
    }
    fb_set_off(f, slot, vec);
}

static inline void raw64(FVal *v, uint64_t x) { memcpy(v->raw, &x, 8), v->width = 8; }
static inline uint64_t get64(FVal *v) { uint64_t x = 0; memcpy(&x, v->raw, v->width < 8 ? v->width : 8); return x; }
static inline void set_strs(FVal *v, const char *s) {
    for (int k = 0; k < v->nstrs; k++) free(v->strs[k]);
    free(v->strs);
    v->strs = malloc(sizeof *v->strs), v->strs[0] = strdup(s), v->nstrs = 1;
}
static inline FTable clone(FTable *t) {  // (deep: the strings are its own)
    FTable c = *t;
    for (int i = 0; i < c.n; i++) {
        if (c.v[i].str) c.v[i].str = strdup(c.v[i].str);
        if (c.v[i].strs) {
            char **s = malloc(sizeof *s * (c.v[i].nstrs ? c.v[i].nstrs : 1));
            for (int k = 0; k < c.v[i].nstrs; k++) s[k] = strdup(c.v[i].strs[k]);
            c.v[i].strs = s;
        }
    }
    return c;
}
