package com.adpatcher.app;

import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Pure-Java helpers: parse ad-list lines, parse GitHub links, match hostnames. */
final class HostParser {
    private HostParser() {}

    static final Pattern DOMAIN = Pattern.compile(
            "^(?=.{4,253}$)([a-z0-9_]([a-z0-9_-]{0,61}[a-z0-9_])?\\.)+[a-z]{2,24}$");

    /** Hostname-looking token (linear time, safe on big files). */
    static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_-]+(?:\\.[A-Za-z0-9_-]+)+");

    private static final Pattern RAW = Pattern.compile(
            "^https?://raw\\.githubusercontent\\.com/([^/]+)/([^/]+)/([^/]+)/(.+)$");
    private static final Pattern REPO = Pattern.compile(
            "^https?://github\\.com/([^/\\s]+)/([^/\\s#?]+?)(?:\\.git)?"
                    + "(?:/(?:tree|blob)/([^/\\s]+)(?:/(.*))?)?/?$");
    private static final Pattern SHORT = Pattern.compile("^([\\w.-]+)/([\\w.-]+)$");

    /** Returns a blockable domain from a hosts / adblock / plain list line, or null. */
    static String parseLine(String line) {
        line = line.trim();
        if (line.isEmpty()) return null;
        char c = line.charAt(0);
        if (c == '#' || c == '!' || c == '[' || c == ';' || line.startsWith("@@")
                || line.contains("##") || line.contains("#@#")) return null;
        int h = line.indexOf('#');
        if (h >= 0) line = line.substring(0, h).trim();

        if (line.startsWith("||")) {
            line = line.substring(2);
            int i = line.indexOf('^');
            if (i >= 0) line = line.substring(0, i);
            i = line.indexOf('$');
            if (i >= 0) line = line.substring(0, i);
        } else {
            String[] p = line.split("\\s+");
            if (p.length >= 2 && (p[0].equals("0.0.0.0") || p[0].equals("127.0.0.1")
                    || p[0].equals("::1") || p[0].equals("::") || p[0].equals("0"))) {
                line = p[1];
            } else if (p.length == 1) {
                line = p[0];
            } else {
                return null;
            }
        }
        line = line.toLowerCase(Locale.ROOT).replaceAll("^\\.+|\\.+$", "");
        if (line.contains("/") || line.contains("*") || line.contains(":")) return null;
        if (line.equals("localhost") || line.equals("localhost.localdomain")
                || line.equals("local") || line.equals("broadcasthost")) return null;
        return DOMAIN.matcher(line).matches() ? line : null;
    }

    /** {owner, repo, branch|null, subpath|null, singleRawFile|null} */
    static String[] parseGithubUrl(String url) {
        url = url.trim();
        Matcher m = RAW.matcher(url);
        if (m.matches()) return new String[]{m.group(1), m.group(2), m.group(3), null, m.group(4)};
        m = REPO.matcher(url);
        if (m.matches()) {
            String sub = m.group(4);
            if (sub != null && sub.isEmpty()) sub = null;
            return new String[]{m.group(1), m.group(2), m.group(3), sub, null};
        }
        m = SHORT.matcher(url);
        if (m.matches()) return new String[]{m.group(1), m.group(2), null, null, null};
        throw new IllegalArgumentException("Not a GitHub repo link: " + url);
    }

    /** a.b.c.com is blocked if a.b.c.com, b.c.com or c.com is in the set. */
    static boolean isBlocked(String host, Set<String> blocked) {
        String[] parts = host.toLowerCase(Locale.ROOT).split("\\.");
        for (int i = 0; i < parts.length - 1; i++) {
            StringBuilder sb = new StringBuilder();
            for (int j = i; j < parts.length; j++) {
                if (j > i) sb.append('.');
                sb.append(parts[j]);
            }
            if (blocked.contains(sb.toString())) return true;
        }
        return false;
    }
}
