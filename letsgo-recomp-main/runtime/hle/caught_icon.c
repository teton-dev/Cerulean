// The "caught" Poké Ball on the wild Pokémon's status plate in Cerulean's wild battles (runtime/hle/wildbattle.c), as
// the mainline games show it: there when the species is caught (registered as owned in the Pokédex), absent otherwise.
// Trainer battles keep the game's plates.
//
// The plates are the game's trainer-battle ones (bin/app/battle/bin/battle_top_00.arc: blyt/battle_top_00.bflyt has
// four part panes L_pokePlate_00..03 of blyt/battle_pokePlate_00.bflyt), which have no such pane. So, as
// runtime/hle/catch_button.c does for the menu, the files are made again at boot from the player's own (runtime/services/
// fs.c serves them while one of our battles runs, the game's own otherwise):
//  - battle_top_00.arc: in battle_pokePlate_00.bflyt a picture pane P_getIcon_00, hidden, under the name at the
//    plate's lower left (where the player's own plate shows its Exp. numbers), last child of "all". It is a copy of
//    the party ball row's P_ballIcon_00 (battle_ballPlate_00.bflyt, same archive) with its material and its texture,
//    icon_monball_battle_00, already in the archive's __Combined.bntx;
//  - layout_setting_battle_top_00.bin: the four plates' P_getIcon_00 (the game finds panes by the 64-bit hashes listed
//    there; ours: lyt_derive(the plate pane's hash, "caught")).
// At run time (Pikachu f_7000ac3b30, the plate's update: x0 = plate, [+0x58] its layout, [+0x68] the battle client,
// [+0x90] its index - 1 is the opponent's in a single battle -, [+0x9c] 1 = no Pokémon on it) the pane is shown with
// the game's own calls: the plate's Pokémon f_7000abe7b0(client, index), its species f_70009e3730, the Pokédex's
// "caught" bit f_70001d0280(zukan, species) - what the capture screen's info asks (f_7000826570) - and the layout's
// set-visible f_700036bed0(layout, &hash, visible).
// Eevee 1.0.0 and Pikachu 1.0.0 (the pairs in runtime/fnhook.c's table; the data - the plates' hash table and the GOT
// slot - is at the same addresses in both).
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "../hle.h"
#include "lytfile.h"

void rt_register_fnhook(uint64_t addr, int (*fn)(Cpu *c, uint64_t addr));  // runtime/fnhook.c
void rt_call_original(Cpu *c, uint64_t addr);
void rt_call_running(Cpu *c, uint64_t addr);
uint64_t rt_addr(uint64_t eevee);
bool rt_game_build_full(void);
bool wildbattle_battle_running(void);       // runtime/hle/wildbattle.c
bool wildbattle_catch_button_ready(void);   // (Wild Battle Mode was on at boot: the files are made then)

// (Eevee 1.0.0 addresses, translated by runtime/fnhook.c; Pikachu's in the comments)
#define PLATE_UPDATE GUEST_ADDRESS(0x7000ac3b20ull)      // Pikachu f_7000ac3b30 (x0 = the plate)
#define PLATE_POKE GUEST_ADDRESS(0x7000abe7a0ull)        // Pikachu f_7000abe7b0 (x0 = client, w1 = index) -> battle Pokémon
#define POKE_SPECIES GUEST_ADDRESS(0x70009e3720ull)      // Pikachu f_70009e3730 (x0 = battle Pokémon) -> species (u16)
#define DEX_CAUGHT GUEST_ADDRESS(0x70001d02b0ull)        // Pikachu f_70001d0280 (x0 = zukan, w1 = species) -> caught
#define PANE_SET_VISIBLE GUEST_ADDRESS(0x700036bf30ull)  // Pikachu f_700036bed0 (x0 = layout, x1 -> hash, w2 = visible)
#define PLATE_HASHES GUEST_ADDRESS(0x7000f98570ull)      // 4 x 0xd8 bytes of pane hashes, the plate's own first
#define GOT_GAMEDATA GUEST_ADDRESS(0x70015fad08ull)      // -> -> [+0x98] -> [+0x58] -> [+0x88] the Pokédex (zukan)
#define OPPONENT_PLATE 1

#define R32(p, o) (*(volatile uint32_t *)((uintptr_t)(p) + (o)))
#define R64(p, o) (*(volatile uint64_t *)((uintptr_t)(p) + (o)))

