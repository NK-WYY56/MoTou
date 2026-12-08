package com.carplay.siqirelay.kove;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.UUID;

/**
 * EasyConn / CarbitLink EC-BTP BLE provisioning protocol codec (pure Java, unit-testable).
 * Protocol framing adapted from MOTO-HUB EcBtpProtocol / EcBtpNetProtocol:
 *   [0x24] [CMD] [LEN = payload.length + 4] [payload...] [XOR] [0x0A]
 * where XOR is the byte-wise XOR of 0x24, CMD, LEN, and all payload bytes.
 *
 * Used to wake EasyConn / CarbitLink motorcycle clusters after power-cycle over BLE
 * (0x30 CLIENT_INFO -> 0x50 REQUEST_BUILD_NET -> dash opens AP/P2P & returns SSID/PWD or 0x53 IP)
 * so riders never need to open the official EasyConn app first.
 */
public final class KoveEcBtpProtocol {
    public static final byte HEADER_BYTE = 0x24; // '$'
    public static final byte FOOTER_BYTE = 0x0A; // '\n'

    // Advertised / GATT UUIDs for EasyConn EC-BTP clusters
    public static final UUID ADV_UUID_6967 = UUID.fromString("00006967-0000-1000-8000-00805f9b34fb");
    public static final UUID ADV_UUID_B360_SHORT = UUID.fromString("0000b360-0000-1000-8000-00805f9b34fb");
    public static final UUID SERVICE_UUID_B360 = UUID.fromString("0000b360-d6d8-c7ec-bdf0-eab1bfc6bcbc");
    public static final UUID SERVICE_UUID_B363 = UUID.fromString("0000b363-d6d8-c7ec-bdf0-eab1bfc6bcbc");
    public static final UUID SERVICE_UUID_B364_SCRAMBLED = UUID.fromString("0000b364-d6d8-c7ec-bdf0-eab1bfc6bcbc");

    public static final int CMD_CLOCK_EPOCH = 0x01;
    public static final int CMD_CLIENT_INFO = 0x30;
    public static final int CMD_REQUEST_BUILD_NET = 0x50;
    public static final int CMD_NOTIFY_AP_INFO = 0x52;
    public static final int CMD_NOTIFY_CAR_NET_INFO = 0x53;
    public static final int CMD_CLOCK_STRING = 0x55;
    public static final int CMD_SUPPORT_FUNCTION = 0x58;

    public static final int STATUS_AUTH_PENDING = -1;
    public static final int STATUS_ALREADY_BUILT = 0;
    public static final int STATUS_PHONE_JOINS_DASH = 1;
    public static final int STATUS_USE_PHONE_AP = 2;

    /** carNetDeviceInfo.mode == 8 indicates Wi-Fi Direct (P2P) Group Owner. */
    public static final int MODE_WIFI_DIRECT = 8;

    private KoveEcBtpProtocol() {}

    public static final class Frame {
        public final int command;
        public final byte[] payload;

        public Frame(int command, byte[] payload) {
            this.command = command & 0xFF;
            this.payload = payload != null ? payload : new byte[0];
        }

        public String payloadUtf8() {
            int end = payload.length;
            while (end > 0 && payload[end - 1] == 0) end--;
            return end > 0 ? new String(payload, 0, end, StandardCharsets.UTF_8) : "";
        }
    }

    public static final class BuildNetReply {
        public final int status;
        public final String dashSsid;
        public final String dashPassword;
        public final String dashMac;
        public final String dashAuth;
        public final String dashName;
        public final int dashMode;
        public final int phoneApFrequency;

        public BuildNetReply(int status, String dashSsid, String dashPassword, String dashMac,
                             String dashAuth, String dashName, int dashMode, int phoneApFrequency) {
            this.status = status;
            this.dashSsid = dashSsid != null ? dashSsid : "";
            this.dashPassword = dashPassword != null ? dashPassword : "";
            this.dashMac = dashMac != null ? dashMac : "";
            this.dashAuth = dashAuth != null ? dashAuth : "";
            this.dashName = dashName != null ? dashName : "";
            this.dashMode = dashMode;
            this.phoneApFrequency = phoneApFrequency;
        }

