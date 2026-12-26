package com.jjptt.chatbubble

import android.animation.ValueAnimator
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.res.ResourcesCompat
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Locale
import kotlin.math.abs

/** 浮在所有畫面上的聊天泡泡：可拖、放哪停哪、待機呼吸、等回覆／說話時跳動；點一下開半透明對話框。 */
class BubbleService : Service() {
    private lateinit var wm: WindowManager
    private val main = Handler(android.os.Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var bubble: FrameLayout? = null
    private var bubbleLp: WindowManager.LayoutParams? = null
    private var panel: View? = null
    private var trash: TextView? = null
    private var list: LinearLayout? = null
    private var scroll: ScrollView? = null
    private var input: EditText? = null
    private var status: TextView? = null
    private var breath: ValueAnimator? = null
    private var bounce: ValueAnimator? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var recognizer: SpeechRecognizer? = null
    private var inboxSince = 0L
    private var ears: Ears? = null
    private var faceImg: android.widget.ImageView? = null
    private var look = Look.BOLT
    private var mouth: android.graphics.drawable.AnimatedImageDrawable? = null   // 正在講話的動畫
    private var lastSummon = 0L
    @Volatile private var askedBoss = 0L   // 上次轉給總機的時間
    private val asleep get() = getDrawable(look.asleep)
    private val awake get() = getDrawable(look.awake)
    @Volatile private var active = false   // 12-19 使用者：不跳對話框，GB子 直接在泡泡裡講；叫出來後一來一往，8 秒沒講話就回去待命
    private var talk: Job? = null
    private var count: ValueAnimator? = null
    private var busy = 0   // 正在等的回覆數
    private val turns = Mutex()          // 一句一句送，回覆才不會前後顛倒
    private val cancels = Generation()   // 使用者叫停一次就換代：之前問的回覆只留文字、不出聲
    private val summons = Generation()

    private val font by lazy { ResourcesCompat.getFont(this, R.font.jj_sans_regular) ?: Typeface.DEFAULT }
    private val fontBold by lazy { ResourcesCompat.getFont(this, R.font.jj_sans_bold) ?: Typeface.DEFAULT_BOLD }
    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)
    private val prefs by lazy { getSharedPreferences("bubble", MODE_PRIVATE) }

    override fun onBind(i: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        running = true
        wm = getSystemService(WindowManager::class.java)
        inboxSince = prefs.getLong("inbox_since", System.currentTimeMillis())
        getSharedPreferences("settings", MODE_PRIVATE).registerOnSharedPreferenceChangeListener(sizeListener)
        tts = TextToSpeech(this) { ok ->
            ttsReady = ok == TextToSpeech.SUCCESS
            if (ttsReady) tts?.language = Locale.TAIWAN
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopSelf(); return START_NOT_STICKY }
        val micOk = goForeground()
        if (micOk == null) { stopSelf(); return START_NOT_STICKY }
        if (!Settings.canDrawOverlays(this)) { stopSelf(); return START_NOT_STICKY }
        val picked = Look.get(this)
        if (picked != look) { look = picked; lastSummon = 0L; if (bubble != null) dismiss(byUser = false) }   // 換人：馬上換臉，下次播完整出場
        if (bubble == null) { addBubble(); startInboxPolling() } else keepInside()
        if (micOk) startEars()
        if (intent?.getBooleanExtra(EXTRA_OPEN, false) == true && panel == null) togglePanel()
        return START_STICKY
    }

    private fun micGranted() = checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED

