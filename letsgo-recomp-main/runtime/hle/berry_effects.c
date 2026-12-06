// The berry effects of Cerulean's Traditional Wild Battle Mode (runtime/hle/wildbattle.c): the one place that says which
// berry effects are in place in the running battle. The catch rate (wildbattle.c personal_hook), the Pinap grade handed
// to the capture's result (capture_sm_hook) and the battle's berry icons (berry_icons.c) all read it.
//
// What the game's own capture does (Pikachu 1.0.0, read from the recompiled code; the capture object W =
// f_7000800110([scene+0x710])): one berry slot, [W+0xac] the family (0 Razz, 1 Nanab, 2 Pinap, -1 none) and [W+0xb0] the
// grade (1 plain, 2 Silver, 3 Golden). f_70007fa3d0(W, family, grade) feeds one: another family replaces the slot, the same
// family keeps the higher grade. The judge takes [W+0x1d8 + 4 * grade] (1, 1.5, 2.25, 4) for a Razz (f_70007fa6d0), the
// result hands a Pinap's grade to its rewards (f_70007df400 -> f_70007fa760), a Nanab calms the Pokémon's movement for a
// while ([W+0x160 + 4 * grade] frames, counted down in f_7000802770), and the slot is emptied (f_70007fa730) when the
// Pokémon breaks out of a ball (f_70007dd9b0).
//
// The battle's rules (the user's and the coordinator's, 2026-12-05) differ from the capture's: up to three effects can be
// in place at once, one per kind -
//  - CATCH (the Razz family): its catch multiplier lasts BERRY_CATCH_TURNS completed battle turns after the turn the berry
//    was used in, then ends. Turns are the battle's own count: the wild Pokémon's turn count, the u16 at [bpp+0x22c], which
//    the server's turn end (f_70009f1820 -> f_70009e5430, Pikachu 1.0.0) adds one to for every Pokémon in the field (the
//    wild one is never switched out): the turns the server has completed. Seen on the RP6 (2026-12-05): a throw in turn T
//    asks its catch rate while the server runs T, count T - 1; the berry's message plays only after the server has run its
//    whole turn N, so berry_effects_feed sees N. Turns N+1..N+3 see N..N+2: the effect is in place while count - N < 3,
//    and its icon goes at turn N+3's end (the command menu, berry_icons_refresh);
//  - DROP (the Pinap family): its reward grade lasts the whole battle, up to the capture's result;
//  - EXP (the Nanab family; the user's rule, 2026-12-05 - the capture's Nanab only calms movement, nothing a turn-based
//    battle has): the Exp. Points the battle ends with are multiplied by k_exp_factor (the user's: Nanab 1.2, Silver 1.4,
//    Golden 1.6), whether the wild Pokémon faints or is caught. Lasts the whole battle.
// A berry of another kind leaves an effect alone (the capture would replace it); a berry of the same kind keeps the
// higher grade, as the capture does, and a catch berry starts the turns again. A ball that breaks ends none (the capture
// would end them all).
#include <stdbool.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <uchar.h>
#ifdef __ANDROID__
#include <sys/system_properties.h>
#endif

#include "../hle.h"

uint64_t renderer_game_frame(void);
extern uint64_t g_wild_bpp;  // runtime/hle/wildbattle.c: the wild Pokémon's battle object in the battle running

#define BERRY_CATCH_TURNS 3

enum { BERRY_CATCH, BERRY_DROP, BERRY_EXP, BERRY_KINDS };

typedef struct {
    uint32_t item;    // the berry's item number, 0 none
    int grade;        // 1 plain, 2 Silver, 3 Golden
    int fed_count;    // CATCH: the battle's turn count when the berry's message played (= its turn's number); DROP: unused
} BerryEffect;

static BerryEffect g_effect[BERRY_KINDS];
static double g_capture_exp_factor = 1.0;  // the EXP effect handed to the capture that follows a catch (berry_effects_to_capture)

// the battle's turn count (above), -1 without the wild Pokémon
static int turn_count(void) { return g_wild_bpp ? *(volatile uint16_t *)(uintptr_t)(g_wild_bpp + 0x22c) : -1; }

