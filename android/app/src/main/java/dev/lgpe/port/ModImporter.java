package dev.lgpe.port;

import android.content.Context;
import android.net.Uri;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Cerulean's mod importer. A Let's Go mod is a LayeredFS pack: replacement RomFS files under a romfs/ folder, often in
 * atmosphere/titles|contents/<title id>/ (the runtime serves them in place of the game's: runtime/mods.c,
 * runtime/services/fs.c). The chosen game's romfs/ is copied to files/mods/<id>/romfs; the active list is the runtime's
 * (larecomp.ini "mod"), applied when the game boots. Two kinds are taken:
 *  - a data hack Cerulean knows (KNOWN): Pokémon, moves, encounters and trainers (DATA_FOLDERS). It gets a
 *    cerulean-mod.properties, which is what gives it a save of its own (runtime/mods.c mods_save_tag);
 *  - any other mod that leaves the game's data alone (GAMEPLAY_PATHS): models, textures, sounds, text. Experimental.
 *    No properties file, so it plays on the save that is already in use.
 * Code mods (exefs, IPS, cheats) can't apply to the recompiled game.
 */
final class ModImporter {
    static final String PIKACHU_TITLE = "010003F003A34000", EEVEE_TITLE = "0100187003A36000";
    static final String INFO_FILE = "cerulean-mod.properties";

    /** The RomFS folders a data hack may replace files in: Pokémon, moves, evolutions, encounters, trainers. */
    static final String[] DATA_FOLDERS = {
        "bin/pokelib/personal/", "bin/pokelib/waza/", "bin/pokelib/evolution/",
        "bin/field/param/encount/", "bin/trainer/trainer_data/", "bin/trainer/trainer_poke/",
    };

    /** RomFS paths that change how the game plays or what a save holds: only a KNOWN data hack may replace them. */
    private static final String[] GAMEPLAY_PATHS = {
        "bin/pokelib/", "bin/trainer/", "bin/field/param/", "bin/script/", "bin/script_event_data/", "bin/flagwork/",
        "bin/battle/ai_script/", "bin/battle/data_table/", "bin/archive/script_amx.gfpak",
        "bin/archive/waza_oboe.gfpak",
    };

    private static final int MAX_FILES = 20000, MAX_ID = 48;
    private static final long MAX_BYTES = 4L << 30, FREE_RESERVE = 1L << 30;

    /** A data hack Cerulean supports: recognized by its readme or by the files it must have. */
    static final class Known {
        final String id, name, author, summary, readme;
        final String[] required;  // RomFS paths it must replace
        Known(String id, String name, String author, String summary, String readme, String... required) {
            this.id = id; this.name = name; this.author = author; this.summary = summary; this.readme = readme;
            this.required = required;
        }
    }

    static final Known[] KNOWN = {
        new Known("polished-pikachu-enhanced-eevee", "Polished Pikachu & Enhanced Eevee", "Dio Vento",
                  "Reworked boss trainers, 75% EXP, all 151 in the wild, trade evolutions at Lv. 42, "
                  + "partner moves rebalanced.",
                  "polished_pikachu_enhanced_eevee",
                  "bin/pokelib/personal/personal_total.bin", "bin/pokelib/waza/waza_data.bin",
                  "bin/field/param/encount/encount_data_p.bin", "bin/field/param/encount/encount_data_e.bin"),
    };

    static final class Result {
        boolean ok;
        String id, name, message;
        String note;      // what was left out, or null
        boolean ownSave;  // a data hack: it plays a save of its own
    }

    /** One installed mod (a folder under files/mods with a romfs/). */
    static final class Installed {
        String id, name, author, summary;
        boolean ownSave;  // has the properties file (runtime/mods.c mods_save_tag)
    }

    private interface Source { InputStream open() throws IOException; }

    static File modsDir(Context ctx) { return new File(ctx.getFilesDir(), "mods"); }

