package com.winlator.html5;

public enum Html5Engine {
    RPGMAKER_MV("RPG Maker MV"),
    RPGMAKER_MZ("RPG Maker MZ"),
    NWJS("NW.js"),
    TYRANOSCRIPT("TyranoScript"),
    ELECTRON("Electron"),
    /** Adobe Flash (.swf or Flash Projector .exe), run via bundled Ruffle WebAssembly */
    FLASH("Flash (Ruffle)"),
    /** a plain web page, such as one an Electron launcher serves from next to the exe */
    WEB("HTML5");

    public final String title;

    Html5Engine(String title) {
        this.title = title;
    }
}
