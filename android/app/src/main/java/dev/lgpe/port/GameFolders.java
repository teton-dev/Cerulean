package dev.lgpe.port;

import android.content.Context;
import android.os.Environment;
import android.os.StatFs;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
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
 * (getExternalFilesDirs/games): files/game_storage holds its path, and a missing or empty file means the device's.
 * A chosen root that is not there (the card is out, or was formatted and so has a new volume id) is never replaced by
 * the device's in silence: gamesDir() returns null.
 *
 * A setup (SetupService) builds a game in <root>/.setup and only then puts it in place: the installed folder is
 * renamed to .old-<title>, the new one takes its name, and what the player kept in the old folder that the setup does
 * not make is moved across before the old one is deleted. Renames on one file system are atomic, so a folder under
 * its title's name is always a whole install, and an interruption between the two renames is undone by recover().
 * Saves are elsewhere (the app's internal files: save/, save-pikachu/) and are never touched here.
 */
final class GameFolders {
    static final String[] TITLES = {"pikachu", "eevee"};
    static final String STAGING = ".setup";
    private static final String OLD = ".old-";

    private static final String STORAGE_FILE = "game_storage";

    enum State { MISSING, NEEDS_BUILD, READY }

    /** A place the games can live: a volume's app folder (its games root is "games" under it). */
    static final class Candidate {
        final String label;
        final File games;
        final long freeBytes;
        final boolean removable;

        private Candidate(String label, File games, long freeBytes, boolean removable) {
            this.label = label;
            this.games = games;
            this.freeBytes = freeBytes;
            this.removable = removable;
        }
    }

    private GameFolders() { }

    /**
     * The chosen games root (files/game_storage, read on every call), or null when that storage is unavailable: the
     * volume isn't mounted, or the stored path is not one of the places on offer any more.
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

    /** The player's own folder as the games root, or null (none is supported yet). */
    static File customRoot(Context c) {
        return null;
    }

    /** The mounted volumes the games can live on: the device's own storage and any SD card. */
    static List<Candidate> candidates(Context c) {
        List<Candidate> list = new ArrayList<>();
        StorageManager sm = c.getSystemService(StorageManager.class);
        for (File dir : c.getExternalFilesDirs(null)) {
            if (dir == null || !Environment.MEDIA_MOUNTED.equals(Environment.getExternalStorageState(dir))) continue;
            boolean removable;
            long free;
            try {
                removable = Environment.isExternalStorageRemovable(dir);
                free = new StatFs(dir.getPath()).getAvailableBytes();
            } catch (IllegalArgumentException e) {
                continue;
            }
            StorageVolume v = sm != null ? sm.getStorageVolume(dir) : null;
            String d = v != null ? v.getDescription(c) : null;
            list.add(new Candidate(d != null && !d.isEmpty() ? d : removable ? "SD card" : "Internal storage",
                                   new File(dir, "games"), free, removable));
        }
        return list;
    }

    /** Remembers the games root (the caller checks that no setup is running and nothing is installed). */
    static boolean setGamesDir(Context c, File games) {
        File dir = c.getFilesDir(), store = new File(dir, STORAGE_FILE), tmp = null;
        try {
            tmp = File.createTempFile(STORAGE_FILE, ".tmp", dir);
            try (FileOutputStream o = new FileOutputStream(tmp)) {
                o.write(games.getPath().getBytes(StandardCharsets.UTF_8));
                o.getFD().sync();
            }
            if (tmp.renameTo(store)) return true;
        } catch (IOException e) {
            android.util.Log.w("LGPE", "storage: " + e);
        }
        if (tmp != null) tmp.delete();
        return false;
    }

    /**
     * Checks that the file system under the games root takes the game's data file (over 4 GiB: FAT32 does not). The
     * free-space call can't tell, so a file of that size is made and removed again; an IOException says it can't be.
     */
    static void checkLargeFiles(File games) throws IOException {
        File probe = new File(games, ".probe");
        try (RandomAccessFile f = new RandomAccessFile(probe, "rw")) {
            f.setLength(4L << 30);
        } catch (IOException e) {
            throw new IOException("This SD card can't hold the game's 4.5 GB data file. Format it as exFAT, or set up on "
                                  + "internal storage.", e);
        } finally {
            probe.delete();
        }
    }

    /** A name for the games root in messages: the volume's, or the path. */
    static String label(Context c, File games) {
        for (Candidate k : candidates(c)) if (k.games.equals(games)) return k.label;
        return games.getPath();
    }

    /** Whether the games root is on a volume the player can take out (an SD card). */
    static boolean removable(Context c, File games) {
        for (Candidate k : candidates(c)) if (k.games.equals(games)) return k.removable;
        return false;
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

    /**
     * Deletes a folder of the app's own (the games, the setup kit), links not followed. Refuses anything outside the
     * app's storage: its internal files, its folder on each volume, and the custom games root.
     */
    static void deleteTree(Context c, File dir) throws IOException {
        if (!Files.exists(dir.toPath(), LinkOption.NOFOLLOW_LINKS)) return;
        String path = dir.getCanonicalPath() + File.separator;
        boolean ours = path.startsWith(c.getFilesDir().getCanonicalPath() + File.separator);
        for (File root : c.getExternalFilesDirs(null))
            if (root != null && path.startsWith(root.getCanonicalPath() + File.separator)) ours = true;
        File custom = customRoot(c);
        if (custom != null && path.startsWith(custom.getCanonicalPath() + File.separator)) ours = true;
        if (!ours) throw new IOException("Refusing to delete " + dir);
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
}
