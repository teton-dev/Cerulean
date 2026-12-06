package dev.lgpe.port;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.RelativeSizeSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.List;
import java.util.Locale;

/**
 * The setup screen: where the player's game comes from (their .xci / .nsp and keys, an extracted folder, or a package
 * made by the PC tool), then the setup's progress (SetupService runs it, in its own process; this screen only shows
 * SetupStatus and can be left and reopened at any time), then Play or what went wrong (with the log to save).
 * In the picker's colours, big focusable buttons: the d-pad moves, A chooses, B goes back; touch works the same.
 *
 * Storage (GameFolders): where the games are kept is chosen here too, on its own screen. With titles installed a
 * change is a move of them (SetupService "move"), shown like any setup; with none it only changes the setting. With
 * the storage not available the game-source buttons are hidden: only Storage, Save data and Back remain. The last
 * choice, "Custom folder…", asks for All files access (the system's own screen), then for the folder (the tree
 * picker; GameFolders.pickedFolder maps it to a path).
 *
 * Extras: "title" (pikachu / eevee: the cart's game), "update" (an installed game to bring up to date), "screen" (one
 * page opened straight from the picker's options: SCREEN_*; its Back returns to the picker), "moveTo" (with the
 * storage page: a games root of GameFolders.candidates to move to, asked first as from that page), "moveNow" (with
 * "moveTo": the picker's options asked already, so the move starts at once and its progress shows).
 */
public final class SetupActivity extends Activity {
    static final String EXTRA_TITLE = "title", EXTRA_UPDATE = "update", EXTRA_SCREEN = "screen", EXTRA_MOVE_TO = "moveTo",
                        EXTRA_MOVE_NOW = "moveNow";
    static final String SCREEN_SAVES = "saves", SCREEN_MODS = "mods", SCREEN_STORAGE = "storage";
    private static final int PICK_PACKAGE = 1, PICK_KEYS = 2, PICK_TITLE_KEYS = 3, PICK_FOLDER = 4, PICK_PC = 5,
                             EXPORT_SAVE = 6, IMPORT_SAVE = 7, ALL_FILES = 8, PICK_CUSTOM = 9;
    private enum Screen { CHOOSE, PACKAGE, FOLDER, UPDATE, SAVES, MODS, STORAGE, CONFIRM_MOVE, RUNNING, DONE, FAILED }

