package com.winlator.contents;

import android.content.Context;
import android.util.Log;

import com.winlator.core.FileUtils;
import com.winlator.core.WineRegistryEditor;

import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/* A Windows component package (.wcp / .tzst with "type": "WinComponent"): what an installer
 * leaves in a prefix, applied to a container without running the installer.
 *
 * Layout inside the package:
 *   profile.json   "winComponent": {"dllOverrides": {"mscoree": "native,builtin"}}  (optional)
 *   drive_c/...    files copied over the container's drive_c
 *   system.reg     keys/values merged into the container's system.reg (Wine format, optional)
 *   user.reg       same for user.reg (optional)
 *
 * Containers keep the chosen packages in the extra "componentPackages" (comma separated entry
 * names); the ones already copied in are kept in "componentPackagesApplied". */
public final class WinComponentPackage {
    public static final String EXTRA_SELECTED = "componentPackages";
    public static final String EXTRA_APPLIED = "componentPackagesApplied";
    private static final String TAG = "WinComponentPackage";

    private WinComponentPackage() {}

    public static List<ContentProfile> getInstalled(ContentsManager manager) {
        ArrayList<ContentProfile> result = new ArrayList<>();
        List<ContentProfile> profiles = manager.getProfiles(ContentProfile.ContentType.CONTENT_TYPE_WINCOMPONENT);
        if (profiles != null) {
            for (ContentProfile profile : profiles) if (profile.remoteUrl == null) result.add(profile);
        }
        return result;
    }

    public static List<String> splitList(String value) {
        ArrayList<String> list = new ArrayList<>();
        if (value == null || value.isEmpty()) return list;
        for (String item : value.split(",")) if (!item.isEmpty()) list.add(item);
        return list;
    }

    public static boolean isValidPackageDir(File dir) {
        return new File(dir, "drive_c").isDirectory();
    }

    /* copies the files, merges the registry and sets the dll overrides; the wineserver of the
     * prefix must not be running */
    public static boolean apply(Context context, ContentProfile profile, File wineprefix) {
        File dir = ContentsManager.getInstallDir(context, profile);
        File srcDriveC = new File(dir, "drive_c");
        if (!srcDriveC.isDirectory()) return false;

        if (!FileUtils.copy(srcDriveC, new File(wineprefix, "drive_c"))) {
            Log.w(TAG, "copy failed for "+profile.verName);
            return false;
        }

        for (String name : new String[]{"system.reg", "user.reg"}) {
            File pkgReg = new File(dir, name);
            File prefixReg = new File(wineprefix, name);
            if (pkgReg.isFile() && prefixReg.isFile() && !mergeRegistry(prefixReg, pkgReg)) {
                Log.w(TAG, "registry merge failed for "+name);
                return false;
            }
        }

        try {
            JSONObject profileJSON = new JSONObject(FileUtils.readString(new File(dir, ContentsManager.PROFILE_NAME)));
            JSONObject component = profileJSON.optJSONObject("winComponent");
            JSONObject overrides = component != null ? component.optJSONObject("dllOverrides") : null;
            if (overrides != null && overrides.length() > 0) {
                try (WineRegistryEditor editor = new WineRegistryEditor(new File(wineprefix, "user.reg"))) {
                    Iterator<String> keys = overrides.keys();
                    while (keys.hasNext()) {
                        String key = keys.next();
                        editor.setStringValue("Software\\Wine\\DllOverrides", key, overrides.getString(key));
                    }
                }
            }
        }
        catch (Exception e) {
            Log.w(TAG, "bad profile for "+profile.verName, e);
            return false;
        }
        return true;
    }

    private static final Pattern SECTION = Pattern.compile("^\\[(.*)\\]( \\d+)?$");
    private static final Pattern VALUE_NAME = Pattern.compile("^(@|\"(?:[^\"\\\\]|\\\\.)*\")=");

    private static class Section {
        final String name;
        final String stamp;
        final ArrayList<String> lines = new ArrayList<>();

        Section(String name, String stamp) {
            this.name = name;
            this.stamp = stamp;
        }
    }

    private static String valueName(String raw) {
        Matcher m = VALUE_NAME.matcher(raw);
        return m.find() ? m.group(1).toLowerCase() : raw;
    }

    /* header lines before the first key go to header (when not null) */
    private static LinkedHashMap<String, Section> parse(String text, ArrayList<String> header) {
        LinkedHashMap<String, Section> sections = new LinkedHashMap<>();
        List<String> lines = Arrays.asList(text.split("\n", -1));
        Section current = null;
        int i = 0;
        while (i < lines.size()) {
            String line = lines.get(i++);
            if (line.startsWith("[")) {
                Matcher m = SECTION.matcher(line);
                if (m.matches()) {
                    String key = m.group(1).toLowerCase();
                    current = sections.get(key);
                    if (current == null) {
                        current = new Section(m.group(1), m.group(2) != null ? m.group(2) : "");
                        sections.put(key, current);
                    }
                    continue;
                }
            }
            if (current == null) {
                if (header != null) header.add(line);
                continue;
            }
            StringBuilder raw = new StringBuilder(line);
            while (line.endsWith("\\") && i < lines.size()) {
                line = lines.get(i++);
                raw.append('\n').append(line);
            }
            if (raw.length() > 0) current.lines.add(raw.toString());
        }
        return sections;
    }

    static boolean mergeRegistry(File target, File pkg) {
        ArrayList<String> header = new ArrayList<>();
        LinkedHashMap<String, Section> targetSections = parse(FileUtils.readString(target), header);
        LinkedHashMap<String, Section> pkgSections = parse(FileUtils.readString(pkg), null);

        for (Section src : pkgSections.values()) {
            String key = src.name.toLowerCase();
            Section dst = targetSections.get(key);
            if (dst == null) {
                dst = new Section(src.name, src.stamp);
                targetSections.put(key, dst);
            }
            for (String raw : src.lines) {
                if (raw.startsWith("#")) {
                    if (!raw.startsWith("#time=") && !dst.lines.contains(raw)) dst.lines.add(0, raw);
                    continue;
                }
                String name = valueName(raw);
                int found = -1;
                for (int j = 0; j < dst.lines.size(); j++) {
                    String line = dst.lines.get(j);
                    if (!line.startsWith("#") && valueName(line).equals(name)) {
                        found = j;
                        break;
                    }
                }
                if (found >= 0) dst.lines.set(found, raw);
                else dst.lines.add(raw);
            }
        }

        StringBuilder out = new StringBuilder();
        int end = header.size();
        while (end > 0 && header.get(end - 1).isEmpty()) end--;
        for (int i = 0; i < end; i++) out.append(header.get(i)).append('\n');
        out.append('\n');
        for (Section section : targetSections.values()) {
            out.append('[').append(section.name).append(']').append(section.stamp).append('\n');
            for (String line : section.lines) out.append(line).append('\n');
            out.append('\n');
        }
        File tmp = new File(target.getPath()+".tmp");
        if (!FileUtils.writeString(tmp, out.toString())) return false;
        return tmp.renameTo(target);
    }
}
