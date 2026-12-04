package org.libsdl3.app;

final class KrkrTextInput {
    private KrkrTextInput() {}

    static native void commit(String value);
}
