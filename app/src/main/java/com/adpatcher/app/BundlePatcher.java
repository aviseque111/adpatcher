package com.adpatcher.app;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * Handles APK *bundles* (.apks from bundletool, .xapk, .apkm, or any zip of APKs).
 * Every APK inside is patched and re-signed with the same key (required for split installs);
 * all other files (manifest.json, toc.pb, OBB, icons ...) are copied unchanged, so the result
 * is the same bundle format and still installable.
 */
final class BundlePatcher {
    private BundlePatcher() {}

    enum Type { APK, BUNDLE, AAB, UNKNOWN }

    interface Signer { void sign(File in, File out) throws Exception; }

    static final class Result {
        int apks;
        final ApkPatcher.Stats total = new ApkPatcher.Stats();
    }

    // ------------------------------------------------------------------ detection
    static Type detect(File f) {
        try (ZipFile zf = new ZipFile(f)) {
            boolean hasApk = false;
            Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                String n = en.nextElement().getName();
                if (n.equals("AndroidManifest.xml")) return Type.APK;
                if (n.equals("BundleConfig.pb") || n.equals("base/manifest/AndroidManifest.xml")) return Type.AAB;
                if (!n.endsWith("/") && isApkName(n)) hasApk = true;
            }
            return hasApk ? Type.BUNDLE : Type.UNKNOWN;
        } catch (IOException e) {
            return Type.UNKNOWN;
        }
    }

    static boolean isApkName(String n) {
        return n.toLowerCase(Locale.ROOT).endsWith(".apk");
    }

    // ------------------------------------------------------------------ patching
    static Result patch(File in, File out, Set<String> blocked, File workDir, Signer signer,
                        ApkPatcher.Log log) throws Exception {
        Result res = new Result();
        workDir.mkdirs();
        File tin = new File(workDir, "s_in.apk");
        File tmid = new File(workDir, "s_mid.apk");
        File tsig = new File(workDir, "s_sig.apk");
        byte[] buf = new byte[1 << 16];

        try (ZipFile zf = new ZipFile(in);
             ZipOutputStream zo = new ZipOutputStream(new BufferedOutputStream(
                     new FileOutputStream(out), 1 << 16))) {

            int total = 0;
            for (Enumeration<? extends ZipEntry> en = zf.entries(); en.hasMoreElements(); ) {
                ZipEntry e = en.nextElement();
                if (!e.isDirectory() && isApkName(e.getName())) total++;
            }

            int idx = 0;
            for (Enumeration<? extends ZipEntry> en = zf.entries(); en.hasMoreElements(); ) {
                ZipEntry e = en.nextElement();
                String name = e.getName();

                if (e.isDirectory()) {
                    zo.putNextEntry(new ZipEntry(name));
                    zo.closeEntry();
                    continue;
                }

                if (isApkName(name)) {
                    idx++;
                    log.log("[" + idx + "/" + total + "] " + name);
                    try (InputStream is = zf.getInputStream(e); OutputStream os = new FileOutputStream(tin)) {
                        copy(is, os, buf);
                    }
                    ApkPatcher.Stats st = ApkPatcher.rewrite(tin, tmid, blocked, s -> log.log("    " + s.trim()));
                    tin.delete();
                    signer.sign(tmid, tsig);
                    tmid.delete();
                    res.apks++;
                    res.total.merge(st);

                    CRC32 crc = new CRC32();
                    try (InputStream is = new BufferedInputStream(new FileInputStream(tsig), 1 << 16)) {
                        int k;
                        while ((k = is.read(buf)) > 0) crc.update(buf, 0, k);
                    }
                    ZipEntry ze = new ZipEntry(name);
                    ze.setMethod(ZipEntry.STORED);
                    ze.setSize(tsig.length());
                    ze.setCompressedSize(tsig.length());
                    ze.setCrc(crc.getValue());
                    zo.putNextEntry(ze);
                    try (InputStream is = new FileInputStream(tsig)) {
                        copy(is, zo, buf);
                    }
                    zo.closeEntry();
                    tsig.delete();
                } else {
                    ZipEntry ze = new ZipEntry(name);
                    if (e.getMethod() == ZipEntry.STORED && e.getSize() >= 0) {
                        ze.setMethod(ZipEntry.STORED);
                        ze.setSize(e.getSize());
                        ze.setCompressedSize(e.getSize());
                        ze.setCrc(e.getCrc());
                    } else {
                        ze.setMethod(ZipEntry.DEFLATED);
                    }
                    zo.putNextEntry(ze);
                    try (InputStream is = zf.getInputStream(e)) {
                        copy(is, zo, buf);
                    }
                    zo.closeEntry();
                }
            }
        } finally {
            tin.delete(); tmid.delete(); tsig.delete();
        }
        return res;
    }

    private static void copy(InputStream in, OutputStream out, byte[] buf) throws IOException {
        int k;
        while ((k = in.read(buf)) > 0) out.write(buf, 0, k);
    }

    // ------------------------------------------------------------------ install candidates
    /** The APKs of a bundle that are meant to be installed together (before device filtering). */
    static List<SplitSelector.Cand> candidates(ZipFile zf) throws IOException {
        List<String> apks = new ArrayList<>();
        for (Enumeration<? extends ZipEntry> en = zf.entries(); en.hasMoreElements(); ) {
            ZipEntry e = en.nextElement();
            if (!e.isDirectory() && isApkName(e.getName())) apks.add(e.getName());
        }
        List<SplitSelector.Cand> out = new ArrayList<>();

        // .xapk: manifest.json lists the splits (with ids such as "config.arm64_v8a")
        ZipEntry m = zf.getEntry("manifest.json");
        if (m != null && m.getSize() < (4 << 20)) {
            String json = readString(zf.getInputStream(m));
            for (String[] fi : xapkSplits(json)) {
                String entry = null;
                for (String a : apks) {
                    if (a.equals(fi[0]) || a.endsWith("/" + fi[0])) { entry = a; break; }
                }
                if (entry != null) out.add(new SplitSelector.Cand(entry, fi[1].isEmpty() ? fi[0] : fi[1]));
            }
            if (!out.isEmpty()) return out;
        }

        // .apks (bundletool): installable splits live in splits/ ; standalones/ are full alternatives
        List<String> use = new ArrayList<>();
        for (String a : apks) if (a.startsWith("splits/")) use.add(a);
        if (use.isEmpty()) {
            for (String a : apks) if (!a.startsWith("standalones/") && !a.startsWith("instant/")) use.add(a);
        }
        if (use.isEmpty()) use.addAll(apks);
        for (String a : use) out.add(new SplitSelector.Cand(a, a));
        return out;
    }

    private static final Pattern OBJ = Pattern.compile("\\{[^{}]*\\}");
    private static final Pattern FILE = Pattern.compile("\"file\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"");
    private static final Pattern ID = Pattern.compile("\"id\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"");

    /** {file, id} pairs from the "split_apks" array of an XAPK manifest.json. */
    static List<String[]> xapkSplits(String json) {
        List<String[]> out = new ArrayList<>();
        int k = json.indexOf("\"split_apks\"");
        if (k < 0) return out;
        int a = json.indexOf('[', k);
        if (a < 0) return out;
        int depth = 0, b = -1;
        for (int i = a; i < json.length(); i++) {
            char c = json.charAt(i);
            if (c == '[') depth++;
            else if (c == ']' && --depth == 0) { b = i; break; }
        }
        if (b < 0) return out;
        Matcher o = OBJ.matcher(json.substring(a, b + 1));
        while (o.find()) {
            Matcher f = FILE.matcher(o.group());
            if (!f.find()) continue;
            Matcher d = ID.matcher(o.group());
            out.add(new String[]{unescape(f.group(1)), d.find() ? unescape(d.group(1)) : ""});
        }
        return out;
    }

    private static String unescape(String s) {
        return s.replace("\\/", "/").replace("\\\\", "\\").replace("\\\"", "\"");
    }

    private static String readString(InputStream in) throws IOException {
        try (InputStream i = in) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            copy(i, bo, new byte[8192]);
            return new String(bo.toByteArray(), StandardCharsets.UTF_8);
        }
    }
}
