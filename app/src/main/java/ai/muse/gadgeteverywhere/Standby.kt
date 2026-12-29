package ai.muse.gadgeteverywhere

import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.app.Activity
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.service.dreams.DreamService
import android.text.TextUtils
import android.text.format.DateFormat
import android.text.format.DateUtils
import android.util.TypedValue
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextClock
import android.widget.TextView
import ai.muse.gadgeteverywhere.Ui.dp
import org.json.JSONObject
import java.util.Locale
import kotlin.random.Random

/** Muse's latest card, for the standby screen. Only in memory: it may be private, and after a restart it is old news. Main thread. */
object LastCard {
    /** In the settings: cards are not kept. */
    const val OFF = "standby_no_card"
    private const val KEEP_MS = 12 * 3_600_000L
    @Volatile internal var now: () -> Long = { SystemClock.elapsedRealtime() }

    class Card internal constructor(val title: String, val text: String, internal val until: Long)
    private var card: Card? = null

    fun keep(request: JSONObject) {
        val title = request.optString("title").trim(); val text = request.optString("text").trim()
        val forMs = if (request.has("ttl_s")) minOf(KEEP_MS, request.optLong("ttl_s") * 1000) else KEEP_MS
        // A picture alone is not shown here, and the card before it is not the latest any more.
        card = if (title.isEmpty() && text.isEmpty()) null else Card(title, text, now() + forMs)
    }

    fun clear() { card = null }

    fun current(context: Context): Card? {
        if (card?.let { now() >= it.until } == true || AppSettings.read(context).optBoolean(OFF)) card = null
        return card
    }
}

/** A full-screen big-head portrait on black, breathing slowly and blinking now and then, with the clock, date, next alarm, connection and Muse's latest card in a small column at the bottom. It wanders a little every minute, so that nothing burns into the display. */
class StandbyView(context: Context) : FrameLayout(context) {
    private val portrait = ImageView(context).apply {
        setImageResource(R.drawable.yueling_head_open)
        scaleType = ImageView.ScaleType.CENTER_CROP
        contentDescription = null
    }
    private var breathe: AnimatorSet? = null
    private val blinkOpen = Runnable { portrait.setImageResource(R.drawable.yueling_head_open) }
    private val blinkShut = object : Runnable {
        override fun run() {
            portrait.setImageResource(R.drawable.yueling_head_closed)
            postDelayed(blinkOpen, BLINK_SHUT_MS)
            postDelayed(this, BLINK_EVERY_MS + Random.nextLong(BLINK_SPREAD_MS))
        }
    }
    private val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val clock = TextClock(context).apply { tag = "standby_clock"; setTextColor(context.getColor(R.color.ink)); includeFontPadding = false }
    private fun line(name: String, size: Float, color: Int, lines: Int) = TextView(context).apply {
        tag = name; textSize = size; setTextColor(context.getColor(color)); maxLines = lines; ellipsize = TextUtils.TruncateAt.END; setPadding(0, context.dp(4), 0, 0)
    }
    private val alarm = line("standby_alarm", 15f, R.color.ink_dim, 1)
    private val connection = line("standby_connection", 12f, R.color.ink_dim, 1)
    /** This hides the notification, and a screen saver also the sign that a TV shows while Hey Muse listens, so an open microphone is told here. */
    private val microphone = line("standby_microphone", 14f, R.color.accent, 1)
    private val title = line("standby_title", 17f, R.color.ink, 1)
    private val body = line("standby_text", 15f, R.color.ink, 4)
    private val observer: () -> Unit = { refresh() }
    private val clockPaint = android.text.TextPaint()
    private val tick = object : Runnable { override fun run() { refresh(); postDelayed(this, 5000) } }

