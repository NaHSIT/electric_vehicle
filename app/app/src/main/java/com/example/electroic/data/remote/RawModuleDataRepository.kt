package com.example.electroic.data.remote

import com.example.electroic.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

data class RawModuleFrame(
    val id: String,
    val receivedAt: String,
    val direction: String,
    val transport: String,
    val payload: String,
    val parsed: String? = null,
    val recognizedType: String? = null
)

interface RawModuleDataRepository {
    suspend fun load(deviceId: String, limit: Int = 100): Result<List<RawModuleFrame>>
    suspend fun send(deviceId: String, transport: String, payload: String): Result<Unit>
}

class HttpRawModuleDataRepository : RawModuleDataRepository {
    override suspend fun load(deviceId: String, limit: Int): Result<List<RawModuleFrame>> = withContext(Dispatchers.IO) {
        request("GET", "/api/v1/raw-data?device_id=${URLEncoder.encode(deviceId, "UTF-8")}&limit=$limit", null).map { body ->
            val root = JSONObject(body)
            val array = root.optJSONArray("items") ?: root.optJSONArray("records") ?: root.optJSONArray("data") ?: JSONArray()
            buildList {
                for (index in 0 until array.length()) {
                    val item = array.optJSONObject(index) ?: continue
                    add(RawModuleFrame(
                        id = item.optString("id", index.toString()),
                        receivedAt = item.optString("received_at", item.optString("timestamp", "--")),
                        direction = item.optString("direction", "RX"),
                        transport = item.optString("transport", "4G"),
                        payload = item.optString("raw", item.optString("payload", "")),
                        parsed = item.optJSONObject("formatted")?.toString(2) ?: item.optString("formatted", null),
                        recognizedType = item.optString("recognized_type", null)
                    ))
                }
            }
        }
    }

    override suspend fun send(deviceId: String, transport: String, payload: String): Result<Unit> = withContext(Dispatchers.IO) {
        val body = JSONObject().put("device_id", deviceId).put("transport", transport).put("raw", payload).toString()
        request("POST", "/api/v1/raw-data/command", body).map { response ->
            check(JSONObject(response).optBoolean("ok", false)) { "服务器未确认原始数据下发" }
        }
    }

    private fun request(method: String, path: String, body: String?): Result<String> = runCatching {
        val base = BuildConfig.REMOTE_COMMAND_BASE_URL.trimEnd('/')
        require(base.isNotBlank()) { "服务器地址未配置" }
        val connection = (URL(base + path).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 8_000
            readTimeout = 8_000
            setRequestProperty("Authorization", "Bearer ${BuildConfig.REMOTE_API_TOKEN}")
            setRequestProperty("Accept", "application/json")
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
        }
        try {
            body?.let { connection.outputStream.use { output -> output.write(it.toByteArray(Charsets.UTF_8)) } }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val response = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            check(code in 200..299) { "服务器 HTTP $code：${response.take(160)}" }
            response
        } finally {
            connection.disconnect()
        }
    }
}
