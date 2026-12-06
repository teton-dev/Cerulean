// The battle menu with a fifth button, CATCH (wild battles: runtime/hle/wildbattle.c, docs/MODO-BATALHA.md stage 6),
// made at run time from the player's own game files - tools/catch_button.py is the same in Python (the reference, and
// what the art was checked with). runtime/services/fs.c serves the results while one of our wild battles runs and the
// game's own files otherwise (trainer and two-player battles keep their four buttons).
//
// - bin/app/battle/bin/battle_command_00{,_eng,...}.arc (SARC): the BACK button's textures (its pattern frame 4: only
//   two-player battles show it) redrawn as CATCH, same size and format (timg/__Combined.bntx, Tegra block linear, BC3 /
//   BC4 / BC5); blyt/battle_command_button_catch.bflyt, a copy of the button's part layout showing those textures in red
//   (no pattern animation needed); in blyt/battle_command_00.bflyt N_command_04 / L_command_04 at RUN's place and the
//   four buttons one step (136) to the left (the game lays them out again from B_bounding_00: five end where four did);
// - layout_setting_battle_command_00.bin: the new panes and L_command_04's animations (L_command_03's but the pattern);
// - uikit_setting_battle_command_00.bin: a fifth button (RUN's, its hashes mapped) and its cell in the navigation grid
//   (column 3, before RUN, which moves to column 4; the grid 5 columns wide). The buttons are laid out in the list's
//   order, the last at the right edge: FIGHT, POKeMON, BAG, CATCH, RUN (seen on the RP6, 2026-11-17).
// FlatBuffers are only appended to: new tables and vectors at the end, fields pointed at them (offsets point forward,
// so a vector that grows is copied whole). New hashes: FNV-1a 64 of the old one as "%016x:catch" (the game only compares).
#include <math.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "../hle.h"
#include "../../third_party/stb/stb_dxt.h"
#include "../../third_party/stb/stb_image.h"
#include "catch_button_art.h"
#include "lytfile.h"

static uint64_t derive(uint64_t h) { return lyt_derive(h, "catch"); }

// ---------------------------------------------------------------- textures
static size_t gob(size_t x, size_t y, size_t wg, size_t bh) {
    size_t off = (y / (8 * bh)) * 512 * bh * wg + (x / 64) * 512 * bh + ((y % (8 * bh)) / 8) * 512;
    size_t xi = x % 64, yi = y % 8;
    return off + (xi / 32) * 256 + (yi / 2) * 64 + ((xi % 32) / 16) * 32 + (yi % 2) * 16 + (xi % 16);
}

// BC1 with the transparent pixels (alpha < 128) as its 1-bit alpha (3 colours + transparent black, colour0 <= colour1):
// stb_dxt makes 4-colour blocks only; the PT-BR mod's label text_01 is BC1 with its background transparent
static void bc1_block(uint8_t *dst, const uint8_t *rgba) {
    bool holes = false;
    for (int i = 0; i < 16; i++) holes |= rgba[4 * i + 3] < 128;
    if (!holes) { stb_compress_dxt_block(dst, rgba, 0, STB_DXT_HIGHQUAL); return; }
    int lo = 255 * 3, hi = 0, ilo = -1, ihi = -1;  // (endpoints: the darkest and brightest opaque pixels)
    for (int i = 0; i < 16; i++) {
        if (rgba[4 * i + 3] < 128) continue;
        int l = rgba[4 * i] + rgba[4 * i + 1] + rgba[4 * i + 2];
        if (l < lo) lo = l, ilo = i;
        if (l >= hi) hi = l, ihi = i;
    }
    uint16_t c[2] = {0, 0};
    float pal[3][3] = {{0}};
    for (int e = 0; e < 2 && ilo >= 0; e++) {
        const uint8_t *px = rgba + 4 * (e ? ihi : ilo);
        c[e] = (uint16_t)(((px[0] >> 3) << 11) | ((px[1] >> 2) << 5) | (px[2] >> 3));
        pal[e][0] = (c[e] >> 11) * 255.0f / 31, pal[e][1] = ((c[e] >> 5) & 63) * 255.0f / 63, pal[e][2] = (c[e] & 31) * 255.0f / 31;
    }
    for (int k = 0; k < 3; k++) pal[2][k] = (pal[0][k] + pal[1][k]) / 2;
    uint32_t bits = 0;
    for (int i = 0; i < 16; i++) {
        int best = 3;
        if (rgba[4 * i + 3] >= 128) {
            float bd = 1e9f;
            for (int j = 0; j < 3; j++) {
                float d = 0;
                for (int k = 0; k < 3; k++) d += (pal[j][k] - rgba[4 * i + k]) * (pal[j][k] - rgba[4 * i + k]);
                if (d < bd) bd = d, best = j;
            }
        }
        bits |= (uint32_t)best << (2 * i);
    }
    memcpy(dst, &c[0], 2), memcpy(dst + 2, &c[1], 2), memcpy(dst + 4, &bits, 4);  // (c0 <= c1: the darkest first)
}

