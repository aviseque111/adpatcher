package com.adpatcher.app;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.Adler32;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Rewrites an APK so that ad/tracker hostnames inside it stop resolving.
 *
 * Every blocked hostname found in classes*.dex strings and in text assets gets its LAST
 * character changed to a digit (ads.example.com -> ads.example.co0). The TLD can no longer
 * exist, so the lookup fails instantly. Because the length never changes, no DEX offsets move;
 * only the DEX string ordering rule, checksum and SHA-1 need care, and all three are handled.
 *
 * The output zip is re-written with 4-byte (4096 for .so) alignment of stored entries and
 * old signatures removed; ApkSign then signs it (v1+v2+v3).
 */
final class ApkPatcher {
    interface Log { void log(String s); }

    static final class Stats {
        int dexFiles, dexStrings, textFiles, textHits;
        /** Ad links we found but could not change safely (DEX sort-order limitation). */
        int skipped;
        /** Ad hostname -> how many times it was removed. */
        final java.util.Map<String, Integer> domains = new java.util.HashMap<>();

        void add(String host) {
            Integer c = domains.get(host);
            domains.put(host, c == null ? 1 : c + 1);
        }

        int links() {
            int n = 0;
            for (int v : domains.values()) n += v;
            return n;
        }

        void merge(Stats o) {
            dexFiles += o.dexFiles; dexStrings += o.dexStrings;
            textFiles += o.textFiles; textHits += o.textHits; skipped += o.skipped;
            for (java.util.Map.Entry<String, Integer> e : o.domains.entrySet()) {
                Integer c = domains.get(e.getKey());
                domains.put(e.getKey(), (c == null ? 0 : c) + e.getValue());
            }
        }

        /** Human-readable result, several lines. */
        String summary(int apks) {
            StringBuilder sb = new StringBuilder();
            sb.append("Removed ").append(links()).append(" ad link(s) from ")
              .append(apks).append(apks == 1 ? " APK" : " APKs")
              .append(" (").append(domains.size()).append(" unique ad domain(s)).");
            if (!domains.isEmpty()) {
                java.util.List<java.util.Map.Entry<String, Integer>> top = new java.util.ArrayList<>(domains.entrySet());
                java.util.Collections.sort(top, (a, b) -> b.getValue() != a.getValue().intValue()
                        ? b.getValue() - a.getValue() : a.getKey().compareTo(b.getKey()));
                sb.append("\nMost found:");
                for (int i = 0; i < Math.min(10, top.size()); i++) {
                    sb.append("\n  ").append(top.get(i).getKey()).append("  x").append(top.get(i).getValue());
                }
            }
            if (skipped > 0) {
                sb.append("\n").append(skipped).append(" ad link(s) could not be changed safely and were left in place.");
            }
            if (links() == 0 && skipped == 0) {
                sb.append("\nNo known ad domains were found as plain text. The app may hide them "
                        + "(encrypted or downloaded at run time).");
            }
            return sb.toString();
        }
    }

    private static final long MAX_TEXT = 32L << 20;
    private static final Pattern DEX_NAME = Pattern.compile("^classes\\d*\\.dex$");
    private static final Set<String> TEXT_EXT = new HashSet<>(Arrays.asList(
            "json", "js", "html", "htm", "txt", "properties", "cfg", "conf", "yml", "yaml",
            "csv", "xml", "ini", "config"));

    private static final class Rec {
        byte[] name;
        int method;
        long crc, csize, usize, lfhOff;
    }