    /** 掛成前景服務。回 true＝可以收音；false＝只有泡泡；null＝系統完全不給掛。
     *  Android 14 起從背景（被系統殺掉後自動重開）不准帶 microphone，先只帶 specialUse 回來。 */
    private fun goForeground(): Boolean? {
        if (micGranted() && runCatching {
                startForeground(NOTIF_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            }.isSuccess) return true
        if (ears != null) return false
        return if (runCatching {
                startForeground(NOTIF_ID, notification(deaf = micGranted()), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            }.isSuccess) false else null
    }

    private fun startEars() {
        if (ears != null) return
        ears = Ears(this,
            onWake = { main.post { summon() } },
            onSentence = { t -> main.post { ask(t) } },
            onLevel = { v -> if (ears?.mode == Ears.Mode.LISTEN) main.post { faceImg?.let { val k = 1f + v * 0.25f; it.scaleX = k; it.scaleY = k } } },
            onListenTimeout = { main.post { dismiss(byUser = false) } },
            onBarge = { main.post { hush() } },
            onDeaf = { main.post { deaf() } }
        ).also { it.start() }
    }

    /** 聽到了但送不到 Mac 辨識：講一聲，不要默默沒反應。 */
    private fun deaf() {
        if (!active) return
        addMsg(false, "Mac 暫時連不上，等一下再試。", save = false)
        speak("主人，我連不到 Mac，等一下再試。")
    }

    private fun notification(deaf: Boolean = false): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH, "聊天泡泡常駐", NotificationManager.IMPORTANCE_MIN))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CH)
            .setSmallIcon(android.R.drawable.sym_action_chat)
            .setContentTitle("GB子 在身邊")
            .setContentText(if (deaf) "現在聽不到喊聲，點這裡打開一次就好" else "喊「出來吧」或點她")
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "關閉泡泡",
                PendingIntent.getService(this, 1, Intent(this, BubbleService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)).build())
            .build()
    }

    // ───── 泡泡 ─────
    private fun addBubble() {
        val size = bubblePx()
        val lp = WindowManager.LayoutParams(
            size, size, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = insideX(prefs.getInt("x", resources.displayMetrics.widthPixels), size)   // 第一次放右邊，之後留在上次放的地方
            y = insideY(prefs.getInt("y", dp(240f).toInt()), size)
        }
        // 去背的 GB子：待命時睡著、幾乎透明；叫醒才播甦醒動畫（使用者 12-19 選的「辦公室夜景」那段）
        val face = android.widget.ImageView(this).apply {
            setImageDrawable(asleep)
            alpha = ASLEEP_ALPHA
            clipToOutline = true
            outlineProvider = android.view.ViewOutlineProvider.BACKGROUND
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.TRANSPARENT); setStroke(dp(3f).toInt(), IDLE_RING) }
            setPadding(dp(2f).toInt(), dp(2f).toInt(), dp(2f).toInt(), dp(2f).toInt())
        }
        faceImg = face
        val root = FrameLayout(this).apply {
            val p = dp(PAD * zoom).toInt(); setPadding(p, p, p, p)
            clipChildren = false; clipToPadding = false
            addView(face, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        }
        var sx = 0f; var sy = 0f; var ox = 0; var oy = 0; var moved = false; var longed = false
        val longPress = Runnable { longed = true; togglePanel() }   // 長按＝打字用的對話框（備用）
        root.setOnTouchListener { v, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { sx = e.rawX; sy = e.rawY; ox = lp.x; oy = lp.y; moved = false; longed = false; main.postDelayed(longPress, 600); face.animate().scaleX(0.9f).scaleY(0.9f).setDuration(80).start() }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - sx; val dy = e.rawY - sy
                    if (abs(dx) > 12 || abs(dy) > 12) { moved = true; main.removeCallbacks(longPress) }
                    if (moved) {
                        lp.x = ox + dx.toInt(); lp.y = oy + dy.toInt(); runCatching { wm.updateViewLayout(v, lp) }
                        showTrash(); aimTrash(e.rawX, e.rawY)
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    main.removeCallbacks(longPress)
                    face.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
                    val drop = moved && e.action == MotionEvent.ACTION_UP && aimTrash(e.rawX, e.rawY)
                    hideTrash()
                    if (drop) stopSelf()
                    else if (moved) settle(v, lp)
                    else if (e.action == MotionEvent.ACTION_UP && !longed) { if (panel != null) closePanel() else if (active) dismiss() else summon() }
                }
            }
            true
        }
        wm.addView(root, lp)
        bubble = root; bubbleLp = lp
        startBreathing(face)
    }

    /** 臉 128dp＋四周留白（跳動和放大才不會被切），再乘上設定裡選的大小。 */
    private val zoom get() = BubbleSize.get(this) / 100f
    // ───── 拖到下面的 ✕ 就關掉 ─────
    private fun showTrash() {
        if (trash != null) return
        val t = TextView(this).apply {
            text = "✕"; setTextColor(Color.WHITE); textSize = 28f; gravity = Gravity.CENTER
            contentDescription = "拖到這裡關閉泡泡"
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.parseColor("#CC3A3A3C")) }
        }
        val size = dp(72f).toInt()
        val lp = WindowManager.LayoutParams(size, size, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE, PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL; y = dp(48f).toInt() }
        if (runCatching { wm.addView(t, lp) }.isSuccess) trash = t
    }

    /** 手指有沒有拖到 ✕ 上；有就變紅放大。 */
    private fun aimTrash(x: Float, y: Float): Boolean {
        val t = trash ?: return false
        if (t.width == 0) return false
        val at = IntArray(2); t.getLocationOnScreen(at)
        val hit = overTrash(x, y, at[0] + t.width / 2f, at[1] + t.height / 2f, dp(64f))
        (t.background as GradientDrawable).setColor(Color.parseColor(if (hit) "#FFFF3B30" else "#CC3A3A3C"))
        return hit
    }

    private fun hideTrash() { trash?.let { runCatching { wm.removeView(it) } }; trash = null }

    private fun bubblePx() = dp((128f + 2 * PAD) * zoom).toInt()
    /** 12-20 使用者：「只能靠邊，能不能隨意拖曳」→ 放哪就停哪，只擋住圓框不跑出螢幕（四周透明留白可以超出去）。 */
    private val over get() = dp(PAD * zoom - 6f).toInt().coerceAtLeast(0)
    private fun insideX(x: Int, size: Int) = clampPos(x, resources.displayMetrics.widthPixels, size, over)
    private fun insideY(y: Int, size: Int) = clampPos(y, resources.displayMetrics.heightPixels, size, over)

    /** 轉螢幕、摺疊機開合後：從使用者放的位置重新夾回螢幕內（不改存的位置，轉回來就回原位）。 */
    private fun keepInside() {
        val v = bubble ?: return; val lp = bubbleLp ?: return
        lp.x = insideX(prefs.getInt("x", lp.x), lp.width); lp.y = insideY(prefs.getInt("y", lp.y), lp.height)
        runCatching { wm.updateViewLayout(v, lp) }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        keepInside()
        panel?.let { p ->
            val lp = p.layoutParams as WindowManager.LayoutParams
            val m = resources.displayMetrics
            lp.width = (m.widthPixels * 0.92f).toInt(); lp.height = (m.heightPixels * 0.55f).toInt()
            runCatching { wm.updateViewLayout(p, lp) }
        }
    }

    /** 設定頁拉大小時馬上跟著變，中心不動。 */
    private val sizeListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key -> if (key == BubbleSize.KEY) resize() }
    private fun resize() {
        val v = bubble ?: return; val lp = bubbleLp ?: return
        val size = bubblePx(); val cx = lp.x + lp.width / 2; val cy = lp.y + lp.height / 2
        lp.width = size; lp.height = size
        lp.x = insideX(cx - size / 2, size); lp.y = insideY(cy - size / 2, size)
        val p = dp(PAD * zoom).toInt(); v.setPadding(p, p, p, p)
        runCatching { wm.updateViewLayout(v, lp) }
        prefs.edit().putInt("x", lp.x).putInt("y", lp.y).apply()
    }

    /** 放手：停在原地；拖出螢幕的部分收回來，記住位置。 */
    private fun settle(v: View, lp: WindowManager.LayoutParams) {
        lp.x = insideX(lp.x, lp.width); lp.y = insideY(lp.y, lp.height)
        runCatching { wm.updateViewLayout(v, lp) }
        prefs.edit().putInt("x", lp.x).putInt("y", lp.y).apply()
    }

    private fun face(): View? = bubble?.getChildAt(0)

    /** 待機：慢慢放大縮小（呼吸）。 */
    private fun startBreathing(face: View) {
        breath?.cancel()
        breath = ValueAnimator.ofFloat(1f, 1.07f).apply {
            duration = 1600; repeatMode = ValueAnimator.REVERSE; repeatCount = ValueAnimator.INFINITE
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener { val s = it.animatedValue as Float; face.scaleX = s; face.scaleY = s }
            start()
        }
    }

    /** 等回覆或念出回覆時：上下跳動。 */
    private fun setBouncing(on: Boolean) {
        val f = face() ?: return
        if (on) {
            if (bounce?.isRunning == true) return
            breath?.pause()
            bounce = ValueAnimator.ofFloat(0f, -dp(12f * zoom)).apply {
                duration = 260; repeatMode = ValueAnimator.REVERSE; repeatCount = ValueAnimator.INFINITE
                addUpdateListener { f.translationY = it.animatedValue as Float }
                start()
            }
        } else {
            bounce?.cancel(); bounce = null; f.translationY = 0f
            breath?.resume()
        }
    }

    // ───── 對話框 ─────
    private fun togglePanel() {
        panel?.let { closePanel(); return }
        val m = resources.displayMetrics
        val lp = WindowManager.LayoutParams(
            (m.widthPixels * 0.92f).toInt(), (m.heightPixels * 0.55f).toInt(),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL; y = dp(24f).toInt()
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        }
        val pad = dp(12f).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            background = GradientDrawable().apply { cornerRadius = dp(22f); setColor(Color.argb(225, 24, 26, 34)) }
            alpha = 0f; translationY = dp(40f)
        }
        val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        header.addView(TextView(this).apply {
            text = "GB子"; typeface = fontBold; setTextColor(Color.WHITE); setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        status = TextView(this).apply { typeface = font; setTextColor(Color.argb(170, 255, 255, 255)); setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f) }
        header.addView(status)
        header.addView(pill("收起", "#33FFFFFF") { closePanel() }, LinearLayout.LayoutParams(-2, dp(36f).toInt()).apply { marginStart = dp(8f).toInt() })
        root.addView(header)

        val l = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(8f).toInt(), 0, dp(8f).toInt()) }
        val sc = ScrollView(this).apply { addView(l); isVerticalScrollBarEnabled = false }
        root.addView(sc, LinearLayout.LayoutParams(-1, 0, 1f))
        list = l; scroll = sc
        history().forEach { (me, t) -> addMsg(me, t, save = false) }
        if (l.childCount == 0) addMsg(false, "我在這裡。想聊什麼都行；講到專案的事，我幫你轉給總機。", save = false)

        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val et = EditText(this).apply {
            hint = "打字或按麥克風"; typeface = font; setTextColor(Color.WHITE); setHintTextColor(Color.argb(120, 255, 255, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f); maxLines = 3
            background = GradientDrawable().apply { cornerRadius = dp(20f); setColor(Color.argb(40, 255, 255, 255)) }
            setPadding(dp(14f).toInt(), dp(10f).toInt(), dp(14f).toInt(), dp(10f).toInt())
            imeOptions = EditorInfo.IME_ACTION_SEND; setSingleLine(false)
            setOnEditorActionListener { _, a, _ -> if (a == EditorInfo.IME_ACTION_SEND) { send(); true } else false }
        }
        input = et
        row.addView(et, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(pill("🎤", "#3DDC84") { micButton() }, LinearLayout.LayoutParams(dp(48f).toInt(), dp(48f).toInt()).apply { marginStart = dp(8f).toInt() })
        row.addView(pill("送出", "#5B7CFA") { send() }, LinearLayout.LayoutParams(-2, dp(48f).toInt()).apply { marginStart = dp(8f).toInt() })
        root.addView(row)

        wm.addView(root, lp)
        panel = root
        root.animate().alpha(1f).translationY(0f).setDuration(220).setInterpolator(OvershootInterpolator(0.8f)).start()
        refreshStatus()
        scope.launch { pollInbox() }
    }

    private fun closePanel() {
        val p = panel ?: return
        panel = null; list = null; scroll = null; input = null; status = null
        if (!active) ears?.mode = Ears.Mode.WAKE
        p.animate().alpha(0f).translationY(dp(40f)).setDuration(160).withEndAction { runCatching { wm.removeView(p) } }.start()
    }

    private fun pill(label: String, color: String, onClick: () -> Unit) = TextView(this).apply {
        text = label; typeface = fontBold; gravity = Gravity.CENTER; setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        setPadding(dp(14f).toInt(), 0, dp(14f).toInt(), 0)
        background = GradientDrawable().apply { cornerRadius = dp(24f); setColor(Color.parseColor(color)) }
        setOnClickListener { onClick() }
    }

    private fun addMsg(me: Boolean, text: String, save: Boolean = true) {
        val l = list
        if (l != null) {
            val tv = TextView(this).apply {
                this.text = text; typeface = font; setTextColor(Color.WHITE); setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                setLineSpacing(0f, 1.15f)
                setPadding(dp(12f).toInt(), dp(8f).toInt(), dp(12f).toInt(), dp(8f).toInt())
                background = GradientDrawable().apply {
                    cornerRadius = dp(16f); setColor(if (me) Color.parseColor("#5B7CFA") else Color.argb(55, 255, 255, 255))
                }
                alpha = 0f; translationY = dp(10f)
            }
            l.addView(tv, LinearLayout.LayoutParams(-2, -2).apply {
                gravity = if (me) Gravity.END else Gravity.START
                topMargin = dp(6f).toInt()
                if (me) marginStart = dp(48f).toInt() else marginEnd = dp(48f).toInt()
            })
            tv.animate().alpha(1f).translationY(0f).setDuration(180).start()
            scroll?.post { scroll?.fullScroll(View.FOCUS_DOWN) }
        }
        if (save) saveHistory(me, text)
    }

    private fun refreshStatus() {
        val s = status ?: return
        s.text = when {
            busy > 0 -> "想一下…"
            else -> {
                val at = Brain.lastOkAt(this)
                if (at == 0L) "" else "上次連線 " + java.text.SimpleDateFormat("HH:mm", Locale.TAIWAN).format(at)
            }
        }
    }

    private fun send() {
        val et = input ?: return
        val t = et.text.toString().trim()
        if (t.isEmpty()) return
        et.setText("")
        ask(t)
    }

    private fun ask(t: String) {
        addMsg(true, t)
        busy++; setBouncing(true); refreshStatus(); ring(Color.parseColor("#FFB020"))
        val mark = cancels.mark()
        scope.launch {
            val r = turns.withLock { withContext(Dispatchers.IO) { runCatching { Brain.chat(this@BubbleService, t) } } }
            if (r.getOrNull()?.forwarded == true) askedBoss = System.currentTimeMillis()
            busy--
            val wanted = cancels.isCurrent(mark)
            r.onSuccess { addMsg(false, it.text); if (wanted) speak(it.text) else if (busy == 0) setBouncing(false) }
                .onFailure {
                    val at = Brain.lastOkAt(this@BubbleService)
                    val last = if (at == 0L) "" else "（最後成功 " + java.text.SimpleDateFormat("HH:mm", Locale.TAIWAN).format(at) + "）"
                    addMsg(false, "Mac 暫時連不上$last，等一下再試。", save = false)
                    if (busy == 0) setBouncing(false)
                    if (wanted) speak("主人，我連不到 Mac，等一下再試。")
                }
            refreshStatus()
        }
    }

    // ───── 語音 ─────
    /** 按 🎤：沒麥克風可用就帶去設定頁（打開 App 也會把耳朵接回來）。 */
    private fun micButton() {
        if (micGranted() && ears == null && goForeground() == true) startEars()
        if (ears != null) { listen(); return }
        status?.text = "請先到設定頁開麥克風"
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private fun listen() {
        val e = ears ?: return
        tts?.stop()
        e.mode = Ears.Mode.LISTEN
        countdown()   // 綠圈倒數＝還會聽你講多久
        status?.text = "請說…"
    }

    /** 出場：透明的框先亮起來，播選定那個 GB子 的動畫，停在醒著的臉，開口說話，然後開始聽。
     *  有自帶聲音的（閃電降臨）邊播邊出聲；10 分鐘內再叫她就播短版。 */
    private fun summon() {
        val f = faceImg ?: return
        if (active) return
        if (ears == null && micGranted() && goForeground() == true) startEars()
        val mine = summons.next()
        active = true
        breath?.pause()
        talk?.cancel()
        ears?.mode = Ears.Mode.MUTE
        ring(IDLE_RING)
        val quick = System.currentTimeMillis() - lastSummon < 600_000
        lastSummon = System.currentTimeMillis()
        val voice = Voice.get(this, look)
        val sound = if (!look.arrive) 0 else if (quick) voice.quick else voice.arrive
        f.animate().alpha(1f).setDuration(if (sound != 0) 250 else 900).start()
        scope.launch {
            val anim = withContext(Dispatchers.IO) {
                runCatching {
                    android.graphics.ImageDecoder.decodeDrawable(android.graphics.ImageDecoder.createSource(resources, if (quick) look.quick else look.wake))
                }.getOrNull()
            } as? android.graphics.drawable.AnimatedImageDrawable
            if (!active || !summons.isCurrent(mine)) return@launch
            val greet = { if (active) { f.setImageDrawable(awake); breath?.resume(); if (sound == 0) speak("", preset = voice.greet) } }
            if (anim == null) greet() else {
                anim.repeatCount = 0
                anim.registerAnimationCallback(object : android.graphics.drawable.Animatable2.AnimationCallback() {
                    override fun onAnimationEnd(d: android.graphics.drawable.Drawable?) { main.post { if (f.drawable === anim) greet() } }
                })
                f.setImageDrawable(anim)
                anim.start()
            }
            if (sound != 0) talk = launch {
                play { it.setDataSource(resources.openRawResourceFd(sound)) }
                if (anim != null) while (active && f.drawable === anim) delay(50)
                spoken(true)
            }
        }
    }

    /** 回去睡：變回睡著、幾乎透明。 */
    private fun sleep() {
        val f = faceImg ?: return
        f.setImageDrawable(asleep)
        f.animate().alpha(ASLEEP_ALPHA).setDuration(900).start()
    }

    /** 念出來；念的時候耳朵關掉（免得聽到自己），念完接著聽下一句（對話不用再喊喚醒詞）。
     *  一句一句拿 Mac 的台灣女聲，第一句到了就先念，後面的邊念邊抓；拿不到就用手機內建語音。 */
    private fun speak(t: String, thenListen: Boolean = true, preset: Int = 0) {
        if (!getSharedPreferences("settings", MODE_PRIVATE).getBoolean("speak", true)) { spoken(thenListen); return }
        ears?.playingSince = 0L
        ears?.mode = if (active && thenListen && preset == 0) Ears.Mode.BARGE else Ears.Mode.MUTE   // 講話時也聽得到插嘴
        val before = talk
        talk = scope.launch {
            before?.join()   // 前一句還在念就排隊
            if (preset != 0) { talking(); play { it.setDataSource(resources.openRawResourceFd(preset)) } }
            else if (!stream(t)) {
                val parts = t.split(Regex("(?<=[。！？!?\n])")).map { it.trim() }.filter { p -> p.any { it.isLetterOrDigit() } }
                val files = parts.map { p ->
                    async(Dispatchers.IO) {
                        val f = java.io.File.createTempFile("say", ".mp3", cacheDir)
                        runCatching { Brain.voice(this@BubbleService, p, f, Voice.get(this@BubbleService, look).key); f }.getOrElse { f.delete(); null }
                    }
                }
                for ((i, d) in files.withIndex()) {
                    val f = d.await()
                    talking()
                    if (f == null) { builtIn(parts.drop(i).joinToString("")); files.drop(i + 1).forEach { it.await()?.delete() }; break }
                    try { play { it.setDataSource(f.path) } } finally { f.delete() }
                }
            }
            spoken(thenListen)
        }.also { it.cancelAlso(before) }
    }

    /** 邊收邊播 Mac 送來的即時語音；一點聲音都沒拿到就回 false，改用備援。 */
    private suspend fun stream(t: String): Boolean = withContext(Dispatchers.IO) {
        val key = Voice.get(this@BubbleService, look).key
        if (key.isEmpty()) return@withContext false
        val rate = 24000
        val track = android.media.AudioTrack.Builder()
            .setAudioAttributes(android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_ASSISTANT)
                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(android.media.AudioFormat.Builder().setSampleRate(rate).setChannelMask(android.media.AudioFormat.CHANNEL_OUT_MONO)
                .setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(rate * 2).setTransferMode(android.media.AudioTrack.MODE_STREAM).build()
        var frames = 0
        playing = track
        try {
            runCatching {
                Brain.say(this@BubbleService, t, key) { b, n ->
                    if (!isActive) return@say false
                    if (frames == 0) { track.play(); main.post { if (talk?.isActive == true) talking() } }
                    track.write(b, 0, n); frames += n / 2
                    true
                }
            }
            if (frames > 0) {
                val left = (frames - track.playbackHeadPosition).coerceIn(0, rate) * 1000L / rate
                track.stop()   // 緩衝裡剩下的會播完；stop 之後播放位置會歸零，所以先算好還剩多久
                delay(left + 120)
            }
            frames > 0
        } finally { if (playing === track) playing = null; track.release() }
    }

    /** 播一段講話動畫，播完接另一段不同的，直到講完。 */
    private fun nextMouth(last: Int) {
        val clip = look.talks.let { l -> l.filter { it != last }.ifEmpty { l } }.randomOrNull() ?: return
        val m = runCatching {
            android.graphics.ImageDecoder.decodeDrawable(android.graphics.ImageDecoder.createSource(resources, clip)) as? android.graphics.drawable.AnimatedImageDrawable
        }.getOrNull() ?: return
        m.repeatCount = 0
        m.registerAnimationCallback(object : android.graphics.drawable.Animatable2.AnimationCallback() {
            override fun onAnimationEnd(d: android.graphics.drawable.Drawable?) { main.post { if (mouth === m) nextMouth(clip) } }
        })
        mouth = m
        faceImg?.setImageDrawable(m); m.start()
    }

    @Volatile private var playing: android.media.AudioTrack? = null
    /** 主人插嘴：馬上閉嘴，耳朵已經在錄他講的話了。 */
    private fun hush() {
        if (!active) return
        runCatching { playing?.pause(); playing?.flush() }
        talk?.cancel(); talk = null; tts?.stop()
        mouth?.let { m -> mouth = null; m.stop() }
        faceImg?.setImageDrawable(awake)
        setBouncing(false)
        countdown()
    }

    private fun talking() {
        if (ears?.playingSince == 0L) ears?.playingSince = System.currentTimeMillis()
        if (!active) { faceImg?.setImageDrawable(awake); faceImg?.animate()?.alpha(1f)?.setDuration(300)?.start() }
        if (mouth == null) nextMouth(0)
        setBouncing(true); ring(Color.parseColor("#5B7CFA"))
    }

    private fun spoken(thenListen: Boolean) {
        mouth?.let { m -> mouth = null; m.stop(); if (faceImg?.drawable === m) faceImg?.setImageDrawable(awake) }
        if (busy == 0) setBouncing(false)
        if (!active) { ears?.mode = Ears.Mode.WAKE; sleep() } else if (thenListen) listen()
    }

    private suspend fun play(source: (android.media.MediaPlayer) -> Unit) {
        val mp = android.media.MediaPlayer()
        try {
            suspendCancellableCoroutine<Unit> { k ->
                mp.setAudioAttributes(android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH).build())
                mp.setOnCompletionListener { if (k.isActive) k.resumeWith(Result.success(Unit)) }
                mp.setOnErrorListener { _, _, _ -> if (k.isActive) k.resumeWith(Result.success(Unit)); true }
                runCatching { source(mp); mp.prepare(); mp.start() }.onFailure { if (k.isActive) k.resumeWith(Result.success(Unit)) }
            }
        } finally { mp.release() }
    }

    private suspend fun builtIn(t: String) {
        if (!ttsReady) return
        suspendCancellableCoroutine<Unit> { k ->
            val done = { if (k.isActive) k.resumeWith(Result.success(Unit)) }
            tts?.setOnUtteranceProgressListener(object : android.speech.tts.UtteranceProgressListener() {
                override fun onStart(id: String?) {}
                override fun onDone(id: String?) { main.post { done() } }
                override fun onStop(id: String?, interrupted: Boolean) { main.post { done() } }
                @Deprecated("old") override fun onError(id: String?) { main.post { done() } }
            })
            if (tts?.speak(t, TextToSpeech.QUEUE_ADD, null, "r" + System.nanoTime()) != TextToSpeech.SUCCESS) done()
        }
    }

    // ───── 總機回話（收件匣） ─────
    private fun startInboxPolling() {
        scope.launch {
            while (isActive) {
                pollInbox()
                // 剛轉給總機就勤快一點，5 秒看一次，最多 15 分鐘
                repeat(if (panel != null) 4 else 24) { if (System.currentTimeMillis() > askedBoss + 900_000) delay(5000) }
                if (System.currentTimeMillis() <= askedBoss + 900_000) delay(5000)
            }
        }
    }

    private suspend fun pollInbox() {
        val notes = withContext(Dispatchers.IO) { runCatching { Brain.inbox(this@BubbleService, inboxSince) }.getOrNull() } ?: return
        for (n in notes) {
            if (n.ts <= inboxSince) continue   // 開對話框和定時查同時跑，同一則不念兩次
            inboxSince = maxOf(inboxSince, n.ts)
            addMsg(false, "【總機】" + n.text)
            speak(n.text)
        }
        if (notes.isNotEmpty()) prefs.edit().putLong("inbox_since", inboxSince).apply()
    }

    // ───── 對話紀錄（最近 40 則） ─────
    private fun history(): List<Pair<Boolean, String>> {
        val a = runCatching { org.json.JSONArray(prefs.getString("history", "[]")) }.getOrDefault(org.json.JSONArray())
        return (0 until a.length()).map { a.getJSONObject(it).let { o -> o.getBoolean("me") to o.getString("t") } }
    }

    private fun saveHistory(me: Boolean, t: String) {
        val a = org.json.JSONArray(history().map { org.json.JSONObject().put("me", it.first).put("t", it.second) } +
            org.json.JSONObject().put("me", me).put("t", t))
        val trimmed = org.json.JSONArray((maxOf(0, a.length() - 40) until a.length()).map { a.get(it) })
        prefs.edit().putString("history", trimmed.toString()).apply()
    }

    /** 回去待命：8 秒沒講話、或再點她一下。 */
    private fun dismiss(byUser: Boolean = true) {
        if (byUser) cancels.next()
        active = false
        ears?.mode = Ears.Mode.WAKE
        talk?.cancel(); talk = null
        mouth?.stop(); mouth = null
        tts?.stop(); setBouncing(false)
        ring(IDLE_RING)
        breath?.resume()
        sleep()
        refreshStatus()
    }

    /** 綠圈從滿慢慢縮短，縮完就回去睡；一開口就補滿。 */
    private fun countdown() {
        val f = faceImg ?: return
        ring(Color.argb(60, 61, 220, 132))
        val arc = object : android.graphics.drawable.Drawable() {
            val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                style = android.graphics.Paint.Style.STROKE; strokeWidth = dp(5f); color = IDLE_RING; strokeCap = android.graphics.Paint.Cap.ROUND
            }
            override fun draw(c: android.graphics.Canvas) {
                val i = dp(3f)
                c.drawArc(i, i, bounds.width() - i, bounds.height() - i, -90f, 360f * (ears?.listenLeft() ?: 0f), false, p)
            }
            override fun setAlpha(a: Int) {}
            override fun setColorFilter(cf: android.graphics.ColorFilter?) {}
            @Deprecated("old") override fun getOpacity() = PixelFormat.TRANSLUCENT
        }
        f.foreground = arc
        count = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1000; repeatCount = ValueAnimator.INFINITE
            addUpdateListener { arc.invalidateSelf() }
            start()
        }
    }

    private fun ring(c: Int) {
        count?.cancel(); count = null; faceImg?.foreground = null
        (faceImg?.background as? GradientDrawable)?.setStroke(dp(3f).toInt(), c)
    }

    override fun onDestroy() {
        running = false
        getSharedPreferences("settings", MODE_PRIVATE).unregisterOnSharedPreferenceChangeListener(sizeListener)
        ears?.stop(); ears = null
        scope.cancel()
        breath?.cancel(); bounce?.cancel(); count?.cancel()
        recognizer?.destroy(); tts?.shutdown()
        panel?.let { runCatching { wm.removeView(it) } }
        bubble?.let { runCatching { wm.removeView(it) } }
        hideTrash()
        bubble = null; panel = null
        super.onDestroy()
    }

    companion object {
        @Volatile var running = false   // 泡泡服務開著嗎（設定頁用）
            private set
        const val NOTIF_ID = 7101
        const val CH = "bubble"
        const val ACTION_STOP = "com.jjptt.chatbubble.STOP"
        const val EXTRA_OPEN = "open"
        const val PAD = 22f
        const val ASLEEP_ALPHA = 0.2f
        private val IDLE_RING = Color.parseColor("#3DDC84")   // 待命、出場：JJ 臂章的綠
    }
}