// a texture of the BNTX at d replaced by an image (w x h RGBA), same size, in the texture's format: BC1 / BC3 (RGB(A)),
// BC4 (R), BC5 (R, G) - the game's are BC3 / BC4 / BC5; a mod may have made them again in others (the PT-BR
// translation: the labels in BC3 with the alpha the shadow's, and BC1)
static bool bntx_replace(uint8_t *d, size_t n, const char *name, const uint8_t *rgba, int w, int h) {
    if (n < 0x40 || memcmp(d, "BNTX", 4)) return false;
    uint32_t count = rd32(d + 0x24);
    uint64_t info = rd64(d + 0x28);
    for (uint32_t i = 0; i < count; i++) {
        uint64_t p = rd64(d + info + 8 * i);
        uint64_t name_off = rd64(d + p + 0x60);
        uint16_t nl = rd16(d + name_off);
        size_t len = strlen(name);
        if (nl < len || memcmp(d + name_off + 2, name, len) || (nl > len && d[name_off + 2 + len] != '^' && d[name_off + 2 + len] != '+'))
            continue;
        uint32_t fmt = rd32(d + p + 0x1c) >> 8, tw = rd32(d + p + 0x24), th = rd32(d + p + 0x28), blh = rd32(d + p + 0x34);
        uint32_t size = rd32(d + p + 0x50);
        uint64_t data = rd64(d + rd64(d + p + 0x70));
        if ((int)tw != w || (int)th != h || data + size > n || (fmt != 0x1a && (fmt < 0x1c || fmt > 0x1e))) return false;
        size_t bpe = fmt == 0x1a || fmt == 0x1d ? 8 : 16;
        uint32_t mips = rd16(d + p + 0x16);
        uint64_t ptrs = rd64(d + p + 0x70);
        memset(d + data, 0, size);
        // every mip level (a mod's labels have 8: drawn small, the game reads the lower ones), each a box filter of the
        // one above, its own block height (Tegra: halved while the level's height in blocks fits in half of it)
        uint8_t *img = malloc((size_t)w * h * 4);
        memcpy(img, rgba, (size_t)w * h * 4);
        int mw = w, mh = h;
        for (uint32_t m = 0; m < (mips ? mips : 1); m++) {
            if (m) {
                int nw = mw > 1 ? mw / 2 : 1, nh = mh > 1 ? mh / 2 : 1;
                uint8_t *half = malloc((size_t)nw * nh * 4);
                for (int y = 0; y < nh; y++)
                    for (int x = 0; x < nw; x++)
                        for (int k = 0; k < 4; k++) {
                            int x1 = x * 2 + 1 < mw ? x * 2 + 1 : x * 2, y1 = y * 2 + 1 < mh ? y * 2 + 1 : y * 2;
                            unsigned v = img[((y * 2) * mw + x * 2) * 4 + k] + img[((y * 2) * mw + x1) * 4 + k] +
                                         img[(y1 * mw + x * 2) * 4 + k] + img[(y1 * mw + x1) * 4 + k];
                            half[(y * nw + x) * 4 + k] = (uint8_t)((v + 2) / 4);
                        }
                free(img);
                img = half, mw = nw, mh = nh;
            }
            uint64_t at = m ? rd64(d + ptrs + 8 * m) : data, end = m + 1 < mips ? rd64(d + ptrs + 8 * (m + 1)) : data + size;
            if (at < data || end > data + size || at >= end) break;
            size_t bw = (mw + 3) / 4, bhh = (mh + 3) / 4;
            uint8_t *lin = malloc(bw * bhh * bpe);
            for (size_t by = 0; by < bhh; by++)
                for (size_t bx = 0; bx < bw; bx++) {
                    uint8_t blk[64], r[16], rg[32];
                    for (int y = 0; y < 4; y++)
                        for (int x = 0; x < 4; x++) {
                            size_t sx = bx * 4 + x < (size_t)mw ? bx * 4 + x : (size_t)mw - 1, sy = by * 4 + y < (size_t)mh ? by * 4 + y : (size_t)mh - 1;
                            const uint8_t *px = img + (sy * mw + sx) * 4;
                            memcpy(blk + (y * 4 + x) * 4, px, 4);
                            r[y * 4 + x] = px[0], rg[(y * 4 + x) * 2] = px[0], rg[(y * 4 + x) * 2 + 1] = px[1];
                        }
                    uint8_t *dst = lin + (by * bw + bx) * bpe;
                    if (fmt == 0x1d) stb_compress_bc4_block(dst, r);
                    else if (fmt == 0x1e) stb_compress_bc5_block(dst, rg);
                    else if (fmt == 0x1a) bc1_block(dst, blk);
                    else stb_compress_dxt_block(dst, blk, 1, STB_DXT_HIGHQUAL);
                }
            size_t wg = (bw * bpe + 63) / 64, bh = (size_t)1 << blh;
            while (bh > 1 && bhh <= bh * 8 / 2) bh /= 2;
            for (size_t y = 0; y < bhh; y++)
                for (size_t x = 0; x < bw * bpe; x++) {
                    size_t o = gob(x, y, wg, bh);
                    if (at + o < end) d[at + o] = lin[y * bw * bpe + x];
                }
            free(lin);
        }
        free(img);
        return true;
    }
    return false;
}

