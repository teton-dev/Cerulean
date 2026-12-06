package dev.lgpe.port;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ShortcutInfo;
import android.content.pm.ShortcutManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.Icon;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.system.Os;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;

/**
 * The launcher: the game picker. The games are Switch cartridges in a row (CartStage, ported from Twinleaf, the BDSP
 * port): Let's Go, Pikachu! and Let's Go, Eevee!, and, when the supported data hack (ModImporter.KNOWN[0]) is
 * imported, Polished Pikachu and Enhanced Eevee. A mod cart is its title with the hack on (and so its own save); the
 * plain cart is the title with it off. Beside the carts is EmblemDS's list (CartList): a strip of the carts, a note,
 * and the chosen cart's lines: Play (or set its game up), a home-screen shortcut, save data, the games' storage (the
 * microSD card), mods, setup, a GPU driver, the licenses. Left / right or a swipe choose the cart, up / down the line,
 * A or a tap uses it; a tap on the chosen cart starts it.
 *
 * A game is <pikachu|eevee> in the games root the player chose, the device's or an SD card (GameFolders: exefs/,
 * romfs.bin and lasgame.so built for this app's game library id), set up on the device from the player's own files
 * (SetupActivity, SetupService). The chosen one's library is staged into the code cache and the game runs in
 * GameActivity (its own process), in this task: the picker closes as it starts, so the app is one screen in the recent
 * apps, and launching it again while the game runs returns to the game.
 *
 * GPU driver: when the picker opens, the driver the game would start on is checked (VulkanCheck). One that can't run
 * the game is said on the picker, and setting a game up asks first (openSetup); the list's "Import a GPU driver" imports a driver
 * (GpuDrivers), chosen for the next start when it can run the game.
 */
public final class GamePickerActivity extends Activity implements CartStage.Listener {
    /** A title ("pikachu" / "eevee") to start once the picker shows, with the mod list as it is: SetupActivity's Play,
     *  tools/dev.py launch. Its cart is the one that list makes it. */
    static final String EXTRA_PLAY = "play";
    /** A cart (Cart.key) to start once the picker shows: home-screen shortcuts. Switches the data hack for it. */
    static final String EXTRA_CART = "cart";
    /** A game starts this long after it is chosen, even if the stage never reports its cart seated. */
    private static final int SEAT_TIMEOUT_MS = 1200;
    private static final int PICK_DRIVER = 0x4347;
    private static final String PREFS = "picker", LAST_CART = "last_cart", LAST_GAME = "last_game";

    /** One cart of the row: a title with the data hack on (mod) or off. */
    private static final class Cart {
        final String key, game, title;
        final boolean mod;
        final int color, emblem;
        final Bitmap art, backdrop;
        GameFolders.State state = GameFolders.State.MISSING;
        String status;              // under the title: what's missing, the setup's progress
        Bitmap label;
        boolean labelInstalled;     // what the label was drawn for (faded when not set up)

        Cart(String key, String game, String title, boolean mod, int color, int emblem) {
            this.key = key;
            this.game = game;
            this.title = title;
            this.mod = mod;
            this.color = color;
            this.emblem = emblem;
            art = CartLabel.art(emblem, color);
            backdrop = CartLabel.backdrop(art, color);
        }

        boolean installed() { return state == GameFolders.State.READY; }
    }

    private Intent currentGame;
    private final ExecutorService staging = Executors.newSingleThreadExecutor();
    private final Cart[] all = new Cart[4];
    private final List<Cart> carts = new ArrayList<>();  // the row: all but the mod carts when the hack isn't imported
    private int chosen = -1;
    private File games;
    private String playWhenShown, cartWhenShown;
    private UpdatePrompt updates;
    private static boolean maliShown;  // (the warning once per process)
    private final Handler handler = new Handler(Looper.getMainLooper());
    private volatile VulkanCheck.Result vk;  // the driver check's latest answer (null: still running)
    private boolean importing, storageMessage, busy, starting, stickHeld, stickHeldY, resumed;
    private final Runnable refresh = this::refresh;

