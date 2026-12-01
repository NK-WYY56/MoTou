package com.carplay.siqirelay.kove;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.UUID;

import javax.crypto.Cipher;

/**
 * EasyConn / CarbitLink (PXC) wire protocol for Kove 450RR 亿联仪表
 * (ports 10920 video, 10921 media, 10922 control, 10930 probe).
 */
public final class KoveEasyConnProtocol {
    public static final int PORT_VIDEO = 10920;
    public static final int PORT_MEDIA = 10921;
    public static final int PORT_CONTROL = 10922;
    public static final int PORT_PROBE = 10930;

    public static final int CMD_CHANNEL_CONTROL = 0x10000;
    public static final int CMD_CHANNEL_DATA = 0x20000;
    public static final int CMD_CLIENT_INFO = 0x10010;
    public static final int CMD_TIME_QUERY = 0x10450;
    public static final int CMD_QUERY_SPEED = 0x10690;
    public static final int CMD_RUNNING_LOG = 0x10780;
    public static final int CMD_CHECK_SN = 0x103e0;
    public static final int CMD_CHECK_SN_RESULT = 0x201c0;
    public static final int CMD_DISPLAY_PORTRAIT = 0x20020;
    public static final int CMD_DISPLAY_LANDSCAPE = 0x20030;
    public static final int CMD_DISPLAY_SYNC = 0x20050;
    public static final int CMD_APP_STATE = 0x204c0;
    public static final int CMD_MIRROR_CONTROL = 0x20590;
    public static final int CMD_MASK_VISIBLE = 0x205a0;
    public static final int CMD_HEARTBEAT = 0x70000000;
    public static final int CMD_PROBE = 0x70000010;
    public static final int CMD_PROBE_ACK = 0x70000011;
    public static final int CMD_UNSUPPORTED = 0x80000010;

    public static final int AUX_CONFIG_CAPTURE = 16;
    public static final int AUX_SCREEN_EVENT = 32;
    public static final int AUX_GET_VERSION = 48;
    public static final int AUX_MEDIA_HEARTBEAT = 64;
    public static final int AUX_CONFIG_EXTEND = 96;
    public static final int AUX_DATA_START = 112;
    public static final int AUX_DATA_NEXT = 114;
    public static final int AUX_UNSUPPORTED = 0x7F02;

    public static final int MAX_CONTROL_SIZE = 65_536;
    public static final int MAX_AUX_PAYLOAD = 8_192;
    public static final int MAX_H264_PAYLOAD = 8 * 1024 * 1024;

    public static final class ControlFrame {
        public final int command;
        public final int identifier;
        public final byte[] payload;

        public ControlFrame(int command, int identifier, byte[] payload) {
            this.command = command;
            this.identifier = identifier;
            this.payload = payload;
        }
    }

    public static final class AuxFrame {
        public final int command;
        public final int token;
        public final byte[] payload;

        public AuxFrame(int command, int token, byte[] payload) {
            this.command = command;
            this.token = token;
            this.payload = payload;
        }
    }

    public static final class CaptureConfig {
        public final int width;
        public final int height;
        public final int fps;
        public final long encoder;
        public final int extensionFlag;

        public CaptureConfig(int width, int height, int fps, long encoder, int extensionFlag) {
            this.width = width;
            this.height = height;
            this.fps = fps;
            this.encoder = encoder;
            this.extensionFlag = extensionFlag;
        }
    }

    public static final class EasyConnIdentity {
        private static final String PREF_NAME = "motou_easyconn_identity";
        private static final String KEY_PHONE_ID = "phone_id";
        private static final String KEY_PUB_B64 = "rsa_pub_x509";
        private static final String KEY_PRIV_B64 = "rsa_priv_pkcs8";

        public final String phoneId;
        public final PublicKey publicKey;
        public final PrivateKey privateKey;

