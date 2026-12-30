package com.andysu.host

import android.content.Context
import android.content.pm.ApplicationInfo
import android.net.ConnectivityManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.storage.StorageManager
import android.util.Log
import com.andysu.api.UpdateClient
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * The host's updater (also the recovery updater): HTTP transport around the core's sans-IO
 * session. Conditional manifest fetch (ETag), signature and policy checks in the core, resumable
 * downloads (Range), deltas with fallback to full blobs, staging, then apply per policy.
 */
class Updater(private val ctx: Context, private val cfg: Config, private val root: File) : UpdateClient {
    private val exec = Executors.newSingleThreadExecutor { r -> Thread(r, "andysu-updater") }
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var status = JSONObject().put("state", "idle")
    @Volatile private var listener: UpdateClient.Listener? = null
    @Volatile internal var recoveryStatus: ((String) -> Unit)? = null

    override fun checkNow() = checkAsync("user")
    override fun status(): String = status.toString()
    override fun setListener(listener: UpdateClient.Listener?) { this.listener = listener }
    override fun setApplyPolicy(policy: String?) = AndySU.setApplyPolicy(policy)
    override fun applyPolicy(): String = AndySU.applyPolicy()
    override fun setMode(mode: String?) = AndySU.setMode(mode)
    override fun mode(): String = AndySU.effectiveMode()
    override fun setAuthToken(token: String?) = Auth.set(root, token)
    override fun hasAuthToken(): Boolean = Auth.get(root) != null
    override fun applyNow() = main.post {
        if (status.optString("state") == "shell_update") exec.execute { ShellUpdate.install(ctx, status) }
        else {
            val result = AndySU.applyLiveResult()
            when (ApplyDecision.afterLive(result)) {
                "restart" -> restartNow()
                "stay" -> if (result != ApplyDecision.NONE) {
                    // A declined or blocked live swap is not overridden by relaunching the app.
                    setStatus(status.optString("state", "staged"), JSONObject(status.toString()).put("live", result))
                }
                else -> Unit
            }
        }
    }.let { }

    /** Host API level 4: the live part of [applyNow] alone; never restarts. Any thread. */
    override fun applyLive(): String {
        if (Looper.myLooper() == Looper.getMainLooper()) return AndySU.applyLiveResult()
        val result = java.util.concurrent.atomic.AtomicReference(ApplyDecision.NONE)
        val done = java.util.concurrent.CountDownLatch(1)
        main.post {
            try { result.set(AndySU.applyLiveResult()) } finally { done.countDown() }
        }
        return if (done.await(10, java.util.concurrent.TimeUnit.SECONDS)) result.get() else ApplyDecision.NONE
    }
    override fun restartNow() {
        UpdateMode.requestApplyPending(AndySU.root)
        Phoenix.relaunch(ctx, "restart requested")
    }

    /** A live swap commits in this process: without this, the status would keep saying "staged". */
    fun committed(release: String) {
        if (status.optString("state") == "staged" && status.optString("release") == release) {
            setStatus("up_to_date", JSONObject().put("release", release))
        }
    }

    fun checkAsync(trigger: String) = exec.execute { runCheck(trigger) }
    fun gcAsync() = exec.execute {
        try {
            val low = lowStorage()
            AndySU.gc(low)?.let { AndySU.emit("gc", JSONObject().put("result", it).put("low_storage", low)) }
        } catch (e: Exception) {
            Log.w(AndySU.TAG, "gc failed", e)
        }
    }

    private fun setStatus(state: String, extra: JSONObject? = null) {
        val s = JSONObject(extra?.toString() ?: "{}").put("state", state)
        status = s
        AndySU.emit("update_status", JSONObject().put("status", s))
        listener?.let { l -> main.post { l.onStatus(s.toString()) } }
        recoveryStatus?.invoke(state)
    }

    private fun networkAllowed(): Boolean {
        // A loopback remote (development, adb reverse) needs no network.
        val host = runCatching { URL(cfg.manifestUrl).host }.getOrDefault("")
        if (host == "127.0.0.1" || host == "localhost") return true
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        @Suppress("DEPRECATION")
        val active = cm.activeNetworkInfo
        if (active == null || !active.isConnected) return false
        return cfg.network != "unmetered" || !cm.isActiveNetworkMetered
    }

    private fun allocatable(): Long = testAllocatable() ?: try {
        if (Build.VERSION.SDK_INT >= 26) {
            val sm = ctx.getSystemService(StorageManager::class.java)
            sm.getAllocatableBytes(sm.getUuidForPath(root))
        } else root.usableSpace
    } catch (e: Exception) {
        root.usableSpace
    }

