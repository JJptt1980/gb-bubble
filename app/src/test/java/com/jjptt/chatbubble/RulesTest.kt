package com.jjptt.chatbubble

import java.io.IOException
import java.net.SocketTimeoutException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class RulesTest {
    @Test fun 轉成橫向後夾回螢幕內() {
        assertEquals(1080 - 400 + 30, clampPos(2000, 1080, 400, 30))
        assertEquals(-30, clampPos(-500, 1080, 400, 30))
        assertEquals(200, clampPos(200, 1080, 400, 30))
    }

    @Test fun 螢幕比泡泡小也不會當掉() = assertEquals(-10, clampPos(50, 100, 400, 10))

    @Test fun 位址欄貼整串網址只留主機() {
        assertEquals("my-mac.local", cleanHost(" http://my-mac.local:8823/ping "))
        assertEquals("10.0.2.2", cleanHost("10.0.2.2"))
        assertEquals("10.0.2.2", cleanHost("10.0.2.2:8823"))
        assertEquals("fd00::1", cleanHost("fd00::1"))
        assertEquals("", cleanHost("  "))
    }

    private fun run(idempotent: Boolean, connect: (String) -> Unit, use: (String) -> String, used: MutableList<String>) =
        tryHosts(listOf("a", "b"), idempotent, { connect(it) }) { h, _ -> used += h; use(h) }

    @Test fun 連不上就換下一個位址() {
        val used = mutableListOf<String>()
        assertEquals("b", run(false, { if (it == "a") throw IOException() }, { it }, used))
        assertEquals(listOf("b"), used)
    }

    @Test fun 已經送出後逾時不重送() {
        val used = mutableListOf<String>()
        assertThrows(SocketTimeoutException::class.java) { run(false, {}, { throw SocketTimeoutException() }, used) }
        assertEquals(listOf("a"), used)
    }

    @Test fun 只讀的查詢逾時可以換() {
        val used = mutableListOf<String>()
        assertEquals("b", run(true, {}, { if (it == "a") throw SocketTimeoutException() else it }, used))
        assertEquals(listOf("a", "b"), used)
    }

    @Test fun 不是我們的服務就換() {
        val used = mutableListOf<String>()
        assertEquals("b", run(false, {}, { if (it == "a") throw NotOurServer() else it }, used))
    }

    @Test fun 全部連不上或沒有位址就報錯() {
        assertThrows(IOException::class.java) { run(false, { throw IOException() }, { it }, mutableListOf()) }
        assertThrows(IllegalStateException::class.java) { tryHosts(emptyList(), true, { it }) { _, _ -> 1 } }
    }

    @Test fun 重開麥克風的間隔越來越長但有上限() =
        assertEquals(listOf(500L, 1000L, 2000L, 4000L, 5000L, 5000L), listOf(1, 2, 3, 4, 5, 100).map(::backoffMs))

    @Test fun 換代後舊結果作廢() {
        val g = Generation()
        val mark = g.mark()
        assertTrue(g.isCurrent(mark))
        g.next()
        assertFalse(g.isCurrent(mark))
    }

    @Test fun 取消最後一句時排在前面的也停() = runBlocking {
        fun queued(before: Job?) = launch { before?.join(); awaitCancellation() }.also { it.cancelAlso(before) }
        val a = queued(null); val b = queued(a); val c = queued(b)
        c.cancel()
        c.join(); b.join(); a.join()
        assertTrue(a.isCancelled && b.isCancelled)
    }

    @Test fun 還沒開始跑就取消也一樣() = runBlocking {
        val a = launch { awaitCancellation() }
        val b = launch(start = CoroutineStart.DEFAULT) { a.join() }.also { it.cancelAlso(a) }
        b.cancel()
        a.join()
        assertTrue(a.isCancelled)
    }

    @Test fun 喚醒詞和半句話的判斷照舊() {
        assertTrue(Ears.isWake("出來吧，迴音 ACT2"))
        assertFalse(Ears.isWake("今天天氣很好我們出去走走"))
        for (t in listOf("出來吧", "出來吧！", "出來", "出來吧回應 act 2")) assertTrue(t, Ears.isWake(t))
        for (t in listOf("出來玩", "回來吧", "好啊", "Try it out.")) assertFalse(t, Ears.isWake(t))
        assertTrue(Ears.unfinished("我想要然後"))
        assertFalse(Ears.unfinished("今天天氣如何"))
    }

    @Test fun 拖到叉叉才關閉() {
        assertTrue(overTrash(540f, 2200f, 540f, 2200f, 190f))
        assertTrue(overTrash(640f, 2300f, 540f, 2200f, 190f))
        assertFalse(overTrash(540f, 1900f, 540f, 2200f, 190f))
        assertFalse(overTrash(100f, 2200f, 540f, 2200f, 190f))
    }

    @Test fun 收音小的手機也聽得到講話() {
        assertTrue(isLoud(260.0, 13.0, false))    // 12-26 實機量到的講話音量
        assertTrue(isLoud(160.0, 13.0, true))     // 句尾變小聲
        assertTrue(isLoud(90.0, 13.0, false))     // 小聲喊、離手機遠一點
        assertFalse(isLoud(45.0, 13.0, false))    // 安靜時的小聲響（實測約 45）
        assertFalse(isLoud(700.0, 400.0, false))  // 很吵的地方，持續的背景音不算
        assertTrue(isLoud(1200.0, 400.0, false))  // 吵的地方要講大聲一點
    }
}
