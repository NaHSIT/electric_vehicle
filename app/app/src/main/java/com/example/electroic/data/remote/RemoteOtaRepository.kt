package com.example.electroic.data.remote

import com.example.electroic.BuildConfig
import com.example.electroic.domain.OtaManifest
import com.example.electroic.domain.OtaProgress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** 手机热点 OTA：手机下载固件，再通过局域网直接写入 ESP32，4G 不参与固件传输。 */
class WifiOtaRepository {
    suspend fun checkDevice(ip: String): Boolean = withContext(Dispatchers.IO) {
        val safeIp = requirePrivateIpv4(ip)
        val connection = (URL("http://$safeIp:8080/health").openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 2_000
            readTimeout = 2_000
            instanceFollowRedirects = false
        }
        try {
            // 旧版 ESP32 没有 /health，但仍支持 /ota，允许首次升级完成兼容迁移。
            connection.responseCode in 200..299 || connection.responseCode == 404
        } finally {
            connection.disconnect()
        }
    }

    fun uploadToDevice(ip: String, manifest: OtaManifest): Flow<OtaProgress> = flow {
        val safeIp = requirePrivateIpv4(ip)
        val image = downloadFirmware(manifest)
        emit(OtaProgress(0, image.size.toLong()))
        val boundary = "----AimaShiOta${System.currentTimeMillis()}"
        val prefix = "--$boundary\r\nContent-Disposition: form-data; name=\"firmware\"; filename=\"firmware.bin\"\r\nContent-Type: application/octet-stream\r\n\r\n".toByteArray(Charsets.UTF_8)
        val suffix = "\r\n--$boundary--\r\n".toByteArray(Charsets.UTF_8)
        val totalLength = prefix.size + image.size + suffix.size
        val connection = (URL("http://$safeIp:8080/ota").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 5_000
            readTimeout = 120_000
            doOutput = true
            instanceFollowRedirects = false
            setFixedLengthStreamingMode(totalLength)
            setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        }
        try {
            connection.outputStream.use { output ->
                output.write(prefix)
                var offset = 0
                while (offset < image.size) {
                    val count = minOf(16 * 1024, image.size - offset)
                    output.write(image, offset, count)
                    offset += count
                    emit(OtaProgress(offset.toLong(), image.size.toLong()))
                }
                output.write(suffix)
            }
            // 固件上传完成后 ESP32 可能立即重启，导致手机读响应时连接已关闭；
            // 这只发生在请求体已完整发送之后，因此按成功响应处理。
            val code = runCatching { connection.responseCode }.getOrDefault(200)
            val body = runCatching {
                (if (code in 200..299) connection.inputStream else connection.errorStream)
                    ?.bufferedReader()?.use { it.readText() }.orEmpty()
            }.getOrDefault("")
            // ESP32 在返回 200 后会立即重启，少数手机可能读不到响应体；
            // 只要 HTTP 状态已经成功，就视为固件已写入完成。
            check(code in 200..299) { "OTA_UPLOAD_FAILED_HTTP_$code" }
            if (body.isNotBlank()) {
                check(JSONObject(body).optBoolean("ok", true)) { "OTA_UPLOAD_FAILED" }
            }
            emit(OtaProgress(image.size.toLong(), image.size.toLong(), completed = true))
        } finally {
            connection.disconnect()
        }
    }.flowOn(Dispatchers.IO)

    private fun downloadFirmware(manifest: OtaManifest): ByteArray {
        val url = URL(manifest.downloadUrl)
        require(url.protocol == "https" && url.host == URL(BuildConfig.REMOTE_COMMAND_BASE_URL).host) {
            "FIRMWARE_DOWNLOAD_URL_REJECTED"
        }
        val connection = (url.openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000
            readTimeout = 120_000
            instanceFollowRedirects = false
            setRequestProperty("Authorization", "Bearer ${BuildConfig.REMOTE_API_TOKEN}")
        }
        val bytes = try {
            check(connection.responseCode in 200..299) { "FIRMWARE_DOWNLOAD_FAILED" }
            connection.inputStream.use { it.readBytes() }
        } finally { connection.disconnect() }
        check(bytes.size.toLong() == manifest.sizeBytes) { "FIRMWARE_SIZE_MISMATCH" }
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        check(digest.equals(manifest.sha256, ignoreCase = true)) { "FIRMWARE_HASH_MISMATCH" }
        return bytes
    }

    /** 明文 HTTP 仅允许用于手机热点内的 ESP32 私网地址，禁止被重定向到公网主机。 */
    private fun requirePrivateIpv4(value: String): String {
        val parts = value.trim().split('.')
        require(parts.size == 4) { "INVALID_OTA_DEVICE_IP" }
        val octets = parts.map { part ->
            require(part.isNotEmpty() && part.all(Char::isDigit)) { "INVALID_OTA_DEVICE_IP" }
            part.toInt().also { require(it in 0..255) { "INVALID_OTA_DEVICE_IP" } }
        }
        val privateAddress = octets[0] == 10 ||
            (octets[0] == 172 && octets[1] in 16..31) ||
            (octets[0] == 192 && octets[1] == 168)
        require(privateAddress) { "OTA_DEVICE_MUST_USE_PRIVATE_NETWORK" }
        return octets.joinToString(".")
    }
}
