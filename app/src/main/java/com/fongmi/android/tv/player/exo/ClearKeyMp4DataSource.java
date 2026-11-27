package com.fongmi.android.tv.player.exo;

import android.net.Uri;

import androidx.annotation.Nullable;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.TransferListener;

import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * ClearKey CENC(ISO BMFF) 流式解密 DataSource —— 按 DKPlayer 的 ClearKeyMp4DataSource 设计移植。
 *
 * 普通(非 fragmented) CENC MP4 的加密信息都在 moov/senc/tenc 里；明文 moov 只需把
 * encv/enca 改回原始 fourcc、sinf 改 free 即可交给标准 extractor，媒体数据在 read() 时按
 * 加密段做 AES-CTR 流式解密。不走 Media3 DRM，因此不依赖新版 media3 的 setMp4ClearKeys。
 *
 * 特性：Factory 级按 URL 缓存解析结果(seek 不重解析)、多 KID、subsample、8/16 字节 IV、
 * Cipher 复用、硬上限 moov<=32MiB / 索引<=200万 / 段<=200万。
 */
public final class ClearKeyMp4DataSource implements DataSource {

    private static final int MAX_INDEX_ENTRIES = 2_000_000;
    private static final int MAX_SEGMENTS = 2_000_000;
    private static final int MAX_MOOV_SIZE = 32 * 1024 * 1024;
    private static final int MAX_TOP_LEVEL_BOXES = 4096;

    private final Factory factory;
    private final DataSource upstream;

    private ParseResult parsed;
    private long position;
    private int segmentIndex;
    @Nullable private Segment cipherSegment;
    private long cipherStreamStart;
    @Nullable private Cipher cipher;

    private ClearKeyMp4DataSource(Factory factory) {
        this.factory = factory;
        this.upstream = factory.upstream.createDataSource();
    }

    // ------------------------------------------------------------------ Factory

    public static final class Factory implements DataSource.Factory {
        final DataSource.Factory upstream;
        final Map<String, byte[]> keys;
        @Nullable final byte[] wildcardKey;
        final Map<String, ParseResult> cache = new HashMap<>();

        /**
         * @param upstream     真实数据源工厂(带 header/cache 链)
         * @param keys         KID(32 位小写 hex) -> 16 字节 key
         * @param wildcardKey  只有一个 key 且无法匹配 KID 时使用的通配 key，可为 null
         */
        public Factory(DataSource.Factory upstream, Map<String, byte[]> keys, @Nullable byte[] wildcardKey) {
            this.upstream = upstream;
            this.keys = new HashMap<>();
            if (keys != null) {
                for (Map.Entry<String, byte[]> e : keys.entrySet()) {
                    if (e.getValue() != null) this.keys.put(e.getKey(), e.getValue().clone());
                }
            }
            byte[] wk = wildcardKey;
            // 单 key 场景：即使 JWK 的 kid 与 moov KID 格式不一致，也用唯一 key 兜底
            if (wk == null && this.keys.size() == 1) wk = this.keys.values().iterator().next();
            this.wildcardKey = wk == null ? null : wk.clone();
        }

        @Override
        public DataSource createDataSource() {
            return new ClearKeyMp4DataSource(this);
        }
    }

    // ------------------------------------------------------------------ 数据模型

    private static final class Box {
        final int start;
        final int bodyStart;
        final int end;
        final String type;

        Box(int start, int bodyStart, int end, String type) {
            this.start = start;
            this.bodyStart = bodyStart;
            this.end = end;
            this.type = type;
        }
    }

    /** 一个加密片段：文件区间 [start,end)，在 sample 内已加密字节偏移 offsetInSample，IV + key。 */
    private static final class Segment {
        final long start;
        final long end;
        final long offsetInSample;
        final byte[] iv;
        final byte[] key;

        Segment(long start, long end, long offsetInSample, byte[] iv, byte[] key) {
            this.start = start;
            this.end = end;
            this.offsetInSample = offsetInSample;
            this.iv = iv;
            this.key = key;
        }
    }

    private static final class ParseResult {
        byte[] moov;
        long moovStart;
        final List<Segment> segments = new ArrayList<>();
    }

    // ------------------------------------------------------------------ 字节工具

    private static void checkBounds(byte[] b, int off, int len) throws IOException {
        if (off < 0 || len < 0 || off > b.length - len) throw new IOException("Truncated MP4 index");
    }

