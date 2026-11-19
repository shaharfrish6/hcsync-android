// HC Sync for React Native / Expo (Android). Reads Health Connect with react-native-health-connect
// and uploads changes to HC Sync. Call syncHealth() on app start and when the app returns to the foreground.
const storage = require("@react-native-async-storage/async-storage"); const AsyncStorage = storage.default || storage;
const { getChanges, getGrantedPermissions, getSdkStatus, initialize, readRecords, requestPermission, SdkAvailabilityStatus } = require("react-native-health-connect");

const API = "https://hcsync.dev";
const TYPES = ["Steps", "Distance", "ActiveCaloriesBurned", "TotalCaloriesBurned", "HeartRate", "RestingHeartRate",
  "HeartRateVariabilityRmssd", "OxygenSaturation", "SleepSession", "ExerciseSession", "Weight"]         ;
                                            
// Change tokens are stored per user token, so switching accounts never reuses another user's position.
const selected = (types                   ) => TYPES.filter((t) => types.includes(t));
const tokenKey = (userToken        ) => `hcsync.changes.${userToken.split(".")[1] ?? userToken.slice(-16)}`;

/** Ask once, from a button the user tapped. Returns false if Health Connect is missing or nothing was granted. */
async function connectHealth(types                   ) {
  if ((await getSdkStatus()) !== SdkAvailabilityStatus.SDK_AVAILABLE || !(await initialize())) return false;
  const granted = await requestPermission(selected(types).map((recordType) => ({ accessType: "read"         , recordType })));
  return selected(types).some((t) => granted.some((p) => p.accessType === "read" && p.recordType === t));
}

/** Converts one Health Connect record to HC Sync's {id, type, start, end, value, source} rows (same shape as the Android SDK). */
function rows(t        , r     )        {
  const base = (id        , type        , start        , end               , value        ) =>
    ({ id, type, start, end, value, source: r.metadata?.dataOrigin ?? null });
  const id = r.metadata.id          ;
  switch (t) {
    case "Steps": return [base(id, "steps", r.startTime, r.endTime, { count: r.count })];
    case "Distance": return [base(id, "distance", r.startTime, r.endTime, { meters: r.distance.inMeters })];
    case "ActiveCaloriesBurned": return [base(id, "active_calories", r.startTime, r.endTime, { kcal: r.energy.inKilocalories })];
    case "TotalCaloriesBurned": return [base(id, "total_calories", r.startTime, r.endTime, { kcal: r.energy.inKilocalories })];
    case "HeartRateVariabilityRmssd": return [base(id, "hrv", r.time, null, { rmssd_ms: r.heartRateVariabilityMillis })];
    case "OxygenSaturation": return [base(id, "spo2", r.time, null, { percent: r.percentage })];
    case "ExerciseSession": return [base(id, "exercise", r.startTime, r.endTime, { exercise_type: r.exerciseType, title: r.title ?? null })];
    case "RestingHeartRate": return [base(id, "resting_heart_rate", r.time, null, { bpm: r.beatsPerMinute })];
    case "Weight": return [base(id, "weight", r.time, null, { kg: r.weight.inKilograms })];
    case "SleepSession": return [base(id, "sleep", r.startTime, r.endTime,
      { stages: (r.stages ?? []).map((s     ) => ({ stage: s.stage, start: s.startTime, end: s.endTime })) })];
    case "HeartRate": { // parts of ≤300 samples with stable ids, like the Android SDK
      const parts          = [];
      for (let i = 0; i < r.samples.length; i += 300) parts.push(r.samples.slice(i, i + 300));
      if (!parts.length) return [base(`${id}#0`, "heart_rate", r.startTime, r.endTime, { n: 0, parts: 0 })];
      return parts.map((p, i) => base(`${id}#${i}`, "heart_rate", p[0].time, p[p.length - 1].time, {
        bpm: p.reduce((a, s) => a + s.beatsPerMinute, 0) / p.length, n: p.length, parts: parts.length,
        samples: p.map((s) => ({ t: s.time, bpm: s.beatsPerMinute })) }));
    }
  }
}

const post = async (path        , userToken        , body        ) => {
  const res = await fetch(API + path, { method: "POST", headers: { authorization: `Bearer ${userToken}`, "content-type": "application/json" }, body: JSON.stringify(body), redirect: "error" });
  if (!res.ok) throw new Error(`HC Sync ${path} ${res.status}: ${(await res.json().catch(() => ({}))).error ?? ""}`);
  return res.json();
};

async function upload(userToken        , recs       ) {
  let stored = 0, rejected = 0;
  // At most 1,000 records and about 2 MB per request (the API refuses more than 4.5 MB).
  let batch        = [], bytes = 0;
  const flush = async () => {
    if (!batch.length) return;
    const r = await post("/v1/sync", userToken, { records: batch });
    stored += r.stored; rejected += r.rejected?.length ?? 0; batch = []; bytes = 0;
  };
  for (const rec of recs) {
    const size = JSON.stringify(rec).length;
    if (batch.length >= 1000 || (batch.length && bytes + size > 2_000_000)) await flush();
    batch.push(rec); bytes += size;
  }
  await flush();
  return { stored, rejected };
}

