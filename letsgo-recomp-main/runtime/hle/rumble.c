// Vibration: the game's HD rumble to the host's motors.
//
// The game mixes its vibration files in the (recompiled) SDK, which sends a VibrationValue per side to the hid service
// every few milliseconds (runtime/services/hid_set.c -> rumble_set). The UI thread takes the strongest since its last
// look (a click shorter than that interval is not lost) and drives the first of these that works:
//  1. HD: a Nintendo Switch controller SDL drives itself (HIDAPI): both bands' amplitude and frequency, per side.
//     (On Android: on USB only, with SDL's Switch hints set in runtime/nvn/vulkan/device.c; on Bluetooth it gets 2.)
//  2. Any other controller with rumble: its low- and high-frequency motors (SDL_RumbleGamepad).
//  3. Android: the device's own vibrator (DeviceVibrator.java): both bands' energy as one strength, played as the
//     motor's amplitude where it has that, else as a duty cycle. Chosen by what the motor reports, not by device.
//     Not SDL's haptic: Android files that as touch feedback, silent for who has that turned off.
// (No device frequency path: Android's frequency envelopes need API 36, not in this build's SDK, and no test device
// reports a frequency profile. A Switch controller on Bluetooth gets 2: Android's SDL reaches only USB HID devices.)
// Every command but HD's has a short length that is renewed, so nothing is left running if the loop stops.
#include <SDL3/SDL.h>
#include <math.h>
#include <string.h>
#ifdef __ANDROID__
#include <jni.h>
#endif

#include "../hle.h"
#include "../rumble.h"

#define APPLY_NS    30000000ull   // at most one new command per this (SDL's Switch driver writes no faster)
#define RENEW_NS    80000000ull   // an unchanged one is sent again after this
#define RENEW_HD_NS 50000000ull   // ... an HD one, which SDL does not refresh for us
#define LENGTH_MS   150           // how long a command lasts by itself
#define STALE_NS    200000000ull  // no value from the game for this long: silence

static SDL_SpinLock lock;
static VibrationValue latest[2], peak[2];
static bool fresh[2];
static uint64_t sample_ns;

static float amp_clamp(float a) { return isfinite(a) && a > 0 ? a > 1 ? 1 : a : 0; }
static float freq_or(float f, float d) { return isfinite(f) && f > 0 && f < 10000 ? f : d; }

void rumble_set(unsigned side, const VibrationValue *in) {
    VibrationValue v = {amp_clamp(in->amp_low), freq_or(in->freq_low, 160),
                        amp_clamp(in->amp_high), freq_or(in->freq_high, 320)};
    side &= 1;
    static int nlog;
    SDL_LockSpinlock(&lock);
    latest[side] = v;
    if (!fresh[side]) peak[side] = v;
    else {
        if (v.amp_low >= peak[side].amp_low) peak[side].amp_low = v.amp_low, peak[side].freq_low = v.freq_low;
        if (v.amp_high >= peak[side].amp_high) peak[side].amp_high = v.amp_high, peak[side].freq_high = v.freq_high;
    }
    fresh[side] = true;
    sample_ns = SDL_GetTicksNS();
    bool log = (v.amp_low > 0 || v.amp_high > 0) && nlog < 8;
    nlog += log;
    SDL_UnlockSpinlock(&lock);
    if (log) LOG("[rumble] game: side %u low %.3f @ %.0f Hz, high %.3f @ %.0f Hz\n", side, v.amp_low, v.freq_low,
                 v.amp_high, v.freq_high);
}

RT_ON_RESET(rumble_reset) {
    SDL_LockSpinlock(&lock);
    memset(latest, 0, sizeof latest);
    memset(fresh, 0, sizeof fresh);
    sample_ns = 0;
    SDL_UnlockSpinlock(&lock);
}

// ---- Switch HD rumble. Encoding: SDL's SDL_hidapi_switch.c (EncodeRumble, its amplitude tables and neutral value) and
// the table it cites (dekuNukem/Nintendo_Switch_Reverse_Engineering rumble_data_table.md).
typedef struct { Uint8 type, number, side[2][4]; } SwitchRumblePacket;  // SDL's SwitchCommonOutputPacket_t
_Static_assert(sizeof(SwitchRumblePacket) == 10, "SDL takes this size only as a rumble packet");

static int switch_amp(float a) {  // 0..100
    if (a <= 0) return 0;
    double i = a > 0.23 ? log2(a * 8.7) * 32 : a > 0.1125 ? log2(a * 17) * 16 : 15 + 4 * log2(a / 0.1125);
    int n = (int)lround(i);
    return n < 1 ? 1 : n > 100 ? 100 : n;
}
static int switch_freq(float hz, float lo, float hi) {
    return (int)lround(log2((hz < lo ? lo : hz > hi ? hi : hz) / 10.0) * 32);
}
static void switch_encode(const VibrationValue *v, Uint8 out[4]) {
    int hi = switch_amp(v->amp_high), lo = switch_amp(v->amp_low);
    if (!hi && !lo) { out[0] = 0x00, out[1] = 0x01, out[2] = 0x40, out[3] = 0x40; return; }
    int hf = (switch_freq(v->freq_high, 81.75f, 1252.57f) - 0x60) * 4;
    int lf = switch_freq(v->freq_low, 40.87f, 626.28f) - 0x40;
    out[0] = (Uint8)(hf & 0xff);
    out[1] = (Uint8)(hi * 2 | ((hf >> 8) & 1));
    out[2] = (Uint8)(lf | ((lo & 1) ? 0x80 : 0));
    out[3] = (Uint8)(0x40 + (lo >> 1));
}