    // ------------------------------------------------------------------ public entry point
    static Stats rewrite(File in, File out, Set<String> blocked, Log log) throws Exception {
        Stats st = new Stats();
        try (RandomAccessFile src = new RandomAccessFile(in, "r");
             ZipFile zf = new ZipFile(in);
             Out o = new Out(new BufferedOutputStream(new FileOutputStream(out), 1 << 16))) {

            List<Rec> recs = readCentralDirectory(src);
            List<Rec> written = new ArrayList<>();

            for (Rec r : recs) {
                String name = new String(r.name, StandardCharsets.UTF_8);
                if (name.endsWith("/") || isOldSignature(name)) continue;

                boolean dex = DEX_NAME.matcher(name).matches();
                if (dex || textEligible(name, r.usize)) {
                    ZipEntry ze = zf.getEntry(name);
                    if (ze != null) {
                        byte[] data = readAll(zf.getInputStream(ze));
                        int n = 0;
                        if (dex) {
                            n = patchDex(data, blocked, st);
                            if (n > 0) { st.dexFiles++; st.dexStrings += n; }
                        } else if (!looksBinaryXml(data)) {
                            n = patchText(data, blocked, st);
                            if (n > 0) { st.textFiles++; st.textHits += n; }
                        }
                        if (n > 0) {
                            CRC32 crc = new CRC32();
                            crc.update(data);
                            byte[] body = data;
                            int method = 0;
                            if (r.method != 0) {
                                method = 8;
                                ByteArrayOutputStream bo = new ByteArrayOutputStream(data.length / 2 + 64);
                                Deflater df = new Deflater(6, true);
                                try (DeflaterOutputStream d = new DeflaterOutputStream(bo, df)) {
                                    d.write(data);
                                }
                                df.end();
                                body = bo.toByteArray();
                            }
                            written.add(emit(o, r.name, method, crc.getValue(), data.length,
                                    body.length, body, null, 0));
                            log.log("  patched " + name + " (" + n + ")");
                            continue;
                        }
                    }
                }
                // unchanged entry: copy the compressed bytes verbatim
                long dataOff = dataOffset(src, r);
                written.add(emit(o, r.name, r.method, r.crc, r.usize, r.csize, null, src, dataOff));
            }

            // central directory
            long cdStart = o.pos;
            for (Rec r : written) {
                o.le32(0x02014b50);
                o.le16(20); o.le16(20); o.le16(0x0800);
                o.le16(r.method); o.le16(0); o.le16(0x21);
                o.le32((int) r.crc); o.le32((int) r.csize); o.le32((int) r.usize);
                o.le16(r.name.length); o.le16(0); o.le16(0);
                o.le16(0); o.le16(0); o.le32(0);
                o.le32((int) r.lfhOff);
                o.write(r.name, 0, r.name.length);
            }
            long cdSize = o.pos - cdStart;
            if (written.size() > 0xFFFE) throw new IOException("Too many entries");
            o.le32(0x06054b50);
            o.le16(0); o.le16(0);
            o.le16(written.size()); o.le16(written.size());
            o.le32((int) cdSize); o.le32((int) cdStart);
            o.le16(0);
        }
        return st;
    }

    // ------------------------------------------------------------------ DEX
    /** Patches blocked hostnames inside the DEX string pool in place. Returns #strings changed. */
    static int patchDex(byte[] d, Set<String> blocked, Stats st) throws Exception {
        if (d.length < 0x70 || d[0] != 'd' || d[1] != 'e' || d[2] != 'x' || d[3] != '\n') return 0;
        int n = le32(d, 0x38);
        int idsOff = le32(d, 0x3C);
        if (n <= 0 || idsOff <= 0 || (long) idsOff + 4L * n > d.length) return 0;

        int[] start = new int[n];
        String[] s = new String[n];
        boolean[] ascii = new boolean[n];
        for (int i = 0; i < n; i++) {
            int off = le32(d, idsOff + 4 * i);
            if (off <= 0 || off >= d.length) return 0;
            int p = off, shift = 0;
            while (true) {                       // skip ULEB128 utf16 length
                if (p >= d.length) return 0;
                int b = d[p++] & 0xff;
                if ((b & 0x80) == 0) break;
                shift += 7;
                if (shift > 28) return 0;
            }
            int q = p;
            while (q < d.length && d[q] != 0) q++;
            if (q >= d.length) return 0;
            start[i] = p;
            s[i] = mutf8(d, p, q);
            ascii[i] = (q - p) == s[i].length();
        }

        int changed = 0;
        for (int i = 0; i < n; i++) {
            if (!ascii[i] || s[i].length() < 4) continue;
            String cur = s[i];
            Matcher m = HostParser.TOKEN.matcher(cur);
            StringBuilder sb = null;
            List<String> hosts = null;
            while (m.find()) {
                if (HostParser.isBlocked(m.group(), blocked)) {
                    if (sb == null) { sb = new StringBuilder(cur); hosts = new ArrayList<>(); }
                    hosts.add(m.group().toLowerCase(Locale.ROOT));
                    int ix = m.end() - 1;
                    sb.setCharAt(ix, cur.charAt(ix) == '0' ? '1' : '0');
                }
            }
            if (sb == null) continue;
            String t = sb.toString();
            // DEX requires string_ids to stay strictly sorted; skip if the edit would break it.
            if ((i > 0 && s[i - 1].compareTo(t) >= 0) || (i + 1 < n && t.compareTo(s[i + 1]) >= 0)) {
                st.skipped += hosts.size();
                continue;
            }
            for (int k = 0; k < t.length(); k++) d[start[i] + k] = (byte) t.charAt(k);
            s[i] = t;
            for (String h : hosts) st.add(h);
            changed++;
        }

        if (changed > 0) fixDexHeader(d);
        return changed;
    }

