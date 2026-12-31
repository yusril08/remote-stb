package id.senja.remotestb;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPublicKey;
import java.util.Arrays;
import java.util.List;

public class TestMain {
    static void check(boolean cond, String name) {
        System.out.println((cond ? "PASS " : "FAIL ") + name);
        if (!cond) System.exit(1);
    }

    public static void main(String[] args) throws Exception {
        // 1. Protobuf framing round-trip with a >127 byte message (2-byte varint len)
        byte[] big = new byte[300];
        Arrays.fill(big, (byte) 7);
        byte[] msg = new Proto.Writer().varintField(1, 623).bytesField(31, big)
                .stringField(5, "halo").toByteArray();
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        Proto.writeMessage(bos, msg);
        byte[] framed = bos.toByteArray();
        check((framed[0] & 0x80) != 0, "varint length prefix multi-byte");
        byte[] back = Proto.readMessage(new ByteArrayInputStream(framed));
        check(Arrays.equals(msg, back), "framing round-trip");
        List<Proto.Field> fields = Proto.parse(back);
        check(Proto.varintOf(fields, 1, 0) == 623, "varint field parse");
        check(Proto.first(fields, 31).bytes.length == 300, "bytes field parse");
        check("halo".equals(Proto.first(fields, 5).string()), "string field parse");

        // 2. Remote key inject encoding: field 10 {1:19 (UP), 2:3 (SHORT)}
        byte[] key = new Proto.Writer().messageField(10, new Proto.Writer()
                .varintField(1, 19).varintField(2, 3)).toByteArray();
        StringBuilder hex = new StringBuilder();
        for (byte b : key) hex.append(String.format("%02x", b));
        check("520408131003".equals(hex.toString()), "key inject bytes: " + hex);

        // 3. Certificate generation parses and self-verifies
        KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
        gen.initialize(2048);
        KeyPair client = gen.generateKeyPair();
        KeyPair server = gen.generateKeyPair();
        byte[] der = CertGen.selfSigned(client, "Remote STB");
        X509Certificate cert = (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(der));
        cert.verify(client.getPublic());
        check(cert.getSubjectX500Principal().getName().contains("CN=Remote STB"), "cert CN");
        check(cert.getBasicConstraints() >= 0, "cert CA basic constraints");
        boolean sanOk = false;
        if (cert.getSubjectAlternativeNames() != null) {
            for (List<?> san : cert.getSubjectAlternativeNames()) {
                if (Integer.valueOf(2).equals(san.get(0)) && "Remote STB".equals(san.get(1))) sanOk = true;
            }
        }
        check(sanOk, "cert SAN dNSName");

        // 3b. Unique per-install identity: different CN/SAN and serial per
        // phone, so the TV keeps both pairings (it stores one per subject).
        byte[] derA = CertGen.selfSigned(client, "RemoteSTB-HONOR-PTP-N49-3f9a1c");
        byte[] derB = CertGen.selfSigned(server, "RemoteSTB-Xiaomi-M2007J20CG-77aa02");
        X509Certificate certA = (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(derA));
        X509Certificate certB = (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(derB));
        check(certA.getSubjectX500Principal().getName()
                .equals("CN=RemoteSTB-HONOR-PTP-N49-3f9a1c"), "unique cert CN A");
        check(!certA.getSubjectX500Principal().equals(certB.getSubjectX500Principal()),
                "cert subjects differ between phones");
        check(!certA.getSerialNumber().equals(certB.getSerialNumber()),
                "cert serials differ");
        // Migration re-issue keeps the same keypair (ADB auth survives).
        check(Arrays.equals(certA.getPublicKey().getEncoded(),
                client.getPublic().getEncoded()), "re-issued cert keeps keypair");

        // 4. Pairing secret matches reference formula computed independently
        RSAPublicKey ck = (RSAPublicKey) client.getPublic();
        RSAPublicKey sk = (RSAPublicKey) server.getPublic();
        // Find a code whose first byte matches: brute force last 2 bytes like the TV does
        String code = null;
        byte[] expected = null;
        for (int tail = 0; tail < 65536 && code == null; tail++) {
            MessageDigest h = MessageDigest.getInstance("SHA-256");
            h.update(unsigned(ck.getModulus()));
            h.update(unsigned(ck.getPublicExponent()));
            h.update(unsigned(sk.getModulus()));
            h.update(unsigned(sk.getPublicExponent()));
            h.update(new byte[]{(byte) (tail >> 8), (byte) tail});
            byte[] hash = h.digest();
            code = String.format("%02X%04X", hash[0], tail);
            expected = hash;
        }
        byte[] secret = PairingSecret.compute(ck, sk, code);
        check(secret != null && Arrays.equals(secret, expected),
                "pairing secret matches reference for code " + code);
        check(PairingSecret.compute(ck, sk, "ZZZZZZ") == null, "bad code rejected");
        String wrongFirst = (code.startsWith("00") ? "FF" : "00") + code.substring(2);
        check(PairingSecret.compute(ck, sk, wrongFirst) == null, "wrong first byte rejected");
        // 5. scrcpy 5.2 protocol: control message encoding
        check(Arrays.equals(ScrcpyProtocol.encodeInjectKeycode(0, 4),
                new byte[]{0, 0, 0, 0, 0, 4, 0, 0, 0, 0, 0, 0, 0, 0}),
                "inject_keycode DOWN BACK bytes");
        check(ScrcpyProtocol.encodeKeyPress(23).length == 28, "key press = DOWN+UP");
        byte[] touch = ScrcpyProtocol.encodeInjectTouch(2, 0, 640, 360, 1280, 720, 1f);
        check(touch.length == 32 && touch[0] == 2 && touch[1] == 2
                && touch[12] == 0x02 && touch[13] == (byte) 0x80   // x=640
                && touch[16] == 0x01 && touch[17] == 0x68           // y=360
                && touch[18] == 0x05 && touch[19] == 0x00           // screenW=1280
                && touch[20] == 0x02 && touch[21] == (byte) 0xd0    // screenH=720
                && touch[22] == (byte) 0xff && touch[23] == (byte) 0xff, // pressure 1.0
                "inject_touch bytes");
        java.util.List<byte[]> textMsgs =
                ScrcpyProtocol.encodeInjectText("halo dunia");
        check(textMsgs.size() == 1 && textMsgs.get(0)[0] == 1
                && textMsgs.get(0)[4] == 10, "inject_text header");
        StringBuilder longText = new StringBuilder();
        for (int i = 0; i < 200; i++) longText.append("\u00e9"); // 2 bytes each
        java.util.List<byte[]> chunks =
                ScrcpyProtocol.encodeInjectText(longText.toString());
        boolean chunksOk = chunks.size() == 2;
        for (byte[] c : chunks) if (c.length - 5 > 300) chunksOk = false;
        check(chunksOk, "inject_text chunked at 300 UTF-8 bytes");

        // 6. scrcpy 5.2 video parser: dummy + device meta + codec id +
        //    session packet + config packet + keyframe, fed in odd chunks
        ByteArrayOutputStream stream = new ByteArrayOutputStream();
        stream.write(0); // dummy byte
        byte[] name = new byte[64];
        System.arraycopy("fireos".getBytes("UTF-8"), 0, name, 0, 6);
        stream.write(name);
        writeBeInt(stream, 0x68323634); // "h264"
        writeBeInt(stream, 0x80000000); // session flags
        writeBeInt(stream, 1280);
        writeBeInt(stream, 720);
        byte[] config = {0, 0, 0, 1, 0x67, 0x42, 0, 0, 1, 0x68};
        writeBeLong(stream, 1L << 62); // config flag, pts 0
        writeBeInt(stream, config.length);
        stream.write(config);
        byte[] keyFrame = {0, 0, 0, 1, 0x65, 1, 2, 3};
        writeBeLong(stream, (1L << 61) | 123456L); // keyframe + pts
        writeBeInt(stream, keyFrame.length);
        stream.write(keyFrame);
        byte[] frame = {0, 0, 0, 1, 0x41, 9};
        writeBeLong(stream, 156789L);
        writeBeInt(stream, frame.length);
        stream.write(frame);

        final java.util.List<String> events = new java.util.ArrayList<>();
        ScrcpyProtocol.VideoParser parser = new ScrcpyProtocol.VideoParser(
                true, true, new ScrcpyProtocol.VideoListener() {
            @Override public void onDummyByte() { events.add("dummy"); }
            @Override public void onSession(int w, int h) {
                events.add("session " + w + "x" + h);
            }
            @Override public void onPacket(boolean cfg, boolean keyFrame,
                                           long pts, byte[] data) {
                events.add("packet cfg=" + cfg + " key=" + keyFrame
                        + " pts=" + pts + " len=" + data.length);
            }
        });
        byte[] all = stream.toByteArray();
        for (int i = 0; i < all.length; i += 7) {
            parser.feed(Arrays.copyOfRange(all, i, Math.min(all.length, i + 7)));
        }
        check(events.equals(Arrays.asList(
                "dummy", "session 1280x720",
                "packet cfg=true key=false pts=0 len=10",
                "packet cfg=false key=true pts=123456 len=8",
                "packet cfg=false key=false pts=156789 len=6")),
                "video parser events: " + events);

        // 7. Device message parser: clipboard + ack + uhid output
        ByteArrayOutputStream dev = new ByteArrayOutputStream();
        dev.write(0);
        writeBeInt(dev, 4);
        dev.write("halo".getBytes("UTF-8"));
        dev.write(1);
        writeBeLong(dev, 42L);
        dev.write(2);
        dev.write(0); dev.write(7); // id
        dev.write(0); dev.write(3); // length
        dev.write(new byte[]{1, 2, 3});
        final java.util.List<String> clips = new java.util.ArrayList<>();
        ScrcpyProtocol.DeviceMessageParser devParser =
                new ScrcpyProtocol.DeviceMessageParser(clips::add);
        byte[] devAll = dev.toByteArray();
        for (int i = 0; i < devAll.length; i += 3) {
            devParser.feed(Arrays.copyOfRange(devAll, i,
                    Math.min(devAll.length, i + 3)));
        }
        check(clips.equals(Arrays.asList("halo")), "device clipboard parsed");

        System.out.println("ALL TESTS PASS");
    }

    static void writeBeInt(ByteArrayOutputStream out, int v) {
        out.write((v >>> 24) & 0xff);
        out.write((v >>> 16) & 0xff);
        out.write((v >>> 8) & 0xff);
        out.write(v & 0xff);
    }

    static void writeBeLong(ByteArrayOutputStream out, long v) {
        for (int i = 7; i >= 0; i--) out.write((int) (v >>> (i * 8)) & 0xff);
    }

    static byte[] unsigned(BigInteger v) {
        byte[] b = v.toByteArray();
        int s = 0;
        while (s < b.length - 1 && b[s] == 0) s++;
        return Arrays.copyOfRange(b, s, b.length);
    }
}
