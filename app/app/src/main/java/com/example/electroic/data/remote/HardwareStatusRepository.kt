package com.example.electroic.data.remote

import com.example.electroic.BuildConfig
import com.example.electroic.domain.HardwareStatus
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

interface HardwareStatusRepository {
    suspend fun load(deviceId: String?): Result<HardwareStatus>
}

class HttpHardwareStatusRepository : HardwareStatusRepository {
    override suspend fun load(deviceId: String?): Result<HardwareStatus> = withContext(Dispatchers.IO) {
        runCatching {
            val base = BuildConfig.REMOTE_COMMAND_BASE_URL.trimEnd('/')
            val query = deviceId?.takeIf { it.isNotBlank() }?.let { "?device_id=${java.net.URLEncoder.encode(it, "UTF-8")}" } ?: ""
            val connection = (URL("$base/api/v1/hardware$query").openConnection() as HttpURLConnection).apply {
                connectTimeout = 8_000
                readTimeout = 8_000
                setRequestProperty("Authorization", "Bearer ${BuildConfig.REMOTE_API_TOKEN}")
            }
            try {
                val code = connection.responseCode
                val stream = if (code in 200..299) connection.inputStream else connection.errorStream
                val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
                check(code in 200..299) { "hardware HTTP $code: ${body.take(120)}" }
                val root = JSONObject(body)
                val status = root.optJSONObject("status") ?: JSONObject()
                HardwareStatus(
                    connected = root.optBoolean("connected"), lastSeen = root.optString("last_seen").takeIf { it.isNotBlank() && it != "null" },
                    firmwareVersion = status.optString("firmware").takeIf { it.isNotBlank() && it != "null" },
                    mode = status.optString("mode", "--"), ble = status.optInt("ble") == 1, air = status.optInt("air") == 1, moduleReady = status.optInt("rdy") == 1,
                    power = status.optInt("power") == 1, smallBuzzer = status.optInt("small_buzzer") == 1,
                    largeRelay = status.optInt("large_relay") == 1, find = status.optInt("find") == 1,
                    ota = status.optInt("ota") == 1, updatedAt = status.optString("updated_at").takeIf { it.isNotBlank() && it != "null" }
                )
            } finally {
                connection.disconnect()
            }
        }
    }
}
