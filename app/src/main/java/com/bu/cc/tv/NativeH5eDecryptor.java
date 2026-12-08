package com.bu.cc.tv;

/**
 * JNI bridge for the cctv.so H5E/TS decryptor shipped in jniLibs.
 *
 * The native library resolves these methods by literal class/method names;
 * do not rename or move this class without updating the native module.
 */
public final class NativeH5eDecryptor {
    private static boolean available;
    private static boolean loadAttempted;

    private NativeH5eDecryptor() {
    }

    /** Returns true when the native decryptor was loaded successfully. */
    public static synchronized boolean isAvailable() {
        if (!loadAttempted) {
            loadAttempted = true;
            try {
                System.loadLibrary("cctv");
                available = true;
            } catch (LinkageError | SecurityException e) {
                available = false;
            }
        }
        return available;
    }

    /**
     * Decrypts a CCTV cdrmld transport stream in place.
     *
     * @return true when the stream was rewritten, false when native rejected
     *         the stream (trap/cancel/no encrypted NAL).
     */
    public static boolean decryptInPlace(byte[] transportStream) {
        if (!isAvailable()) return false;
        try {
            return decryptTransportStream(transportStream) != null;
        } catch (LinkageError | RuntimeException e) {
            return false;
        }
    }

    /** Called when switching channels to abort an in-flight native decrypt. */
    public static void cancelPending() {
        if (isAvailable()) {
            try {
                cancelPendingDecrypts();
            } catch (LinkageError | RuntimeException ignored) {
                // Best effort: a stalled decrypt is handled by the native watchdog.
            }
        }
    }

    /** Releases per-thread native wasm state; call from the playback thread when done. */
    public static void releaseContext() {
        if (isAvailable()) {
            try {
                releaseThreadContext();
            } catch (LinkageError | RuntimeException ignored) {
                // Best effort cleanup; native state is also reset on next decrypt.
            }
        }
    }

    // Native declarations MUST match libcctv.so exports exactly.
    private static native byte[] decryptTransportStream(byte[] transportStream);

    private static native void cancelPendingDecrypts();

    private static native void releaseThreadContext();
}