        public boolean isWifiDirect() {
            return dashMode == MODE_WIFI_DIRECT
                    || dashSsid.startsWith("DIRECT-")
                    || dashSsid.startsWith("direct-");
        }
    }

    public static final class QrCredentials {
        public final String ssid;
        public final String password;
        public final boolean wifiDirect;
        public final String mac;

        public QrCredentials(String ssid, String password, boolean wifiDirect, String mac) {
            this.ssid = ssid != null ? ssid : "";
            this.password = password != null ? password : "";
            this.wifiDirect = wifiDirect;
            this.mac = mac != null ? mac : "";
        }
    }

    public static byte[] encodeFrame(int command, byte[] payload) {
        byte[] body = payload != null ? payload : new byte[0];
        int len = body.length + 4;
        if (len > 255) {
            throw new IllegalArgumentException("EC-BTP frame payload too large: " + body.length);
        }
        byte[] out = new byte[body.length + 5];
        out[0] = HEADER_BYTE;
        out[1] = (byte) (command & 0xFF);
        out[2] = (byte) (len & 0xFF);
        if (body.length > 0) {
            System.arraycopy(body, 0, out, 3, body.length);
        }
        int xor = (HEADER_BYTE & 0xFF) ^ (command & 0xFF) ^ (len & 0xFF);
        for (byte b : body) {
            xor ^= (b & 0xFF);
        }
        out[3 + body.length] = (byte) (xor & 0xFF);
        out[4 + body.length] = FOOTER_BYTE;
        return out;
    }

    public static byte[] encodeJsonFrame(int command, String json) {
        byte[] bytes = json == null ? new byte[0] : json.getBytes(StandardCharsets.UTF_8);
        return encodeFrame(command, bytes);
    }

    public static byte[] clientInfoFrame(String phoneId) {
        String id = (phoneId == null || phoneId.trim().isEmpty()) ? "MoTou" : phoneId.trim();
        try {
            JSONObject obj = new JSONObject();
            obj.put("phoneType", 0);
            obj.put("phoneID", id);
            return encodeJsonFrame(CMD_CLIENT_INFO, obj.toString());
        } catch (Exception e) {
            return encodeJsonFrame(CMD_CLIENT_INFO, "{\"phoneType\":0,\"phoneID\":\"MoTou\"}");
        }
    }

    public static byte[] requestBuildNetFrame() {
        return encodeFrame(CMD_REQUEST_BUILD_NET, new byte[0]);
    }

    public static byte[] notifyApInfoFrame(String ssid, String password, String ip, String mac) {
        try {
            JSONObject obj = new JSONObject();
            obj.put("ssid", ssid != null ? ssid : "");
            obj.put("pwd", password != null ? password : "");
            obj.put("auth", (password == null || password.isEmpty()) ? "NONE" : "WPA2");
            obj.put("mac", mac != null ? mac : "");
            if (ip != null && !ip.isEmpty()) {
                obj.put("ip", ip);
            }
            return encodeJsonFrame(CMD_NOTIFY_AP_INFO, obj.toString());
        } catch (Exception e) {
            return encodeFrame(CMD_NOTIFY_AP_INFO, new byte[0]);
        }
    }

    /** 0x01 clock reply: 8-byte little-endian local epoch millis (epochMs + tzOffsetMs). */
    public static byte[] clockEpochReply(long epochMs, int tzOffsetMs) {
        long localMs = epochMs + tzOffsetMs;
        byte[] payload = new byte[8];
        for (int i = 0; i < 8; i++) {
            payload[i] = (byte) ((localMs >>> (8 * i)) & 0xFF);
        }
        return encodeFrame(CMD_CLOCK_EPOCH, payload);
    }

    /** 0x55 clock reply: ASCII "dd.MM.yyyy HH:mm:ss:SSS". */
    public static byte[] clockStringReply(long epochMs, TimeZone tz) {
        SimpleDateFormat sdf = new SimpleDateFormat("dd.MM.yyyy HH:mm:ss:SSS", Locale.US);
        sdf.setTimeZone(tz != null ? tz : TimeZone.getDefault());
        return encodeJsonFrame(CMD_CLOCK_STRING, sdf.format(new Date(epochMs)));
    }