static uint8_t *art(const char *name, int *w, int *h, int want) {
    for (size_t i = 0; i < sizeof k_catch_art / sizeof *k_catch_art; i++)
        if (!strcmp(k_catch_art[i].name, name)) {
            int c;
            return stbi_load_from_memory(k_catch_art[i].png, (int)k_catch_art[i].size, w, h, &c, want);
        }
    return NULL;
}

// a grey image (w x h) as RGBA: v, v, v and v (the text's alpha: a mod's BC1 / BC3 keep it there) - or, for the label's
// shadow (text_00), 255 - v (the PT-BR mod's BC3 has it so); the game's own BC4 / BC5 take only the grey
static uint8_t *grey_rgba(const uint8_t *g, int w, int h, bool shadow) {
    uint8_t *o = malloc((size_t)w * h * 4);
    for (int i = 0; i < w * h; i++) o[4 * i] = o[4 * i + 1] = o[4 * i + 2] = g[i], o[4 * i + 3] = shadow ? 255 - g[i] : g[i];
    return o;
}

static bool redraw(uint8_t *bntx, size_t n, const char *lang) {
    static const struct { const char *art, *texture; int kind; } parts[] = {  // kind: 0 RGBA, 1 grey, 2 the shadow
        {"off", "battle_command_back_off_00", 0},
        {"icon", "battle_button_command_icon_08", 1},
        {"text_00_%s", "grpfont_battle_backButton_text_00", 2},
        {"text_01_%s", "grpfont_battle_backButton_text_01", 1},
    };
    for (size_t i = 0; i < sizeof parts / sizeof *parts; i++) {
        char nm[32];
        snprintf(nm, sizeof nm, parts[i].art, lang);
        int w, h;
        uint8_t *img = art(nm, &w, &h, parts[i].kind ? 1 : 4);
        if (!img) return false;
        uint8_t *rgba = parts[i].kind ? grey_rgba(img, w, h, parts[i].kind == 2) : img;
        bool ok = bntx_replace(bntx, n, parts[i].texture, rgba, w, h);
        if (rgba != img) free(rgba);
        free(img);
        if (!ok) return false;
    }
    return true;
}

