package dev.hcsync

import android.content.Context
import android.content.Intent
import androidx.activity.result.contract.ActivityResultContract

/**
 * Options for the drop-in Connect screen. Colors can also be themed by overriding hcsync_bg / hcsync_text /
 * hcsync_text_secondary / hcsync_accent in your res/values and res/values-night.
 *
 * @param userToken user token minted by YOUR server (POST /v1/user-tokens); the screen calls [HcSync.configure] with it.
 * @param types data types to sync (keys of [SUPPORTED]).
 * @param labels optional overrides of the human label shown for a type, e.g. "steps" to "Daily steps".
 * @param accentColor ARGB color for buttons; null uses the hcsync_accent resource.
 * @param requestBackground ask for background sync too, with an explanation (skipped on devices that don't support it).
 */
data class ConnectOptions(
    val appName: String,
    val userToken: String,
    val types: Set<String> = setOf("steps", "sleep", "heart_rate"),
    val labels: Map<String, String> = emptyMap(),
    val privacyUrl: String? = null,
    val accentColor: Int? = null,
    val requestBackground: Boolean = true,
    val backfillDays: Long = 30,
    /** Opt in to Health Connect's history permission so [backfillDays] may exceed 30. Beta; needs the Play health declaration. */
    val history: Boolean = false,
) : java.io.Serializable

sealed class ConnectResult {
    /** Permissions granted and the first sync finished; [uploaded] = records the server stored. */
    data class Connected(val uploaded: Int) : ConnectResult()
    /** The user backed out. */
    object Cancelled : ConnectResult()
    /** Connecting failed. For [ErrorKind.Unavailable] the recovery Intent is not carried across; call [HcSync.availability]. */
    data class Failed(val kind: ErrorKind) : ConnectResult()
}

/** What the Connect screen asks the user to do after an error. */
enum class ErrorAction { Retry, Permissions, Install, Close }

data class ErrorGuidance(val message: String, val action: ErrorAction)

/** Plain-language, actionable text for each error kind. */
fun guidanceFor(kind: ErrorKind, appName: String): ErrorGuidance = when (kind) {
    is ErrorKind.Unavailable -> when (kind.availability) {
        is Availability.NotInstalled -> ErrorGuidance("$appName needs the Health Connect app. Install it, then come back.", ErrorAction.Install)
        is Availability.UpdateRequired -> ErrorGuidance("Health Connect needs an update before $appName can use it.", ErrorAction.Install)
        else -> ErrorGuidance("This device does not support Health Connect, so $appName cannot read your health data.", ErrorAction.Close)
    }
    is ErrorKind.PermissionDenied -> ErrorGuidance("$appName was not allowed to read your health data. Allow access to continue.", ErrorAction.Permissions)
    ErrorKind.BackgroundNotAllowed -> ErrorGuidance("Background access is off. $appName will sync while it is open.", ErrorAction.Close)
    ErrorKind.Network -> ErrorGuidance("No connection. Check your internet and try again.", ErrorAction.Retry)
    ErrorKind.Auth -> ErrorGuidance("Your session has expired. Close this screen and sign in to $appName again.", ErrorAction.Close)
    ErrorKind.PlanLimit -> ErrorGuidance("$appName has reached its sync limit. Please contact the app's support.", ErrorAction.Close)
    is ErrorKind.Server -> if (kind.retryable || kind.status == 0) ErrorGuidance("The server had a problem. Try again in a moment.", ErrorAction.Retry)
        else ErrorGuidance("Something went wrong (error ${kind.status}). Please contact the app's support.", ErrorAction.Close)
    ErrorKind.NotConfigured -> ErrorGuidance("$appName is not set up correctly. Please contact the app's support.", ErrorAction.Close)
}

/** Human label and the reason shown on the explanation screen. */
data class TypeInfo(val label: String, val why: String)

private val INFO = mapOf(
    "steps" to TypeInfo("Steps", "to show your daily activity"),
    "distance" to TypeInfo("Distance", "to show how far you move"),
    "active_calories" to TypeInfo("Active calories", "to show energy burned through activity"),
    "total_calories" to TypeInfo("Total calories", "to show your overall energy use"),
    "heart_rate" to TypeInfo("Heart rate", "to show your heart rate through the day"),
    "resting_heart_rate" to TypeInfo("Resting heart rate", "to track your fitness over time"),
    "hrv" to TypeInfo("Heart rate variability", "to estimate recovery and stress"),
    "spo2" to TypeInfo("Blood oxygen", "to show your blood oxygen level"),
    "sleep" to TypeInfo("Sleep", "to show how long and how well you sleep"),
    "exercise" to TypeInfo("Workouts", "to list your exercise sessions"),
    "weight" to TypeInfo("Weight", "to track weight changes"),
)