    private static int u16(byte[] b, int off) throws IOException {
        checkBounds(b, off, 2);
        return ((b[off] & 0xff) << 8) | (b[off + 1] & 0xff);
    }

    private static long u32(byte[] b, int off) throws IOException {
        checkBounds(b, off, 4);
        return ByteBuffer.wrap(b, off, 4).getInt() & 0xffffffffL;
    }

    private static long u64(byte[] b, int off) throws IOException {
        checkBounds(b, off, 8);
        long v = ByteBuffer.wrap(b, off, 8).getLong();
        if (v < 0) throw new IOException("MP4 offset overflow");
        return v;
    }

    private static String fourcc(byte[] b, int off) throws IOException {
        checkBounds(b, off, 4);
        return new String(b, off, 4, StandardCharsets.US_ASCII);
    }

    private static int indexCount(byte[] b, int off) throws IOException {
        long n = u32(b, off);
        if (n > MAX_INDEX_ENTRIES) throw new IOException("MP4 index exceeds entry limit");
        return (int) n;
    }

    private static void putFourcc(byte[] b, int off, String value) {
        byte[] v = value.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(v, 0, b, off, 4);
    }

    private static String kidHex(byte[] kid) {
        StringBuilder sb = new StringBuilder(kid.length * 2);
        for (byte b : kid) sb.append(String.format(Locale.US, "%02x", b & 0xff));
        return sb.toString();
    }

    private static List<Box> childrenOf(byte[] b, int from, int to) throws IOException {
        List<Box> out = new ArrayList<>();
        int p = from;
        while (p < to) {
            checkBounds(b, p, 8);
            long size = u32(b, p);
            int header = 8;
            if (size == 1) {
                size = u64(b, p + 8);
                header = 16;
            } else if (size == 0) {
                size = to - p;
            }
            if (size < header || size > (long) (to - p)) throw new IOException("Malformed MP4 child box");
            out.add(new Box(p, p + header, (int) (p + size), fourcc(b, p + 4)));
            p += (int) size;
        }
        return out;
    }

    @Nullable
    private static Box child(byte[] b, Box parent, String type) throws IOException {
        for (Box c : childrenOf(b, parent.bodyStart, parent.end)) {
            if (type.equals(c.type)) return c;
        }
        return null;
    }

    private static Box requireChild(byte[] b, Box parent, String type) throws IOException {
        Box c = child(b, parent, type);
        if (c == null) throw new IOException("Missing MP4 " + type);
        return c;
    }

    /**
     * encv/enca are SampleEntry: after bodyStart there is a fixed-length sample entry header,
     * and real child boxes (sinf etc.) start only after that header. Iterating boxes directly
     * from bodyStart would parse header bytes as boxes and fail with "Malformed MP4 child box".
     * VisualSampleEntry header is 78 bytes, AudioSampleEntry header is 28 bytes.
     */
    @Nullable
    private static Box sampleEntryChild(byte[] b, Box entry, String type) throws IOException {
        int header = "encv".equals(entry.type) ? 78 : 28;
        int from = entry.bodyStart + header;
        if (from > entry.end) return null;
        for (Box c : childrenOf(b, from, entry.end)) {
            if (type.equals(c.type)) return c;
        }
        return null;
    }

    /** 用上游工厂临时开一个 Range 请求，读取定长字节；只读 moov 元数据，不碰整个文件。 */
    private static byte[] readRange(DataSource.Factory factory, DataSpec spec, long pos, int len) throws IOException {
        DataSource ds = factory.createDataSource();
        try {
            byte[] out = new byte[len];
            DataSpec range = spec.buildUpon().setPosition(pos).setLength(len).build();
            ds.open(range);
            int total = 0;
            while (total < len) {
                int n = ds.read(out, total, len - total);
                if (n < 0) throw new EOFException("Unexpected end of MP4 moov");
                if (n == 0) throw new IOException("Unable to read MP4 moov header");
                total += n;
            }
            return out;
        } finally {
            ds.close();
        }
    }

    // ------------------------------------------------------------------ 解析 moov

