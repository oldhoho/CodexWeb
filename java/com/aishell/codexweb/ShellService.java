package com.aishell.codexweb;

import android.content.Context;
import android.os.Binder;
import android.os.Parcel;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Runs inside a Shizuku user service process with adb-shell privileges (uid 2000),
 * bound from the app by ShizukuBridge. Ported from Cinder's ShellService.kt.
 *
 * Why a user service instead of Shizuku.newProcess(): (1) each command gets its
 * own session via /system/bin/setsid, so kill() can SIGTERM the whole process
 * group and no grandchild survives a stop; (2) stdout and stderr are drained on
 * independent threads into capped buffers, so a chatty stderr pipe cannot stall
 * stdout (the classic serial-read deadlock); (3) it is an maintained API, unlike
 * the deprecated newProcess().
 *
 * Security: the binder is handed by Shizuku to this app alone. onTransact adds a
 * second gate: only this app's uid, the shell uid or root may call in.
 */
public class ShellService extends IShellService.Stub {
    private static final String TAG = "CXShellSvc";
    private static final int CAP = 65536;
    private static final int SERVICE_VERSION = 1;

    private final Context context;

    public ShellService() { this(null); }

    public ShellService(Context ctx) { this.context = ctx; }

    @Override
    public boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
        int caller = Binder.getCallingUid();
        int appUid = context != null ? context.getApplicationInfo().uid : -1;
        // shell (2000), root (0), or our own app. An old Shizuku gives no context;
        // in that case the binder's own Scoping is the only gate, so allow it.
        if (caller != 2000 && caller != 0 && caller != appUid && appUid != -1) return false;
        try {
            return super.onTransact(code, data, reply, flags);
        } catch (android.os.RemoteException e) {
            return false;
        }
    }

    private static final class Job {
        final Process proc;
        final int group;
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        final ByteArrayOutputStream err = new ByteArrayOutputStream();
        final boolean[] outTrunc = {false};
        final boolean[] errTrunc = {false};
        Thread[] pumps;
        volatile boolean done = false;

        Job(Process proc, int group, Thread[] pumps) {
            this.proc = proc;
            this.group = group;
            this.pumps = pumps;
        }
    }

    private final ConcurrentHashMap<Integer, Job> jobs = new ConcurrentHashMap<Integer, Job>();
    private final AtomicInteger ids = new AtomicInteger();

    @Override
    public int version() { return SERVICE_VERSION; }

    @Override
    public int start(String command) {
        if (command == null || command.length() == 0 || command.length() > 4000) return -1;
        try {
            // setsid makes the shell a session+process-group leader; its pid == pgid,
            // so kill(-group) reaches the shell and every child it spawned.
            String[] argv = new String[]{"/system/bin/setsid", "/system/bin/sh", "-c", command};
            ProcessBuilder pb = new ProcessBuilder(argv);
            pb.directory(new File("/"));
            Process p = pb.start();
            int group = pidOf(p);
            final int id = ids.getAndIncrement();
            Job job = new Job(p, group, null);
            Thread out = pump(p.getInputStream(), job.out, job.outTrunc, job);
            Thread err = pump(p.getErrorStream(), job.err, job.errTrunc, job);
            job.pumps = new Thread[]{out, err};
            jobs.put(id, job);
            return id;
        } catch (Throwable t) {
            Log.w(TAG, "start failed", t);
            return -1;
        }
    }

    /** Reflect the bionic ProcessImpl.pid field. 0 when unreadable (kill falls back to destroy()). */
    private static int pidOf(Process p) {
        try {
            java.lang.reflect.Field f = p.getClass().getDeclaredField("pid");
            f.setAccessible(true);
            return f.getInt(p);
        } catch (Throwable t) { return 0; }
    }

    /** Drain one stream on its own thread so a full pipe on the other side cannot deadlock. */
    private static Thread pump(final InputStream in, final ByteArrayOutputStream sink,
                               final boolean[] trunc, final Job job) {
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                byte[] buf = new byte[8192];
                int n;
                try {
                    while ((n = in.read(buf)) > 0) {
                        if (sink.size() < CAP) sink.write(buf, 0, Math.min(n, CAP - sink.size()));
                        else trunc[0] = true;
                    }
                } catch (Throwable ignored) {
                } finally {
                    try { in.close(); } catch (Throwable ignored) {}
                }
            }
        }, "cx-svc-pump");
        t.setDaemon(true);
        t.start();
        return t;
    }

    @Override
    public int waitFor(int id, int timeoutMs) {
        Job job = jobs.get(id);
        if (job == null) return -1;
        int code = -1;
        try {
            if (timeoutMs > 0 && !job.proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                // Timed out: take down the entire process group, not just the parent.
                end(job);
                return -1;
            }
            code = job.proc.exitValue();
        } catch (Throwable t) {
            code = -1;
        }
        // Ensure every buffered byte is in place before collect() is visible.
        for (Thread t : job.pumps) {
            try { t.join(1500); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
        }
        job.done = true;
        return code;
    }

    @Override
    public String collect(int id) {
        Job job = jobs.get(id);
        if (job == null) return "{\"ok\":false,\"error\":\"unknown job\"}";
        try {
            JSONObject o = new JSONObject();
            o.put("out", job.out.toString("UTF-8").trim());
            o.put("err", job.err.toString("UTF-8").trim());
            o.put("truncated", job.outTrunc[0] || job.errTrunc[0]);
            o.put("done", job.done);
            return o.toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"" + t.getClass().getSimpleName() + "\"}";
        } finally {
            jobs.remove(id);
        }
    }

    @Override
    public void kill(int id) {
        Job job = jobs.get(id);
        if (job != null) end(job);
    }

    private static void end(Job job) {
        if (job.group > 0) {
            try { Os.kill(-job.group, OsConstants.SIGTERM); } catch (Throwable ignored) {}
            try { Thread.sleep(200); } catch (InterruptedException ignored) {}
            try { Os.kill(-job.group, OsConstants.SIGKILL); } catch (Throwable ignored) {}
        }
        try { job.proc.destroy(); } catch (Throwable ignored) {}
    }

    @Override
    public void destroy() {
        for (Job job : jobs.values()) end(job);
        jobs.clear();
        android.os.Process.killProcess(android.os.Process.myPid());
    }
}
