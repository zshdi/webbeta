package androidx.media3.exoplayer.hls;

import android.net.Uri;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.TransferListener;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public final class CmgDataSource implements DataSource {

    private final DataSource upstream;
    private final CmgSession session;
    private byte[] data;
    private int position;
    private boolean intercepted;

    CmgDataSource(DataSource upstream, CmgSession session) {
        this.upstream = upstream;
        this.session = session;
    }

    @Override
    public void addTransferListener(TransferListener transferListener) {
        upstream.addTransferListener(transferListener);
    }

    @Override
    public long open(DataSpec dataSpec) throws IOException {
        long length = upstream.open(dataSpec);
        intercepted = false;
        data = null;
        position = 0;

        Uri uri = dataSpec.uri;
        Map<String, List<String>> headers = upstream.getResponseHeaders();
        boolean segment = isSegmentBody(uri, headers);
        CmgTrigger trigger = segment ? null : CmgTrigger.from(uri);
        if (trigger != null) {
            session.applyResponseDate(headers);
            session.bind(trigger.location);
            return length;
        }
        if (!session.isReleased()) {
            session.applyResponseDate(headers);
        }
        if (session.isReleased() || !segment) return length;

        int cap = CmgTsDecoder.maxSegment();
        if (length > cap) return length;
        int expected = length >= 0 ? (int) length : 32768;
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(Math.max(expected, 32768));
        byte[] chunk = new byte[32768];
        int total = 0;
        int count;
        while ((count = upstream.read(chunk, 0, chunk.length)) != C.RESULT_END_OF_INPUT) {
            if (count == 0) continue;
            total += count;
            if (total > cap) return length;
            buffer.write(chunk, 0, count);
        }
        byte[] ts = buffer.toByteArray();
        if (CmgTsDecoder.isTransportStream(ts)) {
            synchronized (CmgSession.class) {
                if (!session.isReleased()) CmgTsDecoder.decrypt(ts, session);
            }
        }
        data = ts;
        intercepted = true;
        return data.length;
    }

    @Override
    public int read(byte[] buffer, int offset, int length) throws IOException {
        if (!intercepted || data == null) return upstream.read(buffer, offset, length);
        if (position >= data.length) return C.RESULT_END_OF_INPUT;
        int count = Math.min(length, data.length - position);
        System.arraycopy(data, position, buffer, offset, count);
        position += count;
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
        intercepted = false;
        upstream.close();
    }

    private static boolean isSegmentBody(Uri uri, Map<String, List<String>> headers) {
        String path = uri == null ? null : lower(uri.getPath());
        String host = uri == null ? null : lower(uri.getHost());
        if (path == null) return false;
        boolean ysp = host != null && (host.equals("ysp.cctv.cn") || host.endsWith(".ysp.cctv.cn"));
        if (ysp && (path.endsWith(".ts") || path.contains(".ts?"))) return true;
        if (isSegmentContentType(headers)) return true;
        return path.endsWith(".m3u8") && isBinaryContentType(headers);
    }

    private static boolean isSegmentContentType(Map<String, List<String>> headers) {
        if (headers == null) return false;
        for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
            if (entry.getKey() == null || !"content-type".equalsIgnoreCase(entry.getKey())) continue;
            for (String value : entry.getValue()) {
                if (value != null && value.toLowerCase(Locale.ROOT).contains("mp2t")) return true;
            }
        }
        return false;
    }

    private static boolean isBinaryContentType(Map<String, List<String>> headers) {
        if (headers == null) return false;
        for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
            if (entry.getKey() == null || !"content-type".equalsIgnoreCase(entry.getKey())) continue;
            for (String value : entry.getValue()) {
                if (value == null) continue;
                String type = value.toLowerCase(Locale.ROOT);
                if (type.contains("octet-stream") || type.startsWith("video/") || type.contains("mp2t")) return true;
            }
        }
        return false;
    }

    private static String lower(String s) {
        return s == null ? null : s.toLowerCase(Locale.ROOT);
    }

    public static final class Factory implements DataSource.Factory {

        private final DataSource.Factory upstreamFactory;
        private final CmgSession session = new CmgSession();

        public Factory(DataSource.Factory upstreamFactory) {
            this.upstreamFactory = upstreamFactory;
        }

        @Override
        public DataSource createDataSource() {
            return new CmgDataSource(upstreamFactory.createDataSource(), session);
        }

        public void release() {
            session.markReleased();
        }
    }
}