package com.carplay.siqirelay.kove;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Yunmo JPEG cluster protocol (port 8200, used by Kove 625X and compatible dashes)
 * plus ThinkerRide BLE ByteCat fragmentation helper (used by Kove 450 Rally).
 */
public final class KoveYunmoProtocol {
    public static final int YUNMO_PORT = 8200;

    public interface DiagnosticCallback {
        void onDiagnostic(String message);
    }

    public static final class Frame {
        public final int command;
        public final byte[] payload;

        public Frame(int command, byte[] payload) {
            this.command = command;
            this.payload = payload != null ? payload : new byte[0];
        }
    }

    private KoveYunmoProtocol() {}

    public static byte[] simple(int command, byte[] payload) {
        byte[] body = payload != null ? payload : new byte[0];
        int hi = (body.length >> 8) & 0xFF;
        int lo = body.length & 0xFF;
        byte[] out = new byte[8 + body.length + 1];
        out[0] = (byte) 0xFE;
        out[1] = (byte) 0xFE;
        out[2] = (byte) 0xFE;
        out[3] = (byte) 0xFE;
        out[4] = (byte) (command & 0xFF);
        out[5] = (byte) hi;
        out[6] = (byte) lo;
        out[7] = (byte) ((hi + lo) & 0xFF);
        if (body.length > 0) {
            System.arraycopy(body, 0, out, 8, body.length);
        }
        int sum = 0;
        for (int i = 4; i < 8 + body.length; i++) {
            sum = (sum + (out[i] & 0xFF)) & 0xFF;
        }
        out[8 + body.length] = (byte) sum;
        return out;
    }

    public static byte[] jpeg(byte[] image, long id) throws IOException {
        if (image == null || image.length == 0 || image.length > (65535 - 1) * 32) {
            throw new IOException("Yunmo JPEG 长度异常");
        }
        int padded = ((image.length + 31) / 32) * 32;
        int blocks = (padded + 32) / 32;
        byte[] out = new byte[40 + padded];
        out[0] = (byte) 0xFE;
        out[1] = (byte) 0xFE;
        out[2] = (byte) 0xFE;
        out[3] = (byte) 0xFE;
        out[4] = 0x1D;
        out[5] = (byte) ((blocks >> 8) & 0xFF);
        out[6] = (byte) (blocks & 0xFF);
        out[7] = (byte) (((out[5] & 0xFF) + (out[6] & 0xFF)) & 0xFF);

        // Little-endian image length at offset 8..11
        out[8] = (byte) (image.length & 0xFF);
        out[9] = (byte) ((image.length >> 8) & 0xFF);
        out[10] = (byte) ((image.length >> 16) & 0xFF);
        out[11] = (byte) ((image.length >> 24) & 0xFF);

        int byteSum = 0;
        for (byte b : image) {
            byteSum = (byteSum + (b & 0xFF)) & 0xFFFF;
        }
        out[12] = (byte) (byteSum & 0xFF);
        out[13] = (byte) ((byteSum >> 8) & 0xFF);

        // Little-endian frame id at offset 16..19
        out[16] = (byte) (id & 0xFF);
        out[17] = (byte) ((id >> 8) & 0xFF);
        out[18] = (byte) ((id >> 16) & 0xFF);
        out[19] = (byte) ((id >> 24) & 0xFF);

        System.arraycopy(image, 0, out, 40, image.length);
        return out;
    }

    public static Frame readFrame(InputStream in) throws IOException {
        return readFrame(in, false, new int[]{-1}, null);
    }