    init {
        setBackgroundColor(android.graphics.Color.BLACK)
        val date = TextClock(context).apply {
            val pattern = DateFormat.getBestDateTimePattern(Locale.getDefault(), "EEEEMMMMd")
            format12Hour = pattern; format24Hour = pattern
            textSize = 15f; setTextColor(context.getColor(R.color.ink_dim))
        }
        for (view in listOf(clock, date, alarm, microphone, title, body, connection)) column.addView(view)
        title.setPadding(0, context.dp(20), 0, 0)
        addView(portrait, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(column, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
    }

    /** A slow breath: a slight swell and a small rise, back and forth in about 4.6 seconds. Native animators only; no rotation, no sway. */
    private fun startBreathing() {
        if (breathe != null) return
        fun breath(animator: ObjectAnimator) = animator.apply {
            repeatCount = ObjectAnimator.INFINITE
            repeatMode = ObjectAnimator.REVERSE
        }
        val swellX = breath(ObjectAnimator.ofFloat(portrait, View.SCALE_X, 1f, 1.02f))
        val swellY = breath(ObjectAnimator.ofFloat(portrait, View.SCALE_Y, 1f, 1.02f))
        val rise = breath(ObjectAnimator.ofFloat(portrait, View.TRANSLATION_Y, 0f, -12f))
        breathe = AnimatorSet().apply {
            playTogether(swellX, swellY, rise)
            duration = 2300
            interpolator = AccelerateDecelerateInterpolator()
            start()
        }
    }

    /** A blink every three to five seconds, the interval a little irregular: the closed-eyes frame of the same drawing for a moment, then open again. The two frames share one composition, so the swap needs no offset or scaling. */
    private fun startBlinking() {
        removeCallbacks(blinkShut)
        postDelayed(blinkShut, BLINK_EVERY_MS + Random.nextLong(BLINK_SPREAD_MS))
    }

    /** At most three quarters of the width, so that it has somewhere to go, and as many lines of the card as the height allows. */
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec); val h = MeasureSpec.getSize(heightMeasureSpec)
        portrait.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY))
        // The time stays on one line, smaller where it would not fit: in Chinese 上午 comes before it.
        clockPaint.set(clock.paint); clockPaint.textSize = minOf(w, h) * 0.11f
        val wide = clockPaint.measureText(clock.text.toString()); val room = w * 3 / 4f
        val side = if (wide > room) clockPaint.textSize * room / wide * 0.98f else clockPaint.textSize
        if (clock.textSize != side) clock.setTextSize(TypedValue.COMPLEX_UNIT_PX, side)
        for (lines in 4 downTo 1) {
            if (body.maxLines != lines) body.maxLines = lines
            column.measure(MeasureSpec.makeMeasureSpec(w * 3 / 4, MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            if (column.measuredHeight <= h - 2 * context.dp(EDGE_DP)) break
        }
        setMeasuredDimension(w, h)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        place()
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); WakeWord.observe(observer); CallSession.observe(observer); tick.run(); startBreathing(); startBlinking() }
    override fun onDetachedFromWindow() { removeCallbacks(tick); removeCallbacks(blinkShut); removeCallbacks(blinkOpen); portrait.setImageResource(R.drawable.yueling_head_open); breathe?.cancel(); breathe = null; WakeWord.unobserve(observer); CallSession.unobserve(observer); super.onDetachedFromWindow() }

    internal fun refresh() {
        fun set(view: TextView, text: String?) {
            if (view.text.toString() != text.orEmpty()) view.text = text.orEmpty()
            view.visibility = if (text.isNullOrEmpty()) View.GONE else View.VISIBLE
        }
        val locked = Hardware.isLocked(context)   // as a screen saver it also shows then, to anybody
        set(alarm, Alarms.next(context)?.let {
            val time = DateUtils.formatDateTime(context, it.at, DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_SHOW_WEEKDAY or DateUtils.FORMAT_ABBREV_WEEKDAY)
            context.getString(R.string.standby_next, listOf(time, if (locked) "" else it.label).filter { part -> part.isNotEmpty() }.joinToString(" · "))
        })
        set(connection, context.getString(GadgetService.stateLabel(DeviceBridge.current?.connection?.optString("state") ?: GadgetService.lastState)))
        set(microphone, when {
            CallSession.isLive() -> context.getString(R.string.standby_call)
            WakeWord.sign() == WakeWord.Sign.LISTENING -> context.getString(R.string.wake_listening)
            else -> null
        })
        val card = if (locked) null else LastCard.current(context)
        set(title, card?.title); set(body, card?.text)
        place()
    }

    private fun place(minute: Long = System.currentTimeMillis() / 60_000) {
        val edge = context.dp(EDGE_DP)
        // The portrait fills the screen now; the column lives in the bottom
        // band and still wanders a little within it every minute.
        val bandTop = maxOf(edge, height * 3 / 5)
        column.translationX = (edge + wander(minute, 7, width - column.width - 2 * edge)).toFloat()
        column.translationY = (bandTop + wander(minute, 11, height - column.height - edge - bandTop)).toFloat()
    }

    companion object {
        private const val EDGE_DP = 24
        private const val BLINK_SHUT_MS = 150L
        private const val BLINK_EVERY_MS = 3000L
        private const val BLINK_SPREAD_MS = 2000L

        /** Where it is at [minute] within [room]: to the far end in [steps] minutes, and back. */
        internal fun wander(minute: Long, steps: Int, room: Int): Int {
            val at = (minute % (2 * steps)).toInt()
            return maxOf(0, room) * (if (at <= steps) at else 2 * steps - at) / steps
        }
    }
}

/** The standby screen from the home page. Any press ends it. */
class StandbyActivity : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(StandbyView(this))
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideBars()
    }

    private fun hideBars() {
        if (Build.VERSION.SDK_INT >= 30) window.insetsController?.hide(android.view.WindowInsets.Type.systemBars())
        else @Suppress("DEPRECATION") run {
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
        }
    }

    /** On the release, so that it does not reach the screen below. The volume stays the volume. */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode in listOf(KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_MUTE)) return super.dispatchKeyEvent(event)
        if (event.action == KeyEvent.ACTION_UP) finish()
        return true
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_UP) finish()
        return true
    }
}

/** The same as Android's screen saver. */
class StandbyDream : DreamService() {
    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        isInteractive = false
        isFullscreen = true
        setContentView(StandbyView(this))
    }
}
