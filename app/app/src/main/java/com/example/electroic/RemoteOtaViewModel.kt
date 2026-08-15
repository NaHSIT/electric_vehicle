package com.example.electroic

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.electroic.data.remote.FirmwareRepository
import com.example.electroic.data.remote.WifiOtaRepository
import com.example.electroic.domain.OtaManifest
import com.example.electroic.domain.OtaProgress
import com.example.electroic.domain.RemoteOtaUiState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** 手机热点 OTA 状态管理器，不调用 4G OTA 接口。 */
class RemoteOtaViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as VehicleApplication
    private val firmwareRepository = FirmwareRepository()
    private val wifiOtaRepository = WifiOtaRepository()
    private val _uiState = MutableStateFlow(RemoteOtaUiState())
    val uiState: StateFlow<RemoteOtaUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            app.bleManager.wifiIp.collect { ip ->
                val active = _uiState.value.isConnectingWifi || _uiState.value.isUpdating
                _uiState.value = _uiState.value.copy(wifiIp = if (active) ip else null, isConnectingWifi = ip == null && _uiState.value.isConnectingWifi)
                // IP 只在本次更新流程内有效，不持久化，避免下次进入页面误判已连接。
                if (ip != null) _uiState.value = _uiState.value.copy(message = "手机热点已连接，可以开始更新")
            }
        }
        viewModelScope.launch {
            app.preferences.vehicle.collect { stored ->
                val savedIp: String? = null
                _uiState.value = _uiState.value.copy(
                    wifiSsid = stored.hotspotSsid,
                    wifiPassword = stored.hotspotPassword,
                    wifiIp = null
                )
                if (savedIp != null && _uiState.value.wifiIp == savedIp) {
                    val reachable = try { wifiOtaRepository.checkDevice(savedIp) } catch (_: Exception) { false }
                    if (!reachable && _uiState.value.wifiIp == savedIp) {
                        _uiState.value = _uiState.value.copy(wifiIp = null, message = "设备未连接当前手机热点")
                    }
                }
            }
        }
    }

    fun loadReleases() {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isChecking = true, message = "正在读取固件列表")
            runCatching { firmwareRepository.listPublished() }
                .onSuccess { releases -> _uiState.value = _uiState.value.copy(isChecking = false, releases = releases, message = if (releases.isEmpty()) "暂无可用固件" else "请选择要更新的版本") }
                .onFailure { _uiState.value = _uiState.value.copy(isChecking = false, message = "固件列表暂时不可用") }
        }
    }

    fun selectRelease(manifest: OtaManifest) { _uiState.value = _uiState.value.copy(latest = manifest, message = "已选择版本 ${manifest.version}") }

    /** 只保存热点配置，不连接热点；真正连接仅由开始更新触发。 */
    fun saveHotspotCredentials(ssid: String, password: String) {
        _uiState.value = _uiState.value.copy(wifiSsid = ssid, wifiPassword = password)
        viewModelScope.launch { app.preferences.saveHotspot(ssid.trim(), password) }
    }

    fun configureHotspot(ssid: String, password: String) {
        if (ssid.isBlank() || password.length < 8) { _uiState.value = _uiState.value.copy(message = "请输入正确的热点名称和密码"); return }
        if (!app.bleManager.configureWifi(ssid.trim(), password)) { _uiState.value = _uiState.value.copy(message = "请先连接车辆"); return }
        viewModelScope.launch { app.preferences.saveHotspot(ssid, password) }
        _uiState.value = _uiState.value.copy(isConnectingWifi = true, wifiIp = null, message = "正在连接手机热点")
        viewModelScope.launch {
            repeat(30) {
                delay(1_000)
                if (_uiState.value.wifiIp != null) return@launch
                app.bleManager.write("STATE")
            }
            if (_uiState.value.wifiIp == null) _uiState.value = _uiState.value.copy(isConnectingWifi = false, message = "连接热点超时，请确认手机热点已开启")
        }
    }

    fun startSelectedUpdate() {
        val manifest = _uiState.value.latest
        val ip = _uiState.value.wifiIp
        if (manifest == null) { _uiState.value = _uiState.value.copy(message = "请先选择固件版本"); return }
        if (ip.isNullOrBlank()) { _uiState.value = _uiState.value.copy(message = "请先连接手机热点"); return }
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isUpdating = true, progress = OtaProgress(0, manifest.sizeBytes), message = "正在更新固件")
            if (!waitForDevice(ip)) {
                _uiState.value = _uiState.value.copy(message = "设备未连接当前手机热点，请重新连接")
                return@launch
            }
            runCatching { wifiOtaRepository.uploadToDevice(ip, manifest).collect { progress -> _uiState.value = _uiState.value.copy(progress = progress) } }
                .onSuccess { _uiState.value = _uiState.value.copy(isUpdating = false, message = "固件更新完成，设备将自动重启") }
                .onFailure { _uiState.value = _uiState.value.copy(isUpdating = false, message = "固件更新失败，请稍后重试") }
        }
    }

    /** 点击开始更新时自动复用已保存的热点配置；设备重启后清理旧 IP。 */
    fun startSelectedUpdateAuto() {
        val manifest = _uiState.value.latest
        if (manifest == null) {
            _uiState.value = _uiState.value.copy(message = "请先选择固件版本")
            return
        }
        viewModelScope.launch {
            var ip = _uiState.value.wifiIp
            if (ip.isNullOrBlank()) {
                val ssid = _uiState.value.wifiSsid.trim()
                val password = _uiState.value.wifiPassword
                if (ssid.isBlank() || password.length < 8) {
                    _uiState.value = _uiState.value.copy(message = "请先保存手机热点名称和密码")
                    return@launch
                }
                if (!app.bleManager.configureWifi(ssid, password)) {
                    _uiState.value = _uiState.value.copy(message = "请先连接车辆蓝牙")
                    return@launch
                }
                _uiState.value = _uiState.value.copy(isConnectingWifi = true, message = "正在自动连接手机热点")
                for (attempt in 0 until 30) {
                    delay(1_000)
                    ip = _uiState.value.wifiIp
                    if (!ip.isNullOrBlank()) break
                    app.bleManager.write("STATE")
                }
                _uiState.value = _uiState.value.copy(isConnectingWifi = false)
            }
            val reachable = if (!ip.isNullOrBlank()) waitForDevice(ip!!) else false
            if (ip.isNullOrBlank() || !reachable) {
                app.bleManager.disconnectWifi()
                _uiState.value = _uiState.value.copy(wifiIp = null, message = "设备未连接当前手机热点，请确认热点已开启")
                return@launch
            }
            _uiState.value = _uiState.value.copy(isUpdating = true, progress = OtaProgress(0, manifest.sizeBytes), message = "正在更新固件")
            runCatching { wifiOtaRepository.uploadToDevice(ip!!, manifest).collect { progress -> _uiState.value = _uiState.value.copy(progress = progress) } }
                .onSuccess {
                    app.bleManager.disconnectWifi()
                    _uiState.value = _uiState.value.copy(isUpdating = false, wifiIp = null, message = "更新完成，设备已重启")
                }
                .onFailure {
                    app.bleManager.disconnectWifi()
                    _uiState.value = _uiState.value.copy(isUpdating = false, message = "固件更新失败，请稍后重试")
                }
        }
    }

    /** 热点刚建立时允许 ARP、路由和 ESP32 HTTP 服务完成启动。 */
    private suspend fun waitForDevice(ip: String): Boolean {
        repeat(6) { attempt ->
            if (runCatching { wifiOtaRepository.checkDevice(ip) }.getOrDefault(false)) return true
            if (attempt < 5) delay(750)
        }
        return false
    }

    /** 离开固件页面或取消更新时，确保设备退出热点模式。 */
    fun stopHotspot() {
        if (!_uiState.value.isUpdating) app.bleManager.disconnectWifi()
        _uiState.value = _uiState.value.copy(wifiIp = null, isConnectingWifi = false)
    }
}
