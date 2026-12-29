package dev.draiget.scfare;

/**
 * Native SteamPipe chunk decompression helpers hosted inside libscfa_import.so (liblzma + libzstd).
 */
final class SteamNative {
    private static volatile boolean loaded;

    private SteamNative() {}

    static synchronized void ensureLoaded() {
        if (!loaded) {
            System.loadLibrary("scfa_import");
            loaded = true;
        }
    }

    static byte[] decompressLzmaSafe(byte[] props5, byte[] src, int srcOff, int srcLen, int expectedOutLen) {
        ensureLoaded();
        return decompressLzma(props5, src, srcOff, srcLen, expectedOutLen);
    }

    static byte[] decompressZstdSafe(byte[] src, int srcOff, int srcLen, int expectedOutLen) {
        ensureLoaded();
        return decompressZstd(src, srcOff, srcLen, expectedOutLen);
    }

    private static native byte[] decompressLzma(byte[] props5, byte[] src, int srcOff, int srcLen, int expectedOutLen);
    private static native byte[] decompressZstd(byte[] src, int srcOff, int srcLen, int expectedOutLen);
}
