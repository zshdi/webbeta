package androidx.media3.exoplayer.hls;

import android.net.Uri;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.TransferListener;

import com.bu.cc.tv.NativeH5eDecryptor;
import com.github.catvod.crawler.SpiderDebug;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Passes CCTV cdrmld transport streams through the wasm-backed H5E decryptor.
 *
 * <p>Only segments that look like a CCTV {@code cdrmld*.ts} slice are buffered and
 * handed to {@link NativeH5eDecryptor}; all other traffic is delegated straight
 * to the upstream data source. If the native decryptor is unavailable or refuses
 * a stream, the untouched bytes are passed through unchanged.</p>
 */
public final class CctvH5eDataSource implements DataSource {

    private static final int TS_PACKET = 188;
    private static final int MAX_SEGMENT = 16 * 1024 * 1024;

    private final DataSource upstream;
    private byte[] data;
    private int position;
    private int remaining;
    private boolean intercepted;

    CctvH5eDataSource(DataSource upstream) {
        this.upstream = upstream;
    }

    @Override
    public void addTransferListener(TransferListener transferListener) {
        upstream.addTransferListener(transferListener);
    }

    @Override
    public long open(DataSpec dataSpec) throws IOException {
        long length = upstream.open(dataSpec);
        data = null;
        position = 0;
        remaining = 0;
        intercepted = false;
        if (!isCctvSegment(dataSpec.uri)) return length;
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(length >= 0 && length <= MAX_SEGMENT ? (int) length : 32768);
        byte[] chunk = new byte[32768];
        int total = 0;
        int count;
        while ((count = upstream.read(chunk, 0, chunk.length)) != C.RESULT_END_OF_INPUT) {
            if (count == 0) continue;
            total += count;
            if (total > MAX_SEGMENT) return length;
            buffer.write(chunk, 0, count);
        }
        byte[] ts = buffer.toByteArray();
        if (ts.length == 0 || ts.length % TS_PACKET != 0 || (ts[0] & 0xFF) != 0x47) return length;
        boolean diag = SpiderDebug.isEnabled();
        long t0 = diag ? System.nanoTime() : 0;
        boolean nativeOk = NativeH5eDecryptor.decryptInPlace(ts);
        if (diag) SpiderDebug.log("cctv-h5e", "native=%s available=%s bytes=%d decryptMs=%d first=%d uri=%s",
                nativeOk, NativeH5eDecryptor.isAvailable(), ts.length,
                (System.nanoTime() - t0) / 1000000L, ts[0] & 0xFF, dataSpec.uri);
        // Native is the only working path; on failure pass the bytes through
        // untouched rather than running the retired Java XTEA fallback.
        data = ts;
        position = 0;
        remaining = ts.length;
        intercepted = true;
        return ts.length;
    }

    @Override
    public int read(byte[] buffer, int offset, int length) throws IOException {
        if (!intercepted) return upstream.read(buffer, offset, length);
        if (remaining == 0) return C.RESULT_END_OF_INPUT;
        int count = Math.min(length, remaining);
        System.arraycopy(data, position, buffer, offset, count);
        position += count;
        remaining -= count;
        return count;
    }

    @Nullable
    @Override
    public Uri getUri() {
        return upstream.getUri();
    }

    @Override
    public Map<String, List<String>> getResponseHeaders() {
        Map<String, List<String>> headers = upstream.getResponseHeaders();
        return headers == null ? Collections.emptyMap() : headers;
    }

    @Override
    public void close() throws IOException {
        data = null;
        position = 0;
        remaining = 0;
        intercepted = false;
        upstream.close();
    }

    private static boolean isCctvSegment(Uri uri) {
        if (uri == null) return false;
        String path = uri.getPath();
        if (path == null) return false;
        String p = path.toLowerCase(Locale.ROOT);
        return p.endsWith(".ts") && p.contains("cdrmldcctv");
    }

    public static final class Factory implements DataSource.Factory {
        private final DataSource.Factory upstreamFactory;

        public Factory(DataSource.Factory upstreamFactory) {
            this.upstreamFactory = upstreamFactory;
        }

        @Override
        public DataSource createDataSource() {
            return new CctvH5eDataSource(upstreamFactory.createDataSource());
        }
    }
}
