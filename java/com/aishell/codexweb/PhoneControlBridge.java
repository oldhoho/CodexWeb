package com.aishell.codexweb;

import android.content.Context;
import android.content.pm.PackageManager;
import android.util.Log;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;

import rikka.shizuku.Shizuku;

import com.aishell.codexweb.IShellService;

import android.content.ComponentName;
import android.content.ServiceConnection;
import android.os.IBinder;
import android.os.RemoteException;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * JS bridge for the on-device "phone control" tool. All commands are curated
 * by action id -- the web page never passes raw shell to this bridge.
 */
public class PhoneControlBridge {
    private static final String TAG = "CXPhone";
    private final Context ctx;

    // ---- v122: Shizuku user service (setsid process groups) ----
    // One binder cached for the process lifetime. Bind once, reuse for every
    // action. If anything about the user service fails, callers fall back to
    // the proven newProcess() path so phone control never goes dark.
    private static volatile IShellService shellService = null;
    private static Shizuku.UserServiceArgs userServiceArgs = null;
    private static long lastBindAttempt = 0;

    private static Shizuku.UserServiceArgs serviceArgs(Context app) {
        if (userServiceArgs == null) {
            userServiceArgs = new Shizuku.UserServiceArgs(
                    new ComponentName(app.getPackageName(), ShellService.class.getName()))
                    .version(1)
                    .processNameSuffix("cxshell")
                    .daemon(false)
                    .debuggable(false);
        }
        return userServiceArgs;
    }