static const char k_pane[] = "P_getIcon_00";
static const float k_pos[2] = {36.0f, 12.0f};  // (centre, in the plate: on the name line, left of "Lv."; the name box ends at x 40 and gen-1 names end before about x 0, "Lv." starts at about x 47 for two-digit levels)
// the berry effects' icons (runtime/hle/berry_icons.c) in battle_top_00.bflyt's "all" (1280 x 720, centre 0 0, y up)
#define BERRY_PANES 3
static const char *const k_berry_pane[BERRY_PANES] = {"P_berry_00", "P_berry_01", "P_berry_02"};
static const float k_berry_pos[BERRY_PANES][2] = {{602.0f, 250.0f}, {554.0f, 250.0f}, {506.0f, 250.0f}};  // (top right under the wild Pokémon's plate, the first at the edge)
#define BERRY_ICON_SIZE 44.0f
extern uint64_t g_berry_pane_hash[BERRY_PANES];
void berry_icons_update(Cpu *c, uint64_t layout);

// ---------------------------------------------------------------- the files
static bool g_arc_made, g_setting_made;  // (this boot's RomFS index)

// layout d with a hidden picture pane `name` at pos (size: its width and height, 0 = the template's), the last child of
// "all", made from P_ballIcon_00 of battle_ballPlate_00.bflyt (b): battle_pokePlate_00.bflyt's P_getIcon_00, and
// battle_top_00.bflyt's P_berry_00 / 01 / 02 (runtime/hle/berry_icons.c: the game's item icons are put on them at run time)
static bool add_ball_pic(const uint8_t *d, size_t n, const uint8_t *b, size_t bn, const char *name, const float pos[2], float size, Buf *o) {
    Sec s[100], t[64];
    int cnt = lyt_sections(d, n, s, 96), bc = lyt_sections(b, bn, t, 64);
    if (cnt < 0 || bc < 0) return false;
    // the template: the picture, its material and its texture's name
    const uint8_t *pic = NULL, *bmat = NULL, *btxl = NULL;
    for (int i = 0; i < bc; i++) {
        if (!memcmp(t[i].p, "pic1", 4) && is_pane(&t[i], "P_ballIcon_00") && t[i].size >= 0x68) pic = t[i].p;
        if (!memcmp(t[i].p, "mat1", 4)) bmat = t[i].p;
        if (!memcmp(t[i].p, "txl1", 4)) btxl = t[i].p;
    }
    if (!pic || !bmat || !btxl) return false;
    uint16_t mi = rd16(pic + 0x64), mcount = rd16(bmat + 8);
    if (mi >= mcount) return false;
    uint32_t mstart = rd32(bmat + 0xc + 4 * mi), mend = mi + 1 < mcount ? rd32(bmat + 0xc + 4 * (mi + 1)) : rd32(bmat + 4);
    const uint8_t *mat = bmat + mstart;
    if (mend <= mstart || mend - mstart < 0x30 || (rd32(mat + 0x1c) & 3) != 1) return false;  // (one texture map, at +0x2c)
    uint16_t ti = rd16(mat + 0x2c);
    if (ti >= rd16(btxl + 8)) return false;
    const char *tex = (const char *)btxl + 0xc + rd32(btxl + 0xc + 4 * ti);
    // a layout of part panes only (battle_top_00.bflyt) has no texture or material list: empty ones after lyt1
    static const uint8_t k_no_txl[12] = {'t', 'x', 'l', '1', 12}, k_no_mat[12] = {'m', 'a', 't', '1', 12};
    bool have_txl = false, have_mat = false;
    for (int i = 0; i < cnt; i++) have_txl |= !memcmp(s[i].p, "txl1", 4), have_mat |= !memcmp(s[i].p, "mat1", 4);
    if (!have_txl || !have_mat) {
        if (cnt < 1 || memcmp(s[0].p, "lyt1", 4) || have_txl != have_mat) return false;
        memmove(s + 3, s + 1, sizeof *s * (cnt - 1));
        s[1] = (Sec){k_no_txl, 12}, s[2] = (Sec){k_no_mat, 12};
        cnt += 2;
    }
    // the plate's sections: txl1 and mat1 each with one more entry, the picture last in "all"
    int itxl = -1, imat = -1, iall = -1, iend = -1;
    for (int i = 0; i < cnt; i++) {
        if (!memcmp(s[i].p, "txl1", 4)) itxl = i;
        if (!memcmp(s[i].p, "mat1", 4)) imat = i;
        if (!memcmp(s[i].p, "pan1", 4) && is_pane(&s[i], "all")) iall = i;
    }
    if (itxl < 0 || imat < 0 || iall < 0 || iall + 1 >= cnt || memcmp(s[iall + 1].p, "pas1", 4)) return false;
    for (int i = iall + 2, depth = 0; i < cnt && iend < 0; i++) {
        if (!memcmp(s[i].p, "pas1", 4)) depth++;
        else if (!memcmp(s[i].p, "pae1", 4) && depth-- == 0) iend = i;
    }
    if (iend < 0) return false;
    Buf txl = {0}, ml = {0}, pp = {0};
    {
        const uint8_t *x = s[itxl].p;
        uint16_t k = rd16(x + 8), k1 = (uint16_t)(k + 1);
        uint8_t head[12] = "txl1";
        memcpy(head + 8, &k1, 2);
        put(&txl, head, 12);
        put(&txl, NULL, 4 * (size_t)k1);
        Buf names = {0};
        for (int j = 0; j <= k; j++) {
            const char *nm = j < k ? (const char *)x + 0xc + rd32(x + 0xc + 4 * j) : tex;
            wr32(txl.p + 0xc + 4 * j, (uint32_t)(4 * k1 + names.n));
            put(&names, nm, strlen(nm) + 1);
        }
        put(&txl, names.p, names.n);
        pad(&txl, 4, 0);
        wr32(txl.p + 4, (uint32_t)txl.n);
        free(names.p);
        s[itxl] = (Sec){txl.p, (uint32_t)txl.n};
        ti = k;  // (the texture's index in the plate's list)
    }
    uint16_t new_mi;
    {
        const uint8_t *x = s[imat].p;
        uint16_t k = rd16(x + 8), k1 = (uint16_t)(k + 1);
        uint32_t body = k ? rd32(x + 0xc) : 0xc, size = rd32(x + 4);  // (the first material's offset: after the table)
        if (body != 0xc + 4u * k || body > size) { free(txl.p); return false; }
        uint8_t head[12] = "mat1";
        memcpy(head + 8, &k1, 2);
        put(&ml, head, 12);
        for (int j = 0; j < k; j++) { uint32_t v = rd32(x + 0xc + 4 * j) + 4; put(&ml, &v, 4); }
        uint32_t at = size + 4;
        put(&ml, &at, 4);
        put(&ml, x + body, size - body);
        size_t m0 = ml.n;
        put(&ml, mat, mend - mstart);
        memset(ml.p + m0, 0, 0x1c), memcpy(ml.p + m0, name, strlen(name));
        memcpy(ml.p + m0 + 0x2c, &ti, 2);
        wr32(ml.p + 4, (uint32_t)ml.n);
        s[imat] = (Sec){ml.p, (uint32_t)ml.n};
        new_mi = k;
    }
    put(&pp, pic, rd32(pic + 4));
    pp.p[8] &= (uint8_t)~1u;  // (hidden: shown by the hook)
    memset(pp.p + 0xc, 0, 0x18), memcpy(pp.p + 0xc, name, strlen(name));
    wrf(pp.p + 0x2c, pos[0]), wrf(pp.p + 0x30, pos[1]);
    if (size > 0) wrf(pp.p + 0x4c, size), wrf(pp.p + 0x50, size);
    memcpy(pp.p + 0x64, &new_mi, 2);
    memmove(s + iend + 1, s + iend, sizeof *s * (cnt - iend));
    s[iend] = (Sec){pp.p, (uint32_t)pp.n};
    lyt_join(o, d, s, cnt + 1);
    free(txl.p), free(ml.p), free(pp.p);
    return true;
}

