# HC Sync for Android

Send Android Health Connect data from your app to your own backend, as REST, signed webhooks or an MCP endpoint for AI assistants.

Health Connect has no cloud API: records live on the phone. This library reads the record types your user allows and uploads them to the HC Sync service, which your server then reads. Hosted service and docs: https://hcsync.dev (REST and webhooks free for 5 users; paid plans from US$5 a month).

This repository holds the client side only: the Android library, a sample app, a React Native wrapper with an Expo config plugin, and webhook receiver examples. The hosted backend is not open source.

## Install

```kotlin
// settings.gradle.kts
dependencyResolutionManagement {
    repositories {
        google(); mavenCentral()
        maven("https://hcsync.dev/maven") { content { includeGroup("dev.hcsync") } } // only this library is fetched from here
    }
}
// app/build.gradle.kts
implementation("dev.hcsync:hcsync:0.3.1")
```

## Use

```kotlin
// The user token comes from YOUR server (POST /v1/user-tokens with your secret key). Never ship the secret key in the app.
val connect = registerForActivityResult(HcSync.connectContract()) { r ->
    if (r is ConnectResult.Connected) HcSync.start(this)   // hourly background sync
}
connect.launch(ConnectOptions(appName = "MyApp", userToken = token, privacyUrl = "https://example.com/privacy"))
```

## Manifest (required)

Declare only the `android.permission.health.READ_*` permissions you use, and both privacy-policy entries. On Android 14 and later Health Connect will not show its permission screen without the `activity-alias`:

```xml
<uses-permission android:name="android.permission.health.READ_STEPS" />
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

`android/sample` is a runnable app with these entries. Full guide: https://hcsync.dev/docs

## No app of your own? Use the sample app with your phone

You can get your own Health Connect data (for example Fitbit data that the Google Health app writes there) without writing any Android code:

1. Create a project at https://hcsync.dev and open the dashboard.
2. Under "Connect your own phone", show the QR code and scan it with the phone. It opens a page with a button that starts the sample app with a user token filled in.
3. In the app tap Connect, read the consent screen, choose what to allow in Health Connect, then tap Sync now.

Install the sample app from this repository's Releases page, or build it: `cd android && ./gradlew :sample:assembleDebug`.
The link carries a token that can upload and delete records for that one user. Only follow a link you made yourself: the app shows the project id before you continue.

## What leaves the device

For each record of the types you configured: the id Health Connect gave it, its type, start and end time, its values (heart-rate samples, sleep stages, workout type and the workout's title), and the package name of the app that wrote it. Nothing else: no device identifiers, no location, no contacts, no analytics.

## Security notes

- The Android library sends requests only to `HcSync.baseUrl` over HTTPS and does not follow redirects. The React Native wrapper asks for the same; whether a redirect is refused there depends on the React Native network layer.
- The user token can upload and delete that one user's records. It cannot read them back.
- Android library: the user token is stored in the app's no-backup directory, so Android backups and device transfers do not copy it. The connect screen saves it only when the user taps Continue, and removes it again if the user backs out before the first sync.
- React Native wrapper: it does not store the user token (your app passes it in). It keeps sync positions in AsyncStorage, which Android may back up.
- A record deleted in Health Connect is deleted on the server at the next sync. Exception: Health Connect forgets changes after about 30 days, so a deletion made during a longer gap between syncs is not seen; delete such data from your server with the API.
- The library does not log tokens or health data.
- Your app must pass Google Play's health apps declaration for the permissions it requests.
- The service is not a medical device and is not offered for HIPAA-covered use.

Report vulnerabilities as described in [SECURITY.md](SECURITY.md).

## Status

Public beta. Tested end to end on an Android 15 emulator; test on your own devices before release.

## Licence

MIT, see [LICENSE](LICENSE). The sample app is provided as is.

Not affiliated with or endorsed by Google or Fitbit. Fitbit and Health Connect are trademarks of Google LLC.
