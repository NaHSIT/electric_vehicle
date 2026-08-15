/**
 * 模块作用：封装 Android BLE 扫描、连接、鉴权、读写特征值和状态回调。
 * @date 2026.08.05
 * @author lql
 */
package com.example.electroic.data.bluetooth

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import com.example.electroic.domain.BleDeviceInfo
import com.example.electroic.domain.VehicleState
import java.util.ArrayDeque
import java.util.UUID
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class BleManager(context: Context) {
    companion object {
        val SERVICE_UUID: UUID = UUID.fromString("8ec90001-f315-4f60-9fb8-838830daea50")
        val CONTROL_UUID: UUID = UUID.fromString("8ec90002-f315-4f60-9fb8-838830daea50")
        private const val CONNECTION_TIMEOUT_MS = 30_000L
        private const val STATE_SETTLE_DELAY_MS = 180L
    }

    private val appContext = context.applicationContext
    private val adapter: BluetoothAdapter? = appContext.getSystemService(BluetoothManager::class.java)?.adapter
    private val mainHandler = Handler(Looper.getMainLooper())
    private var gatt: BluetoothGatt? = null
    private var control: BluetoothGattCharacteristic? = null
    private var targetAddress: String? = null
    private var connectionGeneration = 0
    private var operationInFlight = false
    private var currentCommand: String? = null
    private val commandQueue = ArrayDeque<String>()
    private val found = linkedMapOf<String, BleDeviceInfo>()
    private val initiallyEnabled = runCatching { adapter?.isEnabled == true }.getOrDefault(false)

    private val _devices = MutableStateFlow<List<BleDeviceInfo>>(emptyList())
    val devices: StateFlow<List<BleDeviceInfo>> = _devices.asStateFlow()
    private val _state = MutableStateFlow(if (initiallyEnabled) VehicleState.DISCONNECTED else VehicleState.BLUETOOTH_OFF)
    val state: StateFlow<VehicleState> = _state.asStateFlow()
    private val _rssi = MutableStateFlow<Int?>(null)
    val rssi: StateFlow<Int?> = _rssi.asStateFlow()
    private val _bluetoothEnabled = MutableStateFlow(initiallyEnabled)
    val bluetoothEnabled: StateFlow<Boolean> = _bluetoothEnabled.asStateFlow()
    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()
    private val _wifiIp = MutableStateFlow<String?>(null)
    val wifiIp: StateFlow<String?> = _wifiIp.asStateFlow()

    private val bluetoothStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)) {
                BluetoothAdapter.STATE_OFF, BluetoothAdapter.STATE_TURNING_OFF -> handleBluetoothDisabled()
                BluetoothAdapter.STATE_ON -> {
                    _bluetoothEnabled.value = true
                    _state.value = VehicleState.DISCONNECTED
                    _message.value = "蓝牙已开启，正在恢复车辆连接"
                }
            }
        }
    }

    init {
        ContextCompat.registerReceiver(
            appContext,
            bluetoothStateReceiver,
            IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
            // 蓝牙状态变化广播属于系统受保护广播，应用只读取状态并更新自身状态流。
            ContextCompat.RECEIVER_EXPORTED
        )
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) = accept(result)
        override fun onBatchScanResults(results: MutableList<ScanResult>) = results.forEach(::accept)
        override fun onScanFailed(errorCode: Int) {
            _state.value = VehicleState.ERROR
            _message.value = "扫描失败（代码 $errorCode）"
        }
    }

    @SuppressLint("MissingPermission")
    /** 过滤广播包并按设备地址去重，只保留符合车辆服务特征的设备。 */
    private fun accept(result: ScanResult) {
        val name = result.scanRecord?.deviceName ?: result.device.name ?: "未命名 BLE 设备"
        val advertisesVehicleService = result.scanRecord?.serviceUuids?.any { it.uuid == SERVICE_UUID } == true
        found[result.device.address] = BleDeviceInfo(name, result.device.address, result.rssi, advertisesVehicleService)
        _devices.value = found.values.sortedWith(
            compareByDescending<BleDeviceInfo> { it.isLikelyVehicle }.thenByDescending { it.rssi }
        )
    }

    /** 根据 Android 版本检查所需的附近设备或定位权限。 */
    fun hasPermissions(): Boolean = if (Build.VERSION.SDK_INT >= 31) {
        ContextCompat.checkSelfPermission(appContext, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
    } else ContextCompat.checkSelfPermission(appContext, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    fun isBluetoothEnabled(): Boolean = runCatching { adapter?.isEnabled == true }.getOrDefault(false)

    @SuppressLint("MissingPermission")
    fun startScan() {
        // 扫描前清空上一次结果，避免界面显示已经失效的设备。
        if (!hasPermissions()) { _message.value = "请先授予附近设备权限"; return }
        if (!isBluetoothEnabled()) { handleBluetoothDisabled(); return }
        stopScan()
        found.clear()
        _devices.value = emptyList()
        _state.value = VehicleState.SCANNING
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        adapter?.bluetoothLeScanner?.startScan(emptyList(), settings, scanCallback)
    }

    @SuppressLint("MissingPermission")
    /** 停止扫描并把扫描状态恢复为未连接，避免重复持有系统扫描器。 */
    fun stopScan() {
        if (hasPermissions() && isBluetoothEnabled()) {
            runCatching { adapter?.bluetoothLeScanner?.stopScan(scanCallback) }
        }
        if (_state.value == VehicleState.SCANNING) _state.value = VehicleState.DISCONNECTED
    }

    @SuppressLint("MissingPermission")
    @Synchronized
    fun connect(address: String) {
        // 每次连接递增代次，旧 GATT 回调到达时可被安全忽略。
        if (!hasPermissions()) { _message.value = "缺少附近设备权限"; return }
        if (!isBluetoothEnabled()) { handleBluetoothDisabled(); return }
        if (targetAddress == address && (_state.value == VehicleState.CONNECTING || isConnectedState(_state.value))) return

        stopScan()
        closeGattLocked()
        targetAddress = address
        _state.value = VehicleState.CONNECTING
        val generation = ++connectionGeneration
        val createdGatt = runCatching {
            adapter?.getRemoteDevice(address)?.connectGatt(appContext, false, callback, BluetoothDevice.TRANSPORT_LE)
        }.getOrNull()
        if (createdGatt == null) {
            _state.value = VehicleState.DISCONNECTED
            _message.value = "无法创建车辆连接"
            return
        }
        gatt = createdGatt
        mainHandler.postDelayed({
            synchronized(this) {
                if (generation == connectionGeneration && _state.value == VehicleState.CONNECTING) {
                    closeGattLocked()
                    _state.value = VehicleState.DISCONNECTED
                    _message.value = "车辆连接超时，稍后自动重试"
                }
            }
        }, CONNECTION_TIMEOUT_MS)
    }

    private val callback = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(client: BluetoothGatt, status: Int, newState: Int) {
            synchronized(this@BleManager) {
                if (client !== gatt) { client.close(); return }
                if (status == BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_CONNECTED) {
                    if (!client.discoverServices()) failConnectionLocked("无法发现车辆服务")
                    return
                }
                if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                    closeGattLocked()
                    _state.value = VehicleState.DISCONNECTED
                    _rssi.value = null
                }
            }
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(client: BluetoothGatt, status: Int) {
            synchronized(this@BleManager) {
                if (client !== gatt) return
                control = client.getService(SERVICE_UUID)?.getCharacteristic(CONTROL_UUID)
                if (status == BluetoothGatt.GATT_SUCCESS && control != null && client.requestMtu(185)) return
                if (status != BluetoothGatt.GATT_SUCCESS || control == null) {
                    _message.value = "该设备不是爱马士车辆控制器"
                    failConnectionLocked(null)
                    return
                }
                // 连接完成后先读取真实车辆状态。
                enqueueCommandLocked("STATE")
            }
        }

        override fun onMtuChanged(client: BluetoothGatt, mtu: Int, status: Int) {
            synchronized(this@BleManager) {
                if (client === gatt && control != null) enqueueCommandLocked("STATE")
            }
        }

        override fun onCharacteristicWrite(client: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            synchronized(this@BleManager) {
                if (client !== gatt || characteristic.uuid != CONTROL_UUID) return
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    if (status == BluetoothGatt.GATT_INSUFFICIENT_AUTHENTICATION || status == BluetoothGatt.GATT_INSUFFICIENT_ENCRYPTION) {
                        _state.value = VehicleState.AUTH_FAILED
                        _message.value = "车辆加密配对失败"
                    } else _message.value = "车辆指令发送失败（$status）"
                    finishOperationLocked()
                    return
                }
                mainHandler.postDelayed({ readControlAfterWrite(client, characteristic) }, STATE_SETTLE_DELAY_MS)
            }
        }

        override fun onCharacteristicRead(client: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
            handleCharacteristicRead(client, characteristic, value, status)
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicRead(client: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            handleCharacteristicRead(client, characteristic, characteristic.value ?: byteArrayOf(), status)
        }

        override fun onCharacteristicChanged(client: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) = parseState(value)

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(client: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            characteristic.value?.let(::parseState)
        }

        override fun onReadRemoteRssi(client: BluetoothGatt, rssi: Int, status: Int) {
            if (client === gatt && status == BluetoothGatt.GATT_SUCCESS) _rssi.value = rssi
        }
    }

    @SuppressLint("MissingPermission")
    /** 写命令完成后读取状态特征，确保界面拿到车载端执行后的最新状态。 */
    private fun readControlAfterWrite(client: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
        synchronized(this) {
            if (client !== gatt || !operationInFlight) return
            if (!client.readCharacteristic(characteristic)) {
                _message.value = "无法读取车辆真实状态"
                finishOperationLocked()
            }
        }
    }

    private fun handleCharacteristicRead(client: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
        synchronized(this) {
            if (client !== gatt || characteristic.uuid != CONTROL_UUID) return
            if (status == BluetoothGatt.GATT_SUCCESS) parseState(value)
            else _message.value = "车辆状态读取失败（$status）"
            finishOperationLocked()
        }
    }

    /** 将车载端返回的字节数据转换为状态文本，并更新状态流和时间戳。 */
    private fun parseState(bytes: ByteArray) {
        val text = bytes.decodeToString().trim()
        if (text.startsWith("WIFI_IP:")) {
            _wifiIp.value = text.removePrefix("WIFI_IP:").trim().takeIf { it.isNotEmpty() }
            _message.value = "手机热点已连接"
            return
        }
        if (text == "WIFI_CONNECTING") {
            _message.value = "正在连接手机热点"
            return
        }
        if (text == "WIFI_OFF") {
            _wifiIp.value = null
            _message.value = "手机热点已断开"
            return
        }
        if (text == "WIFI_CONFIG_FAILED") {
            _message.value = "手机热点配置失败"
            return
        }
        when (text) {
            "LOCKED" -> _state.value = VehicleState.LOCKED
            "BLE_OWNER" -> _state.value = VehicleState.BLE_OWNER
            "REMOTE_BORROW" -> _state.value = VehicleState.REMOTE_BORROW
            "LOCK_REQUIRED" -> _message.value = "请先锁定车辆再执行此操作"
            "INVALID_NAME" -> _message.value = "蓝牙名称不符合要求"
        }
    }

    @Synchronized
    fun write(command: String): Boolean {
        // BLE 特征值一次只允许一个写操作，其余命令进入队列顺序发送。
        if (!isConnectedState(_state.value) || gatt == null || control == null || !isBluetoothEnabled()) return false
        enqueueCommandLocked(command)
        return true
    }

    /** 通过已加密的 BLE 链路下发手机热点凭据；凭据只在设备内存中使用。 */
    fun configureWifi(ssid: String, password: String): Boolean {
        val ssidHex = ssid.toByteArray(StandardCharsets.UTF_8).joinToString("") { "%02X".format(it.toInt() and 0xFF) }
        val passwordHex = password.toByteArray(StandardCharsets.UTF_8).joinToString("") { "%02X".format(it.toInt() and 0xFF) }
        if (!write("WIFI_BEGIN")) return false
        ssidHex.chunked(8).forEach { write("WIFI_SSID $it") }
        passwordHex.chunked(8).forEach { write("WIFI_PASS $it") }
        write("WIFI_END")
        return true
    }

    /** 仅在固件更新结束或离开更新页面时断开设备热点。 */
    fun disconnectWifi(): Boolean = write("WIFI_OFF")

    private fun enqueueCommandLocked(command: String) {
        if (commandQueue.size >= 64) commandQueue.removeFirst()
        commandQueue.addLast(command)
        drainCommandQueueLocked()
    }

    @SuppressLint("MissingPermission")
    /** 在没有进行中的 GATT 操作时取出下一条命令，保证写入严格串行。 */
    private fun drainCommandQueueLocked() {
        if (operationInFlight || commandQueue.isEmpty()) return
        val client = gatt ?: return
        val characteristic = control ?: return
        val command = commandQueue.removeFirst()
        currentCommand = command
        operationInFlight = true
        val bytes = command.encodeToByteArray()
        val started = try {
            if (Build.VERSION.SDK_INT >= 33) {
                client.writeCharacteristic(characteristic, bytes, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothGatt.GATT_SUCCESS
            } else {
                @Suppress("DEPRECATION")
                characteristic.value = bytes
                @Suppress("DEPRECATION")
                client.writeCharacteristic(characteristic)
            }
        } catch (_: IllegalArgumentException) {
            _message.value = "设备指令格式不受支持"
            false
        }
        if (!started) {
            operationInFlight = false
            currentCommand = null
            commandQueue.addFirst(command)
            mainHandler.postDelayed({
                synchronized(this) { drainCommandQueueLocked() }
            }, 250L)
        }
    }

    private fun finishOperationLocked() {
        operationInFlight = false
        currentCommand = null
        drainCommandQueueLocked()
    }

    fun renameDevice(name: String): Boolean {
        val normalized = name.trim()
        if (normalized.isEmpty() || normalized.encodeToByteArray().size > 20) {
            _message.value = "蓝牙名称需为 1–20 个字节"
            return false
        }
        return write("NAME:$normalized")
    }

    fun setPasskey(passkey: String): Boolean {
        if (!passkey.matches(Regex("\\d{6}"))) return false
        return write("PASSKEY:$passkey")
    }

    @SuppressLint("MissingPermission")
    fun refreshRssi() {
        synchronized(this) {
            if (hasPermissions() && isBluetoothEnabled() && isConnectedState(_state.value)) gatt?.readRemoteRssi()
        }
    }

    @SuppressLint("MissingPermission")
    fun createBond(address: String): Boolean = hasPermissions() && isBluetoothEnabled() && adapter?.getRemoteDevice(address)?.createBond() == true

    @SuppressLint("MissingPermission")
    @Synchronized
    /** 关闭当前 GATT 连接并清理命令队列、特征值和连接状态。 */
    fun disconnect() {
        targetAddress = null
        connectionGeneration++
        runCatching { gatt?.disconnect() }
        closeGattLocked()
        _state.value = VehicleState.DISCONNECTED
        _rssi.value = null
    }

    @SuppressLint("MissingPermission")
    private fun handleBluetoothDisabled() {
        synchronized(this) {
            _bluetoothEnabled.value = false
            connectionGeneration++
            runCatching { gatt?.disconnect() }
            closeGattLocked()
            _state.value = VehicleState.BLUETOOTH_OFF
            _rssi.value = null
            _message.value = "蓝牙已关闭，开启后将自动重连"
        }
    }

    @SuppressLint("MissingPermission")
    private fun failConnectionLocked(message: String?) {
        message?.let { _message.value = it }
        runCatching { gatt?.disconnect() }
        closeGattLocked()
        _state.value = VehicleState.DISCONNECTED
        _rssi.value = null
    }

    @SuppressLint("MissingPermission")
    private fun closeGattLocked() {
        connectionGeneration++
        runCatching { gatt?.close() }
        gatt = null
        control = null
        operationInFlight = false
        currentCommand = null
        commandQueue.clear()
    }

    private fun isConnectedState(value: VehicleState) = value == VehicleState.LOCKED || value == VehicleState.BLE_OWNER || value == VehicleState.REMOTE_BORROW
    fun showMessage(text: String) { _message.value = text }
    fun clearMessage() { _message.value = null }
}
