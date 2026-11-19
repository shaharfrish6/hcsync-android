package dev.hcsync

import android.app.Application
import android.content.Context
import android.os.Handler
import android.os.Looper
import java.util.concurrent.atomic.AtomicBoolean
import androidx.activity.result.contract.ActivityResultContract
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.HealthConnectFeatures
import androidx.health.connect.client.PermissionController
import androidx.health.connect.client.changes.DeletionChange
import androidx.health.connect.client.changes.UpsertionChange
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.request.ChangesTokenRequest
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import androidx.work.*
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.time.Duration
import java.time.Instant
import java.util.concurrent.TimeUnit

/**
 * Uploads Health Connect data to HcSync so your backend gets it by REST, webhook or MCP.
 *
 *   // userToken comes from YOUR server: POST /v1/user-tokens with your secret key (never ship the secret key in the app).
 *   HcSync.configure(context, userToken = "hcs_user_…", types = setOf("steps", "sleep", "heart_rate"))
 *   registerForActivityResult(HcSync.permissionContract()) { granted -> if (granted.isNotEmpty()) HcSync.start(context) }
 *   lifecycleScope.launch { HcSync.state.collect { render(it) } }   // Idle / Syncing / Synced / Error(kind)
 *   HcSync.syncOnAppStart(application)                                // optional, from Application.onCreate
 *
 * Declare in your manifest the android.permission.health.READ_* permissions for those types, and
 * READ_HEALTH_DATA_IN_BACKGROUND for hourly sync. Without it, call syncNow() while your app is open.
 *
 * Storage: the user token lives in the app's no-backup directory, so Auto Backup and device transfer never copy it; after a restore
 * the app must call configure() again. Change tokens and settings live in the app-private SharedPreferences file `hcsync.xml`; if that
 * file is restored, change tokens are dropped on the first sync (install id check) and the backfill window is re-read.
 */
object HcSync {
    private const val PREFS = "hcsync"
    private const val WORK = "hcsync-periodic"
    private const val BATCH = 500
    private const val PAGE_PAUSE_MS = 250L
    const val MAX_HISTORY_DAYS = 3650L
    var baseUrl = "https://hcsync.dev" // overridable for self-hosting/tests
    private val prefLock = Any()
    private val lock = Mutex() // the worker and an in-app syncNow() must not share change tokens concurrently

    /** Called with (record id, reason) for records the API refused as invalid. They are not retried: fix the data or report it. */
    @Volatile var onRejected: ((List<Pair<String, String>>) -> Unit)? = null

    fun isAvailable(context: Context) = HealthConnectClient.getSdkStatus(context) == HealthConnectClient.SDK_AVAILABLE
    // Kept for 0.1 callers; prefer availability().

    fun configure(context: Context, userToken: String, types: Set<String> = SUPPORTED.keys, backfillDays: Long = 30, history: Boolean = false) {
        require(userToken.startsWith("hcs_user_")) { "Pass a user token from POST /v1/user-tokens, not the secret key" }
        require(types.all { it in SUPPORTED }) { "Unsupported types: ${types - SUPPORTED.keys}" }
        // Health Connect only grants the last 30 days without the separate history permission (opt-in via history = true).
        require(backfillDays in 1..(if (history) MAX_HISTORY_DAYS else 30)) { "backfillDays must be 1-${if (history) MAX_HISTORY_DAYS else 30}" }
        val p = prefs(context)
        synchronized(prefLock) { // a running sync commits tokens under the same lock and checks the user key first
            // A different user or project must not inherit the previous one's change tokens.
            if (token(context) != userToken) p.edit().clear().apply()
            tokenFile(context).writeText(userToken)
            p.edit()
                .putStringSet("types", types).putLong("backfill", backfillDays).putBoolean("history", history)
                .apply()
        }
    }

    /**
     * Read permissions for the configured types, plus background read where the device supports it, plus
     * READ_HEALTH_DATA_HISTORY only if configure(history = true) and the device supports it. Beta: test on a device.
     */
    fun permissions(context: Context): Set<String> =
        types(context).map { HealthPermission.getReadPermission(SUPPORTED.getValue(it)) }.toSet() +
            (if (backgroundSupported(context)) setOf(HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND) else emptySet()) +
            (if (historyWanted(context)) setOf(HealthPermission.PERMISSION_READ_HEALTH_DATA_HISTORY) else emptySet())

