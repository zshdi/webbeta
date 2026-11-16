package com.fongmi.android.tv.download;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.media.MediaMuxer;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.ParsableByteArray;
import androidx.media3.extractor.CryptoData;
import androidx.media3.extractor.DataReader;
import androidx.media3.extractor.DefaultExtractorInput;
import androidx.media3.extractor.Extractor;
import androidx.media3.extractor.ExtractorInput;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.PositionHolder;
import androidx.media3.extractor.SeekMap;
import androidx.media3.extractor.TrackOutput;
import androidx.media3.extractor.ts.TsExtractor;

import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;

/**
 * 把合并后的 MPEG-TS 转封装为 MP4 单文件（不转码、不丢 PTS 精度）。
 *
 * <p>TS 直接播放时播放器只能按 PTS 猜关键帧位置，seek/快进会先解一批数据再对齐，
 * 表现为转圈卡一下。MP4 有明确的 stts/stss 索引，seek 直接命中关键帧。</p>
 *
 * <p>实现：media3 {@link TsExtractor}（已有依赖）解出 H.264/AAC 样本，
 * framework {@link MediaMuxer} 写 MP4。任何一步失败（编码不支持、时间戳非单调、
 * 设备 MPEG4Writer 拒绝等）都抛异常，由调用方回退为 TS 单文件，绝不产生半截文件。</p>
 */
public final class HlsMp4Muxer {

    /** 返回 true 表示转封装成功；失败时输出文件会被删除，调用方应回退 TS。 */
    public static boolean remux(File tsInput, File mp4Output, Cancel cancel) {
        if (tsInput == null || mp4Output == null || !tsInput.isFile() || tsInput.length() <= 0) return false;
        try {
            new Runner(tsInput, mp4Output, cancel).run();
            return mp4Output.isFile() && mp4Output.length() > 0;
        } catch (Throwable ignored) {
            mp4Output.delete();
            return false;
        }
    }

    public interface Cancel {

        boolean cancelled();
    }

    private HlsMp4Muxer() {
    }

    private static final class Runner implements ExtractorOutput {

        private static final long CHUNK_SIZE = 2L * 1024 * 1024;

        private final File input;
        private final File output;
        private final Cancel cancel;
        private final TsExtractor extractor = new TsExtractor();
        private final PositionHolder positionHolder = new PositionHolder();
        private final Track video = new Track(C.TRACK_TYPE_VIDEO);
        private final Track audio = new Track(C.TRACK_TYPE_AUDIO);
        @Nullable
        private MediaMuxer muxer;
        private boolean tracksEnded;
        private boolean ended;

        Runner(File input, File output, Cancel cancel) {
            this.input = input;
            this.output = output;
            this.cancel = cancel;
        }

        void run() throws Exception {
            extractor.init(this);
            try {
                long offset = 0;
                while (offset < input.length()) {
                    if (cancel.cancelled()) throw new IOException("remux cancelled");
                    long end = Math.min(offset + CHUNK_SIZE, input.length());
                    try (InputStream stream = open(offset)) {
                        DataReader reader = (buffer, off, len) -> {
                            int read = stream.read(buffer, off, len);
                            return read < 0 ? C.RESULT_END_OF_INPUT : read;
                        };
                        ExtractorInput extractorInput = new DefaultExtractorInput(reader, offset, end - offset);
                        int result;
                        do {
                            if (cancel.cancelled()) throw new IOException("remux cancelled");
                            result = extractor.read(extractorInput, positionHolder);
                        } while (result == Extractor.RESULT_CONTINUE);
                        if (result == Extractor.RESULT_SEEK) {
                            long target = positionHolder.position;
                            if (target < 0 || target >= input.length()) throw new IOException("remux seek out of range");
                            offset = target;
                            continue;
                        }
                    }
                    offset = end;
                    drain();
                }
                ended = true;
                drain();
                stopMuxer();
            } finally {
                extractor.release();
                releaseMuxer();
            }
        }

