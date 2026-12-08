package com.carplay.siqirelay.kove;

import org.json.JSONObject;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

public class KoveProtocolsTest {

    @Test
    public void yunmoFrameRoundTripAndSlipRecovery() throws Exception {
        byte[] frame = KoveYunmoProtocol.simple(0x32, new byte[]{0, 0, 0, 0, 2, (byte) 0x80, 1, (byte) 0xE0});
        byte[] noisy = new byte[frame.length + 3];
        noisy[0] = 0x11;
        noisy[1] = (byte) 0xFE;
        noisy[2] = (byte) 0xFE;
        System.arraycopy(frame, 0, noisy, 3, frame.length);

        KoveYunmoProtocol.Frame decoded = KoveYunmoProtocol.readFrame(new ByteArrayInputStream(noisy));
        assertEquals(0x32, decoded.command);
        int[] dims = KoveYunmoProtocol.parseDimensions(decoded.payload);
        assertNotNull(dims);
        assertArrayEquals(new int[]{640, 480}, dims);

        Long ack = KoveYunmoProtocol.parseAck(new byte[]{0, 0x05, 0, 0, 0});
        assertEquals(Long.valueOf(5L), ack);

        byte[] jpg = KoveYunmoProtocol.jpeg(new byte[]{(byte) 0xFF, (byte) 0xD8, 1, 2, (byte) 0xFF, (byte) 0xD9}, 3L);
        assertEquals(40 + 32, jpg.length);
        assertEquals(0x1D, jpg[4] & 0xFF);
        assertEquals(6, jpg[8] & 0xFF);
        assertEquals(3, jpg[16] & 0xFF);
    }

    @Test
    public void eryaStartJpegOkAndControlRoundTrip() throws Exception {
        byte[] start = KoveEryaProtocol.start(640, 480);
        assertEquals(16, start.length);
        assertEquals(4, start[3] & 0xFF);
        // short=480 (0x01E0) little endian -> E0 01, long=640 (0x0280) -> 80 02
        assertEquals(0xE0, start[12] & 0xFF);
        assertEquals(0x01, start[13] & 0xFF);
        assertEquals(0x80, start[14] & 0xFF);
        assertEquals(0x02, start[15] & 0xFF);

        // Simulated "OK" reply: width=1024 (0x0400), height=463 -> 464 even, encoding=420 (0x01A4)
        byte[] ok = new byte[]{
                'O', 'K',
                0, 0, 0, 0,
                0x00, 0x04,
                (byte) 0xCF, 0x01,
                0,
                (byte) 0xA4, 0x01
        };
        KoveEryaProtocol.Reply reply = KoveEryaProtocol.readReply(new ByteArrayInputStream(ok));
        assertNotNull(reply.parameters);
        assertEquals(1024, reply.parameters.width);
        assertEquals(464, reply.parameters.height);
        assertEquals(420, reply.parameters.encoding);

        byte[] jsonBytes = "{\"fun\":\"closeHeart\",\"type\":1}".getBytes(StandardCharsets.UTF_8);
        byte[] ctrl = new byte[10 + jsonBytes.length];
        ctrl[0] = 'E';
        ctrl[1] = 'Y';
        ctrl[5] = (byte) jsonBytes.length;
        System.arraycopy(jsonBytes, 0, ctrl, 10, jsonBytes.length);
        String parsedJson = KoveEryaProtocol.readControlJson(new ByteArrayInputStream(ctrl));
        assertTrue(parsedJson.contains("closeHeart"));
    }

    @Test
    public void byteCatAndJsonAssemblerRoundTrip() {
        int[] seq = new int[]{0};
        String sample = "{\"msg_id\":27,\"func\":\"PAIR\",\"act\":\"get_pairinfo\"}";
        List<byte[]> chunks = KoveYunmoProtocol.byteCat(sample, seq);
        assertEquals(1, chunks.size());
        assertEquals(104, chunks.get(0).length);
        assertEquals(0xFE, chunks.get(0)[0] & 0xFF);
        assertEquals(1, seq[0]);

        KoveYunmoProtocol.JsonStreamAssembler asm = new KoveYunmoProtocol.JsonStreamAssembler();
        byte[] raw = "{\"act\":\"send_pairresult\",\"result\":1}{\"msg_id\":13}".getBytes(StandardCharsets.UTF_8);
        List<String> firstHalf = asm.append(Arrays.copyOfRange(raw, 0, 20));
        assertTrue(firstHalf.isEmpty());
        List<String> secondHalf = asm.append(Arrays.copyOfRange(raw, 20, raw.length));
        assertEquals(2, secondHalf.size());
    }