    private Screen screen;
    private String title;  // pikachu / eevee
    private Uri pkg, keys, titleKeys, folder;
    private boolean pcPackage, mali;
    private Screen savesFrom = Screen.CHOOSE;  // where "Save data" was opened
    private Screen modsFrom = Screen.CHOOSE;   // where "Mods" was opened
    private String modsMessage;  // why the last change of the mods didn't happen
    private String saveMessage;  // the last export's or import's result
    private Screen storageFrom = Screen.CHOOSE;  // where "Storage" was opened
    private String storageMessage;  // why a storage change was refused, or what it did
    private java.io.File moveTarget;  // the games root the player is asked to move the games to
    private boolean customPending;  // "Custom folder" waits for the All files access screen to come back
    private LinearLayout column;
    private TextView heading, banner, stepText, detail;
    private ProgressBar bar;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable poll = this::poll;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        title = getIntent().getStringExtra(EXTRA_TITLE);
        if (title == null) title = SetupStatus.read(this).title;
        if (!"eevee".equals(title)) title = "pikachu";
        if (state != null) {
            pkg = uri(state.getString("pkg"));
            keys = uri(state.getString("keys"));
            titleKeys = uri(state.getString("titleKeys"));
            folder = uri(state.getString("folder"));
            pcPackage = state.getBoolean("pc");
        }
        FrameLayout root = new FrameLayout(this);
        int color = "eevee".equals(title) ? 0xFF9A6234 : 0xFFD9A400;
        root.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                                                new int[] {darken(color, 0.25f), darken(color, 0.75f)}));
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setGravity(Gravity.CENTER_HORIZONTAL);
        int pad = dp(28);
        column.setPadding(pad, pad, pad, pad);
        scroll.addView(column, new ScrollView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(Math.min(dp(720), getResources().getDisplayMetrics().widthPixels),
                                                                   ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER_HORIZONTAL);
        root.addView(scroll, lp);
        setContentView(root);
        new Thread(() -> {
            boolean m = GpuCheck.isMali(this);
            runOnUiThread(() -> { mali = m; if (banner != null) banner.setVisibility(m ? View.VISIBLE : View.GONE); });
        }, "lgpe-gpucheck").start();
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putString("pkg", pkg != null ? pkg.toString() : null);
        out.putString("keys", keys != null ? keys.toString() : null);
        out.putString("titleKeys", titleKeys != null ? titleKeys.toString() : null);
        out.putString("folder", folder != null ? folder.toString() : null);
        out.putBoolean("pc", pcPackage);
    }

    @Override
    protected void onResume() {
        super.onResume();
        fullscreen();
        SetupStatus s = SetupStatus.read(this);
        if (s.alive()) show(Screen.RUNNING);
        else if (s.died() || (!s.seen && s.finished > 0)) show(s.succeeded() ? Screen.DONE : Screen.FAILED);
        else if (screen == null && getIntent().hasExtra(EXTRA_SCREEN)) openPage(getIntent().getStringExtra(EXTRA_SCREEN));
        else if (screen == null && autoUpdate()) start("update");
        else if (screen == null || screen == Screen.RUNNING || screen == Screen.DONE || screen == Screen.FAILED)
            show(autoUpdate() ? Screen.UPDATE : Screen.CHOOSE);
        else show(screen);
    }

    @Override
    protected void onPause() {
        handler.removeCallbacks(poll);
        super.onPause();
    }

    private void fullscreen() {
        Immersive.hideSystemBars(getWindow());
    }

    // ------------------------------------------------------------------ the screens
    /** A page opened straight from the picker (EXTRA_SCREEN): no screen to go back to, so its Back leaves. */
    private void openPage(String page) {
        savesFrom = modsFrom = storageFrom = null;
        if (SCREEN_SAVES.equals(page)) show(Screen.SAVES);
        else if (SCREEN_MODS.equals(page)) show(Screen.MODS);
        else if (!SCREEN_STORAGE.equals(page)) throw new IllegalArgumentException("SetupActivity: unknown page " + page);
        else {
            show(Screen.STORAGE);
            String to = getIntent().getStringExtra(EXTRA_MOVE_TO);
            if (to != null)  // (only a place the storage page itself offers)
                for (GameFolders.Candidate k : GameFolders.candidates(this)) {
                    if (!k.games.getAbsolutePath().equals(to)) continue;
                    if (getIntent().getBooleanExtra(EXTRA_MOVE_NOW, false)) {  // (asked in the picker's options already)
                        moveTarget = k.games;
                        moveGames();
                    } else chooseStorage(k.games, k.label);
                }
        }
    }

    /** next null: the page was opened straight from the picker, and leaving it returns there. */
    private void show(Screen next) {
        if (next == null) { leave(); return; }
        screen = next;
        handler.removeCallbacks(poll);
        if (next == Screen.RUNNING) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        column.removeAllViews();
        stepText = detail = null;
        bar = null;
        heading = text(next == Screen.STORAGE || next == Screen.CONFIRM_MOVE ? "Game storage" : name(title), 30, true);
        column.addView(heading);
        banner = text("This device has an Arm Mali GPU. Mali support is preliminary: expect bugs. You can still set "
                      + "it up and play.", 15, false);
        banner.setBackground(rounded(0xE6A84300, 0, dp(14)));
        banner.setPadding(dp(16), dp(12), dp(16), dp(12));
        banner.setVisibility(mali ? View.VISIBLE : View.GONE);
        column.addView(banner, margins(0, dp(14)));
        View first = null;
        switch (next) {
            case CHOOSE: {
                boolean away = GameFolders.gamesDir(this) == null;
                if (away) {
                    column.addView(text(GameFolders.needsAllFilesAccess(this)
                                        ? "Cerulean needs All files access to use your folder. Allow it, or choose another "
                                          + "storage location."
                                        : "The storage with your games isn't available. Insert the SD card, or choose another "
                                          + "storage location.", 18, false), margins(dp(10), dp(6)));
                } else {
                    column.addView(text("Where is your game?", 18, false), margins(dp(10), dp(6)));
                    first = button("Game file (XCI or NSP)", "Your own dump, with your console's prod.keys", v -> show(Screen.PACKAGE));
                    button("Extracted folder", "A folder with exefs and romfs (or romfs.bin)", v -> pickFolder(false));
                    button("PC package", "A folder made by the Cerulean PC tool", v -> pickFolder(true));
                }
                button("Save data", "Export or import your save", v -> showSaves());
                modsButton();
                Button store = button("Storage", storageSubtitle(), v -> showStorage());
                if (away) first = store;
                button("Back", null, v -> leave());
                break;
            }
            case PACKAGE:
                column.addView(text("Your game file and keys stay on this device. The keys are only read during the setup.",
                                    15, false), margins(dp(6), dp(6)));
                first = button("Game file", pkg != null ? displayName(pkg) : "Choose your .xci or .nsp", v -> pick(PICK_PACKAGE, false));
                button("prod.keys", keys != null ? displayName(keys) : "Choose your console's prod.keys", v -> pick(PICK_KEYS, false));
                button("title.keys (NSP, optional)", titleKeys != null ? displayName(titleKeys)
                       : "Only if your NSP has no ticket of its own", v -> pick(PICK_TITLE_KEYS, false));
                Button go = button("Set up", "Takes about 20 to 60 minutes", v -> start("package"));
                go.setEnabled(pkg != null && keys != null);
                if (pkg != null && keys != null) first = go;
                button("Back", null, v -> show(Screen.CHOOSE));
                break;
            case FOLDER:
                column.addView(text((pcPackage ? "PC package: " : "Folder: ") + (folder != null ? displayName(folder) : "?"), 18, false),
                               margins(dp(10), dp(6)));
                first = button("Set up", pcPackage ? "Usually a few minutes" : "Takes about 20 to 60 minutes", v -> start("folder"));
                button("Choose another folder", null, v -> pickFolder(pcPackage));
                button("Back", null, v -> show(Screen.CHOOSE));
                break;
            case UPDATE:
                column.addView(text("This version of the app brings the game up to date: it builds the game code again if "
                                    + "needed and precompiles the shaders. Your saves stay as they are.", 16, false), margins(dp(10), dp(6)));
                first = button("Update", "A few minutes, longer if the game code is rebuilt", v -> start("update"));
                button("Set up from scratch", null, v -> show(Screen.CHOOSE));
                button("Save data", "Export or import your save", v -> showSaves());
                modsButton();
                button("Storage", storageSubtitle(), v -> showStorage());
                button("Back", null, v -> leave());
                break;
            case MODS: {
                List<String> active = ModImporter.active(this);
                column.addView(text("Mods are imported and switched on in the game's sidebar. Here they can be turned off "
                                    + "or removed, for example when a mod keeps the game from starting.", 15, false),
                               margins(dp(10), dp(6)));
                if (modsMessage != null) column.addView(text(modsMessage, 16, true), margins(dp(4), dp(8)));
                Button off = button("Turn off all mods", "The mods stay imported", v -> changeMods(null));
                off.setEnabled(!active.isEmpty());
                if (!active.isEmpty()) first = off;
                for (ModImporter.Installed m : ModImporter.installed(this))
                    button("Remove " + m.name, active.contains(m.id) ? "On" : "Off", v -> confirmRemove(m));
                Button back = button("Back", null, v -> show(modsFrom));
                if (first == null) first = back;
                break;
            }
            case STORAGE: {
                java.io.File current = GameFolders.gamesDir(this);
                column.addView(text(current != null ? "Where the games are kept"
                                    : GameFolders.needsAllFilesAccess(this) ? "Cerulean needs All files access to use your folder"
                                    : "The storage with your games isn't available", 18, false), margins(dp(10), dp(6)));
                if (storageMessage != null) column.addView(text(storageMessage, 16, true), margins(dp(4), dp(8)));
                for (GameFolders.Candidate k : GameFolders.candidates(this)) {
                    boolean here = k.games.equals(current);
                    Button b = button(k.custom ? "Custom folder" : k.label, (here ? "In use · " : "")
                                      + (k.custom ? k.label + " · " : "") + free(k.freeBytes), v -> chooseStorage(k.games, k.label));
                    if (first == null || here) first = b;
                }
                button("Custom folder…", "Needs All files access. Games here stay after uninstalling.", v -> chooseCustom());
                button("Back", null, v -> show(storageFrom));
                break;
            }
            case CONFIRM_MOVE:
                column.addView(text("Move your games to " + GameFolders.label(this, moveTarget) + "? This takes a few "
                                    + "minutes. Your saves stay where they are.", 18, false), margins(dp(10), dp(6)));
                first = button("Move", "Keep the device charging", v -> moveGames());
                button("Cancel", null, v -> show(Screen.STORAGE));
                break;
            case SAVES: {
                boolean exists = SaveTransfer.file(this, title).isFile();
                String mod = SaveTransfer.saveMod(this);
                column.addView(text((mod != null ? "The save of the mod that is on (" + mod + ")" : "Your save")
                                    + (exists ? "" : ": none yet"), 18, false), margins(dp(10), dp(6)));
                if (saveMessage != null) column.addView(text(saveMessage, 16, true), margins(dp(4), dp(8)));
                Button export = button("Export save", "Copy savedata.bin to a place you choose", v -> pickSave(true));
                export.setEnabled(exists);
                Button load = button("Import save", "Use a savedata.bin from this device", v -> pickSave(false));
                first = exists ? export : load;
                button("Back", null, v -> show(savesFrom));
                break;
            }
            case RUNNING:
                stepText = text("", 20, true);
                column.addView(stepText, margins(dp(18), dp(8)));
                bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
                bar.setMax(1000);
                bar.setProgressTintList(ColorStateList.valueOf(Color.WHITE));
                bar.setMinimumHeight(dp(12));
                column.addView(bar, margins(dp(6), dp(6)));
                detail = text("", 15, false);
                column.addView(detail, margins(dp(4), dp(10)));
                boolean moving = "move".equals(SetupStatus.read(this).mode);
                if (moving) heading.setText("Game storage");
                column.addView(text("You can switch to other apps meanwhile; keep the device charging."
                                    + (moving ? "" : " The game opens when it's done."), 14, false), margins(dp(4), dp(14)));
                first = button("Cancel", null, v -> confirmCancel());
                button("Back", "The setup goes on", v -> leave());
                poll();
                break;
            case DONE: {
                SetupStatus s = SetupStatus.read(this);
                markSeen();   // (shown once: leaving any way at all, the screen is not offered again)
                if ("move".equals(s.mode)) {
                    heading.setText("Game storage");
                    column.addView(text(s.message, 22, true), margins(dp(18), dp(6)));
                    first = button("Back to the games", null, v -> leave());
                    break;
                }
                if (!s.title.isEmpty()) title = s.title;
                heading.setText(name(title));
                column.addView(text("Ready to play!", 22, true), margins(dp(18), dp(6)));
                if (!s.message.isEmpty()) column.addView(text(s.message, 15, false), margins(dp(4), dp(8)));
                first = button("Play", null, v -> play());
                button("Back to the games", null, v -> leave());
                break;
            }
            case FAILED: {
                SetupStatus s = SetupStatus.read(this);
                markSeen();
                String why = s.died() ? "The setup stopped unexpectedly (the system may have closed it)."
                           : s.message.isEmpty() ? "The setup failed." : s.message;
                column.addView(text(s.state == SetupStatus.FAIL_STOPPED ? "Setup stopped" : "Setup failed", 22, true),
                               margins(dp(18), dp(6)));
                column.addView(text(why, 16, false), margins(dp(4), dp(10)));
                first = button("Try again", null, v -> { markSeen(); show(Screen.CHOOSE); });
                button("Save log", "To Download/" + LogExporter.FOLDER, v -> LogExporter.export(this, SetupStatus.log(this),
                       null, "setup", why, "Setup of " + name(title), null));
                button("Back", null, v -> leave());
                break;
            }
        }
        if (first != null) first.requestFocus();
    }

    private void poll() {
        SetupStatus s = SetupStatus.read(this);
        if (!s.alive()) {
            if (s.succeeded() && autoUpdate() && "update".equals(s.mode) && s.message.isEmpty()) { play(); return; }
            show(s.succeeded() ? Screen.DONE : Screen.FAILED);
            return;
        }
        if (stepText != null) stepText.setText(s.stepText());
        if (bar != null) bar.setProgress((int) (s.progress * 1000));
        long minutes = (System.currentTimeMillis() - s.started) / 60000;
        if (detail != null)
            detail.setText(String.format(Locale.ROOT, "%d%%  ·  %d min so far", (int) (s.progress * 100), minutes));
        handler.postDelayed(poll, 500);
    }

    // ------------------------------------------------------------------ storage (GameFolders)
    private static String free(long bytes) { return String.format(Locale.ROOT, "%.1f GB free", bytes / 1e9); }

    /** The button's second line: where the games are, and the room there. */
    private String storageSubtitle() {
        java.io.File games = GameFolders.gamesDir(this);
        if (games == null) return "Storage not available";
        for (GameFolders.Candidate k : GameFolders.candidates(this)) if (k.games.equals(games)) return k.label + " · " + free(k.freeBytes);
        return GameFolders.label(this, games);
    }

    private void showStorage() {
        storageFrom = screen;
        storageMessage = null;
        show(Screen.STORAGE);
    }

    /** Refuses while a setup runs or the game does (it holds its files open); else a move, or just the setting. */
    private void chooseStorage(java.io.File target, String label) {
        java.io.File current = GameFolders.gamesDir(this);
        storageMessage = busyMessage();
        if (storageMessage != null) { show(Screen.STORAGE); return; }
        if (target.equals(current)) storageMessage = "Your games are kept on " + label + " already.";
        else if (current != null && !GameFolders.installed(current).isEmpty()) {
            moveTarget = target;
            show(Screen.CONFIRM_MOVE);
            return;
        } else if (!GameFolders.setGamesDir(this, target)) storageMessage = "The choice couldn't be saved.";
        else {
            storageMessage = "Your games will be set up on " + label + ".";
            if (current != null) new Thread(() -> {  // (a setup that didn't finish left its work folder on the old root)
                try (GameFolders.StorageLock held = GameFolders.tryLockStorage(this)) {  // (none while a setup or move runs)
                    if (held != null) GameFolders.deleteTree(this, new java.io.File(current, GameFolders.STAGING));
                } catch (java.io.IOException e) {
                    android.util.Log.w("LGPE", "storage: " + e);
                }
            }, "lgpe-storage").start();
        }
        show(Screen.STORAGE);
    }

    private String busyMessage() {
        if (SetupStatus.read(this).alive()) return "A setup is running. Wait for it to finish.";
        if (SetupStatus.gameRunning(this)) return "Close the game first.";
        return null;
    }

    /** "Custom folder…": All files access first (the system's screen for this app), then the folder to use. */
    private void chooseCustom() {
        storageMessage = busyMessage();
        if (storageMessage == null && !GameFolders.hasAllFilesAccess()) {
            customPending = true;
            try {
                startActivityForResult(new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                                  Uri.parse("package:" + getPackageName())), ALL_FILES);
                return;
            } catch (android.content.ActivityNotFoundException e) {
                customPending = false;
                storageMessage = "This device has no screen to allow All files access.";
            }
        } else if (storageMessage == null) {
            pickCustomFolder();
            return;
        }
        show(Screen.STORAGE);
    }

    private void pickCustomFolder() {
        try {
            startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), PICK_CUSTOM);
        } catch (android.content.ActivityNotFoundException e) {
            storageMessage = "No file picker on this device.";
            show(Screen.STORAGE);
        }
    }

    private void moveGames() {
        java.io.File current = GameFolders.gamesDir(this);
        if (SetupStatus.read(this).alive()) storageMessage = "A setup is running. Wait for it to finish.";
        else if (SetupStatus.gameRunning(this)) storageMessage = "Close the game first.";
        else if (current == null || moveTarget == null || !GameFolders.available(this, moveTarget))
            storageMessage = "That storage isn't available.";
        else { start("move"); return; }
        show(Screen.STORAGE);
    }

    // ------------------------------------------------------------------ save data (SaveTransfer)
    private void modsButton() {
        if (!ModImporter.installed(this).isEmpty())
            button("Mods", "Turn off or remove imported mods", v -> {
                modsFrom = screen;
                modsMessage = null;
                show(Screen.MODS);
            });
    }

    private void confirmRemove(ModImporter.Installed m) {
        new AlertDialog.Builder(this)
            .setMessage("Remove " + m.name + "? Its files are deleted from this app."
                        + (m.ownSave ? " Its save file is kept." : ""))
            .setPositiveButton("Remove", (d, w) -> changeMods(m.id))
            .setNegativeButton("Cancel", null)
            .show();
    }

    /** Removes one mod (turned off first), or turns all of them off (id null). Not while the game runs. */
    private void changeMods(String id) {
        modsMessage = null;
        if (SaveTransfer.gameRunning(this)) {
            modsMessage = "The game is still running. Close it first.";
        } else {
            try {
                List<String> list = ModImporter.active(this);
                if (id == null) list.clear();
                else list.remove(id);
                ModImporter.setActive(this, list);
                if (id != null) ModImporter.remove(this, id);
            } catch (java.io.IOException e) {
                android.util.Log.w("LGPE", "mods: " + e);
                modsMessage = "Couldn't change the mods: " + e.getMessage();
            }
        }
        show(Screen.MODS);
    }

    private void showSaves() {
        savesFrom = screen;
        saveMessage = null;
        show(Screen.SAVES);
    }

    private void pickSave(boolean export) {
        Intent i = new Intent(export ? Intent.ACTION_CREATE_DOCUMENT : Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType(export ? "application/octet-stream" : "*/*");
        if (export) i.putExtra(Intent.EXTRA_TITLE, title + "-savedata.bin");
        try {
            startActivityForResult(i, export ? EXPORT_SAVE : IMPORT_SAVE);
        } catch (android.content.ActivityNotFoundException e) {
            saveMessage = "No file picker on this device.";
            show(Screen.SAVES);
        }
    }

    private interface SaveJob { String run() throws Exception; }

    /** Runs a save's file I/O off the UI thread; what it returns (or why it failed) shows on the save screen. */
    private void saveJob(String failed, SaveJob job) {
        new Thread(() -> {
            String result;
            try {
                result = job.run();
            } catch (Exception e) {
                android.util.Log.w("LGPE", "save: " + e);
                result = failed + "\n" + e.getMessage();
            }
            String message = result;
            runOnUiThread(() -> {
                if (isDestroyed() || message == null) return;
                saveMessage = message;
                if (screen == Screen.SAVES) show(Screen.SAVES);
            });
        }, "lgpe-save").start();
    }

    private void confirmImport(byte[] data) {
        if (isFinishing() || isDestroyed()) return;
        new AlertDialog.Builder(this)
            .setTitle("Replace the save?")
            .setMessage(name(title) + " will use the imported save in place of the current one, if there is one. "
                        + "To keep the current save, cancel and export it first.")
            .setPositiveButton("Import", (d, w) -> saveJob("Import failed.", () -> {
                SaveTransfer.write(this, title, data);
                return "Save imported.";
            }))
            .setNegativeButton("Cancel", null)
            .show();
    }

    // ------------------------------------------------------------------ actions
    private void pick(int code, boolean tree) {
        Intent i = new Intent(tree ? Intent.ACTION_OPEN_DOCUMENT_TREE : Intent.ACTION_OPEN_DOCUMENT);
        if (!tree) {
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
        }
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        try {
            startActivityForResult(i, code);
        } catch (android.content.ActivityNotFoundException e) {
            android.widget.Toast.makeText(this, "No file picker on this device.", android.widget.Toast.LENGTH_LONG).show();
        }
    }

    private void pickFolder(boolean pc) {
        pcPackage = pc;
        pick(pc ? PICK_PC : PICK_FOLDER, true);
    }

    @Override
    protected void onActivityResult(int code, int result, Intent data) {
        super.onActivityResult(code, result, data);
        if (code == ALL_FILES) {  // (no result code: the player just comes back from the system's screen)
            screen = Screen.STORAGE;
            boolean ask = customPending && GameFolders.hasAllFilesAccess();
            customPending = false;
            if (ask) pickCustomFolder();
            else storageMessage = "Cerulean needs All files access to use your folder.";
            return;
        }
        Uri u = result == RESULT_OK && data != null ? data.getData() : null;
        if (u == null) return;
        if (code == PICK_CUSTOM) {  // (read at once: no lasting permission, the path is used)
            screen = Screen.STORAGE;
            try {
                java.io.File folder = GameFolders.pickedFolder(this, u);
                chooseStorage(folder, folder.getPath());
            } catch (java.io.IOException e) {
                storageMessage = e.getMessage();
            }
            return;
        }
        if (code == EXPORT_SAVE || code == IMPORT_SAVE) {  // (read or written at once: no lasting permission)
            screen = Screen.SAVES;
            saveMessage = null;
            if (code == EXPORT_SAVE) saveJob("Export failed.", () -> {
                SaveTransfer.exportTo(this, title, u);
                return "Save exported.";
            });
            else saveJob("Import failed.", () -> {
                byte[] picked = SaveTransfer.read(this, u);
                runOnUiThread(() -> confirmImport(picked));
                return null;
            });
            return;
        }
        try {
            // (kept across the setup process and a restart of this screen; SetupService releases it at the end)
            getContentResolver().takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (SecurityException ignored) { }
        switch (code) {
            case PICK_PACKAGE: pkg = u; screen = Screen.PACKAGE; break;
            case PICK_KEYS: keys = u; screen = Screen.PACKAGE; break;
            case PICK_TITLE_KEYS: titleKeys = u; screen = Screen.PACKAGE; break;
            case PICK_FOLDER: case PICK_PC: folder = u; screen = Screen.FOLDER; break;
            default: return;
        }
        // (onResume, which follows, shows the screen again)
    }

    private void start(String mode) {
        if (SetupStatus.read(this).alive()) { show(Screen.RUNNING); return; }
        if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            && !getSharedPreferences("setup", MODE_PRIVATE).getBoolean("asked_notifications", false)) {
            getSharedPreferences("setup", MODE_PRIVATE).edit().putBoolean("asked_notifications", true).apply();
            requestPermissions(new String[] {android.Manifest.permission.POST_NOTIFICATIONS}, 0);  // (its progress there)
        }
        boolean move = "move".equals(mode);  // (not for a title: its status has none)
        Intent i = new Intent(this, SetupService.class).setAction(SetupService.ACTION_START)
            .putExtra(SetupService.EXTRA_MODE, mode);
        if (move) i.putExtra(SetupService.EXTRA_TARGET, moveTarget.getPath());
        else i.putExtra(SetupService.EXTRA_TITLE, title);
        if ("package".equals(mode)) {
            i.putExtra(SetupService.EXTRA_PACKAGE, pkg.toString()).putExtra(SetupService.EXTRA_KEYS, keys.toString());
            if (titleKeys != null) i.putExtra(SetupService.EXTRA_TITLE_KEYS, titleKeys.toString());
        } else if ("folder".equals(mode)) {
            i.putExtra(SetupService.EXTRA_FOLDER, folder.toString());
        }
        // (a status for this setup at once: the screen shows it running before the service's first write)
        SetupStatus s = new SetupStatus();
        s.running = true;
        s.seen = false;
        s.started = s.heartbeat = System.currentTimeMillis();
        s.state = SetupStatus.PREPARING;
        s.title = move ? "" : title;
        s.mode = mode;
        s.write(this);
        startForegroundService(i);
        show(Screen.RUNNING);
    }

    private void confirmCancel() {
        new AlertDialog.Builder(this)
            .setTitle("Stop the setup?")
            .setMessage("What was done so far is thrown away; the game as it was before stays as it is.")
            .setPositiveButton("Stop", (d, w) -> startService(new Intent(this, SetupService.class).setAction(SetupService.ACTION_CANCEL)))
            .setNegativeButton("Keep going", null)
            .show();
    }

    private void play() {
        markSeen();
        // The cart the picker opened this for (EXTRA_CART), when this setup was of its game: a mod cart stays a mod
        // cart (a bare title follows the mod list as it is, which the picker switches only when the game starts)
        String cart = getIntent().getStringExtra(GamePickerActivity.EXTRA_CART);
        Intent picker = new Intent(this, GamePickerActivity.class);
        if (cart != null && title.equals(getIntent().getStringExtra(EXTRA_TITLE))) picker.putExtra(GamePickerActivity.EXTRA_CART, cart);
        else picker.putExtra(GamePickerActivity.EXTRA_PLAY, title);
        startActivity(picker.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP));
        finish();
    }

    private void leave() {
        if (screen == Screen.DONE || screen == Screen.FAILED) markSeen();
        finish();
    }

    /** Update mode starts by itself (nothing to choose), and goes on to the game when it's done with nothing to say. */
    private boolean autoUpdate() { return getIntent().getBooleanExtra(EXTRA_UPDATE, false); }

    /** The result was shown: the screens stop offering it (a setup whose process died counts as finished). */
    private void markSeen() {
        SetupStatus s = SetupStatus.read(this);
        if (s.alive() || (s.seen && !s.running)) return;
        s.running = false;
        s.seen = true;
        s.write(this);
    }

    @Override
    public void onBackPressed() {
        switch (screen) {
            case PACKAGE: case FOLDER: show(Screen.CHOOSE); break;
            case SAVES: show(savesFrom); break;
            case MODS: show(modsFrom); break;
            case STORAGE: show(storageFrom); break;
            case CONFIRM_MOVE: show(Screen.STORAGE); break;
            default: leave();
        }
    }

    // Controller: A presses the focused button (Android's own confirm keys do too), B goes back.
    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        int k = e.getKeyCode();
        if (k == KeyEvent.KEYCODE_BUTTON_A || k == KeyEvent.KEYCODE_BUTTON_START) {
            if (e.getAction() == KeyEvent.ACTION_UP) {
                View f = getCurrentFocus();
                if (f != null && f.isEnabled()) f.performClick();
            }
            return true;
        }
        if (k == KeyEvent.KEYCODE_BUTTON_B) {
            if (e.getAction() == KeyEvent.ACTION_UP) onBackPressed();
            return true;
        }
        return super.dispatchKeyEvent(e);
    }

    private String displayName(Uri u) { return SafFolder.displayName(getContentResolver(), u); }

    // ------------------------------------------------------------------ views
    private static String name(String title) { return "eevee".equals(title) ? "Let's Go, Eevee!" : "Let's Go, Pikachu!"; }

    private TextView text(String s, int sp, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextColor(Color.WHITE);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTypeface(Typeface.create(bold ? "sans-serif" : "sans-serif-medium", bold ? Typeface.BOLD : Typeface.NORMAL));
        t.setShadowLayer(4f, 0f, 1f, 0x99000000);
        t.setGravity(Gravity.CENTER);
        return t;
    }

    /** A wide pill with a title and an optional second line; its outline lights up when focused (d-pad) or pressed. */
    private Button button(String label, String sub, View.OnClickListener click) {
        Button b = new Button(this);
        b.setAllCaps(false);
        SpannableString s = new SpannableString(sub != null ? label + "\n" + sub : label);
        if (sub != null) s.setSpan(new RelativeSizeSpan(0.72f), label.length() + 1, s.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        b.setText(s);
        b.setTextColor(new ColorStateList(new int[][] {{-android.R.attr.state_enabled}, {}}, new int[] {0x80FFFFFF, Color.WHITE}));
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        b.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        StateListDrawable bg = new StateListDrawable();
        bg.addState(new int[] {android.R.attr.state_pressed}, rounded(0x66FFFFFF, Color.WHITE, dp(28)));
        bg.addState(new int[] {android.R.attr.state_focused}, rounded(0x40FFFFFF, Color.WHITE, dp(28)));
        bg.addState(new int[] {}, rounded(0xB3101418, 0x33FFFFFF, dp(28)));
        b.setBackground(bg);
        b.setStateListAnimator(null);
        b.setPadding(dp(20), dp(12), dp(20), dp(12));
        b.setMinHeight(dp(64));
        b.setFocusable(true);
        b.setFocusableInTouchMode(false);
        b.setOnClickListener(click);
        column.addView(b, margins(dp(6), dp(6)));
        return b;
    }

    private GradientDrawable rounded(int fill, int stroke, int radius) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(radius);
        if (stroke != 0) d.setStroke(dp(3), stroke);
        return d;
    }

    private LinearLayout.LayoutParams margins(int top, int bottom) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.topMargin = top;
        p.bottomMargin = bottom;
        return p;
    }

    private int dp(float v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private static int darken(int c, float f) {
        return Color.rgb((int) (Color.red(c) * (1 - f)), (int) (Color.green(c) * (1 - f)), (int) (Color.blue(c) * (1 - f)));
    }

    private static Uri uri(String s) { return s != null ? Uri.parse(s) : null; }
}