// The berry's kind and grade; false for an item that isn't a berry of the battle's
static bool berry_lookup(uint32_t item, int *kind, int *grade) {
    switch (item) {
    case 164: *kind = BERRY_CATCH, *grade = 1; return true;  // Razz Berry
    case 861: *kind = BERRY_CATCH, *grade = 2; return true;  // Silver Razz Berry
    case 862: *kind = BERRY_CATCH, *grade = 3; return true;  // Golden Razz Berry
    case 166: *kind = BERRY_EXP, *grade = 1; return true;    // Nanab Berry
    case 863: *kind = BERRY_EXP, *grade = 2; return true;    // Silver Nanab Berry
    case 864: *kind = BERRY_EXP, *grade = 3; return true;    // Golden Nanab Berry
    case 168: *kind = BERRY_DROP, *grade = 1; return true;   // Pinap Berry
    case 865: *kind = BERRY_DROP, *grade = 2; return true;   // Silver Pinap Berry
    case 866: *kind = BERRY_DROP, *grade = 3; return true;   // Golden Pinap Berry
    default: return false;
    }
}

bool berry_effects_is_battle_berry(uint32_t item) {
    int kind, grade;
    return berry_lookup(item, &kind, &grade);
}

void berry_effects_reset(const char *why) {
    if (g_effect[BERRY_CATCH].item || g_effect[BERRY_DROP].item || g_effect[BERRY_EXP].item)
        LOG("[berry] f%llu effects cleared (%s): catch %u, drop %u, exp %u\n", (unsigned long long)renderer_game_frame(), why,
            g_effect[BERRY_CATCH].item, g_effect[BERRY_DROP].item, g_effect[BERRY_EXP].item);
    for (int k = 0; k < BERRY_KINDS; k++) g_effect[k] = (BerryEffect){0};
    g_capture_exp_factor = 1.0;
}

void berry_effects_feed(uint32_t item) {
    int kind, grade;
    // (test runs: setprop debug.lgpe.berryas <item> takes any fed berry as that one - a save without Pinap berries)
    char v[92] = "";
#ifdef __ANDROID__
    __system_property_get("debug.lgpe.berryas", v);
#endif
    if (v[0] && atoi(v) > 0) {
        LOG("[berry] f%llu test: fed %u taken as %d (debug.lgpe.berryas)\n", (unsigned long long)renderer_game_frame(), item, atoi(v));
        item = (uint32_t)atoi(v);
    }
    if (!berry_lookup(item, &kind, &grade)) {
        LOG("[berry] f%llu fed item %u is not a battle berry: ignored\n", (unsigned long long)renderer_game_frame(), item);
        return;
    }
    // The same kind keeps the higher grade, as the capture does; a catch berry, used up either way, starts its turns again.
    BerryEffect *e = &g_effect[kind];
    if (!e->item || grade > e->grade) e->item = item, e->grade = grade;
    if (kind == BERRY_CATCH) e->fed_count = turn_count();
    LOG("[berry] f%llu fed %u: %s effect %u, grade %d%s (turn count %d)\n", (unsigned long long)renderer_game_frame(), item,
        kind == BERRY_CATCH ? "catch" : kind == BERRY_DROP ? "drop" : "exp", e->item, e->grade, kind == BERRY_CATCH ? ", 3 turns from the next one" : ", for the battle",
        turn_count());
}

// The CATCH effect, ended once the BERRY_CATCH_TURNS turns after the one it was used in are over (the rule above)
static const BerryEffect *catch_effect(void) {
    static int logged_count = -1;
    BerryEffect *e = &g_effect[BERRY_CATCH];
    int now = turn_count();
    if (e->item && now != logged_count)  // (once a turn: the count the rule reads)
        LOG("[berry] f%llu catch effect %u: turn count %d, used at %d\n", (unsigned long long)renderer_game_frame(), e->item, now,
            e->fed_count);
    logged_count = now;
    if (e->item && now >= 0 && e->fed_count >= 0 && now - e->fed_count >= BERRY_CATCH_TURNS) {
        LOG("[berry] f%llu catch effect %u is over (turn count %d, used at %d)\n", (unsigned long long)renderer_game_frame(), e->item,
            now, e->fed_count);
        *e = (BerryEffect){0};
    }
    return e;
}

// The catch multiplier in place: the capture's own numbers for the grade
double berry_effects_catch_factor(void) {
    static const double k_factor[4] = {1.0, 1.5, 2.25, 4.0};  // [W+0x1d8 + 4 * grade], read on the RP6 (2026-11-17)
    return k_factor[catch_effect()->grade & 3];
}

