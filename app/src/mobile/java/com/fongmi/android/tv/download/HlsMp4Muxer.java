package com.fongmi.android.tv.download;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.media.MediaMuxer;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.DataReader;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.ParsableByteArray;
import androidx.media3.common.util.TimestampAdjuster;
import androidx.media3.extractor.DefaultExtractorInput;
import androidx.media3.extractor.DiscardingTrackOutput;
import androidx.media3.extractor.Extractor;
import androidx.media3.extractor.ExtractorInput;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.PositionHolder;
import androidx.media3.extractor.SeekMap;
import androidx.media3.extractor.TrackOutput;
import androidx.media3.extractor.text.SubtitleParser;
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory;
import androidx.media3.extractor.ts.TsExtractor;

import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;

/**
 * 把合并后的 MPEG-TS 转封装为 MP4 单文件（不转码、不改动时间轴）。
 *
 * <p>TS 直接播放时播放器只能按 PTS 猜关键帧位置，seek/快进会先解一批数据再对齐，
 * 表现为转圈卡一下。MP4 有明确的 stts/stss 索引，seek 直接命中关键帧。</p>
 *
 * <p>实现：media3 {@link TsExtractor}（HLS 模式，忽略分片拼接处的 continuity counter）
 * 解出 H.264/AAC 样本，framework {@link MediaMuxer} 写 MP4。H.264 样本与其 csd 保持
 * Annex-B（MediaMuxer 自己转成 avcC 的 NAL 长度前缀），AAC 样本为裸访问单元 + AudioSpecificConfig。</p>
 *
 * <p>任何一步失败（编码不支持、时间戳不可用、设备 MPEG4Writer 拒绝等）都返回 false，
 * 由调用方回退为 TS 单文件，绝不留下半截文件。</p>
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

        /** 等待另一条轨首样本的上限（条数与字节双阈值），避免单轨流无界堆积。 */
        private static final int MAX_PENDING = 600;
        private static final long MAX_PENDING_BYTES = 48L * 1024 * 1024;

        private final File input;
        private final File output;
        private final Cancel cancel;
        private final TsExtractor extractor = new TsExtractor(
                TsExtractor.MODE_HLS,
                TsExtractor.FLAG_EMIT_RAW_SUBTITLE_DATA,
                SubtitleParser.Factory.UNSUPPORTED,
                new TimestampAdjuster(0),
                new DefaultTsPayloadReaderFactory(0),
                TsExtractor.DEFAULT_TIMESTAMP_SEARCH_BYTES);
        private final PositionHolder positionHolder = new PositionHolder();
        private final Track video = new Track(C.TRACK_TYPE_VIDEO);
        private final Track audio = new Track(C.TRACK_TYPE_AUDIO);
        private final DiscardingTrackOutput dropping = new DiscardingTrackOutput();
        @Nullable
        private MediaMuxer muxer;
        private long baseUs = C.TIME_UNSET;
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
                long length = input.length();
                try (RandomAccessFile raf = new RandomAccessFile(input, "r")) {
                    Reader reader = new Reader(raf);
                    ExtractorInput extractorInput = new DefaultExtractorInput(reader, 0, length);
                    while (true) {
                        if (cancel.cancelled()) throw new IOException("remux cancelled");
                        int result = extractor.read(extractorInput, positionHolder);
                        drain();
                        if (result == Extractor.RESULT_SEEK) {
                            long target = positionHolder.position;
                            if (target < 0 || target > length) throw new IOException("remux seek out of range");
                            raf.seek(target);
                            extractorInput = new DefaultExtractorInput(reader, target, length);
                            continue;
                        }
                        if (result == Extractor.RESULT_END_OF_INPUT) break;
                    }
                }
                if (cancel.cancelled()) throw new IOException("remux cancelled");
                ended = true;
                drain();
                stopMuxer();
            } finally {
                releaseMuxer();
                extractor.release();
            }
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
            return dropping;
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
            if (muxer == null) {
                if (!startMuxer()) {
                    if (overflow()) throw new IOException("muxer start stalled");
                    return;
                }
            }
            if (baseUs == C.TIME_UNSET) {
                if (!baseReady()) return;
                baseUs = computeBaseUs();
                if (baseUs == C.TIME_UNSET) return;
            }
            writeAll(video);
            writeAll(audio);
        }

        /** 两条轨各拿到首样本后再定时间基准，避免先到的轨决定基准、后到的轨出现负 PTS。 */
        private boolean baseReady() {
            if (ended) return true;
            boolean videoReady = !waitingFirstSample(video);
            boolean audioReady = !waitingFirstSample(audio);
            return videoReady && audioReady || overflow();
        }

        private boolean overflow() {
            return video.pending.size() >= MAX_PENDING || audio.pending.size() >= MAX_PENDING
                    || video.pendingBytes >= MAX_PENDING_BYTES || audio.pendingBytes >= MAX_PENDING_BYTES;
        }

        private static boolean waitingFirstSample(Track track) {
            return track.registered && !track.unmuxable && track.pending.isEmpty();
        }

        private boolean startMuxer() throws IOException {
            if (muxer != null) return true;
            if (!tracksEnded) return false;
            if (!video.registered && !audio.registered) throw new IOException("no muxable track");
            if (video.registered && !video.hasFormat()) return false;
            if (audio.registered && !audio.hasFormat()) return false;
            if (video.registered && video.unmuxable) throw new IOException("unsupported video codec");
            if (audio.registered && audio.unmuxable) throw new IOException("unsupported audio codec");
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
            baseUs = computeBaseUs();
            return true;
        }

        /** 以两条轨首个待写样本的较小时间戳为基准，避免另一条轨出现负 PTS 被截断。 */
        private long computeBaseUs() {
            long base = C.TIME_UNSET;
            PendingSample first;
            if ((first = video.pending.peekFirst()) != null) base = first.timeUs;
            if ((first = audio.pending.peekFirst()) != null && (base == C.TIME_UNSET || first.timeUs < base)) base = first.timeUs;
            return base;
        }

        private void writeAll(Track track) throws IOException {
            PendingSample sample;
            while ((sample = track.pending.poll()) != null) {
                track.pendingBytes -= sample.bytes.length;
                writeSample(track, sample);
            }
        }

        private void writeSample(Track track, PendingSample sample) throws IOException {
            if (track.isVideo() && !track.wroteAny && !sample.key) return;
            if (baseUs == C.TIME_UNSET) baseUs = sample.timeUs;
            long relative = sample.timeUs - baseUs;
            if (relative < 0) relative = 0;
            if (track.wroteAny) {
                long delta = relative - track.lastUs;
                if (delta <= 0) {
                    relative = track.lastUs + Math.max(1, track.lastDelta);
                } else {
                    track.lastDelta = delta;
                }
            }
            track.lastUs = relative;
            track.wroteAny = true;
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            info.set(0, sample.bytes.length, relative, sample.key ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
            muxer.writeSampleData(track.muxerIndex, ByteBuffer.wrap(sample.bytes), info);
        }

        private void stopMuxer() throws IOException {
            MediaMuxer current = muxer;
            if (current == null) throw new IOException("muxer never started");
            muxer = null;
            if (video.registered && video.muxerIndex >= 0 && !video.wroteAny) {
                // 没有可写的视频帧（例如编码识别失败/全被判定为非关键帧）：宁可回退 TS 也不要产出无画面 MP4。
                try {
                    current.release();
                } catch (Throwable ignored) {
                }
                throw new IOException("no video sample written");
            }
            current.stop();
            current.release();
        }

        @Nullable
        private static MediaFormat buildVideoFormat(@Nullable Format format) {
            if (format == null || format.sampleMimeType == null || !MimeTypes.VIDEO_H264.equals(format.sampleMimeType)) {
                return null;
            }
            if (format.width <= 0 || format.height <= 0) return null;
            List<byte[]> initialization = format.initializationData;
            if (initialization == null || initialization.size() < 2) return null;
            MediaFormat result = MediaFormat.createVideoFormat(format.sampleMimeType, format.width, format.height);
            if (format.frameRate > 0) result.setInteger(MediaFormat.KEY_FRAME_RATE, Math.round(format.frameRate));
            result.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 2 * 1024 * 1024);
            result.setByteBuffer("csd-0", ByteBuffer.wrap(annexB(initialization.get(0))));
            result.setByteBuffer("csd-1", ByteBuffer.wrap(annexB(initialization.get(1))));
            return result;
        }

        @Nullable
        private static MediaFormat buildAudioFormat(@Nullable Format format) {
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

        /** media3 的 SPS/PPS 已带 3 字节起始码；只有缺失时才补 4 字节起始码。 */
        private static byte[] annexB(byte[] nal) {
            if (nal.length >= 3 && nal[0] == 0 && nal[1] == 0 && nal[2] == 1) return nal;
            if (nal.length >= 4 && nal[0] == 0 && nal[1] == 0 && nal[2] == 0 && nal[3] == 1) return nal;
            byte[] result = new byte[nal.length + 4];
            result[2] = 0;
            result[3] = 1;
            System.arraycopy(nal, 0, result, 4, nal.length);
            return result;
        }

        private final class Reader implements DataReader {

            private final RandomAccessFile raf;

            Reader(RandomAccessFile raf) {
                this.raf = raf;
            }

            @Override
            public int read(byte[] buffer, int offset, int length) throws IOException {
                if (cancel.cancelled()) throw new IOException("remux cancelled");
                int read = raf.read(buffer, offset, length);
                return read < 0 ? C.RESULT_END_OF_INPUT : read;
            }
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
        long lastUs = 0;
        long lastDelta = 1;
        long pendingBytes;
        boolean wroteAny;
        /** format 已确定但编码不受支持/参数缺失：直接丢样本，避免无限堆积。 */
        boolean unmuxable;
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
            this.unmuxable = !isMuxable(format);
        }

        boolean isMuxable(@Nullable Format format) {
            if (format == null || format.sampleMimeType == null) return false;
            List<byte[]> initialization = format.initializationData;
            if (isVideo()) {
                return MimeTypes.VIDEO_H264.equals(format.sampleMimeType)
                        && format.width > 0 && format.height > 0
                        && initialization != null && initialization.size() >= 2;
            }
            return MimeTypes.AUDIO_AAC.equals(format.sampleMimeType)
                    && format.sampleRate > 0 && format.channelCount > 0
                    && initialization != null && !initialization.isEmpty();
        }

        @Override
        public int sampleData(DataReader input, int length, boolean allowEndOfInput, int sampleDataPart) throws IOException {
            byte[] scratch = new byte[Math.min(Math.max(length, 1), 64 * 1024)];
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
            if (unmuxable || format == null) return;
            pendingBytes += bytes.length;
            pending.add(new PendingSample(bytes, timeUs, (flags & C.BUFFER_FLAG_KEY_FRAME) != 0));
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
