package dev.lgpe.port;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.system.Os;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.WindowInsets;
import android.view.WindowInsetsController;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;

/**
 * The launcher: the game picker (GamePickerView) over the whole screen. A game is <pikachu|eevee> in the games root the
 * player chose, the device's or an SD card (GameFolders: exefs/, romfs.bin and lasgame.so built for this app's game library id), set up
 * on the device from the player's own files (SetupActivity, SetupService). The chosen one's library is staged into the
 * code cache and the game runs in GameActivity (its own process), in this task: the picker closes as it starts, so
 * the app is one screen in the recent apps, and launching it again while the game runs returns to the game.
 *
 * GPU driver: when the picker opens, the driver the game would start on is checked (VulkanCheck). One that can't run
 * the game is said on the picker, and setting a game up asks first (openSetup); Y or "GPU driver" imports a driver
 * (GpuDrivers), chosen for the next start when it can run the game.
 */
public final class GamePickerActivity extends Activity implements GamePickerView.Listener {
    /** (from SetupActivity's Play) the title to start once the picker shows */
    static final String EXTRA_PLAY = "play";
    private Intent currentGame;
    private final ExecutorService staging = Executors.newSingleThreadExecutor();
    private GamePickerView picker;
    private final List<GamePickerView.Entry> entries = new ArrayList<>();
    private File games;
    private String playWhenShown;
    private UpdatePrompt updates;
    private static boolean maliShown;  // (the warning once per process)
    private final Handler handler = new Handler(Looper.getMainLooper());
    private static final int PICK_DRIVER = 0x4347;
    private volatile VulkanCheck.Result vk;  // the driver check's latest answer (null: still running)
    private boolean importing, storageMessage;  // (storageMessage: the picker says the games' storage is out)
    private final Runnable refresh = this::refresh;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        // The launcher's icon while the game runs: the task holds the game (the picker closed as it started), and the
        // system puts a new picker on top of it - closed at once, the game shows again.
        Intent in = getIntent();
        if (!isTaskRoot() && in != null && Intent.ACTION_MAIN.equals(in.getAction()) && in.hasCategory(Intent.CATEGORY_LAUNCHER)) {
            finish();
            overridePendingTransition(0, 0);
            return;
        }
        entries.add(new GamePickerView.Entry("pikachu", "Let's Go, Pikachu!", GamePickerView.PIKACHU, 0xFFD9A400));
        entries.add(new GamePickerView.Entry("eevee", "Let's Go, Eevee!", GamePickerView.EEVEE, 0xFF9A6234));
        String last = getSharedPreferences("picker", MODE_PRIVATE).getString("last_game", "pikachu");
        int init = "eevee".equals(last) ? 1 : 0;
        picker = new GamePickerView(this, entries, init, this);
        setContentView(picker);
        fullscreen();
        playWhenShown = in != null ? in.getStringExtra(EXTRA_PLAY) : null;
        // (no update pop-up on the way into a game; installing would also end a running setup)
        updates = new UpdatePrompt(this, () -> currentGame == null && !picker.busy() && !SetupStatus.read(this).alive());
        if (playWhenShown == null && (in == null || !in.hasExtra("relaunchData"))) updates.check();
        relaunch(getIntent());
        checkGpu();
    }

    /** The driver check (VulkanCheck), then the Mali warning: whichever applies goes on the picker's message line. */
    private void checkGpu() {
        new Thread(() -> {
            VulkanCheck.Result r = VulkanCheck.forGame(this);
            vk = r;
            boolean old = r.state == VulkanCheck.State.NOT_USABLE;
            boolean mali = !old && !maliShown && GpuCheck.isMali(this);
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                if (old) picker.setMessage(r.describe() + "\nPress Y or tap GPU driver to import one that supports it.");
                else if (mali && !maliShown) {
                    maliShown = true;
                    picker.setMessage("This device has an Arm Mali GPU, which has only preliminary support:\n"
                                      + "expect bugs.");
                }
            });
        }, "lgpe-gpucheck").start();
    }

    /** The game asked to start again in a new process (GameActivity.restartProcess: a GPU driver change). */
    private void relaunch(Intent intent) {
        String data = intent != null ? intent.getStringExtra("relaunchData") : null;
        String library = intent != null ? intent.getStringExtra("relaunchLibrary") : null;
        if (data == null || library == null) return;
        intent.removeExtra("relaunchData");
        intent.removeExtra("relaunchLibrary");
        Intent play = new Intent(this, GameActivity.class);
        play.putExtra("gameData", data);
        play.putExtra("gameLibrary", library);
        currentGame = play;
        picker.setBusy(true);
        picker.setMessage("Restarting…");
        // (after the old game process is gone)
        picker.postDelayed(() -> {
            if (isDestroyed() || isFinishing()) return;
            startActivity(play);
            finish();  // (one app on screen, as choose)
            overridePendingTransition(0, 0);
        }, 900);
    }

    private void fullscreen() {
        WindowInsetsController c = getWindow().getInsetsController();
        if (c != null) {
            c.hide(WindowInsets.Type.systemBars());
            c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        fullscreen();
        games = GameFolders.gamesDir(this);
        if (!SetupStatus.read(this).alive()) {  // (never between a running install's renames)
            GameFolders.recover(this, games);
            staging.execute(() -> {  // (deleting a move's leftovers takes a while)
                GameFolders.finishPendingDelete(this);
                runOnUiThread(() -> { if (!isDestroyed() && !isFinishing()) refresh(); });
            });
        }
        picker.setBusy(importing);
        if (games == null) {
            picker.setMessage(GameFolders.needsAllFilesAccess(this)
                              ? "Cerulean needs All files access to use your folder. Allow it, or choose another storage "
                                + "location (X, then Storage)."
                              : "The storage with your games isn't available. Insert the SD card, or choose another storage "
                                + "location (X, then Storage).");
            storageMessage = true;
        } else if (storageMessage) {
            picker.setMessage(null);
            storageMessage = false;
        }
        refresh();
        picker.requestFocus();
        if (playWhenShown != null) {
            String key = playWhenShown;
            playWhenShown = null;
            for (GamePickerView.Entry e : entries) if (e.key.equals(key)) onChosen(e);
        }
        updates.onResume();  // (after the lines above: not while a game is starting)
    }

    @Override
    protected void onPause() {
        handler.removeCallbacks(refresh);
        if (updates != null) updates.onPause();
        super.onPause();
    }

    /** The slices' lines: installed, to set up, to update, or the setup running for it (again every second then). */
    private void refresh() {
        handler.removeCallbacks(refresh);
        String mod = activeKnownMod();
        SetupStatus setup = SetupStatus.read(this);
        boolean running = setup.alive();
        for (GamePickerView.Entry e : entries) {
            GameFolders.State st = games != null ? GameFolders.state(new File(games, e.key)) : GameFolders.State.MISSING;
            e.installed = st == GameFolders.State.READY;
            if (games == null) e.subtitle = "Storage not available";
            else if (running && e.key.equals(setup.title))
                e.subtitle = String.format(Locale.ROOT, "Setting up… %d%%", (int) (setup.progress * 100));
            else if (st == GameFolders.State.MISSING) e.subtitle = "Not set up: press to set it up";
            else if (st == GameFolders.State.NEEDS_BUILD) e.subtitle = "Needs an update for this version";
            else if (mod != null) e.subtitle = e.emblem == GamePickerView.PIKACHU ? "Polished Pikachu" : "Enhanced Eevee";
            else e.subtitle = null;
        }
        picker.invalidate();
        if (running) handler.postDelayed(refresh, 1000);
    }

    /** The supported data hack, when it's installed and on (larecomp.ini "mod", written by the sidebar), else null. */
    private String activeKnownMod() {
        String id = ModImporter.KNOWN[0].id;
        if (!new File(ModImporter.modsDir(this), id + "/romfs").isDirectory()) return null;
        return ModImporter.active(this).contains(id) ? id : null;
    }

    @Override
    public void onLicenses() { Licenses.show(this); }

    @Override
    public void onSetup(GamePickerView.Entry e) {
        openSetup(new Intent(this, SetupActivity.class).putExtra(SetupActivity.EXTRA_TITLE, e.key));
    }

    /**
     * Every way into the setup: when the driver check found the GPU's driver can't run the game, the player hears it
     * first and may import a driver, or set the game up anyway (the game's own check at start stays the authority).
     * Not while a setup runs (its screen shows that one).
     */
    private void openSetup(Intent setup) {
        VulkanCheck.Result r = vk;
        if (r == null || r.state != VulkanCheck.State.NOT_USABLE || SetupStatus.read(this).alive()) {
            startActivity(setup);
            return;
        }
        new android.app.AlertDialog.Builder(this)
            .setTitle("GPU driver")
            .setMessage(r.describe().replace("\n", " ") + "\n\nThe game can be set up anyway, but it won't start until a driver "
                        + "that supports Vulkan 1.3 is imported (Y, or GPU driver on this screen).")
            .setPositiveButton("Import a driver", (d, w) -> onDriver())
            .setNegativeButton("Set up anyway", (d, w) -> startActivity(setup))
            .setNeutralButton("Cancel", null)
            .show();
    }

    @Override
    public void onDriver() {
        if (importing) return;
        if (SetupStatus.gameRunning(this)) {
            picker.setMessage("Close the game first:\nits driver is chosen when it starts (or use its sidebar).");
            return;
        }
        try {
            startActivityForResult(GpuDrivers.zipPicker(), PICK_DRIVER);
        } catch (android.content.ActivityNotFoundException ex) {
            picker.setMessage("No file picker on this device.");
        }
    }

    // A driver package chosen (onDriver): imported, checked, and chosen for the next start when it can run the game.
    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode != PICK_DRIVER) { super.onActivityResult(requestCode, resultCode, data); return; }
        android.net.Uri uri = resultCode == RESULT_OK && data != null ? data.getData() : null;
        if (uri == null) return;
        importing = true;
        picker.setBusy(true);
        picker.setMessage("Importing the driver…");
        new Thread(() -> {
            GpuDrivers.Result r = GpuDrivers.importZip(this, uri);
            String msg;
            if (!r.ok) msg = r.message;
            else {
                VulkanCheck.Result c = VulkanCheck.probe(this, r.id);
                if (c.state == VulkanCheck.State.NOT_USABLE)
                    msg = r.name + " was imported, but it can't run the game\n(" + c.gpu + ", Vulkan " + c.at + "). The driver in use stays chosen.";
                else if (SetupStatus.gameRunning(this) || !GpuDrivers.choose(this, r.id))
                    msg = r.name + " was imported.\nChoose it in the game's sidebar (GPU DRIVER).";
                else
                    msg = r.name + " was imported and is chosen for the next start."
                          + (c.state == VulkanCheck.State.UNKNOWN ? "\n(It couldn't be checked here: if it fails, the game uses the system driver.)" : "");
            }
            VulkanCheck.forget(this);
            VulkanCheck.Result now = VulkanCheck.forGame(this);
            vk = now;
            String text = now.state == VulkanCheck.State.NOT_USABLE ? msg + "\n" + now.describe() : msg;
            runOnUiThread(() -> {
                importing = false;
                if (isDestroyed()) return;
                picker.setBusy(false);
                picker.setMessage(text);
            });
        }, "lgpe-driverimport").start();
    }

    @Override
    public void onChosen(GamePickerView.Entry e) {
        if (games == null) { onSetup(e); return; }  // (its screen offers the storage choice only)
        File game = new File(games, e.key);
        getSharedPreferences("picker", MODE_PRIVATE).edit().putString("last_game", e.key).apply();
        if (currentGame != null && game.getAbsolutePath().equals(currentGame.getStringExtra("gameData"))) {
            startActivity(currentGame);
            return;
        }
        // (the game doesn't run while a setup does: it would compete for the CPU and the shader cache)
        if (SetupStatus.read(this).alive()) { onSetup(e); return; }
        GameFolders.State st = GameFolders.state(game);
        if (st == GameFolders.State.MISSING) { onSetup(e); return; }
        if (st == GameFolders.State.NEEDS_BUILD || !GameFolders.upToDate(this, game)) {
            // (a new version of the app: the game code may need building again, the shader cache filling)
            openSetup(new Intent(this, SetupActivity.class).putExtra(SetupActivity.EXTRA_TITLE, e.key)
                          .putExtra(SetupActivity.EXTRA_UPDATE, true));
            return;
        }
        picker.setBusy(true);
        picker.setMessage("Starting " + e.title + "…");
        File library = new File(game, "lasgame.so");
        staging.execute(() -> {
            try {
                File staged = stageLibrary(e.key, library);
                runOnUiThread(() -> {
                    if (isDestroyed() || isFinishing()) return;
                    Intent play = new Intent(this, GameActivity.class);
                    play.putExtra("gameData", game.getAbsolutePath());
                    play.putExtra("gameLibrary", staged.getAbsolutePath());
                    currentGame = play;
                    startActivity(play);
                    // (one app on screen: the game takes the picker's place in its task, and the launcher's icon
                    // brings the game back while it runs)
                    finish();
                    overridePendingTransition(0, 0);
                });
            } catch (Exception ex) {
                runOnUiThread(() -> {
                    if (isDestroyed() || isFinishing()) return;
                    picker.setBusy(false);
                    picker.setMessage("Could not prepare the game library.\n" + ex.getMessage());
                });
            }
        });
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        if (picker != null && picker.key(e)) return true;
        return super.dispatchKeyEvent(e);
    }

    @Override
    public boolean dispatchGenericMotionEvent(MotionEvent ev) {
        if (picker != null && picker.motion(ev)) return true;
        return super.dispatchGenericMotionEvent(ev);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (intent.hasExtra("relaunchData")) { relaunch(intent); return; }
        if (intent.hasExtra(EXTRA_PLAY)) { playWhenShown = intent.getStringExtra(EXTRA_PLAY); return; }  // (onResume follows)
        if (currentGame != null && Intent.ACTION_MAIN.equals(intent.getAction())) {
            startActivity(currentGame);
        }
    }

    private File stageLibrary(String key, File source) throws Exception {
        File directory = new File(getCodeCacheDir(), key);
        if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("Cannot create " + directory);
        File target = new File(directory, "lasgame.so");
        File temporary = File.createTempFile("lasgame-", ".so", directory);
        try {
            Files.copy(source.toPath(), temporary.toPath(), StandardCopyOption.REPLACE_EXISTING);
            Os.chmod(temporary.getAbsolutePath(), 0444);
            Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE,
                       StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary.toPath());
        }
        return target;
    }

    @Override
    protected void onDestroy() {
        staging.shutdown();
        if (updates != null) updates.onDestroy();
        handler.removeCallbacks(refresh);
        super.onDestroy();
    }
}
