package dev.uniflash

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts.OpenDocument
import androidx.activity.viewModels
import androidx.compose.foundation.Image
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.withResumed
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val model by viewModels<UsbDiagnostics>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (model.supported) lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                while (true) {
                    model.refresh()
                    delay(2000)
                }
            }
        }
        setContent {
            val colors = if (isSystemInDarkTheme()) darkColorScheme(
                primary = Mint, onPrimary = Navy, primaryContainer = Color(0xFF164B46),
                onPrimaryContainer = Mint, background = Color(0xFF0C161B), surface = Color(0xFF17272E),
                surfaceVariant = Color(0xFF22373E), onSurfaceVariant = Color(0xFFB1C5CA)
            ) else lightColorScheme(
                primary = Color(0xFF006F64), onPrimary = Color.White,
                primaryContainer = Color(0xFFD0F5EC), onPrimaryContainer = Color(0xFF00584E),
                background = Color(0xFFF1F6F7), surface = Color.White, onSurface = Navy,
                onBackground = Navy, surfaceVariant = Color(0xFFE0EBED), onSurfaceVariant = Color(0xFF48636C)
            )
            MaterialTheme(colorScheme = colors) {
                Home(model) {
                    val flash = FlashService.status.value
                    val text = "${flash.phase}\n${flash.history}${model.log}".trim()
                    getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("UniFlash", text))
                    if (Build.VERSION.SDK_INT < 33) Toast.makeText(this, "日志已复制", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }
}

private val Mint = Color(0xFF60E4CA)
private val Navy = Color(0xFF102C36)

@Composable
private fun Home(model: UsbDiagnostics, copy: () -> Unit) {
    val flash by FlashService.status.collectAsState()
    val view = LocalView.current
    if (model.busy || flash.active) DisposableEffect(view) {
        val previous = view.keepScreenOn
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = previous }
    }
    var tools by rememberSaveable { mutableStateOf(false) }
    var replayGuide by rememberSaveable { mutableStateOf(false) }
    if (!flash.active && (!model.guideSeen || replayGuide)) {
        BackHandler(replayGuide) { replayGuide = false }
        WelcomeScreen {
            model.finishGuide()
            replayGuide = false
            tools = false
        }
        return
    }
    BackHandler(tools && !flash.active) { tools = false }
    val picker = rememberLauncherForActivityResult(OpenDocument()) { it?.let { uri -> model.analyze(uri) } }
    val candidates = model.devices.filter { it.candidate }
    val target = candidates.singleOrNull()
    val mode = target?.let { model.mode(it.device) }
    val scroll = rememberScrollState()
    val toolScroll = rememberScrollState()
    val flashScroll = rememberScrollState()
    Scaffold { padding ->
        Column(Modifier.padding(padding).fillMaxSize().verticalScroll(
            when { flash.active -> flashScroll; tools -> toolScroll; else -> scroll }
        ).padding(horizontal = 20.dp, vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Row(Modifier.widthIn(max = 600.dp).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Image(painterResource(R.drawable.ic_uniflash), null, Modifier.size(40.dp))
                Spacer(Modifier.width(12.dp))
                Text("UniFlash", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                Spacer(Modifier.width(8.dp))
                Text("v${BuildConfig.VERSION_NAME}", style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                if (!flash.active) TextButton(onClick = { replayGuide = true }, enabled = !model.busy) {
                    Text("使用指南")
                }
            }
            if (flash.active) {
                Panel {
                    Text("安装 V0.5.0", style = MaterialTheme.typography.titleLarge)
                    Progress(flash.phase, flash.percent)
                    flash.stats?.let { stats ->
                        Text("已写入并校验 %.1f / %.1f MiB".format(stats.done / 1048576.0, stats.total / 1048576.0))
                        stats.remainingSeconds?.takeIf { it > 0 }?.let { seconds ->
                            Text("%.2f MiB/s  ·  预计写入剩余 %d 分 %02d 秒".format(
                                stats.bytesPerSecond / 1048576, seconds / 60, seconds % 60
                            ), color = MaterialTheme.colorScheme.primary)
                        }
                    }
                    Text("当前步骤完成后会自动继续。请勿断开 USB 或关闭应用。")
                    Text(flash.history, style = MaterialTheme.typography.bodySmall)
                }
                return@Column
            }
            Surface(Modifier.widthIn(max = 600.dp).fillMaxWidth(), shape = CircleShape,
                color = MaterialTheme.colorScheme.surfaceVariant) {
                Row(Modifier.padding(4.dp)) {
                    listOf("烧录助手", "工具与日志").forEachIndexed { index, label ->
                        val active = tools == (index == 1)
                        Surface(onClick = { tools = index == 1 }, modifier = Modifier.weight(1f),
                            shape = CircleShape, color = if (active) MaterialTheme.colorScheme.surface else Color.Transparent) {
                            Box(Modifier.height(44.dp), contentAlignment = Alignment.Center) {
                                Text(label, fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
                                    color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
            if (flash.phase.isNotBlank()) Panel { Text(flash.phase) }
            if (model.firmwarePercent != null) Panel {
                Progress(model.firmwarePhase, model.firmwarePercent ?: 0)
                TextButton(onClick = model::cancelAnalysis) { Text("取消分析") }
            } else if (model.busy) LinearProgressIndicator(Modifier.widthIn(max = 600.dp).fillMaxWidth())
            if (model.notice.isNotBlank()) Panel { Text(model.notice) }
            if (tools) Tools(model, target, mode, copy)
            else Assistant(model, candidates.size, target, mode,
                choose = { picker.launch(arrayOf("*/*")) }, copy = copy, showTools = { tools = true })
        }
    }
}

@Composable
private fun Assistant(
    model: UsbDiagnostics, count: Int, target: DeviceInfo?, mode: M10Mode?,
    choose: () -> Unit, copy: () -> Unit, showTools: () -> Unit
) {
    val file = model.firmware
    val browser = LocalUriHandler.current
    val context = LocalContext.current
    val c = MaterialTheme.colorScheme
    val parity = mode == M10Mode.PARITY_VERIFIED
    val ready = mode == M10Mode.VERIFIED || parity
    val blocked = mode == M10Mode.BLOCKED
    val single = target?.device
    val check = single?.let(model::checkResult)
    val network = model.devices.any { it.profile == Profile.NETWORK }
    val pending = model.pendingPermission != null
    val owner = LocalLifecycleOwner.current
    // Only prompt while the user is on the assistant, never behind the guide or a file picker.
    LaunchedEffect(owner, file, single?.deviceId, target?.granted, mode, model.busy, pending) {
        if (file != null && single != null && mode == null && !model.busy && (!pending || target.granted)) {
            owner.lifecycle.withResumed { model.connectAssistant() }
        }
    }
    val (title, hint) = when {
        !model.supported -> "未检测到 USB Host" to "这台手机可以离线分析固件。连接行空板需要支持 OTG 的手机。"
        count > 1 -> "连接了多块设备" to "请只保留一块待安装的 M10。"
        pending -> "等待 USB 授权" to "请在系统弹窗中选择「允许」。引导完成后手机可能会再次询问。"
        model.firmwarePercent != null -> "正在处理固件" to "完成后将自动检查已经连接的行空板。"
        model.busy -> "正在与行空板通信" to "请保持 USB 连接，完成后将自动显示下一步。"
        file == null -> "准备系统固件" to "选择官方 V0.5.0 原始 7Z。应用会校验文件并自动提取引导程序，无需解压。"
        blocked && check?.parity == true -> "下一步：测试写入校验" to
            "这块板需要在设备上校验数据。请先备份文件，再进行小范围写入测试。"
        blocked -> "暂停安装" to "无法可靠回读数据，请复制日志排查。"
        single == null && network -> "已检测到 USB 网卡" to "行空板可能已正常开机。请断电，按住板上的 Home 键再插线，白屏后松开。"
        single == null && model.devices.isNotEmpty() -> "未识别到 M10 烧录设备" to "已检测到 USB 设备。请确认已按住板上的 Home 键上电，并使用支持数据传输的 OTG 线。"
        single == null -> "等待连接 M10" to "拔出存储卡，按住板上 Home 键，用 OTG 数据线连接手机。白屏后松开，手机将请求授权。"
        !target.granted -> "允许 USB 访问" to "点击下方按钮，在系统弹窗中选择「允许」。无需切换到工具页。"
        mode == M10Mode.MASKROM -> "已连接烧录设备" to "从选中的固件加载临时引导程序。这一步不会改写板上系统。"
        mode == M10Mode.WAITING -> "等待重新连接" to "请保持连接，几秒后为新设备授权。"
        mode == M10Mode.UNKNOWN -> "设备接口不匹配" to "请按住行空板 Home 键重新接入。仍无法识别时，可复查设备并复制日志。"
        parity -> "首块测试通过" to "实验模式：低地址逐块回读，高地址由设备检查 32 位校验和，无法从手机逐字节核对。"
        ready -> "设备检查通过" to "安装会清除板上数据。请确保手机有 9 GB 可用空间并保持供电。"
        else -> "检查设备" to "读取芯片、存储、分区表和回读边界。检查过程不会写入设备。"
    }
    Surface(Modifier.widthIn(max = 600.dp).fillMaxWidth(), shape = RoundedCornerShape(26.dp),
        color = Navy, contentColor = Color.White) {
        Column(Modifier.padding(22.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("UNIHIKER   /   M10", color = Mint, style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Bold)
            Text(title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            Text(hint, color = Color(0xFFCEDEE2), style = MaterialTheme.typography.bodyMedium)
            if (model.supported && count <= 1 && (file == null || (!ready && !blocked)) && !model.busy && !pending) {
                val action = when {
                    file == null -> "选择 V0.5.0 固件"
                    single == null -> "重新扫描 USB"
                    !target.granted -> "授权并检查设备"
                    mode == M10Mode.MASKROM -> "加载引导程序"
                    mode == M10Mode.WAITING -> "重新识别设备"
                    else -> "检查设备"
                }
                Button(
                    onClick = {
                        when {
                            file == null -> choose()
                            single == null -> model.refresh(true)
                            mode == M10Mode.MASKROM -> model.inspect(single, file.loader)
                            else -> model.request(single)
                        }
                    },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Mint, contentColor = Navy)
                ) { Text(action, fontWeight = FontWeight.Bold) }
            }
        }
    }
    if (blocked && file != null) Panel {
        Text(if (check?.parity == true) "确认设备能检测写入错误" else "USB 回读受限",
            color = if (check?.parity == true) c.onSurface else c.error, fontWeight = FontWeight.Bold)
        if (check?.parity != true) Text(check?.probe?.report?.substringAfterLast('\n') ?: "无法确认回读结果。", style = MaterialTheme.typography.bodyMedium)
        if (check?.parity == true && single != null) {
            var trial by remember(file, single) { mutableStateOf(false) }
            Button(onClick = { trial = true }, enabled = !model.busy, modifier = Modifier.fillMaxWidth()) {
                Text("测试设备端校验 · 16 KiB")
            }
            if (trial) AlertDialog(
                onDismissRequest = { trial = false },
                title = { Text("重写目标首块？") },
                text = { Text("仅限可清空的测试板。将向 LBA 1398784–1398815 写入相同的 V0.5.0 数据最多三次，只改变校验值。此处属于旧系统，可能影响启动。不会自动继续安装。") },
                confirmButton = { TextButton(onClick = {
                    trial = false
                    model.diagnoseRoot(single.deviceId, parityTest = true)
                }) { Text("确认写入首块") } },
                dismissButton = { TextButton(onClick = { trial = false }) { Text("取消") } }
            )
        }
        Row {
            TextButton(onClick = copy) { Text("复制日志") }
            TextButton(onClick = showTools) { Text("查看详情") }
        }
    }
    Panel {
        Step("1", "系统固件", file != null)
        if (file == null) {
            if (!model.supported) TextButton(onClick = choose, enabled = !model.busy) { Text("选择本地固件") }
            TextButton(onClick = {
                runCatching { browser.openUri(Firmware.DOWNLOAD) }.onFailure {
                    Toast.makeText(context, "无法打开浏览器", Toast.LENGTH_SHORT).show()
                }
            }, enabled = !model.busy) { Text("下载官方原包 · 1.4 GiB") }
        } else {
            Text("V0.5.0  ·  校验通过  ·  引导程序已提取", color = c.primary, style = MaterialTheme.typography.bodyMedium)
            Text(file.name, maxLines = 1, overflow = TextOverflow.MiddleEllipsis, style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = choose, enabled = !model.busy) { Text("更换文件") }
        }
        HorizontalDivider(color = c.surfaceVariant)
        Step("2", "连接与检查", ready || blocked)
        Text(when {
            count > 1 -> "请断开多余的设备"
            single == null -> "尚未检测到烧录设备"
            !target.granted -> "设备 #${single.deviceId} · 等待授权"
            check != null -> "RK3308  ·  %.2f GiB  ·  ${mode?.label}".format(check.sectors / 2097152.0)
            else -> "设备 #${single.deviceId} · ${mode?.label ?: "待识别"}"
        }, style = MaterialTheme.typography.bodyMedium)
        if (single != null && (blocked || (file == null && !ready))) {
            OutlinedButton(onClick = { model.request(single) },
                enabled = !model.busy && !pending, modifier = Modifier.fillMaxWidth()) {
                Text(if (target.granted) "重新检查（只读）" else "授权并检查设备")
            }
        }
        HorizontalDivider(color = c.surfaceVariant)
        Step("3", "安装系统", false)
        var confirm by remember(file, single, mode) { mutableStateOf(false) }
        if (file != null && single != null && ready) {
            Button(onClick = { confirm = true }, enabled = !model.busy, modifier = Modifier.fillMaxWidth()) {
                Text(if (parity) "实验安装 · 设备端校验" else "安装 V0.5.0")
            }
            if (confirm) AlertDialog(
                onDismissRequest = { confirm = false },
                title = { Text("覆盖 M10 #${single.deviceId} 的系统？") },
                text = { Text((if (parity) "高地址使用设备端校验，64 KiB 写入模式仍在测试中。" else "") +
                    "将重建 GPT 并替换引导区和系统，板上原有文件将丢失。需 9 GB 可用空间。校验后自动写入，请勿拔线。") },
                confirmButton = {
                    Button(enabled = !model.busy, colors = ButtonDefaults.buttonColors(containerColor = c.error),
                        onClick = {
                            confirm = false
                            runCatching {
                                context.startForegroundService(Intent(context, FlashService::class.java)
                                    .setData(file.uri).putExtra("device", single.deviceId).putExtra("parity", parity))
                            }.onFailure { Toast.makeText(context, "无法启动：${it.message}", Toast.LENGTH_LONG).show() }
                        }) { Text("清除数据并安装") }
                },
                dismissButton = { TextButton(onClick = { confirm = false }) { Text("取消") } }
            )
        } else Text(if (blocked) "回读检查未通过，安装已锁定" else "完成固件和设备检查后可用",
            style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant)
    }
}

@Composable
private fun Step(number: String, title: String, done: Boolean) {
    val c = MaterialTheme.colorScheme
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Surface(shape = CircleShape, color = if (done) c.primary else c.surfaceVariant) {
            Box(Modifier.size(30.dp), contentAlignment = Alignment.Center) {
                Text(if (done) "✓" else number, fontWeight = FontWeight.Bold)
            }
        }
        Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun Panel(content: @Composable ColumnScope.() -> Unit) {
    Surface(Modifier.widthIn(max = 600.dp).fillMaxWidth(), shape = RoundedCornerShape(22.dp)) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
    }
}

@Composable
private fun Progress(label: String, percent: Int) {
    Text("$label   $percent%", fontWeight = FontWeight.SemiBold)
    LinearProgressIndicator(progress = { percent / 100f }, modifier = Modifier.fillMaxWidth())
}

@Composable
private fun Tools(model: UsbDiagnostics, target: DeviceInfo?, mode: M10Mode?, copy: () -> Unit) {
    val file = model.firmware
    val extra = rememberLauncherForActivityResult(OpenDocument()) { it?.let { uri -> model.analyze(uri, false) } }
    Panel {
        Text("诊断日志", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        Row {
            Button(onClick = copy) { Text("复制全部日志") }
            TextButton(onClick = { model.refresh(true) }, enabled = !model.busy && model.supported) { Text("重新扫描") }
        }
        Surface(shape = RoundedCornerShape(14.dp), color = Navy, contentColor = Color(0xFFC9F5EB)) {
            SelectionContainer {
                Text(model.log, Modifier.fillMaxWidth().heightIn(max = 260.dp).verticalScroll(rememberScrollState()).padding(12.dp),
                    style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
            }
        }
    }
    if (model.devices.isNotEmpty()) Panel {
        Text("USB 设备", fontWeight = FontWeight.Bold)
        for (item in model.devices) {
            Text(item.profile.label)
            Text(item.details, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
            OutlinedButton(onClick = { model.request(item.device) }, enabled = !model.busy) {
                Text(if (item.granted) "重新检查设备" else "授权并读取")
            }
        }
        if (target != null && file != null && (mode == M10Mode.VERIFIED || mode == M10Mode.BLOCKED)) {
            OutlinedButton(onClick = { model.diagnoseRoot(target.device.deviceId) }, enabled = !model.busy) {
                Text("只读比对 rootfs 首块")
            }
        }
    }
    Panel {
        Text("离线分析", fontWeight = FontWeight.Bold)
        if (file != null) {
            Text(file.name, style = MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick = { model.analyze(file.uri, false) }, enabled = !model.busy) { Text("完整解压与模拟") }
            TextButton(onClick = model::forgetFirmware, enabled = !model.busy) { Text("忘记已选固件") }
        }
        TextButton(onClick = { extra.launch(arrayOf("*/*")) }, enabled = !model.busy) { Text("单独分析其他 IMG / 7Z") }
        if (model.firmwareReport.isNotBlank()) {
            SelectionContainer { Text(model.firmwareReport, style = MaterialTheme.typography.bodySmall) }
        }
    }
}
