# HC Sync for Android

Health Connect stores records on the phone and has no cloud API. Use the HC Sync Android SDK or the [React Native wrapper with its Expo plugin](react-native/README.md) to upload records your user allows. Your server can read them via REST or receive signed webhooks. AI assistants can access them through an MCP endpoint.

This repository contains the clients and examples only. The hosted HC Sync backend is closed source. REST and webhooks are free for up to 5 users. Paid plans start at US$5 a month.

[HC Sync docs](https://hcsync.dev/docs) · [Android sample](android/sample) · [Webhook receivers](examples/webhooks/README.md)

## Install

Add the HC Sync Maven repository to your existing Gradle settings.

```kotlin
// settings.gradle.kts
dependencyResolutionManagement {
    repositories {
        google(); mavenCentral()
        maven("https://hcsync.dev/maven") { content { includeGroup("dev.hcsync") } } // only this library is fetched from here
    }
}
```

Add the dependency to your app module.

```kotlin
// app/build.gradle.kts
dependencies {
    implementation("dev.hcsync:hcsync:0.3.1")
}
```

## Sync steps to your server

Create a project at [hcsync.dev](https://hcsync.dev). On your server, call `POST /v1/user-tokens` with your secret key and pass the resulting user token to your app. Keep the secret key and webhook secret on your server.

Adapt the [sample activity](android/sample/src/main/java/dev/hcsync/sample/MainActivity.kt) for steps only. Add the [manifest entries below](#permissions) and use this code in your AndroidX `ComponentActivity`. Call `connectSteps(userToken)` after the user agrees to share their data. Replace the app name and privacy URL with your own.

```kotlin
import androidx.activity.ComponentActivity
import dev.hcsync.*

class MainActivity : ComponentActivity() {
    private val connect = registerForActivityResult(HcSync.connectContract()) { r ->
        if (r is ConnectResult.Connected) HcSync.start(this)
    }

    fun connectSteps(userToken: String) {
        connect.launch(ConnectOptions(
            appName = "MyApp",
            userToken = userToken,
            types = setOf("steps"),
            privacyUrl = "https://example.com/privacy"
        ))
    }
}
```

The SDK explains what it will upload and links to your privacy policy. After the user taps Continue, it requests any missing Health Connect permissions and runs the first sync. After it succeeds, `HcSync.start(this)` schedules a sync about once an hour while online. Background reads require user permission.

## Permissions

In `AndroidManifest.xml`, put the permissions under `<manifest>` and merge the activity and alias into your existing `<application>`. Implement `.PrivacyActivity` to show your privacy policy. Android 14 and later require the alias for the Health Connect permission screen.

```xml
<uses-permission android:name="android.permission.health.READ_STEPS" />
<uses-permission android:name="android.permission.health.READ_HEALTH_DATA_IN_BACKGROUND" />

<application>
  <activity android:name=".PrivacyActivity" android:exported="true">
    <intent-filter><action android:name="androidx.health.ACTION_SHOW_PERMISSIONS_RATIONALE" /></intent-filter>
  </activity>
  <activity-alias android:name="ViewPermissionUsageActivity" android:exported="true"
      android:targetActivity=".PrivacyActivity" android:permission="android.permission.START_VIEW_PERMISSION_USAGE">
    <intent-filter>
      <action android:name="android.intent.action.VIEW_PERMISSION_USAGE" />
      <category android:name="android.intent.category.HEALTH_PERMISSIONS" />
    </intent-filter>
  </activity-alias>
</application>
```

For foreground-only sync, set `requestBackground = false` in `ConnectOptions`, omit the background permission and skip `HcSync.start(this)`. For later syncs, call `HcSync.syncNow(context)` from a coroutine while the app is open.

## Supported record types

Choose keys from [`SUPPORTED`](android/hcsync/src/main/java/dev/hcsync/Mapping.kt) for `ConnectOptions.types`. Declare only the corresponding read permissions, each prefixed with `android.permission.health.`. If you omit `types`, [the defaults](android/hcsync/src/main/java/dev/hcsync/Connect.kt) are `steps`, `sleep` and `heart_rate`.

| SDK key | Health Connect record | Permission suffix |
| --- | --- | --- |
| `steps` | `StepsRecord` | `READ_STEPS` |
| `distance` | `DistanceRecord` | `READ_DISTANCE` |
| `active_calories` | `ActiveCaloriesBurnedRecord` | `READ_ACTIVE_CALORIES_BURNED` |
| `total_calories` | `TotalCaloriesBurnedRecord` | `READ_TOTAL_CALORIES_BURNED` |
| `heart_rate` | `HeartRateRecord` | `READ_HEART_RATE` |
| `resting_heart_rate` | `RestingHeartRateRecord` | `READ_RESTING_HEART_RATE` |
| `hrv` | `HeartRateVariabilityRmssdRecord` | `READ_HEART_RATE_VARIABILITY` |
| `spo2` | `OxygenSaturationRecord` | `READ_OXYGEN_SATURATION` |
| `sleep` | `SleepSessionRecord` | `READ_SLEEP` |
| `exercise` | `ExerciseSessionRecord` | `READ_EXERCISE` |
| `weight` | `WeightRecord` | `READ_WEIGHT` |

## Receive signed webhooks

Use the [HC Sync docs](https://hcsync.dev/docs) to configure webhook delivery. The [Node.js and Python examples](examples/webhooks/README.md) include a signed local test fixture. Verify the signature against the raw request body before parsing JSON. The examples acknowledge events without storing them. For production, deduplicate event IDs, handle deletions and durably queue events before acknowledging them.

## No app of your own? Use the sample app with your phone

You can sync your own Health Connect records, including Fitbit data already in Health Connect, without writing Android code. Install the sample app from this repository's Releases page, or build it with `cd android && ./gradlew :sample:assembleDebug`.

1. Create a project at https://hcsync.dev and open the dashboard.
2. Under "Connect your own phone", show the QR code and scan it with the phone. It opens a page with a button that starts the sample app with a user token filled in.
3. Tap Connect, review the sample app’s consent options and the SDK’s explanation, then choose what to allow in Health Connect. The first sync runs automatically.

The link carries a token that can upload and delete records for that one user. Only follow a link you made yourself. The app shows the project id before you continue.

## What leaves the device

The clients upload only record types you configure and the user allows. Each uploaded record includes an ID, type, start time, end time where applicable, values and the source app’s package name. Values can include heart-rate samples, sleep stages, workout type and workout title.

Sync requests use the user token for authentication and send record IDs for deletions. The clients add no fields for device identifiers, location, contacts or analytics to sync payloads.

## Security notes

- The Android library sends requests only to `HcSync.baseUrl` over HTTPS and does not follow redirects. The React Native wrapper asks for the same. Whether a redirect is refused there depends on the React Native network layer.
- The user token can upload and delete that one user's records. It cannot read them back.
- The Android library stores the user token in the app's no-backup directory, so Android backups and device transfers do not copy it. The connect screen saves it only when the user taps Continue, and removes it again if the user backs out before the first sync.
- The React Native wrapper does not store the user token (your app passes it in). It keeps sync positions in AsyncStorage, which Android may back up.
- A record deleted in Health Connect is deleted on the server at the next sync. Exception: Health Connect forgets changes after about 30 days, so a deletion made during a longer gap between syncs is missed. Delete such data from your server with the API.
- The library does not log tokens or health data.
- Your app must pass Google Play's health apps declaration for the permissions it requests.
- The service is not a medical device and is not offered for HIPAA-covered use.

Report vulnerabilities as described in [SECURITY.md](SECURITY.md).

## Status

Public beta. Tested end to end on an Android 15 emulator. Test on your own devices before release.

## License

The code in this repository is available under the [MIT License](LICENSE). The sample app is provided as is.

Not affiliated with or endorsed by Google or Fitbit. Fitbit and Health Connect are trademarks of Google LLC.