    public static Frame readFrame(
            InputStream in,
            boolean tolerateChecksumMismatch,
            int[] pushback,
            DiagnosticCallback diag
    ) throws IOException {
        byte[] header = readExactly(in, 8, pushback);
        int slips = 0;
        while (true) {
            while (!((header[0] & 0xFF) == 254
                    && (header[1] & 0xFF) == 254
                    && (header[2] & 0xFF) == 254
                    && (header[3] & 0xFF) == 254
                    && (header[4] & 0xFF) != 254)) {
                if (slips >= 4096) throw new IOException("Yunmo 同步失败");
                System.arraycopy(header, 1, header, 0, 7);
                int next = readSingleByte(in, pushback);
                if (next < 0) throw new EOFException("Yunmo EOF");
                header[7] = (byte) next;
                slips++;
            }

            int cmd = header[4] & 0xFF;
            int b1 = header[5] & 0xFF;
            int b2 = header[6] & 0xFF;
            int lenChk = header[7] & 0xFF;
            int len = (b1 << 8) | b2;
            if (len > 10240 || lenChk != ((b1 + b2) & 0xFF)) {
                if (!tolerateChecksumMismatch) {
                    throw new IOException("Yunmo 长度校验失败");
                }
                if (diag != null) {
                    diag.onDiagnostic(String.format("Yunmo 帧头长度异常 hdr=[%s] (slips=%d)", hex(header, 8), slips));
                }
                if (slips >= 4096) throw new IOException("Yunmo 同步失败");
                System.arraycopy(header, 1, header, 0, 7);
                int next = readSingleByte(in, pushback);
                if (next < 0) throw new EOFException("Yunmo EOF");
                header[7] = (byte) next;
                slips++;
                continue;
            }
            byte[] body = readExactly(in, len, pushback);
            int checksum = readSingleByte(in, pushback);
            if (checksum < 0) throw new EOFException("Yunmo EOF");

            int stdSum = (cmd + b1 + b2 + lenChk) & 0xFF;
            int bodySum = 0;
            int xorSum = cmd ^ b1 ^ b2 ^ lenChk;
            for (byte v : body) {
                int ub = v & 0xFF;
                stdSum = (stdSum + ub) & 0xFF;
                bodySum = (bodySum + ub) & 0xFF;
                xorSum ^= ub;
            }
            if (stdSum != checksum) {
                int noLenChkSum = (cmd + b1 + b2 + bodySum) & 0xFF;
                int withSyncSum = (stdSum + 0xF8) & 0xFF;
                if (diag != null) {
                    diag.onDiagnostic(String.format(
                            "Yunmo 校验和差异 cmd=0x%02X len=%d got=0x%02X calc=0x%02X (noLen=0x%02X body=0x%02X sync=0x%02X xor=0x%02X) hdr=[%s] body=[%s]",
                            cmd, len, checksum, stdSum, noLenChkSum, bodySum, withSyncSum, xorSum,
                            hex(header, 8), hex(body, 32)));
                }
                if (!tolerateChecksumMismatch) {
                    throw new IOException("Yunmo 校验失败");
                }
                boolean altMatch = checksum == noLenChkSum
                        || checksum == bodySum
                        || checksum == withSyncSum
                        || checksum == xorSum
                        || checksum == 0x00;
                if (!altMatch && checksum == 0xFE && pushback != null && pushback.length > 0) {
                    pushback[0] = 0xFE;
                }
                boolean knownCmd = cmd == 0x32 || cmd == 0x33 || cmd == 0x34 || cmd == 0xA0 || cmd == 0xB0;
                if (knownCmd || altMatch) {
                    return new Frame(cmd, body);
                }
                if (slips >= 4096) throw new IOException("Yunmo 同步失败");
                header = readExactly(in, 8, pushback);
                slips++;
                continue;
            }
            return new Frame(cmd, body);
        }
    }

