/**
 * 模块作用：应用主界面，负责展示车辆状态、蓝牙操作和 OTA 入口。
 * @date 2026.08.05
 * @author lql
 */
package com.example.electroic

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.location.Location
import android.location.LocationManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.setContent
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import io.github.sceneview.SceneView
import io.github.sceneview.RenderQuality
import io.github.sceneview.SurfaceType
import io.github.sceneview.math.Position
import io.github.sceneview.math.Rotation
import io.github.sceneview.math.Scale
import io.github.sceneview.node.ModelNode
import io.github.sceneview.rememberCameraNode
import io.github.sceneview.rememberEngine
import io.github.sceneview.rememberModelInstance
import io.github.sceneview.rememberModelLoader
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.electroic.domain.BleDeviceInfo
import com.example.electroic.domain.VehicleState
import com.example.electroic.domain.VehicleUiState
import com.example.electroic.domain.GeoPoint
import com.example.electroic.domain.LocationUiState
import com.example.electroic.domain.ActivityRecord
import com.baidu.mapapi.map.BaiduMap
import com.baidu.mapapi.map.BitmapDescriptorFactory
import com.baidu.mapapi.map.MapStatusUpdateFactory
import com.baidu.mapapi.map.MapView
import com.baidu.mapapi.map.MarkerOptions
import com.baidu.mapapi.map.PolylineOptions
import com.baidu.mapapi.model.LatLng
import com.example.electroic.service.BleForegroundService
import com.example.electroic.ui.theme.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

class MainActivity : ComponentActivity() {
    /** 初始化 Compose 根界面，并绑定车辆 ViewModel 的状态流。 */
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { ElectroicTheme(darkTheme = false) { AimaShiApp() } }
    }
}

private enum class MainTab(val label: String, val navIcon: Int) {
    VEHICLE("车辆", R.drawable.ic_nav_vehicle),
    LOCATION("位置", R.drawable.ic_nav_location),
    DEVICE("设备", R.drawable.ic_nav_device),
    SETTINGS("设置", R.drawable.ic_nav_settings)
}

@Composable
/** 根据当前页面状态组装底部导航、车辆页面、设备绑定和设置页面。 */
private fun AimaShiApp(vm: VehicleViewModel = viewModel()) {
    val state by vm.uiState.collectAsStateWithLifecycle()
    val locationVm: LocationViewModel = viewModel()
    var tab by remember { mutableStateOf(MainTab.VEHICLE) }
    var ota by remember { mutableStateOf(false) }
    var history by remember { mutableStateOf(false) }
    var hardware by remember { mutableStateOf(false) }
    var rawData by remember { mutableStateOf(false) }
    // Demo builds intentionally skip BLE binding so the UI and remote data screens can be reviewed without hardware.
    var binding by remember { mutableStateOf(state.boundAddress == null && !BuildConfig.DEMO_MODE) }
    val snackbar = remember { SnackbarHostState() }
    val context = androidx.compose.ui.platform.LocalContext.current
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
        val coreGranted = if (Build.VERSION.SDK_INT >= 31) {
            grants[Manifest.permission.BLUETOOTH_SCAN] == true && grants[Manifest.permission.BLUETOOTH_CONNECT] == true
        } else grants[Manifest.permission.ACCESS_FINE_LOCATION] == true
        if (coreGranted) vm.scan()
    }

    LaunchedEffect(state.boundAddress) { binding = state.boundAddress == null && !BuildConfig.DEMO_MODE }
    LaunchedEffect(state.message) { state.message?.let { snackbar.showSnackbar(it); vm.clearMessage() } }
    LaunchedEffect(state.boundAddress, state.settings.autoUnlock) {
        // 即使蓝牙暂时关闭也保持重连监控，蓝牙恢复后可以自动继续连接流程。
        if (state.boundAddress != null && vm.hasBlePermissions()) {
            ContextCompat.startForegroundService(context, Intent(context, BleForegroundService::class.java))
        }
    }

    BackHandler(enabled = ota || history || hardware || rawData) {
        when {
            ota -> ota = false
            history -> history = false
            rawData -> rawData = false
            hardware -> hardware = false
        }
    }

    /** 先申请系统蓝牙权限，权限通过后再启动扫描，避免直接调用被系统拒绝。 */
    fun requestAndScan() {
        val permissions = if (Build.VERSION.SDK_INT >= 31) buildList {
            add(Manifest.permission.BLUETOOTH_SCAN); add(Manifest.permission.BLUETOOTH_CONNECT)
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
        }.toTypedArray() else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        permissionLauncher.launch(permissions)
    }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = AppBackground,
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = { if (!binding && !ota && !history && !hardware && !rawData) BottomNavigation(tab, onSelect = { tab = it }) }
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            when {
                binding -> BindingScreen(state, onScan = { if (vm.hasBlePermissions()) vm.scan() else requestAndScan() }, onBind = vm::bind)
                ota -> WifiOtaScreen(onBack = { ota = false })
                history -> HistoryScreen(state.history, vm, onBack = { history = false })
                rawData -> RawModuleDataScreen("niu-g0", onBack = { rawData = false })
                hardware -> HardwareStatusScreen(null, onBack = { hardware = false }, onRawData = { rawData = true })
                tab == MainTab.VEHICLE -> VehicleScreen(state, vm, onDetails = { tab = MainTab.DEVICE })
                // 4G 网关用公网 TCP 会话作为 device_id，不能把 ESP32 BLE MAC 传给定位接口；
                // 传 null 让服务器选择当前在线的最新车辆会话。
                tab == MainTab.LOCATION -> LocationScreenReal(null, locationVm)
                tab == MainTab.DEVICE -> DeviceOverviewScreen(state, onHardware = { hardware = true })
                else -> SettingsScreen(state, vm, onOta = { ota = true }, onHistory = { history = true }, onHardware = { hardware = true })
            }
        }
    }
}

@Composable
/** 绘制底部导航栏，并把用户选择回调给上层页面状态。 */
private fun BottomNavigation(selected: MainTab, onSelect: (MainTab) -> Unit) {
    Row(Modifier.fillMaxWidth().background(Color.White).navigationBarsPadding().height(76.dp), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
        MainTab.entries.forEach { item ->
            val active = item == selected
            Column(Modifier.weight(1f).clickable { onSelect(item) }.padding(vertical = 7.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Box(Modifier.size(34.dp).clip(CircleShape).background(if (active) Sky else Color.Transparent), contentAlignment = Alignment.Center) {
                    Icon(painterResource(item.navIcon), contentDescription = item.label, tint = if (active) BrandBlue else Slate, modifier = Modifier.size(23.dp))
                }
                Text(item.label, color = if (active) BrandBlue else Slate, fontSize = 12.sp, lineHeight = 16.sp, fontWeight = if (active) FontWeight.Bold else FontWeight.Normal, modifier = Modifier.padding(top = 2.dp))
            }
        }
    }
}

@Composable
/** 展示可发现的蓝牙设备列表，并提供扫描和绑定入口。 */
private fun BindingScreen(state: VehicleUiState, onScan: () -> Unit, onBind: (BleDeviceInfo) -> Unit) {
    Column(Modifier.fillMaxSize().padding(24.dp).verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
        Spacer(Modifier.height(20.dp)); BrandMark(); Spacer(Modifier.height(22.dp))
        Text("绑定你的车辆", fontSize = 28.sp, fontWeight = FontWeight.Bold, color = Ink)
        Text("开启蓝牙，寻找附近的智能车辆钥匙", color = Slate, modifier = Modifier.padding(top = 8.dp))
        Spacer(Modifier.height(32.dp))
        if (state.vehicleState == VehicleState.SCANNING) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Text("正在搜索附近的 BLE 设备…", color = Slate, modifier = Modifier.padding(16.dp))
        }
        state.devices.forEach { DeviceCard(it) { onBind(it) } }
        if (state.devices.isEmpty() && state.vehicleState != VehicleState.SCANNING) {
            Card(colors = CardDefaults.cardColors(containerColor = Color.White), shape = RoundedCornerShape(24.dp)) {
                Column(Modifier.fillMaxWidth().padding(28.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("⌁", fontSize = 48.sp, color = BrandBlue)
                    Text("准备连接车辆", fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                    Text("请确保车辆控制器已通电并在附近", color = Slate, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 8.dp))
                }
            }
        }
        Spacer(Modifier.height(20.dp))
        Button(onClick = onScan, modifier = Modifier.fillMaxWidth().height(54.dp), shape = RoundedCornerShape(18.dp)) { Text(if (state.vehicleState == VehicleState.SCANNING) "重新扫描" else "扫描附近车辆", fontSize = 16.sp) }
        Text("配对时请按系统提示输入设备密码", color = Slate, fontSize = 12.sp, modifier = Modifier.padding(top = 14.dp))
    }
}

@Composable
/** 展示单个蓝牙设备的名称、地址和信号强度，并提供连接按钮。 */
private fun DeviceCard(device: BleDeviceInfo, onConnect: () -> Unit) {
    Card(Modifier.fillMaxWidth().padding(bottom = 12.dp), colors = CardDefaults.cardColors(containerColor = Color.White), shape = RoundedCornerShape(22.dp)) {
        Row(Modifier.fillMaxWidth().padding(20.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(48.dp).clip(CircleShape).background(Sky), contentAlignment = Alignment.Center) { Text("钥", color = BrandBlue, fontWeight = FontWeight.Bold) }
            Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
                Text(device.name, fontWeight = FontWeight.Bold)
                Text(
                    "${if (device.isLikelyVehicle) "爱马士车辆" else "附近 BLE 设备"} · ${signalText(device.rssi)}",
                    color = if (device.isLikelyVehicle) BrandBlue else Slate,
                    fontSize = 13.sp
                )
            }
            Button(onClick = onConnect, shape = RoundedCornerShape(14.dp)) { Text("连接") }
        }
    }
}