    @Test
    public void easyConnProtocolAndRsaSignRoundTrip() throws Exception {
        byte[] payload = "{\"status\":true}".getBytes(StandardCharsets.UTF_8);
        byte[] packet = KoveEasyConnProtocol.control(KoveEasyConnProtocol.CMD_PROBE_ACK, 42, payload);
        KoveEasyConnProtocol.ControlFrame decoded = KoveEasyConnProtocol.readControl(new ByteArrayInputStream(packet));
        assertEquals(KoveEasyConnProtocol.CMD_PROBE_ACK, decoded.command);
        assertEquals(42, decoded.identifier);
        assertEquals("{\"status\":true}", KoveEasyConnProtocol.trimNullJson(decoded.payload));

        byte[] aux = KoveEasyConnProtocol.auxiliary(KoveEasyConnProtocol.AUX_DATA_START, 7, new byte[]{1, 2, 3});
        KoveEasyConnProtocol.AuxFrame auxDecoded = KoveEasyConnProtocol.readAuxiliary(new ByteArrayInputStream(aux));
        assertEquals(KoveEasyConnProtocol.AUX_DATA_START, auxDecoded.command);
        assertEquals(7, auxDecoded.token);
        assertArrayEquals(new byte[]{1, 2, 3}, auxDecoded.payload);

        // Capture configuration with odd height -> aligns to even, 800x386 defaults to 25 FPS when fps==0
        byte[] capBody = new byte[30];
        KoveEasyConnProtocol.writeLE16(800, capBody, 0);
        KoveEasyConnProtocol.writeLE16(385, capBody, 2);
        KoveEasyConnProtocol.writeLE32(0, capBody, 4);
        KoveEasyConnProtocol.writeLE32(0, capBody, 8);
        capBody[29] = 1;
        KoveEasyConnProtocol.CaptureConfig cfg = KoveEasyConnProtocol.parseCaptureConfiguration(capBody);
        assertEquals(800, cfg.width);
        assertEquals(386, cfg.height);
        assertEquals(30, cfg.fps);
        assertEquals(2L, cfg.encoder);
        assertEquals(1, cfg.extensionFlag);

        byte[] annexB = new byte[]{0, 0, 0, 1, 0x65, 0x11, 0x22};
        byte[] h264 = KoveEasyConnProtocol.h264Packet(annexB);
        assertEquals(4 + annexB.length, h264.length);
        assertEquals(annexB.length, (int) KoveEasyConnProtocol.u32LE(h264, 0));

        KoveEasyConnProtocol.EasyConnIdentity id = KoveEasyConnProtocol.EasyConnIdentity.generate();
        assertTrue(id.publicKeyDer().length > 200);
        byte[] sig = id.signRawHuid("HUID-450RR-TEST");
        javax.crypto.Cipher verifier = javax.crypto.Cipher.getInstance("RSA/ECB/PKCS1Padding");
        verifier.init(javax.crypto.Cipher.DECRYPT_MODE, id.publicKey);
        byte[] decrypted = verifier.doFinal(sig);
        assertEquals("HUID-450RR-TEST", new String(decrypted, StandardCharsets.UTF_8));

        byte[] mirrorCtrl = KoveEasyConnProtocol.control(KoveEasyConnProtocol.CMD_MIRROR_CONTROL, 6,
                "{\"control\":1}".getBytes(StandardCharsets.UTF_8));
        KoveEasyConnProtocol.ControlFrame mirrorDecoded = KoveEasyConnProtocol.readControl(new ByteArrayInputStream(mirrorCtrl));
        assertEquals(0x20590, mirrorDecoded.command);
        assertEquals(6, mirrorDecoded.identifier);
        assertEquals(0x10450, KoveEasyConnProtocol.CMD_TIME_QUERY);
        assertEquals(0x80000010, KoveEasyConnProtocol.CMD_UNSUPPORTED);
        assertEquals(32, KoveEasyConnProtocol.AUX_SCREEN_EVENT);
        assertEquals(0x7F02, KoveEasyConnProtocol.AUX_UNSUPPORTED);

        com.carplay.siqirelay.carplay.DiPlayConfigOptimizer.BikePresetSpec universal =
                com.carplay.siqirelay.carplay.DiPlayConfigOptimizer.getPresetSpec(
                        com.carplay.siqirelay.carplay.DiPlayConfigOptimizer.MODEL_GENERIC_EASYCONN);
        assertEquals(com.carplay.siqirelay.carplay.DiPlayConfigOptimizer.TRANSPORT_EASYCONN, universal.transport);
        assertEquals("MOTOU", universal.oemLabel);

        com.carplay.siqirelay.carplay.DiPlayConfigOptimizer.BikePresetSpec[] builtIn =
                com.carplay.siqirelay.carplay.DiPlayConfigOptimizer.getBuiltInProtocolPresets();
        assertEquals(8, builtIn.length);
        assertEquals(com.carplay.siqirelay.carplay.DiPlayConfigOptimizer.TRANSPORT_ERYA,
                com.carplay.siqirelay.carplay.DiPlayConfigOptimizer.getPresetSpec(
                        com.carplay.siqirelay.carplay.DiPlayConfigOptimizer.MODEL_KOVE_450RR_MANDAO2).transport);
        assertTrue(com.carplay.siqirelay.carplay.DiPlayConfigOptimizer.getPresetSpec(
                com.carplay.siqirelay.carplay.DiPlayConfigOptimizer.MODEL_KOVE_450RR_MANDAO2).title.contains("曼岛二代"));
        assertTrue(com.carplay.siqirelay.carplay.DiPlayConfigOptimizer.getPresetSpec(
                com.carplay.siqirelay.carplay.DiPlayConfigOptimizer.MODEL_KOVE_ERYA).title.contains("凯越 App 投屏"));
        for (com.carplay.siqirelay.carplay.DiPlayConfigOptimizer.BikePresetSpec s : builtIn) {
            assertNotEquals(com.carplay.siqirelay.carplay.DiPlayConfigOptimizer.MODEL_CUSTOM, s.id);
            assertNotNull(s.projectionEntryGuide);
            assertFalse(s.projectionEntryGuide.isEmpty());
        }
        assertTrue(com.carplay.siqirelay.carplay.DiPlayConfigOptimizer.getPresetSpec(
                com.carplay.siqirelay.carplay.DiPlayConfigOptimizer.MODEL_KOVE_450RR)
                .projectionEntryGuide.contains("长按左侧手把「上键」"));
        assertTrue(com.carplay.siqirelay.carplay.DiPlayConfigOptimizer.getPresetSpec(
                com.carplay.siqirelay.carplay.DiPlayConfigOptimizer.MODEL_KOVE_450RR_EASYCONN)
                .projectionEntryGuide.contains("长按左侧手把「上键」"));
        assertEquals(1_400_000, KoveEasyConnServer.recommendedBitrate(800, 480, 25));
        assertEquals(2_500_000, KoveEasyConnServer.recommendedBitrate(1280, 640, 30));

        // Verify protocol + custom resolution merge keeps chosen protocol intact while overriding dimensions
        com.carplay.siqirelay.carplay.DiPlayConfigOptimizer.CustomDisplayProfile custom =
                new com.carplay.siqirelay.carplay.DiPlayConfigOptimizer.CustomDisplayProfile(
                        "测试自定义", 800, 480, 1024, 600, 20, 440, 130, true);
        com.carplay.siqirelay.carplay.DiPlayConfigOptimizer.BikePresetSpec ecMerged =
                com.carplay.siqirelay.carplay.DiPlayConfigOptimizer.mergeCustomResolution(
                        com.carplay.siqirelay.carplay.DiPlayConfigOptimizer.getPresetSpec(
                                com.carplay.siqirelay.carplay.DiPlayConfigOptimizer.MODEL_KOVE_450RR_EASYCONN),
                        custom);
        assertEquals(com.carplay.siqirelay.carplay.DiPlayConfigOptimizer.MODEL_KOVE_450RR_EASYCONN, ecMerged.id);
        assertEquals(com.carplay.siqirelay.carplay.DiPlayConfigOptimizer.TRANSPORT_EASYCONN, ecMerged.transport);
        assertEquals(800, ecMerged.streamWidth);
        assertEquals(480, ecMerged.streamHeight);
        assertEquals(1024, ecMerged.baseWidth);
        assertEquals(600, ecMerged.baseHeight);
        assertEquals(20, ecMerged.viewportTop);
        assertEquals(440, ecMerged.viewportHeight);
        assertTrue(ecMerged.projectionEntryGuide.contains("长按左侧手把「上键」"));

        com.carplay.siqirelay.carplay.DiPlayConfigOptimizer.BikePresetSpec rallyMerged =
                com.carplay.siqirelay.carplay.DiPlayConfigOptimizer.mergeCustomResolution(
                        com.carplay.siqirelay.carplay.DiPlayConfigOptimizer.getPresetSpec(
                                com.carplay.siqirelay.carplay.DiPlayConfigOptimizer.MODEL_KOVE_450_RALLY),
                        custom);
        assertEquals(com.carplay.siqirelay.carplay.DiPlayConfigOptimizer.MODEL_KOVE_450_RALLY, rallyMerged.id);
        assertTrue(rallyMerged.usesThinkerBleHandshake);
        assertTrue(rallyMerged.byteCatBLE);
        assertEquals(800, rallyMerged.streamWidth);
        assertEquals(480, rallyMerged.streamHeight);

        // Verify mirror rotation degrees & GLES texCoord tables
        assertEquals(0, com.carplay.siqirelay.carplay.DiPlayConfigOptimizer.getMirrorRotationDegrees(
                com.carplay.siqirelay.carplay.DiPlayConfigOptimizer.MIRROR_ROTATION_AUTO));
        assertEquals(90, com.carplay.siqirelay.carplay.DiPlayConfigOptimizer.getMirrorRotationDegrees(
                com.carplay.siqirelay.carplay.DiPlayConfigOptimizer.MIRROR_ROTATION_90));
        assertEquals(180, com.carplay.siqirelay.carplay.DiPlayConfigOptimizer.getMirrorRotationDegrees(
                com.carplay.siqirelay.carplay.DiPlayConfigOptimizer.MIRROR_ROTATION_180));
        assertEquals(270, com.carplay.siqirelay.carplay.DiPlayConfigOptimizer.getMirrorRotationDegrees(
                com.carplay.siqirelay.carplay.DiPlayConfigOptimizer.MIRROR_ROTATION_270));
        float[] tc0 = com.carplay.siqirelay.carplay.MirrorSurfaceRotator.texCoordsForRotation(0);
        float[] tc90 = com.carplay.siqirelay.carplay.MirrorSurfaceRotator.texCoordsForRotation(90);
        float[] tc180 = com.carplay.siqirelay.carplay.MirrorSurfaceRotator.texCoordsForRotation(180);
        float[] tc270 = com.carplay.siqirelay.carplay.MirrorSurfaceRotator.texCoordsForRotation(270);
        assertEquals(8, tc0.length);
        assertEquals(1.0f, tc90[0], 0.0001f); // BL <- Image BR (1,0)
        assertEquals(0.0f, tc90[1], 0.0001f);
        assertEquals(1.0f, tc180[0], 0.0001f); // BL <- Image TR (1,1)
        assertEquals(1.0f, tc180[1], 0.0001f);
        assertEquals(0.0f, tc270[0], 0.0001f); // BL <- Image TL (0,1)
        assertEquals(1.0f, tc270[1], 0.0001f);

        // Verify 450RR ThinkerRide BLE wake enabled & EC-BTP framing / QR parsing
        assertTrue(com.carplay.siqirelay.carplay.DiPlayConfigOptimizer.getPresetSpec(
                com.carplay.siqirelay.carplay.DiPlayConfigOptimizer.MODEL_KOVE_450RR).usesThinkerBleHandshake);
        byte[] buildNet = KoveEcBtpProtocol.requestBuildNetFrame();
        assertArrayEquals(new byte[]{0x24, 0x50, 0x04, (byte) (0x24 ^ 0x50 ^ 0x04), 0x0A}, buildNet);
        byte[] clk = KoveEcBtpProtocol.clockEpochReply(1_700_000_000_000L, 28_800_000);
        assertEquals(13, clk.length);
        assertEquals(0x01, clk[1] & 0xFF);
        assertEquals(12, clk[2] & 0xFF);

        // Chunked FrameAssembler with leading garbage
        byte[] ecPayload = "{\"status\":1}".getBytes(StandardCharsets.UTF_8);
        byte[] ecWire = KoveEcBtpProtocol.encodeFrame(KoveEcBtpProtocol.CMD_REQUEST_BUILD_NET, ecPayload);
        byte[] noisy = new byte[2 + ecWire.length];
        noisy[0] = 0x00;
        noisy[1] = (byte) 0xFF;
        System.arraycopy(ecWire, 0, noisy, 2, ecWire.length);
        KoveEcBtpProtocol.FrameAssembler ecAsm = new KoveEcBtpProtocol.FrameAssembler();
        assertTrue(ecAsm.append(Arrays.copyOfRange(noisy, 0, 7)).isEmpty());
        List<KoveEcBtpProtocol.Frame> frames = ecAsm.append(Arrays.copyOfRange(noisy, 7, noisy.length));
        assertEquals(1, frames.size());
        assertEquals(KoveEcBtpProtocol.CMD_REQUEST_BUILD_NET, frames.get(0).command);
        assertEquals("{\"status\":1}", frames.get(0).payloadUtf8());

        // QR parsers (query, WIFI:, Wifi=SSID#PWD)
        KoveEcBtpProtocol.QrCredentials q1 = KoveEcBtpProtocol.parseEasyConnQr("https://ec.test/?ssid=DIRECT-KOVE&pwd=88888888&action=8");
        assertNotNull(q1);
        assertEquals("DIRECT-KOVE", q1.ssid);
        assertEquals("88888888", q1.password);
        assertTrue(q1.wifiDirect);

        KoveEcBtpProtocol.QrCredentials q2 = KoveEcBtpProtocol.parseEasyConnQr("WIFI:T:WPA;S:KOVE_EC_1234;P:12345678;;");
        assertNotNull(q2);
        assertEquals("KOVE_EC_1234", q2.ssid);
        assertEquals("12345678", q2.password);
        assertFalse(q2.wifiDirect);

        KoveEcBtpProtocol.QrCredentials q3 = KoveEcBtpProtocol.parseEasyConnQr("Wifi=CQKY_8888#12345678");
        assertNotNull(q3);
        assertEquals("CQKY_8888", q3.ssid);
        assertEquals("12345678", q3.password);
    }

