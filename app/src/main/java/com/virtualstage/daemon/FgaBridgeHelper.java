package com.virtualstage.daemon;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.system.Os;
import android.util.Log;
import com.virtualstage.model.DaemonLoopbackAuth;
import com.virtualstage.model.LoopbackEndpoint;
import com.virtualstage.model.StageConstants;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONObject;

/**
 * Isolated helper for companion automation clients (e.g. FGA) connecting to StageDaemon's
 * authenticated loopback socket. Kept out of StageDaemon/FrameCaptureService to minimize
 * merge conflicts with upstream VirtualStage releases.
 */
final class FgaBridgeHelper {

    private static final String TAG = StageConstants.DAEMON_TAG;
    private static final long REFRESH_INTERVAL_MS = 15_000L;
    private static final String[] BRIDGE_CLIENT_PACKAGES = new String[] {
            "io.github.fate_grand_automata",
            "io.github.fate_grand_automata.debug",
            "io.github.fate_grand_automata.test"
    };

    private static volatile Boolean isolatedMntNs;
    private static volatile long lastRefreshMs = 0L;

    private FgaBridgeHelper() {
    }

    static void publishEndpoints(Context ctx, boolean shizukuMode, String json) {
        if (json == null || json.isEmpty()) return;
        lastRefreshMs = System.currentTimeMillis();
        if (!shizukuMode && isIsolatedMountNamespace()) {
            syncAllEndpointsInGlobalNs(json, false);
            return;
        }
        for (String pkg : BRIDGE_CLIENT_PACKAGES) {
            try {
                File endpoint = resolveExistingClientEndpointFile(ctx, pkg);
                if (endpoint != null) {
                    int uid = resolveClientUid(ctx, pkg, endpoint.getParentFile());
                    writeEndpointInPlaceOrCreate(endpoint, json, uid);
                } else if (!shizukuMode) {
                    syncAllEndpointsInGlobalNs(json, false);
                    return;
                }
            } catch (Throwable t) {
                Log.w(TAG, "Failed publishing bridge endpoint for " + pkg + ": " + t.getMessage());
            }
        }
    }

    static void refreshEndpointsIfEmpty(Context ctx, boolean shizukuMode, int port, String token, int pid) {
        if (port <= 0 || token == null) return;
        long now = System.currentTimeMillis();
        if (now - lastRefreshMs < REFRESH_INTERVAL_MS) return;
        lastRefreshMs = now;

        String json = new LoopbackEndpoint(port, token, pid).toJson();
        if (!shizukuMode && isIsolatedMountNamespace()) {
            syncAllEndpointsInGlobalNs(json, true);
            return;
        }
        for (String pkg : BRIDGE_CLIENT_PACKAGES) {
            try {
                File endpoint = resolveExistingClientEndpointFile(ctx, pkg);
                if (endpoint != null) {
                    if (!endpointMatches(endpoint, json)) {
                        int uid = resolveClientUid(ctx, pkg, endpoint.getParentFile());
                        writeEndpointInPlaceOrCreate(endpoint, json, uid);
                    }
                } else if (!shizukuMode) {
                    syncAllEndpointsInGlobalNs(json, true);
                    return;
                }
            } catch (Throwable ignored) {
            }
        }
    }

    static void clearEndpoints(Context ctx, boolean shizukuMode) {
        if (!shizukuMode && isIsolatedMountNamespace()) {
            syncAllEndpointsInGlobalNs("", false);
            return;
        }
        for (String pkg : BRIDGE_CLIENT_PACKAGES) {
            try {
                File endpoint = resolveExistingClientEndpointFile(ctx, pkg);
                if (endpoint != null && endpoint.exists()) {
                    DaemonLoopbackAuth.writeFileInPlace(endpoint, "");
                } else if (!shizukuMode) {
                    syncAllEndpointsInGlobalNs("", false);
                    return;
                }
            } catch (Throwable ignored) {
            }
        }
    }