    private fun historyWanted(context: Context) = prefs(context).getBoolean("history", false) && historySupported(context)

    private fun historySupported(context: Context) = isAvailable(context) &&
        HealthConnectClient.getOrCreate(context).features.getFeatureStatus(HealthConnectFeatures.FEATURE_READ_HEALTH_DATA_HISTORY) ==
            HealthConnectFeatures.FEATURE_STATUS_AVAILABLE

    private fun backgroundSupported(context: Context) = isAvailable(context) &&
        HealthConnectClient.getOrCreate(context).features.getFeatureStatus(HealthConnectFeatures.FEATURE_READ_HEALTH_DATA_IN_BACKGROUND) ==
            HealthConnectFeatures.FEATURE_STATUS_AVAILABLE

    /**
     * Drop-in connect flow: availability, explanation, permissions, first sync with live progress, summary.
     *
     *   val connect = registerForActivityResult(HcSync.connectContract()) { r ->
     *       if (r is ConnectResult.Connected) HcSync.start(this)
     *   }
     *   connect.launch(ConnectOptions(appName = "MyApp", userToken = token, privacyUrl = "https://…"))
     */
    fun connectContract(): ActivityResultContract<ConnectOptions, ConnectResult> = ConnectContract()

    fun permissionContract(): ActivityResultContract<Set<String>, Set<String>> = PermissionController.createRequestPermissionResultContract()

