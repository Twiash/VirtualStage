package com.virtualstage.daemon;

import android.content.Context;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.util.Log;
import com.virtualstage.model.StageConstants;
import java.io.BufferedInputStream;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Shizuku UserService hosting {@link StageDaemon} under UID 2000 (shell) or UID 0 (root).
 * Control commands run synchronously over Binder; binary streams reuse the existing
 * {@code PSF1} / H.264 / {@code INPUT_STREAM} protocol over {@link ParcelFileDescriptor#createSocketPair()}.
 */
public class StageUserService extends IStageUserService.Stub {
    private static final String TAG = StageConstants.DAEMON_TAG;
    private static final int MAX_STREAM_THREADS = 16;

    private final Context rawContext;
    private final Object initLock = new Object();
    private volatile StageDaemon daemon;
    private volatile boolean destroyed = false;

    private final ThreadPoolExecutor streamPool = new ThreadPoolExecutor(
            2,
            MAX_STREAM_THREADS,
            30L,
            TimeUnit.SECONDS,
            new SynchronousQueue<>(),
            new ThreadFactory() {
                private final AtomicInteger tid = new AtomicInteger(1);

                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "VirtualStage-ShizukuStream-" + tid.getAndIncrement());
                    t.setDaemon(true);
                    return t;
                }
            }
    );

    public StageUserService() {
        this(null);
    }

    public StageUserService(Context context) {
        this.rawContext = context;
        Log.i(TAG, "StageUserService constructed pid=" + Process.myPid() + " uid=" + Process.myUid());
    }

    private StageDaemon ensureDaemon() throws Exception {
        StageDaemon cur = daemon;
        if (cur != null) return cur;
        synchronized (initLock) {
            if (destroyed) {
                throw new IllegalStateException("StageUserService destroyed");
            }
            cur = daemon;
            if (cur != null) return cur;
            Context ctx = StageContextHelper.resolveContext(rawContext, true);
            if (ctx == null) {
                throw new IllegalStateException("Failed to resolve shell context");
            }
            boolean isShizukuShell = Process.myUid() != 0 && Process.myUid() != Process.SYSTEM_UID;
            cur = new StageDaemon(ctx, isShizukuShell);
            cur.startWatchdog();
            cur.startLoopbackListenerForService(streamPool);
            daemon = cur;
            Log.i(TAG, "StageUserService daemon ready pid=" + Process.myPid() + " uid=" + Process.myUid() + " shizukuMode=" + isShizukuShell);
            return cur;
        }
    }

    @Override
    public String executeCommand(String cmdLine) {
        try {
            if (destroyed) return "{\"ok\":false,\"error\":\"service destroyed\"}";
            return ensureDaemon().handleCommand(cmdLine == null ? "" : cmdLine.trim());
        } catch (Throwable t) {
            Log.e(TAG, "StageUserService.executeCommand failed: " + cmdLine, t);
            return "{\"ok\":false,\"error\":\"" + sanitizeJson(t.getClass().getSimpleName() + ": " + t.getMessage()) + "\"}";
        }
    }

    @Override
    public void openStream(String cmdLine, ParcelFileDescriptor remoteFd) {
        if (remoteFd == null) return;
        if (destroyed) {
            closeQuietly(remoteFd);
            return;
        }
        final String trimmed = cmdLine == null ? "" : cmdLine.trim();
        try {
            streamPool.execute(() -> {
                try (ParcelFileDescriptor fd = remoteFd) {
                    StageDaemon d = ensureDaemon();
                    FileInputStream rawIn = new FileInputStream(fd.getFileDescriptor());
                    FileOutputStream rawOut = new FileOutputStream(fd.getFileDescriptor());
                    BufferedInputStream bin = new BufferedInputStream(rawIn);
                    if (trimmed.isEmpty()) {
                        d.handleClientStream(bin, rawOut);
                    } else {
                        d.dispatchStreamCommand(trimmed, bin, rawOut);
                    }
                } catch (Throwable t) {
                    Log.d(TAG, "StageUserService.openStream ended (" + trimmed + "): " + t.getMessage());
                }
            });
        } catch (RejectedExecutionException full) {
            Log.w(TAG, "StageUserService stream pool saturated, dropping: " + trimmed);
            closeQuietly(remoteFd);
        }
    }

    @Override
    public void destroy() {
        destroyed = true;
        Log.i(TAG, "StageUserService.destroy() pid=" + Process.myPid());
        StageDaemon d;
        synchronized (initLock) {
            d = daemon;
            daemon = null;
        }
        if (d != null) {
            try {
                d.shutdownForService();
            } catch (Throwable t) {
                Log.w(TAG, "StageUserService shutdown error: " + t.getMessage());
            }
        }
        streamPool.shutdownNow();
        System.exit(0);
    }

    private static void closeQuietly(ParcelFileDescriptor fd) {
        try {
            fd.close();
        } catch (IOException ignored) {
        }
    }

    private static String sanitizeJson(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ").replace("\r", " ");
    }
}