    /** The mods switched on, in order (larecomp.ini "mod", written by the sidebar). */
    static List<String> active(Context ctx) {
        List<String> out = new ArrayList<>();
        try (java.io.BufferedReader r = new java.io.BufferedReader(
                 new java.io.FileReader(new File(ctx.getFilesDir(), "larecomp.ini")))) {
            for (String l; (l = r.readLine()) != null; ) {
                l = l.trim();
                if (!l.startsWith("mod") || !l.substring(3).trim().startsWith("=")) continue;
                out.clear();  // (a later line wins, as in the runtime's settings)
                for (String m : l.substring(l.indexOf('=') + 1).split("\\|"))
                    if (!m.trim().isEmpty()) out.add(m.trim());
            }
        } catch (IOException ignored) { }  // (no settings yet: nothing is on)
        return out;
    }

    static List<Installed> installed(Context ctx) {
        List<Installed> out = new ArrayList<>();
        File[] dirs = modsDir(ctx).listFiles();
        if (dirs == null) return out;
        java.util.Arrays.sort(dirs);
        for (File d : dirs) {
            if (!d.isDirectory() || d.getName().startsWith(".") || !new File(d, "romfs").isDirectory()) continue;
            Installed m = new Installed();
            m.id = d.getName();
            m.name = m.id;
            m.ownSave = new File(d, INFO_FILE).isFile();
            Properties p = new Properties();
            try (InputStream in = new FileInputStream(new File(d, INFO_FILE))) {
                p.load(new java.io.InputStreamReader(in, java.nio.charset.StandardCharsets.UTF_8));
                m.name = p.getProperty("name", m.id);
                m.author = p.getProperty("author");
                m.summary = p.getProperty("summary");
            } catch (IOException ignored) { }
            out.add(m);
        }
        return out;
    }

    static Result importZip(Context ctx, Uri uri, boolean pikachu) {
        String file = SafFolder.displayName(ctx.getContentResolver(), uri);
        return importFrom(ctx, () -> ctx.getContentResolver().openInputStream(uri), file, pikachu);
    }

    private static Result fail(String message) {
        Result r = new Result();
        r.message = message;
        return r;
    }

    /** Archive entries that are not part of any mod: folders and what macOS adds beside the files. */
    private static boolean skipped(ZipEntry e, String n) {
        // (a folder: "/" at the end once Windows' \ is turned into / - isDirectory doesn't see those)
        return e.isDirectory() || n.endsWith("/") || n.startsWith("__MACOSX/")
               || n.substring(n.lastIndexOf('/') + 1).startsWith("._");
    }

    private static boolean under(String path, String[] prefixes) {
        for (String p : prefixes) if (path.startsWith(p)) return true;
        return false;
    }

    /**
     * A folder name for an asset mod, from the archive's name: it goes into a "a|b" line of larecomp.ini and into a
     * path, so only letters, digits, spaces, '-', '.' and '_', no leading dot and no "..".
     */
    private static String idFrom(String file) {
        String base = file.toLowerCase(Locale.ROOT).endsWith(".zip") ? file.substring(0, file.length() - 4) : file;
        String id = base.replaceAll("[^A-Za-z0-9 ._-]", "_").replaceAll("\\.{2,}", ".");
        if (id.length() > MAX_ID) id = id.substring(0, MAX_ID);
        id = id.replaceAll("^[. ]+|[. ]+$", "");
        if (id.isEmpty()) id = "mod";
        for (Known k : KNOWN) if (id.equalsIgnoreCase(k.id)) return id + "-assets";
        return id;
    }

