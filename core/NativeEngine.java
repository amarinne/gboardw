package com.ez.gboardw.engine;

/** The upstream engine has process-global state. Each field claims exclusive ownership. */
public final class NativeEngine {
    static { System.loadLibrary("vikey"); }
    private static long generation;
    private NativeEngine() {}

    public static synchronized long claim() {
        resetNative();
        return ++generation;
    }

    public static synchronized void reset(long owner) {
        requireOwner(owner);
        resetNative();
    }

    public static synchronized boolean owns(long owner) { return owner == generation; }

    public static synchronized Edit press(long owner, char key) {
        requireOwner(owner);
        String packed = pressNative(key);
        if (packed == null || packed.length() < 2 || packed.charAt(1) > 1) {
            throw new IllegalStateException("Unsupported native edit");
        }
        return new Edit(packed.charAt(0), packed.substring(2));
    }

    private static void requireOwner(long owner) {
        if (owner != generation) throw new IllegalStateException("Retired engine session");
    }

    public record Edit(int deleteCount, String text) {}
    private static native void resetNative();
    private static native String pressNative(char key);
}
