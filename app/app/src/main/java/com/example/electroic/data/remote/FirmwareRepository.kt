package com.example.electroic.data.remote

import com.example.electroic.BuildConfig
import com.example.electroic.domain.OtaManifest
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL

/** 电脑后台发布的固件目录；App 只读取已发布版本并下载选中的 bin。 */
class FirmwareRepository {
    private val baseUrl = BuildConfig.REMOTE_COMMAND_BASE_URL.trimEnd('/')

    suspend fun listPublished(): List<OtaManifest> = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        // 只使用正式版本列表接口；认证或网络错误必须原样上报，不得被兼容回退掩盖。
        val json = requestJson("$baseUrl/api/v1/firmware/releases")
        val releases = json.optJSONArray("releases") ?: JSONArray()
        buildList {
            for (index in 0 until releases.length()) {
                val item = releases.getJSONObject(index)
                val rawUrl = item.getString("download_url")
                val downloadUrl = if (rawUrl.startsWith("https://")) rawUrl else "$baseUrl/${rawUrl.trimStart('/')}"
                require(URL(downloadUrl).protocol == "https" && URL(downloadUrl).host == URL(baseUrl).host) {
                    "固件下载地址不安全"
                }
                add(OtaManifest(item.getString("version"), item.getLong("size_bytes"), item.getString("sha256"), downloadUrl, item.optString("release_notes")))
            }
        }
    }

    private fun connection(url: String): HttpURLConnection = (URL(url).openConnection() as HttpURLConnection).apply {
        connectTimeout = 10_000
        readTimeout = 60_000
        instanceFollowRedirects = false
        setRequestProperty("Authorization", "Bearer ${BuildConfig.REMOTE_API_TOKEN}")
    }

    private fun requestJson(url: String): org.json.JSONObject {
        val c = connection(url)
        try {
            check(c.responseCode in 200..299) { "firmware list HTTP ${c.responseCode}" }
            return org.json.JSONObject(c.inputStream.bufferedReader().use { it.readText() })
        } finally { c.disconnect() }
    }

}