    public static BuildNetReply parseBuildNetReply(byte[] payload) {
        String text = new Frame(CMD_REQUEST_BUILD_NET, payload).payloadUtf8().trim();
        if (text.isEmpty()) return null;
        try {
            JSONObject obj = new JSONObject(text);
            int status = obj.optInt("status", STATUS_AUTH_PENDING);
            int freq = obj.optInt("phoneApFrequency", 0);
            JSONObject info = obj.optJSONObject("carNetDeviceInfo");
            String ssid = info != null ? info.optString("ssid", "") : obj.optString("ssid", "");
            String pwd = info != null ? info.optString("pwd", "") : obj.optString("pwd", "");
            String mac = info != null ? info.optString("mac", "") : obj.optString("mac", "");
            String auth = info != null ? info.optString("auth", "") : obj.optString("auth", "");
            String name = info != null ? info.optString("name", "") : obj.optString("name", "");
            int mode = info != null ? info.optInt("mode", 0) : obj.optInt("mode", 0);
            return new BuildNetReply(status, ssid, pwd, mac, auth, name, mode, freq);
        } catch (Exception ignored) {
            return null;
        }
    }

    /** Parses 0x53 NOTIFY_CAR_NET_INFO JSON `{"data":[{"name":"wlan0","ip":"192.168.x.x"}]}` for IPv4. */
    public static String parseDashIpFrom0x53(byte[] payload) {
        String text = new Frame(CMD_NOTIFY_CAR_NET_INFO, payload).payloadUtf8().trim();
        if (text.isEmpty()) return null;
        try {
            JSONObject obj = new JSONObject(text);
            String directIp = obj.optString("ip", "").trim();
            if (isValidIpv4(directIp)) return directIp;
            JSONArray data = obj.optJSONArray("data");
            if (data != null) {
                String fallback = null;
                for (int i = 0; i < data.length(); i++) {
                    JSONObject item = data.optJSONObject(i);
                    if (item == null) continue;
                    String ip = item.optString("ip", "").trim();
                    String name = item.optString("name", "").toLowerCase(Locale.US);
                    if (!isValidIpv4(ip) || ip.startsWith("127.")) continue;
                    if (name.contains("wlan") || name.contains("p2p") || name.contains("ap")) {
                        return ip;
                    }
                    if (fallback == null) fallback = ip;
                }
                return fallback;
            }
        } catch (Exception ignored) {}
        return null;
    }

    public static boolean isValidIpv4(String ip) {
        if (ip == null || ip.isEmpty()) return false;
        String[] parts = ip.split("\\.");
        if (parts.length != 4) return false;
        try {
            for (String p : parts) {
                if (p.isEmpty() || p.length() > 3) return false;
                int v = Integer.parseInt(p);
                if (v < 0 || v > 255) return false;
            }
            return true;
        } catch (NumberFormatException nfe) {
            return false;
        }
    }

