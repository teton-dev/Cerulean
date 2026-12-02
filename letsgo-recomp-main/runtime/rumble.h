// Vibration: the game's HD rumble values to the host's motors (runtime/hle/rumble.c).
#pragma once
#include <stdbool.h>
#include <SDL3/SDL_gamepad.h>

// nn::hid::VibrationDeviceHandle as runtime/hle/input.c makes it: bit 0 is the side (0 left, 1 right).
#define VIBRATION_HANDLE_SIDE(h) ((h) & 1u)

// nn::hid::VibrationValue: two bands, each an amplitude (0..1) and a frequency (Hz).
typedef struct { float amp_low, freq_low, amp_high, freq_high; } VibrationValue;
_Static_assert(sizeof(VibrationValue) == 16, "nn::hid::VibrationValue");

// The game's newest value for one side (any thread: runtime/services/hid_set.c).
void rumble_set(unsigned side, const VibrationValue *v);
// UI thread, every loop: drives the motors. pad: a controller with motors of its own, or NULL. muted: everything off now.
void rumble_ui_tick(SDL_Gamepad *pad, bool muted);