@Composable
/** 展示车辆当前状态，并根据连接状态启用锁车、解锁和断开操作。 */
private fun VehicleScreen(state: VehicleUiState, vm: VehicleViewModel, onDetails: () -> Unit) {
    var confirmUnlock by remember { mutableStateOf(false) }
    var confirmLock by remember { mutableStateOf(false) }
    val findingVehicle = state.remoteFindActive
    val findPulse = rememberInfiniteTransition(label = "find-vehicle-pulse")
        .animateFloat(1f, 1.035f, infiniteRepeatable(tween(560, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "find-pulse")
    if (confirmLock) AlertDialog(onDismissRequest = { confirmLock = false }, title = { Text("确认锁车") }, text = { Text("确认车辆已停止并锁车？") }, dismissButton = { TextButton(onClick = { confirmLock = false }) { Text("取消") } }, confirmButton = { Button(onClick = { confirmLock = false; vm.lock() }, colors = ButtonDefaults.buttonColors(containerColor = Ink)) { Text("确认") } })
    val statusTitle = when {
        state.vehicleState == VehicleState.BLUETOOTH_OFF -> "手机蓝牙已关闭"
        state.vehicleState == VehicleState.CONNECTING -> "正在连接车辆"
        state.remoteAvailable -> "远程待命"
        !state.connected -> "车辆连接已断开"
        state.unlocked -> "车辆已解锁"
        else -> "车辆已设防"
    }
    val statusSubtitle = when {
        state.vehicleState == VehicleState.BLUETOOTH_OFF -> "开启蓝牙后将自动恢复连接"
        state.vehicleState == VehicleState.CONNECTING -> "正在建立加密连接，请稍候"
        state.remoteAvailable -> "蓝牙未连接，可使用远程控制"
        !state.connected -> "当前车辆锁定状态未知"
        state.unlocked -> "车辆电源已开启"
        else -> "车辆电源已关闭"
    }
    Column(Modifier.fillMaxSize().padding(horizontal = 20.dp).verticalScroll(rememberScrollState())) {
        if (BuildConfig.DEMO_MODE && state.boundAddress == null) {
            Card(
                colors = CardDefaults.cardColors(containerColor = Sky),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth().padding(top = 14.dp)
            ) {
                Text(
                    "演示模式：未绑定 BLE 设备，车辆控制已禁用；地图、轨迹和里程页面可正常查看。",
                    color = BrandBlue,
                    fontSize = 13.sp,
                    modifier = Modifier.padding(14.dp)
                )
            }
        }
        Row(Modifier.fillMaxWidth().padding(vertical = 18.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) { Text("爱马士", fontSize = 14.sp, color = BrandBlue, fontWeight = FontWeight.Bold); Text(state.displayName, fontSize = 28.sp, fontWeight = FontWeight.Bold) }
            Box(Modifier.size(46.dp).clip(CircleShape).background(Sky).clickable(onClick = onDetails), contentAlignment = Alignment.Center) { Icon(painterResource(R.drawable.ic_more), contentDescription = "设备详情", tint = BrandBlue, modifier = Modifier.size(22.dp)) }
        }
        ConnectionPill(state); Spacer(Modifier.height(18.dp))
        Card(colors = CardDefaults.cardColors(containerColor = Color.White), shape = RoundedCornerShape(30.dp), elevation = CardDefaults.cardElevation(1.dp)) {
            Column(Modifier.fillMaxWidth().padding(26.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Box(Modifier.fillMaxWidth().height(190.dp)) {
                    // 3D 模型作为主视觉；2D 电动车图标作为模型加载失败时的稳定兜底。
                    ElectricVehicle3D(state, findingVehicle)
                }
                Spacer(Modifier.height(18.dp)); Text(statusTitle, fontSize = 24.sp, fontWeight = FontWeight.Bold)
                Text(statusSubtitle, color = Slate, modifier = Modifier.padding(top = 5.dp)); Spacer(Modifier.height(22.dp))
                Button(onClick = {
                    when {
                        state.unlocked -> confirmLock = true
                        state.hasConfirmedUnlockWarning -> vm.unlock()
                        else -> confirmUnlock = true
                    }
                }, enabled = state.controlAvailable, modifier = Modifier.fillMaxWidth().height(58.dp), shape = RoundedCornerShape(18.dp), colors = ButtonDefaults.buttonColors(containerColor = if (state.unlocked) Ink else BrandBlue)) { Text(if (!state.controlAvailable) "等待车辆连接" else if (state.remoteAvailable) "远程控制" else if (state.unlocked) "锁定车辆" else "解锁车辆", fontSize = 17.sp, fontWeight = FontWeight.Bold) }
                Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(
                        onClick = { if (findingVehicle) vm.stopVehicleAlarm() else vm.findVehicle() },
                    // 按钮状态来自 ESP32 的 find 回报，不在手机本地预先切换。
                    enabled = state.findAvailable,
                        modifier = (if (findingVehicle) Modifier.fillMaxWidth() else Modifier.weight(1f)).height(50.dp).graphicsLayer {
                            if (findingVehicle) { scaleX = findPulse.value; scaleY = findPulse.value }
                        },
                        shape = RoundedCornerShape(16.dp),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = if (findingVehicle) Danger else BrandBlue)
                    ) { Text(if (findingVehicle) "停止找车" else "找车", fontWeight = if (findingVehicle) FontWeight.Bold else FontWeight.Normal) }
                }
                when {
                    state.vehicleState == VehicleState.BLUETOOTH_OFF -> Text("车辆不在附近时仍可使用找车", color = Slate, modifier = Modifier.padding(top = 12.dp))
                    state.vehicleState == VehicleState.CONNECTING -> LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 14.dp))
                    !state.connected -> TextButton(onClick = vm::reconnect) { Text("立即重新连接") }
                }
            }
        }
        Spacer(Modifier.height(16.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) { InfoTile("蓝牙信号", state.rssi?.let { "$it dBm" } ?: "--", Modifier.weight(1f)); InfoTile("自动解锁", if (state.settings.autoUnlock) "已开启" else "已关闭", Modifier.weight(1f)) }
        Spacer(Modifier.height(12.dp)); InfoTile("最近连接", formatLastConnected(state.lastConnected), Modifier.fillMaxWidth()); Spacer(Modifier.height(24.dp))
    }
    if (confirmUnlock) AlertDialog(onDismissRequest = { confirmUnlock = false }, title = { Text("确认解锁车辆？") }, text = { Text("附近人员可能可以启动车辆。") }, dismissButton = { TextButton(onClick = { confirmUnlock = false }) { Text("取消") } }, confirmButton = { Button(onClick = { confirmUnlock = false; vm.confirmUnlockWarningAndUnlock() }) { Text("确认解锁") } })
}

/** 根据车辆状态绘制带呼吸光效、连接波纹和锁体变化的电动车插画。 */
@Composable
private fun ElectricVehicle3D(state: VehicleUiState, findingVehicle: Boolean) {
    val engine = rememberEngine()
    val modelLoader = rememberModelLoader(engine)
    val cameraNode = rememberCameraNode(engine)
    // 固定模型，仅允许程序控制镜头运镜；所有相机点均在车体外部，避免穿模空白。
    // 驾驶者视线的电影级主镜头：低位右前方三分之四构图，完整展示车头、车把和车身比例。
    val cockpitPosition = floatArrayOf(2.05f, 1.86f, -2.72f)
    val overviewPosition = floatArrayOf(3.10f, 2.10f, -3.55f)
    val cockpitLook = floatArrayOf(0f, 1.06f, 0.42f)
    val overviewLook = floatArrayOf(0f, 0.9f, 0f)
    val startupProgress by animateFloatAsState(
        targetValue = if (state.unlocked) 1f else 0f,
        animationSpec = tween(1050, easing = FastOutSlowInEasing),
        label = "startup-visual-transition"
    )
    val environmentProgress by animateFloatAsState(
        targetValue = if (state.unlocked) 1f else 0f,
        animationSpec = tween(700, easing = FastOutSlowInEasing),
        label = "environment-transition"
    )
    val findSweep by rememberInfiniteTransition(label = "find-3d-sweep")
        .animateFloat(0f, 1f, infiniteRepeatable(tween(1800, easing = LinearEasing), RepeatMode.Restart), label = "find-sweep")
    LaunchedEffect(Unit) {
        cameraNode.position = Position(x = overviewPosition[0], y = overviewPosition[1], z = overviewPosition[2])
        cameraNode.lookAt(Position(x = overviewLook[0], y = overviewLook[1], z = overviewLook[2]))
    }
    LaunchedEffect(state.unlocked) {
        val from = if (state.unlocked) overviewPosition else cockpitPosition
        val to = if (state.unlocked) cockpitPosition else overviewPosition
        val fromLook = if (state.unlocked) overviewLook else cockpitLook
        val toLook = if (state.unlocked) cockpitLook else overviewLook
        val startedAt = System.nanoTime()
        val durationMs = 1050L
        while (true) {
            val t = ((System.nanoTime() - startedAt) / 1_000_000f / durationMs).coerceIn(0f, 1f)
            val eased = t * t * (3f - 2f * t)
            val arc = kotlin.math.sin(t * Math.PI).toFloat()
            cameraNode.position = Position(
                x = from[0] + (to[0] - from[0]) * eased + arc * 0.68f,
                y = from[1] + (to[1] - from[1]) * eased,
                z = from[2] + (to[2] - from[2]) * eased
            )
            cameraNode.lookAt(Position(
                x = fromLook[0] + (toLook[0] - fromLook[0]) * eased,
                y = fromLook[1] + (toLook[1] - fromLook[1]) * eased,
                z = fromLook[2] + (toLook[2] - fromLook[2]) * eased
            ))
            if (t >= 1f) break
            kotlinx.coroutines.delay(16L)
        }
    }
    LaunchedEffect(findingVehicle) {
        if (findingVehicle) {
            val startedAt = System.nanoTime()
            while (true) {
                val phase = (((System.nanoTime() - startedAt) / 1_000_000L) % 2600L) / 2600f
                val angle = (phase * Math.PI * 2.0).toFloat()
                val base = if (state.unlocked) cockpitPosition else overviewPosition
                cameraNode.position = Position(
                    x = base[0] + kotlin.math.sin(angle.toDouble()).toFloat() * 0.28f,
                    y = base[1] + kotlin.math.sin(angle.toDouble() * 2.0).toFloat() * 0.04f,
                    z = base[2] + kotlin.math.cos(angle.toDouble()).toFloat() * 0.20f
                )
                val target = if (state.unlocked) cockpitLook else overviewLook
                cameraNode.lookAt(Position(x = target[0], y = target[1], z = target[2]))
                kotlinx.coroutines.delay(16L)
            }
        } else {
            val base = if (state.unlocked) cockpitPosition else overviewPosition
            val target = if (state.unlocked) cockpitLook else overviewLook
            cameraNode.position = Position(x = base[0], y = base[1], z = base[2])
            cameraNode.lookAt(Position(x = target[0], y = target[1], z = target[2]))
        }
    }
    Box(
        Modifier.size(300.dp).clip(RoundedCornerShape(28.dp))
    ) {
        VehicleEnvironmentBackdrop(isDriving = false, alpha = 1f - environmentProgress)
        VehicleEnvironmentBackdrop(isDriving = true, alpha = environmentProgress)
        SceneView(
            modifier = Modifier.fillMaxSize(),
            surfaceType = SurfaceType.TextureSurface,
            // 必须保持透明，后面的车库/道路环境才可见；残留线条通过状态切换时
            // 重置模型与相机处理，不能用不透明 Surface 把环境背景盖掉。
            isOpaque = false,
            renderQuality = RenderQuality.Performance,
            autoCenterContent = false,
            autoFitContent = false,
            engine = engine,
            modelLoader = modelLoader,
            cameraNode = cameraNode,
            cameraManipulator = null
        ) {
            rememberModelInstance(modelLoader, "aima_g0.glb")?.let {
                ModelNode(
                    modelInstance = it,
                    scaleToUnits = 1.46f,
                    autoAnimate = false,
                    rotation = Rotation(z = kotlin.math.sin(startupProgress * Math.PI).toFloat() * 1.2f),
                    scale = Scale(1f + kotlin.math.sin(startupProgress * Math.PI).toFloat() * 0.012f)
                )
            }
        }
        if (findingVehicle) {
            androidx.compose.foundation.Canvas(Modifier.fillMaxSize()) {
                val radius = size.minDimension * (0.24f + findSweep * 0.34f)
                val alpha = 0.46f * (1f - findSweep)
                drawCircle(Color(0xFF3D8DFF).copy(alpha = alpha), radius, Offset(size.width / 2f, size.height * 0.58f), style = Stroke(width = 3f))
                drawArc(Color(0xFFB9E7FF).copy(alpha = 0.78f), findSweep * 360f, 72f, false, Offset(size.width / 2f - radius, size.height * 0.58f - radius), Size(radius * 2f, radius * 2f), style = Stroke(width = 5f, cap = StrokeCap.Round))
            }
        }
    }
}

