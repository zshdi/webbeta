package androidx.media3.exoplayer.hls;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

final class CmgTsDecoder {

    private static final int TS_PACKET = 188;
    private static final int MAX_SEGMENT = 16 * 1024 * 1024;

    private CmgTsDecoder() {
    }

    static boolean isTransportStream(byte[] data) {
        return data != null && data.length > 0 && data.length % TS_PACKET == 0
                && (data[0] & 0xFF) == 0x47;
    }

    static int maxSegment() {
        return MAX_SEGMENT;
    }

    static void decrypt(byte[] ts, CmgSession session) {
        List<Pes> segments = collect(ts);
        if (segments.isEmpty()) return;
        if (session.isReleased() || !CmgSession.available()) return;
        session.ensurePlayerTag();

        List<Output> outputs = new ArrayList<>();
        for (Pes pes : segments) {
            byte[] es = pes.data.toByteArray();
            int headerLen = pes.headerLen;
            int pesLength = pes.pesLength;
            boolean invalid = false;
            if (pesLength != 0) {
                int expected = pesLength - (headerLen - 6);
                if (expected < 0 || es.length < expected) invalid = true;
                else if (expected != es.length) es = Arrays.copyOf(es, expected);
            }
            if (invalid) continue;

            ByteArrayOutputStream out = new ByteArrayOutputStream(es.length);
            List<Range> ranges = nalRanges(es);
            int written = 0;
            boolean decoded = false;
            for (Range range : ranges) {
                out.write(es, written, range.start - written);
                int len = range.end - range.start;
                int type = es[range.start] & 31;
                if (session.isReleased()) return;
                if (!session.beforeNal(type)) return;
                byte[] nal;
                if (type == 7) {
                    nal = Arrays.copyOfRange(es, range.start, range.start + len);
                    if (len > 2) {
                        int flag = nal[2] & 3;
                        session.decodeActive = flag == 1 || flag == 2;
                    }
                    if (CmgNativeRuntime.decodeStateNal(nal) == null) {
                        session.reject();
                        return;
                    }
                    if (len > 2) {
                        byte header = nal[2];
                        if ((header & 3) == 0) nal = null;
                        else nal[2] = (byte) (header & ~3);
                    }
                } else if (type == 1 || type == 5) {
                    session.onVideoNal();
                    if (session.decodeActive) {
                        nal = Arrays.copyOfRange(es, range.start, range.start + len);
                        int size = CmgNativeRuntime.decodeVideoNalInPlace(nal, 0, nal.length);
                        if (size < 0 || size > nal.length) {
                            session.reject();
                            return;
                        }
                        if (size != nal.length) nal = Arrays.copyOf(nal, size);
                    } else {
                        nal = null;
                    }
                } else {
                    nal = null;
                }
                if (nal != null) {
                    out.write(nal, 0, nal.length);
                    decoded = true;
                } else {
                    out.write(es, range.start, range.end - range.start);
                }
                written = range.end;
            }
            out.write(es, written, es.length - written);
            if (!decoded) continue;
            byte[] plain = out.toByteArray();

            int slotCapacity = 0;
            for (Slot slot : pes.slots) slotCapacity += slot.length;
            if (plain.length + headerLen > slotCapacity) return;
            if (pesLength != 0 && plain.length + headerLen - 6 > 65535) return;
            outputs.add(new Output(pes, plain));
        }
        if (outputs.isEmpty()) return;
        writeBack(ts, outputs);
        fixContinuity(ts, segments.get(0).pid);
    }

    private static List<Pes> collect(byte[] ts) {
        if (ts.length == 0 || ts.length % TS_PACKET != 0) return Collections.emptyList();
        List<Pes> result = new ArrayList<>();
        int targetPid = -1;
        Pes current = null;
        for (int p = 0; p < ts.length; p += TS_PACKET) {
            if ((ts[p] & 0xFF) != 0x47) return Collections.emptyList();
            byte b1 = ts[p + 1];
            if ((b1 & 0x80) != 0) return Collections.emptyList();
            int pid = ((b1 & 0x1F) << 8) | (ts[p + 2] & 0xFF);
            int afc = (ts[p + 3] >>> 4) & 3;
            if (afc == 0) return Collections.emptyList();
            int end = p + TS_PACKET;
            if (afc == 2) continue;
            int payload = p + 4;
            if (afc == 3) payload = (ts[payload] & 0xFF) + 1 + payload;
            if (payload > end) return Collections.emptyList();
            if (payload == end) continue;
            boolean pusi = (b1 & 0x40) != 0;
            if (targetPid < 0 && pusi && isPesStart(ts, payload, end)) targetPid = pid;
            if (pid != targetPid) continue;
            if (pusi) {
                if (current != null) result.add(current);
                if (isPesStart(ts, payload, end)) {
                    int headerLen = (ts[payload + 8] & 0xFF) + 9;
                    if (payload + headerLen > end) headerLen = -1;
                    if (headerLen < 0) return Collections.emptyList();
                    int pesLength = ((ts[payload + 4] & 0xFF) << 8) | (ts[payload + 5] & 0xFF);
                    current = new Pes(ts, pid, payload, headerLen, pesLength);
                    int payloadLen = end - payload;
                    current.slots.add(new Slot(p, payload, payloadLen));
                    current.data.write(ts, payload + headerLen, payloadLen - headerLen);
                } else {
                    current = null;
                }
            } else if (current != null && payload < end) {
                int payloadLen = end - payload;
                current.data.write(ts, payload, payloadLen);
                current.slots.add(new Slot(p, payload, payloadLen));
            }
        }
        if (current != null) result.add(current);
        return result;
    }

