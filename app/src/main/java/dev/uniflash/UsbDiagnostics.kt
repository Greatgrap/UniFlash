package dev.uniflash

import android.app.Application
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.SystemClock
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalTime
import java.time.format.DateTimeFormatter

private const val PERMISSION = "dev.uniflash.USB_PERMISSION"

enum class Profile(val label: String) {
    NETWORK("M10 正常模式候选 · USB 网卡"),
    ROCKCHIP("Rockchip · 烧录候选"),
    OTHER("USB 设备"),
}

data class DeviceInfo(
    val device: UsbDevice,
    val granted: Boolean,
    val profile: Profile,
    val details: String,
) {
    val candidate get() = isM10UsbId(device.vendorId, device.productId)
}

private fun UsbDevice.describe(granted: Boolean): DeviceInfo {
    var bulkPair = false
    var network = false
    val details = buildString {
        appendLine("VID %04X  PID %04X  #%d".format(vendorId, productId, deviceId))
        appendLine("$deviceName  class $deviceClass/$deviceSubclass/$deviceProtocol")
        for (index in 0 until configurationCount) {
            val config = getConfiguration(index)
            val interfaces = List(config.interfaceCount) { config.getInterface(it) }
            val protocols = interfaces.mapNotNull {
                when (Triple(it.interfaceClass, it.interfaceSubclass, it.interfaceProtocol)) {
                    Triple(224, 1, 3) -> "RNDIS"
                    Triple(2, 6, 0) -> "CDC-ECM"
                    else -> null
                }
            }
            appendLine("配置 ${config.id}  ${protocols.joinToString()}")
            for (intf in interfaces) {
                val endpoints = List(intf.endpointCount) { intf.getEndpoint(it) }
                val bulk = endpoints.filter { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK }
                if (bulk.map { it.direction }.distinct().size == 2) {
                    bulkPair = true
                    if (protocols.isNotEmpty() && intf.interfaceClass == 10) network = true
                }
                appendLine("IF ${intf.id}.${intf.alternateSetting}  class ${intf.interfaceClass}/${intf.interfaceSubclass}/${intf.interfaceProtocol}")
                for (ep in endpoints) {
                    val direction = if (ep.direction == UsbConstants.USB_DIR_IN) "IN" else "OUT"
                    val type = listOf("Control", "Iso", "Bulk", "Interrupt")[ep.type]
                    appendLine("  0x%02X $type $direction  ${ep.maxPacketSize} B".format(ep.address))
                }
            }
        }
    }.trimEnd()
    val profile = when {
        vendorId == 0x0525 && productId == 0xa4a2 && network -> Profile.NETWORK
        vendorId == 0x2207 && bulkPair -> Profile.ROCKCHIP
        else -> Profile.OTHER
    }
    return DeviceInfo(this, granted, profile, details)
}

data class SelectedFirmware(val uri: Uri, val name: String, val loader: M10Loader)

