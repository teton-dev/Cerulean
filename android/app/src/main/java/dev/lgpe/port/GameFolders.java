package dev.lgpe.port;

import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.StatFs;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;
import android.provider.DocumentsContract;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;

/**
 * The games, in the games root the player chose: <root>/<pikachu|eevee>, each with exefs/, romfs.bin, lasgame.so and
 * lasgame.so.id (the game code, built for one game library id: BuildConfig.GAMELIB_ID). The root is the app's external
 * storage on the device (getExternalFilesDir/games) unless the player chose another volume, such as an SD card
 * (getExternalFilesDirs/games), or a folder of their own (the custom root, which needs All files access): files/
 * game_storage holds its path, and a missing or empty file means the device's. A chosen root that is not there (the
 * card is out, a card that was formatted and so has a new volume id, the folder gone or the permission revoked) is
 * never replaced by the device's in silence: gamesDir() returns null. A custom folder must not hold or sit in the
 * games' current root, nor already have a title, .setup or .old-* folder in it (the move would take them over).
 *
 * The custom root is the folder itself (<root>/<title>, <root>/.setup, <root>/.old-<title>) and holds the player's
 * other files too, so deleteTree() only takes those three kinds of folder there, never the root. Unlike the app's own
 * folders it stays when the app is uninstalled.
 *
 * A setup (SetupService) builds a game in <root>/.setup and only then puts it in place: the installed folder is
 * renamed to .old-<title>, the new one takes its name, and what the player kept in the old folder that the setup does
 * not make is moved across before the old one is deleted. Renames on one file system are atomic, so a folder under
 * its title's name is always a whole install, and an interruption between the two renames is undone by recover().
 * Saves are elsewhere (the app's internal files: save/, save-pikachu/) and are never touched here.
 *
 * Moving the games to another root (SetupService "move") copies each title into <target>/.setup and installs it
 * there, then switches game_storage and deletes the old root's. Two marker files make an interruption harmless:
 * game_storage.new (the target, written before the first copy, then a line for each title the move installs there,
 * before it does) and game_storage.old (the old root, written just before the switch); finishPendingDelete() acts on
 * them, and only deletes the titles the move installed. A target that holds or contains the old root is refused.
 */
final class GameFolders {
    static final String[] TITLES = {"pikachu", "eevee"};
    static final String STAGING = ".setup";
    private static final String OLD = ".old-";
    private static final String KIT = "kit";  // (SetupService's setup kit, files/kit: deleteTree takes it too)
    private static final String LOCK_FILE = "storage.lock";  // (held by a setup or move for its run, see lockStorage)
    private static final String LARGE_FILES_OK = ".large-files-ok";

    private static final String CUSTOM = "custom";
    private static final String STORAGE_FILE = "game_storage", MOVING_FILE = "game_storage.new", MOVED_FILE = "game_storage.old";

    enum State { MISSING, NEEDS_BUILD, READY }

    /** A place the games can live: a volume's app folder (its games root is "games" under it), or the custom folder. */
    static final class Candidate {
        final String label;
        final File games;
        final long freeBytes;
        final boolean removable;
        final boolean custom;

        private Candidate(String label, File games, long freeBytes, boolean removable, boolean custom) {
            this.label = label;
            this.games = games;
            this.freeBytes = freeBytes;
            this.removable = removable;
            this.custom = custom;
        }
    }

    private GameFolders() { }