/** 锁车显示停车位环境，解锁显示道路环境，作为透明 3D 模型的场景底。 */
@Composable
private fun VehicleEnvironmentBackdrop(isDriving: Boolean, alpha: Float) {
    androidx.compose.foundation.Canvas(Modifier.fillMaxSize().graphicsLayer(alpha = alpha)) {
        if (isDriving) {
            drawRect(Brush.verticalGradient(listOf(Color(0xFFB8DDE9), Color(0xFFE7F0ED), Color(0xFF83908A))))
            val horizonY = size.height * 0.56f
            val vanishing = Offset(size.width * 0.5f, horizonY)
            drawRect(Color(0xFF4A5458), Offset(0f, horizonY), Size(size.width, size.height - horizonY))
            // 两侧绿化采用透视缩放的树冠与灌木，不使用矩形色块。
            for (i in 0..4) {
                val depth = i / 4f
                val y = horizonY + (size.height - horizonY) * (0.10f + depth * 0.48f)
                val radius = 4f + depth * 12f
                val leftX = size.width * (0.13f - depth * 0.07f)
                val rightX = size.width * (0.87f + depth * 0.07f)
                drawLine(Color(0xFF6D5944).copy(alpha = 0.45f), Offset(leftX, y + radius), Offset(leftX, y + radius * 2.2f), 2f)
                drawLine(Color(0xFF6D5944).copy(alpha = 0.45f), Offset(rightX, y + radius), Offset(rightX, y + radius * 2.2f), 2f)
                drawCircle(Color(0xFF5E855D).copy(alpha = 0.72f), radius, Offset(leftX, y))
                drawCircle(Color(0xFF789C69).copy(alpha = 0.62f), radius * 0.68f, Offset(leftX - radius * 0.48f, y + radius * 0.10f))
                drawCircle(Color(0xFF5E855D).copy(alpha = 0.72f), radius, Offset(rightX, y))
                drawCircle(Color(0xFF789C69).copy(alpha = 0.62f), radius * 0.68f, Offset(rightX + radius * 0.48f, y + radius * 0.10f))
            }
            for (i in 0..5) {
                val t1 = 0.18f + i * 0.135f
                val t2 = t1 + 0.065f
                val p1 = Offset(vanishing.x, horizonY + (size.height - horizonY) * t1)
                val p2 = Offset(vanishing.x, horizonY + (size.height - horizonY) * t2)
                drawLine(Color(0xFFF0D78E), p1, p2, 2f + i * 0.8f)
            }
            drawOval(Color.Black.copy(alpha = 0.17f), Offset(size.width * 0.29f, size.height * 0.74f), Size(size.width * 0.42f, size.height * 0.12f))
        } else {
            drawRect(Brush.verticalGradient(listOf(Color(0xFFDCE7EA), Color(0xFFB9C5C8), Color(0xFF7D888A))))
            // 车库墙面和顶部柔光，避免停车环境像一张平面贴图。
            drawRect(Color(0xFFF5FAFA).copy(alpha = 0.38f), Offset(size.width * 0.16f, size.height * 0.16f), Size(size.width * 0.68f, size.height * 0.025f))
            drawRect(Color(0xFF6C787B).copy(alpha = 0.22f), Offset(size.width * 0.11f, size.height * 0.22f), Size(size.width * 0.04f, size.height * 0.46f))
            drawRect(Color(0xFF6C787B).copy(alpha = 0.22f), Offset(size.width * 0.85f, size.height * 0.22f), Size(size.width * 0.04f, size.height * 0.46f))
            val floor = Path().apply {
                moveTo(0f, size.height * 0.67f)
                lineTo(size.width, size.height * 0.67f)
                lineTo(size.width, size.height)
                lineTo(0f, size.height)
                close()
            }
            drawPath(floor, Color(0xFF687477))
            drawLine(Color(0xFFE8EEF0).copy(alpha = 0.80f), Offset(size.width * 0.27f, size.height * 0.67f), Offset(size.width * 0.20f, size.height), 2f)
            drawLine(Color(0xFFE8EEF0).copy(alpha = 0.80f), Offset(size.width * 0.73f, size.height * 0.67f), Offset(size.width * 0.80f, size.height), 2f)
            drawOval(Color.Black.copy(alpha = 0.18f), Offset(size.width * 0.29f, size.height * 0.74f), Size(size.width * 0.42f, size.height * 0.12f))
        }
    }
}

@Composable
/** 将连接状态转换为颜色和文字提示，帮助用户快速判断车辆是否在线。 */
private fun ConnectionPill(state: VehicleUiState) {
    val (text, color) = if (state.remoteAvailable) {
        "远程在线" to Success
    } else when (state.vehicleState) {
        VehicleState.BLUETOOTH_OFF -> "手机蓝牙已关闭" to Danger
        VehicleState.SCANNING -> "正在扫描" to Warning; VehicleState.CONNECTING -> "正在连接" to Warning
        VehicleState.LOCKED, VehicleState.BLE_OWNER -> "蓝牙已连接" to BrandBlue; VehicleState.REMOTE_BORROW -> "远程使用中" to Success
        VehicleState.AUTH_FAILED -> "配对鉴权失败" to Danger; VehicleState.ERROR -> "连接异常" to Danger; else -> "蓝牙未连接" to Slate
    }
    Row(Modifier.clip(RoundedCornerShape(50)).background(color.copy(alpha = .1f)).padding(horizontal = 12.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) { Box(Modifier.size(8.dp).clip(CircleShape).background(color)); Spacer(Modifier.width(7.dp)); Text(text, color = color, fontSize = 13.sp, fontWeight = FontWeight.Medium) }
}

@Composable
/** 绘制统一样式的信息卡片，用于显示车辆模式、信号等只读数据。 */
private fun InfoTile(label: String, value: String, modifier: Modifier, valueColor: Color = Ink) { Card(modifier, colors = CardDefaults.cardColors(containerColor = Color.White), shape = RoundedCornerShape(20.dp), elevation = CardDefaults.cardElevation(defaultElevation = 0.dp), border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFFE8EDF5))) { Column(Modifier.padding(18.dp)) { Text(label, color = Slate, fontSize = 13.sp); Text(value, color = valueColor, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 5.dp)) } } }

