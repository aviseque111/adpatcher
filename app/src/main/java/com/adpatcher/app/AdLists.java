package com.adpatcher.app;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;

/** Stores the user's ad-block GitHub repos and the domain lists downloaded from them. */
final class AdLists {
    interface Log { void log(String s); }

    private static final int MAX_FILES_PER_REPO = 60;
    private static final long MAX_FILE_BYTES = 30L << 20;
    private static final Set<String> LIST_EXT = new HashSet<>(java.util.Arrays.asList(
            "txt", "hosts", "list", "conf", ""));

    private final File dir;
    private final File reposFile;

    AdLists(File base) {
        dir = new File(base, "lists");
        dir.mkdirs();
        reposFile = new File(base, "repos.tsv");
    }

    // ------------------------------------------------------------------ repo records
    /** Each entry: {url, domainCount, fileCount, updated}. */
    synchronized List<String[]> repos() {
        List<String[]> out = new ArrayList<>();
        if (!reposFile.exists()) return out;
        try (BufferedReader r = new BufferedReader(new InputStreamReader(
                new FileInputStream(reposFile), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                String[] p = line.split("\t");
                if (p.length >= 4) out.add(p);
            }
        } catch (IOException ignored) { }
        return out;
    }

    private synchronized void writeRepos(List<String[]> list) throws IOException {
        StringBuilder sb = new StringBuilder();
        for (String[] p : list) sb.append(String.join("\t", p)).append('\n');
        try (FileOutputStream o = new FileOutputStream(reposFile)) {
            o.write(sb.toString().getBytes(StandardCharsets.UTF_8));
        }
    }

    private File listFile(String url) {
        String safe = url.replaceAll("[^A-Za-z0-9._-]+", "_");
        if (safe.length() > 80) safe = safe.substring(0, 80);
        return new File(dir, safe + "_" + Integer.toHexString(url.hashCode()) + ".txt");
    }

    // ------------------------------------------------------------------ public operations
    /** Domains of the given repos only (their saved lists). */
    synchronized Set<String> load(java.util.Collection<String> urls) {
        Set<String> all = new HashSet<>();
        List<File> files = new ArrayList<>();
        for (String u : urls) files.add(listFile(u));
        for (File f : files) {
            if (!f.exists()) continue;
            try (BufferedReader r = new BufferedReader(new InputStreamReader(
                    new FileInputStream(f), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    line = line.trim();
                    if (!line.isEmpty()) all.add(line);
                }
            } catch (IOException ignored) { }
        }
        return all;
    }

    void addRepo(String url, String token, Log log) throws Exception {
        url = url.trim();
        log.log("Fetching " + url + " ...");
        int[] filesUsed = new int[1];
        Set<String> domains = fetch(url, token, log, filesUsed);
        if (domains.isEmpty()) throw new IOException("No ad-block domains found in that repo/link.");

        try (FileOutputStream o = new FileOutputStream(listFile(url))) {
            o.write(String.join("\n", new TreeSet<>(domains)).getBytes(StandardCharsets.UTF_8));
        }
        String when = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(new Date());
        synchronized (this) {
            List<String[]> list = repos();
            for (int i = list.size() - 1; i >= 0; i--) if (list.get(i)[0].equals(url)) list.remove(i);
            list.add(new String[]{url, String.valueOf(domains.size()), String.valueOf(filesUsed[0]), when});
            writeRepos(list);
        }
        log.log("Saved " + domains.size() + " domains from " + filesUsed[0] + " file(s).");
    }

    synchronized void removeRepos(java.util.Collection<String> urls) throws IOException {
        List<String[]> list = repos();
        for (int i = list.size() - 1; i >= 0; i--) if (urls.contains(list.get(i)[0])) list.remove(i);
        writeRepos(list);
        for (String u : urls) listFile(u).delete();
    }

    void update(java.util.Collection<String> urls, String token, Log log) {
        for (String u : urls) {
            try {
                addRepo(u, token, log);
            } catch (Exception e) {
                log.log("  failed " + u + ": " + e.getMessage());
            }
        }
    }

    // ------------------------------------------------------------------ GitHub fetching
    private Set<String> fetch(String url, String token, Log log, int[] filesUsed) throws Exception {
        String[] g = HostParser.parseGithubUrl(url);
        String owner = g[0], repo = g[1], branch = g[2], sub = g[3], single = g[4];

        if (branch == null) {
            JSONObject info = new JSONObject(new String(
                    get("https://api.github.com/repos/" + owner + "/" + repo, token), StandardCharsets.UTF_8));
            branch = info.optString("default_branch", "main");
        }

        List<String> paths = new ArrayList<>();
        if (single != null) {
            paths.add(single);
        } else {
            JSONObject tree = new JSONObject(new String(get("https://api.github.com/repos/" + owner
                    + "/" + repo + "/git/trees/" + branch + "?recursive=1", token), StandardCharsets.UTF_8));
            JSONArray arr = tree.optJSONArray("tree");
            if (arr != null) {
                for (int i = 0; i < arr.length() && paths.size() < MAX_FILES_PER_REPO; i++) {
                    JSONObject e = arr.getJSONObject(i);
                    if (!"blob".equals(e.optString("type"))) continue;
                    String p = e.getString("path");
                    String name = p.substring(p.lastIndexOf('/') + 1);
                    int dot = name.lastIndexOf('.');
                    String ext = dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
                    if (sub != null && !p.startsWith(sub.replaceAll("/+$", "") + "/") && !p.equals(sub)) continue;
                    if (p.startsWith(".github/") || !LIST_EXT.contains(ext)) continue;
                    if (name.matches("(?i).*(readme|license|licence|changelog|contributing|authors).*")) continue;
                    if (e.optLong("size", 0) > MAX_FILE_BYTES) continue;
                    paths.add(p);
                }
            }
        }

        Set<String> domains = new HashSet<>();
        for (String p : paths) {
            String raw = "https://raw.githubusercontent.com/" + owner + "/" + repo + "/" + branch + "/" + p;
            try {
                byte[] bytes = get(raw, token);
                int found = 0;
                try (BufferedReader r = new BufferedReader(new InputStreamReader(
                        new ByteArrayInputStream(bytes), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = r.readLine()) != null) {
                        String d = HostParser.parseLine(line);
                        if (d != null) { domains.add(d); found++; }
                    }
                }
                if (found > 0) {
                    filesUsed[0]++;
                    log.log("  " + p + ": " + found + " domains");
                }
            } catch (IOException e) {
                log.log("  skipped " + p + ": " + e.getMessage());
            }
        }
        return domains;
    }

    private static byte[] get(String u, String token) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(u).openConnection();
        c.setConnectTimeout(30000);
        c.setReadTimeout(60000);
        c.setRequestProperty("User-Agent", "AdPatcher/1.0");
        if (token != null && !token.trim().isEmpty()) {
            c.setRequestProperty("Authorization", "Bearer " + token.trim());
        }
        int code = c.getResponseCode();
        if (code >= 400) {
            throw new IOException("HTTP " + code + " for " + u
                    + (code == 403 || code == 429 ? " (rate limited? add a GitHub token)" : ""));
        }
        try (InputStream in = c.getInputStream()) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[1 << 16];
            int k;
            while ((k = in.read(buf)) > 0) bo.write(buf, 0, k);
            return bo.toByteArray();
        }
    }
}