        private EasyConnIdentity(String phoneId, PublicKey publicKey, PrivateKey privateKey) {
            this.phoneId = phoneId;
            this.publicKey = publicKey;
            this.privateKey = privateKey;
        }

        public static synchronized EasyConnIdentity loadOrCreate(Context ctx) throws Exception {
            if (ctx != null) {
                SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
                String id = sp.getString(KEY_PHONE_ID, null);
                String pubB64 = sp.getString(KEY_PUB_B64, null);
                String privB64 = sp.getString(KEY_PRIV_B64, null);
                if (id != null && pubB64 != null && privB64 != null) {
                    try {
                        KeyFactory kf = KeyFactory.getInstance("RSA");
                        PublicKey pub = kf.generatePublic(new X509EncodedKeySpec(Base64.decode(pubB64, Base64.NO_WRAP)));
                        PrivateKey priv = kf.generatePrivate(new PKCS8EncodedKeySpec(Base64.decode(privB64, Base64.NO_WRAP)));
                        return new EasyConnIdentity(id, pub, priv);
                    } catch (Exception ignored) {}
                }
            }
            EasyConnIdentity fresh = generate();
            if (ctx != null) {
                ctx.getApplicationContext().getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                        .edit()
                        .putString(KEY_PHONE_ID, fresh.phoneId)
                        .putString(KEY_PUB_B64, Base64.encodeToString(fresh.publicKey.getEncoded(), Base64.NO_WRAP))
                        .putString(KEY_PRIV_B64, Base64.encodeToString(fresh.privateKey.getEncoded(), Base64.NO_WRAP))
                        .apply();
            }
            return fresh;
        }

        public static EasyConnIdentity generate() throws Exception {
            KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
            kpg.initialize(2048);
            KeyPair kp = kpg.generateKeyPair();
            return new EasyConnIdentity(UUID.randomUUID().toString(), kp.getPublic(), kp.getPrivate());
        }

        public byte[] publicKeyDer() {
            return publicKey.getEncoded();
        }

        public byte[] signRawHuid(String huid) throws Exception {
            byte[] raw = huid.getBytes(StandardCharsets.UTF_8);
            Cipher cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding");
            cipher.init(Cipher.ENCRYPT_MODE, privateKey);
            return cipher.doFinal(raw);
        }
    }

    private KoveEasyConnProtocol() {}

    public static byte[] control(int command, int identifier, byte[] payload) throws IOException {
        byte[] body = payload != null ? payload : new byte[0];
        if (body.length > MAX_CONTROL_SIZE - 16) {
            throw new IOException("EasyConn 控制帧过长");
        }
        int totalSize = 16 + body.length;
        int xor = command ^ totalSize;
        byte[] out = new byte[totalSize];
        writeLE32(command, out, 0);
        writeLE32(totalSize, out, 4);
        writeLE32(xor, out, 8);
        writeLE32(identifier, out, 12);
        if (body.length > 0) {
            System.arraycopy(body, 0, out, 16, body.length);
        }
        return out;
    }

    public static ControlFrame readControl(InputStream in) throws IOException {
        byte[] head = readExactly(in, 16);
        int command = (int) u32LE(head, 0);
        long lenLong = u32LE(head, 4);
        int xor = (int) u32LE(head, 8);
        int identifier = (int) u32LE(head, 12);
        if (lenLong < 16 || lenLong > MAX_CONTROL_SIZE || xor != (command ^ (int) lenLong)) {
            throw new IOException("EasyConn 控制帧长度或异或校验失败");
        }
        byte[] payload = readExactly(in, (int) lenLong - 16);
        return new ControlFrame(command, identifier, payload);
    }

    public static byte[] auxiliary(int command, int token, byte[] payload) throws IOException {
        byte[] body = payload != null ? payload : new byte[0];
        if (body.length > MAX_AUX_PAYLOAD) {
            throw new IOException("EasyConn 媒体控制帧过长");
        }
        byte[] out = new byte[8 + body.length];
        writeLE16(command, out, 0);
        writeLE16(body.length, out, 2);
        writeLE32(token, out, 4);
        if (body.length > 0) {
            System.arraycopy(body, 0, out, 8, body.length);
        }
        return out;
    }

