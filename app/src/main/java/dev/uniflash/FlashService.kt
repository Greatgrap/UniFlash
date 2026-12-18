package dev.uniflash

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.hardware.usb.UsbManager
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import java.io.File
import java.io.RandomAccessFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class FlashStatus(
    val active: Boolean = false, val phase: String = "", val percent: Int = 0, val history: String = "",
    val stats: WriteStats? = null
)

class FlashService : Service() {
    companion object {
        internal val status = MutableStateFlow(FlashStatus())
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (status.value.active) return START_NOT_STICKY
        val id = intent?.getIntExtra("device", -1) ?: -1
        val parity = intent?.getBooleanExtra("parity", false) == true
        val uri = intent?.data
        val title = "M10 #$id · 安装 V0.5.0"
        val manager = getSystemService(NotificationManager::class.java)
        val channel = "usb-install"
        manager.createNotificationChannel(NotificationChannel(channel, "USB 烧录", NotificationManager.IMPORTANCE_LOW))
        val notification = Notification.Builder(this, channel)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle(title).setOngoing(true).setOnlyAlertOnce(true)
            .setContentIntent(PendingIntent.getActivity(this, 0,
                Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE))
        try {
            startForeground(1, notification.setContentText("检查设备和固件").build())
        } catch (e: Exception) {
            status.value = FlashStatus(phase = "无法启动前台任务：${e.message}")
            stopSelf()
            return START_NOT_STICKY
        }
        status.value = FlashStatus(true, title)
        scope.launch {
            val wake = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "UniFlash:install")
            var writing = false
            val message = try {
                wake.acquire(2 * 60 * 60 * 1000L)
                withContext(Dispatchers.IO) {
                    fun update(label: String, percent: Int) {
                        ensureActive()
                        val old = status.value
                        if (old.phase == label && old.percent == percent) return
                        val history = if (label == old.phase) old.history else "${old.phase} ${old.percent}%\n${old.history}"
                        status.value = old.copy(phase = label, percent = percent, history = history)
                        if ((label != old.phase || percent % 10 == 0) &&
                            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) ==
                            android.content.pm.PackageManager.PERMISSION_GRANTED) {
                            runCatching { manager.notify(1, notification.setContentText(label).setProgress(100, percent, false).build()) }
                        }
                    }
                    val usb = getSystemService(UsbManager::class.java)
                    val target = usb.deviceList.values.singleOrNull { it.matchesM10Profile() }
                    check(target != null && target.deviceId == id && usb.hasPermission(target)) {
                        "请只连接一块已授权的 M10 Loader"
                    }
                    check(uri?.scheme == "content") { "请选择本地官方 7Z" }
                    check(cacheDir.usableSpace >= 9_000_000_000L) { "手机需要至少 9 GB 可用空间" }
                    val connection = checkNotNull(usb.openDevice(target)) { "设备已断开" }
                    try {
                        connection.withFlashDisk(target) { disk ->
                            update("核对芯片、容量、主 GPT 与引导标识", 0)
                            val sectors = disk.preflight(forInstall = true, parity = parity)
                            update("核对芯片、容量、主 GPT 与引导标识", 100)
                            val temp = File.createTempFile("m10-", ".img", cacheDir)
                            val verification = try {
                                RandomAccessFile(temp, "rw").use { file ->
                                    // Unlink immediately: even process death releases the staging space.
                                    check(temp.delete()) { "暂存文件初始化失败" }
                                    val fd = checkNotNull(contentResolver.openFileDescriptor(checkNotNull(uri), "r"))
                                    ParcelFileDescriptor.AutoCloseInputStream(fd).use {
                                        Firmware.stageV5(it.channel, file, ::update)
                                    }
                                    check(disk.preflight(forInstall = true, parity = parity) == sectors) { "目标设备已变化" }
                                    writing = true
                                    if (parity) {
                                        val prefix = ByteArray(FIRST_BLOCK_SIZE)
                                        file.seek(174838196L)
                                        file.readFully(prefix)
                                        update("复核设备端校验能力", 0)
                                        disk.proveParity(prefix) { line ->
                                            if (line.startsWith("CSW ")) update(line, 100)
                                        }
                                        update("首块正反校验通过", 100)
                                    }
                                    installV5(file, disk, sectors, if (parity) disk::writeVerified else null,
                                        onStats = { stats ->
                                            ensureActive()
                                            status.value = status.value.copy(stats = stats)
                                        }, progress = ::update)
                                }
                            } finally {
                                temp.delete()
                            }
                            val summary = "USB 回读 ${verification.readBytes} B，设备端校验 ${verification.parityBytes} B"
                            update(summary, 100)
                            try {
                                disk.reset()
                                "$summary。已发送重启命令。保持供电，等待首次安装。"
                            } catch (e: Exception) {
                                "$summary。重启应答未确认：${e.message}。请观察板上启动状态。"
                            }
                        }
                    } finally {
                        connection.close()
                    }
                }
            } catch (e: Exception) {
                (if (writing) "烧录已停止，系统可能不完整" else "准备失败，未写入设备") + "：${e.message ?: e}"
            } finally {
                if (wake.isHeld) wake.release()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            val old = status.value
            status.value = FlashStatus(phase = message, history = "${old.phase} ${old.percent}%\n${old.history}")
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
