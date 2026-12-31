package id.senja.remotestb;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.Signature;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Dependency-free self-signed X.509 certificate generation (DER encoding by hand).
 * Shape mirrors what Android TV Remote clients present: CN + SAN DNS = client name,
 * BasicConstraints CA:TRUE pathlen 0, SHA256withRSA, long validity.
 */
final class CertGen {
    private CertGen() {}

    static byte[] selfSigned(KeyPair keyPair, String commonName) throws Exception {
        byte[] name = name(commonName);
        byte[] algId = seq(concat(oid(new int[]{1, 2, 840, 113549, 1, 1, 11}), new byte[]{0x05, 0x00}));

        long now = System.currentTimeMillis();
        byte[] validity = seq(concat(
                generalizedTime(new Date(now - 24L * 3600 * 1000)),
                generalizedTime(new Date(now + 10L * 365 * 24 * 3600 * 1000))));

        byte[] extensions = tagged(3, seq(concat(
                // BasicConstraints CA:TRUE, pathLen 0 (non-critical)
                seq(concat(oid(new int[]{2, 5, 29, 19}),
                        octetString(seq(concat(
                                new byte[]{0x01, 0x01, (byte) 0xff},
                                integer(BigInteger.ZERO)))))),
                // SubjectAltName dNSName = commonName (non-critical)
                seq(concat(oid(new int[]{2, 5, 29, 17}),
                        octetString(seq(taggedPrimitive(2,
                                commonName.getBytes(StandardCharsets.US_ASCII)))))))));

        byte[] tbs = seq(concat(
                tagged(0, integer(BigInteger.valueOf(2))),          // version v3
                integer(randomSerial()),                            // serial
                algId,
                name,                                               // issuer
                validity,
                name,                                               // subject
                keyPair.getPublic().getEncoded(),                   // SubjectPublicKeyInfo
                extensions));

        Signature sig = Signature.getInstance("SHA256withRSA");
        sig.initSign(keyPair.getPrivate());
        sig.update(tbs);
        byte[] signature = sig.sign();

        byte[] bitString = concat(new byte[]{0x03}, length(signature.length + 1),
                new byte[]{0x00}, signature);
        return seq(concat(tbs, algId, bitString));
    }

    /** Random positive serial: a fixed serial plus a shared CN made every
     *  installation's certificate look like the same client to the TV. */
    private static BigInteger randomSerial() {
        byte[] bytes = new byte[8];
        new java.security.SecureRandom().nextBytes(bytes);
        bytes[0] &= 0x7f; // keep positive
        BigInteger serial = new BigInteger(bytes);
        return serial.signum() == 0 ? BigInteger.ONE : serial;
    }

    private static byte[] name(String cn) {
        byte[] atv = seq(concat(oid(new int[]{2, 5, 4, 3}),
                tlv(0x0c, cn.getBytes(StandardCharsets.UTF_8)))); // UTF8String
        return seq(set(atv));
    }

    private static byte[] generalizedTime(Date d) {
        SimpleDateFormat f = new SimpleDateFormat("yyyyMMddHHmmss'Z'", Locale.US);
        f.setTimeZone(TimeZone.getTimeZone("UTC"));
        return tlv(0x18, f.format(d).getBytes(StandardCharsets.US_ASCII));
    }

    private static byte[] integer(BigInteger v) {
        return tlv(0x02, v.toByteArray());
    }

    private static byte[] octetString(byte[] content) {
        return tlv(0x04, content);
    }

    private static byte[] oid(int[] arcs) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write(arcs[0] * 40 + arcs[1]);
        for (int i = 2; i < arcs.length; i++) {
            int v = arcs[i];
            int[] stack = new int[5];
            int n = 0;
            stack[n++] = v & 0x7f;
            v >>>= 7;
            while (v > 0) {
                stack[n++] = 0x80 | (v & 0x7f);
                v >>>= 7;
            }
            for (int j = n - 1; j >= 0; j--) body.write(stack[j]);
        }
        return tlv(0x06, body.toByteArray());
    }

    private static byte[] seq(byte[] content) {
        return tlv(0x30, content);
    }

    private static byte[] set(byte[] content) {
        return tlv(0x31, content);
    }

    /** Context-specific constructed tag [n]. */
    private static byte[] tagged(int n, byte[] content) {
        return tlv(0xa0 | n, content);
    }

    /** Context-specific primitive tag [n]. */
    private static byte[] taggedPrimitive(int n, byte[] content) {
        return tlv(0x80 | n, content);
    }

    private static byte[] tlv(int tag, byte[] content) {
        return concat(new byte[]{(byte) tag}, length(content.length), content);
    }

    private static byte[] length(int len) {
        if (len < 128) return new byte[]{(byte) len};
        int bytes = 0;
        int tmp = len;
        while (tmp > 0) {
            bytes++;
            tmp >>>= 8;
        }
        byte[] out = new byte[bytes + 1];
        out[0] = (byte) (0x80 | bytes);
        for (int i = bytes; i >= 1; i--) {
            out[i] = (byte) (len & 0xff);
            len >>>= 8;
        }
        return out;
    }

    private static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] p : parts) out.write(p, 0, p.length);
        return out.toByteArray();
    }
}
