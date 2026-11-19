# hcsync-react-native

Android Health Connect → HC Sync REST API and signed webhooks. Free for 5 synced users; Starter is $29/month for 100.

## 1. Install

```sh
npx expo install react-native-health-connect expo-build-properties @react-native-async-storage/async-storage
npm install hcsync-react-native
```

## 2. Config plugin

```jsonc
"plugins": [
  "react-native-health-connect",
  ["expo-build-properties", { "android": { "compileSdkVersion": 36, "targetSdkVersion": 36, "minSdkVersion": 26 } }],
  ["hcsync-react-native", { "types": ["Steps", "SleepSession"] }]
]
```

## 3. Connect + sync

```typescript
import { AppState } from "react-native";
import { connectHealth, syncHealthOnce, resetHealthSync } from "hcsync-react-native";

// From a button the user tapped:
const types = ["Steps", "SleepSession"] as const; // same types as app.json
await connectHealth(types);

// On start and whenever the app returns to the foreground:
const userToken = await fetchHcSyncTokenFromYourServer(); // POST /v1/user-tokens with your secret key
syncHealthOnce(userToken, types);
AppState.addEventListener("change", (s) => s === "active" && syncHealthOnce(userToken, types));

// On sign-out:
await resetHealthSync(userToken);
```

Build an Expo development client after changing app.json; Health Connect does not run in Expo Go. Only request the types your app uses. Configure the same types in the plugin and runtime.

Create a project at https://hcsync.dev and mint the user token on your backend with POST /v1/user-tokens. Implement fetchHcSyncTokenFromYourServer using your authenticated backend. Keep secret keys off devices. Save the recovery code; no email is needed.

First sync backfills 30 days (the Expo plugin source accepts `history: true`, shipping in the next package version after 0.3.0, and to declare READ_HEALTH_DATA_HISTORY for the native Android SDK 0.4.0-beta.1; the JS runtime itself still reads 30 days), then uploads changes and deletions. This module syncs while your app is open. Remove the AppState subscription on unmount. Call resetHealthSync on sign-out. See https://hcsync.dev/react-native for limits and native setup.

MIT applies to this SDK only.

Maintainers: `npm run build` regenerates the shipped CommonJS runtime using Node 22.13+. The repository metadata currently points to the project homepage because this checkout has no Git remote; replace it with the source Git URL before publishing.
