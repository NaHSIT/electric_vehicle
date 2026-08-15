package com.example.electroic.data.remote

import com.example.electroic.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** App 的远程车辆命令通道；找车始终使用云端 4G 接口。 */
interface RemoteVehicleCommandRepository {
    suspend fun sendCommand(deviceId: String, command: String): Result<Unit>
}

class HttpRemoteVehicleCommandRepository : RemoteVehicleCommandRepository {
    override suspend fun sendCommand(deviceId: String, command: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                val baseUrl = BuildConfig.REMOTE_COMMAND_BASE_URL.trimEnd('/')
                require(baseUrl.isNotBlank()) { "远程服务地址未配置" }

                val isAlarmCommand = command == "ALARM_ON" || command == "ALARM_OFF"
                val endpoint = if (isAlarmCommand) {
                    "$baseUrl/api/v1/find"
                } else {
                    "$baseUrl/api/v1/command"
                }
                val body = if (isAlarmCommand) {
                    val action = if (command == "ALARM_ON") "start" else "stop"
                    JSONObject()
                        .put("device_id", deviceId)
                        .put("action", action)
                        .toString()
                } else {
                    JSONObject()
                        .put("device_id", deviceId)
                        .put("command", command)
                        .toString()
                }

                val connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 8_000
                    readTimeout = 8_000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    setRequestProperty("Authorization", "Bearer ${BuildConfig.REMOTE_API_TOKEN}")
                }

                try {
                    connection.outputStream.use { output ->
                        output.write(body.toByteArray(Charsets.UTF_8))
                    }

                    val responseCode = connection.responseCode
                    val responseStream = if (responseCode in 200..299) {
                        connection.inputStream
                    } else {
                        connection.errorStream
                    }
                    val responseBody = responseStream
                        ?.bufferedReader()
                        ?.use { reader -> reader.readText() }
                        .orEmpty()

                    check(responseCode in 200..299) {
                        "远程命令请求失败：HTTP $responseCode ${responseBody.take(120)}"
                    }
                    check(JSONObject(responseBody).optBoolean("ok", false)) {
                        "服务器未确认指令已发送"
                    }
                } finally {
                    connection.disconnect()
                }
            }
        }
}
