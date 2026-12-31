package id.senja.remotestb;

import java.math.BigInteger;
import java.security.MessageDigest;
import java.security.interfaces.RSAPublicKey;

/** Pairing secret computation for Android TV Remote v2 (polo pairing). */
final class PairingSecret {
    private PairingSecret() {}

    /**
     * secret = SHA-256(clientModulus || clientExponent || serverModulus ||
     *                  serverExponent || lastTwoBytesOfCode)
     * Modulus/exponent are minimal big-endian byte strings.
     * The first byte of the hash must equal the first byte of the 6-hex-char code.
     *
     * @return the 32-byte secret, or null if the code does not match the hash.
     */
    static byte[] compute(RSAPublicKey clientKey, RSAPublicKey serverKey, String code) throws Exception {
        if (code == null) return null;
        code = code.trim().toUpperCase();
        if (code.length() != 6) return null;
        byte[] codeBytes;
        try {
            codeBytes = new byte[]{
                    (byte) Integer.parseInt(code.substring(0, 2), 16),
                    (byte) Integer.parseInt(code.substring(2, 4), 16),
                    (byte) Integer.parseInt(code.substring(4, 6), 16)};
        } catch (NumberFormatException e) {
            return null;
        }
        MessageDigest h = MessageDigest.getInstance("SHA-256");
        h.update(unsigned(clientKey.getModulus()));
        h.update(unsigned(clientKey.getPublicExponent()));
        h.update(unsigned(serverKey.getModulus()));
        h.update(unsigned(serverKey.getPublicExponent()));
        h.update(codeBytes, 1, 2);
        byte[] hash = h.digest();
        if (hash[0] != codeBytes[0]) return null;
        return hash;
    }

    static byte[] unsigned(BigInteger v) {
        byte[] b = v.toByteArray();
        int start = 0;
        while (start < b.length - 1 && b[start] == 0) start++;
        if (start == 0) return b;
        byte[] out = new byte[b.length - start];
        System.arraycopy(b, start, out, 0, out.length);
        return out;
    }
}
