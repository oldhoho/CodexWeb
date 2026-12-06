package com.aishell.codexweb;

/**
 * Privileged shell service that runs inside a Shizuku user service (uid 2000/shell).
 * Ported from Cinder / Airplane Mode Code (IShellService.aidl).
 *
 * Every command runs under /system/bin/setsid in its own process group, so kill()
 * can take down the whole pipeline (`logcat | grep x`), not just the shell parent.
 */
interface IShellService {
    // Shizuku calls this when it tears the service down: transaction id + FIRST_CALL_TRANSACTION.
    void destroy() = 16777114;

    // Start `sh -c command` in a new session; returns a job id. Output is drained
    // concurrently inside the service into capped buffers (no pipe deadlock).
    int start(String command) = 1;

    // Block until the job exits or timeoutMs elapses; returns the exit code
    // (-1 when still running / unknown). On timeout the whole process group is killed.
    int waitFor(int id, int timeoutMs) = 2;

    // Return the buffered result as JSON {out, err, truncated, timedOut}.
    String collect(int id) = 3;

    // Kill the process group (SIGTERM, then SIGKILL if needed).
    void kill(int id) = 4;

    // Presence/health probe, also carries the service revision.
    int version() = 5;
}
