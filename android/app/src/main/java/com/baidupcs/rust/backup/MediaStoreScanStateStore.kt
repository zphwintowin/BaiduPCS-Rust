package com.baidupcs.rust.backup

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** Small scan cursor: per-volume MediaStore generation plus last successful full reconciliation time. */
class MediaStoreScanStateStore(context: Context) {
    data class State(
        val fullScanAt: Long,
        val scopeSignature: String,
        val points: Map<String, MediaStoreSource.GenerationPoint>,
        val fallbackCursorMillis: Long,
    )

    private val prefs = context.applicationContext.getSharedPreferences("backup_media_scan", Context.MODE_PRIVATE)

    @Synchronized
    fun load(configId: String): State? {
        val raw = prefs.getString(key(configId), null) ?: return null
        return runCatching {
            val json = JSONObject(raw)
            val pointsJson = json.optJSONArray("points") ?: JSONArray()
            val points = buildMap {
                for (i in 0 until pointsJson.length()) {
                    val point = pointsJson.optJSONObject(i) ?: continue
                    val volume = point.optString("volume")
                    if (volume.isNotEmpty()) {
                        put(volume, MediaStoreSource.GenerationPoint(point.optString("version"), point.optLong("generation")))
                    }
                }
            }
            State(json.optLong("fullScanAt"), json.optString("scope"), points, json.optLong("fallbackCursorMillis"))
        }.getOrNull()
    }

    fun requiresFullScan(
        config: BackupConfig,
        forceEachRun: Boolean,
        currentPoints: Map<String, MediaStoreSource.GenerationPoint>?,
        now: Long = System.currentTimeMillis(),
    ): Boolean {
        if (forceEachRun) return true
        val saved = load(config.id) ?: return true
        if (saved.fullScanAt <= 0L || now - saved.fullScanAt >= FULL_SCAN_INTERVAL_MS) return true
        if (saved.scopeSignature != MediaStoreSource.scopeSignature(config)) return true
        if (currentPoints == null) return saved.fallbackCursorMillis <= 0L
        if (currentPoints.isEmpty()) return true
        if (saved.points.keys != currentPoints.keys) return true
        return currentPoints.any { (volume, point) -> saved.points[volume]?.version != point.version }
    }

    @Synchronized
    fun commit(
        config: BackupConfig,
        points: Map<String, MediaStoreSource.GenerationPoint>?,
        fullScan: Boolean,
        fallbackCursorMillis: Long,
    ) {
        val old = load(config.id)
        val next = points ?: emptyMap()
        val fullAt = if (fullScan) System.currentTimeMillis() else old?.fullScanAt ?: 0L
        val json = JSONObject().apply {
            put("fullScanAt", fullAt)
            put("scope", MediaStoreSource.scopeSignature(config))
            put("fallbackCursorMillis", fallbackCursorMillis)
            put("points", JSONArray().apply {
                next.toSortedMap().forEach { (volume, point) ->
                    put(JSONObject().put("volume", volume).put("version", point.version).put("generation", point.generation))
                }
            })
        }
        prefs.edit().putString(key(config.id), json.toString()).apply()
    }

    private fun key(configId: String) = "cursor_$configId"

    companion object {
        private const val FULL_SCAN_INTERVAL_MS = 24L * 60 * 60 * 1000
    }
}
