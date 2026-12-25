package com.virtualstage.daemon

import android.content.BroadcastReceiver
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.util.Log
import com.virtualstage.BuildConfig
import com.virtualstage.model.StageConstants
import java.io.File
import java.nio.charset.StandardCharsets
import org.json.JSONObject

/**
 * Caller-allowlisted ContentProvider exposing StageDaemon's active loopback endpoint
 * (port + bearer token) in memory to companion automation clients (FGA).
 * Works uniformly for both Shizuku (rootless) and Root+LSPosed modes, and supports
 * arbitrary renamed applicationIds via dynamic intent discovery.
 */
class FgaEndpointProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        if (method != METHOD_GET_ENDPOINT) return null
        val caller = callingPackage
        if (caller == null || caller !in ALLOWED_CALLERS) {
            Log.w(TAG, "Rejected unauthorized FGA bridge caller: $caller")
            return null
        }
        val appCtx = context?.applicationContext ?: return null
        DaemonClient.init(appCtx)

        // 1. Shizuku UserService path (works on non-root and root devices running Shizuku)
        readFromShizuku()?.let { return it }

        // 2. Root daemon fallback (reads VirtualStage's own private endpoint file)
        if (!BuildConfig.SHIZUKU_ONLY) {
            readFromLocalFile(appCtx)?.let { return it }
        }

        return null
    }

    private fun readFromShizuku(): Bundle? {
        return try {
            if (!ShizukuBridge.isBound()) {
                if (!ShizukuBridge.isReady() || !ShizukuBridge.ensureBound(timeoutMs = 3000L)) {
                    return null
                }
            }
            val raw = ShizukuBridge.executeCommand("BRIDGE_ENDPOINT") ?: return null
            parseEndpointBundle(raw, mode = "shizuku")
        } catch (t: Throwable) {
            Log.w(TAG, "Shizuku BRIDGE_ENDPOINT query failed: ${t.message}")
            null
        }
    }

    private fun readFromLocalFile(appCtx: Context): Bundle? {
        return try {
            val file = File(appCtx.filesDir, StageConstants.DAEMON_APP_ENDPOINT_FILE)
            if (!file.isFile) return null
            val raw = file.readText(StandardCharsets.UTF_8).trim()
            if (raw.isEmpty()) return null
            parseEndpointBundle(raw, mode = "root")
        } catch (t: Throwable) {
            Log.w(TAG, "Local endpoint read failed: ${t.message}")
            null
        }
    }

    private fun parseEndpointBundle(rawJson: String, mode: String): Bundle? {
        val obj = JSONObject(rawJson)
        if (obj.has("ok") && !obj.optBoolean("ok", false)) return null
        val port = obj.optInt("port", -1)
        val token = obj.optString("token", "").trim()
        val pid = obj.optInt("pid", -1)
        if (port !in 1..65535 || token.length < 32) return null
        return Bundle().apply {
            putInt(KEY_PORT, port)
            putString(KEY_TOKEN, token)
            putInt(KEY_PID, pid)
            putString(KEY_MODE, mode)
        }
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int = 0

    companion object {
        private const val TAG = "VirtualStage-FgaBridge"
        private const val METHOD_GET_ENDPOINT = "get_endpoint"
        private const val KEY_PORT = "port"
        private const val KEY_TOKEN = "token"
        private const val KEY_PID = "pid"
        private const val KEY_MODE = "mode"

        private val ALLOWED_CALLERS = setOf(
            "io.github.fate_grand_automata",
            "io.github.fate_grand_automata.debug",
            "io.github.fate_grand_automata.test"
        )
    }
}

/**
 * Lightweight discovery anchor allowing FGA to locate FgaEndpointProvider dynamically
 * regardless of whether this build uses the default or a renamed applicationId.
 */
class FgaBridgeDiscoveryReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        // Discovery marker only; endpoints are served via FgaEndpointProvider.
    }
}