// The Pinap grade in place (0 none), as the capture's result takes it
int berry_effects_drop_grade(void) { return g_effect[BERRY_DROP].grade; }

// The Nanab family's item description while the mode is on (wildbattle.c msg_hook: bin/message/<language>/common/
// iteminfo.dat, line = item number): what the berry does in our battles, in the game's own wording for the Razz and Pinap
// Berries' ("A Berry that makes it slightly easier to catch Pokémon when given to them.") and its words for Exp. Points
// (btl_std.dat line 46). The grades step as the game's Razz Berries' do (slightly / - / drastically, "un peu plus /
// plus / beaucoup plus", 少し / - / かなり ...): plain, Silver, Golden. NULL: the game's own line (not a Nanab, or a
// language not here).
static const struct { const char *lang; const char16_t *t[3]; } k_nanab_info[] = {
    {"en", {u"A Berry that slightly increases the Exp. Points you get\nwhen a wild Pokémon you’ve given it to in battle\nfaints or is caught.",
            u"A Berry that increases the Exp. Points you get when\na wild Pokémon you’ve given it to in battle faints\nor is caught.",
            u"A Berry that drastically increases the Exp. Points\nyou get when a wild Pokémon you’ve given it to in\nbattle faints or is caught."}},
    {"es", {u"Una baya que puedes lanzar a un Pokémon salvaje\nen combate para ganar un poco más de Puntos de\nExperiencia al derrotarlo o capturarlo.",
            u"Una baya que puedes lanzar a un Pokémon salvaje\nen combate para ganar bastantes más Puntos de\nExperiencia al derrotarlo o capturarlo.",
            u"Una baya que puedes lanzar a un Pokémon salvaje\nen combate para ganar muchos más Puntos de\nExperiencia al derrotarlo o capturarlo."}},
    {"fr", {u"Une Baie à donner à un Pokémon sauvage en combat\npour gagner un peu plus de Points d’Expérience\naprès l’avoir vaincu ou capturé.",
            u"Une Baie à donner à un Pokémon sauvage en combat\npour gagner plus de Points d’Expérience\naprès l’avoir vaincu ou capturé.",
            u"Une Baie à donner à un Pokémon sauvage en combat\npour gagner beaucoup plus de Points d’Expérience\naprès l’avoir vaincu ou capturé."}},
    {"de", {u"Gibst du diese Beere im Kampf einem wilden Pokémon,\nerhältst du ein bisschen mehr Erfahrungspunkte,\nwenn du es besiegst oder fängst.",
            u"Gibst du diese Beere im Kampf einem wilden Pokémon,\nerhältst du mehr Erfahrungspunkte,\nwenn du es besiegst oder fängst.",
            u"Gibst du diese Beere im Kampf einem wilden Pokémon,\nerhältst du viel mehr Erfahrungspunkte,\nwenn du es besiegst oder fängst."}},
    {"it", {u"Bacca che fa ottenere un po’ più Punti Esperienza\nquando sconfiggi o catturi il Pokémon selvatico\na cui l’hai data in lotta.",
            u"Bacca che fa ottenere più Punti Esperienza\nquando sconfiggi o catturi il Pokémon selvatico\na cui l’hai data in lotta.",
            u"Bacca che fa ottenere molti più Punti Esperienza\nquando sconfiggi o catturi il Pokémon selvatico\na cui l’hai data in lotta."}},
    {"ja", {u"バトルで　野生の　ポケモンに　あたえると\n倒したり　捕まえたり　したときに\nもらえる　経験値が　少し　増える　きのみ。",
            u"バトルで　野生の　ポケモンに　あたえると\n倒したり　捕まえたり　したときに\nもらえる　経験値が　増える　きのみ。",
            u"バトルで　野生の　ポケモンに　あたえると\n倒したり　捕まえたり　したときに\nもらえる　経験値が　かなり　増える　きのみ。"}},
    {"ko", {u"배틀에서 야생 포켓몬에게 주면\n쓰러뜨리거나 잡았을 때 얻는\n경험치가 조금 늘어나는 나무열매.",
            u"배틀에서 야생 포켓몬에게 주면\n쓰러뜨리거나 잡았을 때 얻는\n경험치가 늘어나는 나무열매.",
            u"배틀에서 야생 포켓몬에게 주면\n쓰러뜨리거나 잡았을 때 얻는\n경험치가 상당히 늘어나는 나무열매."}},
    {"zh-CN", {u"在对战中把这树果交给野生宝可梦后，\n打倒或捉住该宝可梦时\n获得的经验值会稍微增加。",
               u"在对战中把这树果交给野生宝可梦后，\n打倒或捉住该宝可梦时\n获得的经验值会增加。",
               u"在对战中把这树果交给野生宝可梦后，\n打倒或捉住该宝可梦时\n获得的经验值会大幅增加。"}},
    {"zh-TW", {u"在對戰中把這個樹果餵給野生寶可夢，\n打倒或捕捉成功時\n獲得的經驗值會稍微增加。",
               u"在對戰中把這個樹果餵給野生寶可夢，\n打倒或捕捉成功時\n獲得的經驗值會增加。",
               u"在對戰中把這個樹果餵給野生寶可夢，\n打倒或捕捉成功時\n獲得的經驗值會大幅增加。"}},
};
const char16_t *berry_effects_item_info(uint32_t item, const char *lang) {
    int kind, grade;
    char v[92] = "";  // (test runs, a save without Nanab berries: debug.lgpe.berryas <item> shows <item>'s on every berry's line)
#ifdef __ANDROID__
    __system_property_get("debug.lgpe.berryas", v);
#endif
    if (v[0] && atoi(v) > 0 && berry_lookup(item, &kind, &grade)) item = (uint32_t)atoi(v);
    if (!berry_lookup(item, &kind, &grade) || kind != BERRY_EXP || !lang) return NULL;
    for (size_t i = 0; i < sizeof k_nanab_info / sizeof *k_nanab_info; i++)
        if (!strncmp(lang, k_nanab_info[i].lang, strlen(k_nanab_info[i].lang))) return k_nanab_info[i].t[(grade - 1) % 3];
    return NULL;
}

