package ai.muse.gadgeteverywhere

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.graphics.drawable.GradientDrawable
import android.media.MediaPlayer
import android.net.Uri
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
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextClock
import android.widget.TextView
import ai.muse.gadgeteverywhere.Ui.dp
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.Locale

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

/**
 * The standby screen: the clock and date large at the top, Muse's avatar clips playing in the middle on
 * black, and the alarm, microphone, card and connection lines at the bottom. She simply stands there in
 * the idle clip, looping; a state clip takes over only while it applies, following what she is doing
 * where the app tells it: recording a wake note (or listening in a call) shows the listening clip,
 * thinking in a call the typing one, and her speaking — in a call, or a reply on its way out — the
 * happy one, and then she settles back on idle. In the standby screen (not the screen saver) a
 * tap on her answers with the happy clip and a speech bubble for a few seconds, and two small
 * buttons in the top-right corner let him send Muse a photo from here: one opens a live
 * preview of the lens the other one names, so the photo can be framed before it is taken.
 * Everything wanders a little every minute, so that nothing burns into the display.
 */
class StandbyView(context: Context) : FrameLayout(context) {
    /** Set by [StandbyActivity]: a tap there is a touch she answers. In the screen saver a touch wakes the system instead, so it stays off. */
    var interactive = false

    private val video = TextureView(context).apply { isOpaque = true; contentDescription = null }
    private var player: MediaPlayer? = null
    private var surface: Surface? = null
    private var playToken = 0
    private var failedInRow = 0
    private var wantedClip = IDLE
    private var currentClip = -1
    private var pokeUntil = 0L
    private var pokeCount = 0
    private var videoSide = 0
    private var videoLeft = 0
    private var videoTop = 0