        private InputStream open(long offset) throws IOException {
            FileInputStream stream = new FileInputStream(input);
            long skipped = 0;
            try {
                while (skipped < offset) {
                    long step = stream.skip(offset - skipped);
                    if (step <= 0) throw new IOException("remux skip failed");
                    skipped += step;
                }
            } catch (IOException e) {
                stream.close();
                throw e;
            }
            return stream;
        }

        @Override
        public TrackOutput track(int id, int type) {
            if (type == C.TRACK_TYPE_VIDEO && !video.registered) {
                video.registered = true;
                return video;
            }
            if (type == C.TRACK_TYPE_AUDIO && !audio.registered) {
                audio.registered = true;
                return audio;
            }
            return new DroppingTrack();
        }

        @Override
        public void endTracks() {
            tracksEnded = true;
            try {
                drain();
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        }

        @Override
        public void seekMap(SeekMap seekMap) {
            // 顺序读，不需要 seek 表。
        }

        private void drain() throws IOException {
            maybeStartMuxer();
            if (muxer == null) return;
            while (video.registered && video.pending.peek() != null) writeSample(video);
            while (audio.registered && audio.pending.peek() != null) writeSample(audio);
        }

        private void maybeStartMuxer() throws IOException {
            if (muxer != null || !tracksEnded) return;
            if ((video.registered && !video.hasFormat()) || (audio.registered && !audio.hasFormat())) return;
            if (!video.registered && !audio.registered) throw new IOException("no muxable track");
            startMuxer();
        }

        private void writeSample(Track track) throws IOException {
            PendingSample sample = track.pending.poll();
            if (sample == null) return;
            byte[] payload = track.isVideo() ? toAvcc(sample.bytes) : sample.bytes;
            if (track.baseUs == C.TIME_UNSET) track.baseUs = sample.timeUs;
            long relative = sample.timeUs - track.baseUs;
            if (relative < track.lastUs) throw new IOException("non-monotonic timestamps");
            track.lastUs = relative;
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            info.set(0, payload.length, relative, sample.key ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
            muxer.writeSampleData(track.muxerIndex, ByteBuffer.wrap(payload), info);
        }

        private void startMuxer() throws IOException {
            MediaFormat videoFormat = video.registered ? buildVideoFormat(video.format) : null;
            MediaFormat audioFormat = audio.registered ? buildAudioFormat(audio.format) : null;
            if (video.registered && videoFormat == null) throw new IOException("unsupported video codec");
            if (audio.registered && audioFormat == null) throw new IOException("unsupported audio codec");
            MediaMuxer created = new MediaMuxer(output.getPath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            int videoIndex = videoFormat != null ? created.addTrack(videoFormat) : -1;
            int audioIndex = audioFormat != null ? created.addTrack(audioFormat) : -1;
            created.start();
            muxer = created;
            video.muxerIndex = videoIndex;
            audio.muxerIndex = audioIndex;
        }

        private void stopMuxer() throws IOException {
            MediaMuxer current = muxer;
            if (current == null) throw new IOException("muxer never started");
            muxer = null;
            current.stop();
            current.release();
        }

        private void releaseMuxer() {
            MediaMuxer current = muxer;
            if (current == null) return;
            muxer = null;
            try {
                current.release();
            } catch (Throwable ignored) {
            }
        }

        @Nullable
        private static MediaFormat buildVideoFormat(@Nullable Format format) throws IOException {
            if (format == null || format.sampleMimeType == null || !MimeTypes.VIDEO_H264.equals(format.sampleMimeType)) {
                return null;
            }
            if (format.width <= 0 || format.height <= 0) return null;
            List<byte[]> initialization = format.initializationData;
            if (initialization == null || initialization.size() < 2) return null;
            MediaFormat result = MediaFormat.createVideoFormat(format.sampleMimeType, format.width, format.height);
            if (format.frameRate > 0) result.setInteger(MediaFormat.KEY_FRAME_RATE, Math.round(format.frameRate));
            result.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 2 * 1024 * 1024);
            result.setByteBuffer("csd-0", ByteBuffer.wrap(withStartCode(initialization.get(0))));
            result.setByteBuffer("csd-1", ByteBuffer.wrap(withStartCode(initialization.get(1))));
            return result;
        }

        @Nullable
        private static MediaFormat buildAudioFormat(@Nullable Format format) throws IOException {
            if (format == null || format.sampleMimeType == null || !MimeTypes.AUDIO_AAC.equals(format.sampleMimeType)) {
                return null;
            }
            if (format.sampleRate <= 0 || format.channelCount <= 0) return null;
            List<byte[]> initialization = format.initializationData;
            if (initialization == null || initialization.isEmpty()) return null;
            MediaFormat result = MediaFormat.createAudioFormat(format.sampleMimeType, format.sampleRate, format.channelCount);
            result.setByteBuffer("csd-0", ByteBuffer.wrap(initialization.get(0)));
            return result;
        }

        /** MediaCodec/MediaMuxer 的 H.264 csd 与样本需要 Annex-B 起始码。 */
        private static byte[] withStartCode(byte[] nal) {
            byte[] result = new byte[nal.length + 4];
            result[0] = 0;
            result[1] = 0;
            result[2] = 0;
            result[3] = 1;
            System.arraycopy(nal, 0, result, 4, nal.length);
            return result;
        }

        /** Annex-B（00 00 01 / 00 00 00 01 分隔）转 MP4 需要的 4 字节长度前缀（AVCC）。 */
        private static byte[] toAvcc(byte[] annexB) {
            int nalCount = 0;
            int i = 0;
            while (i + 3 <= annexB.length) {
                int startCode = startCodeLength(annexB, i);
                if (startCode > 0) {
                    nalCount++;
                    i += startCode;
                } else {
                    i++;
                }
            }
            if (nalCount == 0) throw new IllegalStateException("no annex-b start code found");
            byte[] result = new byte[annexB.length + nalCount];
            int out = 0;
            int nalStart = -1;
            i = 0;
            while (i < annexB.length) {
                int startCode = startCodeLength(annexB, i);
                if (startCode > 0) {
                    if (nalStart >= 0) out = writeNal(result, out, annexB, nalStart, i - nalStart);
                    i += startCode;
                    nalStart = i;
                } else {
                    i++;
                }
            }
            if (nalStart >= 0) out = writeNal(result, out, annexB, nalStart, annexB.length - nalStart);
            if (out != result.length) throw new IllegalStateException("avcc size mismatch");
            return result;
        }

        private static int startCodeLength(byte[] data, int offset) {
            if (offset + 3 <= data.length && data[offset] == 0 && data[offset + 1] == 0 && data[offset + 2] == 1) return 3;
            if (offset + 4 <= data.length && data[offset] == 0 && data[offset + 1] == 0 && data[offset + 2] == 0 && data[offset + 3] == 1) return 4;
            return 0;
        }

        private static int writeNal(byte[] out, int outOffset, byte[] src, int srcOffset, int length) {
            out[outOffset] = (byte) (length >>> 24);
            out[outOffset + 1] = (byte) (length >>> 16);
            out[outOffset + 2] = (byte) (length >>> 8);
            out[outOffset + 3] = (byte) length;
            System.arraycopy(src, srcOffset, out, outOffset + 4, length);
            return outOffset + 4 + length;
        }
    }

    private static final class PendingSample {

        final byte[] bytes;
        final long timeUs;
        final boolean key;

        PendingSample(byte[] bytes, long timeUs, boolean key) {
            this.bytes = bytes;
            this.timeUs = timeUs;
            this.key = key;
        }
    }

    private static final class Track implements TrackOutput {

        final int type;
        boolean registered;
        @Nullable
        Format format;
        int muxerIndex = -1;
        long baseUs = C.TIME_UNSET;
        long lastUs = Long.MIN_VALUE;
        final ByteWindow window = new ByteWindow();
        final Deque<PendingSample> pending = new ArrayDeque<>();

        Track(int type) {
            this.type = type;
        }

        boolean isVideo() {
            return type == C.TRACK_TYPE_VIDEO;
        }

        boolean hasFormat() {
            return format != null;
        }

        @Override
        public void format(Format format) {
            this.format = format;
        }

        @Override
        public int sampleData(DataReader input, int length, boolean allowEndOfInput, int sampleDataPart) throws IOException {
            byte[] scratch = new byte[Math.min(length, 64 * 1024)];
            int total = 0;
            while (total < length) {
                int read = input.read(scratch, 0, Math.min(scratch.length, length - total));
                if (read == C.RESULT_END_OF_INPUT) {
                    if (total == 0 && allowEndOfInput) return C.RESULT_END_OF_INPUT;
                    if (total == 0) throw new EOFException();
                    break;
                }
                window.append(scratch, 0, read);
                total += read;
            }
            return total;
        }

        @Override
        public void sampleData(ParsableByteArray data, int length, int sampleDataPart) {
            window.append(data.getData(), data.getPosition(), length);
            data.setPosition(data.getPosition() + length);
        }

        @Override
        public void sampleMetadata(long timeUs, int flags, int size, int offset, @Nullable CryptoData cryptoData) {
            int end = window.size() - offset;
            int start = end - size;
            if (start < 0 || end > window.size()) throw new IllegalStateException("sample out of window");
            byte[] bytes = window.extract(start, end);
            window.consume(end);
            pending.add(new PendingSample(bytes, timeUs, (flags & C.BUFFER_FLAG_KEY_FRAME) != 0));
        }
    }

    /** 不参与成品的轨道（字幕/多音轨/私有流）：消费字节后丢弃。 */
    private static final class DroppingTrack implements TrackOutput {

        @Override
        public void format(Format format) {
        }

        @Override
        public int sampleData(DataReader input, int length, boolean allowEndOfInput, int sampleDataPart) throws IOException {
            byte[] scratch = new byte[Math.min(length, 64 * 1024)];
            int total = 0;
            while (total < length) {
                int read = input.read(scratch, 0, Math.min(scratch.length, length - total));
                if (read == C.RESULT_END_OF_INPUT) {
                    if (total == 0 && allowEndOfInput) return C.RESULT_END_OF_INPUT;
                    if (total == 0) throw new EOFException();
                    break;
                }
                total += read;
            }
            return total;
        }

        @Override
        public void sampleData(ParsableByteArray data, int length, int sampleDataPart) {
            data.setPosition(data.getPosition() + length);
        }

        @Override
        public void sampleMetadata(long timeUs, int flags, int size, int offset, @Nullable CryptoData cryptoData) {
        }
    }

    /** 可前向消费的字节窗口：sampleMetadata 用相对 offset 定位样本尾部。 */
    private static final class ByteWindow {

        private byte[] data = new byte[1 << 17];
        private int head;
        private int tail;

        int size() {
            return tail - head;
        }

        void append(byte[] source, int offset, int length) {
            if (length <= 0) return;
            ensure(length);
            System.arraycopy(source, offset, data, tail, length);
            tail += length;
        }

        private void ensure(int need) {
            if (tail + need <= data.length) return;
            int used = tail - head;
            if (head > 0 && data.length - head >= need) {
                System.arraycopy(data, head, data, 0, used);
                tail = used;
                head = 0;
                return;
            }
            byte[] grown = new byte[Math.max(data.length * 2, used + need)];
            System.arraycopy(data, head, grown, 0, used);
            data = grown;
            tail = used;
            head = 0;
        }

        void consume(int count) {
            head += count;
            if (head >= tail) {
                head = 0;
                tail = 0;
            }
        }

        byte[] extract(int start, int end) {
            int length = end - start;
            byte[] result = new byte[length];
            System.arraycopy(data, head + start, result, 0, length);
            return result;
        }
    }
}