    /** Schedules a sync about every [hours] hours when online. Safe to call on every app start. */
    fun start(context: Context, hours: Long = 1) {
        val req = PeriodicWorkRequestBuilder<SyncWorker>(hours, TimeUnit.HOURS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(WORK, ExistingPeriodicWorkPolicy.KEEP, req)
    }

    fun stop(context: Context) = WorkManager.getInstance(context).cancelUniqueWork(WORK)

    private val _state = MutableStateFlow<SyncState>(SyncState.Idle)
    /** Live sync status. Collect from the UI; also updated by the background worker. */
    val state: StateFlow<SyncState> = _state.asStateFlow()

    /** Why Health Connect can or cannot be used right now, with an Intent that fixes it where possible. */
    fun availability(context: Context): Availability = availabilityOf(HealthConnectClient.getSdkStatus(context), context)

    /** Permissions from [permissions] that are not granted yet (empty if Health Connect is unavailable). */
    suspend fun missingPermissions(context: Context): Set<String> =
        if (!isAvailable(context)) emptySet()
        else permissions(context) - HealthConnectClient.getOrCreate(context).permissionController.getGrantedPermissions()

    /**
     * Stops background sync and forgets the user token and all change tokens. Waits for a running sync to finish first,
     * so it can't write tokens back afterwards. Does not delete data already uploaded (use DELETE /v1/users/{id} from your server).
     */
    suspend fun logout(context: Context) = lock.withLock {
        stop(context)
        synchronized(prefLock) { prefs(context).edit().clear().apply(); tokenFile(context).delete() }
        _state.value = SyncState.Idle
    }

    internal fun isConfiguredFor(context: Context, userToken: String) = token(context) == userToken

    /** Used by the connect screen when the user backs out: stop any scheduled sync and forget the token and settings without waiting. */
    internal fun forget(context: Context) {
        stop(context)
        synchronized(prefLock) { prefs(context).edit().clear().apply(); tokenFile(context).delete() }
    }

    private val appStartHooked = AtomicBoolean(false)
    private val appStartRunning = AtomicBoolean(false)

    /**
     * Syncs whenever the app comes to the foreground, at most once per [minIntervalMinutes] after a successful sync
     * (failed attempts are retried on the next foreground). Call once from Application.onCreate().
     * Needs configure() to have run (it is skipped silently until then). Results appear on [state].
     */
    fun syncOnAppStart(application: Application, minIntervalMinutes: Long = 15) {
        if (!appStartHooked.compareAndSet(false, true)) return
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val observer = object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                val p = prefs(application)
                val now = System.currentTimeMillis()
                if (token(application) == null || !debounceDue(now, p.getLong("lastSynced", 0), minIntervalMinutes * 60_000)) return
                if (!appStartRunning.compareAndSet(false, true)) return
                scope.launch {
                    try { if (syncNow(application) is SyncState.Synced) p.edit().putLong("lastSynced", System.currentTimeMillis()).apply() }
                    finally { appStartRunning.set(false) }
                }
            }
        }
        Handler(Looper.getMainLooper()).post { ProcessLifecycleOwner.get().lifecycle.addObserver(observer) } // observers must be added on the main thread
    }

    /**
     * One sync pass: a backfill the first time, then only what changed (Health Connect changes tokens).
     * Never throws for expected failures: returns the final state ([SyncState.Synced] or [SyncState.Error]) and publishes it on [state].
     *
     * Expired change tokens: Health Connect drops change tokens after ~30 days. The pass then re-reads the last `backfillDays`
     * (max 30) and reports `rebackfilled = true`. LIMITATION: deletions that happened while the token was expired cannot be
     * known, so those records stay on the server until you delete them there.
     *
     * [background] = called from WorkManager; a missing background-read permission is then reported as BackgroundNotAllowed.
     */
    suspend fun syncNow(context: Context, background: Boolean = false): SyncState = withContext(Dispatchers.IO) {
        lock.withLock {
            val tally = Tally()
            _state.value = SyncState.Syncing(0)
            var result: SyncState? = null
            try {
                result = try {
                    val rebackfilled = sync(context, background, tally)
                    SyncState.Synced(Instant.now(), tally.stored, tally.rejected, rebackfilled)
                } catch (e: HcSyncException) {
                    SyncState.Error(e.kind, e.message ?: e.kind.toString())
                } catch (e: java.io.IOException) {
                    SyncState.Error(ErrorKind.Network, e.message ?: "Network error")
                } catch (e: SecurityException) {
                    securityError(context, background)
                } catch (e: android.os.RemoteException) {
                    SyncState.Error(ErrorKind.Server(0), "Health Connect service error") // worker treats Server(0) as retry
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e // an IllegalStateException subclass; must not be reported as a sync error
                } catch (e: IllegalStateException) {
                    SyncState.Error(ErrorKind.Server(0), "Health Connect is busy; try again") // rate limit after the retries in withBackoff
                }
                result
            } finally {
                // Cancelled (stop/logout/worker cancel): don't leave the UI on "Syncing". CancellationException propagates.
                _state.value = result ?: SyncState.Idle
            }
        }
    }

    private suspend fun securityError(context: Context, background: Boolean): SyncState.Error {
        val missing = runCatching { missingPermissions(context) }.getOrDefault(emptySet())
        val bg = HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND
        return when {
            (missing - bg).isNotEmpty() -> SyncState.Error(ErrorKind.PermissionDenied(missing), "Health Connect permission missing: ${missing.joinToString()}")
            bg in missing || background -> SyncState.Error(ErrorKind.BackgroundNotAllowed, "Background read of Health Connect is not allowed")
            else -> SyncState.Error(ErrorKind.PermissionDenied(missing), "Health Connect refused the read")
        }
    }

    /** Retries a Health Connect read a few times with exponential backoff; rate limiting surfaces as IllegalStateException or RemoteException. */
    private suspend fun <T> withBackoff(block: suspend () -> T): T {
        var wait = 2_000L
        repeat(3) { try { return block() } catch (e: IllegalStateException) { delay(wait); wait *= 2 } catch (e: android.os.RemoteException) { delay(wait); wait *= 2 } }
        return block()
    }

    private class Tally { var stored = 0; var rejected = 0 }

    /** Returns true if a token expiry forced a re-backfill. */
    private suspend fun sync(context: Context, background: Boolean, tally: Tally): Boolean {
        val p = prefs(context)
        val key = token(context) ?: throw HcSyncException(ErrorKind.NotConfigured, "Call HcSync.configure first")
        val avail = availability(context)
        if (avail !is Availability.Available) throw HcSyncException(ErrorKind.Unavailable(avail), "Health Connect is not available: $avail")
        val client = HealthConnectClient.getOrCreate(context)
        val granted = client.permissionController.getGrantedPermissions()
        val classes = types(context).map { SUPPORTED.getValue(it) }.filter { HealthPermission.getReadPermission(it) in granted }.toSet()
        if (classes.isEmpty()) {
            val missing = permissions(context) - granted
            throw HcSyncException(ErrorKind.PermissionDenied(missing), "No Health Connect read permission granted: ${missing.joinToString()}")
        }
        if (background && backgroundSupported(context) && HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND !in granted)
            throw HcSyncException(ErrorKind.BackgroundNotAllowed, "READ_HEALTH_DATA_IN_BACKGROUND not granted")
        // Change tokens are per type. Drop tokens of types that are no longer granted (changes made meanwhile are unknowable)
        // and any leftover multi-type keys from 0.1/0.2.0, and tokens restored from a backup onto another install.
        commit(context, key) {
            val edit = p.edit()
            if (p.getString("install", null) != installId(context)) { staleTokenKeys(p.all.keys, emptySet()).forEach(edit::remove); edit.putString("install", installId(context)) }
            else staleTokenKeys(p.all.keys, classes.mapNotNull { it.simpleName }.toSet()).forEach(edit::remove)
            edit.apply()
        }
        var rebackfilled = false
        // Beyond 30 days only if opted in AND the user granted the history permission; otherwise fall back to 30 days.
        val days = effectiveBackfillDays(p.getLong("backfill", 30), p.getBoolean("history", false), HealthPermission.PERMISSION_READ_HEALTH_DATA_HISTORY in granted)
        val now = Instant.now()
        val since = now.minus(Duration.ofDays(days))
        for (cls in classes) {
            val tokenKey = "token:" + cls.simpleName
            var token = p.getString(tokenKey, null)
            if (token != null) {
                var done = false
                while (true) {
                    val res = try { client.getChanges(token!!) } catch (e: IllegalArgumentException) { null } // invalid token counts as expired
                    if (res == null || res.changesTokenExpired) { token = null; rebackfilled = true; break }
                    val ups = res.changes.filterIsInstance<UpsertionChange>().flatMap { toJson(it.record) }
                    val dels = res.changes.filterIsInstance<DeletionChange>().map { it.recordId }
                    upload(key, ups, tally)
                    if (dels.isNotEmpty()) delete(key, dels)
                    token = res.nextChangesToken
                    commit(context, key) { p.edit().putString(tokenKey, token).apply() }
                    if (!res.hasMore) { done = true; break }
                }
                if (done) continue
            }
            // Take the token first so nothing written during the backfill is missed.
            val fresh = client.getChangesToken(ChangesTokenRequest(recordTypes = setOf(cls)))
            // Windows of at most 30 days, oldest first, so a long history is read in small pages with backoff on rate limits.
            for ((from, to) in backfillWindows(since, now)) {
                var page: String? = null
                do {
                    val res = withBackoff { client.readRecords(ReadRecordsRequest(@Suppress("UNCHECKED_CAST") (cls as kotlin.reflect.KClass<Record>), TimeRangeFilter.between(from, to), pageSize = BATCH, pageToken = page)) }
                    upload(key, res.records.flatMap { toJson(it) }, tally)
                    page = res.pageToken.takeUnless { it.isNullOrEmpty() }
                } while (page != null)
                if (days > 30) delay(PAGE_PAUSE_MS) // be gentle with Health Connect's read quota during long backfills
            }
            commit(context, key) { p.edit().putString(tokenKey, fresh).apply() }
        }
        return rebackfilled
    }

    /** Runs [block] only if the configured user is still [key]; configure()/logout() for another user must not receive this user's tokens. */
    private fun commit(context: Context, key: String, block: () -> Unit) = synchronized(prefLock) {
        if (token(context) != key) throw HcSyncException(ErrorKind.NotConfigured, "User changed or logged out during sync")
        block()
    }

    private fun tokenFile(context: Context) = java.io.File(context.noBackupFilesDir, "hcsync-token")

    /**
     * The user token, kept out of Auto Backup. A token that 0.3.0 or earlier saved in SharedPreferences is moved here on first read
     * if this install has synced with it before; otherwise (never synced, or restored onto another install) it is dropped and the
     * app must configure() again.
     */
    private fun token(context: Context): String? = synchronized(prefLock) {
        val p = prefs(context)
        p.getString("key", null)?.let { old ->
            // Only a token this install is known to have used is kept; anything else may have arrived through a restore.
            if (p.getString("install", null) == installId(context)) tokenFile(context).writeText(old)
            p.edit().remove("key").apply()
        }
        runCatching { tokenFile(context).readText().trim() }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    /** Random per-install id in noBackupFilesDir: it is not restored by Auto Backup, so restored change tokens are detected and dropped. */
    private fun installId(context: Context): String = synchronized(prefLock) {
        val f = java.io.File(context.noBackupFilesDir, "hcsync-install-id")
        runCatching { f.readText().trim() }.getOrNull()?.takeIf { it.isNotEmpty() } ?: java.util.UUID.randomUUID().toString().also { f.writeText(it) }
    }

    /** Posts in batches of at most [BATCH] records and about 2 MB (the API accepts up to 4.5 MB per request). */
    private fun upload(key: String, rows: List<JSONObject>, tally: Tally) {
        var batch = JSONArray()
        var bytes = 0
        for (row in rows) {
            val size = row.toString().length
            if (batch.length() > 0 && (batch.length() >= BATCH || bytes + size > 2_000_000)) {
                send(key, batch, tally)
                batch = JSONArray(); bytes = 0
            }
            batch.put(row); bytes += size
        }
        if (batch.length() > 0) send(key, batch, tally)
    }

    private fun send(key: String, batch: JSONArray, tally: Tally) {
        val (code, text) = request("/v1/sync", key, JSONObject().put("records", batch))
        val (stored, rejected) = when {
            code == 400 && apiError(text) -> 0 to listOf("" to "batch refused: $text") // the API says every record is invalid; skip so the change token can advance
            else -> classify(code)?.let { throw HcSyncException(it, "HcSync upload failed ($code): $text") }
                ?: parseUpload(text, batch.length()) ?: throw HcSyncException(ErrorKind.Server(0), "HcSync upload: unexpected response") // retried; the change token does not advance
        }
        tally.stored += stored
        tally.rejected += if (code == 400) batch.length() else rejected.size
        _state.value = SyncState.Syncing(tally.stored)
        if (rejected.isNotEmpty()) runCatching { onRejected?.invoke(rejected) } // the upload itself succeeded
    }

    private fun delete(key: String, ids: List<String>) {
        for (part in ids.chunked(BATCH)) { // the API accepts at most 1,000 ids per request
            val (code, text) = request("/v1/sync/delete", key, JSONObject().put("ids", JSONArray(part)))
            // 400 will never succeed on retry; report it and move on so the change token can advance.
            if (code == 400 && apiError(text)) { runCatching { onRejected?.invoke(part.map { it to "delete refused: $text" }) }; continue }
            classify(code)?.let { throw HcSyncException(it, "HcSync delete failed ($code): $text") }
            // A 2xx that is not the API's reply (a proxy page, say) must not count as deleted: retry, and keep the change token.
            if (runCatching { JSONObject(text) }.getOrNull()?.has("deleted") != true) throw HcSyncException(ErrorKind.Server(0), "HcSync delete: unexpected response")
        }
    }

    private fun request(path: String, key: String, body: JSONObject): Pair<Int, String> {
        require(baseUrl.startsWith("https://")) { "baseUrl must be https" }
        val c = URL(baseUrl + path).openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"
            c.instanceFollowRedirects = false // the API never redirects; never resend a health payload or token to another URL
            c.doOutput = true
            c.connectTimeout = 15_000
            c.readTimeout = 30_000
            c.setRequestProperty("authorization", "Bearer $key")
            c.setRequestProperty("content-type", "application/json")
            c.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = c.responseCode
            return code to readCapped(if (code in 200..299) c.inputStream else c.errorStream)
        } finally {
            c.disconnect()
        }
    }

    /** True for the API's own error body ({"error": …}); a 400 from anything else (a proxy, a firewall) must not make records be skipped. */
    private fun apiError(text: String) = runCatching { JSONObject(text) }.getOrNull()?.has("error") == true

    /** Reads at most ~1 MB of a response so a misbehaving endpoint cannot exhaust memory. */
    private fun readCapped(s: java.io.InputStream?): String {
        if (s == null) return ""
        val r = s.bufferedReader(); val buf = CharArray(8192); val sb = StringBuilder()
        while (sb.length < 1_000_000) { val n = r.read(buf); if (n < 0) break; sb.append(buf, 0, n) }
        return sb.toString()
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun types(context: Context): Set<String> = prefs(context).getStringSet("types", null) ?: SUPPORTED.keys
}

class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = when (val s = HcSync.syncNow(applicationContext, background = true)) {
        is SyncState.Error -> when {
            s.kind.retryable || s.kind == ErrorKind.Server(0) -> Result.retry() // network, 5xx/429, Health Connect service hiccup
            else -> Result.failure() // auth, plan, permission, not installed, not configured: retrying won't fix it. The periodic job still runs next hour.
        }
        else -> Result.success()
    }
}
