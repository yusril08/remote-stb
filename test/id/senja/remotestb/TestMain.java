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
        System.out.println("ALL TESTS PASS");
    }

    static byte[] unsigned(BigInteger v) {
        byte[] b = v.toByteArray();
        int s = 0;
        while (s < b.length - 1 && b[s] == 0) s++;
        return Arrays.copyOfRange(b, s, b.length);
    }
}
