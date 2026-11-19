package dev.hcsync

import androidx.health.connect.client.records.*
import org.json.JSONArray
import org.json.JSONObject
import kotlin.reflect.KClass

/** Health Connect record classes HcSync knows how to upload, keyed by the API's snake_case type. */
val SUPPORTED: Map<String, KClass<out Record>> = mapOf(
    "steps" to StepsRecord::class,
    "distance" to DistanceRecord::class,
    "active_calories" to ActiveCaloriesBurnedRecord::class,
    "total_calories" to TotalCaloriesBurnedRecord::class,
    "heart_rate" to HeartRateRecord::class,
    "resting_heart_rate" to RestingHeartRateRecord::class,
    "hrv" to HeartRateVariabilityRmssdRecord::class,
    "spo2" to OxygenSaturationRecord::class,
    "sleep" to SleepSessionRecord::class,
    "exercise" to ExerciseSessionRecord::class,
    "weight" to WeightRecord::class,
)

private const val SAMPLES_PER_PART = 300

/**
 * Converts one record to the API's JSON shape: {id, type, start, end?, value, source}. Empty for types we don't map.
 * Heart-rate series are always sent as parts "<id>#0", "<id>#1", … (≤300 samples each), so a growing series keeps stable ids.
 * Each part carries the series' part count, so the server drops parts left over when an edited series shrinks (or empties).
 */
fun toJson(r: Record): List<JSONObject> {
    if (r is HeartRateRecord) {
        val parts = r.samples.chunked(SAMPLES_PER_PART)
        if (parts.isEmpty()) return listOf(row(r, "${r.metadata.id}#0", "heart_rate", r.startTime, r.endTime, JSONObject().put("n", 0).put("parts", 0)))
        return parts.mapIndexed { i, part ->
            val samples = JSONArray().apply { part.forEach { put(JSONObject().put("t", it.time.toString()).put("bpm", it.beatsPerMinute)) } }
            val value = JSONObject().put("bpm", part.map { it.beatsPerMinute }.average()).put("n", part.size).put("parts", parts.size).put("samples", samples)
            row(r, "${r.metadata.id}#$i", "heart_rate", part.first().time, part.last().time, value)
        }
    }
    val (type, start, end, value) = when (r) {
        is StepsRecord -> Row("steps", r.startTime, r.endTime, JSONObject().put("count", r.count))
        is DistanceRecord -> Row("distance", r.startTime, r.endTime, JSONObject().put("meters", r.distance.inMeters))
        is ActiveCaloriesBurnedRecord -> Row("active_calories", r.startTime, r.endTime, JSONObject().put("kcal", r.energy.inKilocalories))
        is TotalCaloriesBurnedRecord -> Row("total_calories", r.startTime, r.endTime, JSONObject().put("kcal", r.energy.inKilocalories))
        is RestingHeartRateRecord -> Row("resting_heart_rate", r.time, null, JSONObject().put("bpm", r.beatsPerMinute))
        is HeartRateVariabilityRmssdRecord -> Row("hrv", r.time, null, JSONObject().put("rmssd_ms", r.heartRateVariabilityMillis))
        is OxygenSaturationRecord -> Row("spo2", r.time, null, JSONObject().put("percent", r.percentage.value))
        is SleepSessionRecord -> {
            val stages = JSONArray().apply { r.stages.forEach { put(JSONObject().put("stage", it.stage).put("start", it.startTime.toString()).put("end", it.endTime.toString())) } }
            Row("sleep", r.startTime, r.endTime, JSONObject().put("stages", stages))
        }
        is ExerciseSessionRecord -> Row("exercise", r.startTime, r.endTime, JSONObject().put("exercise_type", r.exerciseType).put("title", r.title ?: JSONObject.NULL))
        is WeightRecord -> Row("weight", r.time, null, JSONObject().put("kg", r.weight.inKilograms))
        else -> return emptyList()
    }
    return listOf(row(r, r.metadata.id, type, start, end, value))
}

private fun row(r: Record, id: String, type: String, start: java.time.Instant, end: java.time.Instant?, value: JSONObject): JSONObject =
    JSONObject()
        .put("id", id)
        .put("type", type)
        .put("start", start.toString())
        .put("end", end?.toString() ?: JSONObject.NULL)
        .put("value", value)
        .put("source", r.metadata.dataOrigin.packageName)

private data class Row(val type: String, val start: java.time.Instant, val end: java.time.Instant?, val value: JSONObject)
