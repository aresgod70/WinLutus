package com.winlator.mkxp;

public enum MkxpEngine {
    RPG_MAKER_XP("RPG Maker XP", 1),
    RPG_MAKER_VX("RPG Maker VX", 2),
    RPG_MAKER_VX_ACE("RPG Maker VX Ace", 3);

    public final String title;
    public final int rgssVersion;

    MkxpEngine(String title, int rgssVersion) {
        this.title = title;
        this.rgssVersion = rgssVersion;
    }

    public static MkxpEngine fromRgssVersion(int version) {
        for (MkxpEngine engine : values()) {
            if (engine.rgssVersion == version) return engine;
        }
        return RPG_MAKER_VX_ACE;
    }
}
