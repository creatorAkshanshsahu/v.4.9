package com.aktv.app

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.BitmapShader
import android.graphics.Bitmap
import android.graphics.PorterDuff
import android.graphics.drawable.Drawable
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.SoundPool
import android.os.Bundle
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout

/**
 * Cold starts play the entrance; warm returns go straight to the shelf. Pure, so the rule itself
 * is unit-tested.
 */
internal object IntroPolicy {
    const val WARM_WINDOW_MS = 15 * 60_000L
    fun shouldPlay(lastLaunchMs: Long, nowMs: Long): Boolean =
        lastLaunchMs <= 0 || nowMs - lastLaunchMs >= WARM_WINDOW_MS
}

/** The boot script the entrance types out. Pure, so the copy and its timing are unit-tested. */
internal object CyberBoot {
    val LINES = listOf(
        "> STREAMR//OS  COLD BOOT",
        "> LINKING LIVE NODES ............ OK",
        "> DECRYPTING STREAM KEYS ........ OK",
        "> SYNCING MOVIES + SERIES ....... OK",
        "> OPERATOR ....... AKSHANSH SAHU",
        "> NEURAL INTERFACE .......... ONLINE"
    )
    private const val FIRST = 0.02f
    private const val STAGGER = 0.07f
    private const val TYPE = 0.065f

    /** How many characters of line [index] are visible at entrance [progress] (0..1). */
    fun typed(index: Int, progress: Float): Int {
        val line = LINES.getOrNull(index) ?: return 0
        val t = ((progress - (FIRST + index * STAGGER)) / TYPE).coerceIn(0f, 1f)
        return (line.length * t).toInt()
    }
}

/**
 * STREAMR cyberpunk entrance (~4.4 s): a code-drawn boot sequence - terminal lines typing, a synthwave
 * grid rolling in, the logo and wordmark (with the "BY AKSHANSH SAHU" credit) glitching into place,
 * a segmented sync bar, and a scan-collapse exit. Skippable by any key or tap; the lower edge toggles
 * the sound sting; reduced-motion devices skip straight to the shelf.
 */
class AkIntroView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : FrameLayout(context, attrs) {
    var onReveal: (() -> Unit)? = null
    var onDone: (() -> Unit)? = null

    private val dp get() = resources.displayMetrics.density
    private val iconMark: Drawable? = runCatching { context.getDrawable(R.drawable.streamr_icon_fg_vector) }.getOrNull()
    private val rajdhani: Typeface? = runCatching { androidx.core.content.res.ResourcesCompat.getFont(context, R.font.rajdhani_bold) }.getOrNull()
    private val soraBold: Typeface? = runCatching { androidx.core.content.res.ResourcesCompat.getFont(context, R.font.sora_bold) }.getOrNull()

