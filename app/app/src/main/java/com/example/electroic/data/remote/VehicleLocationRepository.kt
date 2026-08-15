package com.example.electroic.data.remote

import com.example.electroic.BuildConfig
import com.example.electroic.domain.GeoPoint
import com.example.electroic.domain.VehicleLocationSummary
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

interface VehicleLocationRepository {
    suspend fun load(deviceId: String?): Result<Pair<VehicleLocationSummary, List<GeoPoint>>>
}

class HttpVehicleLocationRepository : VehicleLocationRepository {
    override suspend fun load(deviceId: String?): Result<Pair<VehicleLocationSummary, List<GeoPoint>>> = withContext(Dispatchers.IO) { runCatching {
        val base = BuildConfig.REMOTE_COMMAND_BASE_URL.trimEnd('/')
        require(base.isNotBlank()) { "尚未配置服务器地址" }
        val query = deviceId?.takeIf { it.isNotBlank() }?.let { "?device_id=${java.net.URLEncoder.encode(it, "UTF-8")}" } ?: ""
        val summary = getJson("$base/api/v1/summary$query")
        val location = summary.optJSONObject("location")?.toPoint()
        val result = VehicleLocationSummary(
            deviceId = summary.optString("device_id").takeIf { it.isNotBlank() && it != "null" },
            location = location,
            totalMileageM = summary.optDouble("total_mileage_m", 0.0),
            connected = summary.optBoolean("connected", false),
            lastSeen = summary.optString("last_seen").takeIf { it.isNotBlank() && it != "null" }
        )
        val track = runCatching {
            getJson("$base/api/v1/track${if (query.isEmpty()) "?limit=500" else "$query&limit=500"}")
        }.getOrElse { JSONObject() }
        val points = buildList {
            val array = track.optJSONArray("points") ?: return@buildList
            for (index in 0 until array.length()) array.optJSONObject(index)?.toPoint()?.let(::add)
        }
        result to points
    } }

    private fun getJson(endpoint: String): JSONObject {
        val connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 8_000
            readTimeout = 8_000
            setRequestProperty("Authorization", "Bearer ${BuildConfig.REMOTE_API_TOKEN}")
        }
        return try {
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            check(code in 200..299) { "Server HTTP $code: ${body.take(160)}" }
            JSONObject(body)
        } finally {
            connection.disconnect()
        }
    }
}

private fun JSONObject.toPoint() = GeoPoint(
    longitude = getDouble("longitude"),
    latitude = getDouble("latitude"),
    timestamp = optString("timestamp")
)