// The Exp. Points multiplier in place (1 none): the user's, 2026-12-05 (Nanab 1.2, Silver 1.4, Golden 1.6)
double berry_effects_exp_factor(void) {
    static const double k_exp_factor[4] = {1.0, 1.2, 1.4, 1.6};
    return g_effect[BERRY_EXP].item ? k_exp_factor[g_effect[BERRY_EXP].grade & 3] : 1.0;
}

// The berry items in place, for the icons: out[0] the catch effect's, out[1] the drop effect's, out[2] the exp effect's
// (0 none)
void berry_effects_items(uint32_t out[BERRY_KINDS]) {
    out[BERRY_CATCH] = catch_effect()->item;
    out[BERRY_DROP] = g_effect[BERRY_DROP].item;
    out[BERRY_EXP] = g_effect[BERRY_EXP].item;
}

// The battle's Exp. Points (f_7000a11a40, Pikachu 1.0.0; Eevee 1.0.0 0x7000a11a30: x2 the server, x3 the party, x4 the
// Pokémon knocked out or caught, x5 the result - six entries of 0x10 bytes, the u32 points of each party member first).
// Both of the server's calls come here: the knock out's (f_70009f2980) and the catch's (f_70009f6260); the server adds
// the entries up and gives them out. The EXP effect multiplies each one, rounded down.
void rt_register_fnhook(uint64_t addr, int (*fn)(Cpu *c, uint64_t addr));
void rt_call_original(Cpu *c, uint64_t addr);
uint64_t rt_addr(uint64_t eevee);
bool wildbattle_battle_running(void);
#define BATTLE_EXP GUEST_ADDRESS(0x7000a11a30ull)
static int battle_exp_hook(Cpu *c, uint64_t addr) {
    uint64_t out = c->x[5], lr = c->x[30], sp = c->sp;
    rt_call_original(c, addr);
    c->x[30] = lr, c->sp = sp;
    double f = berry_effects_exp_factor();
    if (!wildbattle_battle_running() || f == 1.0 || !out) return 1;
    for (int i = 0; i < 6; i++) {
        volatile uint32_t *points = (volatile uint32_t *)(uintptr_t)(out + 0x10 * i);
        if (!*points) continue;
        uint32_t was = *points;
        *points = (uint32_t)(was * f + 1e-6);  // (rounded down; the epsilon keeps 10 x 1.2 from being 11.999...)
        LOG("[berry] f%llu Exp. Points of party member %d: %u -> %u (x %.2f, item %u)\n", (unsigned long long)renderer_game_frame(), i,
            was, *points, f, g_effect[BERRY_EXP].item);
    }
    return 1;
}

