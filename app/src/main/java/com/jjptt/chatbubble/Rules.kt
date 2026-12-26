package com.jjptt.chatbubble

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job

/** 不碰 Android 的小規則，集中放這裡，才能在電腦上測。 */

/** 泡泡座標夾回螢幕內；over＝四周透明留白可以超出去多少。螢幕比泡泡小時貼著左／上緣。 */
fun clampPos(v: Int, screen: Int, size: Int, over: Int) = v.coerceIn(-over, maxOf(-over, screen - size + over))

/** 「http://電腦:8823/」這種貼法只留主機名（埠號是固定的）。 */
fun cleanHost(s: String): String {
    val h = s.trim().substringAfter("://").substringBefore('/').trim()
    return if (h.count { it == ':' } == 1) h.substringBefore(':') else h
}

/** 那個位址上不是我們的服務（404），可以放心換下一個。 */
class NotOurServer : java.io.IOException("這個位址不是 GB子 的服務")

/** 依序試位址。idempotent＝false 時，只有「連不上」才換下一個：
 *  已經送出去的話再送一次，Mac 會收到兩次、回兩次。 */
fun <C, T> tryHosts(hosts: List<String>, idempotent: Boolean, connect: (String) -> C, use: (String, C) -> T): T {
    var err: Exception? = null
    for (h in hosts) {
        val c = try { connect(h) } catch (e: Exception) { err = e; continue }
        try {
            return use(h, c)
        } catch (e: NotOurServer) {
            err = e
        } catch (e: Exception) {
            if (!idempotent) throw e
            err = e
        }
    }
    throw err ?: IllegalStateException("沒有可用的 Mac 位址")
}

/** 麥克風壞掉時隔多久重開：0.5、1、2、4 秒，之後固定 5 秒。 */
fun backoffMs(fails: Int) = if (fails >= 5) 5000L else 500L shl maxOf(0, fails - 1)

/** 世代序號：開工前 mark()，做完用 isCurrent() 確認中間沒被取消或換代。 */
class Generation {
    private val n = AtomicInteger()
    fun next() = n.incrementAndGet()
    fun mark() = n.get()
    fun isCurrent(mark: Int) = mark == n.get()
}

/** 排隊念的句子：後面這個被取消時，前面排著或正在念的也一起取消。 */
fun Job.cancelAlso(before: Job?) {
    if (before != null) invokeOnCompletion { if (it is CancellationException) before.cancel() }
}

/** 這一格（20ms）算不算有人在講話。主要跟背景音比，最低門檻只擋麥克風自己的底噪。
 *  有的手機收音很小：一般講話的音量才 260 上下（背景 13），原本寫死 500 會整句被當成雜音，喊不出來。 */
fun isLoud(rms: Double, noise: Double, talking: Boolean) =
    if (talking) rms > maxOf(noise * 1.7, 50.0) else rms > maxOf(noise * 2.5, 80.0)

/** 手指拖到「✕」附近了嗎（x、y 手指，cx、cy ✕ 的中心，r 容許距離）。 */
fun overTrash(x: Float, y: Float, cx: Float, cy: Float, r: Float) = (x - cx) * (x - cx) + (y - cy) * (y - cy) <= r * r
