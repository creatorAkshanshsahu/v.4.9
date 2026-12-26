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

        // Pure Velvet Cinema Black backdrop
        ink.color = Color.argb(alpha, 4, 4, 7)
        canvas.drawRect(0f, 0f, w, h, ink)

        // Subtle zoom-through-camera reveal at exit
        val zoom = 1f + exit * 0.18f
        canvas.save()
        canvas.scale(zoom, zoom, cx, cy)

        // Single warm crimson-amber cinema horizon spotlight (zero violet HUD clutter)
        val spotIn = window(0.02f, 0.44f)
        val spotR = maxOf(w, h) * (0.26f + 0.34f * spotIn)
        glowPaint.shader = RadialGradient(
            cx, h * 0.42f, maxOf(1f, spotR),
            intArrayOf(
                Color.argb((alpha * 0.56f * spotIn).toInt(), 229, 9, 20),
                Color.argb((alpha * 0.22f * spotIn).toInt(), 255, 118, 46),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.42f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w, h, glowPaint)

        // Animated Hexagonal Cinema Aperture Frame (pre-allocated Path, 0 GC allocs per frame)
        val short = h < 420 * dp
        val ringIn = window(0.04f, 0.56f)
        val markCy = h * (if (short) 0.33f else 0.35f)
        if (ringIn > 0f) {
            val hexR = minOf(w, h) * (0.14f + 0.11f * ringIn)
            val dx = hexR * 0.866f; val dy = hexR * 0.5f
            aperturePath.reset()
            aperturePath.moveTo(cx, markCy - hexR)
            aperturePath.lineTo(cx + dx, markCy - dy)
            aperturePath.lineTo(cx + dx, markCy + dy)
            aperturePath.lineTo(cx, markCy + hexR)
            aperturePath.lineTo(cx - dx, markCy + dy)
            aperturePath.lineTo(cx - dx, markCy - dy)
            aperturePath.close()
            hudPaint.shader = null
            hudPaint.style = Paint.Style.STROKE
            hudPaint.strokeWidth = 2.2f * dp
            hudPaint.color = Ui.alpha(0xFFE50914.toInt(), (0.52f * (1f - exit) * ringIn).coerceIn(0f, 1f))
            canvas.drawPath(aperturePath, hudPaint)
        }

        // Dual sweeping Netflix-grade crimson ribbon blades converging cleanly onto center crest
        val beamIn = window(0.06f, 0.54f)
        val flareSweep = window(0.38f, 0.78f)
        if (beamIn > 0f) {
            val sW = (if (short) 38f else 48f) * dp * (1f + exit * 0.35f)
            val topY = h * 0.15f
            val botY = h * 0.51f
            val midTopY = (topY + botY) * 0.5f - (6f * dp)
            val midBotY = (topY + botY) * 0.5f + (6f * dp)
            val barH = 12f * dp
            val leftX = cx - sW; val rightX = cx + sW
            val ribbonAlpha = (alpha * minOf(1f, beamIn * 1.6f) * (1f - flareSweep * 0.65f)).toInt().coerceIn(0, 255)

            flashPaint.shader = null
            flashPaint.color = Color.argb(ribbonAlpha, 158, 6, 16)
            val legT = window(0.08f, 0.44f)
            if (legT > 0f) {
                ribbonLeft.reset()
                ribbonLeft.moveTo(leftX, topY)
                ribbonLeft.lineTo(leftX + barH, topY + barH)
                ribbonLeft.lineTo(leftX + barH, (topY + barH) + (midBotY - (topY + barH)) * legT)
                ribbonLeft.lineTo(leftX, topY + (midTopY - topY) * legT)
                ribbonLeft.close()
                canvas.drawPath(ribbonLeft, flashPaint)

                ribbonRight.reset()
                ribbonRight.moveTo(rightX - barH, midTopY)
                ribbonRight.lineTo(rightX, midBotY)
                ribbonRight.lineTo(rightX, midBotY + (botY - midBotY) * legT)
                ribbonRight.lineTo(rightX - barH, midTopY + ((botY - barH) - midTopY) * legT)
                ribbonRight.close()
                canvas.drawPath(ribbonRight, flashPaint)
            }

            val topSweep = window(0.06f, 0.38f)
            if (topSweep > 0f) {
                val tTopLeft = rightX - (rightX - leftX) * topSweep
                val tBotLeft = rightX - (rightX - (leftX + barH)) * topSweep
                ribbonTop.reset()
                ribbonTop.moveTo(tTopLeft, topY); ribbonTop.lineTo(rightX, topY)
                ribbonTop.lineTo(rightX - barH * 0.4f, topY + barH); ribbonTop.lineTo(tBotLeft, topY + barH); ribbonTop.close()
                flashPaint.shader = android.graphics.LinearGradient(
                    tTopLeft, topY, rightX, topY + barH,
                    Color.argb(ribbonAlpha, 255, 88, 96), Color.argb(ribbonAlpha, 255, 138, 43), Shader.TileMode.CLAMP
                )
                canvas.drawPath(ribbonTop, flashPaint)
            }

            val botSweep = window(0.14f, 0.46f)
            if (botSweep > 0f) {
                val bTopRight = leftX + ((rightX - barH) - leftX) * botSweep
                val bBotRight = leftX + (rightX - leftX) * botSweep
                ribbonBot.reset()
                ribbonBot.moveTo(leftX + barH * 0.4f, botY - barH); ribbonBot.lineTo(bTopRight, botY - barH)
                ribbonBot.lineTo(bBotRight, botY); ribbonBot.lineTo(leftX, botY); ribbonBot.close()
                flashPaint.shader = android.graphics.LinearGradient(
                    leftX, botY - barH, bBotRight, botY,
                    Color.argb(ribbonAlpha, 196, 8, 18), Color.argb(ribbonAlpha, 255, 96, 106), Shader.TileMode.CLAMP
                )
                canvas.drawPath(ribbonBot, flashPaint)
            }

            val diag = window(0.12f, 0.50f)
            if (diag > 0f) {
                val spanX = rightX - leftX
                ribbonMid.reset()
                ribbonMid.moveTo(leftX, midTopY); ribbonMid.lineTo(leftX + (spanX - barH) * diag, midTopY)
                ribbonMid.lineTo(leftX + spanX * diag, midBotY); ribbonMid.lineTo(leftX + barH * diag, midBotY); ribbonMid.close()
                flashPaint.shader = android.graphics.LinearGradient(
                    leftX, midTopY, rightX, midBotY,
                    Color.argb(ribbonAlpha, 255, 106, 114), Color.argb(ribbonAlpha, 255, 184, 77), Shader.TileMode.CLAMP
                )
                canvas.drawPath(ribbonMid, flashPaint)
            }

            // Sleek horizontal anamorphic lens flare glint across center
            if (flareSweep > 0.02f) {
                val halfFlare = (w * 0.42f) * flareSweep
                val flareAlpha = (alpha * 0.42f * (1f - flareSweep * 0.7f)).toInt().coerceIn(0, 255)
                flashPaint.shader = android.graphics.LinearGradient(
                    cx - halfFlare, markCy, cx + halfFlare, markCy,
                    intArrayOf(Color.TRANSPARENT, Color.argb(flareAlpha, 255, 224, 178), Color.TRANSPARENT),
                    null, Shader.TileMode.CLAMP
                )
                canvas.drawRect(cx - halfFlare, markCy - 1.2f * dp, cx + halfFlare, markCy + 1.2f * dp, flashPaint)
            }
            flashPaint.shader = null
        }

        // Centered brand aperture emblem springs smoothly into place
        val markIn = window(0.24f, 0.56f)
        val markSide = minOf(w, h) * (if (short) 0.28f else 0.30f) * (0.86f + 0.14f * markIn)
        markRect.set(cx - markSide / 2, markCy - markSide / 2, cx + markSide / 2, markCy + markSide / 2)
        iconMark?.let {
            if (markIn > 0f) {
                it.colorFilter = null
                it.alpha = (alpha * minOf(1f, markIn * 1.5f)).toInt()
                it.setBounds(markRect.left.toInt(), markRect.top.toInt(), markRect.right.toInt(), markRect.bottom.toInt())
                it.draw(canvas)
            }
        }

        // Cinema Wordmark + Gradient Rule + "BY AKSHANSH SAHU"
        val wordIn = window(0.38f, 0.68f)
        if (wordIn > 0f) {
            val wordAlpha = (alpha * minOf(1f, wordIn * 1.6f)).toInt()
            val wordTop = maxOf(markRect.bottom, h * 0.50f) + 12f * dp
            labelPaint.apply {
                typeface = soraBold ?: rajdhani ?: Typeface.DEFAULT_BOLD
                textSize = (if (short) 28f else 38f) * dp
                textAlign = Paint.Align.CENTER
                letterSpacing = 0.28f - 0.10f * wordIn
                color = Color.WHITE
                this.alpha = wordAlpha
            }
            val titleY = wordTop + labelPaint.textSize
            canvas.drawText("STREAMR", cx, titleY, labelPaint)

            val lineHalf = (74f * dp) * wordIn
            gridPaint.strokeWidth = maxOf(1.5f, 1.5f * dp)
            gridPaint.shader = android.graphics.LinearGradient(
                cx - lineHalf, 0f, cx + lineHalf, 0f,
                intArrayOf(Color.TRANSPARENT, Accent.BRAND, Accent.GOLD, Color.TRANSPARENT),
                null, Shader.TileMode.CLAMP
            )
            gridPaint.alpha = wordAlpha
            canvas.drawLine(cx - lineHalf, titleY + 7f * dp, cx + lineHalf, titleY + 7f * dp, gridPaint)
            gridPaint.shader = null

            labelPaint.apply {
                typeface = soraBold ?: rajdhani ?: Typeface.DEFAULT_BOLD
                textSize = (if (short) 10.5f else 12.5f) * dp
                letterSpacing = 0.26f
                color = Accent.ACID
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
