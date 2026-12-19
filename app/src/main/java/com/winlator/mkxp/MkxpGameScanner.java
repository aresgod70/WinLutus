package com.winlator.mkxp;

import android.util.Log;

import com.winlator.core.FileUtils;

import java.io.File;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Finds RPG Maker XP (RGSS1), VX (RGSS2), and VX Ace (RGSS3) games runnable
 * natively by mkxp-z.
 */
public class MkxpGameScanner {
    private static final int MAX_DEPTH = 2;

    public static class Candidate {
        public final File gameDir;
        public final MkxpEngine engine;
        public final String name;
        public final boolean alreadyAdded;

        public Candidate(File gameDir, MkxpEngine engine, String name, boolean alreadyAdded) {
            this.gameDir = gameDir;
            this.engine = engine;
            this.name = name;
            this.alreadyAdded = alreadyAdded;
        }
    }

    public static List<Candidate> scan(File root, Set<String> existing) {
        List<Candidate> results = new ArrayList<>();
        if (root != null && root.isDirectory()) {
            scan(root, 0, existing, results);
            results.sort((a, b) -> a.name.compareToIgnoreCase(b.name));
        }
        return results;
    }

    private static void scan(File dir, int depth, Set<String> existing, List<Candidate> results) {
        Candidate candidate = detect(dir, existing);
        if (candidate != null) {
            results.add(candidate);
            return;
        }
        if (depth >= MAX_DEPTH) return;

        File[] zipFiles = dir.listFiles((d, name) -> name.toLowerCase(Locale.ENGLISH).endsWith(".zip"));
        if (zipFiles != null) {
            Arrays.sort(zipFiles, (a, b) -> a.getName().compareToIgnoreCase(b.getName()));
            for (File zipFile : zipFiles) {
                if (!zipFile.isFile() || zipFile.getName().startsWith(".")) continue;
                Candidate zipCandidate = detectZip(zipFile, existing);
                if (zipCandidate != null) results.add(zipCandidate);
            }
        }

        File[] subDirs = dir.listFiles(File::isDirectory);
        if (subDirs == null) return;
        Arrays.sort(subDirs, (a, b) -> a.getName().compareToIgnoreCase(b.getName()));
        for (File subDir : subDirs) {
            if (subDir.getName().startsWith(".")) continue;
            scan(subDir, depth + 1, existing, results);
        }
    }

    public static boolean isValidGameDir(File dir) {
        if (dir == null) return false;
        if (dir.isFile() && dir.getName().toLowerCase(Locale.ENGLISH).endsWith(".zip")) {
            return detectZip(dir, null) != null;
        }
        return detect(dir, null) != null;
    }

