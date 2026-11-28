package com.adpatcher.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.UriPermission;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.LocaleList;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.text.InputType;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

public class MainActivity extends Activity {
    private static final int REQ_PICK = 42;
    private static final int REQ_FOLDER = 44;
    private static final int PINK = Color.rgb(236, 90, 160);

    private final ExecutorService ex = Executors.newSingleThreadExecutor();
    private final List<String> repoUrls = new ArrayList<>();
    private final Set<String> checked = new LinkedHashSet<>();   // UI thread only
    private List<String> pendingUrls = new ArrayList<>();
    private AdLists lists;
    private SharedPreferences prefs;
    private EditText urlBox, tokenBox;
    private ListView listView;
    private ArrayAdapter<String> adapter;
    private Button selectAllBtn;
    private TextView countView, logView, folderView;
    private ScrollView logScroll;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        lists = new AdLists(getFilesDir());
        prefs = getSharedPreferences("adpatcher", MODE_PRIVATE);

        if (prefs.contains("checked")) {
            checked.addAll(prefs.getStringSet("checked", new HashSet<String>()));
        } else {
            for (String[] r : lists.repos()) checked.add(r[0]);
        }

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(28), dp(16), dp(16));

        TextView title = new TextView(this);
        title.setText("AdPatcher");
        title.setTextSize(26);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(PINK);
        root.addView(title);

        LinearLayout folderRow = new LinearLayout(this);
        folderRow.setOrientation(LinearLayout.HORIZONTAL);
        folderView = new TextView(this);
        folderView.setTextSize(13);
        folderRow.addView(folderView, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        folderRow.addView(button("Change folder", v -> askFolder(false)), new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        root.addView(folderRow);

        urlBox = new EditText(this);
        urlBox.setHint("GitHub ad-block repo link(s)");
        urlBox.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI
                | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        urlBox.setMaxLines(3);
        root.addView(urlBox);

        LinearLayout row1 = new LinearLayout(this);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        row1.addView(button("Add repo(s)", v -> onAdd()), weight());
        selectAllBtn = button("Select all", v -> onSelectAll());
        row1.addView(selectAllBtn, weight());
        root.addView(row1);

        LinearLayout row2 = new LinearLayout(this);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        row2.addView(button("Update selected", v -> onUpdate()), weight());
        row2.addView(button("Remove selected", v -> onRemove()), weight());
        root.addView(row2);

        countView = new TextView(this);
        countView.setPadding(dp(4), dp(8), 0, 0);
        root.addView(countView);

        adapter = new ArrayAdapter<>(this, android.R.layout.simple_list_item_multiple_choice,
                new ArrayList<String>());
        listView = new ListView(this);
        listView.setChoiceMode(ListView.CHOICE_MODE_MULTIPLE);
        listView.setAdapter(adapter);
        listView.setOnItemClickListener((parent, view, pos, id) -> {
            if (pos < 0 || pos >= repoUrls.size()) return;
            String u = repoUrls.get(pos);
            if (listView.isItemChecked(pos)) checked.add(u); else checked.remove(u);
            saveChecked();
            updateCount();
        });
        root.addView(listView, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(170)));

        tokenBox = new EditText(this);
        tokenBox.setHint("GitHub token (optional, avoids rate limits)");
        tokenBox.setSingleLine(true);
        tokenBox.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        tokenBox.setText(prefs.getString("token", ""));
        root.addView(tokenBox);

        LinearLayout row3 = new LinearLayout(this);
        row3.setOrientation(LinearLayout.HORIZONTAL);
        row3.addView(button("Patch APK / bundle", v -> pick()), weight());
        row3.addView(button("Install last result", v -> onInstallLast()), weight());
        root.addView(row3);

        logView = new TextView(this);
        logView.setTextIsSelectable(true);
        logView.setTextSize(12);
        logScroll = new ScrollView(this);
        logScroll.addView(logView);
        root.addView(logScroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(root);
        InstallReceiver.listener = this::log;
        refresh();
        log("Tick the repos to use, then patch an .apk, .apks, .xapk or .apkm file.");

        updateFolderLabel();
        ex.execute(this::cleanCache);
        if (!hasSaveFolder()) askFolder(true);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        InstallReceiver.listener = null;
    }

    // ------------------------------------------------------------------ UI helpers
    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private LinearLayout.LayoutParams weight() {
        return new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
    }

    private Button button(String text, View.OnClickListener l) {
        Button btn = new Button(this);
        btn.setText(text);
        btn.setAllCaps(false);
        btn.setTextColor(Color.WHITE);
        btn.setBackgroundTintList(ColorStateList.valueOf(PINK));
        btn.setOnClickListener(l);
        return btn;
    }

    private void log(String s) {
        runOnUiThread(() -> {
            logView.append(s + "\n");
            logScroll.post(() -> logScroll.fullScroll(View.FOCUS_DOWN));
        });
    }

    private void saveChecked() {
        prefs.edit().putStringSet("checked", new HashSet<>(checked)).apply();
    }

    private void updateCount() {
        int n = 0;
        for (String u : repoUrls) if (checked.contains(u)) n++;
        countView.setText(n + " of " + repoUrls.size() + " repos selected");
        selectAllBtn.setText(!repoUrls.isEmpty() && n == repoUrls.size() ? "Select none" : "Select all");
    }

    private void refresh() {
        runOnUiThread(() -> {
            repoUrls.clear();
            adapter.clear();
            for (String[] r : lists.repos()) {
                repoUrls.add(r[0]);
                adapter.add(r[0] + "\n" + r[1] + " domains, " + r[3]);
            }
            checked.retainAll(repoUrls);
            adapter.notifyDataSetChanged();
            for (int i = 0; i < repoUrls.size(); i++) {
                listView.setItemChecked(i, checked.contains(repoUrls.get(i)));
            }
            saveChecked();
            updateCount();
        });
    }

    /** Checked repos, in list order. Call on the UI thread. */
    private List<String> selectedUrls() {
        List<String> out = new ArrayList<>();
        for (String u : repoUrls) if (checked.contains(u)) out.add(u);
        return out;
    }

    private String token() {
        String t = tokenBox.getText().toString().trim();
        prefs.edit().putString("token", t).apply();
        return t;
    }

    // ------------------------------------------------------------------ repo actions
    private void onSelectAll() {
        boolean all = !repoUrls.isEmpty() && selectedUrls().size() == repoUrls.size();
        checked.clear();
        if (!all) checked.addAll(repoUrls);
        for (int i = 0; i < repoUrls.size(); i++) listView.setItemChecked(i, !all);
        saveChecked();
        updateCount();
    }

    private void onAdd() {
        final String text = urlBox.getText().toString().trim();
        if (text.isEmpty()) return;
        final String tok = token();
        urlBox.setText("");
        final List<String> urls = new ArrayList<>();
        for (String u : text.split("[\\s,]+")) if (!u.isEmpty()) urls.add(u);
        ex.execute(() -> {
            for (String u : urls) {
                try {
                    lists.addRepo(u, tok, this::log);
                    final String added = u;
                    runOnUiThread(() -> { checked.add(added); });
                } catch (Exception e) {
                    log("ERROR: " + e.getMessage());
                }
            }
            refresh();
        });
    }

    private void onUpdate() {
        final List<String> urls = selectedUrls();
        if (urls.isEmpty()) { toast("Tick at least one repo first."); return; }
        final String tok = token();
        ex.execute(() -> {
            lists.update(urls, tok, this::log);
            refresh();
        });
    }

    private void onRemove() {
        final List<String> urls = selectedUrls();
        if (urls.isEmpty()) { toast("Tick at least one repo first."); return; }
        ex.execute(() -> {
            try {
                lists.removeRepos(urls);
                log("Removed " + urls.size() + " repo(s).");
            } catch (Exception e) {
                log("ERROR: " + e.getMessage());
            }
            refresh();
        });
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    // ------------------------------------------------------------------ patching
    private void pick() {
        if (!hasSaveFolder()) {
            askFolder(true);
            return;
        }
        pendingUrls = selectedUrls();
        if (pendingUrls.isEmpty()) {
            toast("Tick at least one ad-block repo first.");
            return;
        }
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        startActivityForResult(i, REQ_PICK);
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_PICK && res == RESULT_OK && data != null && data.getData() != null) {
            patch(data.getData(), new ArrayList<>(pendingUrls));
        } else if (req == REQ_FOLDER) {
            if (res == RESULT_OK && data != null && data.getData() != null) {
                onFolderPicked(data.getData());
            } else if (!hasSaveFolder()) {
                log("No save folder chosen yet. Tap \"Change folder\" or start a patch to be asked again.");
            }
        }
    }

    private String displayName(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (i >= 0 && c.getString(i) != null) return c.getString(i);
            }
        } catch (Exception ignored) { }
        return "app.apk";
    }

    private static void deleteChildren(File dir) {
        File[] fs = dir.listFiles();
        if (fs != null) for (File f : fs) { if (f.isDirectory()) deleteChildren(f); f.delete(); }
    }

    private void patch(final Uri uri, final List<String> urls) {
        ex.execute(() -> {
            File in = new File(getCacheDir(), "input.bin");
            File work = new File(getCacheDir(), "work");
            boolean keepOut = false;      // true while the "Install now?" dialog still needs the scratch file
            String summaryText = "";
            try {
                if (!hasSaveFolder()) {
                    log("Choose a save folder first (tap \"Change folder\").");
                    return;
                }
                Set<String> blocked = lists.load(urls);
                if (blocked.isEmpty()) {
                    log("The selected repos have no saved domains. Add or update them first.");
                    return;
                }
                log("Using " + urls.size() + " repo(s), " + blocked.size() + " blocked domains.");

                String disp = displayName(uri);
                log("Copying " + disp + " ...");
                try (InputStream is = getContentResolver().openInputStream(uri);
                     OutputStream os = new FileOutputStream(in)) {
                    byte[] buf = new byte[1 << 16];
                    int k;
                    while ((k = is.read(buf)) > 0) os.write(buf, 0, k);
                }

                BundlePatcher.Type type = BundlePatcher.detect(in);
                if (type == BundlePatcher.Type.AAB) {
                    log("ERROR: .aab files are upload formats and cannot be installed. "
                            + "Convert it to .apks with bundletool first.");
                    return;
                }
                if (type == BundlePatcher.Type.UNKNOWN) {
                    log("ERROR: this is not an APK or an APK bundle.");
                    return;
                }
                boolean bundle = type == BundlePatcher.Type.BUNDLE;

                String base = disp;
                String ext = bundle ? ".apks" : ".apk";
                int dot = disp.lastIndexOf('.');
                if (dot > 0) {
                    String e = disp.substring(dot).toLowerCase(Locale.ROOT);
                    base = disp.substring(0, dot);
                    if (bundle && !e.equals(".apk")) ext = e;
                }
                base = base.replaceAll("[\\\\/:*?\"<>|]", "_");

                // scratch copy only; it is deleted when this run ends. The real result goes to the chosen folder.
                File outDir = new File(getCacheDir(), "out");
                deleteChildren(outDir);
                outDir.mkdirs();
                File out = new File(outDir, base + "_noads" + ext);

                KeyStore ks = KeyStore.getInstance("PKCS12");
                char[] pw = "adpatcher".toCharArray();
                try (InputStream is = getAssets().open("signer.p12")) {
                    ks.load(is, pw);
                }
                String alias = ks.aliases().nextElement();
                final PrivateKey key = (PrivateKey) ks.getKey(alias, pw);
                final X509Certificate cert = (X509Certificate) ks.getCertificate(alias);

                deleteChildren(work);
                work.mkdirs();
                if (!bundle) {
                    log("Patching APK ...");
                    File mid = new File(work, "mid.apk");
                    ApkPatcher.Stats st = ApkPatcher.rewrite(in, mid, blocked, this::log);
                    summaryText = st.summary(1);
                    log("Signing ...");
                    ApkSign.sign(mid, out, key, cert);
                } else {
                    log("Patching bundle (every APK inside) ...");
                    BundlePatcher.Result r = BundlePatcher.patch(in, out, blocked, work,
                            (a, o) -> ApkSign.sign(a, o, key, cert), this::log);
                    summaryText = r.total.summary(r.apks) + "\nBundle rebuilt in its original format.";
                }
                in.delete();
                deleteChildren(work);

                Uri saved = saveToFolder(out);
                prefs.edit().putString("last", saved.toString()).apply();
                final String savedAt = folderLabel() + "/" + displayName(saved);
                log("Saved: " + savedAt);
                log("---- Patching finished ----");
                log(summaryText);
                log("Uninstall the original app first (the signature differs).");

                final File fout = out;
                final String msg = summaryText + "\n\nSaved to:\n" + savedAt
                        + "\n\nUninstall the original app first (the signature differs).";
                keepOut = true;
                runOnUiThread(() -> {
                    try {
                        new AlertDialog.Builder(this)
                                .setTitle("Patching finished")
                                .setMessage(msg)
                                .setCancelable(false)
                                .setPositiveButton("Install now", (d, w) -> ex.execute(() -> {
                                    installFile(fout);
                                    deleteChildren(new File(getCacheDir(), "out"));
                                }))
                                .setNegativeButton("Close", (d, w) -> ex.execute(
                                        () -> deleteChildren(new File(getCacheDir(), "out"))))
                                .show();
                    } catch (Exception e) {
                        ex.execute(() -> {
                            installFile(fout);
                            deleteChildren(new File(getCacheDir(), "out"));
                        });
                    }
                });
            } catch (Throwable t) {
                log("ERROR: " + t);
            } finally {
                in.delete();
                deleteChildren(work);
                if (!keepOut) deleteChildren(new File(getCacheDir(), "out"));
            }
        });
    }

    // ------------------------------------------------------------------ save folder
    private Uri treeUri() {
        String t = prefs.getString("tree", null);
        return t == null ? null : Uri.parse(t);
    }

    /** True when a folder is chosen and we still hold write access to it. */
    private boolean hasSaveFolder() {
        Uri t = treeUri();
        if (t == null) return false;
        for (UriPermission p : getContentResolver().getPersistedUriPermissions()) {
            if (p.getUri().equals(t) && p.isWritePermission()) return true;
        }
        return false;
    }

    private String folderLabel() {
        Uri t = treeUri();
        if (t == null) return "not set";
        try {
            String id = DocumentsContract.getTreeDocumentId(t);
            int c = id.indexOf(':');
            String vol = c > 0 ? id.substring(0, c) : id;
            String path = c >= 0 ? id.substring(c + 1) : "";
            String v = vol.equals("primary") ? "Internal storage" : "SD card/USB (" + vol + ")";
            return path.isEmpty() ? v : v + "/" + path;
        } catch (Exception e) {
            return t.toString();
        }
    }

    private void updateFolderLabel() {
        runOnUiThread(() -> folderView.setText(
                "Save folder: " + (hasSaveFolder() ? folderLabel() : "not set")));
    }

    private void askFolder(boolean firstTime) {
        new AlertDialog.Builder(this)
                .setTitle(firstTime ? "Where should patched apps be saved?" : "Change save folder")
                .setMessage("Pick or create a folder. Patched APKs and bundles are saved only there.\n\n"
                        + "Android does not allow choosing the top-level Download or Android folders, "
                        + "so use \"Create new folder\" inside them.")
                .setCancelable(!firstTime)
                .setPositiveButton("Choose folder", (d, w) -> launchFolderPicker())
                .show();
    }

    private void launchFolderPicker() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
        startActivityForResult(i, REQ_FOLDER);
    }

    private void onFolderPicked(Uri tree) {
        final int rw = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
        try {
            getContentResolver().takePersistableUriPermission(tree, rw);
        } catch (Exception e) {
            toast("Could not keep access to that folder: " + e.getMessage());
            return;
        }
        Uri old = treeUri();
        if (old != null && !old.equals(tree)) {
            try { getContentResolver().releasePersistableUriPermission(old, rw); } catch (Exception ignored) { }
        }
        prefs.edit().putString("tree", tree.toString()).apply();
        updateFolderLabel();
        log("Patched files will be saved to: " + folderLabel());
    }

    /** Copies the finished file into the chosen folder and returns its document Uri. */
    private Uri saveToFolder(File f) throws IOException {
        Uri tree = treeUri();
        if (tree == null) throw new IOException("No save folder chosen.");
        Uri parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree));
        String mime = f.getName().endsWith(".apk")
                ? "application/vnd.android.package-archive" : "application/octet-stream";
        Uri doc = DocumentsContract.createDocument(getContentResolver(), parent, mime, f.getName());
        if (doc == null) throw new IOException("Could not create a file in " + folderLabel());
        try (InputStream is = new FileInputStream(f);
             OutputStream os = getContentResolver().openOutputStream(doc)) {
            if (os == null) throw new IOException("Could not write to " + folderLabel());
            copy(is, os);
        }
        return doc;
    }

    /** Removes scratch files left by an earlier run that was interrupted. */
    private void cleanCache() {
        deleteChildren(getCacheDir());
    }

    private static void copy(InputStream is, OutputStream os) throws IOException {
        byte[] buf = new byte[1 << 16];
        int k;
        while ((k = is.read(buf)) > 0) os.write(buf, 0, k);
    }

    // ------------------------------------------------------------------ installing
    private void onInstallLast() {
        final String s = prefs.getString("last", null);
        if (s == null) {
            toast("Nothing patched yet.");
            return;
        }
        final Uri doc = Uri.parse(s);
        ex.execute(() -> {
            File tmp = new File(getCacheDir(), "last_install.bin");
            try {
                log("Reading the saved file ...");
                try (InputStream is = getContentResolver().openInputStream(doc);
                     OutputStream os = new FileOutputStream(tmp)) {
                    if (is == null) throw new IOException("cannot open it");
                    copy(is, os);
                }
                installFile(tmp);
            } catch (Exception e) {
                log("The last patched file is no longer in " + folderLabel() + " (" + e.getMessage() + ").");
            } finally {
                tmp.delete();
            }
        });
    }

    /** Installs a patched APK, or the matching splits of a patched bundle. Runs off the UI thread. */
    private void installFile(File f) {
        try {
            if (!getPackageManager().canRequestPackageInstalls()) {
                log("Allow AdPatcher to install apps in the screen that just opened, "
                        + "then tap \"Install last result\".");
                runOnUiThread(() -> startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + getPackageName())).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)));
                return;
            }
            BundlePatcher.Type t = BundlePatcher.detect(f);
            if (t == BundlePatcher.Type.APK) {
                log("Installing " + f.getName() + " ...");
                Installer.install(this, Collections.singletonList(filePart(f)));
            } else if (t == BundlePatcher.Type.BUNDLE) {
                try (ZipFile zf = new ZipFile(f)) {
                    List<SplitSelector.Cand> cands = BundlePatcher.candidates(zf);
                    List<String> chosen = SplitSelector.choose(cands, deviceInfo());
                    if (chosen.isEmpty()) throw new IOException("No installable APKs in the bundle.");
                    log("Installing " + chosen.size() + " of " + cands.size() + " APKs for this device:");
                    List<Installer.Part> parts = new ArrayList<>();
                    for (String name : chosen) {
                        log("  " + name);
                        parts.add(zipPart(zf, zf.getEntry(name)));
                    }
                    Installer.install(this, parts);
                }
            } else {
                log("ERROR: the patched file is not installable.");
            }
        } catch (Throwable e) {
            log("Install error: " + e);
        }
    }

    private static Installer.Part filePart(final File f) {
        return new Installer.Part() {
            @Override public long size() { return f.length(); }
            @Override public InputStream open() throws IOException { return new FileInputStream(f); }
        };
    }

    private static Installer.Part zipPart(final ZipFile zf, final ZipEntry e) {
        return new Installer.Part() {
            @Override public long size() { return e.getSize(); }
            @Override public InputStream open() throws IOException { return zf.getInputStream(e); }
        };
    }

    private SplitSelector.Device deviceInfo() {
        List<String> abis = new ArrayList<>();
        Collections.addAll(abis, Build.SUPPORTED_ABIS);
        List<String> langs = new ArrayList<>();
        LocaleList ll = getResources().getConfiguration().getLocales();
        for (int i = 0; i < ll.size(); i++) langs.add(ll.get(i).getLanguage());
        if (langs.isEmpty()) langs.add(Locale.getDefault().getLanguage());
        return new SplitSelector.Device(abis, getResources().getDisplayMetrics().densityDpi, langs);
    }
}