@Composable
/** 展示自动解锁、自动上锁、距离阈值和延迟等车辆设置。 */
private fun LocationScreenReal(deviceId: String?, vm: LocationViewModel) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val locationState by vm.uiState.collectAsStateWithLifecycle()
    var phonePoint by remember { mutableStateOf<GeoPoint?>(null) }
    var vehicleAddress by remember { mutableStateOf<String?>(null) }
    var mapTitle by remember { mutableStateOf("地图") }
    var mapFocus by remember { mutableStateOf<MapFocus>(MapFocus.Phone) }
    var mapFocusRequest by remember { mutableIntStateOf(0) }
    var locationPermissionGranted by remember { mutableStateOf(hasLocationPermission(context)) }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
        locationPermissionGranted = grants[Manifest.permission.ACCESS_FINE_LOCATION] == true || grants[Manifest.permission.ACCESS_COARSE_LOCATION] == true
        if (locationPermissionGranted) phonePoint = lastKnownPhonePoint(context)
    }
    LaunchedEffect(deviceId) {
        vm.refresh(deviceId)
        if (locationPermissionGranted) phonePoint = lastKnownPhonePoint(context)
        else permissionLauncher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
    }
    LaunchedEffect(locationState.summary.location) {
        val point = locationState.summary.location
        vehicleAddress = if (point == null) null else "地址查询中…"
        if (point != null) {
            vehicleAddress = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { reverseGeocode(point) }
        }
    }
    DisposableEffect(locationPermissionGranted) {
        if (!locationPermissionGranted) return@DisposableEffect onDispose { }
        val manager = context.getSystemService(LocationManager::class.java)
        val listener = object : android.location.LocationListener {
            override fun onLocationChanged(location: Location) {
                phonePoint = GeoPoint(location.longitude, location.latitude, location.time.toString())
            }
        }
        runCatching {
            val providers = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
                .filter { manager?.isProviderEnabled(it) == true }
            providers.sortedBy { if (it == LocationManager.GPS_PROVIDER) 0 else 1 }
                .forEach { provider -> manager?.requestLocationUpdates(provider, 500L, 0f, listener) }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                providers.forEach { provider ->
                    manager?.getCurrentLocation(provider, null, ContextCompat.getMainExecutor(context)) { location ->
                        if (location != null) phonePoint = GeoPoint(location.longitude, location.latitude, location.time.toString())
                    }
                }
            }
        }.onFailure { android.util.Log.w("LocationMap", "location updates unavailable", it) }
        onDispose { runCatching { manager?.removeUpdates(listener) } }
    }
    Column(Modifier.fillMaxSize().padding(horizontal = 20.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(mapTitle, fontSize = 28.sp, lineHeight = 34.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            TextButton(onClick = vm::clearDisplayedTrack, enabled = locationState.track.isNotEmpty()) { Text("清除轨迹") }
            TextButton(onClick = { mapTitle = "地图"; vm.refresh(deviceId); phonePoint = lastKnownPhonePoint(context) }) { Text("刷新") }
        }
        LocationMapReal(
            state = locationState,
            phone = phonePoint,
            focus = mapFocus,
            focusRequest = mapFocusRequest,
            modifier = Modifier.fillMaxWidth().weight(1f),
            onLocateMe = {
                if (phonePoint != null) { mapTitle = "当前我的位置"; mapFocus = MapFocus.Phone; mapFocusRequest++ }
                else context.startActivity(Intent(android.provider.Settings.ACTION_LOCATION_SOURCE_SETTINGS))
            },
            onLocateVehicle = { if (locationState.summary.location != null) { mapTitle = "当前车辆位置"; mapFocus = MapFocus.Vehicle; mapFocusRequest++ } },
            onRoute = { if (locationState.summary.location != null && phonePoint != null) openRouteToVehicle(context, phonePoint!!, locationState.summary.location!!) },
            onShare = { locationState.summary.location?.let { shareVehicleLocation(context, it, locationState.summary.lastSeen) } }
        )
        LocationLegend(locationState.summary.location, phonePoint, locationState.summary.connected, locationState.summary.locationStale)
        Row(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            InfoTile("车辆里程", "${"%.2f".format(Locale.US, locationState.summary.totalMileageM / 1000.0)} km", Modifier.weight(1f))
            InfoTile("车辆状态", if (locationState.summary.connected) "4G在线" else "未连接", Modifier.weight(1f))
        }
        val vehicle = locationState.summary.location
        if (locationState.error != null) {
            Text(locationState.error!!, color = if (locationState.summary.locationStale) Slate else Danger, fontSize = 12.sp, modifier = Modifier.padding(vertical = 8.dp))
        }
        if (!vehicleAddress.isNullOrBlank() && vehicleAddress != "地址查询中…") {
            Text("车辆：$vehicleAddress", color = Slate, fontSize = 12.sp, modifier = Modifier.padding(vertical = 8.dp))
        }
    }
}

private enum class MapFocus { Vehicle, Phone }

@Composable
private fun LocationLegend(vehicle: GeoPoint?, phone: GeoPoint?, vehicleOnline: Boolean, vehicleLocationStale: Boolean) {
    val distance = if (vehicle != null && phone != null) {
        val result = FloatArray(1)
        Location.distanceBetween(phone.latitude, phone.longitude, vehicle.latitude, vehicle.longitude, result)
        result[0]
    } else null
    Row(
        Modifier.fillMaxWidth().padding(top = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            LegendItem(
                when {
                    vehicleLocationStale -> "车辆 · 最后位置"
                    vehicleOnline -> "车辆 · 远程在线"
                    else -> "车辆 · 离线"
                },
                if (vehicleOnline) BrandBlue else Slate,
                "vehicle"
            )
            LegendItem("我的位置", BrandBlue, "person")
        }
        Text(
            when {
                distance == null -> "距离 --"
                distance < 1000f -> "距离 ${distance.toInt()} m"
                else -> "距离 ${"%.2f".format(Locale.US, distance / 1000f)} km"
            },
            color = Ink,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold
        )
    }
}

@Composable
private fun LegendItem(label: String, color: androidx.compose.ui.graphics.Color, icon: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        MapActionIcon(icon, color)
        Text(label, color = Ink, fontSize = 12.sp, modifier = Modifier.padding(start = 4.dp))
    }
}

@Composable
private fun LocationMapReal(
    state: LocationUiState,
    phone: GeoPoint?,
    focus: MapFocus,
    focusRequest: Int,
    modifier: Modifier,
    onLocateMe: () -> Unit,
    onLocateVehicle: () -> Unit,
    onRoute: () -> Unit,
    onShare: () -> Unit
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var initialPhoneCentered by remember { mutableStateOf(false) }
    var appliedFocusRequest by remember { mutableIntStateOf(-1) }
    Box(modifier.clip(RoundedCornerShape(24.dp))) {
        AndroidView(modifier = Modifier.fillMaxSize(), factory = { MapView(context) }, update = { mapView ->
            runCatching {
                val map = mapView.map
                map.clear()
                if (state.track.size >= 2) map.addOverlay(PolylineOptions().points(state.track.map { it.toBd09LatLng() }).width(9).color(0xFF1D73E8.toInt()))
                state.summary.location?.let { point ->
                    runCatching {
                        map.addOverlay(MarkerOptions().position(point.toBd09LatLng()).icon(BitmapDescriptorFactory.fromResource(android.R.drawable.ic_menu_compass)).zIndex(10))
                    }.onFailure {
                        android.util.Log.w("LocationMap", "vehicle marker failed; using fallback", it)
                    map.addOverlay(MarkerOptions().position(point.toBd09LatLng()).icon(BitmapDescriptorFactory.fromResource(android.R.drawable.ic_menu_compass)).zIndex(10))
                    }
                }
                phone?.let { point ->
                    // Use the SDK/Android resource marker for the phone location. It is stable across Baidu SDK versions.
                    map.addOverlay(MarkerOptions().position(point.toBd09LatLng()).icon(BitmapDescriptorFactory.fromResource(android.R.drawable.ic_menu_mylocation)).zIndex(20))
                }
                val target = when (focus) {
                    MapFocus.Phone -> phone ?: state.summary.location ?: state.track.lastOrNull()
                    MapFocus.Vehicle -> state.summary.location ?: phone ?: state.track.lastOrNull()
                }
                val shouldCenter = focusRequest != appliedFocusRequest || (focus == MapFocus.Phone && phone != null && !initialPhoneCentered)
                if (shouldCenter) {
                    target?.let {
                        map.animateMapStatus(MapStatusUpdateFactory.newLatLngZoom(it.toBd09LatLng(), 17f))
                        if (focus == MapFocus.Phone) initialPhoneCentered = true
                        appliedFocusRequest = focusRequest
                    }
                }
            }.onFailure {
                android.util.Log.e("LocationMap", "map update failed", it)
            }
        })
        Column(Modifier.align(Alignment.BottomStart).padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SmallMapButton(onClick = onShare, enabled = state.summary.location != null, icon = "share")
            SmallMapButton(onClick = onRoute, enabled = state.summary.location != null && phone != null, icon = "route")
            SmallMapButton(onClick = onLocateVehicle, enabled = state.summary.location != null, icon = "vehicle")
            SmallMapButton(onClick = onLocateMe, enabled = true, icon = "person")
        }
    }
}

@Composable
private fun SmallMapButton(onClick: () -> Unit, enabled: Boolean, icon: String) {
    FloatingActionButton(onClick = { if (enabled) onClick() }, modifier = Modifier.size(50.dp), containerColor = Color.White, contentColor = if (enabled) BrandBlue else Slate, elevation = FloatingActionButtonDefaults.elevation(4.dp)) {
        MapActionIcon(icon, if (enabled) BrandBlue else Slate)
    }
}

@Composable
private fun MapActionIcon(kind: String, color: Color) {
    val icon = when (kind) {
        "share" -> R.drawable.ic_share_location
        "route" -> R.drawable.ic_route
        "vehicle" -> R.drawable.ic_vehicle_action
        else -> R.drawable.ic_person_action
    }
    Icon(
        painter = painterResource(icon),
        contentDescription = kind,
        tint = color,
        modifier = Modifier.size(27.dp)
    )
}

private fun hasLocationPermission(context: android.content.Context): Boolean =
    ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED

private fun openRouteToVehicle(context: android.content.Context, phone: GeoPoint, vehicle: GeoPoint) {
    val phoneBd09 = phone.toBd09()
    val vehicleBd09 = vehicle.toBd09()
    val uri = android.net.Uri.parse(
        "baidumap://map/direction?origin=latlng:${phoneBd09.latitude},${phoneBd09.longitude}|name:我的位置" +
            "&destination=latlng:${vehicleBd09.latitude},${vehicleBd09.longitude}|name:车辆&mode=walking&coord_type=bd09ll"
    )
    val baiduIntent = Intent(Intent.ACTION_VIEW, uri)
    if (baiduIntent.resolveActivity(context.packageManager) != null) {
        context.startActivity(baiduIntent)
    } else {
        val webUri = android.net.Uri.parse(
            "https://api.map.baidu.com/direction?origin=latlng:${phoneBd09.latitude},${phoneBd09.longitude}|name:我的位置" +
                "&destination=latlng:${vehicleBd09.latitude},${vehicleBd09.longitude}|name:车辆&mode=walking&region=中国&output=html&src=webapp.baidu.openAPIdemo"
        )
        context.startActivity(Intent(Intent.ACTION_VIEW, webUri))
    }
}