    private static Result importFrom(Context ctx, Source src, String file, boolean pikachu) {
        // (many mods are shared as .rar or .7z, which Android can't unpack)
        try (InputStream in = src.open()) {
            byte[] m = Streams.readUpTo(in, 4);
            if (m.length == 4 && (m[0] == 'R' && m[1] == 'a' && m[2] == 'r' && m[3] == '!'
                                  || m[0] == '7' && m[1] == 'z' && m[2] == (byte) 0xBC && m[3] == (byte) 0xAF))
                return fail("This is a .rar or .7z archive. Unpack it and make a .zip of it, with its romfs folder.");
        } catch (IOException e) {
            return fail("Couldn't read the file.");
        }

        // ---- pass 1: the names, the romfs/ folders, which mod this is
        Map<String, List<String>> byRoot = new HashMap<>();  // "…/romfs/" -> RomFS paths under it
        Map<String, Long> sizes = new HashMap<>();
        String readme = "";
        boolean code = false;
        int entries = 0;
        try (ZipInputStream zin = new ZipInputStream(src.open())) {
            for (ZipEntry e; (e = zin.getNextEntry()) != null; ) {
                String n = e.getName().replace('\\', '/');
                if (skipped(e, n)) continue;
                if (++entries > MAX_FILES) return fail("The archive has too many files. Not imported.");
                String lower = n.toLowerCase(Locale.ROOT);
                if (lower.endsWith(".txt") && lower.contains("readme")) readme += " " + lower;
                code |= lower.contains("exefs") || lower.endsWith(".ips");
                int at = lower.startsWith("romfs/") ? 0 : lower.indexOf("/romfs/") + 1;
                if (at <= 0 && !lower.startsWith("romfs/")) continue;
                String root = n.substring(0, at + 6), rel = n.substring(at + 6);
                if (rel.isEmpty()) continue;
                if (rel.contains("..") || rel.startsWith("/")) return fail("The archive has unsafe paths. Not imported.");
                byRoot.computeIfAbsent(root, k -> new ArrayList<>()).add(rel);
                if (rel.equals("bin/pokelib/personal/personal_total.bin")) {  // (its size is checked below)
                    long size = e.getSize();
                    if (size < 0) {  // (not in the entry's header: measured by reading it)
                        size = 0;
                        byte[] buf = new byte[65536];
                        for (int k; (k = zin.read(buf)) > 0 && size <= MAX_BYTES; ) size += k;
                    }
                    sizes.put(n, size);
                }
            }
        } catch (IOException | IllegalArgumentException e) {
            return fail("Couldn't read the file as a .zip archive.");
        }
        if (byRoot.isEmpty())
            return fail(code ? "This is a code mod (exefs / IPS). Code mods can't run in Cerulean."
                             : "No romfs/ folder in this .zip: it isn't a Let's Go mod.");

        // the chosen game's romfs/ (atmosphere/titles|contents/<title id>/romfs/), else the other's, else any
        String mine = pikachu ? PIKACHU_TITLE : EEVEE_TITLE, other = pikachu ? EEVEE_TITLE : PIKACHU_TITLE;
        List<String> roots = new ArrayList<>(), others = new ArrayList<>();
        for (String r : byRoot.keySet()) {
            if (r.toUpperCase(Locale.ROOT).contains(mine)) roots.add(r);
            if (r.toUpperCase(Locale.ROOT).contains(other)) others.add(r);
        }
        if (roots.isEmpty()) roots = others;
        if (roots.isEmpty()) roots.addAll(byRoot.keySet());
        if (roots.size() > 1)
            return fail("This .zip holds several versions of the mod. Make a .zip with only the one you want.");
        String root = roots.get(0);
        List<String> files = byRoot.get(root);

        Known known = null;
        for (Known k : KNOWN) {
            boolean all = true;
            for (String req : k.required) all &= files.contains(req);
            if (all || readme.contains(k.readme)) { known = k; break; }
        }
        if (known != null) {
            for (String f : files)
                if (!under(f, DATA_FOLDERS)) return fail(known.name + ": " + f + " isn't part of it. Not imported.");
            for (String req : known.required)
                if (!files.contains(req)) return fail(known.name + ": " + req + " is missing. The archive may be incomplete.");
            Long personal = sizes.get(root + "bin/pokelib/personal/personal_total.bin");
            if (personal != null && (personal == 0 || personal % 0x54 != 0))
                return fail(known.name + ": personal_total.bin has an unexpected size. Not imported.");
        } else {
            for (String f : files)
                if (under(f, GAMEPLAY_PATHS))
                    return fail("This mod changes game data (" + f + "). Of the data hacks, only " + KNOWN[0].name
                                + " is supported.");
        }

        // ---- pass 2: the chosen romfs/ into mods/.import, then renamed into place
        String id = known != null ? known.id : idFrom(file);
        File mods = modsDir(ctx), tmp = new File(mods, ".import"), dst = new File(mods, id);
        // (never over an installed mod: a running game may be reading its files)
        if (new File(dst, "romfs").isDirectory())
            return fail("\"" + id + "\" is already imported. To import it again, remove it first: on the first screen, "
                        + "hold the game (or press X / Y), then Mods.");
        deleteTree(tmp);
        if (!new File(tmp, "romfs").mkdirs()) return fail("Couldn't write to the app's mods folder.");
        long room = Math.min(MAX_BYTES, tmp.getUsableSpace() - FREE_RESERVE), written = 0;
        try (ZipInputStream zin = new ZipInputStream(src.open())) {
            byte[] buf = new byte[65536];
            for (ZipEntry e; (e = zin.getNextEntry()) != null; ) {
                String n = e.getName().replace('\\', '/');
                if (skipped(e, n) || !n.startsWith(root)) continue;
                String rel = n.substring(root.length());
                if (rel.isEmpty() || rel.contains("..")) continue;
                File out = new File(tmp, "romfs/" + rel);
                File parent = out.getParentFile();
                if (parent != null && !parent.isDirectory() && !parent.mkdirs()) throw new IOException("mkdir " + parent);
                try (OutputStream os = new FileOutputStream(out)) {
                    for (int k; (k = zin.read(buf)) > 0; ) {
                        if ((written += k) > room) throw new IOException("not enough free space for it");
                        os.write(buf, 0, k);
                    }
                }
            }
            if (known != null) {
                Properties p = new Properties();
                p.setProperty("name", known.name);
                p.setProperty("author", known.author);
                p.setProperty("summary", known.summary);
                p.setProperty("game", pikachu ? "pikachu" : "eevee");
                try (OutputStream os = new FileOutputStream(new File(tmp, INFO_FILE))) {
                    p.store(new java.io.OutputStreamWriter(os, java.nio.charset.StandardCharsets.UTF_8), "Cerulean mod");
                }
            }
        } catch (IOException | IllegalArgumentException e) {
            deleteTree(tmp);
            return fail("Couldn't unpack the mod: " + e.getMessage());
        }
        deleteTree(dst);  // (what is left of a folder without a romfs/)
        if (!tmp.renameTo(dst)) { deleteTree(tmp); return fail("Couldn't install the mod into the app's mods folder."); }
        Result r = new Result();
        r.ok = true;
        r.id = id;
        r.name = known != null ? known.name : id;
        r.ownSave = known != null;
        r.note = code ? "Its code changes (exefs / IPS) were left out: they can't run in Cerulean." : null;
        return r;
    }

