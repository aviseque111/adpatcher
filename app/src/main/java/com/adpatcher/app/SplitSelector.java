package com.adpatcher.app;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Chooses which APKs of a split bundle to install on THIS device: the base/feature APKs
 * plus one ABI split, one screen-density split and the device-language splits.
 * Pure Java so it can be unit-tested off-device.
 */
final class SplitSelector {
    private SplitSelector() {}

    static final class Cand {
        final String entry;   // zip entry name
        final String label;   // name used for classification (file name or xapk id)
        Cand(String entry, String label) { this.entry = entry; this.label = label; }
    }

    static final class Device {
        final List<String> abis;    // best first, e.g. arm64-v8a, armeabi-v7a, armeabi
        final int dpi;              // e.g. 420
        final List<String> langs;   // e.g. en, bn
        Device(List<String> abis, int dpi, List<String> langs) {
            this.abis = abis; this.dpi = dpi; this.langs = langs;
        }
    }

    private enum K { ABI, DENSITY, LANG, OTHER }

    private static final Pattern ABI = Pattern.compile(
            "(?:^|[._])(arm64_v8a|armeabi_v7a|armeabi|x86_64|x86|mips64|mips|riscv64)$");
    private static final Pattern DENSITY = Pattern.compile(
            "(?:^|[._])(ldpi|mdpi|tvdpi|hdpi|xhdpi|xxhdpi|xxxhdpi|\\d{2,3}dpi)$");
    private static final Pattern LANG = Pattern.compile(
            "(?:^|[._])([a-z]{2})(?:_r?[a-z]{2,3})?$");
    private static final Set<String> ISO = new HashSet<>(Arrays.asList(Locale.getISOLanguages()));

    private static final class C {
        Cand cand; K kind = K.OTHER; String value = "";
    }

    static List<String> choose(List<Cand> all, Device dev) {
        List<C> cs = new ArrayList<>();
        for (Cand c : all) cs.add(classify(c));

        // ABI: keep only the best ABI that the bundle offers
        String abi = null;
        outer:
        for (String d : dev.abis) {
            String dn = d.toLowerCase(Locale.ROOT).replace('-', '_');
            for (C c : cs) if (c.kind == K.ABI && c.value.equals(dn)) { abi = dn; break outer; }
        }

        // density: keep the offered bucket nearest to the device
        String dens = null;
        int bestDiff = Integer.MAX_VALUE, bestVal = -1;
        for (C c : cs) {
            if (c.kind != K.DENSITY) continue;
            int v = densityValue(c.value);
            int diff = Math.abs(v - dev.dpi);
            if (diff < bestDiff || (diff == bestDiff && v > bestVal)) {
                bestDiff = diff; bestVal = v; dens = c.value;
            }
        }

        // language: device languages; else English; else everything
        Set<String> want = new HashSet<>();
        for (String l : dev.langs) want.add(normLang(l));
        boolean anyLangMatch = false, hasEn = false;
        for (C c : cs) {
            if (c.kind != K.LANG) continue;
            if (want.contains(c.value)) anyLangMatch = true;
            if (c.value.equals("en")) hasEn = true;
        }
        if (!anyLangMatch && hasEn) want.add("en");
        boolean keepAllLangs = !anyLangMatch && !hasEn;

        List<String> out = new ArrayList<>();
        for (C c : cs) {
            boolean keep;
            switch (c.kind) {
                case ABI: keep = abi == null || c.value.equals(abi); break;
                case DENSITY: keep = dens == null || c.value.equals(dens); break;
                case LANG: keep = keepAllLangs || want.contains(c.value); break;
                default: keep = true;
            }
            if (keep) out.add(c.cand.entry);
        }
        return out;
    }

    private static C classify(Cand cand) {
        C c = new C();
        c.cand = cand;
        String n = cand.label;
        int slash = n.lastIndexOf('/');
        if (slash >= 0) n = n.substring(slash + 1);
        n = n.toLowerCase(Locale.ROOT);
        if (n.endsWith(".apk")) n = n.substring(0, n.length() - 4);
        n = n.replace('-', '_');

        Matcher m = ABI.matcher(n);
        if (m.find()) { c.kind = K.ABI; c.value = m.group(1); return c; }
        m = DENSITY.matcher(n);
        if (m.find()) { c.kind = K.DENSITY; c.value = m.group(1); return c; }
        m = LANG.matcher(n);
        if (m.find() && (ISO.contains(m.group(1)) || m.group(1).equals("in")
                || m.group(1).equals("iw") || m.group(1).equals("ji"))) {
            c.kind = K.LANG; c.value = normLang(m.group(1));
        }
        return c;
    }

    private static String normLang(String l) {
        l = l.toLowerCase(Locale.ROOT);
        int i = l.indexOf('_');
        if (i < 0) i = l.indexOf('-');
        if (i > 0) l = l.substring(0, i);
        if (l.equals("in")) return "id";
        if (l.equals("iw")) return "he";
        if (l.equals("ji")) return "yi";
        return l;
    }

    private static int densityValue(String d) {
        switch (d) {
            case "ldpi": return 120;
            case "mdpi": return 160;
            case "tvdpi": return 213;
            case "hdpi": return 240;
            case "xhdpi": return 320;
            case "xxhdpi": return 480;
            case "xxxhdpi": return 640;
            default:
                try { return Integer.parseInt(d.replace("dpi", "")); } catch (Exception e) { return 160; }
        }
    }
}