    /**
     * Parses common EasyConn / CarbitLink QR payloads or pasted strings:
     *  - URL query with ssid/pwd/action (`?ssid=DIRECT-xxx&pwd=12345678&action=8`)
     *  - Standard Wi-Fi QR (`WIFI:T:WPA;S:ssid;P:pwd;;`)
     *  - Thinker/EasyConn compact (`Wifi=SSID#PWD`)
     */
    public static QrCredentials parseEasyConnQr(String raw) {
        if (raw == null) return null;
        String text = raw.trim();
        if (text.isEmpty()) return null;

        // 1. Standard WIFI:S:...;P:...;;
        if (text.toUpperCase(Locale.US).startsWith("WIFI:")) {
            String ssid = "";
            String pwd = "";
            for (String seg : text.substring(5).split(";")) {
                if (seg.startsWith("S:")) ssid = seg.substring(2);
                else if (seg.startsWith("P:")) pwd = seg.substring(2);
            }
            if (!ssid.isEmpty()) {
                return new QrCredentials(ssid, pwd, ssid.startsWith("DIRECT-"), "");
            }
        }

        // 2. Wifi=SSID#PWD
        int wifiIdx = text.indexOf("Wifi=");
        if (wifiIdx >= 0) {
            String rest = text.substring(wifiIdx + 5).trim();
            int sep = rest.indexOf('#');
            if (sep > 0) {
                String ssid = rest.substring(0, sep).trim();
                String pwd = rest.substring(sep + 1).trim();
                int end = pwd.indexOf('&');
                if (end >= 0) pwd = pwd.substring(0, end);
                if (!ssid.isEmpty()) {
                    return new QrCredentials(ssid, pwd, ssid.startsWith("DIRECT-"), "");
                }
            }
        }

        // 3. Query string parameters (?ssid=...&pwd=...&action=8&mac=...)
        String query = text.contains("?") ? text.substring(text.indexOf('?') + 1) : text;
        if (query.contains("ssid=") || query.contains("SSID=") || query.contains("w=")) {
            String ssid = "";
            String pwd = "";
            String mac = "";
            boolean p2p = false;
            for (String pair : query.split("&")) {
                int eq = pair.indexOf('=');
                if (eq <= 0) continue;
                String k = pair.substring(0, eq).trim().toLowerCase(Locale.US);
                String v = pair.substring(eq + 1).trim();
                try { v = URLDecoder.decode(v, "UTF-8"); } catch (Exception ignored) {}
                if ("ssid".equals(k) || "w".equals(k) || "name".equals(k)) ssid = v;
                else if ("pwd".equals(k) || "password".equals(k) || "p".equals(k)) pwd = v;
                else if ("mac".equals(k) || "bssid".equals(k)) mac = v;
                else if ("action".equals(k) || "mode".equals(k)) {
                    if ("8".equals(v)) p2p = true;
                }
            }
            if (!ssid.isEmpty()) {
                return new QrCredentials(ssid, pwd, p2p || ssid.startsWith("DIRECT-"), mac);
            }
        }
        return null;
    }

    /** Stateful stream assembler tolerant to 20-byte BLE notify chunking and leading noise. */
    public static final class FrameAssembler {
        private final ByteArrayOutputStream buf = new ByteArrayOutputStream();

        public synchronized void reset() {
            buf.reset();
        }

        public synchronized List<Frame> append(byte[] chunk) {
            List<Frame> frames = new ArrayList<>();
            if (chunk == null || chunk.length == 0) return frames;
            buf.write(chunk, 0, chunk.length);
            byte[] data = buf.toByteArray();
            int pos = 0;

            while (pos < data.length) {
                if (data[pos] != HEADER_BYTE) {
                    pos++;
                    continue;
                }
                if (data.length - pos < 5) {
                    break;
                }
                int cmd = data[pos + 1] & 0xFF;
                int lenField = data[pos + 2] & 0xFF;
                if (lenField < 4) {
                    pos++;
                    continue;
                }
                int totalLen = lenField + 1; // header(1) + cmd(1) + len(1) + payload(len-4) + xor(1) + footer(1)
                if (data.length - pos < totalLen) {
                    break;
                }
                int footerIdx = pos + totalLen - 1;
                if (data[footerIdx] != FOOTER_BYTE) {
                    pos++;
                    continue;
                }
                int payloadLen = lenField - 4;
                int xor = 0;
                for (int i = pos; i < pos + 3 + payloadLen; i++) {
                    xor ^= (data[i] & 0xFF);
                }
                int expectedXor = data[pos + 3 + payloadLen] & 0xFF;
                if (xor != expectedXor) {
                    pos++;
                    continue;
                }
                byte[] payload = new byte[payloadLen];
                if (payloadLen > 0) {
                    System.arraycopy(data, pos + 3, payload, 0, payloadLen);
                }
                frames.add(new Frame(cmd, payload));
                pos += totalLen;
            }

            buf.reset();
            if (pos < data.length) {
                int remaining = data.length - pos;
                if (remaining <= 1024) {
                    buf.write(data, pos, remaining);
                }
            }
            return frames;
        }
    }
}
