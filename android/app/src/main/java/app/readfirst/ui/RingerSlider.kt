package app.readfirst.ui

import android.animation.TimeInterpolator
import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.AnimationUtils
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import app.readfirst.HomeActivity
import app.readfirst.data.Ringer

/**
 * A slim vertical control on Home's edge for the phone's ringer: ring at the top, vibrate in the
 * middle, silent at the bottom. Tap a notch to go straight to it, or drag the thumb; it snaps to
 * the nearest detent with a light tick, and the change is made on release.
 *
 * Looks: a quiet translucent capsule ([CAPSULE_DP] wide) inside a 48dp touch strip, three detent
 * dots and a white thumb that carries the current mode's glyph. The whole control rests at about
 * 45% opacity and dims further after a few seconds; a finger brings it to full strength, and a
 * small label chip beside the thumb names the mode while dragging.
 *
 * The view itself is wider than the strip ([STRIP_DP] + [CHIP_ZONE_DP]) only so the chip has
 * somewhere to be drawn: touches outside the strip are not taken, they fall through to the page.
 *
 * Android ties Silent to Do Not Disturb access ([Ringer.needsAccess]). Without it, Silent asks
 * once, through [Ringer.askAccess], and is refused after that; leaving Silent without access
 * always asks, since there is no other way out. It follows changes made elsewhere (volume keys,
 * the tile, the notification) through [sync], which Home calls from the same watch as before.
 */