static bool archive(const uint8_t *d, size_t n, Buf *o) {
    SFile f[96];
    uint32_t key;
    int cnt = sarc_read(d, n, f, 96, &key);
    if (cnt < 0) return false;
    int ip = -1, ib = -1, it = -1;
    for (int i = 0; i < cnt; i++) {
        if (!strcmp(f[i].name, "blyt/battle_pokePlate_00.bflyt")) ip = i;
        if (!strcmp(f[i].name, "blyt/battle_ballPlate_00.bflyt")) ib = i;
        if (!strcmp(f[i].name, "blyt/battle_top_00.bflyt")) it = i;
    }
    if (ip < 0 || ib < 0 || it < 0) return false;
    Buf plate = {0}, top1 = {0}, top2 = {0}, top3 = {0};
    bool ok = add_ball_pic(f[ip].data, f[ip].size, f[ib].data, f[ib].size, k_pane, k_pos, 0, &plate) &&
              add_ball_pic(f[it].data, f[it].size, f[ib].data, f[ib].size, k_berry_pane[0], k_berry_pos[0], BERRY_ICON_SIZE, &top1) &&
              add_ball_pic(top1.p, top1.n, f[ib].data, f[ib].size, k_berry_pane[1], k_berry_pos[1], BERRY_ICON_SIZE, &top2) &&
              add_ball_pic(top2.p, top2.n, f[ib].data, f[ib].size, k_berry_pane[2], k_berry_pos[2], BERRY_ICON_SIZE, &top3);
    if (ok) {
        f[ip].data = plate.p, f[ip].size = plate.n;
        f[it].data = top3.p, f[it].size = top3.n;
        sarc_write(o, f, cnt, key);
    }
    free(plate.p), free(top1.p), free(top2.p), free(top3.p);
    return ok;
}

