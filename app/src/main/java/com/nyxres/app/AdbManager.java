package com.nyxres.app;

import android.content.Context;
import android.os.Build;

import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.cert.X509v3CertificateBuilder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.ContentSigner;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.math.BigInteger;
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

            X500Name name = new X500Name("CN=nyxres");
            Date notBefore = new Date();
            Date notAfter = new Date(System.currentTimeMillis() + 10L * 365 * 86400000L);
            BigInteger serial = BigInteger.valueOf(new Random().nextInt() & Integer.MAX_VALUE);
            X509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(
                    name, serial, notBefore, notAfter, name, publicKey);
            ContentSigner signer = new JcaContentSignerBuilder("SHA512withRSA").build(privateKey);
            certificate = new JcaX509CertificateConverter().getCertificate(builder.build(signer));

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