    private static ParseResult parse(DataSource.Factory factory, DataSpec spec,
                                     Map<String, byte[]> keys, @Nullable byte[] wildcardKey) throws IOException {
        long filePos = spec.position;
        for (int i = 0; i < MAX_TOP_LEVEL_BOXES; i++) {
            byte[] header = readRange(factory, spec, filePos, 8);
            long size = u32(header, 0);
            String type = fourcc(header, 4);
            int boxHeader = 8;
            if (size == 1) {
                byte[] ext = readRange(factory, spec, filePos + 8, 8);
                size = u64(ext, 0);
                boxHeader = 16;
            }
            if (size < boxHeader || size > Long.MAX_VALUE - filePos) {
                throw new IOException("Unsupported MP4 box size");
            }
            if ("moof".equals(type)) {
                throw new IOException("Fragmented MP4 must use Media3 DRM path");
            }
            if ("moov".equals(type)) {
                if (size > MAX_MOOV_SIZE) throw new IOException("MP4 moov exceeds 32 MiB");
                byte[] moov = readRange(factory, spec, filePos, (int) size);
                ParseResult result = new ParseResult();
                result.moov = moov;
                result.moovStart = filePos;
                parseMoov(moov, result, keys, wildcardKey);
                return result;
            }
            filePos += size;
        }
        throw new IOException("MP4 moov not found");
    }

    private static void parseMoov(byte[] moov, ParseResult result,
                                  Map<String, byte[]> keys, @Nullable byte[] wildcardKey) throws IOException {
        Box moovBox = childrenOf(moov, 0, moov.length).get(0);
        if (child(moov, moovBox, "mvex") != null) {
            throw new IOException("Fragmented MP4 must use native Media3 DRM");
        }
        boolean anyEncrypted = false;
        for (Box trak : childrenOf(moov, moovBox.bodyStart, moovBox.end)) {
            if (!"trak".equals(trak.type)) continue;
            if (parseTrack(moov, trak, result, keys, wildcardKey)) anyEncrypted = true;
        }
        if (!anyEncrypted || result.segments.isEmpty()) {
            throw new IOException("No ordinary CENC encrypted tracks found");
        }

        Collections.sort(result.segments, (a, b) -> Long.compare(a.start, b.start));
        long prevEnd = -1;
        for (Segment s : result.segments) {
            if (s.start < prevEnd || s.end < s.start) throw new IOException("Overlapping encrypted samples");
            prevEnd = s.end;
        }
        if (result.segments.size() > MAX_SEGMENTS) throw new IOException("Too many CENC segments");
    }