static bool part_layout(const uint8_t *d, size_t n, Buf *o) {
    Sec s[96];
    int cnt = lyt_sections(d, n, s, 96);
    if (cnt < 0) return false;
    static const char *const swap[][2] = {
        {"battle_command_battle_off_00", "battle_command_back_off_00"},
        {"battle_button_command_icon_00", "battle_button_command_icon_08"},
        {"grpfont_battle_battleButton_text_00", "grpfont_battle_backButton_text_00"},
        {"grpfont_battle_battleButton_text_01", "grpfont_battle_backButton_text_01"},
    };
    static const struct { const char *mat; int black[4], white[4]; } colours[] = {  // (-1: as it is; FIGHT's are pink)
    // (the label's black keeps alpha 0, as the game's: a mod's BC1 / BC3 labels have alpha, and their background takes it)
        {"N_glare_00", {-1}, {255, 64, 64, 255}},       {"P_buttonBG_00", {-1}, {232, 24, 40, 255}},
        {"P_buttonBG_01", {-1}, {255, 255, 255, 255}},  {"P_buttonBG_02", {-1}, {255, 112, 112, 255}},
        {"P_buttonBG_03", {-1}, {200, 0, 24, 255}},     {"P_grptext_00", {150, 0, 16, 0}, {-1}},
    };
    Buf txl = {0}, mat = {0};
    for (int i = 0; i < cnt; i++) {
        if (!memcmp(s[i].p, "txl1", 4)) {
            uint16_t k = rd16(s[i].p + 8);
            Buf body = {0};
            uint8_t head[12] = "txl1";
            memcpy(head + 8, &k, 2);
            put(&txl, head, 12);
            put(&txl, NULL, 4 * (size_t)k);
            for (int j = 0; j < k; j++) {
                const char *nm = (const char *)s[i].p + 0xc + rd32(s[i].p + 0xc + 4 * j);
                char out[96];
                snprintf(out, sizeof out, "%s", nm);
                for (size_t q = 0; q < sizeof swap / sizeof *swap; q++) {
                    size_t l = strlen(swap[q][0]);
                    if (!strncmp(nm, swap[q][0], l) && (nm[l] == '^' || !nm[l])) snprintf(out, sizeof out, "%s%s", swap[q][1], nm + l);
                }
                wr32(txl.p + 0xc + 4 * j, (uint32_t)(4 * k + body.n));
                put(&body, out, strlen(out) + 1);
            }
            put(&txl, body.p, body.n);
            pad(&txl, 4, 0);
            wr32(txl.p + 4, (uint32_t)txl.n);
            free(body.p);
            s[i].p = txl.p, s[i].size = (uint32_t)txl.n;
        } else if (!memcmp(s[i].p, "mat1", 4)) {
            put(&mat, s[i].p, s[i].size);
            for (size_t q = 0; q < sizeof colours / sizeof *colours; q++) {
                size_t l = strlen(colours[q].mat) + 1;
                uint8_t *at = NULL;
                for (size_t o2 = 0; o2 + l <= mat.n && !at; o2++)
                    if (!memcmp(mat.p + o2, colours[q].mat, l)) at = mat.p + o2;
                if (!at) { free(txl.p), free(mat.p); return false; }
                for (int c = 0; c < 4; c++) {
                    if (colours[q].black[0] >= 0) at[0x24 + c] = (uint8_t)colours[q].black[c];
                    if (colours[q].white[0] >= 0) at[0x28 + c] = (uint8_t)colours[q].white[c];
                }
            }
            s[i].p = mat.p, s[i].size = (uint32_t)mat.n;
        }
    }
    lyt_join(o, d, s, cnt);
    free(txl.p), free(mat.p);
    return true;
}

