package com.carplay.siqirelay.kove;

import org.json.JSONObject;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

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
        assertEquals(7, builtIn.length);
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
    }
}
