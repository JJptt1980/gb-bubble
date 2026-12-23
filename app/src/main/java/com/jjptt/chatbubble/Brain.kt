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
        (listOf(cleanHost(override(c)), prefs(c).getString("last", "") ?: "") + AUTO).filter { it.isNotBlank() }.distinct()

    /** 先連上才算數；連上之後要不要換下一個位址，看 tryHosts 的規則。 */
    private fun connect(url: String, connectMs: Int, readMs: Int, post: Int = -1, type: String = ""): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = connectMs; conn.readTimeout = readMs
        if (post >= 0) {
            conn.requestMethod = "POST"; conn.doOutput = true
            conn.setFixedLengthStreamingMode(post)   // 系統不會自己偷偷重送
            conn.setRequestProperty("Content-Type", type)
        }
        conn.connect()
        return conn
    }

    /** 送出（有 body 才 POST）並取回文字。 */
    fun exchange(hosts: List<String>, port: Int, path: String, body: ByteArray?, type: String, readMs: Int, onOk: (String) -> Unit = {}): String =
        tryHosts(hosts, body == null, { h -> connect("http://$h:$port$path", 2500, readMs, body?.size ?: -1, type) }) { h, conn ->
            try {
                if (body != null) conn.outputStream.use { it.write(body) }
                if (conn.responseCode == 404) throw NotOurServer()
                conn.inputStream.bufferedReader().use { it.readText() }.also { onOk(h) }
            } finally { conn.disconnect() }
        }

    private fun call(c: Context, path: String, body: String?, timeoutMs: Int) =
        exchange(hosts(c), PORT, path, body?.toByteArray(), "application/json; charset=utf-8", timeoutMs) { h ->
            prefs(c).edit().putString("last", h).putLong("ok_at", System.currentTimeMillis()).apply()
        }

    fun chat(c: Context, text: String): Reply {
        // Mac 那邊換備援 AI 最久要八十幾秒；等滿也不重送
        val j = JSONObject(call(c, "/chat", JSONObject().put("text", text).toString(), 90_000))
        return Reply(j.optString("reply", "（沒有回覆）"), j.optBoolean("forwarded", false))
    }

    /** 台灣腔即時語音：24kHz 單聲道 pcm，邊收邊交給 sink（回 false 就停）。失敗丟例外。 */
    fun say(c: Context, text: String, voice: String, sink: (ByteArray, Int) -> Boolean) {
        val path = "/say?voice=$voice&text=" + java.net.URLEncoder.encode(text, "UTF-8")
        // 讀取等久一點，免得改用俏皮，聽起來像換人
        tryHosts(hosts(c), false, { h -> connect("http://$h:$PORT$path", 1500, 25_000) }) { _, conn ->
            try {
                if (conn.responseCode == 404) throw NotOurServer()
                conn.inputStream.use { i ->
                    val b = ByteArray(4800)
                    while (true) {
                        var n = 0
                        while (n < b.size) { val r = i.read(b, n, b.size - n); if (r < 0) break; n += r }
                        if (n < 2 || !sink(b, n and 1.inv())) break
                    }
                }
            } finally { conn.disconnect() }
        }
    }

    /** 台灣女聲 mp3（Mac 轉微軟免費語音）；失敗就丟例外，由呼叫端改用手機內建語音。 */
    fun voice(c: Context, text: String, out: java.io.File, voice: String = "") {
        val path = "/tts?voice=$voice&text=" + java.net.URLEncoder.encode(text, "UTF-8")
        tryHosts(hosts(c), false, { h -> connect("http://$h:$PORT$path", 1500, 6000) }) { _, conn ->
            try {
                if (conn.responseCode == 404) throw NotOurServer()
                conn.inputStream.use { i -> out.outputStream().use { i.copyTo(it) } }
            } finally { conn.disconnect() }
        }
        if (out.length() < 500) throw IllegalStateException("語音是空的")
    }

    /** 總機回的話（mac/bubble-reply 寫進收件匣）。 */
    fun inbox(c: Context, since: Long): List<Note> {
        val a = JSONArray(call(c, "/inbox?since=$since", null, 8_000))
        return (0 until a.length()).map { a.getJSONObject(it).let { o -> Note(o.getLong("ts"), o.getString("text")) } }
    }

    fun ping(c: Context): Boolean = runCatching { call(c, "/ping", null, 4_000).contains("ok") }.getOrDefault(false)
}