// the menu's layout: N_command_04 / L_command_04 after N_command_03, the buttons and their area one step left
static bool menu_layout(const uint8_t *d, size_t n, Buf *o) {
    Sec s[128];
    int cnt = lyt_sections(d, n, s, 124);
    if (cnt < 0) return false;
    int i3 = -1, ib = -1, ic[4] = {-1, -1, -1, -1};
    for (int i = 0; i < cnt; i++) {
        char nm[16];
        for (int k = 0; k < 4; k++) {
            snprintf(nm, sizeof nm, "N_command_%02d", k);
            if (is_pane(&s[i], nm)) ic[k] = i;
        }
        if (is_pane(&s[i], "B_bounding_00") && !memcmp(s[i].p, "bnd1", 4)) ib = i;
    }
    i3 = ic[3];
    if (i3 < 0 || ib < 0 || ic[0] < 0 || i3 + 4 > cnt || memcmp(s[i3 + 1].p, "pas1", 4) || memcmp(s[i3 + 2].p, "prt1", 4) ||
        memcmp(s[i3 + 3].p, "pae1", 4) || s[i3 + 2].size < 0x7c || strcmp((const char *)s[i3 + 2].p + 0x60, "battle_command_button_00"))
        return false;
    const float step = 136.0f;
    uint8_t *mod[4];  // the four N_command
    for (int k = 0; k < 4; k++) {
        mod[k] = malloc(s[ic[k]].size);
        memcpy(mod[k], s[ic[k]].p, s[ic[k]].size);
    }
    uint8_t *n4 = malloc(s[i3].size), *l4 = malloc(s[i3 + 2].size);
    memcpy(n4, s[i3].p, s[i3].size);  // (at N_command_03's place: RUN's)
    memcpy(l4, s[i3 + 2].p, s[i3 + 2].size);
    memset(n4 + 0xc, 0, 0x18), memcpy(n4 + 0xc, "N_command_04", 12);
    memset(l4 + 0xc, 0, 0x18), memcpy(l4 + 0xc, "L_command_04", 12);
    memset(l4 + 0x60, 0, 0x1c), memcpy(l4 + 0x60, "battle_command_button_catch", 27);
    for (int k = 0; k < 4; k++) {
        wrf(mod[k] + 0x2c, rdf(mod[k] + 0x2c) - step);
        s[ic[k]].p = mod[k];
    }
    // (the game lays the buttons out from B_bounding_00's right edge - RUN at the edge - 66, the others every 136 - and
    // with five it starts one step further left by itself: the area stays, so CATCH ends where RUN did)
    memmove(s + i3 + 8, s + i3 + 4, sizeof *s * (cnt - i3 - 4));
    s[i3 + 4] = (Sec){n4, s[i3].size};
    s[i3 + 5] = s[i3 + 1];
    s[i3 + 6] = (Sec){l4, s[i3 + 2].size};
    s[i3 + 7] = s[i3 + 3];
    lyt_join(o, d, s, cnt + 4);
    for (int k = 0; k < 4; k++) free(mod[k]);
    free(n4), free(l4);
    return true;
}

static bool layout_setting(const uint8_t *d, size_t n, Buf *o) {
    FB f = {{0}};
    put(&f.b, d, n);
    size_t root = fb_u32(&f, 0), at[8];
    fb_fields(&f, root, at, 8);
    if (!at[2] || !at[3]) return free(f.b.p), false;
    static const int ak[16] = {[1] = STRS, [2] = STR}, pk[16] = {[1] = STR, [2] = STRS};
    size_t e[256];
    int na = fb_vec(&f, at[2], e, 256), extra = 0;
    FTable *anims = calloc(na + 16, sizeof *anims);
    for (int i = 0; i < na && na <= 240; i++) fb_read(&f, e[i], ak, &anims[i]);
    for (int i = 0; i < na; i++) {
        FVal *p = fb_val(&anims[i], 1), *file = fb_val(&anims[i], 2), *h = fb_val(&anims[i], 3);
        if (!p || !file || !h || p->nstrs != 1 || strcmp(p->strs[0], "L_command_03") || strstr(file->str, "patern")) continue;
        FTable c = clone(&anims[i]);
        set_strs(fb_val(&c, 1), "L_command_04");
        raw64(fb_val(&c, 3), derive(get64(h)));
        anims[na + extra++] = c;
    }
    int np = fb_vec(&f, at[3], e, 256), extra_p = 0;
    FTable *panes = calloc(np + 32, sizeof *panes);
    for (int i = 0; i < np && np <= 240; i++) fb_read(&f, e[i], pk, &panes[i]);
    for (int i = 0; i < np; i++) {
        FVal *name = fb_val(&panes[i], 1), *path = fb_val(&panes[i], 2), *h = fb_val(&panes[i], 3);
        if (!name || !h) continue;
        bool own = !strcmp(name->str, "N_command_03") || !strcmp(name->str, "L_command_03");
        bool inside = path && path->nstrs == 1 && !strcmp(path->strs[0], "L_command_03");
        if (!own && !inside) continue;
        FTable c = clone(&panes[i]);
        if (own) {
            FVal *nm = fb_val(&c, 1);
            nm->str[strlen(nm->str) - 1] = '4';
        } else set_strs(fb_val(&c, 2), "L_command_04");
        raw64(fb_val(&c, 3), derive(get64(h)));
        panes[np + extra_p++] = c;
    }
    bool ok = extra == 6 && extra_p == 20 && na <= 240 && np <= 240;
    if (ok) {
        fb_regrow(&f, at[2], anims, na + extra);
        fb_regrow(&f, at[3], panes, np + extra_p);
        put(o, f.b.p, f.b.n);
    }
    for (int i = 0; i < na + extra; i++) fb_free(&anims[i]);
    for (int i = 0; i < np + extra_p; i++) fb_free(&panes[i]);
    free(anims), free(panes), free(f.b.p);
    return ok;
}