    public static String hex(byte[] bytes, int max) {
        if (bytes == null || bytes.length == 0) return "";
        int shown = Math.min(max, bytes.length);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < shown; i++) {
            if (i > 0) sb.append(' ');
            sb.append(String.format("%02x", bytes[i] & 0xFF));
        }
        if (bytes.length > max) {
            sb.append(" ...(").append(bytes.length).append("B)");
        }
        return sb.toString();
    }

    public static int[] parseDimensions(byte[] data) {
        if (data == null || data.length < 8) return null;
        int w = ((data[4] & 0xFF) << 8) | (data[5] & 0xFF);
        int h = ((data[6] & 0xFF) << 8) | (data[7] & 0xFF);
        if (w < 16 || w > 1920 || h < 16 || h > 1080) return null;
        return new int[]{w & ~1, h & ~1};
    }

    public static Long parseAck(byte[] data) {
        if (data == null || data.length < 5 || (data[0] & 0xFF) != 0) return null;
        return (data[1] & 0xFFL)
                | ((data[2] & 0xFFL) << 8)
                | ((data[3] & 0xFFL) << 16)
                | ((data[4] & 0xFFL) << 24);
    }

    /**
     * Fragments ThinkerRide BLE JSON payload into ByteCat chunks (matching CarWithin ThinkerRideProtocol.byteCat).
     */
    public static List<byte[]> byteCat(String json, int[] sequenceHolder) {
        byte[] raw = json.getBytes(StandardCharsets.UTF_8);
        int sum = 0;
        for (byte b : raw) sum = (sum + (b & 0xFF)) & 0xFF;

        byte[] payload = new byte[raw.length + 3];
        System.arraycopy(raw, 0, payload, 0, raw.length);
        payload[raw.length] = (byte) (((sum >> 4) & 0x0F) | 0x80);
        payload[raw.length + 1] = (byte) ((sum & 0x0F) | 0x80);
        payload[raw.length + 2] = 0;

        List<byte[]> chunks = new ArrayList<>();
        int seq = sequenceHolder != null && sequenceHolder.length > 0 ? sequenceHolder[0] : 0;
        for (int start = 0; start < payload.length; start += 100) {
            int len = Math.min(100, payload.length - start);
            byte[] packet = new byte[104];
            packet[0] = (byte) 0xFE;
            packet[1] = (byte) ((seq >> 8) & 0xFF);
            packet[2] = (byte) (seq & 0xFF);
            seq = (seq + 1) & 0xFFFF;
            System.arraycopy(payload, start, packet, 3, len);
            packet[3 + len] = (byte) 0xFF;
            chunks.add(packet);
        }
        if (sequenceHolder != null && sequenceHolder.length > 0) {
            sequenceHolder[0] = seq;
        }
        return chunks;
    }

    /**
     * Extracts complete JSON objects from possibly fragmented ThinkerRide BLE ATT notifications.
     */
    public static final class JsonStreamAssembler {
        private final ByteArrayOutputStream pending = new ByteArrayOutputStream();

        public synchronized List<String> append(byte[] fragment) {
            List<String> out = new ArrayList<>();
            if (fragment == null || fragment.length == 0) return out;
            pending.write(fragment, 0, fragment.length);
            byte[] bytes = pending.toByteArray();
            int depth = 0;
            int begin = 0;
            int consumed = 0;
            boolean quoted = false;
            boolean escaped = false;
            for (int i = 0; i < bytes.length; i++) {
                int b = bytes[i] & 0xFF;
                if (escaped) {
                    escaped = false;
                    continue;
                }
                if (b == 92 && quoted) {
                    escaped = true;
                    continue;
                }
                if (b == 34) {
                    quoted = !quoted;
                    continue;
                }
                if (quoted) continue;
                if (b == 123) {
                    if (depth == 0) begin = i;
                    depth++;
                } else if (b == 125 && depth > 0) {
                    depth--;
                    if (depth == 0) {
                        out.add(new String(bytes, begin, i - begin + 1, StandardCharsets.UTF_8));
                        consumed = i + 1;
                    }
                }
            }
            if (consumed > 0) {
                pending.reset();
                if (consumed < bytes.length) {
                    pending.write(bytes, consumed, bytes.length - consumed);
                }
            } else if (bytes.length > 8192) {
                pending.reset();
            }
            return out;
        }
    }

    private static int readSingleByte(InputStream in, int[] pushback) throws IOException {
        if (pushback != null && pushback.length > 0 && pushback[0] >= 0) {
            int b = pushback[0];
            pushback[0] = -1;
            return b;
        }
        return in.read();
    }

    private static byte[] readExactly(InputStream in, int count, int[] pushback) throws IOException {
        byte[] buf = new byte[count];
        int off = 0;
        if (count > 0 && pushback != null && pushback.length > 0 && pushback[0] >= 0) {
            buf[0] = (byte) pushback[0];
            pushback[0] = -1;
            off = 1;
        }
        while (off < count) {
            int n = in.read(buf, off, count - off);
            if (n < 0) throw new EOFException("Yunmo EOF");
            off += n;
        }
        return buf;
    }

    private static byte[] readExactly(InputStream in, int count) throws IOException {
        return readExactly(in, count, null);
    }
}
