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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public final class CctvH5eDataSource implements DataSource {

    private static final int TS_PACKET = 188;
    private static final int MAX_SEGMENT = 16 * 1024 * 1024;
    private static final int DELTA = 0x61C88647;
    private static final int SUM0 = 0xE3779B90;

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
        // Prefer the wasm-backed H5E decryptor; fall back to the legacy Java
        // XTEA path when the native library is unavailable or rejects the stream.
        boolean nativeOk = NativeH5eDecryptor.decryptInPlace(ts);
        if (SpiderDebug.isEnabled()) SpiderDebug.log("cctv-h5e", "native=%s available=%s bytes=%d uri=%s",
                nativeOk, NativeH5eDecryptor.isAvailable(), ts.length, dataSpec.uri);
        if (!nativeOk) decrypt(ts);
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

    private static void decrypt(byte[] ts) {
        List<Pes> groups = collect(ts);
        for (Pes pes : groups) {
            byte[] es = pes.extract(ts);
            if (es == null) continue;
            List<Range> nals = splitNals(es);
            ByteArrayOutputStream out = new ByteArrayOutputStream(es.length);
            int written = 0;
            boolean changed = false;
            for (Range nal : nals) {
                out.write(es, written, nal.start - written);
                int type = es[nal.start] & 31;
                byte[] replacement = null;
                if (type == 1 || type == 5) {
                    int len = nal.end - nal.start;
                    if (len >= 128) {
                        int removed = deEmulationCount(es, nal.start, len);
                        byte[] body;
                        if (removed == 0) body = Arrays.copyOfRange(es, nal.start, nal.end);
                        else body = deEmulate(es, nal.start, len, removed);
                        if (body.length >= 128) xtea(body);
                        replacement = body;
                    }
                } else if (type == 7) {
                    int len = nal.end - nal.start;
                    if (len >= 3 && (es[nal.start + 2] & 3) != 0) {
                        byte[] body = Arrays.copyOfRange(es, nal.start, nal.end);
                        body[2] = (byte) (body[2] & ~3);
                        replacement = body;
                    }
                }
                if (replacement != null) {
                    out.write(replacement, 0, replacement.length);
                    changed = true;
                } else {
                    out.write(es, nal.start, nal.end - nal.start);
                }
                written = nal.end;
            }
            out.write(es, written, es.length - written);
            if (!changed) continue;
            byte[] plain = out.toByteArray();
            pes.writeBack(ts, plain);
        }
    }

    private static void xtea(byte[] b) {
        int k0 = read32(b, 16);
        int k1 = read32(b, 20);
        int k2 = read32(b, 24);
        int k3 = read32(b, 28);
        for (int pos = 32; pos + 8 <= b.length; pos += 80) {
            int v0 = read32(b, pos);
            int v1 = read32(b, pos + 4);
            int sum = SUM0;
            for (int i = 0; i < 16; i++) {
                v1 -= (((v0 << 4) + k2) ^ (v0 + sum) ^ ((v0 >>> 5) + k3));
                v0 -= (((v1 << 4) + k0) ^ (v1 + sum) ^ ((v1 >>> 5) + k1));
                sum += DELTA;
            }
            write32(b, pos, v0);
            write32(b, pos + 4, v1);
        }
    }

    private static int deEmulationCount(byte[] b, int off, int len) {
        int removed = 0;
        int end = off + len;
        for (int i = off; i + 2 < end; i++) {
            if (b[i] == 0 && b[i + 1] == 0 && b[i + 2] == 3) {
                removed++;
                i++;
            }
        }
        return removed;
    }

    private static byte[] deEmulate(byte[] b, int off, int len, int removed) {
        byte[] out = new byte[len - removed];
        int end = off + len;
        int j = 0;
        int i = off;
        while (i < end) {
            if (i + 2 < end && b[i] == 0 && b[i + 1] == 0 && b[i + 2] == 3) {
                out[j++] = 0;
                out[j++] = 0;
                i += 3;
            } else {
                out[j++] = b[i++];
            }
        }
        return j == out.length ? out : Arrays.copyOf(out, j);
    }

    private static List<Pes> collect(byte[] ts) {
        List<Pes> groups = new ArrayList<>();
        int videoPid = -1;
        Pes current = null;
        for (int p = 0; p + TS_PACKET <= ts.length; p += TS_PACKET) {
            if ((ts[p] & 0xFF) != 0x47) return Collections.emptyList();
            byte b1 = ts[p + 1];
            if ((b1 & 0x80) != 0) return Collections.emptyList();
            int pid = ((b1 & 0x1F) << 8) | (ts[p + 2] & 0xFF);
            int afc = (ts[p + 3] >>> 4) & 3;
            if (afc == 0) return Collections.emptyList();
            int end = p + TS_PACKET;
            if (afc == 2) continue;
            int payload = p + 4;
            if (afc == 3) payload = p + 5 + (ts[p + 4] & 0xFF);
            if (payload >= end) continue;
            boolean pusi = (b1 & 0x40) != 0;
            boolean pesStart = pusi && isPesStart(ts, payload, end);
            if (videoPid < 0 && pesStart) videoPid = pid;
            if (pid != videoPid) continue;
            if (pesStart) {
                if (current != null) groups.add(current);
                int headerLen = (ts[payload + 8] & 0xFF) + 9;
                if (payload + headerLen > end) {
                    current = null;
                    continue;
                }
                int declared = ((ts[payload + 4] & 0xFF) << 8) | (ts[payload + 5] & 0xFF);
                current = new Pes(headerLen, declared, Arrays.copyOfRange(ts, payload, payload + headerLen));
                current.slots.add(new Slot(p, payload, end - payload));
            } else if (pusi && current != null) {
                groups.add(current);
                current = null;
            } else if (current != null) {
                current.slots.add(new Slot(p, payload, end - payload));
            }
        }
        if (current != null) groups.add(current);
        return groups;
    }

    private static boolean isPesStart(byte[] ts, int off, int end) {
        if (off + 9 > end) return false;
        return ts[off] == 0 && ts[off + 1] == 0 && ts[off + 2] == 1 && (ts[off + 3] & 0xF0) == 0xE0;
    }

    private static List<Range> splitNals(byte[] es) {
        List<Range> result = new ArrayList<>();
        int[] code = startCode(es, 0);
        while (code != null) {
            int after = code[0] + code[1];
            int[] next = startCode(es, after);
            int nextPos = next != null ? next[0] : es.length;
            if (after < nextPos) result.add(new Range(after, nextPos));
            code = next;
        }
        return result;
    }

    private static int[] startCode(byte[] b, int from) {
        for (int i = Math.max(0, from); i + 2 < b.length; i++) {
            if (b[i] != 0 || b[i + 1] != 0) continue;
            if (b[i + 2] == 1) return new int[]{i, 3};
            if (i + 3 < b.length && b[i + 2] == 0 && b[i + 3] == 1) return new int[]{i, 4};
        }
        return null;
    }

    private static int read32(byte[] b, int i) {
        return (b[i] & 0xFF) | ((b[i + 1] & 0xFF) << 8) | ((b[i + 2] & 0xFF) << 16) | (b[i + 3] << 24);
    }

    private static void write32(byte[] b, int i, int v) {
        b[i] = (byte) v;
        b[i + 1] = (byte) (v >>> 8);
        b[i + 2] = (byte) (v >>> 16);
        b[i + 3] = (byte) (v >>> 24);
    }

    private static final class Pes {
        final int headerLen;
        final int declared;
        final byte[] header;
        final List<Slot> slots = new ArrayList<>();

        Pes(int headerLen, int declared, byte[] header) {
            this.headerLen = headerLen;
            this.declared = declared;
            this.header = header;
        }

        byte[] extract(byte[] ts) {
            int capacity = 0;
            for (Slot s : slots) capacity += s.length;
            int want = declared != 0 ? declared - (headerLen - 6) : capacity - headerLen;
            if (want < 0 || want > capacity - headerLen) return null;
            byte[] out = new byte[want];
            int off = 0;
            boolean first = true;
            for (Slot s : slots) {
                int start = s.payload;
                int len = s.length;
                if (first) {
                    start += headerLen;
                    len -= headerLen;
                    first = false;
                }
                int take = Math.min(len, want - off);
                if (take <= 0) break;
                System.arraycopy(ts, start, out, off, take);
                off += take;
                if (off >= want) break;
            }
            return off == want ? out : null;
        }

        void writeBack(byte[] ts, byte[] plain) {
            int total = headerLen + plain.length;
            byte[] merged = new byte[total];
            System.arraycopy(header, 0, merged, 0, headerLen);
            System.arraycopy(plain, 0, merged, headerLen, plain.length);
            if (declared > 0) {
                int len = total - 6;
                if (len > 65535) return;
                merged[4] = (byte) (len >>> 8);
                merged[5] = (byte) len;
            }
            int off = 0;
            for (Slot s : slots) {
                int remain = total - off;
                if (remain >= s.length) {
                    System.arraycopy(merged, off, ts, s.payload, s.length);
                    off += s.length;
                    continue;
                }
                int p = s.packet;
                int adaptationLen = 183 - remain;
                ts[p + 3] = (byte) ((ts[p + 3] & 0xCF) | 0x30);
                ts[p + 4] = (byte) adaptationLen;
                if (adaptationLen > 0) {
                    ts[p + 5] = 0;
                    int from = p + 6;
                    int to = p + 5 + adaptationLen;
                    if (from < to) Arrays.fill(ts, from, to, (byte) 0xFF);
                }
                if (remain > 0) {
                    System.arraycopy(merged, off, ts, (p + TS_PACKET) - remain, remain);
                    off += remain;
                }
            }
        }
    }

    private static final class Slot {
        final int packet;
        final int payload;
        final int length;

        Slot(int packet, int payload, int length) {
            this.packet = packet;
            this.payload = payload;
            this.length = length;
        }
    }

    private static final class Range {
        final int start;
        final int end;

        Range(int start, int end) {
            this.start = start;
            this.end = end;
        }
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