    static JSONObject buildEndpointJson(int port, String token, int pid) throws Exception {
        if (port <= 0 || token == null || token.isEmpty()) {
            return new JSONObject().put("ok", false).put("error", "loopback unavailable");
        }
        return new JSONObject()
                .put("ok", true)
                .put("port", port)
                .put("token", token)
                .put("pid", pid);
    }

    static JSONObject findStagedTaskJson(
            VirtualDisplayPool displayPool,
            VirtualDisplayPool.TaskQuery taskQuery,
            String pkgFilter
    ) throws Exception {
        Set<String> targets = new HashSet<>();
        if (pkgFilter != null && !pkgFilter.isEmpty()) {
            for (String p : pkgFilter.split(",")) {
                String trimmed = p.trim();
                if (!trimmed.isEmpty()) {
                    targets.add(trimmed);
                }
            }
        }
        for (VirtualDisplayPool.StageSlot slot : displayPool.snapshotSlots()) {
            if (slot.frameHolder.released) continue;
            List<StageDaemon.TaskSummary> tasks;
            try {
                tasks = taskQuery.queryTasksOnDisplay(slot.displayId);
            } catch (Throwable ignored) {
                continue;
            }
            for (StageDaemon.TaskSummary task : tasks) {
                if (task.packageName == null || task.packageName.isEmpty()) continue;
                boolean matched = targets.isEmpty() || targets.contains(task.packageName);
                if (!matched) {
                    for (String target : targets) {
                        if (task.packageName.startsWith(target)) {
                            matched = true;
                            break;
                        }
                    }
                }
                if (matched) {
                    VirtualDisplayPool.DisplayGeometry geo = displayPool.queryDisplayGeometry(slot);
                    return new JSONObject()
                            .put("ok", true)
                            .put("found", true)
                            .put("displayId", slot.displayId)
                            .put("taskId", task.taskId)
                            .put("packageName", task.packageName)
                            .put("width", geo.logicalWidth)
                            .put("height", geo.logicalHeight)
                            .put("dpi", slot.dpi)
                            .put("rotation", geo.rotation);
                }
            }
        }
        return new JSONObject().put("ok", true).put("found", false);
    }

    static void handleCaptureRgba(
            VirtualDisplayPool pool,
            FrameCaptureService captureService,
            String cmdLine,
            OutputStream rawOut
    ) throws IOException {
        int[] args = parseCaptureRgbaArgs(cmdLine);
        int displayId = args[0];
        int targetW = args[1];
        int targetH = args[2];
        OutputStream out = new BufferedOutputStream(rawOut, 65536);
        VirtualDisplayPool.StageSlot slot = pool.findSlotByDisplayId(displayId);
        FrameCaptureService.RawFrame frame = (slot != null && !slot.frameHolder.released)
                ? captureService.captureSlotRgbaScaled(slot, targetW, targetH)
                : null;
        writeRawFrame(out, frame);
        out.flush();
    }

    static void handleCaptureRgbaStream(
            VirtualDisplayPool pool,
            FrameCaptureService captureService,
            AtomicBoolean running,
            String cmdLine,
            InputStream rawIn,
            OutputStream rawOut
    ) throws IOException {
        int[] args = parseCaptureRgbaArgs(cmdLine);
        int displayId = args[0];
        int targetW = args[1];
        int targetH = args[2];
        OutputStream out = new BufferedOutputStream(rawOut, 65536);
        while (running.get()) {
            int cmd = rawIn.read();
            if (cmd == -1 || cmd == 'Q') {
                break;
            }
            if (cmd != 'C') {
                continue;
            }
            VirtualDisplayPool.StageSlot slot = pool.findSlotByDisplayId(displayId);
            if (slot == null || slot.frameHolder.released) {
                writeRawFrame(out, null);
                out.flush();
                break;
            }
            FrameCaptureService.RawFrame frame = captureService.captureSlotRgbaScaled(slot, targetW, targetH);
            writeRawFrame(out, frame);
            out.flush();
            if (frame == null) {
                break;
            }
        }
    }