class RingerSlider(private val host: HomeActivity) : View(host) {
    private val p = host.ui.p
    private val d = resources.displayMetrics.density
    /** On the left edge instead of the right: everything is drawn and hit-tested mirrored. */
    private val left = host.prefs.ringerSliderLeft
    private val hasVibrator = Ringer.hasVibrator(host)
    private val count = RingerNotches.count(hasVibrator)
    private val notchPx = NOTCH_DP * d
    private val stripPx = STRIP_DP * d
    private val labels = Array(count) { modeOf(it).label }

    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val chipText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 12f, resources.displayMetrics)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        color = 0xFFFFFFFF.toInt()
    }
    private val chipBaseline = -(chipText.fontMetrics.ascent + chipText.fontMetrics.descent) / 2f

    /** On a light page the capsule is tinted dark (white on paper would vanish); on Night, white. */
    private val tint = if (p.dark) 0xFFFFFFFF.toInt() else 0xFF000000.toInt()

    /** The notch the phone is on. */
    private var notch = RingerNotches.notchFor(Ringer.mode(host).ordinal, hasVibrator)
    private var access = Ringer.hasAccess(host)
    private var dragging = false
    private var hover = notch

    // One clock animator drives every tween below (thumb settle, opacity, chip), so a touch never
    // allocates and nothing runs while the control is at rest.
    private val thumb = Tween(DecelerateInterpolator()).also { it.snap(RingerNotches.centerY(notch, notchPx)) }
    private val level = Tween(AccelerateDecelerateInterpolator()).also { it.snap(IDLE_LEVEL) }
    private val chip = Tween(LinearInterpolator()).also { it.snap(0f) }
    private var knobY: Float
        get() = thumb.v
        set(y) = thumb.snap(y)
    private val clock = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 1000
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener { stepTweens() }
    }

    private val dimIdle = Runnable { if (!dragging && p.animate) ease(level, DIM_LEVEL, DIM_MS) }
    private val hideChip = Runnable { if (!dragging) ease(chip, 0f, CHIP_FADE_MS) }

    init {
        contentDescription = "Ringer: ${Ringer.mode(host).label}"
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
    }

    /** Follows the phone's ringer. Ignored while the finger is on the knob. */
    fun sync(mode: Ringer.Mode, hasAccess: Boolean) {
        val n = RingerNotches.notchFor(mode.ordinal, hasVibrator)
        val label = "Ringer: ${mode.label}"
        if (contentDescription != label) contentDescription = label
        if (dragging) return
        if (n == notch && hasAccess == access) return
        notch = n
        access = hasAccess
        hover = n
        moveKnobTo(n, animate = false)
    }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        setMeasuredDimension(((STRIP_DP + CHIP_ZONE_DP) * d).toInt(), (count * notchPx).toInt())
    }

    /** Left edge of the touch strip, in this view's coordinates: the strip hugs the screen edge. */
    private fun stripLeft(): Float = if (left) 0f else width - stripPx

    private val exclusion = Rect()

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        // Only this control, 168dp or less tall, is exempt from the system's back swipe; a
        // full-height strip would exceed the 200dp the system honours per edge. Only the strip
        // counts, not the transparent room for the chip.
        if (Build.VERSION.SDK_INT >= 29) {
            val sl = stripLeft().toInt()
            exclusion.set(sl, 0, sl + stripPx.toInt(), b - t)
            systemGestureExclusionRects = listOf(exclusion)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (!dragging) {
            level.snap(IDLE_LEVEL)
            scheduleDim()
        }
    }

    // ---- touch --------------------------------------------------------------------------------

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // Only the strip is ours; the room for the chip, and the sliver on the screen-edge
                // side, belong to the page beneath.
                val sl = stripLeft()
                if (ev.x < sl || ev.x > sl + stripPx) return false
                if (if (left) ev.x < 6f * d else ev.x > width - 6f * d) return false
                parent?.requestDisallowInterceptTouchEvent(true)
                removeCallbacks(dimIdle)
                removeCallbacks(hideChip)
                dragging = true
                hover = RingerNotches.nearest(ev.y, notchPx, count)
                knobY = RingerNotches.clampKnob(ev.y, notchPx, count)
                ease(level, 1f, WAKE_MS)
                ease(chip, 1f, CHIP_IN_MS)
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> if (dragging) {
                knobY = RingerNotches.clampKnob(ev.y, notchPx, count)
                val near = RingerNotches.nearest(knobY, notchPx, count)
                if (near != hover) {
                    hover = near
                    if (refused(near)) reject() else tick()
                }
                invalidate()
            }
            MotionEvent.ACTION_UP -> if (dragging) {
                dragging = false
                parent?.requestDisallowInterceptTouchEvent(false)
                released()
                commit(RingerNotches.nearest(knobY, notchPx, count))
            }
            MotionEvent.ACTION_CANCEL -> if (dragging) {
                dragging = false
                hover = notch
                released()
                moveKnobTo(notch)
            }
        }
        return true
    }

    /** The finger is off: back to the resting opacity, dim later, and the chip lingers briefly. */
    private fun released() {
        ease(level, IDLE_LEVEL, REST_MS)
        scheduleDim()
        if (chip.v <= 0f) return
        if (animating()) postDelayed(hideChip, CHIP_HOLD_MS) else ease(chip, 0f, 0L)
    }

    private fun scheduleDim() {
        removeCallbacks(dimIdle)
        if (p.animate) postDelayed(dimIdle, DIM_AFTER_MS)
    }

    private fun modeOf(n: Int): Ringer.Mode = Ringer.Mode.entries[RingerNotches.modeIndex(n, hasVibrator)]

    /** Silent is out of reach: access was asked for once already and not given. */
    private fun refused(n: Int): Boolean {
        val target = modeOf(n)
        return target == Ringer.Mode.SILENT && target != Ringer.mode(host) && !Ringer.hasAccess(host) && host.prefs.ringerAccessAsked
    }

    private fun commit(target: Int) {
        val current = Ringer.mode(host)
        val mode = modeOf(target)
        hover = notch
        if (mode == current) {
            moveKnobTo(notch)
            return
        }
        if (Ringer.needsAccess(host, mode)) {
            moveKnobTo(notch)
            when {
                current == Ringer.Mode.SILENT -> Ringer.askAccess(host)
                !host.prefs.ringerAccessAsked -> {
                    host.prefs.ringerAccessAsked = true
                    Ringer.askAccess(host)
                }
                else -> reject()
            }
            return
        }
        if (Ringer.set(host, mode)) {
            notch = target
            hover = target
            moveKnobTo(target)
            contentDescription = "Ringer: ${mode.label}"
        } else {
            moveKnobTo(notch)
            reject()
        }
    }

    private fun moveKnobTo(n: Int, animate: Boolean = true) {
        val to = RingerNotches.centerY(n, notchPx)
        val skip = !animate || thumb.v == to
        ease(thumb, to, if (skip) 0L else SETTLE_MS)
    }

    // ---- motion -------------------------------------------------------------------------------

    /** Animations are off in Black ink (e-ink) and when the system's animator scale is 0. */
    private fun animating() = p.animate && ValueAnimator.areAnimatorsEnabled() && isAttachedToWindow

    /** Moves [t] to [target] over [ms], or straight there when animation is off or [ms] is 0. */
    private fun ease(t: Tween, target: Float, ms: Long) {
        if (ms <= 0 || !animating()) {
            t.snap(target)
            invalidate()
            return
        }
        t.go(target, ms, AnimationUtils.currentAnimationTimeMillis())
        if (!clock.isRunning) clock.start()
    }

    private fun stepTweens() {
        val now = AnimationUtils.currentAnimationTimeMillis()
        val a = thumb.step(now)
        val b = level.step(now)
        val c = chip.step(now)
        invalidate()
        if (!a && !b && !c) clock.cancel()
    }

    /** One value eased between two numbers; owned once and reused, so a touch allocates nothing. */
    private class Tween(private val shape: TimeInterpolator) {
        var v = 0f
            private set
        private var from = 0f
        private var to = 0f
        private var t0 = 0L
        private var dur = 1L
        private var on = false

        fun snap(x: Float) { v = x; to = x; on = false }

        fun go(target: Float, ms: Long, now: Long) { from = v; to = target; t0 = now; dur = ms.coerceAtLeast(1L); on = true }

        /** Advances to [now]; true while still moving. */
        fun step(now: Long): Boolean {
            if (!on) return false
            val f = ((now - t0).toFloat() / dur).coerceIn(0f, 1f)
            v = if (f >= 1f) to else from + (to - from) * shape.getInterpolation(f)
            if (f >= 1f) on = false
            return on
        }
    }

    override fun onDetachedFromWindow() {
        clock.cancel()
        removeCallbacks(dimIdle)
        removeCallbacks(hideChip)
        super.onDetachedFromWindow()
    }

    private fun tick() {
        performHapticFeedback(
            if (Build.VERSION.SDK_INT >= 34) HapticFeedbackConstants.SEGMENT_FREQUENT_TICK else HapticFeedbackConstants.CLOCK_TICK,
        )
    }

    private fun reject() {
        if (Build.VERSION.SDK_INT >= 30) performHapticFeedback(HapticFeedbackConstants.REJECT)
    }

    // ---- accessibility ------------------------------------------------------------------------

    private val bounds = Rect()

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.addAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
        info.addAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
        // Report the strip, not the transparent room beside it.
        info.getBoundsInScreen(bounds)
        if (left) bounds.right = bounds.left + stripPx.toInt() else bounds.left = bounds.right - stripPx.toInt()
        info.setBoundsInScreen(bounds)
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        val step = when (action) {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> 1
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> -1
            else -> return super.performAccessibilityAction(action, arguments)
        }
        commit((notch + step).coerceIn(0, count - 1))
        return true
    }

    // ---- drawing ------------------------------------------------------------------------------

    private val capsule = RectF()
    private val chipRect = RectF()
    private val glyphPath = Path()

    /** [frac] of full strength, scaled by the control's current opacity, as a 0..255 alpha. */
    private fun alphaOf(frac: Float, scale: Float = level.v): Int = (255f * frac * scale).toInt().coerceIn(0, 255)

    override fun onDraw(canvas: Canvas) {
        val cx = stripLeft() + stripPx / 2f
        val shown = if (dragging) RingerNotches.nearest(knobY, notchPx, count) else notch
        // 0 at rest, 1 while touched: the capsule's fill deepens from 18% to 30% as the finger lands.
        val press = ((level.v - IDLE_LEVEL) / (1f - IDLE_LEVEL)).coerceIn(0f, 1f)

        // Capsule: translucent fill and a hairline, fully rounded ends.
        val half = CAPSULE_DP * d / 2f
        capsule.set(cx - half, CAPSULE_INSET_DP * d, cx + half, height - CAPSULE_INSET_DP * d)
        fill.style = Paint.Style.FILL
        fill.color = tint
        fill.alpha = alphaOf(FILL_IDLE + (FILL_PRESSED - FILL_IDLE) * press)
        canvas.drawRoundRect(capsule, half, half, fill)
        line.color = tint
        line.alpha = alphaOf(HAIRLINE)
        line.strokeWidth = 1f * d
        canvas.drawRoundRect(capsule, half, half, line)

        // Detents.
        fill.color = tint
        fill.alpha = alphaOf(DOT)
        for (i in 0 until count) canvas.drawCircle(cx, RingerNotches.centerY(i, notchPx), DOT_DP * d / 2f, fill)

        // Thumb: solid white, a soft darker rim, the mode's glyph in dark ink.
        val y = knobY
        val r = THUMB_DP * d / 2f
        fill.color = 0xFFFFFFFF.toInt()
        fill.alpha = alphaOf(1f)
        canvas.drawCircle(cx, y, r, fill)
        line.color = 0xFF000000.toInt()
        line.alpha = alphaOf(RIM)
        line.strokeWidth = 1f * d
        canvas.drawCircle(cx, y, r - 0.5f * d, line)
        glyph(canvas, RingerNotches.modeIndex(shown, hasVibrator), cx, y, GLYPH_DP * d / 2f)

        if (chip.v > 0f) drawChip(canvas, cx, y, labels[shown.coerceIn(0, count - 1)])
    }

    /** The mode's name in a small dark pill beside the thumb, on the side away from the screen edge. */
    private fun drawChip(canvas: Canvas, cx: Float, y: Float, label: String) {
        val w = chipText.measureText(label) + 2f * CHIP_PAD_DP * d
        val h = CHIP_H_DP * d
        val edge = CAPSULE_DP * d / 2f + CHIP_GAP_DP * d
        val x0 = (if (left) cx + edge else cx - edge - w).coerceIn(0f, (width - w).coerceAtLeast(0f))
        val y0 = (y - h / 2f).coerceIn(0f, (height - h).coerceAtLeast(0f))
        chipRect.set(x0, y0, x0 + w, y0 + h)
        fill.color = 0xFF1C1C1E.toInt()
        fill.alpha = alphaOf(CHIP_BG, chip.v)
        canvas.drawRoundRect(chipRect, h / 2f, h / 2f, fill)
        chipText.alpha = alphaOf(1f, chip.v)
        canvas.drawText(label, x0 + CHIP_PAD_DP * d, y0 + h / 2f + chipBaseline, chipText)
    }

    /** A bell, three short bars, or a bell with a slash: dark ink, [r] is the half-size. */
    private fun glyph(canvas: Canvas, kind: Int, cx: Float, cy: Float, r: Float) {
        line.color = INK
        line.alpha = alphaOf(1f)
        line.strokeWidth = 1.6f * d
        when (kind) {
            RingerNotches.VIBRATE -> {
                canvas.drawLine(cx - r * 0.7f, cy - r * 0.25f, cx - r * 0.7f, cy + r * 0.25f, line)
                canvas.drawLine(cx, cy - r * 0.75f, cx, cy + r * 0.75f, line)
                canvas.drawLine(cx + r * 0.7f, cy - r * 0.25f, cx + r * 0.7f, cy + r * 0.25f, line)
            }
            else -> {
                glyphPath.reset()
                glyphPath.moveTo(cx - r * 0.7f, cy + r * 0.35f)
                glyphPath.cubicTo(cx - r * 0.7f, cy - r * 1.1f, cx + r * 0.7f, cy - r * 1.1f, cx + r * 0.7f, cy + r * 0.35f)
                glyphPath.lineTo(cx - r * 0.7f, cy + r * 0.35f)
                glyphPath.moveTo(cx - r * 0.2f, cy + r * 0.75f)
                glyphPath.lineTo(cx + r * 0.2f, cy + r * 0.75f)
                canvas.drawPath(glyphPath, line)
                if (kind == RingerNotches.SILENT) canvas.drawLine(cx - r * 0.85f, cy - r * 0.8f, cx + r * 0.85f, cy + r * 0.9f, line)
            }
        }
    }

    companion object {
        /** Touch target: 48dp wide, one 44dp notch per detent. */
        const val STRIP_DP = 48f
        const val NOTCH_DP = 44f
        /** Extra, transparent, touch-through width on the inner side, only so the label chip can be drawn. */
        const val CHIP_ZONE_DP = 96f
        /** The drawn capsule, centred in the strip, and its end inset. */
        const val CAPSULE_DP = 26f
        const val CAPSULE_INSET_DP = 3f
        const val THUMB_DP = 22f
        const val GLYPH_DP = 14f
        const val DOT_DP = 2.5f
        const val CHIP_H_DP = 26f
        const val CHIP_PAD_DP = 11f
        const val CHIP_GAP_DP = 10f

        // Opacity of the whole control, and of its parts as fractions of that.
        const val IDLE_LEVEL = 0.45f
        const val DIM_LEVEL = 0.30f
        const val FILL_IDLE = 0.18f
        const val FILL_PRESSED = 0.30f
        const val HAIRLINE = 0.22f
        const val DOT = 0.70f
        const val RIM = 0.28f
        const val CHIP_BG = 0.80f
        const val INK = 0xFF1C1C1E.toInt()

        // Timing, in ms.
        const val WAKE_MS = 120L
        const val REST_MS = 250L
        const val DIM_AFTER_MS = 3000L
        const val DIM_MS = 600L
        const val SETTLE_MS = 140L
        const val CHIP_IN_MS = 100L
        const val CHIP_HOLD_MS = 600L
        const val CHIP_FADE_MS = 150L
    }
}
