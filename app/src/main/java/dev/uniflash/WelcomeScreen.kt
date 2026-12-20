package dev.uniflash

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

@Composable
internal fun WelcomeScreen(onFinish: () -> Unit) {
    val type = MaterialTheme.typography
    val colors = MaterialTheme.colorScheme
    Scaffold { insets ->
        Column(
            Modifier.fillMaxSize().padding(insets).verticalScroll(rememberScrollState())
                .padding(horizontal = 22.dp, vertical = 18.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Column(Modifier.widthIn(max = 540.dp).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(18.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Image(painterResource(R.drawable.ic_uniflash), null, Modifier.size(36.dp))
                    Spacer(Modifier.width(10.dp))
                    Text("UniFlash", style = type.titleLarge, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.weight(1f))
                    Text("使用指南", style = type.labelLarge, color = colors.primary)
                }
                Surface(color = Color(0xFF102C36), shape = RoundedCornerShape(26.dp)) {
                    Column(Modifier.fillMaxWidth().padding(20.dp)) {
                        Image(painterResource(R.drawable.guide_otg), "手机用 OTG 数据线连接 M10",
                            Modifier.fillMaxWidth().height(114.dp))
                        Spacer(Modifier.height(12.dp))
                        Text("用手机给行空板装系统", style = type.headlineSmall,
                            color = Color.White, fontWeight = FontWeight.Bold)
                        Text("适用于行空板 M10  ·  无需电脑或 Root", color = Color(0xFFBCE5DD),
                            style = type.bodyMedium)
                    }
                }
                GuideItem("1", "选择固件，保留原包", "下载官方 V0.5.0 的 .7z 文件，直接选择，无需解压。下载后手机还需留出 9 GB 空间。")
                GuideItem("2", "按住板上的 Home 键再插线", "拔出 TF 卡并断电。开启手机 OTG，按住行空板 Home 键接入数据线，白屏后松开。")
                GuideItem("3", "两次 USB 授权都选「允许」", "首次授权后点「加载引导程序」。设备会短暂断开再连接，请再次允许访问，助手将自动检查。")
                Surface(color = colors.surfaceVariant, shape = RoundedCornerShape(16.dp)) {
                    Text("请先备份板上文件。首块测试会改写存储，安装会清除原系统。开始前请充足电，过程中不要拔线。",
                        Modifier.padding(16.dp), style = type.bodyMedium, color = colors.onSurfaceVariant)
                }
                Button(onClick = onFinish, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
                    Text("进入烧录助手", style = type.titleMedium)
                }
            }
        }
    }
}

@Composable
private fun GuideItem(number: String, title: String, detail: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Surface(shape = RoundedCornerShape(11.dp), color = MaterialTheme.colorScheme.primaryContainer) {
            Box(Modifier.size(34.dp), contentAlignment = Alignment.Center) {
                Text(number, fontWeight = FontWeight.Bold)
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Text(detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
