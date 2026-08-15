package com.example.electroic.domain

data class OtaManifest(
    val version: String,
    val sizeBytes: Long,
    val sha256: String,
    val downloadUrl: String,
    val releaseNotes: String = ""
)

data class OtaProgress(
    val downloadedBytes: Long = 0,
    val totalBytes: Long = 0,
    val completed: Boolean = false
) {
    val percent: Int
        get() = if (totalBytes <= 0) 0 else ((downloadedBytes * 100) / totalBytes).toInt().coerceIn(0, 100)
}

data class RemoteOtaUiState(
    val latest: OtaManifest? = null,
    val releases: List<OtaManifest> = emptyList(),
    val progress: OtaProgress? = null,
    val isChecking: Boolean = false,
    val isUpdating: Boolean = false,
    val wifiIp: String? = null,
    val wifiSsid: String = "",
    val wifiPassword: String = "",
    val isConnectingWifi: Boolean = false,
    val message: String = "请连接手机热点"
)
