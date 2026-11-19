package dev.hcsync

import android.app.Activity
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Bundle
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.viewModels
import androidx.core.content.IntentCompat
import androidx.core.view.ViewCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

internal class ConnectModel : ViewModel() {
    enum class Step { Unavailable, Explain, Permissions, Sync }
    val step = MutableStateFlow(Step.Explain)
    val result = MutableStateFlow<SyncState?>(null) // outcome of OUR sync, not a stale HcSync.state
    val deniedNote = MutableStateFlow(false)
    var started = false
    var initialized = false
    var fresh = false // this screen saved a token that was not configured before
    var keep = false  // finished as Connected or Failed: the host decides what happens next

    fun runSync(app: android.app.Application) {
        result.value = null
        viewModelScope.launch { result.value = HcSync.syncNow(app) } // viewModelScope: survives rotation
    }
}

/** The screen behind [HcSync.connectContract]. Plain Views; state lives in a ViewModel so rotation keeps the step and the running sync. */
class ConnectActivity : ComponentActivity() {
    private val model by viewModels<ConnectModel>()
    private lateinit var o: ConnectOptions
    private lateinit var root: LinearLayout
    private val permissions = registerForActivityResult(HcSync.permissionContract()) { onPermissionResult() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        o = IntentCompat.getSerializableExtra(intent, EXTRA_OPTIONS, ConnectOptions::class.java) ?: return finishWith(ConnectResult.Failed(ErrorKind.NotConfigured))
        // Nothing is saved until the user taps Continue: backing out must not leave a new token for a scheduled sync to use.
        if (!o.userToken.startsWith("hcs_user_") || !o.types.all { it in SUPPORTED }) return finishWith(ConnectResult.Failed(ErrorKind.NotConfigured))
        title = o.appName
        root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(24), dp(24), dp(24), dp(24)) }
        setContentView(ScrollView(this).apply {
            setBackgroundColor(getColor(R.color.hcsync_bg)); isFillViewport = true
            fitsSystemWindows = true
            addView(root, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        })
        if (!model.initialized) { model.initialized = true; model.step.value = firstStep() }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { model.step.collect { render() } }
                launch { model.result.collect { render() } }
                launch { HcSync.state.collect { if (model.step.value == ConnectModel.Step.Sync && model.result.value == null) render() } }
                launch { model.deniedNote.collect { render() } }
            }
        }
    }

    override fun onResume() { // back from the Play Store: re-check
        super.onResume()
        if (::o.isInitialized && model.step.value == ConnectModel.Step.Unavailable && HcSync.availability(this) is Availability.Available) model.step.value = ConnectModel.Step.Explain
    }

    private fun firstStep() = if (HcSync.availability(this) is Availability.Available) ConnectModel.Step.Explain else ConnectModel.Step.Unavailable

    private fun finishWith(r: ConnectResult) {
        if (r !is ConnectResult.Cancelled) model.keep = true
        val e = encode(r)
        setResult(e.code, e.toIntent()); finish()
    }

    /** Backing out (Cancel, Not now or the back button) before the first sync finished removes a token this screen had just saved. */
    override fun onDestroy() {
        if (isFinishing && model.fresh && !model.keep && model.result.value !is SyncState.Synced) HcSync.forget(this)
        super.onDestroy()
    }

    // ---- rendering ----

    private fun render() {
        if (!::root.isInitialized) return
        root.removeAllViews()
        when (model.step.value) {
            ConnectModel.Step.Unavailable -> unavailable()
            ConnectModel.Step.Explain -> explain()
            ConnectModel.Step.Permissions -> permissionsStep()
            ConnectModel.Step.Sync -> syncStep()
        }
    }

    private fun unavailable() {
        val a = HcSync.availability(this)
        val g = guidanceFor(ErrorKind.Unavailable(a), o.appName)
        heading("Health Connect is needed"); body(g.message)
        a.intent?.let { i -> primary(if (a is Availability.UpdateRequired) "Update Health Connect" else "Install Health Connect") { runCatching { startActivity(i) } } }
        secondary("Cancel") { finishWith(ConnectResult.Cancelled) }
    }

    private fun explain() {
        heading("Connect ${o.appName} to Health Connect")
        body("${o.appName} will read the following data from Health Connect. You choose what to allow on the next screen.")
        o.types.forEach { t -> typeInfo(t, o.labels).let { body("${it.label}: ${it.why}", bullet = true) } }
        body("Your data is sent securely to ${o.appName} via HC Sync (hcsync.dev), on servers in the United States. You can disconnect at any time; that stops new uploads.", secondary = true)
        privacy()
        primary("Continue") {
            model.fresh = !HcSync.isConfiguredFor(this, o.userToken)
            if (runCatching { HcSync.configure(this, o.userToken, o.types, o.backfillDays, o.history) }.isFailure) finishWith(ConnectResult.Failed(ErrorKind.NotConfigured))
            else model.step.value = ConnectModel.Step.Permissions
        }
        secondary("Not now") { finishWith(ConnectResult.Cancelled) }
    }

    private fun permissionsStep() {
        heading("Allow access")
        body("Health Connect will ask you to allow reading: ${o.types.joinToString { typeInfo(it, o.labels).label }}.")
        if (wantsBackground()) body("It will also offer \"background access\", so ${o.appName} can keep your data up to date without you opening the app. This is optional.")
        if (o.history && HcSync.permissions(this).contains(HIST)) body("It may also ask to read your older history. This is optional; without it only the last 30 days are used.")
        if (model.deniedNote.value) body("Access was not granted. ${o.appName} needs to read at least one data type to continue.", error = true)
        if (model.deniedNote.value && rationaleMissing()) body("Setup problem (for the app developer): on Android 14 and later Health Connect will not show its permission screen until AndroidManifest.xml declares the VIEW_PERMISSION_USAGE activity-alias with the HEALTH_PERMISSIONS category. See hcsync.dev/docs.", error = true)
        primary(if (model.deniedNote.value) "Try again" else "Allow access") { launchPermissions() }
        secondary("Cancel") { finishWith(ConnectResult.Cancelled) }
    }

    /** Android 14+: without this alias Health Connect closes the permission request at once ("App should support rationale intent"). */
    private fun rationaleMissing() = android.os.Build.VERSION.SDK_INT >= 34 && packageManager.queryIntentActivities(
        android.content.Intent("android.intent.action.VIEW_PERMISSION_USAGE").addCategory("android.intent.category.HEALTH_PERMISSIONS").setPackage(packageName), 0).isEmpty()
            .also { if (it) android.util.Log.e("HcSync", "Missing VIEW_PERMISSION_USAGE activity-alias (category HEALTH_PERMISSIONS); Health Connect will refuse the permission request. See https://hcsync.dev/docs") }

    private fun wantsBackground() = o.requestBackground && HcSync.permissions(this).contains(androidx.health.connect.client.permission.HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND)

    private fun requested() = HcSync.permissions(this).let { all -> if (o.requestBackground) all else all - BG }

    private val HIST = androidx.health.connect.client.permission.HealthPermission.PERMISSION_READ_HEALTH_DATA_HISTORY
    private val BG = androidx.health.connect.client.permission.HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND

    /** Runs a Health Connect query; expected service failures become a retryable error screen instead of crashing the host app. */
    private suspend fun <T> guarded(block: suspend () -> T): T? = try { block() }
    catch (e: kotlinx.coroutines.CancellationException) { throw e }
    catch (e: Exception) {
        if (e !is android.os.RemoteException && e !is IllegalStateException && e !is java.io.IOException && e !is SecurityException) throw e
        model.started = true // don't auto-run a sync behind the error; "Try again" resets this
        model.result.value = SyncState.Error(ErrorKind.Server(0), e.message ?: "Health Connect error")
        model.step.value = ConnectModel.Step.Sync
        null
    }

    private fun goSync() { model.started = false; model.result.value = null; model.step.value = ConnectModel.Step.Sync }

    private fun launchPermissions() {
        lifecycleScope.launch {
            val missing = guarded { HcSync.missingPermissions(this@ConnectActivity) } ?: return@launch
            val want = requested()
            // Ask for anything still missing (new types, background access); skip the dialog only when everything is granted.
            if ((want intersect missing).isNotEmpty()) permissions.launch(want) else goSync()
        }
    }

    private fun onPermissionResult() {
        lifecycleScope.launch {
            val missing = guarded { HcSync.missingPermissions(this@ConnectActivity) } ?: return@launch
            // Partial grants are fine as long as one data type (not just background access) is readable.
            if (HcSync.permissions(this@ConnectActivity).minus(BG).minus(HIST).any { it !in missing }) { model.deniedNote.value = false; goSync() }
            else model.deniedNote.value = true
        }
    }

    private fun syncStep() {
        if (!model.started) { model.started = true; model.runSync(application) }
        val done = model.result.value
        when (done) {
            null -> {
                val p = (HcSync.state.value as? SyncState.Syncing)?.progress ?: 0
                heading("Syncing your data")
                root.addView(ProgressBar(this).apply { isIndeterminate = true; contentDescription = "Syncing" })
                body(if (p == 0) "Getting your data ready…" else "$p records uploaded so far", live = true)
            }
            is SyncState.Synced -> {
                heading("You're connected")
                body("${done.uploaded} records uploaded." + if (done.rejected > 0) " ${done.rejected} could not be used and were skipped." else "", live = true)
                body("${o.appName} will keep your data up to date.", secondary = true)
                primary("Done") { finishWith(ConnectResult.Connected(done.uploaded)) }
            }
            is SyncState.Error -> {
                val g = guidanceFor(done.kind, o.appName)
                heading("Couldn't finish connecting"); body(g.message, error = true, live = true)
                when (g.action) {
                    ErrorAction.Retry -> primary("Try again") { goSync(); render() }
                    ErrorAction.Permissions -> primary("Allow access") { model.step.value = ConnectModel.Step.Permissions } // goSync() resets started/result after the grant
                    ErrorAction.Install -> primary("Install Health Connect") { (done.kind as? ErrorKind.Unavailable)?.intent?.let { runCatching { startActivity(it) } } }
                    ErrorAction.Close -> Unit
                }
                secondary("Close") { finishWith(ConnectResult.Failed(done.kind)) }
            }
            else -> Unit
        }
    }

    // ---- view helpers (sp text, 48dp touch targets, headings and live regions for TalkBack) ----

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()
    private fun accent() = o.accentColor ?: getColor(R.color.hcsync_accent)

    private fun heading(t: String) = root.addView(TextView(this).apply {
        text = t; setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f); setTextColor(getColor(R.color.hcsync_text)); setTypeface(typeface, android.graphics.Typeface.BOLD)
        ViewCompat.setAccessibilityHeading(this, true); setPadding(0, 0, 0, dp(16))
    })

    private fun body(t: String, secondary: Boolean = false, bullet: Boolean = false, error: Boolean = false, live: Boolean = false) = root.addView(TextView(this).apply {
        text = if (bullet) "•  $t" else t
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        setTextColor(getColor(if (secondary) R.color.hcsync_text_secondary else R.color.hcsync_text))
        if (error) setTypeface(typeface, android.graphics.Typeface.BOLD)
        if (live) accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        setPadding(0, 0, 0, dp(12))
    })

    private fun primary(label: String, onClick: () -> Unit) = root.addView(Button(this).apply {
        text = label; isAllCaps = false; minHeight = dp(48)
        backgroundTintList = ColorStateList.valueOf(accent()); setTextColor(onAccent(accent()))
        contentDescription = label; setOnClickListener { onClick() }
    }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })

    private fun secondary(label: String, onClick: () -> Unit) = root.addView(Button(this).apply {
        text = label; isAllCaps = false; minHeight = dp(48)
        backgroundTintList = ColorStateList.valueOf(0); setTextColor(accent()); contentDescription = label; setOnClickListener { onClick() }
    }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) })

    private fun privacy() {
        val url = o.privacyUrl?.takeIf { it.startsWith("https://") } ?: return
        secondary("Privacy policy") { runCatching { startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, Uri.parse(url))) } }
    }
}