    public static AuxFrame readAuxiliary(InputStream in) throws IOException {
        byte[] head = readExactly(in, 8);
        int command = u16LE(head, 0);
        int length = u16LE(head, 2);
        int token = (int) u32LE(head, 4);
        if (length > MAX_AUX_PAYLOAD) {
            throw new IOException("EasyConn 媒体控制载荷过长: " + length);
        }
        byte[] payload = readExactly(in, length);
        return new AuxFrame(command, token, payload);
    }

    public static CaptureConfig parseCaptureConfiguration(byte[] body) throws IOException {
        if (body == null || body.length < 4) {
            throw new IOException("EasyConn 媒体配置缺少完整尺寸");
        }
        int width = u16LE(body, 0);
        int height = u16LE(body, 2);
        if (width < 240 || width > 1920 || height < 240 || height > 1080) {
            throw new IOException("EasyConn 媒体尺寸超出安全范围: " + width + "x" + height);
        }
        Integer reportedFps = body.length >= 8 ? (int) u32LE(body, 4) : null;
        int fps = (reportedFps != null && reportedFps >= 1 && reportedFps <= 60)
                ? reportedFps
                : ((width == 800 && height == 386) ? 25 : 30);
        long rawEnc = body.length >= 12 ? u32LE(body, 8) : 2L;
        long encoder = (rawEnc == 0L) ? 2L : rawEnc;
        int extFlag = body.length >= 30 ? (body[29] & 0xFF) : 0;
        int alignedW = width & ~1;
        int alignedH = (height % 2 == 0) ? height : height + 1;
        return new CaptureConfig(alignedW, alignedH, fps, encoder, extFlag);
    }

    public static byte[] configCaptureReply(CaptureConfig cfg) {
        byte[] payload = new byte[9];
        writeLE32((int) cfg.encoder, payload, 0);
        writeLE16(cfg.width, payload, 4);
        writeLE16(cfg.height, payload, 6);
        payload[8] = (byte) (cfg.extensionFlag & 0xFF);
        return payload;
    }

    public static byte[] h264Packet(byte[] annexB) throws IOException {
        if (annexB == null || annexB.length <= 4 || annexB.length > MAX_H264_PAYLOAD
                || annexB[0] != 0 || annexB[1] != 0 || annexB[2] != 0 || annexB[3] != 1) {
            throw new IOException("EasyConn H.264 Annex B 帧无效");
        }
        byte[] out = new byte[4 + annexB.length];
        writeLE32(annexB.length, out, 0);
        System.arraycopy(annexB, 0, out, 4, annexB.length);
        return out;
    }

    public static void writeLE16(int v, byte[] dst, int off) {
        dst[off] = (byte) (v & 0xFF);
        dst[off + 1] = (byte) ((v >> 8) & 0xFF);
    }

    public static void writeLE32(int v, byte[] dst, int off) {
        dst[off] = (byte) (v & 0xFF);
        dst[off + 1] = (byte) ((v >> 8) & 0xFF);
        dst[off + 2] = (byte) ((v >> 16) & 0xFF);
        dst[off + 3] = (byte) ((v >> 24) & 0xFF);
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

    public static String trimNullJson(byte[] payload) {
        int end = payload != null ? payload.length : 0;
        while (end > 0 && payload[end - 1] == 0) {
            end--;
        }
        return end > 0 ? new String(payload, 0, end, StandardCharsets.UTF_8) : "";
    }

    private static byte[] readExactly(InputStream in, int count) throws IOException {
        byte[] buf = new byte[count];
        int off = 0;
        while (off < count) {
            int n = in.read(buf, off, count - off);
            if (n < 0) throw new EOFException("EasyConn EOF");
            off += n;
        }
        return buf;
    }
}