private fun shareVehicleLocation(context: android.content.Context, vehicle: GeoPoint, lastSeen: String?) {
    val vehicleBd09 = vehicle.toBd09()
    val text = android.net.Uri.parse("https://api.map.baidu.com/marker").buildUpon()
        .appendQueryParameter("location", "${vehicleBd09.latitude},${vehicleBd09.longitude}")
        .appendQueryParameter("title", "车辆位置")
        .appendQueryParameter("content", "车辆当前位置")
        .appendQueryParameter("output", "html")
        .appendQueryParameter("src", "vehicle_app")
        .build()
        .toString()
    val send = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_SUBJECT, "车辆当前位置")
        putExtra(Intent.EXTRA_TEXT, text)
    }
    context.startActivity(Intent.createChooser(send, "分享车辆位置"))
}

private fun reverseGeocode(point: GeoPoint): String? {
    return runCatching {
        val bd09 = point.toBd09()
        val uri = android.net.Uri.parse("https://api.map.baidu.com/reverse_geocoding/v3/").buildUpon()
            .appendQueryParameter("ak", BuildConfig.BAIDU_MAP_ANDROID_AK)
            .appendQueryParameter("output", "json")
            .appendQueryParameter("coordtype", "bd09ll")
            .appendQueryParameter("location", "${bd09.latitude},${bd09.longitude}")
            .build()
        val connection = (java.net.URL(uri.toString()).openConnection() as java.net.HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 8_000
            readTimeout = 8_000
        }
        try {
            if (connection.responseCode !in 200..299) return@runCatching null
            val json = org.json.JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
            val result = json.optJSONObject("result") ?: return@runCatching null
            result.optString("formatted_address").takeIf { it.isNotBlank() }
                ?: result.optString("sematic_description").takeIf { it.isNotBlank() }
        } finally {
            connection.disconnect()
        }
    }.getOrNull()
}

private fun GeoPoint.toBd09LatLng(): LatLng {
    val point = toBd09()
    return LatLng(point.latitude, point.longitude)
}

/** Convert WGS84 from Android/GNSS and DTU to Baidu's BD-09 map coordinates. */
private fun GeoPoint.toBd09(): GeoPoint {
    if (longitude !in 72.0..137.9 || latitude !in 0.8..55.9) return this
    val dLat = transformLat(longitude - 105.0, latitude - 35.0)
    val dLon = transformLon(longitude - 105.0, latitude - 35.0)
    val radLat = latitude / 180.0 * Math.PI
    val magic = 1 - 0.006693421622965943 * kotlin.math.sin(radLat) * kotlin.math.sin(radLat)
    val sqrtMagic = kotlin.math.sqrt(magic)
    val mgLat = latitude + (dLat * 180.0) / ((6378245.0 * (1 - 0.006693421622965943)) / (magic * sqrtMagic) * Math.PI)
    val mgLon = longitude + (dLon * 180.0) / (6378245.0 / sqrtMagic * kotlin.math.cos(radLat) * Math.PI)
    val x = mgLon
    val y = mgLat
    val z = kotlin.math.sqrt(x * x + y * y) + 0.00002 * kotlin.math.sin(y * Math.PI * 3000.0 / 180.0)
    val theta = kotlin.math.atan2(y, x) + 0.000003 * kotlin.math.cos(x * Math.PI * 3000.0 / 180.0)
    return GeoPoint(z * kotlin.math.cos(theta) + 0.0065, z * kotlin.math.sin(theta) + 0.006, timestamp)
}

private fun transformLat(x: Double, y: Double): Double =
    -100.0 + 2.0 * x + 3.0 * y + 0.2 * y * y + 0.1 * x * y + 0.2 * kotlin.math.sqrt(kotlin.math.abs(x)) +
        (20.0 * kotlin.math.sin(6.0 * x * Math.PI) + 20.0 * kotlin.math.sin(2.0 * x * Math.PI)) * 2.0 / 3.0 +
        (20.0 * kotlin.math.sin(y * Math.PI) + 40.0 * kotlin.math.sin(y / 3.0 * Math.PI)) * 2.0 / 3.0 +
        (160.0 * kotlin.math.sin(y / 12.0 * Math.PI) + 320.0 * kotlin.math.sin(y * Math.PI / 30.0)) * 2.0 / 3.0

private fun transformLon(x: Double, y: Double): Double =
    300.0 + x + 2.0 * y + 0.1 * x * x + 0.1 * x * y + 0.1 * kotlin.math.sqrt(kotlin.math.abs(x)) +
        (20.0 * kotlin.math.sin(6.0 * x * Math.PI) + 20.0 * kotlin.math.sin(2.0 * x * Math.PI)) * 2.0 / 3.0 +
        (20.0 * kotlin.math.sin(x * Math.PI) + 40.0 * kotlin.math.sin(x / 3.0 * Math.PI)) * 2.0 / 3.0 +
        (150.0 * kotlin.math.sin(x / 12.0 * Math.PI) + 300.0 * kotlin.math.sin(x / 30.0 * Math.PI)) * 2.0 / 3.0

private fun compassMapMarker(context: android.content.Context, color: Int): com.baidu.mapapi.map.BitmapDescriptor {
    val size = 64
    val view = object : android.view.View(context) {
        private val stroke = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            style = android.graphics.Paint.Style.STROKE
            strokeWidth = 3.2f
            this.color = color
        }
        private val fill = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            style = android.graphics.Paint.Style.FILL
            this.color = color
        }

        override fun onDraw(canvas: android.graphics.Canvas) {
            val c = size / 2f
            val r = size * 0.32f
            canvas.drawCircle(c, c, r, stroke)
            canvas.drawCircle(c, c, r * 0.56f, stroke)
            canvas.drawLine(c, c - r - 9f, c, c + r + 9f, stroke)
            canvas.drawLine(c - r - 9f, c, c + r + 9f, c, stroke)
            val diamond = android.graphics.Path().apply {
                moveTo(c, c - r * 0.72f)
                lineTo(c + r * 0.24f, c)
                lineTo(c, c + r * 0.72f)
                lineTo(c - r * 0.24f, c)
                close()
            }
            canvas.drawPath(diamond, fill)
            canvas.drawCircle(c, c, 3.5f, fill)
        }
    }
    view.measure(
        android.view.View.MeasureSpec.makeMeasureSpec(size, android.view.View.MeasureSpec.EXACTLY),
        android.view.View.MeasureSpec.makeMeasureSpec(size, android.view.View.MeasureSpec.EXACTLY)
    )
    view.layout(0, 0, size, size)
    return BitmapDescriptorFactory.fromView(view)
}

private fun currentLocationMarker(context: android.content.Context): com.baidu.mapapi.map.BitmapDescriptor {
    val size = 64
    val view = object : android.view.View(context) {
        private val outer = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            style = android.graphics.Paint.Style.FILL
            color = 0x553B82F6
        }
        private val ring = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            style = android.graphics.Paint.Style.STROKE
            strokeWidth = 3f
            color = android.graphics.Color.WHITE
        }
        private val core = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            style = android.graphics.Paint.Style.FILL
            color = 0xFF2563EB.toInt()
        }

        override fun onDraw(canvas: android.graphics.Canvas) {
            val c = size / 2f
            canvas.drawCircle(c, c, 22f, outer)
            canvas.drawCircle(c, c, 11f, core)
            canvas.drawCircle(c, c, 11f, ring)
            canvas.drawLine(c, 4f, c, 17f, ring)
            canvas.drawLine(c, 47f, c, 60f, ring)
            canvas.drawLine(4f, c, 17f, c, ring)
            canvas.drawLine(47f, c, 60f, c, ring)
        }
    }
    view.measure(
        android.view.View.MeasureSpec.makeMeasureSpec(size, android.view.View.MeasureSpec.EXACTLY),
        android.view.View.MeasureSpec.makeMeasureSpec(size, android.view.View.MeasureSpec.EXACTLY)
    )
    view.layout(0, 0, size, size)
    return BitmapDescriptorFactory.fromView(view)
}

private fun vehicleMapMarker(context: android.content.Context, online: Boolean): com.baidu.mapapi.map.BitmapDescriptor {
    val size = 76
    val bodyColor = if (online) 0xFF1D73E8.toInt() else 0xFF7B8794.toInt()
    val statusColor = if (online) 0xFF21A366.toInt() else 0xFF9AA3AD.toInt()
    val view = object : android.view.View(context) {
        private val body = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            style = android.graphics.Paint.Style.FILL
            color = bodyColor
        }
        private val outline = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            style = android.graphics.Paint.Style.STROKE
            strokeWidth = 2.5f
            color = android.graphics.Color.WHITE
        }
        private val window = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            style = android.graphics.Paint.Style.FILL
            color = 0xFFE7F2FF.toInt()
        }
        private val wheel = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            style = android.graphics.Paint.Style.FILL
            color = 0xFF263238.toInt()
        }
        private val status = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            style = android.graphics.Paint.Style.FILL
            color = statusColor
        }

        override fun onDraw(canvas: android.graphics.Canvas) {
            // NIU G0 side silhouette: two wheels, deck, seat and handlebar.
            val rearX = 22f
            val frontX = 54f
            val wheelY = 53f
            canvas.drawCircle(rearX, wheelY, 9f, wheel)
            canvas.drawCircle(frontX, wheelY, 9f, wheel)
            canvas.drawCircle(rearX, wheelY, 3f, window)
            canvas.drawCircle(frontX, wheelY, 3f, window)
            canvas.drawLine(rearX, wheelY - 2f, 38f, 39f, body)
            canvas.drawLine(38f, 39f, frontX, wheelY - 2f, body)
            canvas.drawLine(29f, 42f, 47f, 42f, body)
            canvas.drawRoundRect(27f, 37f, 47f, 44f, 4f, 4f, body)
            canvas.drawRoundRect(27f, 37f, 47f, 44f, 4f, 4f, outline)
            canvas.drawLine(38f, 38f, 43f, 21f, body)
            canvas.drawLine(43f, 21f, 55f, 18f, body)
            canvas.drawLine(53f, 16f, 59f, 17f, body)
            canvas.drawRoundRect(25f, 29f, 40f, 34f, 3f, 3f, body)
            canvas.drawRoundRect(25f, 29f, 40f, 34f, 3f, 3f, outline)
            canvas.drawCircle(59f, 20f, 3f, window)
            canvas.drawCircle(size - 10f, 13f, 7f, status)
            canvas.drawCircle(size - 10f, 13f, 7f, outline)
        }
    }
    view.measure(
        android.view.View.MeasureSpec.makeMeasureSpec(size, android.view.View.MeasureSpec.EXACTLY),
        android.view.View.MeasureSpec.makeMeasureSpec(size, android.view.View.MeasureSpec.EXACTLY)
    )
    view.layout(0, 0, size, size)
    return BitmapDescriptorFactory.fromView(view)
}

