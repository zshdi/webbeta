package androidx.media3.exoplayer.hls;

final class CmgNativeRuntime {

    private static final int NATIVE_API_VERSION = 2;
    private static boolean available;
    private static boolean loadAttempted;

    private CmgNativeRuntime() {
    }

    static synchronized boolean isAvailable() {
        if (!loadAttempted) {
            loadAttempted = true;
            try {
                System.loadLibrary("cmg_decrypt");
                available = nativeApiVersion() == NATIVE_API_VERSION;
            } catch (LinkageError | SecurityException e) {
                available = false;
            }
        }
        return available;
    }

    static native synchronized boolean configure(String value);

    static native synchronized void configureLocation(String value);

    static native synchronized byte[] decodeStateNal(byte[] nal);

    static native synchronized int decodeVideoNalInPlace(byte[] nal, int offset, int length);

    static native synchronized boolean initialize();

    private static native int nativeApiVersion();

    static native synchronized void reset();

    static native synchronized void setClock(long millis);

    static native synchronized void setPlayerTag(String tag);

    static native synchronized boolean updateSession();
}
