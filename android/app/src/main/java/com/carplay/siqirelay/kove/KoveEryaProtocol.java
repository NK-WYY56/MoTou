package com.carplay.siqirelay.kove;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Full Kove Erya wire protocol (verified against 2026 Kove 450RR 曼岛2 real-bike captures
 * and official Kove APK):
 *  - QR URL parser (Dash-AP / Wi-Fi Direct P2P / BLE 0xAAA0 bootstrap / Direct IP)
 *  - BLE 0xAAA0 GATT UUIDs
 *  - Control channel (TCP port2, default 11113): "EY" + u32BE jsonLen + u32BE extraLen + json + extra
 *  - Video channel (TCP or legacy UDP port1, default 11111):
 *      func 0x00 VIDEO_DATA (H.264 Annex-B with videoIndex + checksum16 + timestampMs)
 *      func 0x04 MIRROR_START (shortSide, longSide -> 13-byte OK reply)
 *      func 0x05 MIRROR_STOP
 *      func 0x06 WIDTH_HEIGHT (2-second heartbeat)
 *      func 0x07 JPEG (JPEG 420 / 422 single frame)
 *      func 0x0F ACK / JSON event (ver / ack / timestamp lag detection)
 */
public final class KoveEryaProtocol {
    public static final int DEFAULT_VIDEO_PORT = 11111;
    public static final int DEFAULT_CONTROL_PORT = 11113;
    public static final int MAX_PAYLOAD = 2 * 1024 * 1024;
    public static final int MAX_LONG_SIDE = 2560;

    // Video channel function codes (header byte [3])
    public static final int FUNC_VIDEO_DATA = 0x00;
    public static final int FUNC_MIRROR_START = 0x04;
    public static final int FUNC_MIRROR_STOP = 0x05;
    public static final int FUNC_WIDTH_HEIGHT = 0x06;
    public static final int FUNC_JPEG = 0x07;
    public static final int FUNC_ACK = 0x0F;

    // BLE 0xAAA0 GATT service & characteristics (2026 450RR 曼岛2 & Kove Erya BLE bootstrap)
    public static final UUID BLE_SERVICE_AAA0 = UUID.fromString("0000aaa0-0000-1000-8000-00805f9b34fb");
    public static final UUID BLE_CHAR_IP_AAA1 = UUID.fromString("0000aaa1-0000-1000-8000-00805f9b34fb");
    public static final UUID BLE_CHAR_SSID_AAA2 = UUID.fromString("0000aaa2-0000-1000-8000-00805f9b34fb");
    public static final UUID BLE_CHAR_PWD_AAA3 = UUID.fromString("0000aaa3-0000-1000-8000-00805f9b34fb");
    public static final UUID BLE_CHAR_OK_AAA4 = UUID.fromString("0000aaa4-0000-1000-8000-00805f9b34fb");
    public static final UUID BLE_CHAR_MAC_AAA5 = UUID.fromString("0000aaa5-0000-1000-8000-00805f9b34fb");
    public static final UUID BLE_CHAR_TCP_CTRL_AAA9 = UUID.fromString("0000aaa9-0000-1000-8000-00805f9b34fb");
    public static final UUID BLE_CHAR_TCP_MIRROR_AAAA = UUID.fromString("0000aaaa-0000-1000-8000-00805f9b34fb");

    public enum NetworkMode {
        DASH_AP,
        WIFI_DIRECT_P2P,
        BLE_BOOTSTRAP,
        DIRECT_IP
    }

    public static final class QrConfig {
        public final String rawUrl;
        public final String name;
        public final String device;
        public final String ssid;
        public final String pwd;
        public final String ip;
        public final String mac;
        public final int videoPort;
        public final int controlPort;
        public final int width;
        public final int height;
        public final NetworkMode mode;

