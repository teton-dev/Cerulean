// The berry effects in place (runtime/hle/berry_effects.c), shown as the game's own item icons at the top right of a
// Traditional Wild Battle Mode battle: one icon per effect (catch, drop, exp, in that order, no gaps); an icon goes when its
// effect ends.
//
// The panes are three hidden picture panes, P_berry_00 / 01 / 02, that runtime/hle/caught_icon.c adds to
// bin/app/battle/bin/battle_top_00.arc (served only while our wild battles run), with their layout_setting entries
// (hashes g_berry_pane_hash). Their pictures come from the game's own item-icon loader, as the capture screen shows the
// berry fed (f_7000826730, Pikachu 1.0.0): pane = f_7000758460(layout, &pane_hash); f_7000379ec0(icons, item, pane, 0, 0)
// puts item_%04d of bin/app/icon_item/itemdummy.arc (loaded at boot) on the pane's first texture. The icon loader is
// [system + 0x468], system = the game data object [[[GOT 0x70015fad08]] + 0x98] + 0xc90 (the loader's set-up,
// f_7000370a70, from f_7000006xxx). Shown / hidden with f_700036bed0(layout, &pane_hash, visible).
// Addresses: Pikachu 1.0.0 and Eevee 1.0.0 (tools/addrmap.py); other builds show nothing.
#include <stdbool.h>
#include <stdint.h>
#include <string.h>

#include "../hle.h"
#include "../gamesetup.h"

void rt_call_running(Cpu *c, uint64_t addr);  // runtime/fnhook.c: a running-build address, untranslated
int rt_game_build(void);
uint64_t renderer_game_frame(void);
#define BERRY_ICONS 3  // (berry_effects.c's kinds; caught_icon.c's BERRY_PANES)
void berry_effects_items(uint32_t out[BERRY_ICONS]);
// P_berry_00 / 01 / 02's hashes in layout_setting_battle_top_00.bin, set by runtime/hle/caught_icon.c when it has
// added the panes (0: no panes, nothing shown)
uint64_t g_berry_pane_hash[BERRY_ICONS];

#define R64(p, o) (*(volatile uint64_t *)((uintptr_t)(p) + (o)))

typedef struct { uint64_t pane_find, icon_set, pane_visible; } IconFns;

static const IconFns *icon_fns(void) {
    static const IconFns pikachu = {GUEST_ADDRESS(0x7000758460ull), GUEST_ADDRESS(0x7000379ec0ull), GUEST_ADDRESS(0x700036bed0ull)};
    static const IconFns eevee = {GUEST_ADDRESS(0x70007584c0ull), GUEST_ADDRESS(0x7000379f20ull), GUEST_ADDRESS(0x700036bf30ull)};
    int b = rt_game_build();
    return b == GAME_BUILD_PIKACHU_100 ? &pikachu : b == GAME_BUILD_EEVEE_100 ? &eevee : NULL;
}

// A game function with up to five arguments, the registers kept
static uint64_t call5(Cpu *c, uint64_t fn, uint64_t a0, uint64_t a1, uint64_t a2, uint64_t a3, uint64_t a4) {
    uint64_t save[32], lr = c->x[30], sp = c->sp;
    memcpy(save, c->x, sizeof save);
    c->sp = (sp - 0x100) & ~0xfull;
    c->x[0] = a0, c->x[1] = a1, c->x[2] = a2, c->x[3] = a3, c->x[4] = a4;
    rt_call_running(c, fn);
    uint64_t r = c->x[0];
    memcpy(c->x, save, sizeof save);
    c->x[30] = lr, c->sp = sp;
    return r;
}

static uint64_t icon_loader(void) {
    uint64_t data = R64(R64(R64(GUEST_ADDRESS(0x70015fad08ull), 0), 0), 0x98);
    return data ? R64(data + 0xc90, 0x468) : 0;
}

static uint64_t shown_layout;  // the battle_top_00 layout last updated, this battle's (berry_icons_forget at its start)

// When one of our battles updates the opponent's status plate (caught_icon.c's plate hook), layout = the battle_top_00
// layout, and when its command menu comes up (berry_icons_refresh). Calls into the game only when what is shown changes.
void berry_icons_update(Cpu *c, uint64_t layout) {
    static uint32_t shown[BERRY_ICONS];
    const IconFns *fn = icon_fns();
    if (!fn || !layout) return;
    for (int k = 0; k < BERRY_ICONS; k++)
        if (!g_berry_pane_hash[k]) return;
    if (layout != shown_layout) {  // (a new layout: its panes as built)
        shown_layout = layout;
        for (int k = 0; k < BERRY_ICONS; k++) shown[k] = 0xffffffffu;
    }
    uint32_t items[BERRY_ICONS], want[BERRY_ICONS] = {0};
    berry_effects_items(items);
    for (int i = 0, k = 0; i < BERRY_ICONS; i++)
        if (items[i]) want[k++] = items[i];  // (no gap: a lone effect takes the first place)
    for (int k = 0; k < BERRY_ICONS; k++) {
        if (want[k] == shown[k]) continue;
        uint64_t hash = g_berry_pane_hash[k];
        if (want[k]) {
            uint64_t loader = icon_loader();
            uint64_t pane = call5(c, fn->pane_find, layout, (uint64_t)(uintptr_t)&hash, 0, 0, 0);
            if (!loader || !pane) {
                LOG("[berry] f%llu icon %d: no %s (loader %llx, pane %llx): not shown\n", (unsigned long long)renderer_game_frame(), k,
                    !loader ? "icon loader" : "pane", (unsigned long long)loader, (unsigned long long)pane);
                shown[k] = want[k];  // (not tried again every frame)
                continue;
            }
            call5(c, fn->icon_set, loader, want[k], pane, 0, 0);
        }
        call5(c, fn->pane_visible, layout, (uint64_t)(uintptr_t)&hash, want[k] != 0, 0, 0);
        LOG("[berry] f%llu icon %d: %s%u\n", (unsigned long long)renderer_game_frame(), k, want[k] ? "item " : "hidden, was ", want[k] ? want[k] : shown[k]);
        shown[k] = want[k];
    }
}

// The plate updates only when it changes (HP, status), so a catch effect that ends at a turn's end would keep its icon:
// wildbattle.c's command-menu hook calls this at the start of every turn, on the layout the plate last showed.
void berry_icons_refresh(Cpu *c) {
    if (shown_layout) berry_icons_update(c, shown_layout);
}

// At a battle's start: the last battle's layout is gone
void berry_icons_forget(void) { shown_layout = 0; }
