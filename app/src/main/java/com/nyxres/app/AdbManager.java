package com.nyxres.app;

import android.content.Context;
import android.os.Build;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Date;
import java.util.Random;

import io.github.muntashirakon.adb.AbsAdbConnectionManager;
import io.github.muntashirakon.adb.AdbStream;
import sun.security.x509.AlgorithmId;
import sun.security.x509.CertificateAlgorithmId;
import sun.security.x509.CertificateExtensions;
import sun.security.x509.CertificateIssuerName;
import sun.security.x509.CertificateSerialNumber;
import sun.security.x509.CertificateSubjectName;
import sun.security.x509.CertificateValidity;
import sun.security.x509.CertificateVersion;
import sun.security.x509.CertificateX509Key;
import sun.security.x509.KeyIdentifier;
import sun.security.x509.PrivateKeyUsageExtension;
import sun.security.x509.SubjectKeyIdentifierExtension;
import sun.security.x509.X500Name;
import sun.security.x509.X509CertImpl;
import sun.security.x509.X509CertInfo;

public class AdbManager extends AbsAdbConnectionManager {
    private static AdbManager INSTANCE;

    public static synchronized AdbManager get(Context ctx) throws Exception {
        if (INSTANCE == null) INSTANCE = new AdbManager(ctx.getApplicationContext());
        return INSTANCE;
    }

    private PrivateKey privateKey;
    private Certificate certificate;

    private AdbManager(Context ctx) throws Exception {
        setApi(Build.VERSION.SDK_INT);
        File kf = new File(ctx.getFilesDir(), "adb_key");
        File cf = new File(ctx.getFilesDir(), "adb_cert");
        if (kf.exists() && cf.exists()) {
            try {
                privateKey = KeyFactory.getInstance("RSA")
                        .generatePrivate(new PKCS8EncodedKeySpec(readAll(kf)));
                certificate = CertificateFactory.getInstance("X.509")
                        .generateCertificate(new ByteArrayInputStream(readAll(cf)));
            } catch (Exception e) {
                privateKey = null;
                certificate = null;
            }
        }
        if (privateKey == null || certificate == null) {
            KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
            kpg.initialize(2048, SecureRandom.getInstance("SHA1PRNG"));
            KeyPair kp = kpg.generateKeyPair();
            PublicKey publicKey = kp.getPublic();
            privateKey = kp.getPrivate();
            String subject = "CN=nyxres";
            String algorithmName = "SHA512withRSA";
            long expiryDate = System.currentTimeMillis() + 10L * 365 * 86400000L;
            CertificateExtensions ext = new CertificateExtensions();
            ext.set("SubjectKeyIdentifier", new SubjectKeyIdentifierExtension(
                    new KeyIdentifier(publicKey).getIdentifier()));
            X500Name x500Name = new X500Name(subject);
            Date notBefore = new Date();
            Date notAfter = new Date(expiryDate);
            ext.set("PrivateKeyUsage", new PrivateKeyUsageExtension(notBefore, notAfter));
            CertificateValidity validity = new CertificateValidity(notBefore, notAfter);
            X509CertInfo info = new X509CertInfo();
            info.set("version", new CertificateVersion(2));
            info.set("serialNumber", new CertificateSerialNumber(new Random().nextInt() & Integer.MAX_VALUE));
            info.set("algorithmID", new CertificateAlgorithmId(AlgorithmId.get(algorithmName)));
            info.set("subject", new CertificateSubjectName(x500Name));
            info.set("key", new CertificateX509Key(publicKey));
            info.set("validity", validity);
            info.set("issuer", new CertificateIssuerName(x500Name));
            info.set("extensions", ext);
            X509CertImpl cert = new X509CertImpl(info);
            cert.sign(privateKey, algorithmName);
            certificate = cert;
            writeAll(kf, privateKey.getEncoded());
            writeAll(cf, certificate.getEncoded());
        }
    }

    private static byte[] readAll(File f) throws Exception {
        try (InputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] b = new byte[4096];
            int n;
            while ((n = in.read(b)) != -1) bo.write(b, 0, n);
            return bo.toByteArray();
        }
    }

    private static void writeAll(File f, byte[] data) throws Exception {
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(data);
        }
    }

    @Override
    protected PrivateKey getPrivateKey() {
        return privateKey;
    }

    @Override
    protected Certificate getCertificate() {
        return certificate;
    }

    @Override
    protected String getDeviceName() {
        return "nyxres";
    }

    /** Chạy lệnh shell qua ADB, trả về toàn bộ output. */
    public synchronized String shell(Context ctx, String cmd) throws Exception {
        if (!isConnected()) {
            if (!autoConnect(ctx, 8000)) throw new Exception("Chưa kết nối ADB");
        }
        AdbStream s = openStream("shell:" + cmd);
        try {
            InputStream in = s.openInputStream();
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] b = new byte[4096];
            int n;
            while ((n = in.read(b)) != -1) bo.write(b, 0, n);
            return bo.toString("UTF-8");
        } finally {
            try { s.close(); } catch (Exception ignored) { }
        }
    }
}
