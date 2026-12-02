package com.winlator.html5;

public enum Html5Engine {
    RPGMAKER_MV("RPG Maker MV"),
    RPGMAKER_MZ("RPG Maker MZ"),
    NWJS("NW.js"),
    TYRANOSCRIPT("TyranoScript");

    public final String title;

    Html5Engine(String title) {
        this.title = title;
    }
}