    private val ink = Paint()
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val scanPaint = Paint()
    private val termPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.MONOSPACE; color = Accent.BRAND_LIGHT }
    private val hudPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Accent.ACID; style = Paint.Style.STROKE; strokeCap = Paint.Cap.SQUARE }
    private val segPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Accent.DIM; textAlign = Paint.Align.CENTER }
    private val ghostPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val flashPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    private val markRect = RectF()
    private val wordRect = RectF()
    private val soundTarget = RectF()

    // Kept named `progress` for BrandPreviewTest deterministic frame capture.
    private var progress = 0f
    private var revealed = false
    private var finished = false
    private var detached = false

    private var soundEnabled = context.getSharedPreferences("aktv", Context.MODE_PRIVATE)
        .getBoolean("intro_sound_enabled", true)
    private var soundPool: SoundPool? = null
    private var soundId = 0
    private var soundLoaded = false

    private val aperturePath = android.graphics.Path()
    private val ribbonTop = android.graphics.Path()
    private val ribbonMid = android.graphics.Path()
    private val ribbonBot = android.graphics.Path()
    private val ribbonLeft = android.graphics.Path()
    private val ribbonRight = android.graphics.Path()

    private val animator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 1480L
        interpolator = android.view.animation.DecelerateInterpolator(1.5f)
        addUpdateListener {
            progress = it.animatedValue as Float
            if (it.currentPlayTime >= 1120L) reveal()
            invalidate()
        }
        addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) { if (!detached) finish() }
        })
    }

    init {
        setWillNotDraw(false)
        setBackgroundColor(Color.BLACK)
        isClickable = true
        isFocusable = true
        updateAccessibilityLabel()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val step = maxOf(2, (3 * dp).toInt())
        val bmp = Bitmap.createBitmap(1, step, Bitmap.Config.ARGB_8888).apply { setPixel(0, 0, Color.argb(60, 0, 0, 0)) }
        scanPaint.shader = BitmapShader(bmp, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
    }

    private fun updateAccessibilityLabel() {
        contentDescription = "STREAMR boot sequence. Sound ${if (soundEnabled) "on" else "off"}. Tap the lower edge to toggle sound; activate elsewhere to skip."
    }

    fun start() {
        if (finished || animator.isStarted) return
        detached = false
        if (!ValueAnimator.areAnimatorsEnabled()) { finish(); return }
        animator.start()
        prepareSound()
    }

    fun skip() = finish()

    private fun prepareSound() {
        if (!soundEnabled || soundPool != null) return
        try {
            val pool = SoundPool.Builder().setMaxStreams(1).setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()).build()
            soundPool = pool
            pool.setOnLoadCompleteListener { ready, id, status ->
                if (status == 0 && id == soundId && !finished && !detached) { soundLoaded = true; playSting(ready) }
            }
            soundId = pool.load(context, R.raw.aktv_intro_sting, 1)
        } catch (_: RuntimeException) { releaseSound() }
    }

    private fun playSting(pool: SoundPool? = soundPool) {
        if (!soundEnabled || finished || detached || !soundLoaded) return
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        if (audio.ringerMode == AudioManager.RINGER_MODE_SILENT || audio.getStreamVolume(AudioManager.STREAM_MUSIC) <= 0) return
        runCatching { pool?.play(soundId, 0.9f, 0.9f, 1, 0, 1f) }
    }

    private fun releaseSound() {
        val pool = soundPool
        soundPool = null; soundLoaded = false; soundId = 0
        runCatching { pool?.release() }
    }

    private fun toggleSound() {
        soundEnabled = !soundEnabled
        context.getSharedPreferences("aktv", Context.MODE_PRIVATE).edit().putBoolean("intro_sound_enabled", soundEnabled).apply()
        if (soundEnabled) prepareSound() else releaseSound()
        updateAccessibilityLabel()
        sendAccessibilityEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        invalidate()
    }

    private fun reveal() {
        if (!revealed && !detached) { revealed = true; onReveal?.invoke() }
    }

    private fun finish() {
        if (finished || detached) return
        finished = true
        animator.cancel()
        releaseSound()
        reveal()
        onDone?.invoke()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.action) {
            MotionEvent.ACTION_DOWN -> return true
            MotionEvent.ACTION_UP -> {
                if (soundTarget.contains(event.x, event.y)) { super.performClick(); toggleSound() } else performClick()
                return true
            }
            MotionEvent.ACTION_CANCEL -> return true
        }
        return true
    }

    override fun performClick(): Boolean { super.performClick(); skip(); return true }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.isLongClickable = true
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_LONG_CLICK)
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        if (action == AccessibilityNodeInfo.ACTION_LONG_CLICK) { toggleSound(); return true }
        return super.performAccessibilityAction(action, arguments)
    }

    override fun onDetachedFromWindow() {
        detached = true
        animator.cancel()
        releaseSound()
        super.onDetachedFromWindow()
    }

    private fun window(from: Float, to: Float) = ((progress - from) / (to - from)).coerceIn(0f, 1f)

    /** Draws [d] with an RGB-split glitch whose strength is [glitch] (0 = clean). Deterministic per frame. */
    private fun drawGlitched(canvas: Canvas, d: Drawable, r: RectF, alpha: Int, glitch: Float, seed: Int) {
        val rnd = java.util.Random(seed.toLong())
        val amp = glitch * 10f * dp
        if (glitch > 0.02f) {
            for ((colour, dir) in listOf(Accent.BRAND_LIGHT to -1f, Accent.BRAND to 1f)) {
                d.setColorFilter(android.graphics.PorterDuffColorFilter(colour, PorterDuff.Mode.SRC_IN))
                d.alpha = (alpha * 0.55f * glitch).toInt()
                val dx = dir * amp * (0.6f + rnd.nextFloat() * 0.6f)
                d.setBounds((r.left + dx).toInt(), r.top.toInt(), (r.right + dx).toInt(), r.bottom.toInt()); d.draw(canvas)
            }
            d.colorFilter = null
        }
        d.alpha = alpha
        if (glitch > 0.05f) {
            // Slice the art into bands and knock a few sideways.
            val bands = 7
            val bh = r.height() / bands
            for (b in 0 until bands) {
                val shift = if (rnd.nextFloat() < 0.45f) (rnd.nextFloat() - 0.5f) * amp * 2.2f else 0f
                canvas.save()
                canvas.clipRect(r.left - amp * 2, r.top + b * bh, r.right + amp * 2, r.top + (b + 1) * bh)
                d.setBounds((r.left + shift).toInt(), r.top.toInt(), (r.right + shift).toInt(), r.bottom.toInt()); d.draw(canvas)
                canvas.restore()
            }
        } else {
            d.setBounds(r.left.toInt(), r.top.toInt(), r.right.toInt(), r.bottom.toInt()); d.draw(canvas)
        }
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val exit = window(0.84f, 1f)
        val a = (1f - exit).coerceIn(0f, 1f)
        val alpha = (255 * a).toInt()
        val cx = w / 2f; val cy = h / 2f

        // Deep Midnight Obsidian backdrop (#05070D)
        ink.color = Color.argb(alpha, 5, 7, 13)
        canvas.drawRect(0f, 0f, w, h, ink)

        // Subtle optical zoom reveal at exit
        val zoom = 1f + exit * 0.16f
        canvas.save()
        canvas.scale(zoom, zoom, cx, cy)

        val short = h < 420 * dp
        val markCy = h * (if (short) 0.33f else 0.35f)

        // Atmospheric Electric Cobalt + Ice Cyan radial spotlight
        val spotIn = window(0.02f, 0.48f)
        val spotR = maxOf(w, h) * (0.28f + 0.34f * spotIn)
        glowPaint.shader = RadialGradient(
            cx, markCy, maxOf(1f, spotR),
            intArrayOf(
                Color.argb((alpha * 0.52f * spotIn).toInt(), 37, 99, 235),
                Color.argb((alpha * 0.24f * spotIn).toInt(), 56, 189, 248),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.44f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w, h, glowPaint)

        // Expanding concentric orbital iris rings + counter-rotating aperture arcs
        val ringIn = window(0.04f, 0.62f)
        if (ringIn > 0f) {
            val baseR = minOf(w, h) * (if (short) 0.16f else 0.18f) * (0.72f + 0.28f * ringIn)
            hudPaint.shader = null
            hudPaint.style = Paint.Style.STROKE
            hudPaint.strokeCap = Paint.Cap.ROUND

            // Outer Cobalt Halo Arcs
            val outerR = baseR * 1.24f
            val sweep = 135f * minOf(1f, ringIn * 1.3f)
            val rotA = -60f + progress * 150f
            hudPaint.strokeWidth = 2.0f * dp
            hudPaint.color = Ui.alpha(0xFF2563EB.toInt(), (0.68f * a * ringIn).coerceIn(0f, 1f))
            ribbonLeft.reset()
            ribbonLeft.addArc(cx - outerR, markCy - outerR, cx + outerR, markCy + outerR, rotA, sweep)
            canvas.drawPath(ribbonLeft, hudPaint)

            hudPaint.color = Ui.alpha(0xFF38BDF8.toInt(), (0.78f * a * ringIn).coerceIn(0f, 1f))
            ribbonRight.reset()
            ribbonRight.addArc(cx - outerR, markCy - outerR, cx + outerR, markCy + outerR, rotA + 180f, sweep)
            canvas.drawPath(ribbonRight, hudPaint)

            // Subtle Platinum Gold Precision Inner Ring
            val innerR = baseR * 0.92f
            hudPaint.strokeWidth = 1.1f * dp
            hudPaint.color = Ui.alpha(0xFFFDE68A.toInt(), (0.36f * a * ringIn).coerceIn(0f, 1f))
            canvas.drawCircle(cx, markCy, innerR, hudPaint)

            // Anamorphic Cyan-Platinum Horizontal Light Sweep
            val flareSweep = window(0.28f, 0.78f)
            if (flareSweep > 0.02f) {
                val halfFlare = (w * 0.44f) * flareSweep
                val flareAlpha = (alpha * 0.50f * (1f - flareSweep * 0.65f)).toInt().coerceIn(0, 255)
                flashPaint.shader = android.graphics.LinearGradient(
                    cx - halfFlare, markCy, cx + halfFlare, markCy,
                    intArrayOf(Color.TRANSPARENT, Color.argb(flareAlpha, 56, 189, 248), Color.argb(flareAlpha, 224, 242, 254), Color.argb(flareAlpha, 56, 189, 248), Color.TRANSPARENT),
                    null, Shader.TileMode.CLAMP
                )
                canvas.drawRect(cx - halfFlare, markCy - 1.3f * dp, cx + halfFlare, markCy + 1.3f * dp, flashPaint)
                flashPaint.shader = null
            }
        }

        // Centered Orbital Prism Crest springing cleanly into focus
        val markIn = window(0.18f, 0.54f)
        val markSide = minOf(w, h) * (if (short) 0.30f else 0.32f) * (0.82f + 0.18f * markIn)
        markRect.set(cx - markSide / 2, markCy - markSide / 2, cx + markSide / 2, markCy + markSide / 2)
        iconMark?.let {
            if (markIn > 0f) {
                it.colorFilter = null
                it.alpha = (alpha * minOf(1f, markIn * 1.5f)).toInt()
                it.setBounds(markRect.left.toInt(), markRect.top.toInt(), markRect.right.toInt(), markRect.bottom.toInt())
                it.draw(canvas)
            }
        }

        // Luminous Wordmark + Cyan-Cobalt-Gold Rule + "BY AKSHANSH SAHU"
        val wordIn = window(0.34f, 0.66f)
        if (wordIn > 0f) {
            val wordAlpha = (alpha * minOf(1f, wordIn * 1.6f)).toInt()
            val wordTop = maxOf(markRect.bottom, h * 0.50f) + 12f * dp
            labelPaint.apply {
                typeface = soraBold ?: rajdhani ?: Typeface.DEFAULT_BOLD
                textSize = (if (short) 28f else 38f) * dp
                textAlign = Paint.Align.CENTER
                letterSpacing = 0.28f - 0.10f * wordIn
                color = 0xFFF8FAFC.toInt()
                this.alpha = wordAlpha
            }
            val titleY = wordTop + labelPaint.textSize
            canvas.drawText("STREAMR", cx, titleY, labelPaint)

            val lineHalf = (82f * dp) * wordIn
            gridPaint.strokeWidth = maxOf(1.5f, 1.6f * dp)
            gridPaint.shader = android.graphics.LinearGradient(
                cx - lineHalf, 0f, cx + lineHalf, 0f,
                intArrayOf(Color.TRANSPARENT, Accent.BRAND, Accent.BRAND_LIGHT, Accent.GOLD, Color.TRANSPARENT),
                null, Shader.TileMode.CLAMP
            )
            gridPaint.alpha = wordAlpha
            canvas.drawLine(cx - lineHalf, titleY + 7f * dp, cx + lineHalf, titleY + 7f * dp, gridPaint)
            gridPaint.shader = null

            labelPaint.apply {
                typeface = soraBold ?: rajdhani ?: Typeface.DEFAULT_BOLD
                textSize = (if (short) 10.5f else 12.5f) * dp
                letterSpacing = 0.26f
                color = Accent.GOLD
                this.alpha = wordAlpha
            }
            canvas.drawText("BY AKSHANSH SAHU", cx, titleY + 24f * dp, labelPaint)
            wordRect.set(cx - 150f * dp, wordTop, cx + 150f * dp, titleY + 30f * dp)
        }
        canvas.restore()
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        val w = width.toFloat(); val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val alpha = (255 * (1f - window(0.84f, 1f))).toInt()
        val cx = w / 2f
        hintPaint.textSize = 10.5f * dp; hintPaint.alpha = (alpha * 0.65f).toInt()
        hintPaint.typeface = rajdhani ?: Typeface.DEFAULT_BOLD
        hintPaint.letterSpacing = 0.14f
        val soundHint = if (soundEnabled) "CINEMA AUDIO ON" else "MUTED"
        canvas.drawText("$soundHint   ·   TAP OR PRESS ANY KEY", cx, h - 22f * dp, hintPaint)
        val half = 120f * dp
        soundTarget.set(cx - half, h - 46f * dp, cx + half, h)
    }
}