    private val bubble = TextView(context).apply {
        textSize = 16f
        setTextColor(android.graphics.Color.rgb(34, 34, 34))
        setPadding(context.dp(16), context.dp(10), context.dp(16), context.dp(10))
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = context.dp(18).toFloat()
            setColor(android.graphics.Color.WHITE)
        }
        visibility = View.GONE
        contentDescription = null
    }

    /**
     * Two small dark buttons in the top-right corner: take a photo for Muse, and
     * choose the lens it uses. They are hers to tap like the rest of her, so they
     * live only where a tap is a touch she answers ([interactive]); in the screen
     * saver they are not shown at all. A tap on a button never reaches [poke].
     */
    private val cameraCluster = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val cameraButton = TextView(context).apply {
        text = "📷"
        textSize = 22f
        gravity = android.view.Gravity.CENTER
        contentDescription = "拍照給 Muse 看"
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(android.graphics.Color.argb(150, 26, 26, 26))
        }
        isClickable = true
        isFocusable = true
        setOnClickListener { onCameraTap() }
    }
    private val facingButton = TextView(context).apply {
        textSize = 12f
        setTextColor(android.graphics.Color.rgb(200, 200, 200))
        gravity = android.view.Gravity.CENTER
        contentDescription = "切換前後鏡頭"
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = context.dp(14).toFloat()
            setColor(android.graphics.Color.argb(150, 26, 26, 26))
        }
        isClickable = true
        isFocusable = true
        setOnClickListener { onFacingTap() }
    }
    private var cameraBusy = false

    /**
     * The framing step the camera button opens: a live preview of the chosen
     * lens on black, with a shutter, the lens switch and a way back out. It
     * covers the standby while it is up, swallows the taps that would answer
     * as a poke, and closes itself after a while untouched, so the preview's
     * bright picture never sits on the display. Read by [StandbyActivity]:
     * while this is open a long press is swallowed too, instead of ending the
     * standby mid-framing.
     */
    internal var previewOpen = false
        private set
    private var preview: StandbyCamera.Preview? = null
    private val previewView = TextureView(context).apply { isOpaque = true; contentDescription = null }
    private val previewBar = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = android.view.Gravity.CENTER
        setBackgroundColor(android.graphics.Color.BLACK)
    }
    private fun previewButton(text: String, size: Float, description: String, action: () -> Unit) = TextView(context).apply {
        this.text = text
        textSize = size
        gravity = android.view.Gravity.CENTER
        contentDescription = description
        setTextColor(android.graphics.Color.rgb(230, 230, 230))
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(android.graphics.Color.argb(170, 38, 38, 38))
        }
        isClickable = true
        isFocusable = true
        setOnClickListener { action() }
    }
    private val previewCancel = previewButton("✕", 20f, "取消拍照") { closePreview() }
    private val previewShutter = previewButton("📷", 30f, "拍照") { onShutterTap() }
    private val previewFacing = previewButton("", 13f, "切換前後鏡頭") { onPreviewFacingTap() }
    private val previewBox = FrameLayout(context).apply {
        setBackgroundColor(android.graphics.Color.BLACK)
        visibility = View.GONE
    }
    private val previewTimeout = Runnable { closePreview() }

    private val topColumn = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val clock = TextClock(context).apply { tag = "standby_clock"; setTextColor(context.getColor(R.color.ink)); includeFontPadding = false }
    private val date = TextClock(context).apply {
        val pattern = DateFormat.getBestDateTimePattern(Locale.getDefault(), "EEEEMMMMd")
        format12Hour = pattern; format24Hour = pattern
        textSize = 15f; setTextColor(context.getColor(R.color.ink_dim)); tag = "standby_date"; includeFontPadding = false
    }
    private val bottomColumn = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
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
    private val pokeEnd = Runnable { bubble.visibility = View.GONE; evaluate() }
    private val statusEnd = Runnable { bubble.visibility = View.GONE }

    private val surfaceListener = object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
            surface = Surface(texture)
            ensurePlayer()
            playClip(wantedClip, force = true)
        }
        override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) = Unit
        override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
            releasePlayer()
            surface?.release(); surface = null
            return true
        }
        override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit
    }

    init {
        setBackgroundColor(android.graphics.Color.BLACK)
        topColumn.addView(clock); topColumn.addView(date)
        for (view in listOf(alarm, microphone, title, body, connection)) bottomColumn.addView(view)
        title.setPadding(0, context.dp(20), 0, 0)
        video.surfaceTextureListener = surfaceListener
        cameraCluster.addView(cameraButton, LinearLayout.LayoutParams(context.dp(48), context.dp(48)))
        cameraCluster.addView(facingButton, LinearLayout.LayoutParams(context.dp(48), context.dp(32)).apply { topMargin = context.dp(8) })
        facingButton.text = if (StandbyCamera.frontSelected(context)) "前鏡" else "後鏡"
        cameraCluster.visibility = View.GONE   // until onAttachedToWindow knows a tap here is answered
        previewBar.addView(previewCancel, LinearLayout.LayoutParams(context.dp(52), context.dp(52)))
        previewBar.addView(previewShutter, LinearLayout.LayoutParams(context.dp(72), context.dp(72)).apply { leftMargin = context.dp(28); rightMargin = context.dp(28) })
        previewBar.addView(previewFacing, LinearLayout.LayoutParams(context.dp(52), context.dp(52)))
        previewFacing.text = facingButton.text
        previewBox.addView(previewView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        previewBox.addView(previewBar, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, context.dp(96), android.view.Gravity.BOTTOM))
        addView(video, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        addView(topColumn, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        addView(bottomColumn, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        addView(cameraCluster, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        addView(previewBox, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(bubble, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
    }

    // ---- The clips ----

    private fun ensurePlayer() {
        if (player == null) player = MediaPlayer()
    }

    private fun releasePlayer() {
        playToken++
        try { player?.stop() } catch (_: Exception) { }
        player?.release(); player = null
        currentClip = -1
    }

    /** Plays [index] on the video layer, looping until the next one takes over. Without a surface yet it only remembers the wish. */
    private fun playClip(index: Int, force: Boolean = false) {
        wantedClip = index
        if (!force && index == currentClip) return
        val mp = player ?: return
        val surf = surface ?: return
        val token = ++playToken
        try {
            mp.reset()
            openInto(mp, CLIPS[index])
            mp.setSurface(surf)
            mp.isLooping = true
            mp.setOnPreparedListener { if (token == playToken) { failedInRow = 0; it.start() } }
            mp.setOnErrorListener { _, _, _ -> if (token == playToken) clipFailed(); true }
            mp.prepareAsync()
            currentClip = index
        } catch (_: Exception) {
            clipFailed()
        }
    }

    /** One broken clip must not black the screen: try the next, and give up only when every one failed. */
    private fun clipFailed() {
        failedInRow++
        if (failedInRow < CLIPS.size) playClip((wantedClip + 1) % CLIPS.size, force = true)
    }

    private fun openInto(mp: MediaPlayer, asset: String) {
        try {
            context.assets.openFd(asset).use { fd -> mp.setDataSource(fd.fileDescriptor, fd.startOffset, fd.length) }
        } catch (_: Exception) {
            // An asset stored compressed has no file descriptor; a plain copy in the cache plays the same.
            val out = File(context.cacheDir, asset.replace('/', '_'))
            if (!out.exists() || out.length() == 0L) context.assets.open(asset).use { input -> FileOutputStream(out).use { input.copyTo(it) } }
            mp.setDataSource(out.absolutePath)
        }
    }

    /**
     * Which clip belongs to this moment. A tap counts first, then a call or a wake note as [CallSession]
     * tells it — a note is recorded with the session at "connecting" the whole time, a call walks through
     * listening, thinking and speaking — then a reply on its way out, and otherwise simply idle.
     */
    private fun evaluate() {
        val live = CallSession.isLive()
        val target = when {
            SystemClock.elapsedRealtime() < pokeUntil -> HAPPY
            live && CallSession.state == "speaking" -> HAPPY
            live && CallSession.state == "thinking" -> TYPING
            live && (CallSession.state == "listening" || CallSession.state == "connecting") -> BUBBLE
            GadgetService.playbackOn -> HAPPY
            else -> IDLE
        }
        playClip(target)
    }

    /** A tap on her: the happy clip and a bubble with a line of hers, for a few seconds, then back to what was. */
    private fun poke() {
        pokeUntil = SystemClock.elapsedRealtime() + POKE_MS
        bubble.text = PHRASES[pokeCount % PHRASES.size]; pokeCount++
        positionBubble()
        bubble.visibility = View.VISIBLE
        removeCallbacks(pokeEnd); removeCallbacks(statusEnd); postDelayed(pokeEnd, POKE_MS)
        evaluate()
    }

    /** The bubble as a status line for the camera below: same face, fixed words, its own timer. */
    private fun showStatus(text: String, ms: Long) {
        bubble.text = text
        positionBubble()
        bubble.visibility = View.VISIBLE
        removeCallbacks(pokeEnd); removeCallbacks(statusEnd)
        postDelayed(statusEnd, ms)
    }

    /** The lens button: the other lens from the one the camera button used last, and the button says which it is now. */
    private fun onFacingTap() {
        if (!interactive) return
        val front = !StandbyCamera.frontSelected(context)
        StandbyCamera.setFrontSelected(context, front)
        facingButton.text = if (front) "前鏡" else "後鏡"
        previewFacing.text = facingButton.text
        showStatus(if (front) "換成前鏡頭" else "換成後鏡頭", 2_000)
    }

    /**
     * The camera button: it opens the preview below, so the photo can be
     * framed before it is taken — a blind photo was the complaint. Without the
     * camera permission there is nothing to grant it from here, so the visible
     * camera screen opens instead: it asks, and takes its photo there.
     */
    private fun onCameraTap() {
        if (!interactive || cameraBusy || previewOpen) return
        if (context.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            showStatus("先去相機畫面授權", 3_000)
            try { context.startActivity(Intent(context, CameraActivity::class.java)) } catch (_: Exception) { }
            return
        }
        openPreview()
    }

    /** The preview over the standby: the chosen lens live, the clock left alone above it, a fresh idle timer. */
    private fun openPreview() {
        previewOpen = true
        cameraCluster.visibility = View.GONE
        bubble.visibility = View.GONE
        removeCallbacks(pokeEnd); removeCallbacks(statusEnd)
        previewBox.visibility = View.VISIBLE
        startPreview()
        restartPreviewTimeout()
    }

    private fun startPreview() {
        preview?.close()
        val showing = StandbyCamera.Preview(context)
        preview = showing
        showing.show(previewView, StandbyCamera.frontSelected(context), display?.rotation ?: Surface.ROTATION_0) {
            if (preview === showing && previewOpen) {
                closePreview()
                showStatus("相機開啟失敗", 3_000)
            }
        }
    }

    /** The lens switch inside the preview: the same shared choice, and the live picture changes over. */
    private fun onPreviewFacingTap() {
        if (!previewOpen) return
        onFacingTap()
        startPreview()
        restartPreviewTimeout()
    }

    /** The shutter: take the framed photo, leave the preview, and send it on its way. */
    private fun onShutterTap() {
        val showing = preview ?: return
        if (!previewOpen || cameraBusy) return
        cameraBusy = true
        previewShutter.isEnabled = false
        removeCallbacks(previewTimeout)
        showing.capture { file, _ ->
            previewShutter.isEnabled = true
            if (!previewOpen) { cameraBusy = false; return@capture }   // cancelled or timed out meanwhile
            closePreview()
            if (file == null) {
                cameraBusy = false
                showStatus("拍照失敗", 3_000)
            } else sendPhoto(file)
        }
    }

    /** Back to the standby, camera released, nothing taken and nothing sent. */
    private fun closePreview() {
        if (!previewOpen) return
        previewOpen = false
        removeCallbacks(previewTimeout)
        preview?.close()
        preview = null
        previewBox.visibility = View.GONE
        if (interactive) cameraCluster.visibility = View.VISIBLE
    }

    private fun restartPreviewTimeout() {
        removeCallbacks(previewTimeout)
        postDelayed(previewTimeout, PREVIEW_TIMEOUT_MS)
    }

    /**
     * A taken photo, sent to Muse with a fixed line asking her to say what
     * she sees. Her answer comes back through the chat as it always does; the
     * bubble only reports the errand itself.
     */
    private fun sendPhoto(file: File) {
        showStatus("傳給 Muse 看…", 8_000)
        Thread {
            val prepared = try { ImagePrep.forMuse(context, Uri.fromFile(file)) } catch (_: Exception) { null }
            post {
                if (prepared == null) {
                    cameraBusy = false
                    showStatus("照片處理失敗", 3_000)
                } else ChatClient.send(context, PHOTO_ASK, prepared.first, prepared.second) { result ->
                    cameraBusy = false
                    showStatus(if (result.optBoolean("ok")) "傳好了，等 Muse 回覆" else "傳送失敗", 4_000)
                }
            }
        }.start()
    }

    private fun positionBubble() {
        if (width == 0 || videoSide == 0) return
        bubble.measure(MeasureSpec.makeMeasureSpec(width * 3 / 4, MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
        val bw = bubble.measuredWidth; val bh = bubble.measuredHeight
        val cx = videoLeft + videoSide / 2
        var by = videoTop - bh - context.dp(8)
        if (by < topColumn.bottom + context.dp(4)) by = videoTop + context.dp(8)   // no room above her: inside the top of the picture
        bubble.layout(cx - bw / 2, by, cx + bw / 2, by + bh)
        bubble.translationX = video.translationX; bubble.translationY = video.translationY
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!interactive) return false
        if (previewOpen) return true   // framing is not a poke: the preview's own buttons take the taps meant for them
        if (event.actionMasked == MotionEvent.ACTION_UP && event.eventTime - event.downTime < LONG_PRESS_MS) poke()
        return true
    }

    // ---- Layout: clock at the top, the picture in the middle, the lines at the bottom ----

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec); val h = MeasureSpec.getSize(heightMeasureSpec)
        val edge = context.dp(EDGE_DP)
        // The time stays on one line, smaller where it would not fit: in Chinese 上午 comes before it.
        clockPaint.set(clock.paint); clockPaint.textSize = minOf(w, h) * 0.11f
        val wide = clockPaint.measureText(clock.text.toString()); val room = w * 3 / 4f
        val side = if (wide > room) clockPaint.textSize * room / wide * 0.98f else clockPaint.textSize
        if (clock.textSize != side) clock.setTextSize(TypedValue.COMPLEX_UNIT_PX, side)
        topColumn.measure(MeasureSpec.makeMeasureSpec(w - 2 * edge, MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
        // As many lines of the card as the height allows, with a real picture left between the two columns.
        for (lines in 4 downTo 1) {
            if (body.maxLines != lines) body.maxLines = lines
            bottomColumn.measure(MeasureSpec.makeMeasureSpec(w * 3 / 4, MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            if (h - topColumn.measuredHeight - bottomColumn.measuredHeight - 3 * edge >= context.dp(160)) break
        }
        videoSide = minOf(w - 2 * edge, h - topColumn.measuredHeight - bottomColumn.measuredHeight - 3 * edge).coerceAtLeast(0)
        video.measure(MeasureSpec.makeMeasureSpec(videoSide, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(videoSide, MeasureSpec.EXACTLY))
        cameraCluster.measure(MeasureSpec.makeMeasureSpec(w - 2 * edge, MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
        previewBox.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY))
        setMeasuredDimension(w, h)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        val edge = context.dp(EDGE_DP)
        topColumn.layout(0, edge, topColumn.measuredWidth, edge + topColumn.measuredHeight)
        val midTop = edge + topColumn.measuredHeight + context.dp(8)
        val midBottom = height - edge - bottomColumn.measuredHeight - context.dp(8)
        videoLeft = (width - videoSide) / 2
        videoTop = midTop + maxOf(0, (midBottom - midTop - videoSide) / 2)
        video.layout(videoLeft, videoTop, videoLeft + videoSide, videoTop + videoSide)
        bottomColumn.layout(0, height - edge - bottomColumn.measuredHeight, bottomColumn.measuredWidth, height - edge)
        cameraCluster.layout(width - edge - cameraCluster.measuredWidth, edge, width - edge, edge + cameraCluster.measuredHeight)
        previewBox.layout(0, 0, width, height)   // no wandering: a framing picture must hold still
        if (bubble.visibility == View.VISIBLE) positionBubble()
        place()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        cameraCluster.visibility = if (interactive) View.VISIBLE else View.GONE
        WakeWord.observe(observer); CallSession.observe(observer)
        tick.run()
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(tick); removeCallbacks(pokeEnd); removeCallbacks(statusEnd); removeCallbacks(previewTimeout)
        preview?.close(); preview = null
        releasePlayer()
        WakeWord.unobserve(observer); CallSession.unobserve(observer)
        super.onDetachedFromWindow()
    }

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
        evaluate()
        place()
    }

    private fun place(minute: Long = System.currentTimeMillis() / 60_000) {
        val edge = context.dp(EDGE_DP)
        // Every group wanders a little within its own band every minute, the picture too: its bright
        // square must not sit on the same pixels all night.
        topColumn.translationX = (edge + wander(minute, 7, width - topColumn.width - 2 * edge)).toFloat()
        topColumn.translationY = wander(minute, 13, context.dp(6)).toFloat()
        val vx = wander(minute, 9, context.dp(12)) - context.dp(6)
        val vy = wander(minute, 11, context.dp(12)) - context.dp(6)
        video.translationX = vx.toFloat(); video.translationY = vy.toFloat()
        bubble.translationX = vx.toFloat(); bubble.translationY = vy.toFloat()
        bottomColumn.translationX = (edge + wander(minute, 7, width - bottomColumn.width - 2 * edge)).toFloat()
        bottomColumn.translationY = -wander(minute, 11, context.dp(6)).toFloat()
        // The buttons wander too, a smaller step: they are tapped, but they must not burn in either.
        cameraCluster.translationX = (-wander(minute, 9, context.dp(8)) + context.dp(4)).toFloat()
        cameraCluster.translationY = wander(minute, 11, context.dp(6)).toFloat()
    }

    companion object {
        private const val EDGE_DP = 24
        private const val POKE_MS = 3_000L
        /** The preview closes itself after this long untouched: a bright camera picture must not sit on the display. */
        private const val PREVIEW_TIMEOUT_MS = 30_000L
        internal const val LONG_PRESS_MS = 700L

        private const val IDLE = 0
        private const val TYPING = 1
        private const val HAPPY = 2
        private const val BUBBLE = 3
        private val CLIPS = listOf("avatar/idle.mp4", "avatar/typing.mp4", "avatar/happy.mp4", "avatar/bubble.mp4")
        private val PHRASES = listOf("我在聽喔！", "隨時為你效勞～", "今天過得好嗎？", "需要我幫忙嗎？")
        /** What every standby photo says for itself; Muse's answer comes back through the chat. */
        private const val PHOTO_ASK = "這是小帆用小小機拍給妳看的，請描述妳看到了什麼"

        /** Where it is at [minute] within [room]: to the far end in [steps] minutes, and back. */
        internal fun wander(minute: Long, steps: Int, room: Int): Int {
            val at = (minute % (2 * steps)).toInt()
            return maxOf(0, room) * (if (at <= steps) at else 2 * steps - at) / steps
        }
    }
}

/** The standby screen from the home page. A tap on her answers; a long press, or any key, ends it. */
class StandbyActivity : Activity() {
    private var standby: StandbyView? = null
    private var downAt = 0L

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val view = StandbyView(this).apply { interactive = true }
        standby = view
        setContentView(view)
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

    /** A tap goes to her (see [StandbyView]); only a long press ends the standby this way — except while the camera preview is open, when a long press is swallowed so framing cannot end the standby by accident. */
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> downAt = event.eventTime
            MotionEvent.ACTION_UP -> if (event.eventTime - downAt >= StandbyView.LONG_PRESS_MS) {
                if (standby?.previewOpen == true) return true
                finish(); return true
            }
        }
        return super.dispatchTouchEvent(event)
    }
}

/** The same as Android's screen saver. A touch there wakes the system, as it always has. */
class StandbyDream : DreamService() {
    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        isInteractive = false
        isFullscreen = true
        setContentView(StandbyView(this))
    }
}
