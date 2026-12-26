package com.jjptt.chatbubble

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

val JJSans = FontFamily(Font(R.font.jj_sans_regular, FontWeight.Normal), Font(R.font.jj_sans_bold, FontWeight.Bold))
private val Accent = Color(0xFF5B7CFA)

/** 設定頁：三個權限（懸浮窗、麥克風、通知）顯示開了沒＋按鈕帶去設定；開／關泡泡；念出回覆；Mac 位址。 */
class MainActivity : ComponentActivity() {
    private var tick by mutableIntStateOf(0)
    private var sample: android.media.MediaPlayer? = null
    override fun onDestroy() { sample?.release(); sample = null; super.onDestroy() }
    private val askMic = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok -> answered(Manifest.permission.RECORD_AUDIO, ok) }
    private val askNotif = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok -> answered(Manifest.permission.POST_NOTIFICATIONS, ok) }

    /** 被拒絕而且系統不會再跳視窗（不再詢問）：帶去系統的 App 設定頁。 */
    private fun answered(p: String, ok: Boolean) {
        tick++
        if (!ok && !shouldShowRequestPermissionRationale(p))
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
    }

    /** 泡泡開著時叫服務重看一次（換造型、剛開麥克風）；沒開就不要把它叫出來。 */
    private fun refreshBubble() {
        if (BubbleService.running && Settings.canDrawOverlays(this)) startForegroundService(Intent(this, BubbleService::class.java))
    }

    // 從系統設定開完麥克風回來，或系統背景重開後只剩泡泡：畫面在前面時把耳朵接回去
    override fun onResume() { super.onResume(); tick++; refreshBubble() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val typo = Typography().let { t ->
                Typography(
                    bodyLarge = t.bodyLarge.copy(fontFamily = JJSans), bodyMedium = t.bodyMedium.copy(fontFamily = JJSans),
                    titleLarge = t.titleLarge.copy(fontFamily = JJSans), titleMedium = t.titleMedium.copy(fontFamily = JJSans),
                    labelLarge = t.labelLarge.copy(fontFamily = JJSans)
                )
            }
            MaterialTheme(colorScheme = darkColorScheme(primary = Accent), typography = typo) {
                Surface(Modifier.fillMaxSize(), color = Color(0xFF14161D)) { Screen() }
            }
        }
    }

    private fun has(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    @Composable
    private fun Screen() {
        @Suppress("UNUSED_EXPRESSION") tick
        val overlay = Settings.canDrawOverlays(this)
        val mic = has(Manifest.permission.RECORD_AUDIO)
        val notif = has(Manifest.permission.POST_NOTIFICATIONS)
        val settings = getSharedPreferences("settings", MODE_PRIVATE)
        var shown by remember(tick) { mutableStateOf(BubbleService.running) }
        var speak by remember { mutableStateOf(settings.getBoolean("speak", true)) }
        var look by remember { mutableStateOf(Look.get(this)) }
        var voice by remember { mutableStateOf(Voice.get(this, look)) }
        var size by remember { mutableIntStateOf(BubbleSize.get(this)) }
        var host by remember { mutableStateOf(Brain.override(this)) }
        var conn by remember { mutableStateOf("") }
        val scope = rememberCoroutineScope()

        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).systemBarsPadding().padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text("聊天泡泡", fontSize = 28.sp, fontWeight = FontWeight.Bold, color = Color.White)
            Text("喊「出來吧」，或點她一下。要關掉，把她拖到畫面下面的 ✕。", color = Color(0xB3FFFFFF), fontSize = 15.sp)

            Button(
                onClick = {
                    if (shown) {
                        startService(Intent(this@MainActivity, BubbleService::class.java).setAction(BubbleService.ACTION_STOP)); shown = false
                    } else {
                        startForegroundService(Intent(this@MainActivity, BubbleService::class.java)); shown = true
                        moveTaskToBack(true)
                    }
                },
                enabled = overlay || shown,
                modifier = Modifier.fillMaxWidth().height(56.dp), shape = RoundedCornerShape(28.dp)
            ) { Text(if (shown) "關閉泡泡" else if (overlay) "顯示泡泡" else "先開「懸浮窗」才能顯示泡泡", fontSize = 17.sp, fontWeight = FontWeight.Bold) }

            Card("權限") {
                PermRow("懸浮窗", "泡泡要浮在其他 App 上面", overlay) {
                    startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                }
                PermRow("麥克風", "按 🎤 用講的", mic) {
                    askMic.launch(Manifest.permission.RECORD_AUDIO)
                }
                PermRow("通知", "常駐通知，泡泡才不會被系統關掉", notif) { askNotif.launch(Manifest.permission.POST_NOTIFICATIONS) }
            }

            Card("選哪一個 GB子") {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Look.entries.forEach { l ->
                        Column(
                            Modifier.weight(1f).clip(RoundedCornerShape(16.dp))
                                .background(if (l == look) Color(0xFF28402F) else Color(0x14FFFFFF))
                                .border(2.dp, if (l == look) Color(0xFF3DDC84) else Color.Transparent, RoundedCornerShape(16.dp))
                                .clickable {
                                    look = l; Look.set(this@MainActivity, l); voice = Voice.get(this@MainActivity, l)
                                    refreshBubble()
                                }.padding(10.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Image(painterResource(l.awake), l.label, Modifier.fillMaxWidth().aspectRatio(1f))
                            Text((if (l == look) "✅ " else "") + l.label, color = Color.White, fontSize = 16.sp)
                        }
                    }
                }
            }
            Card("泡泡大小　$size%") {
                Slider(
                    size.toFloat(),
                    { v -> val n = Math.round(v / 10) * 10; if (n != size) { size = n; BubbleSize.set(this@MainActivity, n) } },
                    valueRange = BubbleSize.RANGE.first.toFloat()..BubbleSize.RANGE.last.toFloat(), steps = 12
                )
                Text("泡泡開著時會馬上跟著變。100% 是原本的大小。", color = Color(0x99FFFFFF), fontSize = 13.sp)
            }
            Card("「${look.label}」的聲音") {
                @OptIn(ExperimentalLayoutApi::class)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Voice.entries.forEach { v ->
                        Text(
                            (if (v == voice) "✅ " else "") + v.label, color = Color.White, fontSize = 16.sp,
                            modifier = Modifier.clip(RoundedCornerShape(24.dp))
                                .background(if (v == voice) Color(0xFF28402F) else Color(0x14FFFFFF))
                                .border(2.dp, if (v == voice) Color(0xFF3DDC84) else Color.Transparent, RoundedCornerShape(24.dp))
                                .clickable {
                                    voice = v; Voice.set(this@MainActivity, look, v)
                                    sample?.release()
                                    sample = android.media.MediaPlayer.create(this@MainActivity, v.greet)?.apply { start() }
                                }.padding(horizontal = 18.dp, vertical = 12.dp)
                        )
                    }
                }
                Text("點一下就會試聽。連不到 Mac 時會改用別的聲音。", color = Color(0x99FFFFFF), fontSize = 13.sp)
            }

            Card("設定") {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("念出回覆", color = Color.White, fontSize = 16.sp)
                        Text("回覆用語音念出來", color = Color(0x99FFFFFF), fontSize = 13.sp)
                    }
                    Switch(speak, { speak = it; settings.edit().putBoolean("speak", it).apply() })
                }
                OutlinedTextField(
                    host, { host = it; Brain.setOverride(this@MainActivity, it) },
                    label = { Text("Mac 位址（空白＝自動）") }, singleLine = true,
                    textStyle = TextStyle(fontFamily = JJSans, color = Color.White), modifier = Modifier.fillMaxWidth()
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton({ conn = "測試中…"; scope.launch {
                        val ok = withContext(Dispatchers.IO) { Brain.ping(this@MainActivity) }
                        conn = if (ok) "✅ 連得到 Mac" else "❌ 連不到 Mac（Mac 小服務沒開或網路不通）"
                    } }) { Text("測試連線") }
                    Text(conn, color = Color(0xCCFFFFFF), fontSize = 14.sp)
                }
            }
        }
    }

    @Composable
    private fun Card(title: String, content: @Composable ColumnScope.() -> Unit) {
        Column(
            Modifier.fillMaxWidth().background(Color(0xFF1E2130), RoundedCornerShape(20.dp)).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(title, color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            content()
        }
    }

    @Composable
    private fun PermRow(name: String, why: String, ok: Boolean, go: () -> Unit) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text((if (ok) "✅ " else "⚪ ") + name, color = Color.White, fontSize = 16.sp)
                Text(why, color = Color(0x99FFFFFF), fontSize = 13.sp)
            }
            if (ok) Text("已開", color = Color(0xFF3DDC84), fontSize = 15.sp)
            else Button(go, shape = RoundedCornerShape(20.dp)) { Text("去開") }
        }
    }
}