uint64_t g_catch_button_hash;  // (the fifth button's, for runtime/hle/wildbattle.c to find it)
static bool g_archive_failed;  // an archive couldn't be made: the settings (which name the new panes) stay the game's
bool catch_button_failed(void) { return g_archive_failed; }  // (runtime/services/fs.c then serves none of them)
void catch_button_begin(void) { g_archive_failed = false; }  // (each RomFS index: a new boot, maybe other mods)

static bool uikit_setting(const uint8_t *d, size_t n, Buf *o) {
    FB f = {{0}};
    put(&f.b, d, n);
    size_t root = fb_u32(&f, 0), at[16];
    fb_fields(&f, root, at, 16);
    if (!at[8] || !at[9]) return free(f.b.p), false;
    size_t e[16], nav[2], navf[8], cells[16];
    FTable buttons[6], cell[6];
    int nb = fb_vec(&f, at[8], e, 16);
    if (nb != 4 || fb_vec(&f, at[9], nav, 2) < 1) return free(f.b.p), false;
    for (int i = 0; i < 4; i++) fb_read(&f, e[i], NULL, &buttons[i]);
    fb_fields(&f, nav[0], navf, 8);
    int nc = navf[4] && navf[1] ? fb_vec(&f, navf[4], cells, 16) : 0;
    if (nc != 4 || fb_u32(&f, navf[1]) != 4) return free(f.b.p), false;
    for (int i = 0; i < 4; i++) fb_read(&f, cells[i], NULL, &cell[i]);
    buttons[4] = buttons[3];  // CATCH: RUN's with every hash mapped
    for (int i = 0; i < buttons[4].n; i++) raw64(&buttons[4].v[i], derive(get64(&buttons[4].v[i])));
    cell[4] = cell[3];
    FVal *c0 = fb_val(&cell[4], 0), *c1 = fb_val(&cell[4], 1);
    if (!c0 || !c1 || get64(c0) != get64(fb_val(&buttons[3], 0))) return free(f.b.p), false;
    raw64(c0, get64(fb_val(&buttons[4], 0)));
    g_catch_button_hash = get64(fb_val(&buttons[4], 0));
    // (CATCH before RUN - FIGHT, POKéMON, BAG, CATCH, RUN: the game lays the buttons out in this list's order, the
    // last one at the right edge, and the grid's columns follow)
    FVal *r1 = fb_val(&cell[3], 1);
    if (!r1) return free(f.b.p), false;
    uint32_t col = 3, run_col = 4;
    memcpy(c1->raw, &col, 4);
    memcpy(r1->raw, &run_col, 4);
    FTable run = buttons[3], run_cell = cell[3];
    buttons[3] = buttons[4], buttons[4] = run;
    cell[3] = cell[4], cell[4] = run_cell;
    wr32(f.b.p + navf[1], 5);  // (the grid's columns)
    fb_regrow(&f, at[8], buttons, 5);
    fb_regrow(&f, navf[4], cell, 5);
    put(o, f.b.p, f.b.n);
    free(f.b.p);
    return true;
}

