package dev.hcsync.sample

import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.text.method.LinkMovementMethod
import android.text.util.Linkify
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import dev.hcsync.*
import kotlinx.coroutines.launch

/** Paste a user token (hcs_user_…, minted by YOUR server via POST /v1/user-tokens) or open hcsync://connect/<token>; then Connect, then Sync now. */
class MainActivity : ComponentActivity() {
    private val connect = registerForActivityResult(HcSync.connectContract()) { r ->
        if (r is ConnectResult.Connected) HcSync.start(this)
    }

    private lateinit var token: EditText
    private lateinit var status: TextView

    /** hcsync://connect/<token>: fill the field only. The user still taps Connect and sees the consent screen. */
    private fun fromLink(i: Intent?) {
        val t = i?.data?.takeIf { it.scheme == "hcsync" && it.host == "connect" }?.lastPathSegment ?: return
        if (Regex("^hcs_user_[A-Za-z0-9_.-]+$").matches(t)) {
            token.setText(t)
            // Anyone can send a link. Name the destination so a link from someone else is not followed blindly.
            status.text = "A link filled in a token for project ${t.removePrefix("hcs_user_").substringBefore('.')}.\nContinue only if you made this link in your own HC Sync dashboard: your health data will be uploaded to that project.\nThen tap Connect."
        }
        else status.text = "That link has no valid user token."
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); fromLink(intent) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        token = EditText(this).apply { hint = "User token (hcs_user_…)"; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD }
        status = TextView(this).apply { textSize = 16f; setPadding(0, 32, 0, 0) }
        fun button(label: String, onClick: () -> Unit) = Button(this).apply { text = label; setOnClickListener { onClick() } }

        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true // Android 15 draws edge to edge; without this the token field sits under the app bar
            setPadding(48, 48, 48, 48)
            addView(token, LinearLayout.LayoutParams(MATCH_PARENT, -2))
            addView(button("Connect") {
                val t = token.text.toString().trim()
                if (t.startsWith("hcs_user_")) {
                    val projectId = t.removePrefix("hcs_user_").substringBefore('.')
                    val collectConsent = CheckBox(this@MainActivity).apply {
                        text = "I consent to HC Sync collecting the health data I allow on the next screens."
                    }
                    val shareConsent = CheckBox(this@MainActivity).apply {
                        text = "I consent to HC Sync making this data available to the owner of project $projectId."
                    }
                    val content = LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.VERTICAL
                        val padding = (24 * resources.displayMetrics.density).toInt()
                        setPadding(padding, 0, padding, padding)
                        addView(TextView(this@MainActivity).apply {
                            autoLinkMask = Linkify.WEB_URLS
                            text = "HC Sync, run by Shahar Frish in Israel, will upload the Health Connect data you allow on the next screens to project $projectId, stored in the United States: the last 30 days now, then about every hour. Records are deleted automatically once they are 13 months old.\n\n" +
                                "To stop, tap Log out or remove access in Health Connect settings. To erase the data: if you made this link in your own dashboard, use Delete this phone's data there; otherwise email us.\n\n" +
                                "Privacy policy: https://hcsync.dev/privacy\nConsumer health data policy: https://hcsync.dev/consumer-health-data"
                            movementMethod = LinkMovementMethod.getInstance()
                        })
                        addView(collectConsent)
                        addView(shareConsent)
                    }
                    val dialog = AlertDialog.Builder(this@MainActivity)
                        .setTitle("Your consent")
                        .setView(ScrollView(this@MainActivity).apply { addView(content) })
                        .setPositiveButton("Continue") { _, _ ->
                            connect.launch(ConnectOptions(appName = "HC Sync Sample", userToken = t, types = SUPPORTED.keys, privacyUrl = "https://hcsync.dev/privacy"))
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                    val continueButton = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                    continueButton.isEnabled = false
                    collectConsent.setOnCheckedChangeListener { _, checked ->
                        continueButton.isEnabled = checked && shareConsent.isChecked
                    }
                    shareConsent.setOnCheckedChangeListener { _, checked ->
                        continueButton.isEnabled = collectConsent.isChecked && checked
                    }
                }
                else status.text = "Paste a user token (hcs_user_…) first"
            })
            // Sync now never takes the token from the field: only Connect (with its consent screen) may set where data goes.
            addView(button("Sync now") { lifecycleScope.launch { HcSync.syncNow(this@MainActivity) } })
            addView(button("Log out") { lifecycleScope.launch { HcSync.logout(this@MainActivity) } })
            addView(status)
        })

        lifecycleScope.launch { HcSync.state.collect { status.text = describe(it) } }
        fromLink(intent) // after the collector's first (Idle) emission, which would overwrite the message
    }

    private fun describe(s: SyncState): String = when (s) {
        SyncState.Idle -> "Idle"
        is SyncState.Syncing -> "Syncing… ${s.progress} stored"
        is SyncState.Synced -> "Synced at ${s.at}\nuploaded ${s.uploaded}, rejected ${s.rejected}" + if (s.rebackfilled) "\n(re-backfilled: change token expired)" else ""
        is SyncState.Error -> "Error: ${s.kind::class.simpleName}\n${s.message}"
    }
}