private fun lastKnownPhonePoint(context: android.content.Context): GeoPoint? {
    return runCatching {
        val manager = context.getSystemService(LocationManager::class.java) ?: return@runCatching null
        val location = manager.getProviders(true)
            .mapNotNull { provider -> runCatching { manager.getLastKnownLocation(provider) }.getOrNull() }
            .maxByOrNull(Location::getTime)
        location?.let { GeoPoint(it.longitude, it.latitude, it.time.toString()) }
    }.onFailure {
        android.util.Log.w("LocationMap", "last known location unavailable", it)
    }.getOrNull()
}

@Composable private fun SettingsCard(content: @Composable ColumnScope.() -> Unit) = Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = Color.White), shape = RoundedCornerShape(22.dp), elevation = CardDefaults.cardElevation(defaultElevation = 0.dp), border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFFE8EDF5))) { Column(content = content) }
@Composable private fun SettingsSwitch(title: String, subtitle: String, checked: Boolean, onChecked: (Boolean) -> Unit) { Row(Modifier.fillMaxWidth().padding(18.dp), verticalAlignment = Alignment.CenterVertically) { Column(Modifier.weight(1f)) { Text(title, fontWeight = FontWeight.Medium); Text(subtitle, color = Slate, fontSize = 12.sp, modifier = Modifier.padding(top = 3.dp)) }; Switch(checked = checked, onCheckedChange = onChecked) } }
@Composable private fun SectionLabel(text: String) = Text(text, color = Slate, fontSize = 13.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(start = 4.dp, top = 22.dp, bottom = 8.dp))
@Composable private fun SettingsLink(title: String, subtitle: String, onClick: () -> Unit) { Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(18.dp), verticalAlignment = Alignment.CenterVertically) { Column(Modifier.weight(1f)) { Text(title, fontWeight = FontWeight.Medium); Text(subtitle, color = Slate, fontSize = 12.sp, modifier = Modifier.padding(top = 3.dp)) }; Text("›", color = Slate, fontSize = 26.sp) } }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HardwareStatusScreen(deviceId: String?, onBack: () -> Unit, onRawData: () -> Unit) {
    val app = androidx.compose.ui.platform.LocalContext.current.applicationContext as VehicleApplication
    val vm: HardwareStatusViewModel = viewModel(factory = HardwareStatusViewModelFactory(app.hardwareStatusRepository))
    val status by vm.state.collectAsStateWithLifecycle()
    LaunchedEffect(deviceId) {
        // 硬件页不能只在首次进入时读取一次；4G连接可能在页面打开后才建立。
        while (isActive) {
            vm.refresh(deviceId)
            delay(5_000L)
        }
    }
    Scaffold(containerColor = AppBackground, topBar = {
        TopAppBar(title = { Text("硬件状态监控", fontWeight = FontWeight.Bold) }, navigationIcon = { TextButton(onClick = onBack) { Text("‹ 返回") } }, colors = TopAppBarDefaults.topAppBarColors(containerColor = AppBackground))
    }) { padding ->
        Column(Modifier.padding(padding).padding(20.dp).verticalScroll(rememberScrollState())) {
            SettingsCard { Column(Modifier.padding(18.dp)) { Text(if (status.connected) "4G 模块已在线" else "4G 模块离线", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = if (status.connected) Success else Slate); Text("车辆模式：${status.mode}", color = Slate, modifier = Modifier.padding(top = 6.dp)); Text("最近上报：${formatServerTime(status.updatedAt ?: status.lastSeen) ?: "--"}", color = Slate, fontSize = 12.sp, modifier = Modifier.padding(top = 3.dp)) } }
            Spacer(Modifier.height(14.dp))
            val hardwareRows = listOf(
                Triple("4G / UART", if (!status.connected) "离线" else if (status.air) "正常" else "未上报", if (!status.connected) Danger else if (status.air) Success else Slate),
                Triple("M100 RDY", if (status.moduleReady) "正常" else "未就绪", if (status.moduleReady) Success else Slate),
                Triple("BLE 连接", if (status.ble) "已连接" else "未连接", if (status.ble) Success else Slate),
                Triple("车辆电源", if (status.power) "已开启" else "已关闭", Slate),
                Triple("小蜂鸣器", if (status.smallBuzzer) "工作中" else "正常", if (status.smallBuzzer) Success else Slate),
                Triple("大蜂鸣器继电器", if (status.largeRelay) "工作中" else "正常", if (status.largeRelay) Success else Slate),
                Triple("找车提示", if (status.find) "执行中" else "正常", if (status.find) Success else Slate),
                Triple("固件升级", if (status.ota) "升级中" else "正常", if (status.ota) Success else Slate)
            )
            hardwareRows.chunked(2).forEach { row ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    row.forEach { (label, value, color) -> InfoTile(label, value, Modifier.weight(1f), color) }
                    if (row.size == 1) Spacer(Modifier.weight(1f))
                }
                Spacer(Modifier.height(10.dp))
            }
            Button(onClick = { vm.refresh(deviceId) }, modifier = Modifier.fillMaxWidth()) { Text("刷新硬件状态") }
            OutlinedButton(onClick = onRawData, modifier = Modifier.fillMaxWidth().padding(top = 10.dp)) { Text("原始数据管理") }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RawModuleDataScreen(deviceId: String, onBack: () -> Unit) {
    val app = LocalContext.current.applicationContext as VehicleApplication
    val vm: RawModuleDataViewModel = viewModel(factory = RawModuleDataViewModelFactory(app.rawModuleDataRepository))
    val state by vm.state.collectAsStateWithLifecycle()
    var formatted by remember { mutableStateOf(false) }
    var transport by remember { mutableStateOf("4G") }
    var outbound by remember { mutableStateOf("") }
    val recognizedTypes = listOf(
        "STATE / LOCK / UNLOCK", "FIND_VEHICLE / ALARM_ON / ALARM_OFF", "REMOTE_LOCK / REMOTE_UNLOCK", "OTA_BEGIN / OTA_CHUNK / OTA_CANCEL", "NAME / PASSKEY / WIFI_CONFIG"
    )
    LaunchedEffect(deviceId) { vm.refresh(deviceId) }
    Scaffold(containerColor = AppBackground, topBar = {
        TopAppBar(title = { Text("原始数据管理", fontWeight = FontWeight.Bold) }, navigationIcon = { TextButton(onClick = onBack) { Text("返回") } }, colors = TopAppBarDefaults.topAppBarColors(containerColor = AppBackground))
    }) { padding ->
        Column(Modifier.padding(padding).padding(horizontal = 20.dp).verticalScroll(rememberScrollState())) {
            SettingsCard {
                Column(Modifier.padding(18.dp)) {
                    Text("模块可识别数据", fontWeight = FontWeight.Bold, fontSize = 18.sp)
                    Text("ESP32 / Air780EG 支持的输入命令和数据类型", color = Slate, fontSize = 12.sp, modifier = Modifier.padding(top = 5.dp))
                    recognizedTypes.forEach { type ->
                        Text("• $type", color = Ink, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp))
                    }
                }
            }
            Spacer(Modifier.height(14.dp))
            SettingsCard {
                Column(Modifier.padding(18.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("下发原始数据", fontWeight = FontWeight.Bold, fontSize = 18.sp, modifier = Modifier.weight(1f))
                        FilterChip(selected = transport == "4G", onClick = { transport = "4G" }, label = { Text("4G") })
                        Spacer(Modifier.width(6.dp))
                        FilterChip(selected = transport == "BLE", onClick = { transport = "BLE" }, label = { Text("BLE") })
                    }
                    OutlinedTextField(outbound, { outbound = it }, label = { Text("原始数据内容") }, placeholder = { Text("例如 STATE 或 ALARM_OFF") }, modifier = Modifier.fillMaxWidth().padding(top = 12.dp), minLines = 2)
                    Button(onClick = { vm.send(deviceId, transport, outbound) }, enabled = !state.sending && outbound.isNotBlank(), modifier = Modifier.fillMaxWidth().padding(top = 12.dp)) { Text(if (state.sending) "正在下发" else "发送到模块") }
                }
            }
            Spacer(Modifier.height(14.dp))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("模块原始数据", fontSize = 18.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                FilterChip(selected = !formatted, onClick = { formatted = false }, label = { Text("原始") })
                Spacer(Modifier.width(6.dp))
                FilterChip(selected = formatted, onClick = { formatted = true }, label = { Text("格式化") })
                Spacer(Modifier.width(6.dp))
                TextButton(onClick = { vm.refresh(deviceId) }) { Text(if (state.loading) "读取中" else "刷新") }
            }
            if (state.frames.isEmpty() && !state.loading) {
                SettingsCard { Text("暂无服务器原始数据", color = Slate, modifier = Modifier.padding(20.dp)) }
            } else {
                state.frames.forEach { frame ->
                    SettingsCard {
                        Column(Modifier.padding(16.dp)) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text("${frame.direction} · ${frame.transport}", color = BrandBlue, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                                Text(formatServerTime(frame.receivedAt) ?: frame.receivedAt, color = Slate, fontSize = 11.sp)
                            }
                            frame.recognizedType?.let { Text("识别类型：$it", color = Success, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp)) }
                            Text(if (formatted) (frame.parsed ?: formatRawPayload(frame.payload)) else frame.payload, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp))
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                }
            }
            state.message?.let { Text(it, color = if (it.contains("失败")) Danger else Slate, modifier = Modifier.padding(vertical = 10.dp)) }
            Spacer(Modifier.height(24.dp))
        }
    }
}