    /**
     * Writes the active list into larecomp.ini from outside the game (SetupActivity, with no game process running; in
     * game the runtime writes it). The other lines stay as they are.
     */
    static void setActive(Context ctx, List<String> list) throws IOException {
        File ini = new File(ctx.getFilesDir(), "larecomp.ini"), tmp = new File(ctx.getFilesDir(), "larecomp.ini.tmp");
        StringBuilder out = new StringBuilder();
        if (ini.isFile())
            for (String l : new String(Files.readAllBytes(ini.toPath()), StandardCharsets.ISO_8859_1).split("\n"))
                if (!l.trim().matches("mod\\s*=.*")) out.append(l).append('\n');
        out.append("mod = ").append(String.join("|", list)).append('\n');
        try (FileOutputStream os = new FileOutputStream(tmp)) {
            os.write(out.toString().getBytes(StandardCharsets.ISO_8859_1));  // (ids are ASCII; other bytes unchanged)
            os.getFD().sync();
        }
        Files.move(tmp.toPath(), ini.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    /** Removes an installed mod (only folders under files/mods). */
    static void remove(Context ctx, String id) {
        if (id == null || id.isEmpty() || id.contains("/") || id.contains("..")) return;
        deleteTree(new File(modsDir(ctx), id));
    }

    private static void deleteTree(File f) {
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteTree(k);
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }
}