    private static boolean isIsolatedMountNamespace() {
        Boolean cached = isolatedMntNs;
        if (cached != null) return cached;
        boolean isolated = false;
        try {
            String selfNs = Os.readlink("/proc/self/ns/mnt");
            String initNs = Os.readlink("/proc/1/ns/mnt");
            isolated = selfNs != null && initNs != null && !selfNs.equals(initNs);
        } catch (Throwable t) {
            Log.w(TAG, "Mount namespace check failed: " + t.getMessage());
        }
        isolatedMntNs = isolated;
        return isolated;
    }

    private static boolean endpointMatches(File endpoint, String expectedJson) {
        if (!endpoint.isFile()) return false;
        try {
            String current = new String(Files.readAllBytes(endpoint.toPath()), StandardCharsets.UTF_8).trim();
            return expectedJson.equals(current);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static File resolveExistingClientEndpointFile(Context ctx, String pkg) {
        File dataDir = null;
        try {
            ApplicationInfo info = ctx.getPackageManager().getApplicationInfo(pkg, 0);
            if (info != null && info.dataDir != null && !info.dataDir.isEmpty()) {
                dataDir = new File(info.dataDir);
            }
        } catch (Throwable ignored) {
        }
        if (dataDir == null) {
            dataDir = new File("/data/user/0/" + pkg);
        }
        if (!dataDir.isDirectory()) {
            return null;
        }
        try {
            if (Os.stat(dataDir.getAbsolutePath()).st_uid <= 0) {
                return null;
            }
        } catch (Throwable ignored) {
            return null;
        }
        File filesDir = new File(dataDir, "files");
        if (filesDir.isDirectory()) {
            return new File(filesDir, StageConstants.DAEMON_APP_ENDPOINT_FILE);
        }
        return null;
    }

    private static int resolveClientUid(Context ctx, String pkg, File filesDir) {
        try {
            ApplicationInfo info = ctx.getPackageManager().getApplicationInfo(pkg, 0);
            if (info != null && info.uid > 0) return info.uid;
        } catch (Throwable ignored) {
        }
        try {
            if (filesDir != null && filesDir.exists()) {
                return Os.stat(filesDir.getAbsolutePath()).st_uid;
            }
        } catch (Throwable ignored) {
        }
        return -1;
    }

    private static void writeEndpointInPlaceOrCreate(File file, String json, int ownerUid) {
        try {
            File parent = file.getParentFile();
            if (parent == null || !parent.isDirectory()) return;
            if (!DaemonLoopbackAuth.writeFileInPlace(file, json)) return;
            Os.chmod(file.getAbsolutePath(), 0600);
            if (ownerUid > 0) {
                Os.chown(file.getAbsolutePath(), ownerUid, ownerUid);
            }
            syncSelinuxContext(parent.getAbsolutePath(), file.getAbsolutePath());
        } catch (Throwable t) {
            Log.w(TAG, "Failed writing bridge endpoint " + file.getAbsolutePath() + ": " + t.getMessage());
        }
    }

    private static void syncSelinuxContext(String refDir, String targetFile) {
        try {
            String script = "ctx=$(ls -Zd \"$1\" 2>/dev/null | awk '{print $1}'); "
                    + "if [ -n \"$ctx\" ]; then chcon \"$ctx\" \"$2\" 2>/dev/null; fi";
            java.lang.Process p = new ProcessBuilder(
                    "/system/bin/sh", "-c", script, "_", refDir, targetFile
            ).start();
            p.waitFor(1, TimeUnit.SECONDS);
        } catch (Throwable ignored) {
        }
    }

    private static void syncAllEndpointsInGlobalNs(String json, boolean onlyIfDifferent) {
        String script = "json=\"$1\"; only_diff=\"$2\"; fname=\"$3\"; shift 3; "
                + "for pkg in \"$@\"; do "
                + "base=\"/data/user/0/$pkg\"; "
                + "[ -d \"$base\" ] || continue; "
                + "uid=$(stat -c %u \"$base\" 2>/dev/null); "
                + "[ -n \"$uid\" ] && [ \"$uid\" -gt 0 ] 2>/dev/null || continue; "
                + "dir=\"$base/files\"; "
                + "path=\"$dir/$fname\"; "
                + "if [ -z \"$json\" ]; then "
                + "if [ -f \"$path\" ]; then printf '' > \"$path\" 2>/dev/null; fi; "
                + "continue; "
                + "fi; "
                + "if [ ! -d \"$dir\" ]; then "
                + "mkdir -p \"$dir\" 2>/dev/null || continue; "
                + "chown \"$uid:$uid\" \"$dir\" 2>/dev/null; "
                + "chmod 771 \"$dir\" 2>/dev/null; "
                + "bctx=$(ls -Zd \"$base\" 2>/dev/null | awk '{print $1}'); "
                + "if [ -n \"$bctx\" ]; then chcon \"$bctx\" \"$dir\" 2>/dev/null; fi; "
                + "fi; "
                + "if [ \"$only_diff\" = \"1\" ] && [ -f \"$path\" ]; then "
                + "cur=$(cat \"$path\" 2>/dev/null); "
                + "if [ \"$cur\" = \"$json\" ]; then continue; fi; "
                + "fi; "
                + "printf '%s' \"$json\" > \"$path\" 2>/dev/null || continue; "
                + "chown \"$uid:$uid\" \"$path\" 2>/dev/null; "
                + "chmod 600 \"$path\" 2>/dev/null; "
                + "dctx=$(ls -Zd \"$dir\" 2>/dev/null | awk '{print $1}'); "
                + "if [ -n \"$dctx\" ]; then chcon \"$dctx\" \"$path\" 2>/dev/null; fi; "
                + "done";
        List<String> cmd = new ArrayList<>();
        cmd.add("/system/bin/nsenter");
        cmd.add("-t");
        cmd.add("1");
        cmd.add("-m");
        cmd.add("--");
        cmd.add("/system/bin/sh");
        cmd.add("-c");
        cmd.add(script);
        cmd.add("_");
        cmd.add(json != null ? json : "");
        cmd.add(onlyIfDifferent ? "1" : "0");
        cmd.add(StageConstants.DAEMON_APP_ENDPOINT_FILE);
        cmd.addAll(Arrays.asList(BRIDGE_CLIENT_PACKAGES));
        try {
            java.lang.Process p = new ProcessBuilder(cmd).start();
            p.waitFor(3, TimeUnit.SECONDS);
        } catch (Throwable t) {
            Log.w(TAG, "syncAllEndpointsInGlobalNs failed: " + t.getMessage());
        }
    }

    private static int[] parseCaptureRgbaArgs(String cmdLine) {
        int displayId = -1;
        int targetW = 0;
        int targetH = 0;
        if (cmdLine != null) {
            String[] parts = cmdLine.trim().split("\\s+");
            if (parts.length >= 2) {
                try {
                    displayId = Integer.parseInt(parts[1]);
                } catch (NumberFormatException ignored) {
                }
            }
            if (parts.length >= 4) {
                try {
                    targetW = Integer.parseInt(parts[2]);
                    targetH = Integer.parseInt(parts[3]);
                } catch (NumberFormatException ignored) {
                    targetW = 0;
                    targetH = 0;
                }
            }
        }
        return new int[] { displayId, targetW, targetH };
    }

    private static void writeIntLE(OutputStream out, int v) throws IOException {
        out.write(v & 0xFF);
        out.write((v >>> 8) & 0xFF);
        out.write((v >>> 16) & 0xFF);
        out.write((v >>> 24) & 0xFF);
    }

    private static void writeRawFrame(OutputStream out, FrameCaptureService.RawFrame frame) throws IOException {
        if (frame == null || frame.width <= 0 || frame.height <= 0 || frame.rgba == null) {
            writeIntLE(out, 0);
            writeIntLE(out, 0);
            return;
        }
        writeIntLE(out, frame.width);
        writeIntLE(out, frame.height);
        out.write(frame.rgba);
    }
}
