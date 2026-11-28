package com.adpatcher.app;

import com.android.apksig.ApkSigner;

import java.io.File;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.Collections;

/** Signs an APK (v1 + v2 + v3) with the key bundled in assets/signer.p12. */
final class ApkSign {
    private ApkSign() {}

    static void sign(File in, File out, PrivateKey key, X509Certificate cert) throws Exception {
        if (out.exists() && !out.delete()) throw new java.io.IOException("Cannot overwrite " + out);
        ApkSigner.SignerConfig cfg = new ApkSigner.SignerConfig.Builder(
                "adpatcher", key, Collections.singletonList(cert)).build();
        new ApkSigner.Builder(Collections.singletonList(cfg))
                .setInputApk(in)
                .setOutputApk(out)
                .setMinSdkVersion(26)
                .setV1SigningEnabled(true)
                .setV2SigningEnabled(true)
                .setV3SigningEnabled(true)
                .build()
                .sign();
    }
}