    /**
     * Test hook: a decimal byte count in `<root>/test_allocatable_bytes` stands in for the real
     * figure (read on every call). Only honoured by a debuggable app or a debuggable (userdebug
     * or eng) system build; a missing or invalid file means the real value.
     */
    private fun testAllocatable(): Long? {
        val debuggable = (ctx.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0 || Build.TYPE != "user"
        if (!debuggable) return null
        val n = runCatching { File(root, "test_allocatable_bytes").readText().trim().toLong() }.getOrNull()?.takeIf { it >= 0 } ?: return null
        Log.w(AndySU.TAG, "TEST: allocatable() overridden to $n bytes by test_allocatable_bytes")
        return n
    }

    private fun lowStorage() = allocatable() < 200L * 1024 * 1024

    /** Blocking; runs on the updater thread or a job thread. */
    @Synchronized
    fun runCheck(trigger: String) {
        if (mode() == "off") return
        if (trigger != "job" && !networkAllowed()) {
            setStatus("deferred", JSONObject().put("reason", "network policy ${cfg.network}"))
            return
        }
        setStatus("checking", JSONObject().put("trigger", trigger))
        val h = (Core.ok(Core.sessionNew(root.path, cfg.coreConfig(root), AndySU.random16())) as Number).toLong()
        try {
            val etag = Core.ok(Core.etag(root.path)) as String?
            val cached = File(root, "manifest.json").exists()
            val m = Http.get(cfg.manifestUrl, if (cached) etag else null)
            val outcome = if (m.code == 304) Core.obj(Core.sessionCheckCached(h, AndySU.nowS()))
            else {
                val sig = Http.get(cfg.manifestUrl + ".sig", null)
                Core.obj(Core.sessionCheck(h, cfg.manifestUrl, m.body, sig.body, m.etag, AndySU.nowS()))
            }
            outcome.put("not_modified", m.code == 304)
            when (outcome.getString("outcome")) {
                "up_to_date" -> setStatus("up_to_date", outcome)
                "shell_update" -> {
                    when (mode()) {
                        "off" -> setStatus("deferred", JSONObject().put("reason", "mode off"))
                        "check_only" -> setStatus("available", outcome)
                        else -> setStatus("shell_update", outcome)
                    }
                }
                "update" -> {
                    when (mode()) {
                        "off" -> return setStatus("deferred", JSONObject().put("reason", "mode off"))
                        "check_only" -> return setStatus("available", outcome)
                    }
                    if (!outcome.optBoolean("already_staged")) {
                        val need = outcome.optLong("download_bytes")
                        if (need * 2 > allocatable()) {
                            AndySU.gc(true)
                            if (need * 2 > allocatable()) return setStatus("error", JSONObject().put("code", "no_space").put("needed", need))
                        }
                        setStatus("downloading", outcome)
                        download(h)
                        when (mode()) {
                            "off" -> return setStatus("deferred", JSONObject().put("reason", "mode off"))
                            "check_only" -> return setStatus("available", outcome)
                        }
                        Core.ok(Core.sessionStage(h))
                    }
                    setStatus("staged", outcome)
                    if (trigger == "recovery") Phoenix.relaunch(ctx, "recovery update staged")
                    if (mode() == "auto") main.post { if (mode() == "auto") AndySU.onStaged(outcome) }
                }
            }
        } catch (e: CoreException) {
            Log.w(AndySU.TAG, "update check rejected: ${e.code}: ${e.message}")
            setStatus("error", JSONObject().put("code", e.code).put("message", e.message))
        } catch (e: IOException) {
            Log.w(AndySU.TAG, "update check failed: $e")
            setStatus("error", JSONObject().put("code", "net").put("message", e.toString()))
        } finally {
            Core.sessionFree(h)
        }
    }

    private fun download(h: Long) {
        repeat(4) {
            if (mode() == "off" || mode() == "check_only") return
            val plan = Core.arr(Core.sessionPlan(h))
            if (plan.length() == 0) return
            for (i in 0 until plan.length()) {
                if (mode() == "off" || mode() == "check_only") return
                val f = plan.getJSONObject(i)
                if (!fetchOne(h, f)) {
                    if (mode() == "off" || mode() == "check_only") return
                    if (f.getString("kind") == "delta") Core.ok(Core.sessionSkipDelta(h, f.getString("key")))
                    else throw IOException("could not download ${f.getString("key")}")
                }
            }
        }
    }

    private fun fetchOne(h: Long, f: JSONObject): Boolean {
        val key = f.getString("key")
        val dest = File(f.getString("dest"))
        val size = f.getLong("size")
        val urls = f.getJSONArray("urls")
        for (u in 0 until urls.length()) {
            val retries = TransferRetries()
            while (mode() != "off" && mode() != "check_only") {
                val offset = dest.length().takeIf { it <= size } ?: 0L
                try {
                    if (!dest.exists() || dest.length() != size) {
                        if (offset > 0) AndySU.emit("resume", JSONObject().put("key", key).put("offset", offset))
                        Http.download(urls.getString(u), dest, offset, size)
                    }
                    Core.ok(Core.sessionComplete(h, key))
                    return true
                } catch (e: CoreException) {
                    Log.w(AndySU.TAG, "verification failed for $key: ${e.message}")
                    break // wrong bytes from this URL: next URL (or, for a delta, the full blob)
                } catch (e: IOException) {
                    Log.w(AndySU.TAG, "download of $key interrupted: $e")
                    val saved = dest.length()
                    AndySU.emit("download_interrupted", JSONObject().put("key", key).put("offset", saved)
                        .put("size", size).put("error", e.toString()))
                    val delay = retries.next(offset, saved) ?: break
                    Thread.sleep(delay)
                }
            }
        }
        return false
    }
}

// Count consecutive stalls separately from a slow connection that is still
// making progress. Also cap the latter so trickle responses cannot loop forever.
internal class TransferRetries {
    private var failures = 0
    private var stalled = 0
    fun next(before: Long, after: Long): Long? {
        stalled = if (after > before) 0 else stalled + 1
        if (++failures >= 24 || stalled >= 3) return null
        return 500L shl (stalled - 1).coerceAtLeast(0)
    }
}

internal object Http {
    class Res(val code: Int, val body: ByteArray, val etag: String?)

