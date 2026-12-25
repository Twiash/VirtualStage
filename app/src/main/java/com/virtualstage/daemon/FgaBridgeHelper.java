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
    private static final String[] BRIDGE_CLIENT_PACKAGES = new String[] {
            "io.github.fate_grand_automata",
            "io.github.fate_grand_automata.debug",
            "io.github.fate_grand_automata.test"
    };

    private FgaBridgeHelper() {
    }

    static void publishEndpoints(Context ctx, boolean shizukuMode, String json) {
        if (json == null || json.isEmpty()) return;
        for (String pkg : BRIDGE_CLIENT_PACKAGES) {
            try {
                File endpoint = resolveClientEndpointFile(ctx, pkg);
                if (endpoint != null) {
                    int uid = resolveClientUid(ctx, pkg, endpoint.getParentFile());
                    writeEndpointInPlaceOrCreate(endpoint, json, uid);
                } else {
                    writeEndpointInGlobalNs(shizukuMode, pkg, json, false);
                }
            } catch (Throwable t) {
                Log.w(TAG, "Failed publishing bridge endpoint for " + pkg + ": " + t.getMessage());
            }
        }
    }

    static void refreshEndpointsIfEmpty(Context ctx, boolean shizukuMode, int port, String token, int pid) {
        if (port <= 0 || token == null) return;
        String json = null;
        for (String pkg : BRIDGE_CLIENT_PACKAGES) {
            try {
                File endpoint = resolveClientEndpointFile(ctx, pkg);
                if (endpoint != null) {
                    if (!endpoint.exists() || endpoint.length() == 0L) {
                        if (json == null) {
                            json = new LoopbackEndpoint(port, token, pid).toJson();
                        }
                        int uid = resolveClientUid(ctx, pkg, endpoint.getParentFile());
                        writeEndpointInPlaceOrCreate(endpoint, json, uid);
                    }
                } else {
                    if (json == null) {
                        json = new LoopbackEndpoint(port, token, pid).toJson();
                    }
                    writeEndpointInGlobalNs(shizukuMode, pkg, json, true);
                }
            } catch (Throwable ignored) {
            }
        }
    }

    static void clearEndpoints(Context ctx, boolean shizukuMode) {
        for (String pkg : BRIDGE_CLIENT_PACKAGES) {
            try {
                File endpoint = resolveClientEndpointFile(ctx, pkg);
                if (endpoint != null && endpoint.exists()) {
                    DaemonLoopbackAuth.writeFileInPlace(endpoint, "");
                } else {
                    writeEndpointInGlobalNs(shizukuMode, pkg, "", false);
                }
            } catch (Throwable ignored) {
            }
        }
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

    private static File resolveClientEndpointFile(Context ctx, String pkg) {
        try {
            ApplicationInfo info = ctx.getPackageManager().getApplicationInfo(pkg, 0);
            if (info != null && info.dataDir != null && !info.dataDir.isEmpty()) {
                return new File(new File(info.dataDir, "files"), StageConstants.DAEMON_APP_ENDPOINT_FILE);
            }
        } catch (Throwable ignored) {
        }
        File filesDir = new File("/data/user/0/" + pkg + "/files");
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
            if (file.exists()) {
                DaemonLoopbackAuth.writeFileInPlace(file, json);
                return;
            }
            File parent = file.getParentFile();
            if (parent != null && !parent.exists()) {
                parent.mkdirs();
            }
            if (!DaemonLoopbackAuth.writeFileInPlace(file, json)) return;
            Os.chmod(file.getAbsolutePath(), 0600);
            if (ownerUid > 0) {
                Os.chown(file.getAbsolutePath(), ownerUid, ownerUid);
            }
            if (parent != null && parent.exists()) {
                syncSelinuxContext(parent.getAbsolutePath(), file.getAbsolutePath());
            }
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

    private static void writeEndpointInGlobalNs(boolean shizukuMode, String pkg, String json, boolean onlyIfEmpty) {
        if (shizukuMode || pkg == null || pkg.isEmpty()) return;
        String dir = "/data/user/0/" + pkg + "/files";
        String path = dir + "/" + StageConstants.DAEMON_APP_ENDPOINT_FILE;
        String cond = onlyIfEmpty ? "[ -d \"$1\" ] && [ ! -s \"$2\" ]" : "[ -d \"$1\" ]";
        String script = "if " + cond + "; then "
                + "printf '%s' \"$3\" > \"$2\"; "
                + "uid=$(stat -c %u \"$1\" 2>/dev/null); "
                + "if [ -n \"$uid\" ]; then chown \"$uid:$uid\" \"$2\" 2>/dev/null; fi; "
                + "chmod 600 \"$2\" 2>/dev/null; "
                + "ctx=$(ls -Zd \"$1\" 2>/dev/null | awk '{print $1}'); "
                + "if [ -n \"$ctx\" ]; then chcon \"$ctx\" \"$2\" 2>/dev/null; fi; "
                + "fi";
        try {
            java.lang.Process p = new ProcessBuilder(
                    "/system/bin/nsenter", "-t", "1", "-m", "--",
                    "/system/bin/sh", "-c", script, "_", dir, path, json
            ).start();
            p.waitFor(2, TimeUnit.SECONDS);
        } catch (Throwable t) {
            Log.w(TAG, "writeEndpointInGlobalNs failed for " + pkg + ": " + t.getMessage());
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