// ---------------------------------------------------------------- the archives
// a mod's folder that translates the game into Portuguese (its labels: LUTAR, MOCHILA, CORRER...): CAPTURAR, the Spanish
// archive's word too
static bool portuguese_mod(const char *host) {
    char l[1200];
    size_t i = 0;
    for (; host && host[i] && i + 1 < sizeof l; i++) l[i] = (char)(host[i] >= 'A' && host[i] <= 'Z' ? host[i] + 32 : host[i]);
    l[i] = 0;
    return strstr(l, "pt-br") || strstr(l, "ptbr") || strstr(l, "pt_br") || strstr(l, "traduc") || strstr(l, "portug");
}

static bool archive(const char *path, const char *mod, const uint8_t *d, size_t n, Buf *o) {
    static const struct { const char *suffix, *lang; } langs[] = {
        {"_eng", "eng"}, {"_fre", "fre"}, {"_ger", "ger"}, {"_ita", "ita"}, {"_spa", "spa"},
        {"_kor", "kor"}, {"_sch", "sch"}, {"_tch", "tch"},
    };
    const char *lang = "jpn";
    for (size_t i = 0; i < sizeof langs / sizeof *langs; i++)
        if (strstr(path, langs[i].suffix)) lang = langs[i].lang;
    if (mod && portuguese_mod(mod)) lang = "spa";
    SFile f[96];
    uint32_t key;
    int cnt = sarc_read(d, n, f, 95, &key);
    if (cnt < 0) return false;
    int ib = -1, im = -1, ip = -1;
    for (int i = 0; i < cnt; i++) {
        if (!strcmp(f[i].name, "timg/__Combined.bntx")) ib = i;
        if (!strcmp(f[i].name, "blyt/battle_command_00.bflyt")) im = i;
        if (!strcmp(f[i].name, "blyt/battle_command_button_00.bflyt")) ip = i;
    }
    if (ib < 0 || im < 0 || ip < 0) return false;
    uint8_t *bntx = malloc(f[ib].size);
    memcpy(bntx, f[ib].data, f[ib].size);
    Buf menu = {0}, part = {0};
    bool ok = redraw(bntx, f[ib].size, lang) && menu_layout(f[im].data, f[im].size, &menu) && part_layout(f[ip].data, f[ip].size, &part);
    if (ok) {
        f[ib].data = bntx;
        f[im].data = menu.p, f[im].size = menu.n;
        snprintf(f[cnt].name, sizeof f[cnt].name, "blyt/battle_command_button_catch.bflyt");
        f[cnt].data = part.p, f[cnt].size = part.n;
        sarc_write(o, f, cnt + 1, key);
    }
    free(bntx), free(menu.p), free(part.p);
    return ok;
}

// path: a RomFS path; d / n: the file as the game has it (mod: the mod's file it came from, or NULL). True with *out / *outn (malloc'd) when it's one of the
// menu's files and the CATCH version could be made.
bool catch_button_file(const char *path, const char *mod, const uint8_t *d, size_t n, uint8_t **out, size_t *outn) {
    static const char dir[] = "bin/app/battle/bin/";
    if (strncmp(path, dir, sizeof dir - 1)) return false;
    const char *name = path + sizeof dir - 1;
    Buf o = {0};
    bool ok = false;
    // (the archives come first in the RomFS' order - "battle_command" < "layout" < "uikit"; after a failure
    // runtime/services/fs.c drops them all: catch_button_failed)
    if (!strncmp(name, "battle_command_00", 17) && strstr(name, ".arc")) g_archive_failed |= !(ok = archive(path, mod, d, n, &o));
    else if (!strcmp(name, "layout_setting_battle_command_00.bin")) ok = !g_archive_failed && layout_setting(d, n, &o);
    else if (!strcmp(name, "uikit_setting_battle_command_00.bin")) ok = !g_archive_failed && uikit_setting(d, n, &o);
    else return false;
    if (!ok) {
        LOG("[wild] %s: not the expected layout, the CATCH button left out\n", path);
        free(o.p);
        return false;
    }
    *out = o.p, *outn = o.n;
    const char *dump = getenv("LARECOMP_WILDBATTLE_CATCH_DUMP");  // (checks: the files as made, in that folder)
    if (dump) {
        char p[1024];
        snprintf(p, sizeof p, "%s/%s", dump, name);
        FILE *f = fopen(p, "wb");
        if (f) fwrite(o.p, 1, o.n, f), fclose(f);
    }
    return true;
}
