package com.carplay.siqirelay.kove;

import org.json.JSONObject;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * Erya JPEG 420 wire protocol used by official Kove instrument firmware
 * (video TCP 11111, control TCP 11113, ported from CarWithin EryaProtocol.swift).
 */
public final class KoveEryaProtocol {
    public static final int DEFAULT_VIDEO_PORT = 11111;
    public static final int DEFAULT_CONTROL_PORT = 11113;
    public static final int MAX_PAYLOAD = 2 * 1024 * 1024;

    public static final class Parameters {
        public final int width;
        public final int height;
        public final int encoding;

        public Parameters(int width, int height, int encoding) {
            this.width = width;
            this.height = height;
            this.encoding = encoding;
        }
    }

    public static final class Reply {
        public final Parameters parameters;
        public final JSONObject event;

        public Reply(Parameters parameters, JSONObject event) {
            this.parameters = parameters;
            this.event = event;
        }
    }

    private KoveEryaProtocol() {}

    public static byte[] packet(int function, byte[] payload) {
        byte[] body = payload != null ? payload : new byte[0];
        byte[] out = new byte[12 + body.length];
        out[0] = (byte) 0xAA;
        out[1] = (byte) 0xBB;
        out[2] = (byte) 0xCC;
        out[3] = (byte) (function & 0xFF);
        writeLE(body.length, out, 8);
        if (body.length > 0) {
            System.arraycopy(body, 0, out, 12, body.length);
        }
        return out;
    }

    public static byte[] start(int width, int height) {
        int s = Math.min(width, height);
        int l = Math.max(width, height);
        byte[] payload = new byte[]{
                (byte) (s & 0xFF), (byte) ((s >> 8) & 0xFF),
                (byte) (l & 0xFF), (byte) ((l >> 8) & 0xFF)
        };
        return packet(4, payload);
    }

    public static byte[] jpeg(byte[] jpeg, long milliseconds) throws IOException {
        if (jpeg == null || jpeg.length == 0 || jpeg.length > MAX_PAYLOAD - 4) {
            throw new IOException("Erya JPEG 长度异常");
        }
        byte[] body = new byte[4 + jpeg.length];
        writeLE(milliseconds, body, 0);
        System.arraycopy(jpeg, 0, body, 4, jpeg.length);
        return packet(7, body);
    }

    public static Reply readReply(InputStream in) throws IOException {
        byte[] prefix = readExactly(in, 2);
        if (prefix[0] == 0x4F && prefix[1] == 0x4B) { // "OK"
            byte[] b = readExactly(in, 11);
            int w = (u16LE(b, 4) + 1) & ~1;
            int h = (u16LE(b, 6) + 1) & ~1;
            int enc = u16LE(b, 9);
            if (w < 16 || w > 2560 || h < 16 || h > 2560 || (long) w * h > 4_194_304L) {
                throw new IOException("Erya 仪表尺寸异常");
            }
            return new Reply(new Parameters(w, h, enc), null);
        }
        if ((prefix[0] & 0xFF) != 0xAA || (prefix[1] & 0xFF) != 0xBB) {
            throw new IOException("Erya 响应帧头不匹配");
        }
        byte[] hdr = readExactly(in, 10);
        if ((hdr[0] & 0xFF) != 0xCC || (hdr[1] & 0xFF) != 0x0F) {
            throw new IOException("Erya 响应功能不匹配");
        }
        long len = u32LE(hdr, 6);
        if (len <= 0 || len > 4096) {
            throw new IOException("Erya 响应长度异常");
        }
        byte[] jsonBytes = readExactly(in, (int) len);
        try {
            return new Reply(null, new JSONObject(new String(jsonBytes, StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IOException("Erya 响应 JSON 异常", e);
        }
    }

    public static String readControlJson(InputStream in) throws IOException {
        byte[] prefix = readExactly(in, 2);
        if (prefix[0] != 0x45 || prefix[1] != 0x59) { // "EY"
            throw new IOException("Erya 控制帧头不匹配");
        }
        byte[] hdr = readExactly(in, 8);
        long jsonLen = u32BE(hdr, 0);
        long extraLen = u32BE(hdr, 4);
        if (jsonLen <= 0 || jsonLen > 65536 || extraLen > MAX_PAYLOAD) {
            throw new IOException("Erya 控制长度异常");
        }
        byte[] body = readExactly(in, (int) jsonLen);
        if (extraLen > 0) {
            skipExactly(in, (int) extraLen);
        }
        return new String(body, StandardCharsets.UTF_8);
    }

    public static JSONObject readControl(InputStream in) throws IOException {
        String raw = readControlJson(in);
        try {
            return new JSONObject(raw);
        } catch (Exception e) {
            throw new IOException("Erya 控制 JSON 异常", e);
        }
    }

    private static void writeLE(long v, byte[] dst, int off) {
        dst[off] = (byte) (v & 0xFF);
        dst[off + 1] = (byte) ((v >> 8) & 0xFF);
        dst[off + 2] = (byte) ((v >> 16) & 0xFF);
        dst[off + 3] = (byte) ((v >> 24) & 0xFF);
    }

    private static int u16LE(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8);
    }

    private static long u32LE(byte[] b, int off) {
        return (b[off] & 0xFFL)
                | ((b[off + 1] & 0xFFL) << 8)
                | ((b[off + 2] & 0xFFL) << 16)
                | ((b[off + 3] & 0xFFL) << 24);
    }

    private static long u32BE(byte[] b, int off) {
        return ((b[off] & 0xFFL) << 24)
                | ((b[off + 1] & 0xFFL) << 16)
                | ((b[off + 2] & 0xFFL) << 8)
                | (b[off + 3] & 0xFFL);
    }

    private static byte[] readExactly(InputStream in, int count) throws IOException {
        byte[] buf = new byte[count];
        int off = 0;
        while (off < count) {
            int n = in.read(buf, off, count - off);
            if (n < 0) throw new EOFException("Erya EOF");
            off += n;
        }
        return buf;
    }

    private static void skipExactly(InputStream in, int count) throws IOException {
        byte[] scratch = new byte[Math.min(4096, count)];
        int rem = count;
        while (rem > 0) {
            int n = in.read(scratch, 0, Math.min(scratch.length, rem));
            if (n < 0) throw new EOFException("Erya EOF");
            rem -= n;
        }
    }
}