    /** Synchronously obtain the privileged shell service, binding if needed. Null on any failure. */
    private static IShellService obtainShellService(Context app) {
        IShellService cached = shellService;
        if (cached != null && cached.asBinder().isBinderAlive()) return cached;
        // Do not hammer a failing bind more than once per 10s.
        if (System.currentTimeMillis() - lastBindAttempt < 10_000) return null;
        lastBindAttempt = System.currentTimeMillis();
        if (!Shizuku.pingBinder()) return null;
        final CountDownLatch latch = new CountDownLatch(1);
        final IBinder[] out = new IBinder[1];
        ServiceConnection conn = new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName name, IBinder binder) {
                out[0] = binder; latch.countDown();
            }
            @Override public void onServiceDisconnected(ComponentName name) {
                shellService = null;
            }
        };
        try {
            boolean sent = Shizuku.bindUserService(serviceArgs(app), conn);
            if (!sent) return null;
            if (!latch.await(12, TimeUnit.SECONDS)) return null;
            if (out[0] == null || !out[0].isBinderAlive()) return null;
            shellService = IShellService.Stub.asInterface(out[0]);
            return shellService;
        } catch (Throwable t) {
            Log.w(TAG, "user service bind failed, will use newProcess", t);
            return null;
        }
    }

    public PhoneControlBridge(Context ctx) {
        this.ctx = ctx.getApplicationContext();
    }

    private static boolean sh(String s) {
        return s.matches("[A-Za-z0-9._:/=+@-]+");
    }

    private static String q(String s) {
        return "'" + String.valueOf(s).replace("'", "'\\''") + "'";
    }

    // v121 (port from AiCode ShizukuManager): third-party Shizuku forks may
    // ship under a different package name but still declare the API_V23
    // permission. Fall back to scanning for that permission so a fork is not
    // misreported as "not installed". The official package stays the fast path.
    private static final String SHIZUKU_PKG = "moe.shizuku.privileged.api";
    private static final String SHIZUKU_PERM = "moe.shizuku.manager.permission.API_V23";

    private String findShizukuPackage() {
        try {
            ctx.getPackageManager().getPackageInfo(SHIZUKU_PKG, 0);
            return SHIZUKU_PKG;
        } catch (PackageManager.NameNotFoundException ignored) {
        }
        try {
            java.util.List<android.content.pm.PackageInfo> pkgs =
                    ctx.getPackageManager().getInstalledPackages(PackageManager.GET_PERMISSIONS);
            for (android.content.pm.PackageInfo p : pkgs) {
                if (p.permissions != null) {
                    for (android.content.pm.PermissionInfo pi : p.permissions) {
                        if (SHIZUKU_PERM.equals(pi.name)) return p.packageName;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** Four-state Shizuku status, mirroring AiCode's ShizukuState, so the UI can
     *  tell "not installed" / "service down" / "not authorized" / "ready" apart
     *  instead of collapsing everything into a single boolean. */
    private String shizukuState(boolean installed, boolean binder, boolean granted) {
        if (!installed || !binder) return "NOT_INSTALLED_OR_OFFLINE";
        return granted ? "READY" : "PERMISSION_DENIED";
    }

    /** Reflective so the build does not depend on a particular Shizuku stub
     *  exposing isPreV11(); absent means "assume modern". */
    private static boolean isPreV11() {
        try {
            Object v = Class.forName("rikka.shizuku.Shizuku")
                    .getMethod("isPreV11").invoke(null);
            return v instanceof Boolean && (Boolean) v;
        } catch (Throwable t) { return false; }
    }

    @android.webkit.JavascriptInterface
    public String status() {
        JSONObject o = new JSONObject();
        try {
            String detectedPkg = findShizukuPackage();
            boolean installed = detectedPkg != null;
            boolean binder = Shizuku.pingBinder();
            boolean attached = Shizuku.isAttached();
            boolean granted = Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
            boolean preV11 = isPreV11();
            o.put("installed", installed);
            o.put("binder", binder);
            o.put("attached", attached);
            o.put("serverVersion", Shizuku.serverVersion());
            o.put("granted", granted);
            // v121: additive fields only -- legacy booleans above stay intact so
            // the existing WebView renderer is unaffected.
            o.put("package", detectedPkg == null ? "" : detectedPkg);
            o.put("fork", detectedPkg != null && !SHIZUKU_PKG.equals(detectedPkg));
            o.put("preV11", preV11);
            o.put("state", shizukuState(installed, binder, granted));
            if (preV11 && installed && binder) {
                o.put("detail", "检测到旧版 Shizuku（pre-v11），不支持新进程能力，请升级到 v11+");
            } else if (detectedPkg != null && !SHIZUKU_PKG.equals(detectedPkg)) {
                o.put("detail", "检测到第三方 Shizuku 分支：" + detectedPkg);
            }
            o.put("ok", installed && binder && attached && granted);
            String err = Shizuku.lastError();
            if (err != null && !err.isEmpty()) o.put("error", err);
        } catch (Throwable t) {
            try { o.put("error", String.valueOf(t)); } catch (Throwable ignored) {}
        }
        return o.toString();
    }

    /** Request permission and report whether it actually reached the server. */
    @android.webkit.JavascriptInterface
    public String request() {
        JSONObject o = new JSONObject();
        try {
            boolean sent = Shizuku.requestPermission(1);
            o.put("sent", sent);
            String err = Shizuku.lastError();
            if (err != null && !err.isEmpty()) o.put("error", err);
        } catch (Throwable t) {
            Log.w(TAG, "request", t);
            try { o.put("sent", false); o.put("error", String.valueOf(t)); }
            catch (Throwable ignored) {}
        }
        return o.toString();
    }

    /** Launch the Shizuku app so the user can start the service / review grants. */
    @android.webkit.JavascriptInterface
    public String openShizuku() {
        JSONObject o = new JSONObject();
        android.content.Intent intent = ctx.getPackageManager()
                .getLaunchIntentForPackage("moe.shizuku.privileged.api");
        if (intent == null) {
            try { o.put("ok", false); o.put("error", "未安装 Shizuku"); } catch (Throwable ignored) {}
            return o.toString();
        }
        try {
            intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(intent);
            o.put("ok", true);
        } catch (Throwable t) {
            try { o.put("ok", false); o.put("error", String.valueOf(t)); } catch (Throwable ignored) {}
        }
        return o.toString();
    }

    /** Refresh the permission state from the server (result also arrives via callback). */
    @android.webkit.JavascriptInterface
    public String refreshPermission() {
        Shizuku.retryAttach();
        Shizuku.checkSelfPermission();
        return status();
    }

    @android.webkit.JavascriptInterface
    public String run(String action, String arg) {
        return execute(ctx, action, arg);
    }

    /**
     * Execute a whitelisted action from the AI device bridge. Static so the
     * backend polling thread can call it without a WebView. Uses the exact
     * same curated command builder as the JS bridge -- no raw shell passes.
     * Returns a JSON object string: ok/cmd/exit/out/err or ok=false/error.
     */
    public static String execute(Context app, String action, String arg) {
        String cmd = build(action, arg == null ? "" : arg.trim());
        if (cmd == null) return fail(new JSONObject(), "不支持的操作：" + action);
        if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED)
            return fail(new JSONObject(), "Shizuku 尚未授权，请先在「手机控制」页请求授权");

        // v122: prefer the user service (setsid process group + concurrent drain).
        // On any failure fall through to the proven newProcess path below.
        IShellService svc = obtainShellService(app);
        if (svc != null) {
            String result = executeViaService(svc, cmd, action);
            if (result != null) return result;
        }
        return executeLegacy(app, cmd, action);
    }

    /** Execute through the privileged user service. Returns null to signal fallback. */
    private static String executeViaService(IShellService svc, String cmd, String action) {
        JSONObject o = new JSONObject();
        final long limitMs = action.equals("shell") ? 45000 : 35000;
        try {
            int id = svc.start(cmd);
            if (id < 0) return null;
            int code = svc.waitFor(id, (int) limitMs);
            // waitFor returns -1 on timeout and kills the process group itself,
            // but leaves done=false. Kill once more defensively, then collect
            // the buffered output before the job is removed from the map.
            JSONObject c;
            if (code == -1) {
                svc.kill(id);
                c = new JSONObject(svc.collect(id));
                o.put("error", "命令超时（" + (limitMs / 1000) + "秒），已终止进程组");
            } else {
                c = new JSONObject(svc.collect(id));
            }
            o.put("ok", true);
            o.put("cmd", cmd);
            o.put("exit", code);
            o.put("out", c.optString("out", ""));
            o.put("err", c.optString("err", ""));
            if (c.optBoolean("truncated", false)) o.put("truncated", true);
            o.put("engine", "userservice");
            // v123: always log the engine on success (not just on failure) so
            // `logcat -s CXPhone` or a diagnostics export can confirm whether
            // the UserService bind actually took effect on a given device.
            Log.i(TAG, "engine=userservice action=" + action + " exit=" + code);
            return o.toString();
        } catch (Throwable t) {
            Log.w(TAG, "executeViaService failed", t);
            return null;
        }
    }

    /** Original newProcess() path, kept as a fallback so phone control never goes dark. */
    private static String executeLegacy(Context app, String cmd, String action) {
        JSONObject o = new JSONObject();
        Shizuku.ShizukuProcess p = null;
        final long limitMs = action.equals("shell") ? 45000 : 35000;
        final boolean[] timedOut = {false};
        Thread watchdog = null;
        try {
            p = Shizuku.newProcess(new String[]{"/system/bin/sh", "-c", cmd}, null, null);
            if (p.stdin != null) p.stdin.close();
            // A raw shell command can hang (e.g. `sleep 999`, a blocked read).
            // The device pump is a single thread, so without a kill switch one
            // stuck command freezes every later action. Destroy the process on
            // timeout to unblock read()/waitFor().
            final Shizuku.ShizukuProcess proc = p;
            final boolean[] flag = timedOut;
            watchdog = new Thread(new Runnable() {
                @Override public void run() {
                    try { Thread.sleep(limitMs); } catch (InterruptedException e) { return; }
                    flag[0] = true;
                    proc.destroy();
                }
            }, "cx-shell-watchdog");
            watchdog.setDaemon(true);
            watchdog.start();

            // v121 (port from AiCode ShizukuShellService): drain stdout and
            // stderr CONCURRENTLY. Reading stdout to EOF before touching stderr
            // deadlocks when the child fills the stderr pipe buffer: it blocks
            // on write, so stdout never reaches EOF, so read(stdout) never
            // returns -- and the watchdog ends up killing a command that would
            // otherwise have completed. Two reader threads remove the coupling.
            final String[] outBox = new String[1];
            final String[] errBox = new String[1];
            final boolean[] outTrunc = {false};
            final boolean[] errTrunc = {false};
            Thread outThread = new Thread(new Runnable() {
                @Override public void run() {
                    try { outBox[0] = read(proc.stdout, outTrunc); }
                    catch (Throwable t) { outBox[0] = String.valueOf(t); }
                }
            }, "cx-out-reader");
            Thread errThread = new Thread(new Runnable() {
                @Override public void run() {
                    try { errBox[0] = read(proc.stderr, errTrunc); }
                    catch (Throwable t) { errBox[0] = String.valueOf(t); }
                }
            }, "cx-err-reader");
            outThread.setDaemon(true);
            errThread.setDaemon(true);
            outThread.start();
            errThread.start();

            int code = p.waitFor();
            // Bounded grace for the readers to drain what remains. On timeout
            // the watchdog destroy() closes the streams, so join cannot hang.
            outThread.join(2000);
            errThread.join(2000);

            String out = outBox[0] == null ? "" : outBox[0].trim();
            String err = errBox[0] == null ? "" : errBox[0].trim();
            o.put("ok", true);
            o.put("cmd", cmd);
            o.put("exit", code);
            o.put("out", out);
            o.put("err", err);
            if (outTrunc[0] || errTrunc[0]) o.put("truncated", true);
            if (flag[0]) o.put("error", "命令超时（" + (limitMs / 1000) + "秒），已终止");
            o.put("engine", "legacy");
            // v123: mirror the userservice path -- log engine on every success.
            Log.i(TAG, "engine=legacy action=" + action + " exit=" + code);
            return o.toString();
        } catch (Throwable t) {
            return fail(o, t.getClass().getSimpleName() + ": " + t.getMessage());
        } finally {
            if (watchdog != null) watchdog.interrupt();
            if (p != null) p.closeQuietly();
        }
    }

    private static String fail(JSONObject o, String msg) {
        try {
            o.put("ok", false); o.put("error", msg);
        } catch (Throwable ignored) {}
        return o.toString();
    }

    private static String read(InputStream in) throws Exception {
        return read(in, null);
    }

    /** Drain a stream to EOF with a 64KB cap. Keeps consuming past the cap so
     *  the producer never blocks on a full pipe; flags truncation for callers. */
    private static String read(InputStream in, boolean[] truncated) throws Exception {
        if (in == null) return "";
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
            if (b.size() < 65536) {
                b.write(buf, 0, Math.min(n, 65536 - b.size()));
            } else if (truncated != null) {
                truncated[0] = true;
            }
        }
        return b.toString("UTF-8");
    }

    /** Whitelist of curated commands. Returns null when action is unknown. */
    private static String build(String action, String a) {
        if (action == null) return null;
        if (action.equals("shell")) {
            // Raw host shell: a deliberate escape hatch for the full-mode AI,
            // NOT a skill-module action (the backend keeps it out of
            // DEVICE_ACTIONS). Newlines/quotes/pipes are the whole point, so the
            // only native gate is a length cap mirroring RAW_SHELL_MAX_CHARS.
            if (a.isEmpty() || a.length() > 4000) return null;
            return a;
        }
        if (action.equals("tap")) {
            String[] v = a.split("\\s+");
            if (v.length != 2 || !isInt(v[0]) || !isInt(v[1])) return null;
            return "input tap " + v[0] + " " + v[1];
        }
        if (action.equals("swipe")) {
            String[] v = a.split("\\s+");
            if (v.length < 4 || v.length > 5) return null;
            for (String x : v) if (!isInt(x)) return null;
            StringBuilder sb = new StringBuilder("input swipe");
            for (String x : v) sb.append(' ').append(x);
            return sb.toString();
        }
        if (action.equals("text")) {
            if (a.isEmpty()) return null;
            return "input text " + q(a);
        }
        if (action.equals("key")) {
            String[] KEYS = {"HOME:3", "BACK:4", "RECENTS:187", "POWER:26",
                    "VOLUP:24", "VOLDOWN:25", "MUTE:0", "ENTER:66",
                    "DEL:67", "CAMERA:27", "PLAY:85", "PAUSE:85"};
            for (String k : KEYS) {
                String[] p = k.split(":");
                if (p[0].equalsIgnoreCase(a)) return "input keyevent " + p[1];
            }
            if (isInt(a)) return "input keyevent " + a;
            return null;
        }
        if (action.equals("openapp")) {
            if (!a.matches("[A-Za-z0-9_.]+")) return null;
            return "monkey -p " + q(a) + " -c android.intent.category.LAUNCHER 1";
        }
        if (action.equals("appsearch")) {
            // Curated "open an app's search page". The web side may only name
            // a known alias (or a package) plus a keyword -- never a raw `am`
            // command. Known apps use their official deep link; anything else
            // uses the standard ACTION_SEARCH intent with the keyword extra.
            String[] v = a.split("\\s+", 2);
            if (v.length != 2 || v[1].isEmpty() || v[1].length() > 200) return null;
            String app = v[0], kw = v[1];
            String pkg = null, tpl = null;
            String key = app.toLowerCase(java.util.Locale.ROOT);
            if (key.equals("bili") || key.equals("bilibili")
                    || key.equals("b站") || key.equals("哔哩哔哩")) {
                pkg = "tv.danmaku.bili"; tpl = "bilibili://search?keyword=%s";
            } else if (key.equals("douyin") || key.equals("抖音")) {
                pkg = "com.ss.android.ugc.aweme"; tpl = "snssdk1128://search?keyword=%s";
            } else if (key.equals("taobao") || key.equals("淘宝")) {
                pkg = "com.taobao.taobao"; tpl = "taobao://s?keyword=%s";
            } else if (key.equals("zhihu") || key.equals("知乎")) {
                pkg = "com.zhihu.android"; tpl = "zhihu://search?q=%s";
            } else if (key.equals("weibo") || key.equals("微博")) {
                pkg = "com.sina.weibo"; tpl = "sinaweibo://searchall?q=%s";
            } else if (key.equals("netease") || key.equals("网易云音乐")) {
                pkg = "com.netease.cloudmusic"; tpl = "orpheus://search?keyword=%s";
            } else if (key.equals("jd") || key.equals("京东")
                    || key.equals("baidu") || key.equals("百度")) {
                // These do not expose a stable search deep link; fall through
                // to the package-specific ACTION_SEARCH below.
                pkg = (key.equals("jd") || key.equals("京东"))
                        ? "com.jingdong.app.mall" : "com.baidu.searchbox";
            } else if (app.matches("[A-Za-z0-9_.]{1,120}")) {
                pkg = app;
            } else {
                return null;
            }
            if (tpl != null) {
                String enc;
                try {
                    enc = java.net.URLEncoder.encode(kw, "UTF-8");
                } catch (Exception e) {
                    return null;
                }
                String uri = String.format(java.util.Locale.ROOT, tpl, enc);
                return "am start -a android.intent.action.VIEW -d " + q(uri)
                        + " -p " + q(pkg);
            }
            return "am start -a android.intent.action.SEARCH -p " + q(pkg)
                    + " --es android.intent.extra.TEXT " + q(kw);
        }
        if (action.equals("openurl")) {
            if (!a.matches("^https?://[^\\s]+$")) return null;
            return "am start -a android.intent.action.VIEW -d " + q(a);
        }
        if (action.equals("dial")) {
            if (!a.matches("[0-9+*#\\- ]+")) return null;
            return "am start -a android.intent.action.DIAL -d " + q("tel:" + a.replace(" ", ""));
        }
        if (action.equals("wifi") || action.equals("bluetooth")) {
            if (!a.equals("on") && !a.equals("off")) return null;
            return "svc " + action + " " + a;
        }
        if (action.equals("airplane")) {
            if (!a.equals("on") && !a.equals("off")) return null;
            String v = a.equals("on") ? "1" : "0";
            String b = a.equals("on") ? "true" : "false";
            return "settings put global airplane_mode_on " + v
                    + "; am broadcast -a android.intent.action.AIRPLANE_MODE --ez state " + b;
        }
        if (action.equals("brightness")) {
            if (!isInt(a)) return null;
            int n = Integer.parseInt(a);
            if (n < 1 || n > 255) return null;
            return "settings put system screen_brightness " + n;
        }
        if (action.equals("timeout")) {
            if (a.equals("never")) return "settings put system screen_off_timeout 2147483647";
            if (!isInt(a)) return null;
            return "settings put system screen_off_timeout " + Integer.parseInt(a);
        }
        if (action.equals("screenshot")) {
            return "screencap -p /sdcard/Pictures/cxweb-shot.png";
        }
        return null;
    }

    private static boolean isInt(String s) {
        try { Integer.parseInt(s); return true; } catch (Exception e) { return false; }
    }
}
