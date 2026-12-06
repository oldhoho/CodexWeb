package com.aishell.codexweb;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.JsResult;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Collections;
import java.util.Set;

public class MainActivity extends Activity {
    // v131: origins the page has explicitly registered for the embedded box
    // console iframe. Only these (plus our own backend) may navigate in-frame.
    private final Set<String> boxOrigins = Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
    private WebView web;
    private View consoleView;
    private ProgressBar progress;
    private TextView logView;
    private TextView consoleStatus;   // v137: status now lives in the console, not a top bar
    private TextView consolePin;
    private final Handler ui = new Handler(Looper.getMainLooper());

    // Android WebView file chooser. We deliberately cancel WebView's own
    // FileList and stage the picked content under filesDir, then expose it to
    // the page in base64 chunks via CXFileBridge. This works on Android 7+
    // without READ_EXTERNAL_STORAGE and avoids content:// fetch failures.
    private static final int REQ_PICK_FILE = 1001;
    private ValueCallback<Uri[]> filePathCallback;
    private final Map<String, File> pendingUploads = new ConcurrentHashMap<>();

    // Stage-2 verification channel: intents carrying content:// URIs write
    // files below filesDir so an automated client can push the runtime.
    static final String EXTRA_KIND = "cx_kind";
    // The foreground-service notification carries this flag so a notification
    // tap can go straight to the Web UI.
    static final String EXTRA_FROM_BACKGROUND = "cx_from_background";
    // v139: only the very first launch shows the console. Afterwards the
    // backend is already known-good, so a launcher tap defaults to Web.
    private static final String PREF_INITIALIZED = "initialized";

    /** Consume the one-time console introduction; true only on the very first run. */
    private boolean firstLaunchAndMark(){
        SharedPreferences sp = getSharedPreferences("cx", MODE_PRIVATE);
        boolean first = !sp.getBoolean(PREF_INITIALIZED, false);
        if (first) sp.edit().putBoolean(PREF_INITIALIZED, true).apply();
        return first;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        SharedPreferences sp = getSharedPreferences("cx", MODE_PRIVATE);
        boolean autostart = sp.getBoolean("autostart", true);
        sp.edit().putInt("boots", sp.getInt("boots", 0) + 1).apply();
        boolean fromBackground = getIntent() != null
                && getIntent().getBooleanExtra(EXTRA_FROM_BACKGROUND, false);
        boolean firstLaunch = firstLaunchAndMark();
        setContentView(buildUi());
        BackendService.setLogSink(this::appendLog);
        if (autostart) BackendService.start(getApplicationContext());
        handleIntent(getIntent());
        // v139: first run explains the two entry points in the console. Every
        // later launch (and notification taps) waits for the backend and then
        // opens the Web UI directly.
        if (fromBackground || !firstLaunch) waitAndOpen(0);
        else showConsole();
    }

