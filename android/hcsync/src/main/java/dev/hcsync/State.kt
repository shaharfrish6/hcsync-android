package dev.hcsync

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.health.connect.client.HealthConnectClient
import org.json.JSONObject
import java.time.Instant

/** Observable via [HcSync.state]. */
sealed class SyncState {
    object Idle : SyncState()
    /** [progress] = records the server has stored so far in this pass. */
    data class Syncing(val progress: Int) : SyncState()
    /**
     * [uploaded] = records the server reported as stored; [rejected] = records it refused as invalid (see [HcSync.onRejected]).
     * [rebackfilled] = a Health Connect change token had expired, so this pass re-read the backfill window instead of the delta.
     */
    data class Synced(val at: Instant, val uploaded: Int, val rejected: Int, val rebackfilled: Boolean = false) : SyncState()
    data class Error(val kind: ErrorKind, val message: String) : SyncState()
}

sealed class ErrorKind {
    /** Health Connect app is missing or needs an update. Launch [Availability.intent] (Play Store). */
    data class Unavailable(val availability: Availability) : ErrorKind() { val intent: Intent? get() = availability.intent }
    /** None of the configured types is readable. [missing] are the permission strings to request. */
    data class PermissionDenied(val missing: Set<String>) : ErrorKind()
    /** Background sync needs READ_HEALTH_DATA_IN_BACKGROUND; the app can still sync while open. */
    object BackgroundNotAllowed : ErrorKind()
    object Network : ErrorKind()
    /** 401: token revoked, user deleted, or wrong key. Mint a new user token and call configure() again. */
    object Auth : ErrorKind()
    /** 402: plan limit reached. Retrying won't help until the plan changes. */
    object PlanLimit : ErrorKind()
    data class Server(val status: Int) : ErrorKind()
    object NotConfigured : ErrorKind()

    /** Whether a background retry could succeed on its own. */
    val retryable: Boolean get() = this is Network || (this is Server && (status >= 500 || status == 429))
}

/** Result of [HcSync.availability]. */
sealed class Availability {
    open val intent: Intent? get() = null
    object Available : Availability()
    data class NotInstalled(override val intent: Intent) : Availability()
    data class UpdateRequired(override val intent: Intent) : Availability()
    /** Device cannot run Health Connect (Android 8 and older, or unsupported hardware). No recovery. */
    object Unsupported : Availability()
}

internal const val HC_PACKAGE = "com.google.android.apps.healthdata"

internal fun storeIntent(context: Context) =
    Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$HC_PACKAGE&url=healthconnect%3A%2F%2Fonboarding"))
        .setPackage("com.android.vending").putExtra("overlay", true).putExtra("callerId", context.packageName)

internal fun availabilityOf(status: Int, context: Context): Availability = when (status) {
    HealthConnectClient.SDK_AVAILABLE -> Availability.Available
    HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED -> Availability.UpdateRequired(storeIntent(context))
    HealthConnectClient.SDK_UNAVAILABLE -> if (android.os.Build.VERSION.SDK_INT < 28 || isInstalled(context)) Availability.Unsupported else Availability.NotInstalled(storeIntent(context))
    else -> Availability.Unsupported
}

private fun isInstalled(context: Context) = runCatching { context.packageManager.getPackageInfo(HC_PACKAGE, 0) }.isSuccess

/** HTTP status to error kind (null = success). 400 is handled by the caller as "records rejected". */
internal fun classify(status: Int): ErrorKind? = when {
    status in 200..299 -> null
    status == 401 -> ErrorKind.Auth
    status == 402 -> ErrorKind.PlanLimit
    else -> ErrorKind.Server(status)
}

/** Parses a /v1/sync response: records the server stored, and the ones it rejected as (id, reason). Null if it is not the API's JSON. */
internal fun parseUpload(body: String, submitted: Int): Pair<Int, List<Pair<String, String>>>? {
    val o = runCatching { JSONObject(body) }.getOrNull()?.takeIf { it.has("stored") } ?: return null
    val rej = o.optJSONArray("rejected")
    val rejected = (0 until (rej?.length() ?: 0)).mapNotNull { rej!!.optJSONObject(it)?.let { r -> r.optString("id") to r.optString("error") } }
    return o.optInt("stored", submitted - rejected.size) to rejected
}

/** True when enough time passed since the last foreground sync attempt. */
internal fun debounceDue(now: Long, last: Long, minMs: Long) = last <= 0 || now - last >= minMs || now < last

internal class HcSyncException(val kind: ErrorKind, message: String) : Exception(message)

/** Stored "token:*" keys to delete: all of them except the per-type keys of [grantedTypes] (class simple names). */
internal fun staleTokenKeys(keys: Set<String>, grantedTypes: Set<String>) =
    keys.filter { it.startsWith("token:") && it.removePrefix("token:") !in grantedTypes }

/** Days to backfill: the requested window, capped at 30 unless history was opted in and its permission granted. */
internal fun effectiveBackfillDays(requested: Long, historyOptIn: Boolean, historyGranted: Boolean): Long =
    if (historyOptIn && historyGranted) requested else minOf(requested, 30)

/** Splits [since, now] into consecutive windows of at most 30 days, oldest first. */
internal fun backfillWindows(since: java.time.Instant, now: java.time.Instant): List<Pair<java.time.Instant, java.time.Instant>> {
    val out = ArrayList<Pair<java.time.Instant, java.time.Instant>>()
    var from = since
    while (from < now) { val to = minOf(from.plus(java.time.Duration.ofDays(30)), now); out += from to to; from = to }
    return out
}