    private CartStage stage;  // null when the cart model cannot be read: the rest works without it
    private View logoPanel;  // the chosen cart's title logo above the stage (null without a stage)
    private ImageView logo;
    private String logoShown;  // the file on show, null for none
    private final Glass.Ground ground = new Glass.Ground();
    private CartList list;
    private String message;    // the picker's own line (the GPU check, starting, storage) above the cart's status
    private String listShows;  // what the list was last filled for (refresh runs every second: only a change refills)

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
        all[0] = new Cart("pikachu", "pikachu", "Let's Go, Pikachu!", false, 0xFFD9A400, CartLabel.PIKACHU);
        all[1] = new Cart("eevee", "eevee", "Let's Go, Eevee!", false, 0xFF9A6234, CartLabel.EEVEE);
        all[2] = new Cart("polished-pikachu", "pikachu", "Polished Pikachu", true, 0xFFB8441F, CartLabel.PIKACHU);
        all[3] = new Cart("enhanced-eevee", "eevee", "Enhanced Eevee", true, 0xFF5E3F8F, CartLabel.EEVEE);
        Immersive.apply(getWindow());
        setContentView(buildPicker());
        playWhenShown = in != null ? in.getStringExtra(EXTRA_PLAY) : null;
        cartWhenShown = in != null ? in.getStringExtra(EXTRA_CART) : null;
        games = GameFolders.gamesDir(this);  // (the labels drawn once for what is installed: onResume reads it again)
        refresh();
        choose(Math.max(0, indexOf(lastCart())));
        // (no update pop-up on the way into a game; installing would also end a running setup)
        updates = new UpdatePrompt(this, () -> currentGame == null && !busy && !starting && !SetupStatus.read(this).alive()
                                                && !list.asking());
        if (playWhenShown == null && cartWhenShown == null && (in == null || !in.hasExtra("relaunchData"))) updates.check();
        relaunch(getIntent());
        checkGpu();
    }

    /** The last cart started (before the carts: "last_game", a title). */
    private String lastCart() {
        android.content.SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
        return p.getString(LAST_CART, p.getString(LAST_GAME, "pikachu"));
    }

    private void setLastCart(String key) { getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(LAST_CART, key).apply(); }

    /** The driver check (VulkanCheck), then the Mali warning: whichever applies goes on the picker's message line. */
    private void checkGpu() {
        new Thread(() -> {
            VulkanCheck.Result r = VulkanCheck.forGame(this);
            vk = r;
            boolean old = r.state == VulkanCheck.State.NOT_USABLE;
            boolean mali = !old && !maliShown && GpuCheck.isMali(this);
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                if (old) setMessage(r.describe() + "\nImport a GPU driver (beside the carts): one that supports it.");
                else if (mali && !maliShown) {
                    maliShown = true;
                    setMessage("This device has an Arm Mali GPU, which has only preliminary support: expect bugs.");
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
        setBusy(true);
        setMessage("Restarting…");
        // (after the old game process is gone)
        handler.postDelayed(() -> {
            if (isDestroyed() || isFinishing()) return;
            startActivity(play);
            finish();  // (one app on screen, as choose)
            overridePendingTransition(0, 0);
        }, 900);
    }

    /** Repairs an interrupted install or move and deletes a move's leftovers, unless a setup or move holds the storage. */
    private void tidyStorage() {
        try (GameFolders.StorageLock held = GameFolders.tryLockStorage(this)) {
            if (held == null) return;  // (the setup or move holding it does this itself: SetupService)
            GameFolders.recover(this, GameFolders.gamesDir(this));
            GameFolders.finishPendingDelete(this);
        } catch (IOException e) {
            android.util.Log.w("LGPE", "storage: tidy-up: " + e);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        Immersive.apply(getWindow());
        if (stage != null) stage.onResume();
        games = GameFolders.gamesDir(this);
        staging.execute(() -> {  // (off the main thread: repairs and a move's leftovers take a while)
            tidyStorage();
            runOnUiThread(() -> { if (!isDestroyed() && !isFinishing()) refresh(); });
        });
        setBusy(importing);
        if (games == null) {
            setMessage(GameFolders.needsAllFilesAccess(this)
                       ? "Cerulean needs All files access to use your folder. Allow it, or choose another storage "
                         + "location (Game storage, beside the carts)."
                       : "The storage with your games isn't available. Insert the SD card, or choose another storage "
                         + "location (Game storage, beside the carts).");
            storageMessage = true;
        } else if (storageMessage) {
            setMessage(null);
            storageMessage = false;
        }
        refresh();
        if (cartWhenShown != null) {
            String key = cartWhenShown;
            cartWhenShown = null;
            playWhenShown = null;
            int i = indexOf(key);
            if (i < 0) setMessage(key.equals(all[2].key) || key.equals(all[3].key)
                                  ? ModImporter.KNOWN[0].name + " isn't imported any more: import it in the game's sidebar."
                                  : "That game isn't in Cerulean.");
            else { choose(i); play(carts.get(i), true); }
        } else if (playWhenShown != null) {
            String key = playWhenShown;
            playWhenShown = null;
            Cart c = cartFor(key);
            if (c != null) { choose(carts.indexOf(c)); play(c, false); }
        }
        updates.onResume();  // (after the lines above: not while a game is starting)
    }

    @Override
    protected void onPause() {
        resumed = false;
        handler.removeCallbacks(refresh);
        if (stage != null) stage.onPause();
        if (updates != null) updates.onPause();
        super.onPause();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) Immersive.apply(getWindow());
    }

    // ------------------------------------------------------------------ the carts

    private boolean hackImported() {
        return new File(ModImporter.modsDir(this), ModImporter.KNOWN[0].id + "/romfs").isDirectory();
    }

    private static boolean hackOn(Context c) { return ModImporter.active(c).contains(ModImporter.KNOWN[0].id); }

    private int indexOf(String key) {
        for (int i = 0; i < carts.size(); i++) if (carts.get(i).key.equals(key)) return i;
        return -1;
    }

    /** A title's cart for the mod list as it is (EXTRA_PLAY), or null for no such title. */
    private Cart cartFor(String game) {
        boolean mod = hackImported() && hackOn(this);
        for (Cart c : carts) if (c.game.equals(game) && c.mod == mod) return c;
        return null;
    }

    private Cart cart() { return carts.get(chosen); }

    /** The carts' states and lines: installed, to set up, to update, or the setup running for it (again every second then). */
    private void refresh() {
        handler.removeCallbacks(refresh);
        String keep = chosen >= 0 && chosen < carts.size() ? cart().key : null;
        boolean hack = hackImported();
        List<Cart> row = new ArrayList<>();
        for (Cart c : all) if (!c.mod || hack) row.add(c);
        boolean changed = !row.equals(carts);
        SetupStatus setup = SetupStatus.read(this);
        boolean running = setup.alive();
        float aspect = stage != null ? stage.labelAspect() : 0.75f;
        for (Cart c : row) {
            c.state = games != null ? GameFolders.state(new File(games, c.game)) : GameFolders.State.MISSING;
            if (games == null) c.status = "Storage not available";
            else if (running && c.game.equals(setup.title))
                c.status = String.format(Locale.ROOT, "Setting up… %d%%", (int) (setup.progress * 100));
            else if (c.state == GameFolders.State.MISSING) c.status = "Not set up. You need your own copy of the game.";
            else if (c.state == GameFolders.State.NEEDS_BUILD) c.status = "Needs an update for this version of Cerulean";
            else if (c.mod) c.status = ModImporter.KNOWN[0].name + " by " + ModImporter.KNOWN[0].author + ". Its own save.";
            else c.status = "Version 1.0.0";
            if (c.label == null || c.labelInstalled != c.installed()) {
                c.label = CartLabel.draw(c.title, cartArt(c), c.color, c.mod, c.installed(), aspect);
                c.labelInstalled = c.installed();
                changed = true;
            }
        }
        if (changed) {
            carts.clear();
            carts.addAll(row);
            int at = keep != null ? Math.max(0, indexOf(keep)) : 0;
            if (stage != null) {
                List<CartStage.Card> cards = new ArrayList<>();
                for (Cart c : carts) cards.add(new CartStage.Card(c.key, c.label));
                stage.setCarts(cards, at);
            }
            chosen = at;
        }
        if (chosen >= 0) showChosen();
        if (running) handler.postDelayed(refresh, 1000);
    }

    private void choose(int index) {
        index = Math.max(0, Math.min(index, carts.size() - 1));
        if (index == chosen || starting || busy) return;
        chosen = index;
        if (stage != null) stage.choose(index);
        if (!storageMessage) setMessage(null);
        showChosen();
    }

    /** The chosen cart's backdrop and list. The list is filled again only when what it shows changed. */
    private void showChosen() {
        if (chosen < 0) return;
        Cart c = cart();
        ground.set(c.backdrop);
        showLogo(c);
        String shows = c.key + "|" + carts.size() + "|" + c.state + "|" + c.status + "|" + games + "|" + message
                       + "|" + ModImporter.installed(this).isEmpty();
        if (shows.equals(listShows)) return;
        boolean sameCart = listShows != null && listShows.startsWith(c.key + "|");
        if (sameCart && list.asking()) return;  // (the question stays until it is answered)
        listShows = shows;
        list.refill(sameCart);
    }

    private void setMessage(String m) {
        message = m;
        showChosen();
    }

    private void setBusy(boolean b) { busy = b; }

    // ------------------------------------------------------------------ starting a cart

    /** A or a tap on the chosen cart or its button. */
    private void primary() {
        if (busy || starting || carts.isEmpty()) return;
        play(cart(), true);
    }

    /**
     * Starts a cart (or sets its game up, or updates it). mods: switch the data hack on or off for it first (a cart
     * the player chose); false for EXTRA_PLAY, whose cart is the one the mod list already makes.
     */
    private void play(Cart c, boolean mods) {
        if (games == null) { onSetup(c); return; }  // (its screen offers the storage choice only)
        File game = new File(games, c.game);
        if (currentGame != null && game.getAbsolutePath().equals(currentGame.getStringExtra("gameData"))) {
            startActivity(currentGame);
            return;
        }
        // A game's screen is open (this picker came over it, from a home-screen shortcut): the same cart goes back
        // to it; another needs it closed first (its files, save and mod list are in use)
        if (gameOpen()) {
            if (c.key.equals(lastCart())) backToGame();
            else new AlertDialog.Builder(this, R.style.GlassDialog)
                .setTitle("A game is running")
                .setMessage("Close it first to start " + c.title + ": swipe Cerulean away in the recent apps, then start "
                            + c.title + " again. Unsaved progress is lost when a game is closed.")
                .setPositiveButton("Back to the game", (d, w) -> backToGame())
                .setNegativeButton("Cancel", null).show();
            return;
        }
        // (the game doesn't run while a setup does: it would compete for the CPU and the shader cache)
        if (SetupStatus.read(this).alive()) { onSetup(c); return; }
        GameFolders.State st = GameFolders.state(game);
        if (st == GameFolders.State.MISSING) { onSetup(c); return; }
        if (st == GameFolders.State.NEEDS_BUILD || !GameFolders.upToDate(this, game)) {
            // (a new version of the app: the game code may need building again, the shader cache filling)
            openSetup(setupFor(c).putExtra(SetupActivity.EXTRA_UPDATE, true));
            return;
        }
        if (mods) {
            String problem = switchHack(c);
            if (problem != null) { setMessage(problem); return; }
        }
        setLastCart(c.key);
        setBusy(true);
        starting = true;
        setMessage("Starting " + c.title + "…");
        // At once, side by side: the cart is pushed down out of sight (CartStage.seat) and the game's library is
        // staged; the game opens when both are done (launchWhenReady)
        Launch launch = this.launch = new Launch();
        if (stage == null || !resumed) launch.cartGone = true;
        else {
            Runnable gone = () -> { launch.cartGone = true; launchWhenReady(launch); };
            stage.seat(gone);
            handler.postDelayed(gone, SEAT_TIMEOUT_MS);  // (the stage reports only while it draws)
        }
        File library = new File(game, "lasgame.so");
        staging.execute(() -> {
            try {
                File staged = stageLibrary(c.game, library);
                runOnUiThread(() -> {
                    Intent play = new Intent(this, GameActivity.class);
                    play.putExtra("gameData", game.getAbsolutePath());
                    play.putExtra("gameLibrary", staged.getAbsolutePath());
                    launch.game = play;
                    launchWhenReady(launch);
                });
            } catch (Exception ex) {
                runOnUiThread(() -> {
                    if (isDestroyed() || isFinishing() || this.launch != launch) return;
                    this.launch = null;
                    if (stage != null) stage.unseat();
                    starting = false;
                    setBusy(false);
                    setMessage("Could not prepare the game library.\n" + ex.getMessage());
                });
            }
        });
    }

    /** A cart being started: its game (once staged) and whether its cart is out of sight yet. Main thread only. */
    private static final class Launch {
        Intent game;
        boolean cartGone, done;
    }

    private Launch launch;

    /** The game opens once its library is staged and its cart has gone down, fading in over the picker. */
    private void launchWhenReady(Launch l) {
        if (l.done || l.game == null || !l.cartGone || l != launch || isFinishing() || isDestroyed()) return;
        l.done = true;
        currentGame = l.game;
        startActivity(l.game);
        if (stage != null) stage.release();
        // (one app on screen: the game takes the picker's place in its task, and the launcher's icon brings the
        // game back while it runs)
        finish();
        overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out);
    }

    /**
     * The data hack on for a mod cart, off for a plain one, in larecomp.ini's mod list (the one the runtime reads at
     * start; other mods keep their places, as the sidebar's switch does). Null when it's as wanted, else why not.
     * Never while a game runs: its runtime owns that file then.
     */
    private String switchHack(Cart c) {
        String id = ModImporter.KNOWN[0].id;
        List<String> list = ModImporter.active(this);
        if (list.contains(id) == c.mod) return null;
        if (SetupStatus.gameRunning(this)) return "Close the game first: the mods are chosen when it starts.";
        list.remove(id);
        if (c.mod) list.add(id);
        if (String.join("|", list).length() >= 1000)  // (the runtime's setting holds 1023 characters)
            return "Too many mods are on. Turn one off first (Mods, beside the carts).";
        try {
            ModImporter.setActive(this, list);
        } catch (IOException e) {
            return "Could not " + (c.mod ? "turn on " : "turn off ") + ModImporter.KNOWN[0].name + ": " + e.getMessage();
        }
        if (hackOn(this) != c.mod) return "Could not " + (c.mod ? "turn on " : "turn off ") + ModImporter.KNOWN[0].name
                                          + ": larecomp.ini didn't take the change.";
        return null;
    }

    /** Whether a game runs with its screen in one of this app's tasks. */
    private boolean gameOpen() { return gameTask() != null; }

    private ActivityManager.AppTask gameTask() {
        if (!SetupStatus.gameRunning(this)) return null;
        ComponentName game = new ComponentName(this, GameActivity.class);
        for (ActivityManager.AppTask t : getSystemService(ActivityManager.class).getAppTasks()) {
            try {
                ActivityManager.RecentTaskInfo i = t.getTaskInfo();
                if (game.equals(i.baseActivity) || game.equals(i.topActivity)) return t;
            } catch (IllegalArgumentException gone) {  // (the task ended meanwhile)
            }
        }
        return null;
    }

    /** The running game to the front: this picker closes (it may be above the game in the game's own task). */
    private void backToGame() {
        ActivityManager.AppTask t = gameTask();
        if (t != null) {
            try {
                if (t.getTaskInfo().taskId != getTaskId()) t.moveToFront();
            } catch (IllegalArgumentException gone) {  // (it ended meanwhile: nothing to go back to)
            }
        }
        finish();
        overridePendingTransition(0, 0);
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

    // ------------------------------------------------------------------ setup and the setup screen's pages

    private void onSetup(Cart c) { openSetup(setupFor(c)); }

    /** The setup screen for a cart's game; its Play comes back with the cart (EXTRA_CART), so a mod cart keeps its mod. */
    private Intent setupFor(Cart c) {
        return new Intent(this, SetupActivity.class).putExtra(SetupActivity.EXTRA_TITLE, c.game).putExtra(EXTRA_CART, c.key);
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
        new AlertDialog.Builder(this, R.style.GlassDialog)
            .setTitle("GPU driver")
            .setMessage(r.describe().replace("\n", " ") + "\n\nThe game can be set up anyway, but it won't start until a driver "
                        + "that supports Vulkan 1.3 is imported (Import a GPU driver, beside the carts).")
            .setPositiveButton("Import a driver", (d, w) -> onDriver())
            .setNegativeButton("Set up anyway", (d, w) -> startActivity(setup))
            .setNeutralButton("Cancel", null)
            .show();
    }

    /** One page of the setup screen (SetupActivity.EXTRA_SCREEN) for a cart's game; its Back returns here. */
    private Intent setupPage(Cart c, String screen) {
        return new Intent(this, SetupActivity.class).putExtra(SetupActivity.EXTRA_TITLE, c.game)
            .putExtra(SetupActivity.EXTRA_SCREEN, screen);
    }

    /** Save data of this cart: its save is the one its mod list makes (SaveTransfer), so that list is switched first. */
    private void openSaves(Cart c) {
        String problem = switchHack(c);
        if (problem != null) { message("Save data", problem); return; }
        startActivity(setupPage(c, SetupActivity.SCREEN_SAVES));
    }

    public void onDriver() {
        if (importing) return;
        if (SetupStatus.gameRunning(this)) {
            setMessage("Close the game first:\nits driver is chosen when it starts (or use its sidebar).");
            return;
        }
        try {
            startActivityForResult(GpuDrivers.zipPicker(), PICK_DRIVER);
        } catch (android.content.ActivityNotFoundException ex) {
            setMessage("No file picker on this device.");
        }
    }

    // A driver package chosen (onDriver): imported, checked, and chosen for the next start when it can run the game.
    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode != PICK_DRIVER) { super.onActivityResult(requestCode, resultCode, data); return; }
        android.net.Uri uri = resultCode == RESULT_OK && data != null ? data.getData() : null;
        if (uri == null) return;
        importing = true;
        setBusy(true);
        setMessage("Importing the driver…");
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
                setBusy(false);
                setMessage(text);
            });
        }, "lgpe-driverimport").start();
    }

    // ------------------------------------------------------------------ options

    /** The list's lines for the chosen cart, under the picker's message and its status. */
    private void fillList(CartList panel) {
        Cart c = cart();
        boolean update = c.state == GameFolders.State.NEEDS_BUILD;
        panel.note(message == null || message.isEmpty() ? c.status : c.status == null || c.status.isEmpty() ? message
                   : message + "\n" + c.status);
        panel.add(c.installed() ? "Play" : update ? "Update" : "Set up", this::primary);
        if (c.installed()) panel.add("Add icon to home screen", () -> addToHomeScreen(c));
        if (games != null) panel.add("Save data", () -> openSaves(c));
        storageOptions(panel, c);
        if (!ModImporter.installed(this).isEmpty()) panel.add("Mods", () -> startActivity(setupPage(c, SetupActivity.SCREEN_MODS)));
        if (c.installed() || update) panel.add("Set up again", () -> onSetup(c));
        panel.add("Import a GPU driver", this::onDriver);
        panel.add("Licenses", () -> Licenses.show(this));
    }

    /**
     * The games' storage (GameFolders, PR 5's Storage page): a move to the microSD card or back to internal storage,
     * asked in the list, and the page itself (other places, a folder of the player's). Both games share one games
     * root, so both move; saves stay in the app's internal files either way.
     */
    private void storageOptions(CartList panel, Cart c) {
        GameFolders.Candidate card = null, internal = null;
        boolean onCard = false;
        for (GameFolders.Candidate k : GameFolders.candidates(this)) {
            if (k.custom) continue;
            if (k.games.equals(games)) onCard = k.removable;
            else if (k.removable && card == null) card = k;
            else if (!k.removable && internal == null) internal = k;
        }
        if (games != null && !onCard && card != null) {
            GameFolders.Candidate to = card;
            panel.add("Move to microSD card", () -> askMove(panel, c, to, "the microSD card", "Move to microSD card"));
        } else if (games != null && onCard && internal != null) {
            GameFolders.Candidate to = internal;
            panel.add("Move to internal storage", () -> askMove(panel, c, to, "internal storage", "Move to internal storage"));
        }
        panel.add("Game storage", () -> startActivity(setupPage(c, SetupActivity.SCREEN_STORAGE)));
    }

    /**
     * The move's question in the list: how much it copies and the room there (measured meanwhile), then the setup
     * screen runs it (SetupActivity EXTRA_MOVE_NOW) and shows its progress. Refused at once while a setup or the game
     * runs, as the storage page does.
     */
    private void askMove(CartList panel, Cart c, GameFolders.Candidate to, String where, String yes) {
        if (SetupStatus.read(this).alive()) { panel.note("A setup is running. Wait for it to finish."); return; }
        if (SetupStatus.gameRunning(this)) { panel.note("Close the game first: it is using the game files."); return; }
        java.util.function.Consumer<String> note = panel.ask("Measuring the games…", yes,
            () -> startActivity(setupPage(c, SetupActivity.SCREEN_STORAGE)
                                    .putExtra(SetupActivity.EXTRA_MOVE_TO, to.games.getAbsolutePath())
                                    .putExtra(SetupActivity.EXTRA_MOVE_NOW, true)));
        java.io.File from = games;
        new Thread(() -> {
            String text;
            try {
                int installed = GameFolders.installed(from).size();  // (what moveBytes measures)
                text = String.format(java.util.Locale.ROOT, "Moves %.1f GB (%s) to %s, which has %.1f GB free. "
                                     + "This takes a few minutes; keep the device charging. Saves stay on the device.",
                                     SetupService.moveBytes(from) / 1e9, installed == 1 ? "1 game" : installed + " games",
                                     where, to.freeBytes / 1e9);
            } catch (java.io.IOException e) {
                android.util.Log.w("LGPE", "picker: measuring " + from, e);
                text = "The games couldn't be measured: " + e.getMessage();
            }
            String measured = text;
            handler.post(() -> note.accept(measured));
        }, "lgpe-measure").start();
    }

    /**
     * Asks the home screen to pin a shortcut that starts this cart straight away (EXTRA_CART), with its emblem and
     * name. Pinning it again only refreshes the name and the icon.
     */
    private void addToHomeScreen(Cart c) {
        ShortcutManager shortcuts = getSystemService(ShortcutManager.class);
        if (shortcuts == null || !shortcuts.isRequestPinShortcutSupported()) {
            message("Not supported", "This device's home screen does not take shortcuts from apps.");
            return;
        }
        Intent start = new Intent(Intent.ACTION_MAIN).setClass(this, ShortcutActivity.class).putExtra(EXTRA_CART, c.key);
        String name = c.mod ? c.title : "Pokémon " + c.title;
        ShortcutInfo info = new ShortcutInfo.Builder(this, "cart-" + c.key).setShortLabel(c.title).setLongLabel(name)
            .setIcon(Icon.createWithAdaptiveBitmap(CartLabel.homeIcon(cartArt(c), c.color))).setIntent(start).build();
        try {
            for (ShortcutInfo pinned : shortcuts.getPinnedShortcuts())
                if (pinned.getId().equals(info.getId())) {
                    shortcuts.updateShortcuts(Collections.singletonList(info));
                    message(c.title, "Its shortcut is already on the home screen.");
                    return;
                }
            if (!shortcuts.requestPinShortcut(info, null)) message(c.title, "The home screen did not take the shortcut.");
        } catch (IllegalStateException | IllegalArgumentException e) {
            android.util.Log.w("LGPE", "picker: pinning a shortcut for " + c.key, e);
            message(c.title, "The home screen did not take the shortcut: " + e.getMessage());
        }
    }

    private void message(String heading, String text) {
        new AlertDialog.Builder(this, R.style.GlassDialog).setTitle(heading).setMessage(text).setPositiveButton("OK", null).show();
    }

    // ------------------------------------------------------------------ views

    /** The cart column: the title logo's panel above the stage (the stage is drawn over its own area only). */
    private View cartColumn(View cartStage) {
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        FrameLayout panel = new FrameLayout(this);
        panel.setBackground(Glass.panel(this));
        int pad = Glass.dp(this, 10);
        panel.setPadding(pad, pad, pad, pad);
        logo = new ImageView(this);
        logo.setScaleType(ImageView.ScaleType.FIT_CENTER);
        panel.addView(logo, new FrameLayout.LayoutParams(-1, -1));
        panel.setVisibility(View.GONE);
        logoPanel = panel;
        column.addView(panel, new LinearLayout.LayoutParams(-1, 0, 0.35f));
        column.addView(cartStage, new LinearLayout.LayoutParams(-1, 0, 0.65f));
        return column;
    }

    /** The cart's art: the game's own home menu icon when setup copied it (home_icon.jpg), else the drawn emblem. */
    private Bitmap cartArt(Cart c) {
        File games = GameFolders.gamesDir(this);
        File file = games == null ? null : new File(new File(games, c.game), "home_icon.jpg");
        Bitmap icon = file != null && file.isFile() ? BitmapFactory.decodeFile(file.getPath()) : null;
        return icon != null ? icon : c.art;
    }

    /** Shows the chosen cart's title logo, once the game has made it (its boot does, from the player's romfs.bin). */
    private void showLogo(Cart c) {
        if (logoPanel == null) return;
        File games = GameFolders.gamesDir(this);
        File file = games == null ? null : new File(new File(games, c.game), "cart_logo.png");
        String path = file != null && file.isFile() ? file.getPath() : null;
        if (path == null ? logoShown == null : path.equals(logoShown)) return;
        logoShown = path;
        logo.setImageBitmap(path == null ? null : BitmapFactory.decodeFile(path));
        logoPanel.setVisibility(path == null ? View.GONE : View.VISIBLE);
    }

    /**
     * The carts on the chosen cart's ground, the list beside them (EmblemDS's single-screen layout); held upright, the
     * list goes under them, as it needs the height more. The stage is drawn over the window, so nothing may overlap it.
     */
    private View buildPicker() {
        boolean upright = getResources().getConfiguration().orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT;
        LinearLayout screen = new LinearLayout(this);
        screen.setOrientation(upright ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        screen.setBackground(ground);
        int pad = Glass.dp(this, 18);
        screen.setPadding(pad, pad, pad, pad);
        LinearLayout.LayoutParams cartsLp = upright ? new LinearLayout.LayoutParams(-1, 0, 0.8f) : new LinearLayout.LayoutParams(0, -1, 1.15f);
        stage = CartStage.create(this);
        if (stage != null) {
            stage.setListener(this);
            screen.addView(cartColumn(stage), cartsLp);
        } else {
            TextView name = Glass.text(this, "Cerulean", 40, Glass.INK, true);
            name.setGravity(Gravity.CENTER);
            screen.addView(name, cartsLp);
        }
        list = new CartList(this, new CartList.Host() {
            @Override public int count() { return carts.size(); }
            @Override public int chosen() { return chosen; }
            @Override public String name(int i) { return carts.get(i).title; }
            @Override public Bitmap art(int i) { return carts.get(i).art; }
            @Override public boolean installed(int i) { return carts.get(i).installed(); }
            @Override public void choose(int i) { GamePickerActivity.this.choose(i); }
            @Override public void fill(CartList l) { fillList(l); }
        });
        LinearLayout.LayoutParams lp = upright ? new LinearLayout.LayoutParams(-1, 0, 1.2f) : new LinearLayout.LayoutParams(0, -1, 1f);
        if (upright) lp.topMargin = Glass.dp(this, 12); else lp.leftMargin = Glass.dp(this, 16);
        screen.addView(list, lp);
        return screen;
    }

    // ------------------------------------------------------------------ input

    @Override
    public void onCartTapped(int offset) {
        if (offset == 0) primary();
        else if (chosen + offset >= 0 && chosen + offset < carts.size()) choose(chosen + offset);
    }

    @Override public void onSwiped(int direction) { choose(chosen + direction); }

    /**
     * Left / right (d-pad, L / R) choose the cart, up / down the line, A uses it (A or B: the controller layout is a
     * setting of the game, unknown here; B drops a question first), Select the licenses. Back leaves the app.
     */
    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        boolean down = e.getAction() == KeyEvent.ACTION_DOWN, first = down && e.getRepeatCount() == 0;
        switch (e.getKeyCode()) {
        case KeyEvent.KEYCODE_DPAD_LEFT: case KeyEvent.KEYCODE_BUTTON_L1:
            if (down) choose(chosen - 1);
            return true;
        case KeyEvent.KEYCODE_DPAD_RIGHT: case KeyEvent.KEYCODE_BUTTON_R1:
            if (down) choose(chosen + 1);
            return true;
        case KeyEvent.KEYCODE_DPAD_UP: case KeyEvent.KEYCODE_DPAD_DOWN:
            if (down && !busy && !starting) list.move(e.getKeyCode() == KeyEvent.KEYCODE_DPAD_UP ? -1 : 1);
            return true;
        case KeyEvent.KEYCODE_BUTTON_B:
            if (first && !list.cancel()) useLine();
            return true;
        case KeyEvent.KEYCODE_BUTTON_A: case KeyEvent.KEYCODE_DPAD_CENTER:
        case KeyEvent.KEYCODE_ENTER: case KeyEvent.KEYCODE_SPACE:
            if (first) useLine();
            return true;
        case KeyEvent.KEYCODE_BUTTON_START:
            if (first) primary();
            return true;
        case KeyEvent.KEYCODE_BUTTON_SELECT:
            if (first && !busy) Licenses.show(this);
            return true;
        default:
            return super.dispatchKeyEvent(e);
        }
    }

    private void useLine() {
        if (!busy && !starting && !carts.isEmpty()) list.use();
    }

    /** Stick and hat: one cart (across) or line (up and down) per push. */
    @Override
    public boolean dispatchGenericMotionEvent(MotionEvent e) {
        if ((e.getSource() & InputDevice.SOURCE_JOYSTICK) != InputDevice.SOURCE_JOYSTICK) return super.dispatchGenericMotionEvent(e);
        float hat = e.getAxisValue(MotionEvent.AXIS_HAT_X), hatY = e.getAxisValue(MotionEvent.AXIS_HAT_Y);
        float x = Math.abs(hat) > 0.5f ? hat : e.getAxisValue(MotionEvent.AXIS_X);
        float y = Math.abs(hatY) > 0.5f ? hatY : e.getAxisValue(MotionEvent.AXIS_Y);
        if (Math.abs(x) < 0.35f) {
            stickHeld = false;
        } else if (!stickHeld && Math.abs(x) > 0.6f) {
            stickHeld = true;
            choose(chosen + (x > 0 ? 1 : -1));
        }
        if (Math.abs(y) < 0.35f) {
            stickHeldY = false;
        } else if (!stickHeldY && Math.abs(y) > 0.6f && !busy && !starting) {
            stickHeldY = true;
            list.move(y > 0 ? 1 : -1);
        }
        return true;
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (intent.hasExtra("relaunchData")) { relaunch(intent); return; }
        if (intent.hasExtra(EXTRA_CART)) { cartWhenShown = intent.getStringExtra(EXTRA_CART); return; }  // (onResume follows)
        if (intent.hasExtra(EXTRA_PLAY)) { playWhenShown = intent.getStringExtra(EXTRA_PLAY); return; }
        if (currentGame != null && Intent.ACTION_MAIN.equals(intent.getAction())) {
            startActivity(currentGame);
        }
    }

    @Override
    protected void onDestroy() {
        staging.shutdown();
        if (updates != null) updates.onDestroy();
        handler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }
}
