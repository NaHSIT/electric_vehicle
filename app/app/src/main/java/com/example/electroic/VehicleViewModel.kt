/**
 * 模块作用：连接 UI 与蓝牙车辆控制逻辑，向界面暴露车辆状态和操作方法。
 * @date 2026.08.05
 * @author lql
 */
package com.example.electroic

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.electroic.domain.VehicleState
import com.example.electroic.domain.VehicleUiState
import com.example.electroic.domain.BleDeviceInfo
import com.example.electroic.domain.HardwareStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

class VehicleViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as VehicleApplication
    private val preferences = app.preferences
    private val ble = app.bleManager
    private val remoteCommands = app.remoteVehicleCommandRepository
    private val localMessage = MutableStateFlow<String?>(null)
    private val remoteOnline = MutableStateFlow(false)
    private val remoteStatus = MutableStateFlow<HardwareStatus?>(null)
    private var pendingDevice: BleDeviceInfo? = null
    private var previousBleState: VehicleState? = null

    private val baseUiState = combine(
        preferences.vehicle, ble.state, ble.devices, ble.rssi, ble.message
    ) { stored, state, devices, rssi, bleMessage ->
        VehicleUiState(
            vehicleState = state,
            devices = devices,
            boundAddress = stored.address,
            displayName = stored.displayName,
            rssi = rssi,
            lastConnected = stored.lastConnected,
            hasConfirmedUnlockWarning = stored.hasConfirmedUnlockWarning,
            settings = stored.settings,
            history = stored.history,
            message = bleMessage
        )
    }

    val uiState: StateFlow<VehicleUiState> = combine(baseUiState, remoteOnline, remoteStatus, localMessage) { state, online, hardware, ownMessage ->
        state.copy(
            remoteOnline = online,
            remoteMode = hardware?.mode?.takeIf { it.isNotBlank() && it != "--" },
            remotePowerOn = hardware?.power,
            remoteFindActive = hardware?.find == true,
            remoteFirmwareVersion = hardware?.firmwareVersion,
            message = ownMessage ?: state.message
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), VehicleUiState())

    init {
        viewModelScope.launch {
            while (isActive) {
                // 远程控制使用服务器稳定设备 ID，与手机蓝牙是否连接无关。
                app.hardwareStatusRepository.load("niu-g0")
                    .onSuccess { status ->
                        remoteOnline.value = status.connected
                        remoteStatus.value = status
                    }
                    .onFailure {
                        // 不保留过期的“远程在线”标志，避免在网络已断时误导用户。
                        remoteOnline.value = false
                    }
                // 4G 会话可能在页面打开后才建立；短周期读取只更新在线状态，不发送控制命令。
                delay(5_000L)
            }
        }
        viewModelScope.launch {
            ble.state.collect { state ->
                val previous = previousBleState
                if (previous != null && previous != state) {
                    if (state in setOf(VehicleState.LOCKED, VehicleState.BLE_OWNER, VehicleState.REMOTE_BORROW)) {
                        preferences.recordEvent("连接", "蓝牙连接成功")
                    }
                    if (state in setOf(VehicleState.BLE_OWNER, VehicleState.REMOTE_BORROW) && previous == VehicleState.LOCKED) {
                        preferences.recordEvent("启停", "车辆已启动")
                    } else if (state == VehicleState.LOCKED && previous in setOf(VehicleState.BLE_OWNER, VehicleState.REMOTE_BORROW)) {
                        preferences.recordEvent("启停", "车辆已停止")
                    }
                }
                previousBleState = state
                if (state in setOf(VehicleState.LOCKED, VehicleState.BLE_OWNER, VehicleState.REMOTE_BORROW)) {
                    preferences.setLastConnected(System.currentTimeMillis())
                    pendingDevice?.let { device ->
                        preferences.bind(device.address)
                        preferences.setName(device.name)
                        pendingDevice = null
                    }
                }
            }
        }
    }

    /** 判断当前系统是否已经授予蓝牙扫描和连接权限。 */
    fun hasBlePermissions() = ble.hasPermissions()
    /** 启动蓝牙扫描并刷新设备列表。 */
    fun scan() = ble.startScan()
    /** 停止扫描，释放系统蓝牙扫描资源。 */
    fun stopScan() = ble.stopScan()
    /** 按设备地址发起蓝牙连接。 */
    fun connect(address: String) = ble.connect(address)
    /** 使用已保存的设备地址恢复连接。 */
    fun connectBound() = uiState.value.boundAddress?.let(ble::connect)

    fun bind(device: BleDeviceInfo) {
        // 绑定设备只保存地址和名称，真正的连接仍由 BLE 管理器负责。
        pendingDevice = device
        if (!ble.createBond(device.address)) localMessage.value = "正在连接；如系统提示，请输入配对码"
        ble.connect(device.address)
    }

    /** 发送锁车命令；发送失败时在界面显示连接提示。 */
    fun lock() = sendVehicleCommand("LOCK", "已发送锁车指令")
    /** 找车统一通过云端 4G 下发，触发车辆的大蜂鸣器继电器。 */
    fun findVehicle() {
        sendRemoteAlarm("ALARM_ON", "已触发找车提示音")
    }

    /** 停止找车蜂鸣器，不改变锁车和供电状态。 */
    fun stopVehicleAlarm() {
        sendRemoteAlarm("ALARM_OFF", "已停止找车提示音")
    }

    /** 远程找车只走 4G，不读取蓝牙状态，也不向 BLE 特征值写入。 */
    private fun sendRemoteAlarm(command: String, successMessage: String) {
        viewModelScope.launch {
            remoteCommands.sendCommand("niu-g0", command)
                .onSuccess {
                    localMessage.value = "正在确认车辆状态…"
                    val expected = command == "ALARM_ON"
                    localMessage.value = if (awaitRemoteFindState(expected)) {
                        successMessage
                    } else {
                        "指令已发送，车辆状态更新中"
                    }
                }
                .onFailure { localMessage.value = "操作失败，请稍后重试" }
        }
    }

    /** 以 ESP32 回传的 find 字段为准，避免按钮仅在手机本地切换造成假状态。 */
    private suspend fun awaitRemoteFindState(expected: Boolean): Boolean {
        repeat(12) {
            delay(500L)
            val status = app.hardwareStatusRepository.load("niu-g0").getOrNull()
            if (status != null) {
                remoteOnline.value = status.connected
                remoteStatus.value = status
                if (status.find == expected) return true
            }
        }
        return false
    }

    private fun sendVehicleCommand(command: String, successMessage: String) {
        if (ble.isBluetoothEnabled() && uiState.value.connected && ble.write(command)) {
            localMessage.value = successMessage
            return
        }
        // 4G 网关按当前在线 TCP 会话选择设备，不能传 ESP32 的 BLE MAC。
        val deviceId = "niu-g0"
        viewModelScope.launch {
            val remoteCommand = when (command) {
                "LOCK" -> "REMOTE_LOCK"
                "UNLOCK" -> "REMOTE_UNLOCK"
                else -> command
            }
            remoteCommands.sendCommand(deviceId, remoteCommand)
                .onSuccess {
                    if (command == "LOCK" || command == "UNLOCK") {
                        localMessage.value = "正在确认车辆状态…"
                        val confirmed = awaitRemoteState(command)
                        localMessage.value = if (confirmed) {
                            if (command == "LOCK") "车辆已锁定" else "车辆已解锁"
                        } else {
                            "未收到车辆状态确认，请稍后刷新"
                        }
                    } else {
                        localMessage.value = successMessage
                    }
                }
                .onFailure { localMessage.value = "操作失败，请稍后重试" }
        }
    }

    /** 只有收到 ESP32 的实际 STATUS 回报，才把锁车或解锁显示为成功。 */
    private suspend fun awaitRemoteState(command: String): Boolean {
        val expected = if (command == "LOCK") setOf("LOCKED", "LOCKED_UNPAIRED") else setOf("REMOTE_BORROW")
        repeat(12) {
            delay(500L)
            val status = app.hardwareStatusRepository.load("niu-g0").getOrNull()
            if (status != null) {
                remoteOnline.value = status.connected
                remoteStatus.value = status
                if (status.mode in expected) return true
            }
        }
        return false
    }
    /** 发送解锁命令；车辆端会再次校验加密鉴权和 OTA 状态。 */
    fun unlock() = sendVehicleCommand("UNLOCK", "已发送解锁指令")
    fun confirmUnlockWarningAndUnlock() {
        // 用户确认风险提示后才发送上电命令，避免误触导致车辆启动。
        if (uiState.value.connected && ble.write("UNLOCK")) {
            viewModelScope.launch { preferences.confirmUnlockWarning() }
        } else {
            val deviceId = "niu-g0"
            viewModelScope.launch {
                remoteCommands.sendCommand(deviceId, "REMOTE_UNLOCK")
                    .onSuccess {
                        preferences.confirmUnlockWarning()
                        localMessage.value = "正在确认车辆状态…"
                        localMessage.value = if (awaitRemoteState("UNLOCK")) "车辆已解锁" else "未收到车辆状态确认，请稍后刷新"
                    }
                    .onFailure {
                        localMessage.value = "操作失败，请稍后重试"
                    }
            }
        }
    }
    /** 重新连接最近一次绑定的车辆。 */
    fun reconnect() {
        val address = uiState.value.boundAddress
        localMessage.value = if (address == null) "没有绑定设备，正在扫描附近车辆…" else "正在断开旧连接并重新连接…"
        ble.disconnect()
        if (address == null) {
            ble.startScan()
            return
        }
        viewModelScope.launch {
            delay(300)
            ble.connect(address)
        }
    }
    /** 主动断开当前蓝牙连接。 */
    fun disconnect() = ble.disconnect()

    /** 清除本地绑定信息并断开当前设备。 */
    fun removeDevice() {
        ble.disconnect()
        viewModelScope.launch { preferences.removeDevice(); localMessage.value = "已删除车辆" }
    }

    /** 保存设备新名称，并通过 BLE 命令同步到车载控制器。 */
    fun renameDevice(value: String) {
        if (!uiState.value.connected) {
            localMessage.value = "请先连接车辆再修改蓝牙名称"
            return
        }
        if (uiState.value.vehicleState != VehicleState.LOCKED) {
            localMessage.value = "请先锁定车辆再修改蓝牙名称"
            return
        }
        if (ble.renameDevice(value)) {
            viewModelScope.launch { preferences.setName(value) }
            localMessage.value = "名称已保存，控制器将安全重启并重新连接"
        }
    }
    fun setAutoUnlock(value: Boolean) = viewModelScope.launch { preferences.setAutoUnlock(value) }
    fun setAutoLock(value: Boolean) = viewModelScope.launch { preferences.setAutoLock(value) }
    fun setThreshold(value: Int) = viewModelScope.launch { preferences.setThreshold(value) }
    fun setDelay(value: Int) = viewModelScope.launch { preferences.setDelay(value) }
    fun clearMessage() { localMessage.value = null; ble.clearMessage() }

    fun setPasskey(value: String) {
        val normalized = value.filter(Char::isDigit)
        if (normalized.length != 6) { localMessage.value = "设备密码必须是6位数字"; return }
        if (!uiState.value.connected || !ble.setPasskey(normalized)) {
            localMessage.value = "请先连接并保持车辆锁定，再修改设备密码"
            return
        }
        localMessage.value = "设备密码已保存，后续配对请使用新密码"
    }

    fun deleteHistoryOlderThan(days: Int) = viewModelScope.launch { preferences.deleteHistoryOlderThan(days) }
    fun clearHistory() = viewModelScope.launch { preferences.clearHistory() }

    override fun onCleared() { super.onCleared() }
}