    /**
     * Detects a .zip archive that mkxp-z / PhysFS can run directly without extraction:
     * - Unencrypted ZIP whose entry names are UTF-8, or carry a UTF-8 Info-ZIP
     *   Unicode Path field (see ZipNames); other Shift-JIS names won't match in PhysFS
     * - Flat root layout (Data/Scripts.*) or 1-level wrapper subfolder (<folder>/Data/Scripts.*)
     *   (skips deeper nesting and encrypted-only .rgssad/.rgss2a/.rgss3a zips)
     */
    public static Candidate detectZip(File zipFile, Set<String> existing) {
        if (zipFile == null || !zipFile.isFile()) return null;
        if (!zipFile.getName().toLowerCase(Locale.ENGLISH).endsWith(".zip")) return null;

        try (ZipFile zf = ZipNames.open(zipFile)) {
            MkxpEngine engine = null;
            ZipEntry scriptsEntry = null;
            boolean foundAtRoot = false;
            Enumeration<? extends ZipEntry> entries = zf.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String name = ZipNames.name(entry);
                if (name == null) {
                    // Non-UTF-8 (e.g. Shift-JIS) filenames won't match in PhysFS.
                    Log.w("MkxpGameScanner", "Skip zip (non-UTF8 entry): " + zipFile.getName() + " -> " + entry.getName());
                    return null;
                }
                if (entry.isDirectory()) continue;
                String norm = name.replace('\\', '/');
                while (norm.startsWith("./")) norm = norm.substring(2);
                while (norm.startsWith("/")) norm = norm.substring(1);
                String lower = norm.toLowerCase(Locale.ENGLISH);

                // Match "data/scripts.*" at root OR "<singleFolder>/data/scripts.*" (1 level deep).
                String relLower = lower;
                boolean isRoot = true;
                if (!lower.startsWith("data/")) {
                    int slash = lower.indexOf('/');
                    if (slash <= 0) continue;
                    String rest = lower.substring(slash + 1);
                    if (!rest.startsWith("data/")) continue;
                    relLower = rest;
                    isRoot = false;
                }
                if (!isRoot && foundAtRoot) continue;

                MkxpEngine candidateEngine = null;
                if (relLower.equals("data/scripts.rvdata2")) {
                    candidateEngine = MkxpEngine.RPG_MAKER_VX_ACE;
                }
                else if (relLower.equals("data/scripts.rvdata")) {
                    candidateEngine = MkxpEngine.RPG_MAKER_VX;
                }
                else if (relLower.equals("data/scripts.rxdata")) {
                    candidateEngine = MkxpEngine.RPG_MAKER_XP;
                }
                if (candidateEngine != null) {
                    if (isRoot || engine == null) {
                        engine = candidateEngine;
                        scriptsEntry = entry;
                        if (isRoot) foundAtRoot = true;
                    }
                }
            }
            if (engine == null || scriptsEntry == null) {
                Log.w("MkxpGameScanner", "Skip zip (no Scripts.* found): " + zipFile.getName());
                return null;
            }

            // Verify entry is readable (rejects password-encrypted or unsupported compression zips).
            try (InputStream in = zf.getInputStream(scriptsEntry)) {
                if (in.read() < 0) {
                    Log.w("MkxpGameScanner", "Skip zip (empty Scripts.*): " + zipFile.getName());
                    return null;
                }
            }

            String baseName = zipFile.getName();
            if (baseName.toLowerCase(Locale.ENGLISH).endsWith(".zip")) {
                baseName = baseName.substring(0, baseName.length() - 4);
            }
            boolean alreadyAdded = existing != null && existing.contains(MkxpGame.makeKey(zipFile));
            return new Candidate(zipFile, engine, baseName, alreadyAdded);
        }
        catch (Exception e) {
            Log.w("MkxpGameScanner", "Skip zip (exception): " + zipFile.getName() + " -> " + e);
            return null;
        }
    }

    public static Candidate detect(File dir, Set<String> existing) {
        if (dir == null || !dir.isDirectory()) return null;

        MkxpEngine engine = null;

        File gameIni = findChildIgnoreCase(dir, "Game.ini");
        if (gameIni != null && gameIni.isFile() && gameIni.length() > 0 && gameIni.length() < 512 * 1024) {
            IniInfo info = parseGameIni(gameIni);
            if (info != null) {
                engine = detectFromIni(info);
            }
        }

        if (engine == null) {
            engine = detectFromFiles(dir);
        }
        else {
            // Confirm at least one RGSS data/archive/dll artifact exists so a random
            // non-RGSS Game.ini doesn't false-positive.
            if (detectFromFiles(dir) == null && !hasRgssDll(dir)) {
                return null;
            }
        }

        if (engine == null) return null;

        String name = dir.getName();
        boolean alreadyAdded = existing != null && existing.contains(MkxpGame.makeKey(dir));
        return new Candidate(dir, engine, name, alreadyAdded);
    }

    private static class IniInfo {
        boolean hasGameSection;
        String library;
        String scripts;
        String title;
    }

    private static IniInfo parseGameIni(File file) {
        byte[] raw = FileUtils.read(file);
        if (raw == null || raw.length == 0) return null;

        String content = decodeIniBytes(raw);
        if (content == null) return null;

        IniInfo info = new IniInfo();
        boolean inGameSection = false;
        String[] lines = content.split("\\r?\\n");
        for (String rawLine : lines) {
            String line = rawLine.trim();
            if (line.isEmpty() || line.startsWith(";") || line.startsWith("#")) continue;
            if (line.startsWith("[") && line.endsWith("]")) {
                String section = line.substring(1, line.length() - 1).trim();
                inGameSection = section.equalsIgnoreCase("Game");
                if (inGameSection) info.hasGameSection = true;
                continue;
            }
            if (!inGameSection) continue;
            int eq = line.indexOf('=');
            if (eq <= 0) continue;
            String key = line.substring(0, eq).trim().toLowerCase(Locale.ENGLISH);
            String val = line.substring(eq + 1).trim();
            switch (key) {
                case "library":
                    info.library = val;
                    break;
                case "scripts":
                    info.scripts = val;
                    break;
                case "title":
                    info.title = val;
                    break;
            }
        }
        return info.hasGameSection ? info : null;
    }

    /** Decode Game.ini trying UTF-8 strictly first, then Windows-31J / Shift_JIS for JP games. */
    private static String decodeIniBytes(byte[] raw) {
        int offset = 0;
        if (raw.length >= 3 && (raw[0] & 0xFF) == 0xEF && (raw[1] & 0xFF) == 0xBB && (raw[2] & 0xFF) == 0xBF) {
            offset = 3;
            return new String(raw, offset, raw.length - offset, StandardCharsets.UTF_8);
        }
        if (raw.length >= 2 && (raw[0] & 0xFF) == 0xFF && (raw[1] & 0xFF) == 0xFE) {
            return new String(raw, 2, raw.length - 2, StandardCharsets.UTF_16LE);
        }

        try {
            CharsetDecoder utf8 = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
            return utf8.decode(ByteBuffer.wrap(raw, offset, raw.length - offset)).toString();
        }
        catch (CharacterCodingException e) {
            for (String csName : new String[]{"MS932", "Shift_JIS", "Windows-1252"}) {
                try {
                    if (Charset.isSupported(csName)) {
                        return new String(raw, offset, raw.length - offset, Charset.forName(csName));
                    }
                }
                catch (Exception ignored) {}
            }
            return new String(raw, offset, raw.length - offset, StandardCharsets.UTF_8);
        }
    }

    private static MkxpEngine detectFromIni(IniInfo info) {
        if (info.library != null) {
            String lib = info.library.toLowerCase(Locale.ENGLISH);
            if (lib.contains("rgss3")) return MkxpEngine.RPG_MAKER_VX_ACE;
            if (lib.contains("rgss2")) return MkxpEngine.RPG_MAKER_VX;
            if (lib.contains("rgss1")) return MkxpEngine.RPG_MAKER_XP;
        }
        if (info.scripts != null) {
            String scripts = info.scripts.toLowerCase(Locale.ENGLISH);
            if (scripts.endsWith(".rvdata2")) return MkxpEngine.RPG_MAKER_VX_ACE;
            if (scripts.endsWith(".rvdata")) return MkxpEngine.RPG_MAKER_VX;
            if (scripts.endsWith(".rxdata")) return MkxpEngine.RPG_MAKER_XP;
        }
        return null;
    }

    private static MkxpEngine detectFromFiles(File dir) {
        File dataDir = findChildIgnoreCase(dir, "Data");
        if (dataDir != null && dataDir.isDirectory()) {
            if (findChildIgnoreCase(dataDir, "Scripts.rvdata2") != null) return MkxpEngine.RPG_MAKER_VX_ACE;
            if (findChildIgnoreCase(dataDir, "Scripts.rvdata") != null) return MkxpEngine.RPG_MAKER_VX;
            if (findChildIgnoreCase(dataDir, "Scripts.rxdata") != null) return MkxpEngine.RPG_MAKER_XP;
        }

        File[] files = dir.listFiles();
        if (files != null) {
            for (File f : files) {
                if (!f.isFile()) continue;
                String lower = f.getName().toLowerCase(Locale.ENGLISH);
                if (lower.endsWith(".rgss3a")) return MkxpEngine.RPG_MAKER_VX_ACE;
                if (lower.endsWith(".rgss2a")) return MkxpEngine.RPG_MAKER_VX;
                if (lower.endsWith(".rgssad")) return MkxpEngine.RPG_MAKER_XP;
            }
        }
        return null;
    }

    private static boolean hasRgssDll(File dir) {
        File[] roots = new File[]{dir, findChildIgnoreCase(dir, "System")};
        for (File root : roots) {
            if (root == null || !root.isDirectory()) continue;
            File[] files = root.listFiles();
            if (files == null) continue;
            for (File f : files) {
                if (!f.isFile()) continue;
                String lower = f.getName().toLowerCase(Locale.ENGLISH);
                if (lower.startsWith("rgss") && lower.endsWith(".dll")) return true;
            }
        }
        return false;
    }

    private static File findChildIgnoreCase(File dir, String name) {
        File direct = new File(dir, name);
        if (direct.exists()) return direct;
        File[] children = dir.listFiles();
        if (children == null) return null;
        for (File child : children) {
            if (child.getName().equalsIgnoreCase(name)) return child;
        }
        return null;
    }
}