        public QrConfig(
                String rawUrl,
                String name,
                String device,
                String ssid,
                String pwd,
                String ip,
                String mac,
                int videoPort,
                int controlPort,
                int width,
                int height,
                NetworkMode mode
        ) {
            this.rawUrl = rawUrl != null ? rawUrl : "";
            this.name = name != null ? name : "";
            this.device = device != null ? device : "";
            this.ssid = ssid != null ? ssid : "";
            this.pwd = pwd != null ? pwd : "";
            this.ip = ip != null ? ip : "";
            this.mac = mac != null ? mac : "";
            this.videoPort = videoPort > 0 ? videoPort : DEFAULT_VIDEO_PORT;
            this.controlPort = controlPort > 0 ? controlPort : DEFAULT_CONTROL_PORT;
            this.width = width;
            this.height = height;
            this.mode = mode;
        }

        public String summary() {
            switch (mode) {
                case BLE_BOOTSTRAP:
                    return "BLE 引导模式 · 设备 " + device + " (" + videoPort + "/" + controlPort + ")";
                case DASH_AP:
                    return "仪表热点模式 · " + ssid + " -> " + ip + ":" + videoPort;
                case WIFI_DIRECT_P2P:
                    return "Wi-Fi Direct 直连 · " + name + " (" + videoPort + "/" + controlPort + ")";
                case DIRECT_IP:
                default:
                    return "直连模式 · " + ip + ":" + videoPort + "/" + controlPort;
            }
        }
    }

    public static final class Parameters {
        public final int portraitWidth;
        public final int portraitHeight;
        public final int width;      // landscapeWidth (active default width)
        public final int height;     // landscapeHeight (active default height)
        public final int frameRate;
        public final int bitRate;    // 420 / 422 -> JPEG; else H.264 kbps (e.g. 2000 -> 2 Mbps)
        public final int encoding;   // alias for bitRate (kept for backwards compatibility)

        public Parameters(int portraitWidth, int portraitHeight, int landscapeWidth, int landscapeHeight,
                          int frameRate, int bitRate) {
            this.portraitWidth = portraitWidth;
            this.portraitHeight = portraitHeight;
            this.width = landscapeWidth;
            this.height = landscapeHeight;
            this.frameRate = frameRate > 0 ? frameRate : 30;
            this.bitRate = bitRate;
            this.encoding = bitRate;
        }

        public boolean isJpegMode() {
            return bitRate == 420 || bitRate == 422;
        }

        public boolean isH264Mode() {
            return !isJpegMode();
        }

        public int effectiveFps() {
            if (isJpegMode()) {
                return Math.max(5, Math.min(15, frameRate > 0 ? frameRate : 15));
            }
            return Math.max(15, Math.min(60, frameRate > 0 ? frameRate : 30));
        }

        public int h264BitrateBps() {
            int kbps = bitRate >= 300 ? bitRate : 2000;
            return Math.max(500_000, Math.min(8_000_000, kbps * 1000));
        }

        /** Spec: CBR normally; 1280x640 uses VBR. */
        public boolean preferVbr() {
            return width == 1280 && height == 640;
        }
    }

    public static final class Reply {
        public final Parameters parameters;
        public final JSONObject event;
        public final String eventJson;

        public Reply(Parameters parameters, JSONObject event) {
            this(parameters, event, event != null ? event.toString() : null);
        }

        public Reply(Parameters parameters, JSONObject event, String eventJson) {
            this.parameters = parameters;
            this.event = event;
            this.eventJson = eventJson;
        }
    }

    private KoveEryaProtocol() {}

    /**
     * Parses a Kove Erya QR URL or query string such as:
     * https://kovelink.kovemoto.com/kove?productid=...&device=KY_88B910_BLE&mac=...&IP=192.168.1.1&port1=11111&port2=11113&w=800&h=480
     */
    public static QrConfig parseQrUrl(String raw) {
        if (raw == null) return null;
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) return null;

        int qIdx = trimmed.indexOf('?');
        String query = qIdx >= 0 ? trimmed.substring(qIdx + 1) : trimmed;
        if (!query.contains("=")) return null;