    /**
     * The chosen games root (files/game_storage, read on every call), or null when that storage is unavailable: the
     * volume isn't mounted, the stored path is not one of the places on offer any more, or it is the custom folder
     * and that is gone or All files access was taken back (needsAllFilesAccess() tells that case).
     */
    static File gamesDir(Context c) {
        File f = new File(c.getFilesDir(), STORAGE_FILE);
        String stored = "";
        if (f.exists()) {
            if (f.length() > 4096) return null;
            try {
                stored = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).trim();
            } catch (IOException e) {
                return null;
            }
        }
        if (stored.isEmpty()) {
            File external = c.getExternalFilesDir(null);
            return external != null ? new File(external, "games") : null;
        }
        File custom = customRoot(c);
        if (custom != null && custom.getPath().equals(stored)) return custom;
        for (File dir : c.getExternalFilesDirs(null)) {
            if (dir == null || !new File(dir, "games").getPath().equals(stored)) continue;
            return Environment.MEDIA_MOUNTED.equals(Environment.getExternalStorageState(dir)) ? new File(stored) : null;
        }
        return null;
    }

    /** The player's own folder as the games root: the stored path when it is a usable folder, else null. */
    static File customRoot(Context c) {
        File stored = readRoot(c, STORAGE_FILE);
        return stored != null && usableCustom(c, stored) ? stored : null;
    }

    /**
     * All files access: Environment.isExternalStorageManager(), which is Android 11's. Below it there is no such
     * access, so a custom folder can't be used (choosing one there reports that, SetupActivity.chooseCustom).
     */
    static boolean hasAllFilesAccess() {
        return Build.VERSION.SDK_INT >= 30 && Environment.isExternalStorageManager();
    }

    /** Whether a folder can be the custom root: All files access, an existing folder, not the app's own places. */
    private static boolean usableCustom(Context c, File dir) {
        if (dir == null || !hasAllFilesAccess() || !dir.isDirectory()) return false;
        for (File d : c.getExternalFilesDirs(null)) if (d != null && new File(d, "games").equals(dir)) return false;
        return !insideAppFolder(c, dir);
    }

    /** Whether a folder is in the app's own Android/data or Android/obb folder (the system keeps those private). */
    private static boolean insideAppFolder(Context c, File dir) {
        try {
            String path = dir.getCanonicalPath() + File.separator;
            List<File> own = new ArrayList<>();
            for (File d : c.getExternalFilesDirs(null)) if (d != null) own.add(d.getParentFile());
            for (File d : c.getObbDirs()) if (d != null) own.add(d);
            for (File d : own) if (d != null && path.startsWith(d.getCanonicalPath() + File.separator)) return true;
            return false;
        } catch (IOException e) {
            return true;
        }
    }

    /** Whether the stored games root is a folder of the player's whose use is stopped by the missing All files access. */
    static boolean needsAllFilesAccess(Context c) {
        File stored = readRoot(c, STORAGE_FILE);
        return stored != null && !hasAllFilesAccess() && !underAppData(c, stored);
    }

    /**
     * Whether a path is in a volume's Android/data/<package> folder, mounted or not (an SD card that is out has no
     * entry in getExternalFilesDirs, but its path still has the /storage/<uuid>/Android/data/<package> shape).
     */
    private static boolean underAppData(Context c, File path) {
        String p = path.getPath() + File.separator;
        for (File d : c.getExternalFilesDirs(null))
            if (d != null && d.getParentFile() != null && p.startsWith(d.getParentFile().getPath() + File.separator)) return true;
        return p.matches("/storage/[^/]+/Android/data/" + java.util.regex.Pattern.quote(c.getPackageName()) + "/.*");
    }

    /**
     * The folder a document-tree pick (ACTION_OPEN_DOCUMENT_TREE) stands for, as a canonical path: the tree's document
     * id is "primary:path" or "<volume uuid>:path". Throws with the reason shown to the player when it can't be used.
     */
    static File pickedFolder(Context c, Uri tree) throws IOException {
        String id = DocumentsContract.getTreeDocumentId(tree);
        int colon = id.indexOf(':');
        String volume = colon < 0 ? id : id.substring(0, colon), path = colon < 0 ? "" : id.substring(colon + 1);
        File base = null;
        if ("primary".equals(volume)) base = Environment.getExternalStorageDirectory();
        else if (Build.VERSION.SDK_INT >= 30) {  // (StorageVolume.getDirectory is Android 11's)
            StorageManager sm = c.getSystemService(StorageManager.class);
            if (sm != null) for (StorageVolume v : sm.getStorageVolumes())
                if (v.getUuid() != null && v.getUuid().equalsIgnoreCase(volume)) base = v.getDirectory();
        }
        if (base == null) throw new IOException("That folder is on a storage the app can't reach by path.");
        File dir = (path.isEmpty() ? base : new File(base, path)).getCanonicalFile();
        if (!dir.isDirectory()) throw new IOException("That folder isn't there.");
        if (insideAppFolder(c, dir)) throw new IOException("Choose a folder outside the app's own Android folders.");
        if (!usableCustom(c, dir)) throw new IOException("That folder can't be used. Choose another.");
        File current = gamesDir(c);
        if (dir.equals(current)) return dir;
        if (current != null && overlaps(dir, current))
            throw new IOException("That folder is inside the folder your games are in, or holds it. Choose another.");
        if (holdsGames(dir))
            throw new IOException("That folder already has a pikachu or eevee folder. Choose an empty folder or a new one.");
        return dir;
    }

    /** Whether a folder has a game's, the staging's or an old install's folder (what a move there would take over). */
    private static boolean holdsGames(File dir) {
        String[] names = dir.list();
        if (names == null) return true;
        for (String n : names) if (n.equals(STAGING) || n.startsWith(OLD) || n.equals(TITLES[0]) || n.equals(TITLES[1])) return true;
        return false;
    }

    /** The places the games can live: the mounted volumes (the device's own storage, any SD card) and the custom folder. */
    static List<Candidate> candidates(Context c) {
        List<Candidate> list = new ArrayList<>();
        StorageManager sm = c.getSystemService(StorageManager.class);
        for (File dir : c.getExternalFilesDirs(null)) {
            if (dir == null || !Environment.MEDIA_MOUNTED.equals(Environment.getExternalStorageState(dir))) continue;
            boolean removable;
            long free;
            try {
                removable = volumeRemovable(c, dir);  // (Environment.isExternalStorageRemovable is Android 11's)
                free = new StatFs(dir.getPath()).getAvailableBytes();
            } catch (IllegalArgumentException e) {
                continue;
            }
            StorageVolume v = sm != null ? sm.getStorageVolume(dir) : null;
            String d = v != null ? v.getDescription(c) : null;
            list.add(new Candidate(d != null && !d.isEmpty() ? d : removable ? "SD card" : "Internal storage",
                                   new File(dir, "games"), free, removable, false));
        }
        File custom = customRoot(c);
        if (custom != null) {
            try {
                list.add(new Candidate(custom.getPath(), custom, new StatFs(custom.getPath()).getAvailableBytes(),
                                       volumeRemovable(c, custom), true));
            } catch (IllegalArgumentException e) {
                android.util.Log.w("LGPE", "storage: " + e);
            }
        }
        return list;
    }

    private static boolean volumeRemovable(Context c, File dir) {
        StorageManager sm = c.getSystemService(StorageManager.class);
        StorageVolume v = sm != null ? sm.getStorageVolume(dir) : null;
        return v != null && v.isRemovable();
    }

    /** Remembers the games root (the caller checks that no setup is running and nothing is installed). */
    static boolean setGamesDir(Context c, File games) { return writeRoot(c, STORAGE_FILE, games); }

    private static boolean writeRoot(Context c, String name, File games) { return writeMarker(c, name, games, new ArrayList<>()); }

    /** The root's path on the first line, then one line per note (a title this move installed). */
    private static boolean writeMarker(Context c, String name, File games, List<String> notes) {
        File dir = c.getFilesDir(), store = new File(dir, name), tmp = null;
        StringBuilder text = new StringBuilder(games.getPath());
        for (String n : notes) text.append('\n').append(n);
        try {
            tmp = File.createTempFile(name, ".tmp", dir);
            try (FileOutputStream o = new FileOutputStream(tmp)) {
                o.write(text.toString().getBytes(StandardCharsets.UTF_8));
                o.getFD().sync();
            }
            if (tmp.renameTo(store)) return true;
        } catch (IOException e) {
            android.util.Log.w("LGPE", "storage: " + e);
        }
        if (tmp != null) tmp.delete();
        return false;
    }

    private static File readRoot(Context c, String name) {
        File f = new File(c.getFilesDir(), name);
        if (!f.isFile() || f.length() > 4096) return null;
        try {
            String path = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).split("\n", 2)[0].trim();
            return path.isEmpty() ? null : new File(path);
        } catch (IOException e) {
            return null;
        }
    }

    private static List<String> readNotes(Context c, String name) {
        List<String> notes = new ArrayList<>();
        File f = new File(c.getFilesDir(), name);
        if (!f.isFile() || f.length() > 4096) return notes;
        try {
            String[] lines = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).split("\n");
            for (int i = 1; i < lines.length; i++) if (!lines[i].trim().isEmpty()) notes.add(lines[i].trim());
        } catch (IOException e) {
            android.util.Log.w("LGPE", "storage: " + e);
        }
        return notes;
    }

    /** Whether two folders are the same, or one is inside the other (canonical paths). */
    static boolean overlaps(File a, File b) throws IOException {
        String pa = a.getCanonicalPath() + File.separator, pb = b.getCanonicalPath() + File.separator;
        return pa.startsWith(pb) || pb.startsWith(pa);
    }

    /** The titles installed in a games root (a folder with the game's files; one that only needs its code built counts). */
    static List<String> installed(File games) {
        List<String> list = new ArrayList<>();
        for (String t : TITLES) if (state(new File(games, t)) != State.MISSING) list.add(t);
        return list;
    }

    /** Whether the games root is one of the places on offer (a mounted volume's), or a usable custom folder. */
    static boolean available(Context c, File games) {
        for (Candidate k : candidates(c)) if (k.games.equals(games)) return true;
        return usableCustom(c, games);
    }

    /**
     * Checks that the file system under the games root takes the game's data file (over 4 GiB: FAT32 does not). The
     * free-space call can't tell, so a file of that size is made and removed again; an IOException says it can't be.
     * That takes over a minute on exFAT (no sparse files: the file is written out), so a root that passed has a small
     * .large-files-ok file written in it and is not probed again. A reformatted card has a new volume id, so a new
     * root path: the marker cannot outlive the file system it vouches for. The marker is no title, .setup or .old-*,
     * so neither deleteTree() nor the custom folder's emptiness check touches it.
     */
    static void checkLargeFiles(File games) throws IOException {
        File passed = new File(games, LARGE_FILES_OK);
        if (passed.exists()) return;
        File probe = null;
        try {
            probe = File.createTempFile(".probe", null, games);  // (its own name: nothing of the player's is overwritten)
            try (RandomAccessFile f = new RandomAccessFile(probe, "rw")) {
                f.setLength(4L << 30);
            }
        } catch (IOException e) {
            throw new IOException("This SD card can't hold the game's 4.5 GB data file. Format it as exFAT, or set up on "
                                  + "internal storage.", e);
        } finally {
            if (probe != null) probe.delete();
        }
        try {
            passed.createNewFile();
        } catch (IOException ignored) { }  // (the next setup probes again; this one passed)
    }

    /** A name for the games root in messages: the volume's, or the path. */
    static String label(Context c, File games) {
        for (Candidate k : candidates(c)) if (k.games.equals(games)) return k.label;
        return games.getPath();
    }

    /** Whether the games root is on a volume the player can take out (an SD card). */
    static boolean removable(Context c, File games) {
        for (Candidate k : candidates(c)) if (k.games.equals(games)) return k.removable;
        return usableCustom(c, games) && volumeRemovable(c, games);
    }

    /** "pikachu" / "eevee" from the native setup's game name ("Pikachu", "Eevee"), else null. */
    static String titleKey(String game) {
        if (game == null) return null;
        String key = game.toLowerCase(java.util.Locale.ROOT);
        for (String t : TITLES) if (t.equals(key)) return key;
        return null;
    }

    /** Whether a game folder can be played, needs only its game code built again (another app version), or neither. */
    static State state(File game) {
        if (!new File(game, "exefs/main").isFile() || !new File(game, "exefs/main.npdm").isFile()
            || !new File(game, "romfs.bin").isFile()) return State.MISSING;
        if (!new File(game, "lasgame.so").isFile() || !BuildConfig.GAMELIB_ID.equals(readId(new File(game, "lasgame.so.id"))))
            return State.NEEDS_BUILD;
        return State.READY;
    }

    private static String readId(File f) {
        try {
            byte[] b = Files.readAllBytes(f.toPath());
            return new String(b, 0, Math.min(b.length, 128), StandardCharsets.US_ASCII).trim();
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * Whether the game folder was brought up to date by this install of the app (files/games/<title>/.uptodate holds
     * the APK's update time, written by SetupService after each setup): after an app update the picker has the setup
     * check the game code and the shader cache once (SetupService "update").
     */
    static boolean upToDate(Context c, File game) {
        return appStamp(c).equals(readId(new File(game, ".uptodate")));
    }

    static void markUpToDate(Context c, File game) {
        try {
            Files.write(new File(game, ".uptodate").toPath(), appStamp(c).getBytes(StandardCharsets.US_ASCII));
        } catch (IOException e) {
            android.util.Log.w("LGPE", "setup: " + e);
        }
    }

    private static String appStamp(Context c) {
        try {
            android.content.pm.PackageInfo p = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
            return p.getLongVersionCode() + "/" + p.lastUpdateTime;
        } catch (Exception e) {
            return "";
        }
    }

    /** An install that stopped between its two renames: the previous game goes back under its name. */
    static void recover(Context c, File games) {
        if (games == null) return;
        for (String t : TITLES) {
            File target = new File(games, t), old = new File(games, OLD + t);
            if (!target.exists() && old.isDirectory() && !old.renameTo(target))
                android.util.Log.w("LGPE", "setup: could not restore " + old);
        }
    }

    /**
     * Step 0 of a move: files/game_storage.new names the target root, before anything is copied there. While
     * game_storage still names the old root, the copy on the target is an interrupted move's: finishPendingDelete()
     * removes it (.setup and the titles markInstalled() noted).
     */
    static void markMove(Context c, File target) throws IOException {
        if (!writeMarker(c, MOVING_FILE, target, customNote(c, target))) throw new IOException("Can't write the storage setting.");
    }

    /** The "custom" note: the root is a custom folder that passed the checks of pickedFolder() as the move started. */
    private static List<String> customNote(Context c, File root) {
        List<String> notes = new ArrayList<>();
        if (usableCustom(c, root)) notes.add(CUSTOM);
        return notes;
    }

    /** Notes in game_storage.new that this move is about to create the title's folder on the target. */
    static void markInstalled(Context c, String title) throws IOException {
        File target = readRoot(c, MOVING_FILE);
        List<String> notes = readNotes(c, MOVING_FILE);
        if (target == null || !writeMarker(c, MOVING_FILE, target, addTo(notes, title)))
            throw new IOException("Can't write the storage setting.");
    }

    private static List<String> addTo(List<String> list, String item) {
        if (!list.contains(item)) list.add(item);
        return list;
    }

    /**
     * Step 4 of a move: files/game_storage.old names the old root, then game_storage the new one, then
     * game_storage.new goes. Until the setting is written the old root is the active one and stays whole.
     */
    static void commitMove(Context c, File from, File target) throws IOException {
        if (!writeMarker(c, MOVED_FILE, from, customNote(c, from))) throw new IOException("Can't write the storage setting.");
        if (!setGamesDir(c, target)) throw new IOException("Can't write the storage setting.");
        new File(c.getFilesDir(), MOVING_FILE).delete();
    }

    /**
     * What an interrupted move left (the caller checks that no setup is running): with game_storage.new, a copy on the
     * target while the old root is still the chosen one (its .setup and the titles the move noted are deleted, no
     * other); with game_storage.old, the old root's titles and .setup after the setting moved to the new root. A
     * marker stays while the folders it is about can't be reached (the card is out), and when a delete fails.
     */
    static void finishPendingDelete(Context c) {
        File active = gamesDir(c);
        if (active == null) return;
        File moving = readRoot(c, MOVING_FILE);
        if (moving != null && !trusted(c, MOVING_FILE, moving) && foreign(c, MOVING_FILE, moving)) dropMarker(c, MOVING_FILE, moving);
        else if (moving != null && trusted(c, MOVING_FILE, moving)) {
            try {
                if (!moving.equals(active)) {
                    deleteTree(c, new File(moving, STAGING));
                    List<String> noted = readNotes(c, MOVING_FILE);
                    for (String t : TITLES) if (noted.contains(t)) deleteTree(c, new File(moving, t));
                }
                new File(c.getFilesDir(), MOVING_FILE).delete();
            } catch (IOException e) {
                android.util.Log.w("LGPE", "storage: " + e);
            }
        }
        File moved = readRoot(c, MOVED_FILE);
        if (moved != null && !moved.equals(active) && !trusted(c, MOVED_FILE, moved) && foreign(c, MOVED_FILE, moved))
            dropMarker(c, MOVED_FILE, moved);
        else if (moved != null && (moved.equals(active) || trusted(c, MOVED_FILE, moved))) {
            try {
                if (!moved.equals(active)) {
                    deleteTree(c, new File(moved, STAGING));
                    for (String t : TITLES) deleteTree(c, new File(moved, t));
                }
                new File(c.getFilesDir(), MOVED_FILE).delete();
            } catch (IOException e) {
                android.util.Log.w("LGPE", "storage: " + e);
            }
        }
    }

    /** Whether a marker's root is one of the volumes' games folders, or a custom folder the marker says was checked. */
    private static boolean trusted(Context c, String marker, File root) {
        for (Candidate k : candidates(c)) if (k.games.equals(root)) return true;
        return readNotes(c, marker).contains(CUSTOM) && usableCustom(c, root);
    }

    /** Whether a marker's root can never be one of ours: not in the app's folder on a volume, and not noted as custom. */
    private static boolean foreign(Context c, String marker, File root) {
        return !underAppData(c, root) && !readNotes(c, marker).contains(CUSTOM);
    }

    private static void dropMarker(Context c, String marker, File root) {
        android.util.Log.w("LGPE", "storage: dropped " + marker + ", it names " + root + " (not a games folder)");
        new File(c.getFilesDir(), marker).delete();
    }

    /** Puts the finished setup in place of the title's folder (see the class comment). */
    static void install(Context c, File games, File staging, String title) throws IOException {
        File target = new File(games, title), old = new File(games, OLD + title);
        if (old.exists()) deleteTree(c, old);  // (an earlier install's, finished but not cleaned)
        boolean hadOld = target.exists();
        if (hadOld) Files.move(target.toPath(), old.toPath(), StandardCopyOption.ATOMIC_MOVE);
        try {
            Files.move(staging.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            if (hadOld) Files.move(old.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE);
            throw e;
        }
        if (!hadOld) return;
        File[] kept = old.listFiles();
        if (kept != null) {
            for (File f : kept) {
                File to = new File(target, f.getName());
                // (the player's own files: what the setup made itself is new, and its hidden work folders are not kept)
                if (!f.getName().startsWith(".") && !to.exists()) Files.move(f.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE);
            }
        }
        deleteTree(c, old);
    }

    private static List<File> customRoots(Context c) {
        List<File> list = new ArrayList<>();
        File stored = customRoot(c);
        if (stored != null) list.add(stored);
        for (String marker : new String[] {MOVING_FILE, MOVED_FILE}) {
            File f = readRoot(c, marker);
            if (f != null && readNotes(c, marker).contains(CUSTOM) && usableCustom(c, f)) list.add(f);
        }
        return list;
    }

    /** Whether a canonical path (with its trailing separator) is a title, staging or old folder directly in the root. */
    private static boolean inCustomRoot(File root, String path) throws IOException {
        String prefix = root.getCanonicalPath() + File.separator;
        if (!path.startsWith(prefix) || path.length() == prefix.length()) return false;
        String first = path.substring(prefix.length(), path.indexOf(File.separatorChar, prefix.length()));
        if (first.equals(STAGING) || first.startsWith(OLD)) return true;
        for (String t : TITLES) if (t.equals(first)) return true;
        return false;
    }

    /**
     * Deletes one of the app's own folders (a title, a setup's work folder, an old install, the setup kit), links not
     * followed. Refuses anything outside the
     * app's storage: its internal files, its folder on each volume, and, in the custom games root (the stored one, or
     * the one a move's marker names as checked custom), only <root>/<title>, <root>/.setup and <root>/.old-*: never
     * the root itself.
     */
    static void deleteTree(Context c, File dir) throws IOException {
        if (!Files.exists(dir.toPath(), LinkOption.NOFOLLOW_LINKS)) return;
        String path = dir.getCanonicalPath() + File.separator;
        boolean ours = path.startsWith(c.getFilesDir().getCanonicalPath() + File.separator);
        for (File root : c.getExternalFilesDirs(null))
            if (root != null && path.startsWith(root.getCanonicalPath() + File.separator)) ours = true;
        if (!ours) for (File custom : customRoots(c)) if (inCustomRoot(custom, path)) ours = true;
        if (!ours) throw new IOException("Refusing to delete " + dir + ": not in the app's storage");
        if (!ownedName(dir.getCanonicalFile().getName()))
            throw new IOException("Refusing to delete " + dir + ": not a setup, title, old install or the setup kit");
        Files.walkFileTree(dir.toPath(), new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path d, IOException e) throws IOException {
                if (e != null) throw e;
                Files.delete(d);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    /** The names deleteTree takes: a setup's work folder, a title, an old install, the setup kit. */
    private static boolean ownedName(String name) {
        if (name.equals(STAGING) || name.equals(KIT) || name.startsWith(OLD)) return true;
        for (String t : TITLES) if (t.equals(name)) return true;
        return false;
    }

    /** The storage lock, held until closed. It is per process: the setup service and the picker exclude each other. */
    static final class StorageLock implements AutoCloseable {
        private final RandomAccessFile file;
        private final FileLock lock;

        private StorageLock(RandomAccessFile file, FileLock lock) {
            this.file = file;
            this.lock = lock;
        }

        @Override
        public void close() throws IOException {
            try {
                lock.release();
            } finally {
                file.close();
            }
        }
    }

    /** Waits for the storage lock: a setup or move runs for as long as it holds it, and the picker's tidy-up waits too. */
    static StorageLock lockStorage(Context c) throws IOException {
        StorageLock held = acquireStorage(c, true);
        if (held == null) throw new IOException("The game storage lock is already held by this process.");
        return held;
    }

    /** Takes the storage lock if no other process holds it, else null: the caller then leaves the games alone. */
    static StorageLock tryLockStorage(Context c) throws IOException {
        return acquireStorage(c, false);
    }

    private static StorageLock acquireStorage(Context c, boolean wait) throws IOException {
        File path = new File(c.getFilesDir(), LOCK_FILE);
        RandomAccessFile file = new RandomAccessFile(path, "rw");
        try {
            FileLock lock = wait ? file.getChannel().lock() : file.getChannel().tryLock();
            if (lock != null) return new StorageLock(file, lock);
        } catch (OverlappingFileLockException e) {
            // (this process holds it already: the caller gives up, as with another process)
        } catch (IOException e) {
            file.close();
            throw new IOException("Couldn't lock the game storage at " + path + ": " + e.getMessage(), e);
        }
        file.close();
        return null;
    }
}