// the four plates' P_getIcon_00 entries, each a copy of the plate's P_sickIcon_00 entry
static bool layout_setting(const uint8_t *d, size_t n, Buf *o) {
    FB f = {{0}};
    put(&f.b, d, n);
    size_t root = fb_u32(&f, 0), at[8];
    fb_fields(&f, root, at, 8);
    if (!at[3]) return free(f.b.p), false;
    static const int pk[16] = {[1] = STR, [2] = STRS};
    size_t e[256];
    int np = fb_vec(&f, at[3], e, 256);
    if (np > 240) return free(f.b.p), false;
    FTable *panes = calloc(np + 4 + BERRY_PANES, sizeof *panes);
    for (int i = 0; i < np; i++) fb_read(&f, e[i], pk, &panes[i]);
    int extra = 0;
    for (int k = 0; k < 4; k++) {
        char plate[16];
        snprintf(plate, sizeof plate, "L_pokePlate_%02d", k);
        int own = -1, like = -1;
        for (int i = 0; i < np; i++) {
            FVal *name = fb_val(&panes[i], 1), *path = fb_val(&panes[i], 2);
            if (!name || !fb_val(&panes[i], 3)) continue;
            bool top = !path || path->nstrs == 0;
            if (top && !strcmp(name->str, plate)) own = i;
            if (!top && path->nstrs == 1 && !strcmp(path->strs[0], plate) && !strcmp(name->str, "P_sickIcon_00")) like = i;
        }
        if (own < 0 || like < 0) continue;
        FTable c = clone(&panes[like]);
        FVal *nm = fb_val(&c, 1);
        free(nm->str), nm->str = strdup(k_pane);
        raw64(fb_val(&c, 3), lyt_derive(get64(fb_val(&panes[own], 3)), "caught"));
        panes[np + extra++] = c;
    }
    int top = -1;  // (the berry icons: copies of L_pokePlate_00's entry, a pane of the top layout itself)
    for (int i = 0; i < np; i++) {
        FVal *name = fb_val(&panes[i], 1), *path = fb_val(&panes[i], 2);
        if (name && fb_val(&panes[i], 3) && (!path || path->nstrs == 0) && !strcmp(name->str, "L_pokePlate_00")) top = i;
    }
    for (int k = 0; k < BERRY_PANES && top >= 0; k++) {
        FTable c = clone(&panes[top]);
        FVal *nm = fb_val(&c, 1);
        free(nm->str), nm->str = strdup(k_berry_pane[k]);
        char tag[8];
        snprintf(tag, sizeof tag, "berry%d", k);
        g_berry_pane_hash[k] = lyt_derive(get64(fb_val(&panes[top], 3)), tag);
        raw64(fb_val(&c, 3), g_berry_pane_hash[k]);
        panes[np + extra++] = c;
    }
    bool ok = extra == 4 + BERRY_PANES;
    if (!ok) memset(g_berry_pane_hash, 0, sizeof g_berry_pane_hash);
    if (ok) {
        fb_regrow(&f, at[3], panes, np + extra);
        put(o, f.b.p, f.b.n);
    }
    for (int i = 0; i < np + extra; i++) fb_free(&panes[i]);
    free(panes), free(f.b.p);
    return ok;
}