    private static byte[] hexToBytes(String hex) {
        int n = hex.length();
        byte[] out = new byte[n / 2];
        for (int i = 0; i < n; i += 2) {
            out[i / 2] = (byte) Integer.parseInt(hex.substring(i, i + 2), 16);
        }
        return out;
    }

    @Test
    public void eryaChecksumVectorsOkBranchingAndQrModes() throws Exception {
        // 1. Real-bike 2026 450RR 曼岛2 SPS & PPS checksum16 vectors
        byte[] sps = hexToBytes("000000016764001EAC1AD41405B4D41804141E1108D4");
        byte[] pps = hexToBytes("0000000168EA43CB");
        assertEquals(0xA5BF, KoveEryaProtocol.calculateChecksum16Fast(sps));
        assertEquals(0xB6AB, KoveEryaProtocol.calculateChecksum16Fast(pps));

        byte[] spsPkt = KoveEryaProtocol.h264Nalu(sps, 0, 123);
        assertEquals(0xAA, spsPkt[0] & 0xFF);
        assertEquals(0xBB, spsPkt[1] & 0xFF);
        assertEquals(0xCC, spsPkt[2] & 0xFF);
        assertEquals(0x00, spsPkt[3] & 0xFF);
        assertEquals(0x00, spsPkt[4] & 0xFF);
        assertEquals(0x00, spsPkt[5] & 0xFF);
        // Checksum 0xA5BF in LE = BF A5
        assertEquals(0xBF, spsPkt[6] & 0xFF);
        assertEquals(0xA5, spsPkt[7] & 0xFF);
        assertEquals(4 + sps.length, (int) KoveEryaProtocol.u32LE(spsPkt, 8));
        assertEquals(123, (int) KoveEryaProtocol.u32LE(spsPkt, 12));

        byte[] ppsPkt = KoveEryaProtocol.h264Nalu(pps, 1, 124);
        assertEquals(1, KoveEryaProtocol.u16LE(ppsPkt, 4));
        // Checksum 0xB6AB in LE = AB B6
        assertEquals(0xAB, ppsPkt[6] & 0xFF);
        assertEquals(0xB6, ppsPkt[7] & 0xFF);

        // 2. OK 13-byte dynamic codec branching: 420 & 422 -> JPEG; 2000 (640x352@30) -> H.264
        byte[] ok420 = new byte[]{'O', 'K', 0x60, 0x01, (byte) 0x80, 0x02, (byte) 0x80, 0x02, (byte) 0xE0, 0x01, 15, (byte) 0xA4, 0x01};
        KoveEryaProtocol.Parameters p420 = KoveEryaProtocol.readReply(new ByteArrayInputStream(ok420)).parameters;
        assertTrue(p420.isJpegMode());
        assertFalse(p420.isH264Mode());
        assertEquals(420, p420.bitRate);

        byte[] ok422 = new byte[]{'O', 'K', 0x60, 0x01, (byte) 0x80, 0x02, (byte) 0x80, 0x02, (byte) 0xE0, 0x01, 20, (byte) 0xA6, 0x01};
        KoveEryaProtocol.Parameters p422 = KoveEryaProtocol.readReply(new ByteArrayInputStream(ok422)).parameters;
        assertTrue(p422.isJpegMode());
        assertEquals(15, p422.effectiveFps()); // JPEG capped at 15fps

        // 450RR 曼岛2 real OK: 640x352, 640x352, 30fps, bitRate=2000 (0x07D0 -> D0 07)
        byte[] ok2000 = new byte[]{
                'O', 'K',
                (byte) 0x80, 0x02, 0x60, 0x01,
                (byte) 0x80, 0x02, 0x60, 0x01,
                30,
                (byte) 0xD0, 0x07
        };
        KoveEryaProtocol.Parameters p2000 = KoveEryaProtocol.readReply(new ByteArrayInputStream(ok2000)).parameters;
        assertTrue(p2000.isH264Mode());
        assertFalse(p2000.isJpegMode());
        assertEquals(640, p2000.width);
        assertEquals(352, p2000.height);
        assertEquals(30, p2000.frameRate);
        assertEquals(2000, p2000.bitRate);
        assertEquals(2_000_000, p2000.h264BitrateBps());
        assertFalse(p2000.preferVbr());

        // 3. QR URL parser for all 3 modes
        KoveEryaProtocol.QrConfig bleCfg = KoveEryaProtocol.parseQrUrl(
                "https://kovelink.kovemoto.com/kove?productid=1&device=KY_88B910_BLE&mac=AA:BB:CC:DD:EE:FF&IP=192.168.1.1&port1=11111&port2=11113&w=800&h=480");
        assertNotNull(bleCfg);
        assertEquals(KoveEryaProtocol.NetworkMode.BLE_BOOTSTRAP, bleCfg.mode);
        assertEquals("KY_88B910_BLE", bleCfg.device);
        assertEquals(11111, bleCfg.videoPort);
        assertEquals(11113, bleCfg.controlPort);

        KoveEryaProtocol.QrConfig apCfg = KoveEryaProtocol.parseQrUrl(
                "https://kovelink.kovemoto.com/kove?name=AP&ssid=KOVE_DASH&pwd=12345678&IP=192.168.1.1&port1=11111&port2=11113");
        assertNotNull(apCfg);
        assertEquals(KoveEryaProtocol.NetworkMode.DASH_AP, apCfg.mode);
        assertEquals("KOVE_DASH", apCfg.ssid);

        KoveEryaProtocol.QrConfig p2pCfg = KoveEryaProtocol.parseQrUrl(
                "https://kovelink.kovemoto.com/kove?name=DIRECT-KOVE-01&port1=11111&port2=11113");
        assertNotNull(p2pCfg);
        assertEquals(KoveEryaProtocol.NetworkMode.WIFI_DIRECT_P2P, p2pCfg.mode);
        assertEquals("DIRECT-KOVE-01", p2pCfg.name);
    }