// A catch: the capture's result (wildbattle.c capture_sm_hook) has taken the Pinap grade; the effects end, and the EXP
// effect's multiplier goes on to the capture's Exp. Points (capture_exp_hook)
void berry_effects_to_capture(void) {
    double f = berry_effects_exp_factor();
    berry_effects_reset("the capture's result has them");
    g_capture_exp_factor = f;
}

// The capture's Exp. Points (f_700082d520, Pikachu 1.0.0; Eevee 1.0.0 0x700082d4f0: x0 the party Pokémon given them or 0,
// x1 the reward's input, w2 1 for the result screen's number / 0 for the points given): returns the points, the capture's
// bonus multiplier already in (its f_700082d720, 4096 fixed point, f_70009cfcd0). Both the number shown and the points
// given come from here, so the EXP effect multiplies the result, rounded down, while our capture runs.
#define CAPTURE_EXP GUEST_ADDRESS(0x700082d4f0ull)
static int capture_exp_hook(Cpu *c, uint64_t addr) {
    uint64_t who = c->x[0], shown = c->x[2] & 0xff, lr = c->x[30], sp = c->sp;
    rt_call_original(c, addr);
    c->x[30] = lr, c->sp = sp;
    double f = g_capture_exp_factor;
    if (f == 1.0 || !wildbattle_battle_running()) return 1;
    uint32_t was = (uint32_t)c->x[0];
    c->x[0] = (uint32_t)(was * f + 1e-6);  // (rounded down, as battle_exp_hook)
    LOG("[berry] f%llu the capture's Exp. Points (%s, Pokémon %llx): %u -> %u (x %.2f)\n", (unsigned long long)renderer_game_frame(),
        shown ? "shown" : "given", (unsigned long long)who, was, (uint32_t)c->x[0], f);
    return 1;
}

// At each boot, once the build is known (wildbattle_configure)
void berry_effects_configure(void) {
    if (rt_addr(BATTLE_EXP)) rt_register_fnhook(BATTLE_EXP, battle_exp_hook);
    if (rt_addr(CAPTURE_EXP)) rt_register_fnhook(CAPTURE_EXP, capture_exp_hook);
}

// A berry fed in our battle is used up, as the game's own capture uses up the berries it feeds (f_70007c6b20, Pikachu
// 1.0.0). The battle engine wouldn't: its item use (f_7000a0f980) takes the item from the Bag (f_70009da180) only when
// it had an effect, and a berry has none there ("But it had no effect!"). The Bag's own take, f_70001c9460(bag, item,
// count) -> true when taken (Eevee 1.0.0 0x70001c9490), on the save's Bag [[game data + 0x58] + 0x68], game data =
// [[[GOT 0x70015fad08]] + 0x98] - as the script's take-item command finds it (f_7000195490).
#define BAG_TAKE GUEST_ADDRESS(0x70001c9490ull)
#define GOT_GAMEDATA GUEST_ADDRESS(0x70015fad08ull)
#define R64(p, o) (*(volatile uint64_t *)((uintptr_t)(p) + (o)))
bool berry_effects_use_up(Cpu *c, uint32_t item) {
    uint64_t data = R64(R64(R64(GOT_GAMEDATA, 0), 0), 0x98), save = data ? R64(data, 0x58) : 0, bag = save ? R64(save, 0x68) : 0;
    if (!bag || !rt_addr(BAG_TAKE)) {
        LOG("[berry] f%llu item %u not used up: no Bag (%llx) or no take function in this build\n", (unsigned long long)renderer_game_frame(),
            item, (unsigned long long)bag);
        return false;
    }
    uint64_t keep[32], lr = c->x[30], sp = c->sp;
    memcpy(keep, c->x, sizeof keep);
    c->x[0] = bag, c->x[1] = item, c->x[2] = 1;
    rt_call_original(c, BAG_TAKE);
    bool taken = c->x[0] & 1;
    memcpy(c->x, keep, sizeof keep);
    c->x[30] = lr, c->sp = sp;
    LOG("[berry] f%llu item %u used up: %s\n", (unsigned long long)renderer_game_frame(), item, taken ? "one taken from the Bag" : "the Bag had none");
    return taken;
}