    private LinearLayout buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);

        // v137: the old top bar ("端口 8123 · 运行中 · PIN … / 控制台") is
        // removed. It wasted vertical space on every page. The WebView now
        // fills the screen; to reach the console use the sidebar's
        // "退出到控制台" button (CXNative.exitWeb) or the system back key.
        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setMax(100);
        root.addView(progress, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(3)));

        web = new WebView(this);
        configureWeb(web);
        web.setVisibility(View.GONE);
        root.addView(web, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        consoleView = buildConsole();
        consoleView.setVisibility(View.VISIBLE);
        root.addView(consoleView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        refreshStatus();
        ui.postDelayed(this::refreshStatus, 8000);
        return root;
    }

    /**
     * v137: the console is now a launch centre that keeps the two Web ends
     * separate. Old flat button rows, the launch-URL box and the useless
     * "局域网 / 复制凭证 URL" buttons are gone. To open the phone UI tap the
     * first card; to open the box-hosted UI tap the second. Both are real
     * top-level WebView loads, so neither end leaks into the other.
     */
    private View buildConsole() {
        ScrollView outer = new ScrollView(this);
        outer.setBackgroundColor(0xFF0F1115);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(20);
        root.setPadding(pad, dp(28), pad, dp(24));
        outer.addView(root, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // ---- header ----
        TextView brand = new TextView(this);
        brand.setText("Codex Web");
        brand.setTextSize(26);
        brand.setTypeface(Typeface.DEFAULT_BOLD);
        brand.setTextColor(0xFFF2F4F8);
        root.addView(brand);
        TextView sub = new TextView(this);
        sub.setText("本地 AI 工作台 · 选择要进入的终端");
        sub.setTextSize(13);
        sub.setTextColor(0xFF8A93A6);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        subLp.topMargin = dp(2);
        root.addView(sub, subLp);

        // ---- status card ----
        LinearLayout statusCard = card(0xFF1B2029);
        consoleStatus = new TextView(this);
        consoleStatus.setTextSize(15);
        consoleStatus.setTextColor(0xFFE6EAF2);
        statusCard.addView(consoleStatus);
        consolePin = new TextView(this);
        consolePin.setTextSize(12);
        consolePin.setTextColor(0xFF7ED0A6);
        LinearLayout.LayoutParams pinLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pinLp.topMargin = dp(4);
        statusCard.addView(consolePin, pinLp);
        root.addView(statusCard, cardLp(dp(18)));

        // ---- two isolated entry cards ----
        root.addView(sectionLabel("进入终端"), cardLp(dp(20)));

        LinearLayout phoneCard = entryCard("📱", "手机 Web 端",
                "本机 proot 运行 · 对话 / 终端 / 文件 / 手机控制");
        phoneCard.setOnClickListener(v -> openBackend());
        root.addView(phoneCard, cardLp(0));

        LinearLayout boxCard = entryCard("📺", "远程 Web 前端",
                "电视盒自托管 · 盒子 AI / root / UI 动作（需 BoxAgent v135+）");
        boxCard.setOnClickListener(v -> openRemote());
        root.addView(boxCard, cardLp(dp(10)));

        // ---- service controls ----
        root.addView(sectionLabel("服务"), cardLp(dp(20)));
        LinearLayout svc = new LinearLayout(this);
        svc.setOrientation(LinearLayout.HORIZONTAL);
        Button restart = ghostButton("重启服务");
        restart.setOnClickListener(v -> {
            BackendService.stop(getApplicationContext());
            appendLog("后端已停止，正在重启…");
            ui.postDelayed(() -> {
                BackendService.start(getApplicationContext());
                waitAndOpen(0);
            }, 500);
        });
        Button stop = ghostButton("停止服务");
        stop.setOnClickListener(v -> {
            BackendService.stop(getApplicationContext());
            appendLog("后端已停止");
            ui.postDelayed(this::refreshStatus, 600);
        });
        svc.addView(restart, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams stopLp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        stopLp.leftMargin = dp(8);
        svc.addView(stop, stopLp);
        root.addView(svc, cardLp(0));

        // ---- log ----
        root.addView(sectionLabel("运行日志"), cardLp(dp(20)));
        LinearLayout logCard = card(0xFF161A22);
        logView = new TextView(this);
        logView.setTextSize(11);
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setTextColor(0xFF9AA6BB);
        logCard.addView(logView);
        root.addView(logCard, cardLp(0));

        refreshStatus();
        return outer;
    }

    /** A rounded dark card container. */
    private LinearLayout card(int color) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackgroundColor(color);
        c.setPadding(dp(16), dp(14), dp(16), dp(14));
        return c;
    }

    private LinearLayout.LayoutParams cardLp(int topMargin) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = topMargin;
        return lp;
    }

    private TextView sectionLabel(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(12);
        t.setTextColor(0xFF6F7A90);
        return t;
    }

    private Button ghostButton(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(13);
        b.setBackgroundColor(0xFF232A36);
        b.setTextColor(0xFFC9D2E3);
        b.setAllCaps(false);
        return b;
    }

    /** Large tappable entry card: emoji + title + subtitle, chevron on the right. */
    private LinearLayout entryCard(String icon, String title, String desc) {
        LinearLayout c = card(0xFF1B2029);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(android.view.Gravity.CENTER_VERTICAL);
        TextView ic = new TextView(this);
        ic.setText(icon);
        ic.setTextSize(24);
        LinearLayout.LayoutParams icLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        icLp.rightMargin = dp(14);
        row.addView(ic, icLp);
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView t = new TextView(this);
        t.setText(title);
        t.setTextSize(16);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setTextColor(0xFFF2F4F8);
        texts.addView(t);
        TextView d = new TextView(this);
        d.setText(desc);
        d.setTextSize(11);
        d.setTextColor(0xFF8A93A6);
        LinearLayout.LayoutParams dLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dLp.topMargin = dp(3);
        texts.addView(d, dLp);
        row.addView(texts);
        TextView arrow = new TextView(this);
        arrow.setText("›");
        arrow.setTextSize(28);
        arrow.setTextColor(0xFF6F7A90);
        row.addView(arrow);
        c.addView(row);
        return c;
    }

    private void configureWeb(WebView w) {
        WebSettings s = w.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);      // localStorage (session id)
        s.setDatabaseEnabled(true);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setCacheMode(WebSettings.LOAD_NO_CACHE);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        if (android.os.Build.VERSION.SDK_INT >= 21) {
            s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        }
        w.addJavascriptInterface(new FileBridge(), "CXFileBridge");
        w.addJavascriptInterface(new PhoneControlBridge(this), "CXPhoneBridge");
        w.addJavascriptInterface(new NativeBridge(), "CXNative");
        CookieManager.getInstance().setAcceptCookie(true);
        if (android.os.Build.VERSION.SDK_INT >= 21) {
            CookieManager.getInstance().setAcceptThirdPartyCookies(w, false);
        }
        w.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
                Uri u = req.getUrl();
                if (u != null && ("http".equals(u.getScheme()) || "https".equals(u.getScheme()))) {
                    // The file bridge is only safe on our own local origin.
                    // Send external links to the browser instead of loading
                    // them into a WebView that has a JS interface attached.
                    if ("127.0.0.1".equals(u.getHost()) && u.getPort() == 8123) return false;
                    // v131: the embedded box console iframe navigates here. It is
                    // registered explicitly by the page via CXNative.allowBoxOrigin
                    // and normally loads as a subframe (which skips this callback),
                    // but allow it here too so in-frame links keep working.
                    String host = u.getHost();
                    int port = u.getPort();
                    if (host != null && boxOrigins.contains(host + ":" + port)) return false;
                    try { startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (Exception ignored) {}
                    return true;
                }
                return true;
            }
            @Override
            public void onPageFinished(WebView view, String url) {
                // The page script removes ?token= from the URL on load; mirror that
                // here so the address never lingers in WebView history either.
                if (url != null && url.contains("token=")) {
                    String clean = url.replaceFirst("([?&])token=[^&]*&?", "$1");
                    clean = clean.replaceAll("[?&]$", "");
                    view.loadUrl("javascript:history.replaceState(null,'','" + clean + "')");
                }
            }
        });
        w.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onProgressChanged(WebView view, int p) {
                progress.setProgress(p);
                progress.setVisibility(p >= 100 ? View.GONE : View.VISIBLE);
            }
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback,
                                             FileChooserParams params) {
                if (filePathCallback != null) filePathCallback.onReceiveValue(null);
                filePathCallback = callback;
                try {
                    Intent intent = params.createIntent();
                    intent.addCategory(Intent.CATEGORY_OPENABLE);
                    intent.setType("*/*");
                    startActivityForResult(Intent.createChooser(intent, "选择文件"), REQ_PICK_FILE);
                } catch (Exception ex) {
                    if (filePathCallback != null) filePathCallback.onReceiveValue(null);
                    filePathCallback = null;
                    appendLog("file chooser failed: " + ex);
                }
                return true;
            }
            // The page uses window.confirm()/alert() for destructive actions and
            // the "API unreachable, still send?" guard. Without these overrides
            // WebView silently dismisses JS dialogs (confirm -> false), so those
            // actions appear to do nothing. Show real native dialogs instead.
            @Override
            public boolean onJsAlert(WebView view, String url, String message, final JsResult result) {
                new AlertDialog.Builder(MainActivity.this)
                        .setTitle("提示")
                        .setMessage(message)
                        .setPositiveButton("确定", new DialogInterface.OnClickListener() {
                            public void onClick(DialogInterface d, int which) { result.confirm(); }
                        })
                        .setOnCancelListener(new DialogInterface.OnCancelListener() {
                            public void onCancel(DialogInterface d) { result.cancel(); }
                        })
                        .show();
                return true;
            }
            @Override
            public boolean onJsConfirm(WebView view, String url, String message, final JsResult result) {
                new AlertDialog.Builder(MainActivity.this)
                        .setTitle("确认")
                        .setMessage(message)
                        .setPositiveButton("确定", new DialogInterface.OnClickListener() {
                            public void onClick(DialogInterface d, int which) { result.confirm(); }
                        })
                        .setNegativeButton("取消", new DialogInterface.OnClickListener() {
                            public void onClick(DialogInterface d, int which) { result.cancel(); }
                        })
                        .setOnCancelListener(new DialogInterface.OnCancelListener() {
                            public void onCancel(DialogInterface d) { result.cancel(); }
                        })
                        .show();
                return true;
            }
        });
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_PICK_FILE) return;
        ValueCallback<Uri[]> callback = filePathCallback;
        filePathCallback = null;
        if (callback == null) return;
        // Cancel WebView's own FileList: the JS side receives staged files via
        // __cxFileReady() and uploads through the normal /api/files/upload API.
        callback.onReceiveValue(null);
        if (resultCode != RESULT_OK || data == null) return;
        List<Uri> uris = new ArrayList<>();
        ClipData clip = data.getClipData();
        if (clip != null) {
            for (int i = 0; i < clip.getItemCount(); i++) {
                Uri u = clip.getItemAt(i).getUri();
                if (u != null) uris.add(u);
            }
        } else if (data.getData() != null) {
            uris.add(data.getData());
        }
        for (Uri u : uris) stageUpload(u);
    }

    private void stageUpload(Uri uri) {
        new Thread(() -> {
            File dst = null;
            try {
                String name = uri.getLastPathSegment();
                if (name == null || name.isEmpty()) name = "file";
                name = safeName(name);
                File dir = new File(getFilesDir(), "uploads");
                if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("mkdir failed");
                dst = File.createTempFile("cxup-", "-" + name, dir);
                try (InputStream in = getContentResolver().openInputStream(uri);
                     OutputStream out = new FileOutputStream(dst)) {
                    if (in == null) throw new IOException("cannot open " + uri);
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                }
                final String id = UUID.randomUUID().toString().replace("-", "");
                final String fname = name;
                pendingUploads.put(id, dst);
                ui.post(() -> web.evaluateJavascript(
                        "window.__cxFileReady && window.__cxFileReady("
                                + JSONObject.quote(id) + "," + JSONObject.quote(fname) + ")", null));
                appendLog("staged upload " + name + " " + dst.length() + "B");
            } catch (Exception ex) {
                if (dst != null) dst.delete();
                final String msg = ex.getMessage() == null ? ex.toString() : ex.getMessage();
                appendLog("stage upload failed: " + msg);
                ui.post(() -> web.evaluateJavascript(
                        "window.__cxFileError && window.__cxFileError("
                                + JSONObject.quote(msg) + ")", null));
            }
        }).start();
    }

    /** Lets the settings page check / request exemption from Doze on ROMs
     *  that otherwise freeze the background service. */
    public class NativeBridge {
        /** v131: register the box bridge origin so its hosted console iframe can
         *  navigate inside the WebView instead of being sent to the browser. */
        @JavascriptInterface
        public void allowBoxOrigin(String url) {
            try {
                Uri u = Uri.parse(url);
                String host = u.getHost();
                if (host == null) return;
                int port = u.getPort();
                if (port < 0) port = "https".equals(u.getScheme()) ? 443 : 80;
                boxOrigins.add(host + ":" + port);
            } catch (Exception ignored) {}
        }

        /** v134: navigate the main WebView to the box console. A cross-origin
         *  iframe is refused by WebView frame policy on some ROMs; a top-level
         *  document has no framing restriction at all. */
        @JavascriptInterface
        public void openBoxConsole(String url) {
            try {
                Uri u = Uri.parse(url);
                String host = u.getHost();
                if (host == null) return;
                int port = u.getPort();
                if (port < 0) port = "https".equals(u.getScheme()) ? 443 : 80;
                boxOrigins.add(host + ":" + port);
                final String target = url;
                ui.post(() -> web.loadUrl(target));
            } catch (Exception ignored) {}
        }

        /** v134: leave the box console and come back to the phone-side UI. */
        @JavascriptInterface
        public void exitBoxConsole() {
            ui.post(() -> {
                if (web.canGoBack()) web.goBack();
                else showWeb();
            });
        }

        /** v137: sidebar "退出到控制台" — leave any Web view for the console. */
        @JavascriptInterface
        public void exitWeb() {
            ui.post(() -> showConsole());
        }

        /** v137: console "远程 Web 前端" card — start the box end from the page. */
        @JavascriptInterface
        public void openRemote() {
            ui.post(() -> MainActivity.this.openRemote());
        }

        @JavascriptInterface
        public String batteryState() {
            if (android.os.Build.VERSION.SDK_INT < 23) return "unsupported";
            android.os.PowerManager pm = (android.os.PowerManager) getSystemService(POWER_SERVICE);
            return pm.isIgnoringBatteryOptimizations(getPackageName()) ? "ignored" : "optimized";
        }

        @JavascriptInterface
        public void requestBattery() {
            ui.post(() -> {
                if (android.os.Build.VERSION.SDK_INT < 23) return;
                android.os.PowerManager pm = (android.os.PowerManager) getSystemService(POWER_SERVICE);
                if (pm.isIgnoringBatteryOptimizations(getPackageName())) {
                    Toast.makeText(MainActivity.this, "已忽略电池优化", Toast.LENGTH_SHORT).show();
                    return;
                }
                try {
                    Intent i = new Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
                    i.setData(Uri.parse("package:" + getPackageName()));
                    startActivity(i);
                } catch (Exception e) {
                    Toast.makeText(MainActivity.this, "无法打开设置，请手动关闭本应用的电池优化", Toast.LENGTH_LONG).show();
                }
            });
        }

        /** Message action row: short text to the system share sheet. Returns
         *  a real result to the page via window.__cxShareResult so the UI never
         *  claims success before the chooser actually opened. */
        @JavascriptInterface
        public void shareText(final String text) {
            ui.post(() -> {
                try {
                    Intent send = new Intent(Intent.ACTION_SEND);
                    send.setType("text/plain");
                    send.putExtra(Intent.EXTRA_TEXT, text == null ? "" : text);
                    startActivity(Intent.createChooser(send, "分享到"));
                    shareDone(true, "已调起系统分享");
                } catch (Exception e) {
                    shareDone(false, "无法调起系统分享：" + safeMsg(e));
                }
            });
        }

        /** v91: large payloads (diagnostic export) go through a content:// URI
         *  backed by a file under filesDir/exports. A 150+ KB EXTRA_TEXT rides
         *  the Binder transaction and silently fails in many share targets. */
        @JavascriptInterface
        public void shareBundle(final String text) {
            ui.post(() -> {
                OutputStream out = null;
                try {
                    File dir = new File(getFilesDir(), "exports");
                    if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("mkdir exports failed");
                    // keep only the newest 3 exports so the dir cannot grow unbounded
                    File[] old = dir.listFiles((d, n) -> n != null && n.startsWith("diag-") && n.endsWith(".json"));
                    if (old != null) {
                        java.util.Arrays.sort(old, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
                        for (int i = 3; i < old.length; i++) old[i].delete();
                    }
                    String name = "diag-" + System.currentTimeMillis() + ".json";
                    File f = new File(dir, name);
                    out = new FileOutputStream(f);
                    out.write((text == null ? "" : text).getBytes("UTF-8"));
                    out.close();
                    out = null;

                    Intent send = new Intent(Intent.ACTION_SEND);
                    send.setType("application/json");
                    send.putExtra(Intent.EXTRA_STREAM, ExportFileProvider.uriFor(name));
                    send.putExtra(Intent.EXTRA_SUBJECT, "CodexWeb 实机诊断数据");
                    send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    startActivity(Intent.createChooser(send, "分享诊断数据"));
                    shareDone(true, "已调起系统分享（文件 " + (f.length() / 1024) + " KB）");
                    appendLog("share bundle " + name + " " + f.length() + "B");
                } catch (Exception e) {
                    shareDone(false, "无法调起系统分享：" + safeMsg(e));
                    appendLog("share bundle failed: " + safeMsg(e));
                } finally {
                    if (out != null) try { out.close(); } catch (IOException ignored) {}
                }
            });
        }

        private void shareDone(boolean ok, String msg) {
            web.evaluateJavascript("window.__cxShareResult && window.__cxShareResult("
                    + ok + "," + JSONObject.quote(msg) + ")", null);
        }

        private String safeMsg(Exception e) {
            String m = e.getMessage();
            return (m == null || m.isEmpty()) ? e.toString() : m;
        }
    }

    public class FileBridge {
        @JavascriptInterface
        public long size(String id) {
            File f = pendingUploads.get(id);
            return f == null ? 0 : f.length();
        }

        @JavascriptInterface
        public String read(String id, int offset, int length) {
            File f = pendingUploads.get(id);
            if (f == null || offset < 0 || length <= 0) return "";
            int len = Math.min(length, 1 << 18);
            try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
                raf.seek(offset);
                byte[] buf = new byte[len];
                int n = raf.read(buf, 0, len);
                if (n <= 0) return "";
                return Base64.encodeToString(Arrays.copyOf(buf, n), Base64.NO_WRAP);
            } catch (Exception ex) {
                return "";
            }
        }

        @JavascriptInterface
        public void release(String id) {
            File f = pendingUploads.remove(id);
            if (f != null) f.delete();
        }
    }

    private void showWeb() {
        web.setVisibility(View.VISIBLE);
        consoleView.setVisibility(View.GONE);
    }

    private void showConsole() {
        web.setVisibility(View.GONE);
        consoleView.setVisibility(View.VISIBLE);
    }

    // Poll for the ready state file, then load the backend in the embedded WebView.
    private void waitAndOpen(final int attempt) {
        BackendService.readState(BackendService.stateFile(this), state -> {
            String token = BackendService.extract(state, "token");
            if (token != null) {
                ui.post(this::refreshStatus);
                ui.post(this::showWeb);
                ui.post(() -> loadBackend(token));
            } else if (attempt < 120) {
                ui.postDelayed(() -> waitAndOpen(attempt + 1), 500);
            } else {
                ui.post(() -> appendLog("后端启动超时，请查看控制台日志"));
            }
        });
    }

    private void loadBackend(String token) { loadBackend(token, null); }
    private void loadBackend(String token, String gotoView) {
        String url = "http://127.0.0.1:8123/?token=" + token;
        if (gotoView != null && !gotoView.isEmpty()) url += "&goto=" + gotoView;
        web.loadUrl(url);
        appendLog("打开 " + BackendService.redact(url));
    }

    private void refreshStatus() {
        BackendService.readState(BackendService.stateFile(this), state -> ui.post(() -> {
            String token = BackendService.extract(state, "token");
            if (consoleStatus != null) consoleStatus.setText(token == null
                    ? "● 服务启动中…" : "● 服务运行中");
            if (consolePin != null) consolePin.setText(token == null
                    ? "本地端口 8123" : "PIN " + BackendService.extract(state, "pin") + " · 本地端口 8123");
        }));
    }

    /**
     * v137: open the phone-side UI. `goto` is a hint the front end reads to
     * auto-start a specific isolated end (e.g. boxweb) after login.
     */
    private void openBackend() { openBackend(null); }
    private void openBackend(final String gotoView) {
        BackendService.readState(BackendService.stateFile(this), state -> {
            String token = BackendService.extract(state, "token");
            if (token == null) {
                ui.post(() -> appendLog("后端尚未就绪"));
                return;
            }
            ui.post(() -> { showWeb(); loadBackend(token, gotoView); });
        });
    }

    /** v137: enter the box-hosted Web front end from the console. */
    private void openRemote() {
        openBackend("boxweb");
    }

    @Override
    public void onBackPressed() {
        // v138: the console is the root screen. Back from either Web end
        // returns there; a second Back exits. The in-page 返回 button on the
        // box-hosted UI still handles its own internal navigation.
        if (web.getVisibility() == View.VISIBLE) {
            showConsole();
        } else {
            super.onBackPressed();
        }
    }

    void appendLog(String line) {
        ui.post(() -> {
            if (logView == null) return;
            logView.append(line + "\n");
            android.text.Editable text = logView.getEditableText();
            int cut = text.length() - 60000;
            if (cut > 0) text.delete(0, cut);
        });
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIntent(intent);
        // singleTask: a launcher tap delivered here follows the same rule as a
        // cold launch -- first run console, later runs straight into Web.
        boolean fromBackground = intent != null
                && intent.getBooleanExtra(EXTRA_FROM_BACKGROUND, false);
        if (fromBackground || !firstLaunchAndMark()) waitAndOpen(0);
        else showConsole();
    }

    // Trust boundary: a content:// URI is a handle granted by the system for
    // one intent; the file is confined to filesDir/<kind>/<basename>.
    private void handleIntent(Intent intent) {
        if (intent == null) return;
        String kind = intent.getStringExtra(EXTRA_KIND);
        Uri data = intent.getData();
        if (data != null && "content".equals(data.getScheme())) receive(data, kind);
        if (intent.getClipData() != null) {
            for (int i = 0; i < intent.getClipData().getItemCount(); i++) {
                Uri u = intent.getClipData().getItemAt(i).getUri();
                if (u != null && "content".equals(u.getScheme())) receive(u, kind);
            }
        }
        Bundle extras = intent.getExtras();
        if (extras != null) {
            for (String key : extras.keySet()) {
                Object v = extras.get(key);
                if (v instanceof String && ((String) v).startsWith("cxbin:")) {
                    writeInline(key, ((String) v).substring(6));
                }
            }
        }
    }

    private void writeInline(String name, String b64) {
        new Thread(() -> {
            try {
                File dst = new File(getFilesDir(), "payload/put/" + safeName(name));
                dst.getParentFile().mkdirs();
                byte[] b = Base64.decode(b64, Base64.DEFAULT);
                try (OutputStream o = new FileOutputStream(dst)) {
                    o.write(b);
                }
                dst.setExecutable(true, false);
                appendLog("inline " + dst + " " + b.length + "B");
            } catch (Exception ex) {
                appendLog("inline failed: " + ex);
            }
        }).start();
    }

    private void receive(Uri uri, String kind) {
        final String sub = kind == null || kind.isEmpty() ? "put" : kind;
        new Thread(() -> {
            try {
                String name = uri.getLastPathSegment();
                if (uri.getQueryParameter("name") != null) name = uri.getQueryParameter("name");
                File dst = new File(getFilesDir(), sub + "/" + safeName(name));
                dst.getParentFile().mkdirs();
                File tmp = new File(dst.getPath() + ".part");
                long total = 0;
                try (InputStream in = getContentResolver().openInputStream(uri);
                     OutputStream out = new FileOutputStream(tmp)) {
                    if (in == null) throw new IOException("cannot open " + uri);
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                        total += n;
                    }
                }
                if (!tmp.renameTo(dst)) throw new IOException("rename failed");
                dst.setExecutable(true, false);
                appendLog("received " + dst + " " + total + "B");
                if (dst.getName().endsWith(".b64")) decodeB64(dst);
            } catch (Exception ex) {
                appendLog("receive failed: " + ex);
            }
        }).start();
    }

    private static void decodeB64(File b64) throws IOException {
        File out = new File(b64.getPath().substring(0, b64.getPath().length() - 4));
        try (InputStream in = new java.io.BufferedInputStream(new java.io.FileInputStream(b64));
             OutputStream os = new FileOutputStream(out)) {
            byte[] buf = new byte[8192];
            byte[] dec = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                int k = 0;
                for (int i = 0; i < n; i++) {
                    byte c = buf[i];
                    if (c != '\n' && c != '\r' && c != ' ' && c != '\t') dec[k++] = c;
                }
                if (k > 0) os.write(Base64.decode(dec, 0, k, Base64.NO_WRAP));
            }
        }
        out.setExecutable(true, false);
    }

    private static String safeName(String name) throws IOException {
        if (name == null) throw new IOException("no name");
        name = name.replace('\\', '/');
        name = name.substring(name.lastIndexOf('/') + 1);
        if (name.isEmpty() || name.equals(".") || name.equals("..")) throw new IOException("bad name");
        return name;
    }

    int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }
}