    /** 返回该 trak 是否为加密轨。 */
    private static boolean parseTrack(byte[] moov, Box trak, ParseResult result,
                                      Map<String, byte[]> keys, @Nullable byte[] wildcardKey) throws IOException {
        Box mdia = requireChild(moov, trak, "mdia");
        Box minf = requireChild(moov, mdia, "minf");
        Box stbl = requireChild(moov, minf, "stbl");
        Box stsd = requireChild(moov, stbl, "stsd");

        int entryCount = indexCount(moov, stsd.bodyStart + 4);
        List<Box> entries = childrenOf(moov, stsd.bodyStart + 8, stsd.end);
        if (entries.size() != entryCount) throw new IOException("Invalid stsd entry count");

        byte[] trackKey = null;
        int trackIvSize = 8;
        for (Box entry : entries) {
            if (!"encv".equals(entry.type) && !"enca".equals(entry.type)) continue;
            if (trackKey != null) throw new IOException("Multiple encrypted sample descriptions unsupported");
            if ("enca".equals(entry.type) && u16(moov, entry.bodyStart + 8) != 0) {
                throw new IOException("Unsupported audio sample entry version");
            }
            Box sinf = sampleEntryChild(moov, entry, "sinf");
            if (sinf == null) throw new IOException("Missing MP4 sinf in " + entry.type);
            Box schm = requireChild(moov, sinf, "schm");
            if (!"cenc".equals(fourcc(moov, schm.bodyStart + 4))) {
                throw new IOException("Only patternless CENC AES-CTR supported");
            }
            Box schi = requireChild(moov, sinf, "schi");
            Box tenc = requireChild(moov, schi, "tenc");
            if ((moov[tenc.bodyStart] & 0xff) != 0) throw new IOException("Only tenc version 0 supported");
            int ivSize = moov[tenc.bodyStart + 7] & 0xff;
            if (ivSize != 8 && ivSize != 16) throw new IOException("Only 8/16-byte sample IV supported");
            trackIvSize = ivSize;
            byte[] kid = Arrays.copyOfRange(moov, tenc.bodyStart + 8, tenc.bodyStart + 24);
            trackKey = keys.get(kidHex(kid));
            if (trackKey == null) trackKey = wildcardKey;
            if (trackKey == null || trackKey.length != 16) {
                throw new IOException("No matching 128-bit ClearKey for track KID");
            }

            // moov 改明文声明：sample entry fourcc <- frma，sinf -> free
            Box frma = requireChild(moov, sinf, "frma");
            checkBounds(moov, frma.bodyStart, 4);
            System.arraycopy(moov, frma.bodyStart, moov, entry.start + 4, 4);
            putFourcc(moov, sinf.start + 4, "free");
        }
        if (trackKey == null) return false;

        if (child(moov, stbl, "seig") != null) throw new IOException("Sample encryption groups unsupported");
        for (Box c : childrenOf(moov, stbl.bodyStart, stbl.end)) {
            if (("sgpd".equals(c.type) || "sbgp".equals(c.type))
                    && "seig".equals(fourcc(moov, c.bodyStart + 4))) {
                throw new IOException("Sample encryption groups unsupported");
            }
        }

        Box stsz = requireChild(moov, stbl, "stsz");
        long uniformSize = u32(moov, stsz.bodyStart + 4);
        int sampleCount = indexCount(moov, stsz.bodyStart + 8);
        long[] sizes = new long[sampleCount];
        for (int i = 0; i < sampleCount; i++) {
            sizes[i] = uniformSize != 0 ? uniformSize : u32(moov, stsz.bodyStart + 12 + i * 4);
        }

        Box stsc = requireChild(moov, stbl, "stsc");
        int stscCount = indexCount(moov, stsc.bodyStart + 4);
        if (stscCount == 0) throw new IOException("Empty stsc");
        Box chunkBox = child(moov, stbl, "stco");
        boolean co64 = chunkBox == null;
        if (co64) chunkBox = requireChild(moov, stbl, "co64");
        int chunkCount = indexCount(moov, chunkBox.bodyStart + 4);

        long[] offsets = new long[sampleCount];
        int sample = 0;
        int stscIdx = 0;
        for (int chunk = 1; chunk <= chunkCount; chunk++) {
            while (stscIdx + 1 < stscCount
                    && u32(moov, stsc.bodyStart + 8 + (stscIdx + 1) * 12) <= chunk) {
                stscIdx++;
            }
            if (u32(moov, stsc.bodyStart + 8 + stscIdx * 12) > chunk) {
                throw new IOException("Invalid first chunk");
            }
            int samplesPerChunk = (int) u32(moov, stsc.bodyStart + 12 + stscIdx * 12);
            int descIndex = (int) u32(moov, stsc.bodyStart + 16 + stscIdx * 12);
            if (descIndex != 1) throw new IOException("Unsupported sample description index");
            long chunkOffset = co64
                    ? u64(moov, chunkBox.bodyStart + 8 + (chunk - 1) * 8)
                    : u32(moov, chunkBox.bodyStart + 8 + (chunk - 1) * 4);
            for (int j = 0; j < samplesPerChunk; j++) {
                if (sample >= sampleCount) throw new IOException("Chunk/sample mismatch");
                offsets[sample] = chunkOffset;
                chunkOffset += sizes[sample];
                sample++;
            }
        }
        if (sample != sampleCount) throw new IOException("Chunk/sample mismatch");

        Box senc = requireChild(moov, stbl, "senc");
        int flags = (int) u32(moov, senc.bodyStart);
        if ((flags & ~3) != 0) throw new IOException("Only patternless CENC AES-CTR supported");
        int sencCount = indexCount(moov, senc.bodyStart + 4);
        if (sencCount != sampleCount) throw new IOException("senc/sample count mismatch");
        int p = senc.bodyStart + 8;
        for (int i = 0; i < sampleCount; i++) {
            byte[] iv = new byte[16];
            checkBounds(moov, p, trackIvSize);
            System.arraycopy(moov, p, iv, 0, trackIvSize); // senc IV 按 tenc 声明的 8/16 字节读取
            p += trackIvSize;
            if ((flags & 2) == 0) {
                if (sizes[i] > 0) {
                    result.segments.add(new Segment(offsets[i], offsets[i] + sizes[i], 0, iv, trackKey));
                }
                continue;
            }
            int subCount = u16(moov, p);
            p += 2;
            long walked = 0;
            long encrypted = 0;
            for (int s = 0; s < subCount; s++) {
                int clearSize = u16(moov, p);
                long encSize = u32(moov, p + 2);
                p += 6;
                walked += clearSize;
                if (walked + encSize > sizes[i]) throw new IOException("Invalid CENC subsample size");
                if (encSize > 0) {
                    long start = offsets[i] + walked;
                    result.segments.add(new Segment(start, start + encSize, encrypted, iv, trackKey));
                }
                walked += encSize;
                encrypted += encSize;
            }
            if (walked != sizes[i]) throw new IOException("Incomplete CENC subsample coverage");
        }
        return true;
    }