static bool switch_hd(SDL_Gamepad *pad, const VibrationValue v[2]) {
    SDL_GamepadType t = SDL_GetGamepadType(pad);
    if (t != SDL_GAMEPAD_TYPE_NINTENDO_SWITCH_PRO && t != SDL_GAMEPAD_TYPE_NINTENDO_SWITCH_JOYCON_LEFT &&
        t != SDL_GAMEPAD_TYPE_NINTENDO_SWITCH_JOYCON_RIGHT)
        return false;
    // (SDL's own driver only: another one would not know this packet)
    if (SDL_GetJoystickGUID(SDL_GetGamepadJoystick(pad)).data[14] != 'h') return false;
    SwitchRumblePacket p = {0x10, 0, {{0}}};
    switch_encode(&v[0], p.side[0]);
    switch_encode(&v[1], p.side[1]);
    return SDL_SendGamepadEffect(pad, &p, sizeof p);
}

// ---- the other motors
static bool pad_motors(SDL_Gamepad *pad, float low, float high) {
    if (!SDL_GetBooleanProperty(SDL_GetGamepadProperties(pad), SDL_PROP_GAMEPAD_CAP_RUMBLE_BOOLEAN, false)) return false;
    return SDL_RumbleGamepad(pad, (Uint16)(low * 65535), (Uint16)(high * 65535), LENGTH_MS);
}

#ifdef __ANDROID__
static bool device_motor(float strength) {
    JNIEnv *env = (JNIEnv *)SDL_GetAndroidJNIEnv();
    jobject activity = (jobject)SDL_GetAndroidActivity();
    if (!env || !activity) return false;
    jclass cls = (*env)->GetObjectClass(env, activity);
    jmethodID method = (*env)->GetMethodID(env, cls, "vibrateDevice", "(FI)Z");
    bool ok = method && (*env)->CallBooleanMethod(env, activity, method, (jfloat)strength, (jint)LENGTH_MS);
    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env), ok = false;
    (*env)->DeleteLocalRef(env, cls);
    (*env)->DeleteLocalRef(env, activity);
    return ok;
}
#else
static bool device_motor(float strength) { (void)strength; return false; }
#endif

enum { OUT_NONE, OUT_HD, OUT_PAD, OUT_DEVICE };

static int drive(SDL_Gamepad *pad, const VibrationValue v[2]) {
    float low = fmaxf(v[0].amp_low, v[1].amp_low), high = fmaxf(v[0].amp_high, v[1].amp_high);
    if (pad && switch_hd(pad, v)) return OUT_HD;
    if (pad && pad_motors(pad, low, high)) return OUT_PAD;
    // One motor for both bands: their energies add (a Joy-Con's actuator plays both at once, so two half-strength
    // bands are stronger than one). The game's amplitudes are made for that actuator and a phone's motor barely moves
    // at the small ones, so they are raised; under the floor it stays off.
    float a = fminf(1, sqrtf(low * low + high * high));
    return device_motor(a < 0.02f ? 0 : powf(a, 0.7f)) ? OUT_DEVICE : OUT_NONE;
}

void rumble_ui_tick(SDL_Gamepad *pad, bool muted) {
    static VibrationValue sent[2];
    static uint64_t sent_ns;
    static SDL_JoystickID sent_pad;
    static bool active;
    static int output = OUT_NONE;
    uint64_t now = SDL_GetTicksNS();
    SDL_JoystickID id = pad ? SDL_GetGamepadID(pad) : 0;
    if (!muted && id == sent_pad && now - sent_ns < APPLY_NS) return;

    VibrationValue v[2] = {{0}};
    SDL_LockSpinlock(&lock);
    if (!muted && sample_ns && now - sample_ns < STALE_NS)
        for (int i = 0; i < 2; i++) v[i] = fresh[i] ? peak[i] : latest[i];
    fresh[0] = fresh[1] = false;
    SDL_UnlockSpinlock(&lock);

    bool on = false;
    for (int i = 0; i < 2; i++) {
        v[i].amp_low = roundf(v[i].amp_low * 32) / 32, v[i].amp_high = roundf(v[i].amp_high * 32) / 32;
        v[i].freq_low = roundf(v[i].freq_low / 5) * 5, v[i].freq_high = roundf(v[i].freq_high / 5) * 5;
        if (v[i].amp_low <= 0 && v[i].amp_high <= 0) v[i] = (VibrationValue){0, 160, 0, 320};
        else on = true;
    }
    if (!on && !active) return;
    if (on && active && id == sent_pad && !memcmp(v, sent, sizeof v) && now - sent_ns < (output == OUT_HD ? RENEW_HD_NS : RENEW_NS))
        return;
    if (id != sent_pad && output == OUT_DEVICE) device_motor(0);  // (a controller came or went)

    int to = drive(pad, v);
    if (on && to != output) {
        static const char *const names[] = {"none (nothing here can vibrate)", "Switch controller, HD rumble",
                                            "controller motors", "this device's vibrator"};
        LOG("[rumble] output: %s\n", names[to]);
        output = to;
    }
    memcpy(sent, v, sizeof v);
    sent_ns = now, sent_pad = id, active = on;
}