        String name = "";
        String device = "";
        String ssid = "";
        String pwd = "";
        String ip = "";
        String mac = "";
        int port1 = DEFAULT_VIDEO_PORT;
        int port2 = DEFAULT_CONTROL_PORT;
        int w = 0;
        int h = 0;

        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq <= 0) continue;
            String k = pair.substring(0, eq).trim().toLowerCase(Locale.US);
            String v = pair.substring(eq + 1).trim();
            try {
                v = URLDecoder.decode(v, "UTF-8");
            } catch (Exception ignored) {}
            switch (k) {
                case "name":
                    name = v;
                    break;
                case "device":
                    device = v;
                    break;
                case "ssid":
                    ssid = v;
                    break;
                case "pwd":
                case "password":
                    pwd = v;
                    break;
                case "ip":
                    ip = v;
                    break;
                case "mac":
                    mac = v;
                    break;
                case "port1":
                    port1 = parsePort(v, DEFAULT_VIDEO_PORT);
                    break;
                case "port2":
                    port2 = parsePort(v, DEFAULT_CONTROL_PORT);
                    break;
                case "w":
                case "width":
                    w = parsePositiveInt(v, 0);
                    break;
                case "h":
                case "height":
                    h = parsePositiveInt(v, 0);
                    break;
                default:
                    break;
            }
        }

        if (name.isEmpty() && device.isEmpty() && ssid.isEmpty() && ip.isEmpty()) {
            return null;
        }

        NetworkMode mode;
        if ("AP".equalsIgnoreCase(name)) {
            mode = NetworkMode.DASH_AP;
        } else if (!name.isEmpty()) {
            mode = NetworkMode.WIFI_DIRECT_P2P;
        } else if (!device.isEmpty()) {
            mode = NetworkMode.BLE_BOOTSTRAP;
        } else if (!ssid.isEmpty()) {
            mode = NetworkMode.DASH_AP;
        } else {
            mode = NetworkMode.DIRECT_IP;
        }
        return new QrConfig(trimmed, name, device, ssid, pwd, ip, mac, port1, port2, w, h, mode);
    }

    private static int parsePort(String s, int def) {
        int v = parsePositiveInt(s, def);
        return (v >= 1 && v <= 65535) ? v : def;
    }

    private static int parsePositiveInt(String s, int def) {
        try {
            int v = Integer.parseInt(s.trim());
            return v > 0 ? v : def;
        } catch (Exception ignored) {
            return def;
        }
    }

    public static byte[] packet(int function, byte[] payload) {
        return packet(function, 0, 0, payload);
    }

    public static byte[] packet(int function, int field45, int field67, byte[] payload) {
        byte[] body = payload != null ? payload : new byte[0];
        byte[] out = new byte[12 + body.length];
        out[0] = (byte) 0xAA;
        out[1] = (byte) 0xBB;
        out[2] = (byte) 0xCC;
        out[3] = (byte) (function & 0xFF);
        writeLE16(field45, out, 4);
        writeLE16(field67, out, 6);
        writeLE32(body.length, out, 8);
        if (body.length > 0) {
            System.arraycopy(body, 0, out, 12, body.length);
        }
        return out;
    }

    /**
     * func=0x04 MIRROR_START (16 bytes):
     * AA BB CC 04 00 00 00 00 04 00 00 00 <u16 LE shortSide> <u16 LE longSide>
     * longSide capped at 2560, shortSide even-aligned.
     */
    public static byte[] start(int width, int height) {
        int rawShort = Math.min(width, height);
        int rawLong = Math.max(width, height);
        int shortSide = Math.max(16, rawShort & ~1);
        int longSide = Math.max(shortSide, Math.min(MAX_LONG_SIDE, rawLong & ~1));
        byte[] payload = new byte[4];
        writeLE16(shortSide, payload, 0);
        writeLE16(longSide, payload, 2);
        return packet(FUNC_MIRROR_START, payload);
    }

    /** func=0x05 MIRROR_STOP (12 bytes, empty payload). */
    public static byte[] stop() {
        return packet(FUNC_MIRROR_STOP, new byte[0]);
    }

    /**
     * func=0x06 WIDTH_HEIGHT / 2-second heartbeat (16 bytes):
     * landscape sends (long, short); portrait sends (short, long).
     */
    public static byte[] heartbeat(int width, int height) {
        int first = Math.max(16, width & ~1);
        int second = Math.max(16, height & ~1);
        byte[] payload = new byte[4];
        writeLE16(first, payload, 0);
        writeLE16(second, payload, 2);
        return packet(FUNC_WIDTH_HEIGHT, payload);
    }

    /**
     * Exact 16-bit checksum verified 211/211 frames on 2026 Kove 450RR 曼岛2:
     * calculated over raw Annex-B NALU bytes ONLY (excluding the 4-byte timestamp).
     */
    public static int calculateChecksum16Fast(byte[] nalu) {
        if (nalu == null || nalu.length == 0) return 0;
        long sum = 0L;
        int i = 0;
        int n = nalu.length;
        while (i + 3 < n) {
            long word = (nalu[i] & 0xFFL)
                    | ((nalu[i + 1] & 0xFFL) << 8)
                    | ((nalu[i + 2] & 0xFFL) << 16)
                    | ((nalu[i + 3] & 0xFFL) << 24);
            sum += word;
            i += 4;
        }
        while (i < n) {
            sum += (nalu[i] & 0xFFL);
            i++;
        }
        return (int) (((sum & 0xFFFFL) + (sum >>> 16)) & 0xFFFFL);
    }

    /**
     * func=0x00 H.264 NALU packet:
     * AA BB CC 00 <u16LE videoIndex> <u16LE checksum16(nalu)> <u32LE (4+nalu.length)> <u32LE timestampMs> <nalu>
     */
    public static byte[] h264Nalu(byte[] annexBNalu, int videoIndex, long timestampMs) throws IOException {
        if (annexBNalu == null || annexBNalu.length <= 4 || annexBNalu.length > MAX_PAYLOAD - 4) {
            throw new IOException("Erya H.264 NALU 长度异常");
        }
        int checksum = calculateChecksum16Fast(annexBNalu);
        byte[] out = new byte[16 + annexBNalu.length];
        out[0] = (byte) 0xAA;
        out[1] = (byte) 0xBB;
        out[2] = (byte) 0xCC;
        out[3] = (byte) FUNC_VIDEO_DATA;
        writeLE16(videoIndex & 0xFFFF, out, 4);
        writeLE16(checksum, out, 6);
        writeLE32(4L + annexBNalu.length, out, 8);
        writeLE32(timestampMs, out, 12);
        System.arraycopy(annexBNalu, 0, out, 16, annexBNalu.length);
        return out;
    }

    /**
     * Splits an Annex-B H.264 buffer into individual NALUs, each guaranteed to start with 4-byte `00 00 00 01`.
     * Keeps SPS (7), PPS (8), IDR (5), and slice NALUs separate so every NALU gets its own index & checksum16.
     */
    public static List<byte[]> splitAnnexBNalus(byte[] data) {
        List<byte[]> result = new ArrayList<>();
        if (data == null || data.length < 4) return result;
        int n = data.length;
        int i = 0;
        int naluBodyStart = -1;
        while (i < n) {
            int scLen = 0;
            if (i + 3 < n && data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 0 && data[i + 3] == 1) {
                scLen = 4;
            } else if (i + 2 < n && data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1) {
                scLen = 3;
            }
            if (scLen > 0) {
                if (naluBodyStart >= 0 && i > naluBodyStart) {
                    result.add(wrap4ByteStartCode(data, naluBodyStart, i - naluBodyStart));
                }
                i += scLen;
                naluBodyStart = i;
            } else {
                i++;
            }
        }
        if (naluBodyStart >= 0 && n > naluBodyStart) {
            result.add(wrap4ByteStartCode(data, naluBodyStart, n - naluBodyStart));
        }
        return result;
    }

    public static int naluType(byte[] annexBNalu) {
        if (annexBNalu == null || annexBNalu.length < 5) return -1;
        if (annexBNalu[0] == 0 && annexBNalu[1] == 0 && annexBNalu[2] == 0 && annexBNalu[3] == 1) {
            return annexBNalu[4] & 0x1F;
        }
        if (annexBNalu[0] == 0 && annexBNalu[1] == 0 && annexBNalu[2] == 1) {
            return annexBNalu[3] & 0x1F;
        }
        return -1;
    }

    private static byte[] wrap4ByteStartCode(byte[] src, int off, int len) {
        byte[] out = new byte[4 + len];
        out[0] = 0x00;
        out[1] = 0x00;
        out[2] = 0x00;
        out[3] = 0x01;
        System.arraycopy(src, off, out, 4, len);
        return out;
    }

    /** func=0x07 JPEG single frame packet. */
    public static byte[] jpeg(byte[] jpeg, long milliseconds) throws IOException {
        if (jpeg == null || jpeg.length == 0 || jpeg.length > MAX_PAYLOAD - 4) {
            throw new IOException("Erya JPEG 长度异常");
        }
        byte[] body = new byte[4 + jpeg.length];
        writeLE32(milliseconds, body, 0);
        System.arraycopy(jpeg, 0, body, 4, jpeg.length);
        return packet(FUNC_JPEG, body);
    }

    /** Parses a 13-byte OK reply (`"OK"` + 11 bytes) directly from a byte array or stream. */
    public static Parameters parseOkReplyBody(byte[] b11) throws IOException {
        if (b11 == null || b11.length < 11) {
            throw new IOException("Erya OK 响应长度不足");
        }
        int pW = (u16LE(b11, 0) + 1) & ~1;
        int pH = (u16LE(b11, 2) + 1) & ~1;
        int lW = (u16LE(b11, 4) + 1) & ~1;
        int lH = (u16LE(b11, 6) + 1) & ~1;
        int fps = b11[8] & 0xFF;
        int bitRate = u16LE(b11, 9);
        if (lW < 16 || lW > 2560 || lH < 16 || lH > 2560 || (long) lW * lH > 4_194_304L) {
            throw new IOException("Erya 仪表尺寸异常: " + lW + "x" + lH);
        }
        return new Parameters(pW, pH, lW, lH, fps > 0 ? fps : 30, bitRate);
    }

    /** Parses either 13-byte OK or AA BB CC 0F JSON event from a TCP InputStream. */
    public static Reply readReply(InputStream in) throws IOException {
        byte[] prefix = readExactly(in, 2);
        if (prefix[0] == 0x4F && prefix[1] == 0x4B) { // "OK"
            byte[] b = readExactly(in, 11);
            return new Reply(parseOkReplyBody(b), null);
        }
        if ((prefix[0] & 0xFF) != 0xAA || (prefix[1] & 0xFF) != 0xBB) {
            throw new IOException("Erya 响应帧头不匹配");
        }
        byte[] hdr = readExactly(in, 10);
        if ((hdr[0] & 0xFF) != 0xCC || (hdr[1] & 0xFF) != FUNC_ACK) {
            throw new IOException("Erya 响应功能不匹配");
        }
        long len = u32LE(hdr, 6);
        if (len <= 0 || len > 4096) {
            throw new IOException("Erya 响应长度异常");
        }
        byte[] jsonBytes = readExactly(in, (int) len);
        String jsonStr = new String(jsonBytes, StandardCharsets.UTF_8);
        JSONObject obj = null;
        try {
            obj = new JSONObject(jsonStr);
        } catch (Throwable ignored) {}
        if (!jsonStr.trim().startsWith("{")) {
            throw new IOException("Erya 响应 JSON 异常");
        }
        return new Reply(null, obj, jsonStr);
    }

    /** Parses a single UDP datagram containing either 13-byte OK or AA BB CC 0F JSON event. */
    public static Reply parseDatagramReply(byte[] buf, int length) throws IOException {
        if (buf == null || length < 12) {
            throw new IOException("Erya UDP 响应过短");
        }
        if (buf[0] == 0x4F && buf[1] == 0x4B && length >= 13) {
            return new Reply(parseOkReplyBody(Arrays.copyOfRange(buf, 2, 13)), null, null);
        }
        if ((buf[0] & 0xFF) == 0xAA && (buf[1] & 0xFF) == 0xBB
                && (buf[2] & 0xFF) == 0xCC && (buf[3] & 0xFF) == FUNC_ACK) {
            long len = u32LE(buf, 8);
            if (len > 0 && len <= 4096 && 12 + len <= length) {
                String s = new String(buf, 12, (int) len, StandardCharsets.UTF_8);
                if (!s.trim().startsWith("{")) {
                    throw new IOException("Erya UDP JSON 异常");
                }
                JSONObject obj = null;
                try { obj = new JSONObject(s); } catch (Throwable ignored) {}
                return new Reply(null, obj, s);
            }
        }
        throw new IOException("Erya UDP 未知响应包");
    }

    public static boolean hasJsonKey(String json, String key) {
        if (json == null || key == null) return false;
        return json.contains("\"" + key + "\"");
    }

    public static String extractJsonValue(String json, String key) {
        if (json == null || key == null) return "";
        String needle = "\"" + key + "\"";
        int idx = json.indexOf(needle);
        if (idx < 0) return "";
        int colon = json.indexOf(':', idx + needle.length());
        if (colon < 0) return "";
        int i = colon + 1;
        int n = json.length();
        while (i < n && Character.isWhitespace(json.charAt(i))) i++;
        if (i >= n) return "";
        if (json.charAt(i) == '"') {
            int start = i + 1;
            int end = json.indexOf('"', start);
            return end >= start ? json.substring(start, end) : "";
        }
        int start = i;
        while (i < n) {
            char c = json.charAt(i);
            if (c == ',' || c == '}' || c == ']' || Character.isWhitespace(c)) break;
            i++;
        }
        return json.substring(start, i);
    }

    public static long extractJsonLong(String json, String key, long fallback) {
        String val = extractJsonValue(json, key);
        if (val.isEmpty()) return fallback;
        try {
            return Long.parseLong(val);
        } catch (Exception ignored) {
            try {
                return (long) Double.parseDouble(val);
            } catch (Exception ignored2) {
                return fallback;
            }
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

    /** Encodes a control channel frame ("EY" + u32BE jsonLen + u32BE extraLen + json + extra) for tests/tools. */
    public static byte[] encodeControlFrame(String json, byte[] extra) {
        byte[] jb = json != null ? json.getBytes(StandardCharsets.UTF_8) : new byte[0];
        byte[] eb = extra != null ? extra : new byte[0];
        ByteArrayOutputStream baos = new ByteArrayOutputStream(10 + jb.length + eb.length);
        baos.write(0x45);
        baos.write(0x59);
        byte[] lens = new byte[8];
        writeBE32(jb.length, lens, 0);
        writeBE32(eb.length, lens, 4);
        baos.write(lens, 0, 8);
        baos.write(jb, 0, jb.length);
        if (eb.length > 0) baos.write(eb, 0, eb.length);
        return baos.toByteArray();
    }

    private static void writeLE16(int v, byte[] dst, int off) {
        dst[off] = (byte) (v & 0xFF);
        dst[off + 1] = (byte) ((v >> 8) & 0xFF);
    }

    private static void writeLE32(long v, byte[] dst, int off) {
        dst[off] = (byte) (v & 0xFF);
        dst[off + 1] = (byte) ((v >> 8) & 0xFF);
        dst[off + 2] = (byte) ((v >> 16) & 0xFF);
        dst[off + 3] = (byte) ((v >> 24) & 0xFF);
    }

    private static void writeBE32(long v, byte[] dst, int off) {
        dst[off] = (byte) ((v >> 24) & 0xFF);
        dst[off + 1] = (byte) ((v >> 16) & 0xFF);
        dst[off + 2] = (byte) ((v >> 8) & 0xFF);
        dst[off + 3] = (byte) (v & 0xFF);
    }

    public static int u16LE(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8);
    }

    public static long u32LE(byte[] b, int off) {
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
