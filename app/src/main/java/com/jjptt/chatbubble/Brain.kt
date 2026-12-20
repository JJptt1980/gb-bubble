package com.jjptt.chatbubble

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** 跟 Mac 小服務（mac/bubble_server.py，埠 8823）講話。閒聊由 Mac 轉免費 AI，專案的事由 Mac 轉總機。 */
object Brain {
    const val PORT = 8823
    // local.properties 的 mac.hosts（逗號分開，依序試）；沒設就在 App 設定頁填。10.0.2.2 是模擬器看到的 Mac
    private val AUTO = (BuildConfig.MAC_HOSTS.split(",") + "10.0.2.2").filter { it.isNotBlank() }

    data class Reply(val text: String, val forwarded: Boolean)
    data class Note(val ts: Long, val text: String)

    private fun prefs(c: Context) = c.getSharedPreferences("brain", Context.MODE_PRIVATE)
    fun override(c: Context) = prefs(c).getString("override", "") ?: ""
    fun setOverride(c: Context, v: String) = prefs(c).edit().putString("override", v.trim()).apply()
    fun lastOkAt(c: Context) = prefs(c).getLong("ok_at", 0L)
    fun hosts(c: Context) =
        (listOf(override(c), prefs(c).getString("last", "") ?: "") + AUTO).filter { it.isNotBlank() }.distinct()

    private fun call(c: Context, path: String, body: String?, timeoutMs: Int): String {
        var err: Exception? = null
        for (h in hosts(c)) {
            try {
                val conn = URL("http://$h:$PORT$path").openConnection() as HttpURLConnection
                conn.connectTimeout = 2500; conn.readTimeout = timeoutMs
                if (body != null) {
                    conn.requestMethod = "POST"; conn.doOutput = true
                    conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    conn.outputStream.use { it.write(body.toByteArray()) }
                }
                val text = conn.inputStream.bufferedReader().use { it.readText() }
                prefs(c).edit().putString("last", h).putLong("ok_at", System.currentTimeMillis()).apply()
                return text
            } catch (e: Exception) { err = e }
        }
        throw err ?: IllegalStateException("沒有可用的 Mac 位址")
    }

    fun chat(c: Context, text: String): Reply {
        val j = JSONObject(call(c, "/chat", JSONObject().put("text", text).toString(), 60_000))
        return Reply(j.optString("reply", "（沒有回覆）"), j.optBoolean("forwarded", false))
    }

    /** 台灣腔即時語音：24kHz 單聲道 pcm，邊收邊交給 sink（回 false 就停）。失敗丟例外。 */
    fun say(c: Context, text: String, voice: String, sink: (ByteArray, Int) -> Boolean) {
        val conn = URL("http://${hosts(c).first()}:$PORT/say?voice=$voice&text=" + java.net.URLEncoder.encode(text, "UTF-8")).openConnection() as HttpURLConnection
        conn.connectTimeout = 1500; conn.readTimeout = 25000   // 等久一點，免得改用俏皮，聽起來像換人
        try {
            conn.inputStream.use { i ->
                val b = ByteArray(4800)
                while (true) {
                    var n = 0
                    while (n < b.size) { val r = i.read(b, n, b.size - n); if (r < 0) break; n += r }
                    if (n < 2 || !sink(b, n and 1.inv())) return
                }
            }
        } finally { conn.disconnect() }
    }

    /** 台灣女聲 mp3（Mac 轉微軟免費語音）；失敗就丟例外，由呼叫端改用手機內建語音。 */
    fun voice(c: Context, text: String, out: java.io.File, voice: String = "") {
        val h = hosts(c).first()
        val conn = URL("http://$h:$PORT/tts?voice=$voice&text=" + java.net.URLEncoder.encode(text, "UTF-8")).openConnection() as HttpURLConnection
        conn.connectTimeout = 1500; conn.readTimeout = 6000
        conn.inputStream.use { i -> out.outputStream().use { i.copyTo(it) } }
        if (out.length() < 500) throw IllegalStateException("語音是空的")
    }

    /** 總機回的話（mac/bubble-reply 寫進收件匣）。 */
    fun inbox(c: Context, since: Long): List<Note> {
        val a = JSONArray(call(c, "/inbox?since=$since", null, 8_000))
        return (0 until a.length()).map { a.getJSONObject(it).let { o -> Note(o.getLong("ts"), o.getString("text")) } }
    }

    fun ping(c: Context): Boolean = runCatching { call(c, "/ping", null, 4_000).contains("ok") }.getOrDefault(false)
}