    private static void fixDexHeader(byte[] d) throws Exception {
        int size = le32(d, 0x20);
        if (size < 0x70 || size > d.length) size = d.length;
        MessageDigest sha = MessageDigest.getInstance("SHA-1");
        sha.update(d, 32, size - 32);
        System.arraycopy(sha.digest(), 0, d, 12, 20);
        Adler32 a = new Adler32();
        a.update(d, 12, size - 12);
        put32(d, 8, (int) a.getValue());
    }

    /** Decode MUTF-8 into UTF-16 code units (matches DEX's sort order). */
    private static String mutf8(byte[] d, int p, int q) {
        StringBuilder sb = new StringBuilder(q - p);
        while (p < q) {
            int b = d[p++] & 0xff;
            if (b < 0x80) {
                sb.append((char) b);
            } else if ((b & 0xE0) == 0xC0 && p < q) {
                sb.append((char) (((b & 0x1F) << 6) | (d[p++] & 0x3F)));
            } else if ((b & 0xF0) == 0xE0 && p + 1 < q) {
                int b2 = d[p++] & 0x3F, b3 = d[p++] & 0x3F;
                sb.append((char) (((b & 0x0F) << 12) | (b2 << 6) | b3));
            } else {
                sb.append('�');
            }
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------ text files
    static int patchText(byte[] b, Set<String> blocked, Stats st) {
        String s = new String(b, StandardCharsets.ISO_8859_1);
        Matcher m = HostParser.TOKEN.matcher(s);
        int hits = 0;
        while (m.find()) {
            if (HostParser.isBlocked(m.group(), blocked)) {
                int ix = m.end() - 1;
                b[ix] = (byte) (b[ix] == '0' ? '1' : '0');
                st.add(m.group().toLowerCase(Locale.ROOT));
                hits++;
            }
        }
        return hits;
    }

    private static boolean textEligible(String name, long size) {
        if (size <= 0 || size > MAX_TEXT) return false;
        if (name.equals("AndroidManifest.xml") || name.equals("resources.arsc")) return false;
        int dot = name.lastIndexOf('.');
        if (dot < 0) return false;
        return TEXT_EXT.contains(name.substring(dot + 1).toLowerCase(Locale.ROOT));
    }

    private static boolean looksBinaryXml(byte[] b) {
        return b.length > 4 && b[0] == 0x03 && b[1] == 0x00 && b[2] == 0x08 && b[3] == 0x00;
    }

    private static boolean isOldSignature(String n) {
        String u = n.toUpperCase(Locale.ROOT);
        return u.startsWith("META-INF/") && (u.endsWith(".SF") || u.endsWith(".RSA")
                || u.endsWith(".DSA") || u.endsWith(".EC") || u.equals("META-INF/MANIFEST.MF"));
    }

    // ------------------------------------------------------------------ zip plumbing
    private static List<Rec> readCentralDirectory(RandomAccessFile f) throws IOException {
        long len = f.length();
        int max = (int) Math.min(len, 65557);
        byte[] tail = new byte[max];
        f.seek(len - max);
        f.readFully(tail);
        int e = -1;
        for (int i = max - 22; i >= 0; i--) {
            if (le32(tail, i) == 0x06054b50) { e = i; break; }
        }
        if (e < 0) throw new IOException("Not a ZIP/APK file");
        int count = le16(tail, e + 10);
        long cdSize = le32u(tail, e + 12), cdOff = le32u(tail, e + 16);
        if (count == 0xFFFF || cdOff == 0xFFFFFFFFL) throw new IOException("ZIP64 APKs are not supported");
        byte[] cd = new byte[(int) cdSize];
        f.seek(cdOff);
        f.readFully(cd);
        List<Rec> out = new ArrayList<>(count);
        int p = 0;
        for (int i = 0; i < count; i++) {
            if (le32(cd, p) != 0x02014b50) throw new IOException("Corrupt central directory");
            Rec r = new Rec();
            r.method = le16(cd, p + 10);
            r.crc = le32u(cd, p + 16);
            r.csize = le32u(cd, p + 20);
            r.usize = le32u(cd, p + 24);
            int nl = le16(cd, p + 28), el = le16(cd, p + 30), cl = le16(cd, p + 32);
            r.lfhOff = le32u(cd, p + 42);
            r.name = Arrays.copyOfRange(cd, p + 46, p + 46 + nl);
            p += 46 + nl + el + cl;
            out.add(r);
        }
        return out;
    }

    private static long dataOffset(RandomAccessFile f, Rec r) throws IOException {
        byte[] h = new byte[30];
        f.seek(r.lfhOff);
        f.readFully(h);
        if (le32(h, 0) != 0x04034b50) throw new IOException("Corrupt local header");
        return r.lfhOff + 30 + le16(h, 26) + le16(h, 28);
    }

    private static Rec emit(Out o, byte[] name, int method, long crc, long usize, long csize,
                            byte[] mem, RandomAccessFile src, long srcOff) throws IOException {
        Rec r = new Rec();
        r.name = name; r.method = method; r.crc = crc; r.usize = usize; r.csize = csize;
        r.lfhOff = o.pos;
        int pad = 0;
        if (method == 0) {
            int al = endsWithSo(name) ? 4096 : 4;
            pad = (int) ((al - ((o.pos + 30 + name.length) % al)) % al);
        }
        o.le32(0x04034b50);
        o.le16(20); o.le16(0x0800); o.le16(method);
        o.le16(0); o.le16(0x21);
        o.le32((int) crc); o.le32((int) csize); o.le32((int) usize);
        o.le16(name.length); o.le16(pad);
        o.write(name, 0, name.length);
        if (pad > 0) o.write(new byte[pad], 0, pad);
        if (mem != null) {
            o.write(mem, 0, mem.length);
        } else {
            byte[] buf = new byte[1 << 16];
            src.seek(srcOff);
            long left = csize;
            while (left > 0) {
                int k = src.read(buf, 0, (int) Math.min(buf.length, left));
                if (k < 0) throw new IOException("Unexpected end of APK");
                o.write(buf, 0, k);
                left -= k;
            }
        }
        return r;
    }

    private static boolean endsWithSo(byte[] n) {
        return n.length > 3 && n[n.length - 3] == '.' && n[n.length - 2] == 's' && n[n.length - 1] == 'o';
    }

    private static byte[] readAll(InputStream in) throws IOException {
        try (InputStream i = in) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[1 << 16];
            int k;
            while ((k = i.read(buf)) > 0) bo.write(buf, 0, k);
            return bo.toByteArray();
        }
    }

    private static final class Out implements AutoCloseable {
        final OutputStream o;
        long pos;
        Out(OutputStream o) { this.o = o; }
        void write(byte[] b, int off, int len) throws IOException { o.write(b, off, len); pos += len; }
        void le16(int v) throws IOException { o.write(v & 0xff); o.write((v >>> 8) & 0xff); pos += 2; }
        void le32(int v) throws IOException { le16(v & 0xffff); le16(v >>> 16); }
        @Override public void close() throws IOException { o.close(); }
    }

    // ------------------------------------------------------------------ little-endian helpers
    static int le16(byte[] b, int p) { return (b[p] & 0xff) | ((b[p + 1] & 0xff) << 8); }
    static int le32(byte[] b, int p) { return le16(b, p) | (le16(b, p + 2) << 16); }
    static long le32u(byte[] b, int p) { return le32(b, p) & 0xFFFFFFFFL; }
    static void put32(byte[] b, int p, int v) {
        b[p] = (byte) v; b[p + 1] = (byte) (v >>> 8); b[p + 2] = (byte) (v >>> 16); b[p + 3] = (byte) (v >>> 24);
    }
}
