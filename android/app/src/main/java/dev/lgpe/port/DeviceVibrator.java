package dev.lgpe.port;

import android.content.Context;
import android.media.AudioAttributes;
import android.os.Build;
import android.os.SystemClock;
import android.os.VibrationAttributes;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;

/**
 * The game's rumble on this device's own motor, rendered for what the motor can do (runtime/hle/rumble.c sends the
 * strength, the game's two bands already mixed). Played as media vibration, not touch feedback, which has its own
 * system switch.
 *  - Amplitude control: the strength as the motor's amplitude.
 *  - On / off only: the strength as a duty cycle (on for a share of every PERIOD_MS), so a light rumble is not a full
 *    buzz. The pattern's phase follows the clock, so the command renewed every few tens of ms continues it instead of
 *    restarting it.
 * debug.lgpe.vibonoff=1 (read once per activity) treats an amplitude motor as on / off, to test that path.
 */
final class DeviceVibrator {
    private static final int PERIOD_MS = 40, STEP_MS = 10;  // duty cycle: on for 10, 20 or 30 of every 40 ms (or all)

    private final Vibrator vibrator;
    private final boolean amplitude;

    DeviceVibrator(Context context) {
        vibrator = defaultVibrator(context);
        amplitude = vibrator.hasAmplitudeControl() && !"1".equals(GpuCheck.property("debug.lgpe.vibonoff"));
    }

    // VibratorManager is Android 12's; below it the one Vibrator service is the device's motor.
    private static Vibrator defaultVibrator(Context context) {
        if (Build.VERSION.SDK_INT >= 31) return context.getSystemService(VibratorManager.class).getDefaultVibrator();
        return (Vibrator) context.getSystemService(Context.VIBRATOR_SERVICE);
    }

    /** strength 0..1 for ms (0 stops it). False: nothing here can vibrate. */
    boolean play(float strength, int ms) {
        if (!vibrator.hasVibrator()) return false;
        strength = Math.min(strength, 1);
        if (!(strength > 0) || ms <= 0) { vibrator.cancel(); return true; }
        if (amplitude) {
            vibrate(VibrationEffect.createOneShot(ms, Math.max(1, Math.round(strength * 255))));
            return true;
        }
        int on = Math.max(STEP_MS, Math.round(strength * (PERIOD_MS / STEP_MS)) * STEP_MS);
        vibrate(on >= PERIOD_MS ? VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE)
                                : VibrationEffect.createWaveform(dutyTimings(on, ms), -1));
        return true;
    }

    // Media vibration (not touch feedback, which has its own system switch). The attributes are Android 13's;
    // below it the same usage is given as audio attributes.
    private void vibrate(VibrationEffect effect) {
        if (Build.VERSION.SDK_INT >= 33) {
            vibrator.vibrate(effect, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_MEDIA));
        } else {
            vibrator.vibrate(effect, new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build());
        }
    }

    // createWaveform's timings: off, on, off, on... (ms), for ms in all, starting where the clock is in the period.
    private static long[] dutyTimings(int on, int ms) {
        long[] t = new long[2 * (ms / PERIOD_MS + 3)];
        int n = 0, left = ms, at = (int) (SystemClock.uptimeMillis() % PERIOD_MS);
        // (each period: on for [0, on), off for [on, PERIOD_MS))
        int first = at < on ? 0 : Math.min(PERIOD_MS - at, left);  // the rest of this period's off part, if in it
        t[n++] = first;
        left -= first;
        if (at >= on) at = 0;
        while (left > 0) {
            int run = Math.min(on - at, left);
            t[n++] = run;
            left -= run;
            int off = Math.min(PERIOD_MS - on, left);
            t[n++] = off;
            left -= off;
            at = 0;
        }
        return java.util.Arrays.copyOf(t, n);
    }
}
