// Expo config plugin for hcsync-react-native: Health Connect manifest entries, no native editing.
// app.json: ["hcsync-react-native", { "types": ["Steps", "SleepSession"] }]
// Opt-in (beta): { history: true } also declares READ_HEALTH_DATA_HISTORY (older than 30 days). Needs the Play health declaration.
const PERMISSIONS = {
  Steps: "READ_STEPS", Distance: "READ_DISTANCE", ActiveCaloriesBurned: "READ_ACTIVE_CALORIES_BURNED",
  TotalCaloriesBurned: "READ_TOTAL_CALORIES_BURNED", HeartRate: "READ_HEART_RATE", RestingHeartRate: "READ_RESTING_HEART_RATE",
  HeartRateVariabilityRmssd: "READ_HEART_RATE_VARIABILITY", OxygenSaturation: "READ_OXYGEN_SATURATION",
  SleepSession: "READ_SLEEP", ExerciseSession: "READ_EXERCISE", Weight: "READ_WEIGHT",
};
const HC = "com.google.android.apps.healthdata";
const named = (list, name) => (list || []).find((e) => e.$["android:name"] === name);

// Pure and idempotent: takes the parsed AndroidManifest (xml2js shape), returns it with Health Connect added.
// props.types: explicit non-empty subset of the keys above. props.activity: privacy-policy activity (default ".MainActivity").
function addHealthConnect(manifest, props = {}) {
  const { types, activity = ".MainActivity", history = false } = props;
  if (!Array.isArray(types) || !types.length || types.some(t => typeof t !== "string"))
    throw new Error('hcsync-react-native: explicit non-empty "types" array is required, e.g. { types: ["Steps"] }. Request only data your app uses.');
  const bad = types.filter((t) => !PERMISSIONS[t]);
  if (bad.length) throw new Error(`hcsync-react-native: unknown type(s) ${bad.join(", ")}. Valid: ${Object.keys(PERMISSIONS).join(", ")}`);
  const m = manifest.manifest;
  m["uses-permission"] ||= [];
  for (const t of types) {
    const name = "android.permission.health." + PERMISSIONS[t];
    if (!named(m["uses-permission"], name)) m["uses-permission"].push({ $: { "android:name": name } });
  }
  if (history === true) {
    const h = "android.permission.health.READ_HEALTH_DATA_HISTORY";
    if (!named(m["uses-permission"], h)) m["uses-permission"].push({ $: { "android:name": h } });
  } else if (history !== false) throw new Error("hcsync-react-native: history must be true or false");
  m.queries ||= [{}];
  m.queries[0].package ||= [];
  if (!named(m.queries[0].package, HC)) m.queries[0].package.push({ $: { "android:name": HC } });

  const app = m.application[0];
  const main = named(app.activity, activity);
  if (!main) throw new Error(`hcsync-react-native: activity ${activity} not found in the manifest; set the "activity" prop`);
  const rationale = "androidx.health.ACTION_SHOW_PERMISSIONS_RATIONALE";
  main["intent-filter"] ||= [];
  if (!main["intent-filter"].some((f) => named(f.action, rationale)))
    main["intent-filter"].push({ action: [{ $: { "android:name": rationale } }] });
  app["activity-alias"] ||= [];
  if (!named(app["activity-alias"], "ViewPermissionUsageActivity"))
    app["activity-alias"].push({
      $: { "android:name": "ViewPermissionUsageActivity", "android:exported": "true", "android:targetActivity": activity,
        "android:permission": "android.permission.START_VIEW_PERMISSION_USAGE" },
      "intent-filter": [{ action: [{ $: { "android:name": "android.intent.action.VIEW_PERMISSION_USAGE" } }],
        category: [{ $: { "android:name": "android.intent.category.HEALTH_PERMISSIONS" } }] }],
    });
  return manifest;
}

module.exports = (config, props) =>
  require("expo/config-plugins").withAndroidManifest(config, (c) => ((c.modResults = addHealthConnect(c.modResults, props)), c));
module.exports.addHealthConnect = addHealthConnect;
