package dev.lgpe.port;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.os.Build;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/**
 * Whether the Vulkan driver the game would start on can run it, asked before a game is set up (GamePickerActivity).
 * The probe program liblgpe-vkprobe.so (android/native/vkprobe.c) applies the game's own rule (runtime/nvn/vulkan/
 * vkcheck.c) in a process of its own, with a time limit, so a driver that crashes or hangs while asked costs only that
 * process. As the game does: the chosen custom driver (larecomp.ini gpu_driver) first, then the system driver when
 * the custom one can't run the game.
 * A probe that crashes, times out or can't tell gives UNKNOWN, which never warns or blocks: the game's own check at
 * start (device.c too_old_message) stays the authority. Results are remembered per system build, app version, chosen
 * driver and test switch (debug.lgpe.vkapi). Blocking: call it off the UI thread.
 */
final class VulkanCheck {
    enum State { USABLE, NOT_USABLE, UNKNOWN }

    static final class Result {
        State state = State.UNKNOWN;
        String gpu = "", api = "", at = "", missing = "", error = "";
        String customFailed = "";  // the chosen custom driver, when it couldn't run the game and the system one was asked

        /** For the player: why the game can't run on this driver (NOT_USABLE). Short lines (the picker's message). */
        String describe() {
            String head = at.compareTo("1.3") >= 0 ? "This GPU's driver lacks features the game needs\n(" + gpu + ", Vulkan " + api + ")."
                                                     : "This GPU's driver only supports Vulkan " + at + "\n(" + gpu + "): the game needs Vulkan 1.3.";
            return head + (customFailed.isEmpty() ? "" : "\nThe chosen driver (" + customFailed + ") didn't work either.");
        }
    }

    private static final long TIMEOUT_S = 15;

    /** The driver the game would start on, or the system one when the chosen driver can't run it (remembered). */
    static Result forGame(Context ctx) {
        String chosen = GpuDrivers.chosen(ctx);
        if (chosen.isEmpty() || !new File(GpuDrivers.dir(ctx), chosen).isDirectory()) chosen = "";
        SharedPreferences prefs = ctx.getSharedPreferences("vulkan", Context.MODE_PRIVATE);
        String key = Build.FINGERPRINT + "|" + appVersion(ctx) + "|" + chosen + "|" + GpuCheck.property("debug.lgpe.vkapi");
        Result r = decode(prefs.getString(key, null));
        if (r != null) return r;
        r = probe(ctx, chosen);
        // A chosen driver that can't run the game: the game falls back to the system driver, so its answer. One the probe
        // couldn't tell about (it didn't load there, the probe crashed or hung) stays UNKNOWN: no warning.
        if (!chosen.isEmpty() && r.state == State.NOT_USABLE) {
            Result sys = probe(ctx, "");
            sys.customFailed = chosen;
            r = sys;
        }
        android.util.Log.i("LGPE", "Vulkan check: " + r.state + " " + r.gpu + " " + r.api + " at " + r.at
                                       + (r.missing.isEmpty() ? "" : " missing " + r.missing) + (r.error.isEmpty() ? "" : " (" + r.error + ")"));
        if (r.state != State.UNKNOWN) prefs.edit().clear().putString(key, encode(r)).apply();  // (one entry: the latest)
        return r;
    }

    /** Forgets the remembered result (a driver imported or chosen). */
    static void forget(Context ctx) { ctx.getSharedPreferences("vulkan", Context.MODE_PRIVATE).edit().clear().apply(); }

    /** One driver: "" = the system's, else a folder of gpu_drivers. */
    static Result probe(Context ctx, String driver) {
        Result r = new Result();
        File program = new File(ctx.getApplicationInfo().nativeLibraryDir, "liblgpe-vkprobe.so");
        if (!program.isFile()) { r.error = "no probe program"; return r; }
        ProcessBuilder pb = driver.isEmpty() ? new ProcessBuilder(program.getAbsolutePath())
                                             : new ProcessBuilder(program.getAbsolutePath(), new File(GpuDrivers.dir(ctx), driver).getAbsolutePath() + "/");
        pb.environment().put("LD_LIBRARY_PATH", ctx.getApplicationInfo().nativeLibraryDir);
        pb.redirectErrorStream(true);
        Process p = null;
        try {
            p = pb.start();
            StringBuilder out = new StringBuilder();
            Process proc = p;
            Thread reader = new Thread(() -> {
                try (BufferedReader in = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                    for (String l; (l = in.readLine()) != null && out.length() < 8192; ) synchronized (out) { out.append(l).append('\n'); }
                } catch (Exception ignored) {
                    // (the process was ended: what was read so far stands)
                }
            }, "lgpe-vkprobe-out");
            reader.start();
            if (!p.waitFor(TIMEOUT_S, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                r.error = "no answer in " + TIMEOUT_S + " s";
                return r;
            }
            reader.join(2000);
            String text;
            synchronized (out) { text = out.toString(); }
            for (String l : text.split("\n")) {
                int sp = l.indexOf(' ');
                String k = sp > 0 ? l.substring(0, sp) : l, v = sp > 0 ? l.substring(sp + 1).trim() : "";
                switch (k) {
                case "gpu": r.gpu = v; break;
                case "api": r.api = v; break;
                case "at": r.at = v; break;
                case "missing": r.missing = v; break;
                case "error": r.error = v; break;
                case "usable": r.state = "1".equals(v) ? State.USABLE : State.NOT_USABLE; break;
                default: break;
                }
            }
            if (p.exitValue() != 0) {
                r.state = State.UNKNOWN;
                if (r.error.isEmpty()) r.error = "the probe ended with " + p.exitValue();
            }
        } catch (Exception e) {
            if (p != null) p.destroyForcibly();
            r.state = State.UNKNOWN;
            r.error = String.valueOf(e.getMessage());
        }
        android.util.Log.i("LGPE", "Vulkan probe " + (driver.isEmpty() ? "(system)" : driver) + ": " + r.state + " " + r.gpu + " "
                                       + r.api + " at " + r.at + (r.error.isEmpty() ? "" : " (" + r.error + ")"));
        return r;
    }

    private static String appVersion(Context ctx) {
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            return pi.getLongVersionCode() + "/" + pi.lastUpdateTime;
        } catch (Exception e) {
            return "?";
        }
    }

    private static String encode(Result r) {
        return r.state + "\n" + r.gpu + "\n" + r.api + "\n" + r.at + "\n" + r.missing + "\n" + r.customFailed;
    }

    private static Result decode(String s) {
        if (s == null) return null;
        String[] f = s.split("\n", -1);
        if (f.length < 6) return null;
        Result r = new Result();
        try { r.state = State.valueOf(f[0]); } catch (IllegalArgumentException e) { return null; }
        r.gpu = f[1]; r.api = f[2]; r.at = f[3]; r.missing = f[4]; r.customFailed = f[5];
        return r;
    }
}