fun typeInfo(type: String, labels: Map<String, String> = emptyMap()): TypeInfo {
    val base = INFO[type] ?: TypeInfo(type.replace('_', ' ').replaceFirstChar { it.uppercase() }, "to include it in your health summary")
    return labels[type]?.let { base.copy(label = it) } ?: base
}

/** Black or white, whichever is readable on [color] (WCAG relative luminance). */
fun onAccent(color: Int): Int {
    fun ch(v: Int): Double = (v / 255.0).let { if (it <= 0.03928) it / 12.92 else Math.pow((it + 0.055) / 1.055, 2.4) }
    val l = 0.2126 * ch(color shr 16 and 0xFF) + 0.7152 * ch(color shr 8 and 0xFF) + 0.0722 * ch(color and 0xFF)
    return if (l > 0.179) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
}

/** Wire form of a [ConnectResult] (Intent extras), kept free of Android types so it can be unit-tested. */
internal data class Encoded(val code: Int, val uploaded: Int = 0, val kind: String? = null, val status: Int = 0, val missing: List<String> = emptyList())

internal const val RESULT_FAILED = 1 // Activity.RESULT_FIRST_USER
internal const val RESULT_OK = -1
internal const val RESULT_CANCELED = 0

internal fun encode(r: ConnectResult): Encoded = when (r) {
    is ConnectResult.Connected -> Encoded(RESULT_OK, uploaded = r.uploaded)
    ConnectResult.Cancelled -> Encoded(RESULT_CANCELED)
    is ConnectResult.Failed -> when (val k = r.kind) {
        is ErrorKind.Server -> Encoded(RESULT_FAILED, kind = "Server", status = k.status)
        is ErrorKind.PermissionDenied -> Encoded(RESULT_FAILED, kind = "PermissionDenied", missing = k.missing.toList())
        is ErrorKind.Unavailable -> Encoded(RESULT_FAILED, kind = "Unavailable")
        ErrorKind.BackgroundNotAllowed -> Encoded(RESULT_FAILED, kind = "BackgroundNotAllowed")
        ErrorKind.Network -> Encoded(RESULT_FAILED, kind = "Network")
        ErrorKind.Auth -> Encoded(RESULT_FAILED, kind = "Auth")
        ErrorKind.PlanLimit -> Encoded(RESULT_FAILED, kind = "PlanLimit")
        ErrorKind.NotConfigured -> Encoded(RESULT_FAILED, kind = "NotConfigured")
    }
}

internal fun decode(e: Encoded): ConnectResult = when (e.code) {
    RESULT_OK -> ConnectResult.Connected(e.uploaded)
    RESULT_FAILED -> ConnectResult.Failed(when (e.kind) {
        "Server" -> ErrorKind.Server(e.status)
        "PermissionDenied" -> ErrorKind.PermissionDenied(e.missing.toSet())
        "Unavailable" -> ErrorKind.Unavailable(Availability.Unsupported)
        "BackgroundNotAllowed" -> ErrorKind.BackgroundNotAllowed
        "Network" -> ErrorKind.Network
        "Auth" -> ErrorKind.Auth
        "PlanLimit" -> ErrorKind.PlanLimit
        else -> ErrorKind.NotConfigured
    })
    else -> ConnectResult.Cancelled
}

internal const val EXTRA_OPTIONS = "dev.hcsync.options"

internal class ConnectContract : ActivityResultContract<ConnectOptions, ConnectResult>() {
    override fun createIntent(context: Context, input: ConnectOptions) =
        Intent(context, ConnectActivity::class.java).putExtra(EXTRA_OPTIONS, input.copy(types = LinkedHashSet(input.types), labels = LinkedHashMap(input.labels))) // callers pass views like SUPPORTED.keys, which are not Serializable

    override fun parseResult(resultCode: Int, intent: Intent?): ConnectResult = decode(Encoded(
        resultCode, intent?.getIntExtra("uploaded", 0) ?: 0, intent?.getStringExtra("kind"),
        intent?.getIntExtra("status", 0) ?: 0, intent?.getStringArrayExtra("missing")?.toList() ?: emptyList()))
}

internal fun Encoded.toIntent() = Intent().putExtra("uploaded", uploaded).putExtra("kind", kind).putExtra("status", status).putExtra("missing", missing.toTypedArray())
