package com.winlator.runtime;

import java.util.Locale;

/**
 * External companion runtime APK definitions for Ren'Py, Godot and YU-RIS games.
 * Primary packages use our own com.winlutus.runtime.* APKs; compatible
 * third-party runtimes (Tyranor Ren'Py 8.6 / JoiPlay plugins) are supported
 * as automatic fallbacks when installed.
 */
public enum ExternalEngineType {
    RENPY_7(
        "renpy7",
        "Ren'Py 7",
        Family.RENPY,
        "com.winlutus.runtime.renpy7",
        1L,
        "cyou.joiplay.runtime.renpy.v7d7d1",
        "cyou.joiplay.runtime.renpy.run",
        FallbackProtocol.JOIPLAY_RENPY,
        0L,
        "https://github.com/Weiss-UltimateSavior/RinneMobile/releases/download/test/RenPy-Plugin-7.7.1.apk"
    ),
    RENPY_85(
        "renpy85",
        "Ren'Py 8.5",
        Family.RENPY,
        "com.winlutus.runtime.renpy85",
        1L,
        "cyou.joiplay.runtime.renpy.v8d4d1",
        "cyou.joiplay.runtime.renpy.run",
        FallbackProtocol.JOIPLAY_RENPY,
        10100L,
        "https://github.com/Weiss-UltimateSavior/RinneMobile/releases/download/test/RenPyPlugin-8.5.3-1.02.00.apk"
    ),
    RENPY_86(
        "renpy86",
        "Ren'Py 8.6",
        Family.RENPY,
        "com.winlutus.runtime.renpy86",
        1L,
        "com.tyranor.runtime.renpy86",
        "com.tyranor.runtime.action.LAUNCH",
        FallbackProtocol.TYRANOR_RENPY86,
        8060003L,
        "https://github.com/t-satoru-Studio/renpy-android-runtime/releases/latest"
    ),
    GODOT_3(
        "godot3",
        "Godot 3",
        Family.GODOT,
        "com.winlutus.runtime.godot3",
        1L,
        "cyou.joiplay.runtime.godot3",
        "cyou.joiplay.runtime.godot3.run",
        FallbackProtocol.JOIPLAY_GODOT,
        10060L,
        "https://github.com/Weiss-UltimateSavior/RinneMobile/releases/download/test/Godot3-Plugin-1.00.60.apk"
    ),
    GODOT_4(
        "godot4",
        "Godot 4",
        Family.GODOT,
        "com.winlutus.runtime.godot4",
        1L,
        "cyou.joiplay.runtime.godot4",
        "cyou.joiplay.runtime.godot4.run",
        FallbackProtocol.JOIPLAY_GODOT,
        10100L,
        "https://github.com/Weiss-UltimateSavior/RinneMobile/releases/download/test/Godot4-Plugin-1.01.00.apk"
    ),
    YURIS(
        "yuris",
        "YU-RIS",
        Family.YURIS,
        "com.winlutus.runtime.yuris",
        1L,
        "com.tyranor.next.yuris",
        "com.tyranor.next.yuris.action.RUN",
        FallbackProtocol.TYRANOR_YURIS,
        4L,
        "https://github.com/SIRENA-Core/Tyranor-Next-YU-RIS/releases/latest"
    );

    public enum Family {
        RENPY,
        GODOT,
        YURIS
    }

    public enum FallbackProtocol {
        JOIPLAY_RENPY,
        TYRANOR_RENPY86,
        JOIPLAY_GODOT,
        TYRANOR_YURIS
    }

    public final String id;
    public final String title;
    public final Family family;
    public final String primaryPackage;
    public final long primaryMinVersionCode;
    public final String fallbackPackage;
    public final String fallbackAction;
    public final FallbackProtocol fallbackProtocol;
    public final long fallbackMinVersionCode;
    public final String downloadUrl;

    ExternalEngineType(
        String id,
        String title,
        Family family,
        String primaryPackage,
        long primaryMinVersionCode,
        String fallbackPackage,
        String fallbackAction,
        FallbackProtocol fallbackProtocol,
        long fallbackMinVersionCode,
        String downloadUrl
    ) {
        this.id = id;
        this.title = title;
        this.family = family;
        this.primaryPackage = primaryPackage;
        this.primaryMinVersionCode = primaryMinVersionCode;
        this.fallbackPackage = fallbackPackage;
        this.fallbackAction = fallbackAction;
        this.fallbackProtocol = fallbackProtocol;
        this.fallbackMinVersionCode = fallbackMinVersionCode;
        this.downloadUrl = downloadUrl;
    }

    public boolean isRenPy() {
        return family == Family.RENPY;
    }

    public boolean isGodot() {
        return family == Family.GODOT;
    }

    public boolean isYuris() {
        return family == Family.YURIS;
    }

    public ExternalEngineType[] getFamilyVersions() {
        if (isRenPy()) {
            return new ExternalEngineType[]{RENPY_7, RENPY_85, RENPY_86};
        }
        if (isYuris()) {
            return new ExternalEngineType[]{YURIS};
        }
        return new ExternalEngineType[]{GODOT_3, GODOT_4};
    }

    public static ExternalEngineType fromId(String id) {
        if (id == null || id.isEmpty()) return null;
        String lower = id.trim().toLowerCase(Locale.ENGLISH);
        for (ExternalEngineType type : values()) {
            if (type.id.equals(lower) || type.name().toLowerCase(Locale.ENGLISH).equals(lower)) {
                return type;
            }
        }
        return null;
    }
}
