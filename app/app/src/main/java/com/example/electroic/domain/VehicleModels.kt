/**
 * 模块作用：定义车辆状态、蓝牙设备信息和 UI 使用的领域模型。
 * @date 2026.08.05
 * @author lql
 */
package com.example.electroic.domain

import com.example.electroic.BuildConfig

enum class VehicleState { BLUETOOTH_OFF, DISCONNECTED, SCANNING, CONNECTING, LOCKED, BLE_OWNER, REMOTE_BORROW, AUTH_FAILED, ERROR }

data class BleDeviceInfo(
    val name: String,
    val address: String,
    val rssi: Int,
    val isLikelyVehicle: Boolean = false
)

data class AppSettings(
    val autoUnlock: Boolean = false,
    val autoLock: Boolean = true,
    val nearThreshold: Int = -70,
    val leaveDelaySeconds: Int = 10
)

data class ActivityRecord(
    val timestamp: Long,
    val type: String,
    val detail: String
)

data class VehicleUiState(
    val vehicleState: VehicleState = VehicleState.DISCONNECTED,
    val devices: List<BleDeviceInfo> = emptyList(),
    val boundAddress: String? = null,
    val displayName: String = "爱马士 G0",
    val rssi: Int? = null,
    val lastConnected: Long? = null,
    val hasConfirmedUnlockWarning: Boolean = false,
    val remoteOnline: Boolean = false,
    /** 服务器最近一次确认的车辆模式，用于蓝牙断开后的安全状态显示。 */
    val remoteMode: String? = null,
    val remotePowerOn: Boolean? = null,
    val remoteFindActive: Boolean = false,
    val remoteFirmwareVersion: String? = null,
    val settings: AppSettings = AppSettings(),
    val history: List<ActivityRecord> = emptyList(),
    val message: String? = null
) {
    val connected: Boolean get() = vehicleState in setOf(VehicleState.LOCKED, VehicleState.BLE_OWNER, VehicleState.REMOTE_BORROW)
    val remoteAvailable: Boolean get() = !BuildConfig.DEMO_MODE && !connected && remoteOnline
    /** 找车不依赖手机蓝牙连接；点击后由服务器返回设备是否在线。 */
    val findAvailable: Boolean get() = !BuildConfig.DEMO_MODE
    val controlAvailable: Boolean get() = connected || remoteAvailable
    val unlocked: Boolean get() = if (!connected && remoteMode != null) {
        remoteMode == "REMOTE_BORROW" || remoteMode == "BLE_OWNER"
    } else vehicleState == VehicleState.BLE_OWNER || vehicleState == VehicleState.REMOTE_BORROW
}