    private fun open(url: String): HttpURLConnection = (URL(url).openConnection() as HttpURLConnection).apply {
        connectTimeout = 15_000
        readTimeout = 30_000
        instanceFollowRedirects = true
        setRequestProperty("User-Agent", "AndySU/${Core.versionString()}")
        Auth.headerFor(url)?.let { setRequestProperty("Authorization", it) }
    }

    fun get(url: String, etag: String?): Res {
        val c = open(url)
        if (etag != null) c.setRequestProperty("If-None-Match", etag)
        try {
            val code = c.responseCode
            if (code == 304) return Res(304, ByteArray(0), etag)
            if (code !in 200..299) throw IOException("HTTP $code for $url")
            val body = c.inputStream.use { it.readBytes() }
            return Res(code, body, c.getHeaderField("ETag"))
        } finally {
            c.disconnect()
        }
    }

    /** Append `url` to `dest` from `offset` (Range); restart if the server ignores the range. */
    fun download(url: String, dest: File, offset: Long, size: Long) {
        download(open(url), dest, offset, size)
    }

    internal fun download(c: HttpURLConnection, dest: File, offset: Long, size: Long) {
        c.readTimeout = 90_000
        c.setRequestProperty("Accept-Encoding", "identity")
        if (offset > 0) c.setRequestProperty("Range", "bytes=$offset-")
        try {
            val code = c.responseCode
            if (code != 200 && code != 206) throw IOException("HTTP $code for ${c.url}")
            val limit = if (code == 206) {
                val range = c.getHeaderField("Content-Range").orEmpty()
                val end = Regex("bytes $offset-([0-9]+)/$size", RegexOption.IGNORE_CASE)
                    .matchEntire(range)?.groupValues?.get(1)?.toLongOrNull()
                if (end == null || end !in offset until size || dest.length() != offset)
                    throw IOException("invalid resume range: $range")
                end + 1
            } else size
            val start = if (code == 206) offset else 0L
            // A mirror ignoring Range may also cut out. Keep the longer
            // prefix until a replacement has made more progress.
            val replacement = if (code == 200 && offset > 0) File(dest.parentFile, dest.name + ".restart") else null
            c.inputStream.use { inp ->
                try {
                    FileOutputStream(replacement ?: dest, start > 0).use { out ->
                        val buf = ByteArray(64 * 1024)
                        var total = start
                        while (true) {
                            val n = inp.read(buf)
                            if (n < 0) break
                            if (n > limit - total) throw IOException("more bytes than expected")
                            out.write(buf, 0, n)
                            total += n
                        }
                        out.fd.sync()
                        if (total < size) throw IOException("connection closed at $total of $size bytes")
                    }
                } finally {
                    if (replacement != null) {
                        if (replacement.length() <= offset) replacement.delete()
                        else if (!replacement.renameTo(dest)) throw IOException("failed to replace partial download")
                    }
                }
            }
        } finally {
            c.disconnect()
        }
    }
}
