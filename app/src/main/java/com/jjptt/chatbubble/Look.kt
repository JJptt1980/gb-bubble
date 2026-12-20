package com.jjptt.chatbubble

import android.content.Context

private fun prefs(c: Context) = c.getSharedPreferences("settings", Context.MODE_PRIVATE)

/** 泡泡大小（百分比），100＝原本大小。 */
object BubbleSize {
    const val KEY = "size"
    val RANGE = 50..180
    fun get(c: Context) = prefs(c).getInt(KEY, 100).coerceIn(RANGE)
    fun set(c: Context, v: Int) = prefs(c).edit().putInt(KEY, v).apply()
}

/** 可以選的 GB子。quick＝10 分鐘內再叫她時的短版出場；arrive＝出場影片有自己的音軌（閃電聲），開場白已混在裡面。
 *  講話動畫：檔名 <prefix>_talk_01、_02… 放進 drawable-nodpi 就會自動輪流播，不用改程式。 */
enum class Look(
    val label: String, val prefix: String, val asleep: Int, val awake: Int, val wake: Int, val quick: Int, val arrive: Boolean, val voice: Voice
) {
    OFFICE("辦公室", "office", R.drawable.office_asleep, R.drawable.office_awake, R.drawable.office_wake, R.drawable.office_wake, false, Voice.JAPAN),
    BOLT("閃電降臨", "bolt", R.drawable.bolt_asleep, R.drawable.bolt_awake, R.drawable.bolt_wake, R.drawable.bolt_quick, true, Voice.PLAYFUL);

    val talks: List<Int> by lazy {
        R.drawable::class.java.fields.filter { it.name.startsWith(prefix + "_talk") }.map { it.getInt(null) }
    }

    companion object {
        fun get(c: Context) = entries.firstOrNull { it.name == prefs(c).getString("look", "") } ?: BOLT
        fun set(c: Context, l: Look) = prefs(c).edit().putString("look", l.name).apply()
    }
}

/** 可以選的聲音，每個角色各記一個。key＝Mac 上的語音引擎代號（空白＝微軟線上語音）。
 *  開場白是預錄的（art/greets.sh）：greet＝單句、arrive＝降臨完整版、quick＝降臨短版。 */
enum class Voice(val label: String, val key: String, val greet: Int, val arrive: Int, val quick: Int) {
    PLAYFUL("俏皮", "", R.raw.greet_playful, R.raw.arrive_playful, R.raw.quick_playful),
    JAPAN("日本腔", "onoanna", R.raw.greet_onoanna, R.raw.arrive_onoanna, R.raw.quick_onoanna),
    CANTON("廣東腔", "canton", R.raw.greet_canton, R.raw.arrive_canton, R.raw.quick_canton),
    LADY("低沉御姐", "lady", R.raw.greet_lady, R.raw.arrive_lady, R.raw.quick_lady),
    DONGBEI("東北腔", "dongbei", R.raw.greet_dongbei, R.raw.arrive_dongbei, R.raw.quick_dongbei);

    companion object {
        fun get(c: Context, l: Look) = entries.firstOrNull { it.name == prefs(c).getString("voice_" + l.name, "") } ?: l.voice
        fun set(c: Context, l: Look, v: Voice) = prefs(c).edit().putString("voice_" + l.name, v.name).apply()
    }
}