class UsbDiagnostics(private val app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("firmware", Context.MODE_PRIVATE)
    private val assistantConnection = UsbConnection()
    private var permissionTimeout: Job? = null
    var pendingPermission by mutableStateOf<Int?>(null)
        private set
    var guideSeen by mutableStateOf(prefs.getBoolean("guideSeen", false))
        private set

    fun finishGuide() {
        guideSeen = true
        prefs.edit { putBoolean("guideSeen", true) }
    }
    val supported = app.packageManager.hasSystemFeature(PackageManager.FEATURE_USB_HOST)
    private val usb = app.getSystemService(UsbManager::class.java)
    private val modes = mutableStateMapOf<Int, M10Mode>()
    private val checks = mutableStateMapOf<Int, BoardCheck>()
    internal fun checkResult(device: UsbDevice) = checks[device.deviceId]
    fun mode(device: UsbDevice) = modes[device.deviceId]
    var devices by mutableStateOf(emptyList<DeviceInfo>())
        private set
    var log by mutableStateOf("")
        private set
    var busy by mutableStateOf(false)
        private set
    var firmware by mutableStateOf<SelectedFirmware?>(null)
        private set
    var notice by mutableStateOf("")
        private set
    var firmwareReport by mutableStateOf("")
        private set
    var firmwarePercent by mutableStateOf<Int?>(null)
        private set
    var firmwarePhase by mutableStateOf("")
        private set
    private var analysis: Job? = null

    fun cancelAnalysis() { analysis?.cancel() }

    fun diagnoseRoot(id: Int, parityTest: Boolean = false) = viewModelScope.launch {
        if (busy || FlashService.status.value.active) return@launch
        val uri = firmware?.uri ?: return@launch
        val target = devices.singleOrNull { it.device.deviceId == id && it.granted }?.device
        if (target == null || mode(target) !in setOf(M10Mode.VERIFIED, M10Mode.BLOCKED)) {
            record("请重新连接 Loader 并读取芯片信息")
            return@launch
        }
        if (parityTest && (checks[id]?.parity != true || devices.count { it.device.matchesM10Profile() } != 1)) return@launch
        busy = true
        notice = if (parityTest) "正在验证首块写入校验，请保持连接" else "正在比对首块…"
        val trace = StringBuilder()
        record("#$id $notice")
        try {
            val report = withContext(Dispatchers.IO) {
                val fd = checkNotNull(app.contentResolver.openFileDescriptor(uri, "r"))
                val expected = ParcelFileDescriptor.AutoCloseInputStream(fd).use { Firmware.rootPrefix(it.channel) }
                val connection = checkNotNull(usb.openDevice(target)) { "设备已断开" }
                try {
                    connection.withFlashDisk(target) { disk ->
                        if (parityTest) {
                            disk.proveParity(expected) { trace.appendLine(it) }
                            "设备端校验测试通过（0 → 2 → 0）。未开始整板安装。"
                        } else {
                            disk.preflight()
                            diagnoseFirstBlock(expected, { Thread.sleep(500) }, disk::read)
                        }
                    }
                } finally {
                    connection.close()
                }
            }
            if (parityTest) {
                check(devices.any { it.device == target && it.granted } && checks[id]?.parity == true) { "连接已变化" }
                modes[id] = M10Mode.PARITY_VERIFIED
            }
            record("#$id $trace$report")
            notice = if (parityTest) report else "首块诊断已结束，详见日志"
        } catch (e: Exception) {
            notice = "首块诊断失败：${e.message}"
            record("#$id ${trace}首块诊断失败：$e")
        } finally {
            busy = false
        }
    }

    fun analyze(uri: Uri, prepare: Boolean = true) {
        if (busy || FlashService.status.value.active) return
        analysis = viewModelScope.launch {
            busy = true
            firmwarePercent = 0
            firmwarePhase = "打开文件"
            notice = ""
            if (prepare) firmware = null
            val started = SystemClock.elapsedRealtime()
            record(if (prepare) "选择固件 · 核验原包并提取引导程序" else "开始完整解压与模拟")
            firmwareReport = ""
            try {
                val (selected, report) = withContext(Dispatchers.IO) {
                    val resolver = app.contentResolver
                    val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                        ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: error("无法获取文件名")
                    val fd = resolver.openFileDescriptor(uri, "r") ?: error("无法打开镜像")
                    ParcelFileDescriptor.AutoCloseInputStream(fd).use { file ->
                        var last = -1
                        val progress: (Long, Long) -> Unit = { done, size ->
                            ensureActive()
                            val percent = (done * 100 / size).toInt()
                            if (percent != last) {
                                last = percent
                                launch(Dispatchers.Main) { firmwarePercent = percent }
                            }
                        }
                        if (prepare) {
                            launch(Dispatchers.Main) { firmwarePhase = "校验并提取引导程序" }
                            val (loader, preview) = Firmware.prepareV5(file.channel, progress)
                            SelectedFirmware(uri, name, loader) to preview
                        } else {
                            null to Firmware.inspect(name, file.channel, phase = { label ->
                                launch(Dispatchers.Main) { firmwarePhase = label }
                            }, progress = progress)
                        }
                    }
                }
                val seconds = (SystemClock.elapsedRealtime() - started) / 1000.0
                if (selected != null) {
                    firmware = selected
                    rememberFile(uri)
                    record("已提取引导程序 · DDR ${selected.loader.ddr.size - 2} B / usbplug ${selected.loader.usbPlug.size - 2} B")
                }
                firmwareReport = "耗时 %.1f 秒\n".format(seconds) + report
                record("固件分析\n$firmwareReport")
            } catch (e: CancellationException) {
                firmwareReport = "已取消分析"
                if (prepare) rememberFile(null)
                notice = firmwareReport
                throw e
            } catch (e: Exception) {
                firmwareReport = "分析失败：${e.message ?: e.javaClass.simpleName}"
                notice = firmwareReport
                if (prepare) rememberFile(null)
                record(firmwareReport)
            } finally {
                firmwarePercent = null
                busy = false
            }
        }
    }

    private fun rememberFile(uri: Uri?) {
        val old = prefs.getString("uri", null)?.let(Uri::parse)
        val flag = Intent.FLAG_GRANT_READ_URI_PERMISSION
        val saved = uri?.takeIf {
            runCatching { app.contentResolver.takePersistableUriPermission(it, flag) }.isSuccess
        }
        prefs.edit { putString("uri", saved?.toString()) }
        if (old != null && old != saved) {
            runCatching { app.contentResolver.releasePersistableUriPermission(old, flag) }
        }
    }

    fun forgetFirmware() {
        if (busy) return
        firmware = null
        firmwareReport = ""
        notice = ""
        rememberFile(null)
    }

    private fun record(message: String) {
        val time = LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss"))
        log = "$time  $message\n$log".take(32000)
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            refresh()
            if (intent.action == PERMISSION) {
                // The immutable callback carries only our original ID. Trust the OS permission state.
                val id = intent.getIntExtra("id", -1)
                if (pendingPermission != id) return
                clearPending()
                val current = devices.find { it.device.deviceId == id }
                when {
                    current == null -> record("#$id 已断开，授权失效")
                    !current.granted -> {
                        notice = "未获 USB 授权，可再次点击授权"
                        record("#$id $notice")
                    }
                    else -> request(current.device, automatic = true)
                }
            }
        }
    }

    init {
        record("${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} · USB Host=$supported")
        prefs.getString("uri", null)?.let { analyze(Uri.parse(it)) }
        if (supported) {
            val filter = IntentFilter(PERMISSION).apply {
                addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
                addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            }
            ContextCompat.registerReceiver(app, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            refresh()
        }
    }

    override fun onCleared() {
        if (supported) app.unregisterReceiver(receiver)
    }

    fun refresh(manual: Boolean = false) {
        if (!supported) return
        try {
            val next = usb.deviceList.values.sortedBy { it.deviceId }.map { it.describe(usb.hasPermission(it)) }
            val attached = next.map { it.device.deviceId }.toSet()
            assistantConnection.sync(attached)
            pendingPermission?.let { if (it !in attached) clearPending() }
            for (old in devices) {
                if (next.none { it.device == old.device && it.granted && it.candidate }) {
                    modes.remove(old.device.deviceId)
                    checks.remove(old.device.deviceId)
                }
                if (next.none { it.device == old.device }) record("#${old.device.deviceId} 已断开")
            }
            for (item in next) {
                if (manual || item !in devices) {
                    record("${item.profile.label} · 已授权=${item.granted}\n${item.details}")
                }
            }
            devices = next
            if (manual) notice = when {
                next.isEmpty() -> "未发现设备，请检查 OTG 开关和数据线。"
                else -> "已扫描到 ${next.size} 台 USB 设备"
            }
            if (manual) record("扫描完成 · ${next.size} 台设备")
        } catch (e: Exception) {
            record("枚举失败：$e")
        }
    }

    private fun clearPending() {
        permissionTimeout?.cancel()
        pendingPermission = null
    }

    fun connectAssistant() {
        if (!guideSeen || firmware == null) return
        val item = devices.singleOrNull { it.candidate } ?: return
        if (mode(item.device) == null) request(item.device, automatic = true)
    }

    fun request(device: UsbDevice, automatic: Boolean = false) {
        if (busy || FlashService.status.value.active) return
        val id = device.deviceId
        try {
            val granted = usb.hasPermission(device)
            if (granted && pendingPermission == id) clearPending()
            if (pendingPermission != null || !assistantConnection.start(id, granted, manual = !automatic)) return
            notice = ""
            if (granted) {
                inspect(usb.deviceList[device.deviceName] ?: device)
                return
            }
            val callback = Intent(PERMISSION).setPackage(app.packageName).putExtra("id", id)
            val result = PendingIntent.getBroadcast(app, id, callback, PendingIntent.FLAG_IMMUTABLE)
            record("#$id 请求 USB 权限")
            pendingPermission = id
            permissionTimeout = viewModelScope.launch {
                delay(15000)
                if (pendingPermission == id) {
                    pendingPermission = null
                    notice = "未收到 USB 授权结果，请在烧录助手中重试。"
                }
            }
            usb.requestPermission(device, result)
        } catch (e: Exception) {
            clearPending()
            notice = "USB 授权失败：${e.message}"
            record("#$id 请求失败：$e")
        }
    }

    fun inspect(device: UsbDevice, ram: M10Loader? = null) = viewModelScope.launch {
        if (busy || FlashService.status.value.active) return@launch
        if (ram != null && mode(device) != M10Mode.MASKROM) return@launch
        busy = true
        notice = ""
        if (ram != null) record("#${device.deviceId} 开始加载 V0.5.0 RAM · DDR + usbplug")
        val logLines = StringBuilder()
        var board: BoardCheck? = null
        modes.remove(device.deviceId)
        checks.remove(device.deviceId)
        val result = withContext(Dispatchers.IO) {
            try {
                val connection = usb.openDevice(device) ?: error("无法打开设备")
                try {
                    val raw = checkNotNull(connection.rawDescriptors) { "未返回描述符" }
                    check(raw.isNotEmpty()) { "描述符为空" }
                    val detected = when {
                        device.matchesM10Profile() -> M10Mode.detect(raw)
                        isM10UsbId(device.vendorId, device.productId) -> M10Mode.UNKNOWN
                        else -> null
                    }
                    when {
                        ram != null -> M10Mode.WAITING to connection.loadRam(device, ram)
                        detected == M10Mode.LOADER -> {
                            logLines.appendLine("Loader · ${raw.hex()}")
                            val check = connection.withFlashDisk(device) { disk ->
                                disk.inspect { logLines.appendLine(it) }
                            }
                            board = check
                            val stage = if (check.probe.blocked) M10Mode.BLOCKED else M10Mode.VERIFIED
                            stage to stage.label
                        }
                        else -> {
                            val prefix = detected?.let { "${it.label}\n" }.orEmpty()
                            detected to (prefix + "连接成功 · 原始描述符 ${raw.size} B\n" +
                                raw.joinToString(" ") { "%02X".format(it) })
                        }
                    }
                } finally {
                    connection.close()
                }
            } catch (e: Exception) {
                null to "操作失败：$e"
            }
        }
        val (stage, message) = result
        if (stage != null && devices.any { it.device == device && it.granted }) {
            modes[device.deviceId] = stage
            board?.let { checks[device.deviceId] = it }
        }
        if (stage == null) notice = message
        record("#${device.deviceId} $logLines$message")
        busy = false
        if (ram != null) refresh()
    }
}