    @Test
    public void eryaMockTcpEndToEndHandshakeH264HeartbeatAndLagDrop() throws Exception {
        final byte[] sps = hexToBytes("000000016764001EAC1AD41405B4D41804141E1108D4");
        final byte[] pps = hexToBytes("0000000168EA43CB");
        final byte[] idr1 = hexToBytes("000000016588840011223344");
        final byte[] pFrame1 = hexToBytes("00000001419A001122334455");
        final byte[] pFrameDropped = hexToBytes("00000001419A00DEADBEEF00");
        final byte[] idrAfterLag = hexToBytes("0000000165888400AABBCCDD");

        final ServerSocket ctrlServer = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
        final ServerSocket vidServer = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
        final int ctrlPort = ctrlServer.getLocalPort();
        final int vidPort = vidServer.getLocalPort();

        final CountDownLatch ctrlAccepted = new CountDownLatch(1);
        final CountDownLatch receivedFirstFourH264 = new CountDownLatch(4);
        final CountDownLatch receivedHeartbeat = new CountDownLatch(1);
        final CountDownLatch receivedIdrAfterLag = new CountDownLatch(1);
        final CountDownLatch clientConnected = new CountDownLatch(1);
        final AtomicInteger needKeyframeCalls = new AtomicInteger(0);
        final AtomicReference<Throwable> serverErr = new AtomicReference<>();

        final List<int[]> videoPacketMeta = new ArrayList<>(); // [videoIndex, checksum16, naluType]
        final List<byte[]> videoNalus = new ArrayList<>();
        final AtomicReference<OutputStream> vidOutRef = new AtomicReference<>();

        Thread ctrlThread = new Thread(() -> {
            try (Socket cs = ctrlServer.accept()) {
                ctrlAccepted.countDown();
                OutputStream out = cs.getOutputStream();
                // Send an unknown/info JSON frame first to verify control never disconnects on unknown fun
                out.write(KoveEryaProtocol.encodeControlFrame("{\"fun\":\"info\",\"type\":\"1\"}", null));
                out.flush();
                Thread.sleep(3500L);
            } catch (Throwable ignored) {}
        }, "MockEryaCtrlServer");
        ctrlThread.setDaemon(true);
        ctrlThread.start();

        Thread vidThread = new Thread(() -> {
            try (Socket vs = vidServer.accept()) {
                vs.setSoTimeout(6000);
                DataInputStream in = new DataInputStream(vs.getInputStream());
                OutputStream out = vs.getOutputStream();
                vidOutRef.set(out);

                // 1. Expect 16-byte 0x04 MIRROR_START
                byte[] start = new byte[16];
                in.readFully(start);
                assertEquals(0xAA, start[0] & 0xFF);
                assertEquals(0xBB, start[1] & 0xFF);
                assertEquals(0xCC, start[2] & 0xFF);
                assertEquals(KoveEryaProtocol.FUNC_MIRROR_START, start[3] & 0xFF);

                // 2. Reply 13-byte OK (640x352, 640x352, 30fps, bitRate=2000 -> H.264)
                byte[] ok = new byte[]{
                        'O', 'K',
                        (byte) 0x80, 0x02, 0x60, 0x01,
                        (byte) 0x80, 0x02, 0x60, 0x01,
                        30,
                        (byte) 0xD0, 0x07
                };
                out.write(ok);
                out.flush();

                // 3. Read incoming video & heartbeat frames
                while (!Thread.currentThread().isInterrupted()) {
                    byte[] hdr = new byte[12];
                    in.readFully(hdr);
                    assertEquals(0xAA, hdr[0] & 0xFF);
                    assertEquals(0xBB, hdr[1] & 0xFF);
                    assertEquals(0xCC, hdr[2] & 0xFF);
                    int func = hdr[3] & 0xFF;
                    int idx = KoveEryaProtocol.u16LE(hdr, 4);
                    int cksum = KoveEryaProtocol.u16LE(hdr, 6);
                    int bodyLen = (int) KoveEryaProtocol.u32LE(hdr, 8);
                    byte[] body = new byte[bodyLen];
                    in.readFully(body);

                    if (func == KoveEryaProtocol.FUNC_VIDEO_DATA) {
                        byte[] nalu = Arrays.copyOfRange(body, 4, body.length);
                        int nt = KoveEryaProtocol.naluType(nalu);
                        assertEquals("checksum16 mismatch on naluType=" + nt,
                                KoveEryaProtocol.calculateChecksum16Fast(nalu), cksum);
                        synchronized (videoPacketMeta) {
                            videoPacketMeta.add(new int[]{idx, cksum, nt});
                            videoNalus.add(nalu);
                        }
                        if (receivedFirstFourH264.getCount() > 0) {
                            receivedFirstFourH264.countDown();
                        } else if (Arrays.equals(nalu, idrAfterLag)) {
                            receivedIdrAfterLag.countDown();
                            break;
                        }
                    } else if (func == KoveEryaProtocol.FUNC_WIDTH_HEIGHT) {
                        assertEquals(4, bodyLen);
                        assertEquals(640, KoveEryaProtocol.u16LE(body, 0));
                        assertEquals(352, KoveEryaProtocol.u16LE(body, 2));
                        receivedHeartbeat.countDown();
                    } else if (func == KoveEryaProtocol.FUNC_MIRROR_STOP) {
                        break;
                    }
                }
            } catch (Throwable t) {
                serverErr.set(t);
            }
        }, "MockEryaVidServer");
        vidThread.setDaemon(true);
        vidThread.start();

        KoveEryaClient client = new KoveEryaClient(null);
        client.addListener(new KoveEryaClient.Listener() {
            @Override
            public void onEryaConnected(int width, int height, int fps, int bitrateBps, boolean isH264, boolean preferVbr, String label) {
                assertEquals(640, width);
                assertEquals(352, height);
                assertEquals(30, fps);
                assertEquals(2_000_000, bitrateBps);
                assertTrue(isH264);
                clientConnected.countDown();
            }

            @Override public void onEryaDisconnected(String reason) {}
            @Override public void onEryaStatusChanged(String status) {}
            @Override public void onEryaNeedKeyframe() { needKeyframeCalls.incrementAndGet(); }
        });

        try {
            client.configureEndpoint("127.0.0.1", vidPort, ctrlPort, true, true);
            client.start(com.carplay.siqirelay.carplay.DiPlayConfigOptimizer.getPresetSpec(
                    com.carplay.siqirelay.carplay.DiPlayConfigOptimizer.MODEL_KOVE_450RR_MANDAO2));

            assertTrue("Control 11113 did not connect", ctrlAccepted.await(3, TimeUnit.SECONDS));
            assertTrue("Client did not complete OK handshake", clientConnected.await(3, TimeUnit.SECONDS));

            // Feed combined SPS+PPS+IDR then a P-frame
            byte[] combinedKey = new byte[sps.length + pps.length + idr1.length];
            System.arraycopy(sps, 0, combinedKey, 0, sps.length);
            System.arraycopy(pps, 0, combinedKey, sps.length, pps.length);
            System.arraycopy(idr1, 0, combinedKey, sps.length + pps.length, idr1.length);
            client.enqueueH264Frame(combinedKey, true);
            client.enqueueH264Frame(pFrame1, false);

            assertTrue("Mock server did not receive SPS+PPS+IDR+P", receivedFirstFourH264.await(3, TimeUnit.SECONDS));

            // Verify monotonic videoIndex 0,1,2,3 and exact real-bike checksums
            synchronized (videoPacketMeta) {
                assertEquals(0, videoPacketMeta.get(0)[0]);
                assertEquals(0xA5BF, videoPacketMeta.get(0)[1]);
                assertEquals(7, videoPacketMeta.get(0)[2]);

                assertEquals(1, videoPacketMeta.get(1)[0]);
                assertEquals(0xB6AB, videoPacketMeta.get(1)[1]);
                assertEquals(8, videoPacketMeta.get(1)[2]);

                assertEquals(2, videoPacketMeta.get(2)[0]);
                assertEquals(5, videoPacketMeta.get(2)[2]);

                assertEquals(3, videoPacketMeta.get(3)[0]);
                assertEquals(1, videoPacketMeta.get(3)[2]);
            }

            // Wait for actual 2-second 0x06 heartbeat
            assertTrue("Did not receive 2s 0x06 heartbeat", receivedHeartbeat.await(3500, TimeUnit.MILLISECONDS));

            // Inject >2000ms lag event via 0x0F {"timestamp": 999999}
            int kfBefore = needKeyframeCalls.get();
            byte[] lagJson = "{\"timestamp\":999999}".getBytes(StandardCharsets.UTF_8);
            byte[] lagPkt = KoveEryaProtocol.packet(KoveEryaProtocol.FUNC_ACK, lagJson);
            OutputStream vOut = vidOutRef.get();
            assertNotNull(vOut);
            vOut.write(lagPkt);
            vOut.flush();
            Thread.sleep(250L);
            assertTrue("Lag >2000ms must trigger onEryaNeedKeyframe", needKeyframeCalls.get() > kfBefore);

            // Feed P-frame (MUST be dropped!), then fresh IDR (MUST pass!)
            client.enqueueH264Frame(pFrameDropped, false);
            Thread.sleep(150L);
            client.enqueueH264Frame(idrAfterLag, true);

            assertTrue("IDR after lag was not delivered", receivedIdrAfterLag.await(3, TimeUnit.SECONDS));

            // Verify pFrameDropped never hit the wire & videoIndex remained strictly monotonic
            synchronized (videoPacketMeta) {
                for (byte[] nalu : videoNalus) {
                    assertFalse("Non-IDR frame after >2000ms lag should have been dropped!",
                            Arrays.equals(nalu, pFrameDropped));
                }
                for (int i = 0; i < videoPacketMeta.size(); i++) {
                    assertEquals("videoIndex must stay monotonic", i, videoPacketMeta.get(i)[0]);
                }
            }
            assertNull("Mock server error: " + serverErr.get(), serverErr.get());
        } finally {
            client.stop();
            try { ctrlServer.close(); } catch (Exception ignored) {}
            try { vidServer.close(); } catch (Exception ignored) {}
        }
    }
}