private fun formatRawPayload(payload: String): String = runCatching {
    when {
        payload.trimStart().startsWith("[") -> org.json.JSONArray(payload).toString(2)
        payload.trimStart().startsWith("{") -> org.json.JSONObject(payload).toString(2)
        payload.startsWith("STATUS,") -> payload.removePrefix("STATUS,").split(',').joinToString("\n") { item ->
            val parts = item.split('=', limit = 2)
            if (parts.size == 2) "${parts[0]}：${parts[1]}" else item
        }
        payload.startsWith("config,") -> payload.split(',').joinToString("\n")
        else -> payload
    }
}.getOrDefault(payload)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HistoryScreen(records: List<ActivityRecord>, vm: VehicleViewModel, onBack: () -> Unit) {
    var retention by remember { mutableStateOf(30) }
    Scaffold(containerColor = AppBackground, topBar = {
        TopAppBar(title = { Text("历史记录", fontWeight = FontWeight.Bold) }, navigationIcon = { TextButton(onClick = onBack) { Text("‹ 返回") } }, colors = TopAppBarDefaults.topAppBarColors(containerColor = AppBackground))
    }) { padding ->
        Column(Modifier.padding(padding).padding(horizontal = 20.dp).verticalScroll(rememberScrollState())) {
            SettingsCard {
                Column(Modifier.padding(18.dp)) {
                    Text("记录保留周期", fontWeight = FontWeight.Bold)
                    Row(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(7 to "7天", 30 to "30天", 90 to "90天", 0 to "永久").forEach { (days, label) ->
                            FilterChip(selected = retention == days, onClick = { retention = days }, label = { Text(label) })
                        }
                    }
                    Button(onClick = { vm.deleteHistoryOlderThan(retention) }, enabled = retention > 0, modifier = Modifier.fillMaxWidth().padding(top = 12.dp)) { Text("按当前周期清理") }
                    OutlinedButton(onClick = vm::clearHistory, modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) { Text("清空全部记录") }
                }
            }
            Spacer(Modifier.height(14.dp))
            if (records.isEmpty()) {
                SettingsCard { Text("暂无连接或启停记录", color = Slate, modifier = Modifier.padding(22.dp)) }
            } else {
                records.forEach { record ->
                    SettingsCard {
                        Row(Modifier.fillMaxWidth().padding(18.dp), verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.size(10.dp).clip(CircleShape).background(if (record.type == "启停") BrandBlue else Success))
                            Column(Modifier.padding(start = 12.dp)) {
                                Text(record.detail, fontWeight = FontWeight.Medium)
                                Text("${record.type} · ${formatHistoryTime(record.timestamp)}", color = Slate, fontSize = 12.sp, modifier = Modifier.padding(top = 3.dp))
                            }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                }
            }
        }
    }
}

private fun formatHistoryTime(value: Long): String = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(Date(value))

/** 将服务器 UTC ISO 时间转换为北京时间，隐藏 T、微秒和时区后缀。 */
private fun formatServerTime(value: String?): String? {
    if (value.isNullOrBlank() || value == "null") return null
    val normalized = value.replace(Regex("\\.(\\d{3})\\d*(?=Z$|[+-]\\d{2}:\\d{2}$)"), ".$1")
    val patterns = if (normalized.contains('.')) {
        listOf("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'")
    } else {
        listOf("yyyy-MM-dd'T'HH:mm:ssXXX", "yyyy-MM-dd'T'HH:mm:ss'Z'")
    }
    val parsed = patterns.firstNotNullOfOrNull { pattern ->
        runCatching {
            SimpleDateFormat(pattern, Locale.US).apply {
                isLenient = false
                timeZone = TimeZone.getTimeZone("UTC")
            }.parse(normalized)
        }.getOrNull()
    } ?: return value
    return SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).apply {
        timeZone = TimeZone.getTimeZone("Asia/Shanghai")
    }.format(parsed)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun WifiOtaScreen(onBack: () -> Unit, vm: RemoteOtaViewModel = viewModel()) {
    val otaState by vm.uiState.collectAsStateWithLifecycle()
    var ssid by remember(otaState.wifiSsid) { mutableStateOf(otaState.wifiSsid) }
    var password by remember(otaState.wifiPassword) { mutableStateOf(otaState.wifiPassword) }
    LaunchedEffect(Unit) { vm.loadReleases() }
    DisposableEffect(Unit) { onDispose { vm.stopHotspot() } }
    // 热点只允许由“开始更新”触发；此页面不提供单独的热点连接按钮。
    return Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = AppBackground,
        topBar = { TopAppBar(title = { Text("固件升级", fontWeight = FontWeight.Bold) }, navigationIcon = { TextButton(onClick = onBack) { Text("返回") } }, colors = TopAppBarDefaults.topAppBarColors(containerColor = AppBackground)) }
    ) { padding ->
        Column(Modifier.padding(padding).padding(20.dp).verticalScroll(rememberScrollState())) {
            SettingsCard {
                Column(Modifier.fillMaxWidth().padding(22.dp)) {
                    Text("固件升级", fontSize = 20.sp, fontWeight = FontWeight.Bold)
                    Text("点击开始更新后，App 会自动连接手机热点并完成更新。", color = Slate, modifier = Modifier.padding(top = 8.dp))
                    OutlinedTextField(ssid, { ssid = it; vm.saveHotspotCredentials(it, password) }, label = { Text("手机热点名称") }, singleLine = true, modifier = Modifier.fillMaxWidth().padding(top = 16.dp))
                    OutlinedTextField(password, { password = it; vm.saveHotspotCredentials(ssid, it) }, label = { Text("热点密码") }, singleLine = true, modifier = Modifier.fillMaxWidth().padding(top = 10.dp))
                    Text("热点配置会自动保存，不会主动连接。", color = Slate, fontSize = 12.sp, modifier = Modifier.padding(top = 10.dp))
                    Button(onClick = vm::loadReleases, enabled = !otaState.isChecking && !otaState.isUpdating, modifier = Modifier.fillMaxWidth().padding(top = 16.dp).height(52.dp), shape = RoundedCornerShape(16.dp)) { Text(if (otaState.isChecking) "正在读取" else "刷新固件列表") }
                    otaState.releases.forEach { release ->
                        Row(Modifier.fillMaxWidth().padding(top = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) { Text("v${release.version} · ${release.sizeBytes / 1024} KB", fontWeight = FontWeight.Bold); Text(release.releaseNotes.ifBlank { "固件更新" }, color = Slate, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp)) }
                            OutlinedButton(onClick = { vm.selectRelease(release) }, enabled = !otaState.isUpdating) { Text("选择") }
                        }
                    }
                    otaState.latest?.let { release ->
                        Text("已选择：${release.version}", fontWeight = FontWeight.Bold, color = BrandBlue, modifier = Modifier.padding(top = 18.dp))
                        Button(onClick = vm::startSelectedUpdateAuto, enabled = !otaState.isUpdating, modifier = Modifier.fillMaxWidth().padding(top = 14.dp).height(52.dp), shape = RoundedCornerShape(16.dp)) { Text(if (otaState.isUpdating) "正在更新" else "开始更新") }
                    }
                    Text(otaState.message, color = Slate, modifier = Modifier.padding(top = 14.dp))
                    otaState.progress?.let { progress ->
                        LinearProgressIndicator(progress = { progress.percent / 100f }, modifier = Modifier.fillMaxWidth().padding(top = 18.dp))
                        Text("${progress.percent}%", color = Slate, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
                    }
                }
            }
        }
    }
    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = AppBackground,
        topBar = { TopAppBar(title = { Text("固件升级", fontWeight = FontWeight.Bold) }, navigationIcon = { TextButton(onClick = onBack) { Text("返回") } }, colors = TopAppBarDefaults.topAppBarColors(containerColor = AppBackground)) }
    ) { padding ->
        Column(Modifier.padding(padding).padding(20.dp).verticalScroll(rememberScrollState())) {
            SettingsCard {
                Column(Modifier.fillMaxWidth().padding(22.dp)) {
                    Text("固件升级", fontSize = 20.sp, fontWeight = FontWeight.Bold)
                    Text("手机热点连接车辆后，直接完成本地更新。", color = Slate, modifier = Modifier.padding(top = 8.dp))
                    OutlinedTextField(ssid, { ssid = it }, label = { Text("手机热点名称") }, singleLine = true, modifier = Modifier.fillMaxWidth().padding(top = 16.dp))
                    OutlinedTextField(password, { password = it }, label = { Text("热点密码") }, singleLine = true, modifier = Modifier.fillMaxWidth().padding(top = 10.dp))
                    Button(onClick = { vm.configureHotspot(ssid, password) }, enabled = !otaState.isConnectingWifi && !otaState.isUpdating, modifier = Modifier.fillMaxWidth().padding(top = 14.dp).height(52.dp), shape = RoundedCornerShape(16.dp)) { Text(if (otaState.isConnectingWifi) "正在连接" else "连接手机热点") }
                    Text(otaState.wifiIp?.let { "已连接：$it" } ?: "设备尚未连接手机热点", color = if (otaState.wifiIp != null) Color(0xFF1A9B67) else Slate, modifier = Modifier.padding(top = 12.dp))
                    Button(onClick = vm::loadReleases, enabled = !otaState.isChecking && !otaState.isUpdating, modifier = Modifier.fillMaxWidth().padding(top = 16.dp).height(52.dp), shape = RoundedCornerShape(16.dp)) { Text(if (otaState.isChecking) "正在读取" else "刷新固件列表") }
                    otaState.releases.forEach { release ->
                        Row(Modifier.fillMaxWidth().padding(top = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) { Text("v${release.version} · ${release.sizeBytes / 1024} KB", fontWeight = FontWeight.Bold); Text(release.releaseNotes.ifBlank { "固件更新" }, color = Slate, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp)) }
                            OutlinedButton(onClick = { vm.selectRelease(release) }, enabled = !otaState.isUpdating) { Text("选择") }
                        }
                    }
                    otaState.latest?.let { release ->
                        Text("已选择：${release.version}", fontWeight = FontWeight.Bold, color = BrandBlue, modifier = Modifier.padding(top = 18.dp))
                        Button(onClick = vm::startSelectedUpdateAuto, enabled = !otaState.isUpdating, modifier = Modifier.fillMaxWidth().padding(top = 14.dp).height(52.dp), shape = RoundedCornerShape(16.dp)) { Text(if (otaState.isUpdating) "正在更新" else "开始更新") }
                    }
                    Text(otaState.message, color = Slate, modifier = Modifier.padding(top = 14.dp))
                    otaState.progress?.let { progress ->
                        LinearProgressIndicator(progress = { progress.percent / 100f }, modifier = Modifier.fillMaxWidth().padding(top = 18.dp))
                        Text("${progress.percent}%", color = Slate, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RemoteOtaScreen(state: VehicleUiState, onBack: () -> Unit, vm: RemoteOtaViewModel = viewModel()) {
    val otaState by vm.uiState.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { vm.loadReleases() }
    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = AppBackground,
        topBar = { TopAppBar(title = { Text("固件升级", fontWeight = FontWeight.Bold) }, navigationIcon = { TextButton(onClick = onBack) { Text("返回") } }, colors = TopAppBarDefaults.topAppBarColors(containerColor = AppBackground)) }
    ) { padding ->
        Column(Modifier.padding(padding).padding(20.dp).verticalScroll(rememberScrollState())) {
            SettingsCard {
                Column(Modifier.fillMaxWidth().padding(22.dp)) {
                    Text("固件升级", fontSize = 20.sp, fontWeight = FontWeight.Bold)
                    Text("选择版本并完成设备更新。", color = Slate, modifier = Modifier.padding(top = 8.dp))
                    Button(onClick = vm::loadReleases, enabled = !otaState.isChecking && !otaState.isUpdating, modifier = Modifier.fillMaxWidth().padding(top = 16.dp).height(52.dp), shape = RoundedCornerShape(16.dp)) { Text(if (otaState.isChecking) "正在读取版本…" else "刷新固件列表") }
                    otaState.releases.forEach { release ->
                        Row(Modifier.fillMaxWidth().padding(top = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) { Text("v${release.version} · ${release.sizeBytes / 1024} KB", fontWeight = FontWeight.Bold); Text(release.releaseNotes.ifBlank { "暂无更新说明" }, color = Slate, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp)) }
                            OutlinedButton(onClick = { vm.selectRelease(release) }, enabled = !otaState.isChecking && !otaState.isUpdating) { Text("选择版本") }
                        }
                    }
                    otaState.latest?.let { manifest ->
                        Text("已选择：${manifest.version} · ${manifest.sizeBytes / 1024} KB", fontWeight = FontWeight.Bold, color = BrandBlue, modifier = Modifier.padding(top = 18.dp))
                        Button(onClick = vm::startSelectedUpdate, enabled = state.remoteOnline && !state.unlocked && !otaState.isUpdating, modifier = Modifier.fillMaxWidth().padding(top = 14.dp).height(52.dp), shape = RoundedCornerShape(16.dp)) { Text(if (otaState.isUpdating) "正在更新…" else "开始更新") }
                    }
                    Text(otaState.message, color = Slate, modifier = Modifier.padding(top = 14.dp))
                    otaState.progress?.let { progress -> LinearProgressIndicator(progress = { progress.percent / 100f }, modifier = Modifier.fillMaxWidth().padding(top = 18.dp)); Text("${progress.percent}%", color = Slate, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp)) }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DeviceOverviewScreen(state: VehicleUiState, onHardware: () -> Unit) {
    Scaffold(containerColor = AppBackground) { padding ->
        Column(Modifier.padding(padding).padding(horizontal = 20.dp).verticalScroll(rememberScrollState())) {
            Text("设备", fontSize = 28.sp, lineHeight = 34.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(vertical = 18.dp))
            Card(
                Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = Color.White),
                shape = RoundedCornerShape(24.dp)
            ) {
                Column(Modifier.fillMaxWidth().padding(22.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    BrandMark()
                    Spacer(Modifier.height(10.dp))
                    Text(state.displayName, fontSize = 21.sp, fontWeight = FontWeight.Bold)
                    ConnectionPill(state)
                }
            }
            SectionLabel("设备状态")
            SettingsCard {
                DetailRow("连接状态", if (state.connected) "已连接" else "未连接")
                DetailRow("车辆状态", if (state.unlocked) "已解锁" else if (state.connected) "已锁定" else "未知")
                DetailRow("信号强度", state.rssi?.let { "$it dBm" } ?: "暂无数据")
                DetailRow("最后连接", formatLastConnected(state.lastConnected), false)
            }
            SectionLabel("硬件信息")
            SettingsCard {
                DetailRow("设备型号", "ESP32-S3 控制器")
                DetailRow("固件版本", state.remoteFirmwareVersion ?: "暂无上报")
                DetailRow("蓝牙地址", state.boundAddress ?: "未绑定", false)
            }
            Spacer(Modifier.height(14.dp))
            SettingsCard {
                SettingsLink("硬件状态监控", "查看 4G、蓝牙、电源、蜂鸣器和继电器状态", onHardware)
            }
            Spacer(Modifier.height(26.dp))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsScreen(
    state: VehicleUiState,
    vm: VehicleViewModel,
    onOta: () -> Unit,
    onHistory: () -> Unit,
    onHardware: () -> Unit
) {
    var editingName by remember { mutableStateOf(false) }
    var editingPasskey by remember { mutableStateOf(false) }
    var newName by remember(state.displayName) { mutableStateOf(state.displayName) }
    var newPasskey by remember { mutableStateOf("123456") }

    Column(Modifier.fillMaxSize().padding(horizontal = 20.dp).verticalScroll(rememberScrollState())) {
        Text("设置", fontSize = 28.sp, lineHeight = 34.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(vertical = 18.dp))
        Text("管理连接、设备、安全与固件", color = Slate, modifier = Modifier.padding(bottom = 16.dp))

        SectionLabel("设备与连接")
        SettingsCard {
            SettingsLink("修改设备名称", "当前名称：${state.displayName}") { editingName = true }
            HorizontalDivider(color = AppBackground)
            SettingsLink("修改设备密码", "修改后下次配对使用新密码") { editingPasskey = true }
            HorizontalDivider(color = AppBackground)
            SettingsLink("重新连接", "重新建立加密蓝牙连接", vm::reconnect)
            HorizontalDivider(color = AppBackground)
            SettingsLink("连接与启停记录", "查看历史记录并按周期清理", onHistory)
        }

        SectionLabel("设备维护")
        SettingsCard {
            SettingsLink("固件升级", "选择已发布固件并完成设备升级", onOta)
            HorizontalDivider(color = AppBackground)
            SettingsLink("硬件状态监控", "查看 4G、蓝牙、电源及执行器状态", onHardware)
        }

        SectionLabel("自动化")
        SettingsCard {
            SettingsSwitch("靠近车辆自动解锁", "检测到已授权手机靠近时执行", state.settings.autoUnlock, vm::setAutoUnlock)
            HorizontalDivider(color = AppBackground)
            Column(Modifier.padding(18.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("靠近阈值", modifier = Modifier.weight(1f), fontWeight = FontWeight.Medium)
                    Text("${state.settings.nearThreshold} dBm", color = BrandBlue, fontWeight = FontWeight.Bold)
                }
                Slider(
                    value = state.settings.nearThreshold.toFloat(),
                    onValueChange = { vm.setThreshold(it.toInt()) },
                    valueRange = -85f..-55f,
                    steps = 5
                )
            }
        }
        Spacer(Modifier.height(26.dp))
    }

    if (editingName) AlertDialog(
        onDismissRequest = { editingName = false },
        title = { Text("修改设备名称") },
        text = { OutlinedTextField(value = newName, onValueChange = { newName = it.take(20) }, singleLine = true) },
        dismissButton = { TextButton(onClick = { editingName = false }) { Text("取消") } },
        confirmButton = { Button(onClick = { vm.renameDevice(newName); editingName = false }) { Text("保存") } }
    )
    if (editingPasskey) AlertDialog(
        onDismissRequest = { editingPasskey = false },
        title = { Text("修改设备密码") },
        text = { OutlinedTextField(value = newPasskey, onValueChange = { newPasskey = it.filter(Char::isDigit).take(6) }, singleLine = true) },
        dismissButton = { TextButton(onClick = { editingPasskey = false }) { Text("取消") } },
        confirmButton = { Button(onClick = { vm.setPasskey(newPasskey); editingPasskey = false }) { Text("保存") } }
    )
}

@Composable private fun DetailRow(label: String, value: String, divider: Boolean = true) { Column { Row(Modifier.fillMaxWidth().padding(18.dp)) { Text(label, color = Slate, modifier = Modifier.weight(1f)); Text(value, color = Ink, fontWeight = FontWeight.Medium, fontSize = 13.sp) }; if (divider) HorizontalDivider(color = AppBackground) } }
@Composable private fun BrandMark() = Box(Modifier.size(64.dp).clip(RoundedCornerShape(20.dp)).background(BrandBlue), contentAlignment = Alignment.Center) { Icon(painterResource(R.drawable.ic_vehicle_action), contentDescription = "爱马士 G0 电动车", tint = Color.White, modifier = Modifier.size(44.dp)) }
/** 根据蓝牙接收信号强度分级显示中文提示。 */
private fun signalText(rssi: Int) = when { rssi >= -65 -> "信号很好"; rssi >= -75 -> "信号良好"; else -> "信号较弱" }
/** 把保存的毫秒时间戳格式化为界面显示的月日和时间。 */
private fun formatLastConnected(value: Long?): String = value?.let { SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(Date(it)) } ?: "从未连接"