// path: a RomFS path; d / n: the file as the game (or a mod) has it. True with *out / *outn (malloc'd) when it's one of
// the plates' files and our version could be made. Both are needed: runtime/services/fs.c drops them unless
// caught_icon_files_ready().
bool caught_icon_file(const char *path, const uint8_t *d, size_t n, uint8_t **out, size_t *outn) {
    Buf o = {0};
    bool ok;
    if (!strcmp(path, "bin/app/battle/bin/battle_top_00.arc")) g_arc_made = ok = archive(d, n, &o);
    else if (!strcmp(path, "bin/app/battle/bin/layout_setting_battle_top_00.bin")) g_setting_made = ok = layout_setting(d, n, &o);
    else return false;
    if (!ok) {
        LOG("[caught] %s: not the expected layout, the caught ball left out\n", path);
        free(o.p);
        return false;
    }
    *out = o.p, *outn = o.n;
    return true;
}
void caught_icon_begin(void) { g_arc_made = g_setting_made = false; }  // (each RomFS index)
bool caught_icon_files_ready(void) { return g_arc_made && g_setting_made; }
void caught_icon_files_dropped(void) { g_arc_made = g_setting_made = false; }

// ---------------------------------------------------------------- at run time
// whether the layout lists the pane (its table at [+0x220], count [+0x228]: {hash, pane} pairs) - the game's lookup
// takes the last entry's pane for a hash it doesn't have, so it is never asked for one the files didn't bring
static bool layout_has(uint64_t layout, uint64_t hash) {
    uint64_t tab = R64(layout, 0x220), n = R64(layout, 0x228);
    for (uint64_t i = 0; tab && i < n && i < 4096; i++)
        if (R64(tab, 16 * i) == hash) return true;
    return false;
}

static void show(Cpu *c, uint64_t plate) {
    uint32_t idx = R32(plate, 0x90);
    if (idx != OPPONENT_PLATE || R32(plate, 0x9c)) return;
    uint64_t layout = R64(plate, 0x58), hash = lyt_derive(R64(PLATE_HASHES + 0xd8ull * idx, 0), "caught");
    if (!layout || !layout_has(layout, hash)) {
        LOG("[caught] the plate's layout has no %s (the game's own files were loaded)\n", k_pane);
        return;
    }
    Cpu save = *c;
    c->x[0] = R64(plate, 0x68), c->x[1] = idx;
    rt_call_original(c, PLATE_POKE);
    uint64_t poke = c->x[0];
    uint32_t species = 0;
    bool caught = false;
    if (poke) {
        c->x[0] = poke;
        rt_call_original(c, POKE_SPECIES);
        species = (uint32_t)c->x[0] & 0xffff;
        uint64_t g = R64(GOT_GAMEDATA, 0), p = g ? R64(g, 0) : 0, m = p ? R64(p, 0x98) : 0, s = m ? R64(m, 0x58) : 0;
        uint64_t zukan = s ? R64(s, 0x88) : 0;
        if (zukan) {
            c->x[0] = zukan, c->x[1] = species;
            rt_call_original(c, DEX_CAUGHT);
            caught = c->x[0] & 1;
        }
        c->sp = (c->sp - 0x20) & ~0xfull;
        R64(c->sp, 0) = hash;
        c->x[0] = layout, c->x[1] = c->sp, c->x[2] = caught;
        rt_call_original(c, PANE_SET_VISIBLE);
    }
    *c = save;
    bool berry_panes = true;
    for (int k = 0; k < BERRY_PANES; k++) berry_panes &= layout_has(layout, g_berry_pane_hash[k]);
    if (berry_panes) berry_icons_update(c, layout);
    LOG("[caught] the opponent's plate: species %u, %s\n", species, !poke ? "no Pokémon" : caught ? "caught (ball shown)" : "not caught");
}

static int plate_hook(Cpu *c, uint64_t addr) {
    uint64_t plate = c->x[0], lr = c->x[30], sp = c->sp;
    rt_call_running(c, addr);
    c->x[30] = lr, c->sp = sp;
    if (caught_icon_files_ready() && wildbattle_battle_running()) show(c, plate);
    return 1;
}

// At each boot, once the build is known (runtime/main.c, after wildbattle_configure).
void caught_icon_configure(void) {
    if (!rt_game_build_full() || !wildbattle_catch_button_ready() || !rt_addr(PLATE_UPDATE)) return;
    rt_register_fnhook(PLATE_UPDATE, plate_hook);
}
