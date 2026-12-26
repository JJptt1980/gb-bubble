package com.jjptt.chatbubble

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

/**
 * GB子 的耳朵：一直開著麥克風，用音量判斷「有人在講話」，把一句話（0.5～6 秒）錄下來，
 * 送到 Mac 的語音辨識服務（voice-server，埠 8791，Breeze-ASR-25）轉成文字。
 * 模式：WAKE＝只等喚醒詞；LISTEN＝下一句話直接交給 onSentence；MUTE＝不聽；
 * BARGE＝GB子 在講話，但有人插嘴就叫她停（onBarge）、直接接著聽。對話期間用會消回音的麥克風，才不會聽到她自己。
 */
class Ears(private val ctx: Context, private val onWake: () -> Unit, private val onSentence: (String) -> Unit,
           private val onLevel: (Float) -> Unit = {}, private val onListenTimeout: () -> Unit = {}, private val onBarge: () -> Unit = {},
           private val onDeaf: () -> Unit = {}) {
    enum class Mode { WAKE, LISTEN, MUTE, BARGE }
    private val modes = Generation()   // 辨識要好幾秒，回來時模式換過就丟掉結果
    @Volatile var mode = Mode.WAKE
        set(v) { if (v != field) modes.next(); field = v; if (v == Mode.LISTEN) listenSince = System.currentTimeMillis() else pending = "" }
    @Volatile private var pending = ""       // 還沒講完的前半句，等後半句接上
    @Volatile private var pendingAt = 0L
    @Volatile private var listenSince = 0L
    @Volatile private var talking = false
    /** 還會聽多久（1＝剛開始，0＝時間到）；正在講話時不倒數。 */
    fun listenLeft(): Float = if (talking) 1f else if (pending.isNotEmpty()) (1f - (System.currentTimeMillis() - pendingAt) / MORE_MS.toFloat()).coerceIn(0f, 1f) else (1f - (System.currentTimeMillis() - listenSince) / LISTEN_MS.toFloat()).coerceIn(0f, 1f)
    @Volatile private var thread: Thread? = null   // 目前這一條；換掉或清空＝舊的該收工了

    companion object {
        const val RATE = 16000
        const val ASR_PORT = 8791
        const val LISTEN_MS = 12000L      // 等你開口多久
        const val BARGE_RATIO = 2.5       // 插嘴要比她殘留的聲音大幾倍
        const val BARGE_MIN = 600.0       // 插嘴最小音量
        const val MORE_MS = 2500L         // 話講一半時，多等多久
        // 句尾是這些字＝還沒講完
        private val UNFINISHED = Regex("(然後|可是|但是|因為|所以|就是|還有|而且|如果|或者|或是|不過|那個|這個|的話|比如說?|例如|譬如說?|我想要?|我要|覺得|幫我|跟|和|把|讓|呃|嗯|[，、,])\\s*$")
        fun unfinished(t: String) = UNFINISHED.containsMatchIn(t)
        // 喚醒詞「出來吧」（後面接「迴音 ACT2」也可以）。照真實紀錄放寬：迴音→回應／火影／火音，ACT2→X2／F2，出來→Try。
        // 開頭喊「出來吧」或講出她的名字都算；句子太長就不算（免得聊天時誤叫）。
        private val CALL = Regex("^[^\\p{L}\\p{N}]*(出[來来去]|try|去[來来]|初[來来])\\s*[吧把罷爸]", RegexOption.IGNORE_CASE)
        private val NAME = Regex("([迴回][音應应聲声]|火[影音焰應]|echo)[^\\p{L}\\p{N}]*(act|app|add|[xf]\\s*2|艾|阿克|二|2)", RegexOption.IGNORE_CASE)
        private val ONLY = Regex("^[^\\p{L}\\p{N}]*出[來来][^\\p{L}\\p{N}]*$")   // 尾音「吧」太輕沒聽到，整句只剩「出來」也算
        fun isWake(t: String) = ONLY.matches(t) || (t.length <= 20 && CALL.containsMatchIn(t.trim())) || (t.length <= 24 && NAME.containsMatchIn(t))
    }

    fun start() {
        if (thread?.isAlive == true) return
        val t = Thread({ loop() }, "ears")
        thread = t
        t.start()
    }

    fun stop() { val t = thread; thread = null; t?.interrupt() }

    private fun close(r: AudioRecord?) { if (r != null) { runCatching { r.stop() }; r.release() } }

    /** 等你開口等太久：回去待命。 */
    private fun expireListen() {
        if (mode == Mode.LISTEN && !talking && pending.isEmpty() && System.currentTimeMillis() - listenSince > LISTEN_MS) {
            mode = Mode.WAKE; onListenTimeout()
        }
    }

    @SuppressLint("MissingPermission")
    private fun loop() {
        val me = Thread.currentThread()
        var chatMic = false
        var rec: AudioRecord? = null
        var fails = 0                              // 麥克風連續失敗幾次
        var echo = 0.0; var since = 0L; var barging = false   // 她講話時，麥克風裡剩多少她自己的聲音
        val frame = ShortArray(RATE / 50)          // 20ms 一格
        var noise = 300.0                          // 環境噪音（慢慢學）
        val speech = ByteArrayOutputStream()
        val pre = ArrayDeque<ShortArray>()         // 講話前 300ms 也要留，免得切掉第一個字
        talking = false; var silentFrames = 0; var voicedFrames = 0
        try {
            while (thread === me) {
                val want = mode != Mode.WAKE   // 對話中換成會消回音的麥克風，回去待命再換回來
                if (rec != null && want != chatMic) { close(rec); rec = null }
                if (rec == null) { chatMic = want; rec = open(want) ?: if (want) open(false) else null }
                val n = rec?.read(frame, 0, frame.size) ?: -1
                if (n == 0) { Thread.sleep(10); continue }
                if (n < 0) {   // 開不起來或壞掉：放掉、等一下重開，不空轉
                    close(rec); rec = null
                    speech.reset(); pre.clear(); talking = false; voicedFrames = 0
                    expireListen()
                    Thread.sleep(backoffMs(++fails))
                    continue
                }
                fails = 0
            if (mode == Mode.MUTE) { talking = false; speech.reset(); pre.clear(); barging = false; continue }
                if (mode == Mode.BARGE) {
                    if (!barging) { barging = true; talking = false; speech.reset(); pre.clear(); voicedFrames = 0; echo = 0.0; since = 0L }
                    val r = rms(frame, n)
                    pre.addLast(frame.copyOf(n)); if (pre.size > 30) pre.removeFirst()
                    val at = playingSince
                    if (at != 0L && since == 0L) since = at
                    // 她剛開口的 0.5 秒先記住殘留的音量；之後要明顯比那個大聲才算插嘴
                    val learning = since != 0L && System.currentTimeMillis() - since < 500
                    val hit = !learning && r > maxOf(echo * BARGE_RATIO, BARGE_MIN)
                    if (learning) echo = maxOf(echo, r) else if (!hit) echo = echo * 0.99 + r * 0.01
                    voicedFrames = if (hit) voicedFrames + 2 else maxOf(0, voicedFrames - 1)   // 兩邊同時講話時，消回音會把人聲削得斷斷續續
                    if (voicedFrames >= 20) {
                        barging = false; voicedFrames = 0; silentFrames = 0
                        mode = Mode.LISTEN; talking = true
                        pre.forEach { speech.write(pcm(it)) }; pre.clear()
                        android.util.Log.w("ears", "barge HIT")
                        onBarge()
                    }
                    continue
                }
                barging = false
                if (mode == Mode.LISTEN && !talking && pending.isNotEmpty() && System.currentTimeMillis() - pendingAt > MORE_MS) {
                    val t = pending; mode = Mode.MUTE; onSentence(t); continue   // 等不到後半句，就照目前的回答
                }
                expireListen()
                val rms = rms(frame, n)
                onLevel((rms / 3000.0).coerceIn(0.0, 1.0).toFloat())
                // 已經在講話時門檻放低，講到後面變小聲才不會被當成講完
                val loud = isLoud(rms, noise, talking)
                val chat = mode == Mode.LISTEN
                if (!talking) {
                    if (!loud) noise = noise * 0.98 + rms * 0.02
                    pre.addLast(frame.copyOf(n)); if (pre.size > 15) pre.removeFirst()
                    if (loud) { voicedFrames++; if (voicedFrames >= 3) { talking = true; silentFrames = 0; pre.forEach { speech.write(pcm(it)) }; pre.clear() } }
                    else voicedFrames = 0
                } else {
                    speech.write(pcm(frame.copyOf(n)))
                    silentFrames = if (loud) 0 else silentFrames + 1
                    val ms = speech.size() / 32
                    // 對話：停 1 秒才算講完，最長 30 秒；等喚醒詞：停 0.56 秒、最長 6 秒
                    if (silentFrames >= (if (chat) 50 else 28) || ms >= (if (chat) 30_000 else 6000)) {
                        val said = ms - silentFrames * 20
                        val bytes = speech.toByteArray(); speech.reset(); talking = false; voicedFrames = 0
                        if (said >= 400) handle(bytes)
                    }
                }
            }
        } catch (_: InterruptedException) {
        } finally {
            close(rec)
        }
    }

    /** 她的聲音從什麼時候開始播（0＝還沒出聲）。 */
    @Volatile var playingSince = 0L

    private fun rms(f: ShortArray, n: Int): Double {
        var sum = 0.0
        for (i in 0 until n) sum += f[i].toDouble() * f[i]
        return sqrt(sum / n)
    }

    @SuppressLint("MissingPermission")
    private fun open(chat: Boolean): AudioRecord? {
        val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val r = runCatching {
            AudioRecord(if (chat) MediaRecorder.AudioSource.VOICE_COMMUNICATION else MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, RATE * 8))   // 留 4 秒緩衝：送去辨識的時候照樣在收音
        }.getOrNull() ?: return null
        if (r.state != AudioRecord.STATE_INITIALIZED) { r.release(); return null }
        if (chat && android.media.audiofx.AcousticEchoCanceler.isAvailable())
            runCatching { android.media.audiofx.AcousticEchoCanceler.create(r.audioSessionId)?.enabled = true }
        runCatching { r.startRecording() }
        if (r.recordingState != AudioRecord.RECORDSTATE_RECORDING) { r.release(); return null }
        return r
    }

    private fun handle(pcm: ByteArray) {
        val m = mode
        if (m == Mode.MUTE || m == Mode.BARGE) return
        val mark = modes.mark()
        val heard = runCatching { asr(pcm, m == Mode.WAKE) }
        // 辨識的時候被關掉、取消或換了一輪對話：這句不算
        if (thread !== Thread.currentThread() || !modes.isCurrent(mark)) return
        if (heard.isFailure && m == Mode.LISTEN) onDeaf()
        val text = heard.getOrNull()?.trim().orEmpty()
        if (text.isEmpty()) return
        when (m) {
            Mode.WAKE -> if (isWake(text)) onWake()
            Mode.LISTEN -> {
                val all = pending + text
                if (unfinished(all) && all.length < 300) { pending = all; pendingAt = System.currentTimeMillis() }
                else { mode = Mode.MUTE; onSentence(all) }
            }
            Mode.MUTE, Mode.BARGE -> {}
        }
    }

    private fun pcm(s: ShortArray): ByteArray =
        ByteBuffer.allocate(s.size * 2).order(ByteOrder.LITTLE_ENDIAN).apply { asShortBuffer().put(s) }.array()

    private fun wav(pcm: ByteArray): ByteArray {
        val b = ByteBuffer.allocate(44 + pcm.size).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(36 + pcm.size).put("WAVE".toByteArray())
        b.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(RATE).putInt(RATE * 2).putShort(2).putShort(16)
        b.put("data".toByteArray()).putInt(pcm.size).put(pcm)
        return b.array()
    }

    /** 送 Mac 語音辨識（跟輸入法同一個服務），回傳台灣繁體文字。 */
    private fun asr(pcm: ByteArray, wake: Boolean): String {
        val raw = Brain.exchange(Brain.hosts(ctx), ASR_PORT, "/asr", wav(pcm), if (wake) "audio/wav; wake=1" else "audio/wav", 20_000)
        return runCatching { org.json.JSONObject(raw).optString("text", raw) }.getOrDefault(raw)
    }
}