    // ------------------------------------------------------------------ DataSource

    @Override
    public long open(DataSpec dataSpec) throws IOException {
        String cacheKey = dataSpec.uri.toString();
        synchronized (factory) {
            parsed = factory.cache.get(cacheKey);
            if (parsed == null) {
                parsed = parse(factory.upstream, dataSpec, factory.keys, factory.wildcardKey);
                factory.cache.put(cacheKey, parsed);
            }
        }
        position = dataSpec.position;
        List<Segment> segments = parsed.segments;
        int lo = 0;
        int hi = segments.size();
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (segments.get(mid).start <= position) lo = mid + 1;
            else hi = mid;
        }
        // lo 是第一个 start > position 的下标；必须回退到最后一个 start <= position 的片段，
        // 因为 seek 位置可能落在某个 sample 内部（非边界），其尾部仍需解密。
        segmentIndex = lo - 1;
        if (segmentIndex < 0) segmentIndex = 0;
        cipherSegment = null;
        cipherStreamStart = 0;
        cipher = null;
        return upstream.open(dataSpec);
    }

    @Override
    public int read(byte[] buffer, int offset, int length) throws IOException {
        int read = upstream.read(buffer, offset, length);
        if (read <= 0) return read;
        long readEnd = position + read;
        List<Segment> segments = parsed.segments;
        try {
            while (segmentIndex < segments.size()) {
                Segment seg = segments.get(segmentIndex);
                if (seg.start >= readEnd) break;
                long decStart = Math.max(position, seg.start);
                long decEnd = Math.min(readEnd, seg.end);
                if (decStart < decEnd) {
                    if (cipherSegment != seg || cipherStreamStart != decStart) {
                        byte[] iv = seg.iv.clone();
                        long relative = seg.offsetInSample + decStart - seg.start;
                        long counter = relative / 16;
                        int i = 15;
                        while (i >= 0 && counter != 0) {
                            long sum = (iv[i] & 0xffL) + (counter & 0xffL);
                            iv[i] = (byte) sum;
                            counter = (counter >>> 8) + (sum >>> 8);
                            i--;
                        }
                        if (counter != 0) throw new IOException("CENC counter overflow");
                        cipher = Cipher.getInstance("AES/CTR/NoPadding");
                        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(seg.key, "AES"), new IvParameterSpec(iv));
                        int skip = (int) (relative % 16);
                        if (skip != 0) cipher.update(new byte[skip]);
                        cipherSegment = seg;
                        cipherStreamStart = decStart;
                    }
                    int dst = offset + (int) (decStart - position);
                    int len = (int) (decEnd - decStart);
                    byte[] out = cipher.update(buffer, dst, len);
                    if (out == null || out.length != len) {
                        throw new IOException("CENC CTR provider buffered sample bytes");
                    }
                    System.arraycopy(out, 0, buffer, dst, len);
                    cipherStreamStart = decEnd;
                }
                if (seg.end <= readEnd) {
                    segmentIndex++;
                    cipherSegment = null;
                } else {
                    break;
                }
            }
            // moov 已改写为明文(缓存常驻)，按区间直接拷回
            long plainStart = Math.max(position, parsed.moovStart);
            long plainEnd = Math.min(readEnd, parsed.moovStart + parsed.moov.length);
            if (plainStart < plainEnd) {
                int src = (int) (plainStart - parsed.moovStart);
                int dst = offset + (int) (plainStart - position);
                int len = (int) (plainEnd - plainStart);
                System.arraycopy(parsed.moov, src, buffer, dst, len);
            }
        } catch (GeneralSecurityException e) {
            throw new IOException("CENC sample decryption failed", e);
        }
        position = readEnd;
        return read;
    }

    @Override
    public void close() throws IOException {
        upstream.close();
    }

    @Override
    public Uri getUri() {
        return upstream.getUri();
    }

    @Override
    public Map<String, List<String>> getResponseHeaders() {
        return upstream.getResponseHeaders();
    }

    @Override
    public void addTransferListener(TransferListener transferListener) {
        upstream.addTransferListener(transferListener);
    }
}