    private static boolean isPesStart(byte[] ts, int off, int end) {
        if (off + 9 > end) return false;
        return ts[off] == 0 && ts[off + 1] == 0 && ts[off + 2] == 1
                && (ts[off + 3] & 0xF0) == 0xE0;
    }

    private static List<Range> nalRanges(byte[] es) {
        List<Range> ranges = new ArrayList<>();
        int[] code = startCode(es, 0);
        while (code != null) {
            int after = code[0] + code[1];
            int[] next = startCode(es, after);
            int nextPos = next != null ? next[0] : es.length;
            if (after < nextPos) ranges.add(new Range(after, nextPos));
            code = next;
        }
        return ranges;
    }

    private static int[] startCode(byte[] data, int from) {
        for (int i = Math.max(0, from); i + 2 < data.length; i++) {
            if (data[i] != 0 || data[i + 1] != 0) continue;
            if (data[i + 2] == 1) return new int[]{i, 3};
            if (i + 3 < data.length && data[i + 2] == 0 && data[i + 3] == 1) return new int[]{i, 4};
        }
        return null;
    }

    private static void writeBack(byte[] ts, List<Output> outputs) {
        for (Output output : outputs) {
            Pes pes = output.pes;
            byte[] plain = output.data;
            int headerLen = pes.headerLen;
            int total = plain.length + headerLen;
            byte[] merged = new byte[total];
            System.arraycopy(pes.header, 0, merged, 0, headerLen);
            System.arraycopy(plain, 0, merged, headerLen, plain.length);
            if (pes.pesLength > 0) {
                int length = total - 6;
                merged[4] = (byte) (length >>> 8);
                merged[5] = (byte) length;
            }
            int off = 0;
            for (Slot slot : pes.slots) {
                int remain = total - off;
                if (remain >= slot.length) {
                    System.arraycopy(merged, off, ts, slot.payload, slot.length);
                    off += slot.length;
                } else {
                    int p = slot.packet;
                    if (remain == 0) {
                        ts[p + 1] = (byte) (ts[p + 1] & ~0x40);
                        ts[p + 3] = (byte) ((ts[p + 3] & ~0x30) | 0x20);
                        slot.fill(183, ts);
                    } else {
                        ts[p + 3] = (byte) ((ts[p + 3] & ~0x30) | 0x30);
                        slot.fill(183 - remain, ts);
                        System.arraycopy(merged, off, ts, (p + TS_PACKET) - remain, remain);
                        off += remain;
                    }
                }
            }
        }
    }

    private static void fixContinuity(byte[] ts, int pid) {
        int previous = -1;
        for (int p = 0; p + 3 < ts.length; p += TS_PACKET) {
            int currentPid = ((ts[p + 1] & 0x1F) << 8) | (ts[p + 2] & 0xFF);
            if (currentPid != pid) continue;
            int b3 = ts[p + 3] & 0xFF;
            boolean hasPayload = ((b3 >>> 4) & 1) != 0;
            if (previous >= 0) {
                if (hasPayload) previous = (previous + 1) & 15;
                ts[p + 3] = (byte) ((b3 & 0xF0) | previous);
            } else {
                previous = b3 & 15;
            }
        }
    }

    private static final class Pes {
        final ByteArrayOutputStream data = new ByteArrayOutputStream();
        final List<Slot> slots = new ArrayList<>();
        final byte[] header;
        final int pid;
        final int headerLen;
        final int pesLength;

        Pes(byte[] ts, int pid, int payload, int headerLen, int pesLength) {
            this.header = Arrays.copyOfRange(ts, payload, payload + headerLen);
            this.pid = pid;
            this.headerLen = headerLen;
            this.pesLength = pesLength;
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

        void fill(int adaptationLength, byte[] ts) {
            int available = (payload - packet) - 5;
            ts[packet + 4] = (byte) adaptationLength;
            if (adaptationLength == 0) return;
            int from;
            if (available > 0) {
                from = packet + 5 + available;
            } else {
                ts[packet + 5] = 0;
                from = packet + 6;
            }
            int to = packet + 5 + adaptationLength;
            if (from < to) Arrays.fill(ts, from, to, (byte) 0xFF);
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

    private static final class Output {
        final Pes pes;
        final byte[] data;

        Output(Pes pes, byte[] data) {
            this.pes = pes;
            this.data = data;
        }
    }
}