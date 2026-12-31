package id.senja.remotestb;

import android.content.Context;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PrivateKey;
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
 */
final class Identity {
    static final String CLIENT_NAME = "Remote STB";

    private final PrivateKey privateKey;
    private final X509Certificate certificate;

    private Identity(PrivateKey privateKey, X509Certificate certificate) {
        this.privateKey = privateKey;
        this.certificate = certificate;
    }

    PrivateKey privateKey() { return privateKey; }

    RSAPublicKey publicKey() {
        return (RSAPublicKey) certificate.getPublicKey();
    }

    static Identity loadOrCreate(Context ctx) throws Exception {
        File keyFile = new File(ctx.getFilesDir(), "identity.key");
        File certFile = new File(ctx.getFilesDir(), "identity.crt");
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
                return new Identity(key, cert);
            } catch (Exception ignored) {
                // fall through and regenerate (pairing will be needed again)
            }
        }
        KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
        gen.initialize(2048);
        KeyPair pair = gen.generateKeyPair();
        byte[] certDer = CertGen.selfSigned(pair, CLIENT_NAME);
        X509Certificate cert = (X509Certificate) cf.generateCertificate(
                new ByteArrayInputStream(certDer));
        writeAll(keyFile, pair.getPrivate().getEncoded());
        writeAll(certFile, certDer);
        return new Identity(pair.getPrivate(), cert);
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
