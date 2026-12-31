package id.senja.remotestb;

import android.content.Context;
import android.os.Build;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * Persistent client identity: one RSA keypair + self-signed certificate stored in
 * app-private storage. The TV remembers this certificate after pairing, so the
 * same identity must be reused for every connection.
 *
 * The client name (pairing client_name and the certificate CN/SAN) MUST be
 * unique per installation: the Android TV remote service keeps one pairing
 * per certificate subject, so two phones both presenting CN "Remote STB"
 * overwrite each other's pairing and the loser has to pair again. The name
 * therefore carries the device model plus a random suffix, persisted in
 * identity.name so it stays stable across updates.
 */
final class Identity {
    private final String clientName;
    private final PrivateKey privateKey;
    private final X509Certificate certificate;

    private Identity(String clientName, PrivateKey privateKey, X509Certificate certificate) {
        this.clientName = clientName;
        this.privateKey = privateKey;
        this.certificate = certificate;
    }

    String clientName() { return clientName; }

    PrivateKey privateKey() { return privateKey; }

    RSAPublicKey publicKey() {
        return (RSAPublicKey) certificate.getPublicKey();
    }

    static Identity loadOrCreate(Context ctx) throws Exception {
        File keyFile = new File(ctx.getFilesDir(), "identity.key");
        File certFile = new File(ctx.getFilesDir(), "identity.crt");
        File nameFile = new File(ctx.getFilesDir(), "identity.name");
        String clientName = readClientName(nameFile);
        if (clientName == null) {
            clientName = generateClientName();
            writeAll(nameFile, clientName.getBytes("UTF-8"));
        }
        CertificateFactory cf = CertificateFactory.getInstance("X.509");
        if (keyFile.exists() && certFile.exists()) {
            try {
                byte[] keyBytes = readAll(keyFile);
                PrivateKey key = KeyFactory.getInstance("RSA")
                        .generatePrivate(new PKCS8EncodedKeySpec(keyBytes));
                X509Certificate cert;
                try (FileInputStream in = new FileInputStream(certFile)) {
                    cert = (X509Certificate) cf.generateCertificate(in);
                }
                if (!certSubjectIs(cert, clientName)) {
                    // Legacy certificate with the shared CN "Remote STB":
                    // re-issue from the SAME keypair under the unique name.
                    // Keeping the keypair preserves the ADB authorization on
                    // the STB; only the TV-remote pairing must be redone once,
                    // because the TV stored it under the old shared subject.
                    KeyPair pair = new KeyPair(cert.getPublicKey(), key);
                    byte[] certDer = CertGen.selfSigned(pair, clientName);
                    cert = (X509Certificate) cf.generateCertificate(
                            new ByteArrayInputStream(certDer));
                    writeAll(certFile, certDer);
                }
                return new Identity(clientName, key, cert);
            } catch (Exception ignored) {
                // fall through and regenerate (pairing will be needed again)
            }
        }
        KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
        gen.initialize(2048);
        KeyPair pair = gen.generateKeyPair();
        byte[] certDer = CertGen.selfSigned(pair, clientName);
        X509Certificate cert = (X509Certificate) cf.generateCertificate(
                new ByteArrayInputStream(certDer));
        writeAll(keyFile, pair.getPrivate().getEncoded());
        writeAll(certFile, certDer);
        return new Identity(clientName, pair.getPrivate(), cert);
    }

    private static String readClientName(File nameFile) {
        try {
            if (!nameFile.exists()) return null;
            String name = new String(readAll(nameFile), "UTF-8").trim();
            return name.matches("[A-Za-z0-9][A-Za-z0-9-]{2,63}") ? name : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** e.g. "RemoteSTB-HONOR-PTP-N49-3f9a1c" — model for humans, random
     *  suffix so even two identical phones get different pairings. */
    private static String generateClientName() {
        String model = sanitize(Build.MANUFACTURER) + "-" + sanitize(Build.MODEL);
        if (model.length() > 32) model = model.substring(0, 32);
        byte[] rand = new byte[3];
        new SecureRandom().nextBytes(rand);
        StringBuilder suffix = new StringBuilder();
        for (byte b : rand) suffix.append(String.format("%02x", b));
        return "RemoteSTB-" + model + "-" + suffix;
    }

    private static String sanitize(String s) {
        if (s == null) return "phone";
        String clean = s.replaceAll("[^A-Za-z0-9]+", "-")
                .replaceAll("^-+|-+$", "");
        return clean.isEmpty() ? "phone" : clean;
    }

    private static boolean certSubjectIs(X509Certificate cert, String clientName) {
        String dn = cert.getSubjectX500Principal().getName();
        return dn.equals("CN=" + clientName);
    }

    /** TLS context presenting our client certificate; server cert is not verified
     *  (the TV uses a self-signed cert; pairing binds trust to our certificate). */
    SSLContext sslContext() throws Exception {
        KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
        ks.load(null, null);
        ks.setKeyEntry("client", privateKey, new char[0], new Certificate[]{certificate});
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(
                KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, new char[0]);
        TrustManager[] trustAll = {new X509TrustManager() {
            public void checkClientTrusted(X509Certificate[] chain, String authType) {}
            public void checkServerTrusted(X509Certificate[] chain, String authType) {}
            public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
        }};
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(kmf.getKeyManagers(), trustAll, null);
        return ctx;
    }

    private static byte[] readAll(File f) throws Exception {
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[(int) f.length()];
            int read = 0;
            while (read < buf.length) {
                int n = in.read(buf, read, buf.length - read);
                if (n < 0) break;
                read += n;
            }
            return buf;
        }
    }

    private static void writeAll(File f, byte[] data) throws Exception {
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(data);
        }
    }
}