// The API accepts at most 1,000 ids per delete request.
async function del(userToken        , ids          , live            ) {
  let deleted = 0;
  for (let i = 0; i < ids.length; i += 1000) { live(); deleted += (await post("/v1/sync/delete", userToken, { ids: ids.slice(i, i + 1000) }))?.deleted ?? 0; }
  return deleted;
}

// Bumped by resetHealthSync(): a sync that is still running stops before its next read, upload or saved position.
let generation = 0;

const typeOf = (r     )                     => TYPES.find((t) => t === r.recordType);

/** Uploads what changed since the last call; the first call backfills 30 days. userToken comes from your server (POST /v1/user-tokens). */
async function syncHealth(userToken        , types                   ) {
  if (!(await initialize())) return { stored: 0, rejected: 0, deleted: 0 };
  const granted = await getGrantedPermissions();
  const allowed = selected(types).filter((t) => granted.some((p) => p.accessType === "read" && p.recordType === t));
  const prefix = tokenKey(userToken) + ".";
  const gen = generation;
  const live = () => { if (gen !== generation) throw new Error("HC Sync: sync stopped by resetHealthSync()"); };
  let stored = 0, rejected = 0, deleted = 0;
  // A token containing a revoked type cannot be read. Keep independent positions for each type.
  const keys = (await AsyncStorage.getAllKeys()).filter((k) => k.startsWith(prefix));
  for (const key of keys) {
    const previous = key.slice(prefix.length).split(",")            ;
    if (previous.length === 1 && allowed.includes(previous[0])) continue;
    // Migrate old combined tokens while all their permissions are still available.
    if (previous.every((t) => allowed.includes(t))) {
      let token = await AsyncStorage.getItem(key);
      while (token) {
        live(); const c = await getChanges({ recordTypes: previous, changesToken: token });
        if (c.changesTokenExpired) break;
        live(); const u = await upload(userToken, c.upsertionChanges.flatMap(({ record }     ) => {
          const t = typeOf(record); return t && allowed.includes(t) ? rows(t, record) : [];
        }));
        stored += u.stored; rejected += u.rejected;
        const ids = c.deletionChanges.map((d) => d.recordId);
        if (ids.length) deleted += await del(userToken, ids, live);
        token = c.nextChangesToken;
        live(); await AsyncStorage.setItem(key, token);
        if (!c.hasMore) break;
      }
    }
    await AsyncStorage.removeItem(key);
  }
  for (const t of allowed) {
    const key = prefix + t;
    let token = (await AsyncStorage.getItem(key)) ?? undefined;
    if (token) {
      for (;;) {
        live(); const c = await getChanges({ recordTypes: [t], changesToken: token });
        if (c.changesTokenExpired) { await AsyncStorage.removeItem(key); token = undefined; break; }
        live(); const u = await upload(userToken, c.upsertionChanges.flatMap(({ record }     ) => typeOf(record) === t ? rows(t, record) : []));
        stored += u.stored; rejected += u.rejected;
        const ids = c.deletionChanges.map((d) => d.recordId);
        if (ids.length) deleted += await del(userToken, ids, live);
        token = c.nextChangesToken;
        live(); await AsyncStorage.setItem(key, token);
        if (!c.hasMore) break;
      }
      if (token) continue;
    }
    const next = (await getChanges({ recordTypes: [t] })).nextChangesToken;
    const startTime = new Date(Date.now() - 30 * 864e5).toISOString(), endTime = new Date().toISOString();
    let pageToken                    ;
    do {
      live(); const page      = await readRecords(t, { timeRangeFilter: { operator: "between", startTime, endTime }, pageToken });
      live(); const u = await upload(userToken, page.records.flatMap((r     ) => rows(t, r)));
      stored += u.stored; rejected += u.rejected; pageToken = page.pageToken || undefined;
    } while (pageToken);
    live(); await AsyncStorage.setItem(key, next);
  }
  return { stored, rejected, deleted };
}

let running                                                    ;
/** Like syncHealth, but never runs two syncs at once (e.g. app start and foreground firing together). A call for another user waits for the running one, then syncs. */
const syncHealthOnce = (userToken        , types                   )                   => {
  if (running?.token === userToken) return running.p;
  const previous = running?.p.catch(() => undefined) ?? Promise.resolve();
  const queuedAt = generation; // a sign-out while this sync waits in the queue must cancel it too
  const mine = { token: userToken, p: previous.then(() => {
    if (queuedAt !== generation) throw new Error("HC Sync: sync stopped by resetHealthSync()");
    return syncHealth(userToken, types);
  }) };
  mine.p = mine.p.finally(() => { if (running === mine) running = undefined; });
  return (running = mine).p;
};

/** On sign-out: forget this user's sync position so the next sign-in starts clean. Server data is untouched. */
async function resetHealthSync(userToken        ) {
  generation++; // stop a sync that is still running for the signed-out user
  const prefix = tokenKey(userToken);
  await AsyncStorage.multiRemove((await AsyncStorage.getAllKeys()).filter((k) => k === prefix || k.startsWith(prefix + ".")));
}

module.exports = { connectHealth, syncHealth, syncHealthOnce, resetHealthSync };
