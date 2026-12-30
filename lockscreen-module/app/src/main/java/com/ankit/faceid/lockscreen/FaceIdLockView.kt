package com.ankit.faceid.lockscreen

import android.content.Context
import android.graphics.Canvas
import android.util.Log
import android.view.Choreographer
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.sqrt

internal enum class LockGlyphState { Idle, Scanning, Success, Failure }

/** On-screen size of the 100-unit glyph viewport. */
private const val GLYPH_SIZE_DP = 150f

/** Square layer around the glyph, with headroom for the outer glow. */
private const val GLYPH_LAYER_DP = 200f

private const val TAG = "FaceIdLockScreen"

/**
 * Large positive Z so the overlay draws above every sibling (keyguard sections
 * in legacy mode, the Compose scene container in scene-container mode) without
 * re-ordering the parent's children. Some SystemUI binders watch child order.
 */
private const val OVERLAY_Z = 10_000f

/**
 * Spring-driven value. Retargeting keeps the current value and velocity, so
 * any transition can be interrupted at any frame without snapping.
 */
private class Spring(initial: Float) {
    var value: Float = initial
    var velocity: Float = 0f
    var target: Float = initial
    private var stiffness: Float = 380f
    private var damping: Float = 0.72f
    private var delay: Float = 0f

    fun snap(v: Float) {
        value = v
        target = v
        velocity = 0f
        delay = 0f
    }

    fun to(target: Float, damping: Float, stiffness: Float, delay: Float = 0f) {
        this.target = target
        this.damping = damping.coerceIn(0.05f, 1f)
        this.stiffness = stiffness
        if (delay > 0f) {
            this.delay = delay
            velocity = 0f
        } else {
            this.delay = 0f
        }
    }

    fun step(dt: Float) {
        var remaining = dt
        if (delay > 0f) {
            if (delay >= remaining) {
                delay -= remaining
                return
            }
            remaining -= delay
            delay = 0f
        }
        if (value == target && velocity == 0f) return
        val omega = sqrt(stiffness)
        val steps = ceil(remaining * omega * 4f).toInt().coerceIn(1, 40)
        val h = remaining / steps
        for (i in 0 until steps) {
            val accel = -stiffness * (value - target) - 2f * damping * omega * velocity
            velocity += accel * h
            value += velocity * h
        }
        if (abs(value - target) < 0.00015f && abs(velocity) < 0.0025f) {
            value = target
            velocity = 0f
        }
    }
}

private class ScheduledAction(var delay: Float, val action: () -> Unit)

/**
 * Full-screen, non-interactive container around the fixed-size glyph view.
 * Pure Canvas drawing: no RenderEffect / RuntimeShader is attached to SystemUI
 * views, so a shader compilation failure can never take the process down.
 */
internal class FaceIdLockView(context: Context) : FrameLayout(context) {
    private val glyph = FaceIdGlyphView(context)

    /** Invoked when the glyph hits an unexpected error so the controller can back off. */
    var onFatalError: ((Throwable) -> Unit)? = null

    private var pendingPost = false

    init {
        visibility = GONE
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        clipChildren = false
        setWillNotDraw(true)
        val side = (GLYPH_LAYER_DP * resources.displayMetrics.density + 0.5f).toInt()
        addView(glyph, LayoutParams(side, side, Gravity.CENTER))
        glyph.onHidden = { visibility = GONE }
        glyph.onFatalError = { t -> onFatalError?.invoke(t) }
    }

    // KeyguardRootViewBinder drives translationX on every child it tracks while
    // the shade is in GLANCEABLE_HUB. The overlay is positioned by its parent,
    // so ignore external translations instead of following the clock.
    override fun setTranslationX(translationX: Float) {
        super.setTranslationX(0f)
    }

    override fun setTranslationY(translationY: Float) {
        super.setTranslationY(0f)
    }

    private fun ensureOnTop() {
        if (visibility != VISIBLE) visibility = VISIBLE
        // Z ordering instead of bringToFront(): draws above every sibling
        // without mutating the host's child list.
        if (translationZ != OVERLAY_Z) translationZ = OVERLAY_Z
    }

    private inline fun guarded(where: String, block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            try {
                Log.e(TAG, "FaceIdLockView.$where failed", t)
            } catch (_: Throwable) {
            }
            try {
                glyph.forceHide()
            } catch (_: Throwable) {
            }
            try {
                onFatalError?.invoke(t)
            } catch (_: Throwable) {
            }
        }
    }

    /** Runs [action] once the view is attached; never loops if it never attaches. */
    private fun whenAttached(action: () -> Unit) {
        if (isAttachedToWindow) {
            action()
            return
        }
        if (pendingPost) return
        pendingPost = true
        post {
            pendingPost = false
            if (isAttachedToWindow && visibility == VISIBLE) {
                guarded("posted") { action() }
            }
        }
    }

    fun startScanning() {
        guarded("startScanning") {
            runStartScanning()
        }
    }

    private fun runStartScanning() {
        if (!isAttachedToWindow) {
            // Make sure the posted runnable passes the visibility check and re-enters.
            ensureOnTop()
            whenAttached { runStartScanning() }
            return
        }
        ensureOnTop()
        glyph.startScanning()
    }

    fun playSuccess() {
        guarded("playSuccess") {
            runPlaySuccess()
        }
    }

    private fun runPlaySuccess() {
        if (!isAttachedToWindow) {
            ensureOnTop()
            whenAttached { runPlaySuccess() }
            return
        }
        ensureOnTop()
        glyph.playSuccess()
    }

    fun playFailure() {
        guarded("playFailure") {
            runPlayFailure()
        }
    }

    private fun runPlayFailure() {
        if (!isAttachedToWindow) {
            ensureOnTop()
            whenAttached { runPlayFailure() }
            return
        }
        ensureOnTop()
        glyph.playFailure()
    }

    /** Stops an in-progress scan (fades out) without touching success/failure. */
    fun dismissIfScanning() = guarded("dismissIfScanning") {
        glyph.dismissIfScanning()
    }

    /** Immediately hides the glyph and stops its clock. */
    fun forceHide() = guarded("forceHide") {
        glyph.forceHide()
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (!isVisible) {
            try {
                glyph.dismissIfScanning()
            } catch (_: Throwable) {
            }
        }
    }
}

/**
 * The renderer + choreography. Mirrors the Compose FaceIdScanAnimation spring
 * for spring, timed by a single Choreographer callback.
 */
internal class FaceIdGlyphView(context: Context) : View(context), FaceIdRenderState {
    private val renderer = FaceIdGlyphRenderer()
    private val density = resources.displayMetrics.density
    private val glyphSizePx = GLYPH_SIZE_DP * density
    private val choreographer = Choreographer.getInstance()

    private val spScale = Spring(1f)
    private val spRootAlpha = Spring(1f)
    private val spFrameDraw = Spring(1f)
    private val spEyeDraw = Spring(1f)
    private val spNoseDraw = Spring(1f)
    private val spMouthDraw = Spring(1f)
    private val spGlassFill = Spring(1f)
    private val spFaceScale = Spring(1f)
    private val spFaceAlpha = Spring(1f)
    private val spRadius = Spring(SQUARE_RADIUS)
    private val spSuccessMix = Spring(0f)
    private val spErrorMix = Spring(0f)
    private val spSaturation = Spring(1f)
    private val spCheckDraw = Spring(0f)
    private val spShakeX = Spring(0f)
    private val spCometRot = Spring(0f)
    private val spCometAlpha = Spring(0f)
    private val spBreathWeight = Spring(0f)
    private val spLensPhase = Spring(0f)
    private val spLensAlpha = Spring(0f)
    private val spRipple = Spring(1f)

    private var breathWaveValue = 0f

    override val baseScale: Float get() = spScale.value
    override val rootAlpha: Float get() = spRootAlpha.value
    override val frameDraw: Float get() = spFrameDraw.value
    override val eyeDraw: Float get() = spEyeDraw.value
    override val noseDraw: Float get() = spNoseDraw.value
    override val mouthDraw: Float get() = spMouthDraw.value
    override val glassFill: Float get() = spGlassFill.value
    override val faceScale: Float get() = spFaceScale.value
    override val faceAlpha: Float get() = spFaceAlpha.value
    override val radiusParam: Float get() = spRadius.value
    override val successMix: Float get() = spSuccessMix.value
    override val errorMix: Float get() = spErrorMix.value
    override val saturation: Float get() = spSaturation.value
    override val checkDraw: Float get() = spCheckDraw.value
    override val shakeX: Float get() = spShakeX.value
    override val cometRot: Float get() = spCometRot.value
    override val cometAlpha: Float get() = spCometAlpha.value
    override val breathWeight: Float get() = spBreathWeight.value
    override val breathWave: Float get() = breathWaveValue
    override val lensPhase: Float get() = spLensPhase.value
    override val lensAlpha: Float get() = spLensAlpha.value
    override val rippleProgress: Float get() = spRipple.value

    var onHidden: (() -> Unit)? = null
    var onFatalError: ((Throwable) -> Unit)? = null

    private var state = LockGlyphState.Idle
    private var hiddenAtRest = true
    private var running = false
    private var dead = false
    private var lastFrameNanos = 0L
    private var loopStarted = false
    private var loopElapsed = 0f
    private var loopDelay = 0.39f
    private var breathElapsed = 0f
    private val scheduled = ArrayList<ScheduledAction>(8)

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!running || dead) return
            try {
                val dt = if (lastFrameNanos == 0L) {
                    0f
                } else {
                    ((frameTimeNanos - lastFrameNanos) * 1e-9f).coerceIn(0f, 0.05f)
                }
                lastFrameNanos = frameTimeNanos
                if (dt > 0f) step(dt)
                updateFrame()
            } catch (t: Throwable) {
                fail(t)
                return
            }
            if (running && !dead) {
                try {
                    choreographer.postFrameCallback(this)
                } catch (t: Throwable) {
                    fail(t)
                }
            }
        }
    }

    init {
        visibility = GONE
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    }

    /**
     * Last line of defence: a failure inside the animation must never take
     * SystemUI down. Permanently stop this view and report upward.
     */
    private fun fail(t: Throwable) {
        if (dead) return
        dead = true
        try {
            Log.e(TAG, "Glyph stopped after an unexpected error", t)
        } catch (_: Throwable) {
        }
        try {
            stopLoop()
        } catch (_: Throwable) {
        }
        try {
            visibility = GONE
            onHidden?.invoke()
        } catch (_: Throwable) {
        }
        try {
            onFatalError?.invoke(t)
        } catch (_: Throwable) {
        }
    }

    private inline fun guarded(where: String, block: () -> Unit) {
        if (dead) return
        try {
            block()
        } catch (t: Throwable) {
            try {
                Log.e(TAG, "Glyph.$where failed", t)
            } catch (_: Throwable) {
            }
            fail(t)
        }
    }

    // ----------------------------------------------------------- public states

    fun startScanning() = guarded("startScanning") {
        if (state == LockGlyphState.Scanning) return@guarded
        clearSchedules()
        val fromRest = hiddenAtRest || visibility != VISIBLE
        state = LockGlyphState.Scanning
        ensureVisible()
        loopStarted = false
        loopElapsed = 0f
        breathElapsed = 0f
        loopDelay = if (fromRest) 0.39f else 0.12f

        if (fromRest) {
            snapAppearStart()
            spScale.to(1f, 0.72f, 380f)
            spRootAlpha.to(1f, 0.88f, 300f)
            spFrameDraw.to(1f, 0.92f, 175f)
            spEyeDraw.to(1f, 0.90f, 620f, delay = 0.12f)
            spNoseDraw.to(1f, 0.90f, 620f, delay = 0.20f)
            spMouthDraw.to(1f, 0.90f, 620f, delay = 0.27f)
            spGlassFill.to(1f, 0.90f, 240f, delay = 0.12f)
        } else {
            if (spCometAlpha.value <= 0.05f) spCometRot.snap(0f)
            if (spLensAlpha.value <= 0.05f) spLensPhase.snap(0f)
            spScale.to(1f, 0.72f, 380f)
            spRootAlpha.to(1f, 0.88f, 320f)
            spFrameDraw.to(1f, 0.92f, 220f)
            spEyeDraw.to(1f, 0.90f, 500f)
            spNoseDraw.to(1f, 0.90f, 500f)
            spMouthDraw.to(1f, 0.90f, 500f)
            spGlassFill.to(1f, 0.90f, 300f)
            spFaceScale.to(1f, 0.74f, 400f)
            spFaceAlpha.to(1f, 0.90f, 420f)
            spRadius.to(SQUARE_RADIUS, 0.70f, 420f)
            spSuccessMix.to(0f, 0.90f, 700f)
            spErrorMix.to(0f, 0.90f, 800f)
            spSaturation.to(1f, 0.90f, 600f)
            spCheckDraw.to(0f, 1f, 700f)
            spShakeX.to(0f, 0.85f, 500f)
            spRipple.to(1f, 0.95f, 260f)
            spCometAlpha.to(0f, 1f, 400f)
            spLensAlpha.to(0f, 1f, 400f)
            spBreathWeight.to(0f, 1f, 400f)
        }
        startLoop()
    }

    fun playSuccess() = guarded("playSuccess") {
        if (state == LockGlyphState.Success) return@guarded
        clearSchedules()
        val fromRest = hiddenAtRest || visibility != VISIBLE
        state = LockGlyphState.Success
        ensureVisible()
        if (fromRest) snapVisibleBase()

        // 0-120 ms: comet exits, lens flashes once, glass turns green.
        spCometRot.to(spCometRot.value + 0.42f, 0.95f, 950f)
        spCometAlpha.to(0f, 1f, 750f)
        if (spLensAlpha.value < 0.05f) spLensPhase.snap(0.06f)
        spLensPhase.to(if (spLensPhase.value <= 0.78f) 0.90f else 1.06f, 0.94f, 950f)
        spLensAlpha.to(1f, 1f, 5200f)
        spBreathWeight.to(0f, 1f, 300f)
        spShakeX.to(0f, 0.85f, 500f)
        spRootAlpha.to(1f, 0.90f, 450f)
        spFrameDraw.to(1f, 0.92f, 260f)
        spEyeDraw.to(1f, 0.90f, 450f)
        spNoseDraw.to(1f, 0.90f, 450f)
        spMouthDraw.to(1f, 0.90f, 450f)
        spGlassFill.to(1f, 0.90f, 360f)
        spErrorMix.to(0f, 0.90f, 800f)
        spSaturation.to(1f, 0.90f, 600f)
        spRipple.to(1f, 0.95f, 420f)
        spCheckDraw.to(0f, 1f, 900f)

        schedule(0.055f) { spLensAlpha.to(0f, 1f, 1150f) }
        schedule(0.080f) { if (state == LockGlyphState.Success) spSuccessMix.to(1f, 0.82f, 280f) }
        schedule(0.120f) {
            if (state == LockGlyphState.Success) {
                spRadius.to(CIRCLE_RADIUS, 0.70f, 420f)
                spFaceScale.to(0.4f, 0.85f, 380f)
                spFaceAlpha.to(0f, 1f, 380f)
            }
        }
        schedule(0.300f) {
            if (state == LockGlyphState.Success) {
                spCheckDraw.to(1f, 0.70f, 580f)
                spScale.to(1.06f, 0.50f, 950f)
                spRipple.snap(0f)
                spRipple.to(1f, 0.93f, 112f)
                schedule(0.135f) {
                    if (state == LockGlyphState.Success) spScale.to(1f, 0.58f, 380f)
                }
            }
        }
        schedule(1.25f) { if (state == LockGlyphState.Success) beginIdle() }
        startLoop()
    }

    fun playFailure() = guarded("playFailure") {
        if (state == LockGlyphState.Failure) return@guarded
        clearSchedules()
        val fromRest = hiddenAtRest || visibility != VISIBLE
        state = LockGlyphState.Failure
        ensureVisible()
        if (fromRest) snapVisibleBase()

        // 0-120 ms: error tint, desaturation, red lens flash.
        spErrorMix.to(1f, 0.92f, 1100f)
        spSuccessMix.to(0f, 0.90f, 800f)
        spSaturation.to(0f, 0.95f, 520f)
        spCometAlpha.to(0f, 1f, 500f)
        spBreathWeight.to(0f, 1f, 400f)
        spRipple.to(1f, 0.95f, 420f)
        spRootAlpha.to(1f, 0.90f, 450f)
        spFrameDraw.to(1f, 0.92f, 260f)
        spEyeDraw.to(1f, 0.90f, 450f)
        spNoseDraw.to(1f, 0.90f, 450f)
        spMouthDraw.to(1f, 0.90f, 450f)
        spGlassFill.to(1f, 0.90f, 360f)
        spFaceScale.to(1f, 0.74f, 420f)
        spFaceAlpha.to(1f, 0.90f, 420f)
        spRadius.to(SQUARE_RADIUS, 0.70f, 420f)
        spCheckDraw.to(0f, 1f, 700f)

        if (spLensAlpha.value < 0.05f) spLensPhase.snap(0.06f)
        spLensPhase.to(if (spLensPhase.value <= 0.78f) 0.92f else 1.06f, 0.94f, 950f)
        spLensAlpha.to(1f, 1f, 5200f)
        schedule(0.055f) { spLensAlpha.to(0f, 1f, 1150f) }

        // Damped horizontal shake: throw, underdamped release, then a
        // critically damped catch so it stops cleanly.
        spShakeX.to(-9f, 0.90f, 4200f)
        schedule(0.060f) { if (state == LockGlyphState.Failure) spShakeX.to(0f, 0.12f, 1300f) }
        schedule(0.360f) { if (state == LockGlyphState.Failure) spShakeX.to(0f, 0.95f, 900f) }

        // 0.97 scale dip and recovery, then 200 ms desaturate + 500 ms hold.
        spScale.to(0.97f, 0.72f, 1100f)
        schedule(0.330f) { if (state == LockGlyphState.Failure) spScale.to(1f, 0.56f, 340f) }
        schedule(0.700f) { if (state == LockGlyphState.Failure) beginIdle() }
        startLoop()
    }

    /** Called when the system stops face auth without a success/failure result. */
    fun dismissIfScanning() = guarded("dismissIfScanning") {
        if (state == LockGlyphState.Scanning) beginIdle()
    }

    fun forceHide() = guarded("forceHide") {
        hideAndReset()
    }

    // ---------------------------------------------------------- state internals

    private fun ensureVisible() {
        visibility = VISIBLE
        hiddenAtRest = false
    }

    private fun clearSchedules() {
        scheduled.clear()
    }

    private fun schedule(delaySeconds: Float, action: () -> Unit) {
        scheduled.add(ScheduledAction(delaySeconds, action))
    }

    private fun snapAppearStart() {
        hiddenAtRest = false
        breathWaveValue = 0f
        spScale.snap(0.80f)
        spRootAlpha.snap(0f)
        spFrameDraw.snap(0f)
        spEyeDraw.snap(0f)
        spNoseDraw.snap(0f)
        spMouthDraw.snap(0f)
        spGlassFill.snap(0f)
        spFaceScale.snap(1f)
        spFaceAlpha.snap(1f)
        spRadius.snap(SQUARE_RADIUS)
        spSuccessMix.snap(0f)
        spErrorMix.snap(0f)
        spSaturation.snap(1f)
        spCheckDraw.snap(0f)
        spShakeX.snap(0f)
        spCometRot.snap(0f)
        spCometAlpha.snap(0f)
        spBreathWeight.snap(0f)
        spLensPhase.snap(0f)
        spLensAlpha.snap(0f)
        spRipple.snap(1f)
    }

    private fun snapVisibleBase() {
        hiddenAtRest = false
        breathWaveValue = 0f
        spScale.snap(1f)
        spRootAlpha.snap(1f)
        spFrameDraw.snap(1f)
        spEyeDraw.snap(1f)
        spNoseDraw.snap(1f)
        spMouthDraw.snap(1f)
        spGlassFill.snap(1f)
        spFaceScale.snap(1f)
        spFaceAlpha.snap(1f)
        spRadius.snap(SQUARE_RADIUS)
        spSuccessMix.snap(0f)
        spErrorMix.snap(0f)
        spSaturation.snap(1f)
        spCheckDraw.snap(0f)
        spShakeX.snap(0f)
        spCometRot.snap(0f)
        spCometAlpha.snap(0f)
        spBreathWeight.snap(0f)
        spLensPhase.snap(0f)
        spLensAlpha.snap(0f)
        spRipple.snap(1f)
    }

    private fun beginIdle() {
        clearSchedules()
        state = LockGlyphState.Idle
        spScale.to(0.92f, 0.72f, 320f)
        spRootAlpha.to(0f, 0.95f, 360f)
        spFrameDraw.to(1f, 0.92f, 260f)
        spEyeDraw.to(1f, 0.90f, 450f)
        spNoseDraw.to(1f, 0.90f, 450f)
        spMouthDraw.to(1f, 0.90f, 450f)
        spGlassFill.to(1f, 0.90f, 360f)
        spFaceScale.to(1f, 0.74f, 380f)
        spFaceAlpha.to(1f, 0.90f, 380f)
        spRadius.to(SQUARE_RADIUS, 0.70f, 420f)
        spSuccessMix.to(0f, 0.90f, 420f)
        spErrorMix.to(0f, 0.90f, 420f)
        spSaturation.to(1f, 0.90f, 420f)
        spCheckDraw.to(0f, 1f, 550f)
        spShakeX.to(0f, 0.86f, 520f)
        spCometAlpha.to(0f, 1f, 400f)
        spBreathWeight.to(0f, 1f, 400f)
        spLensAlpha.to(0f, 1f, 500f)
        spRipple.to(1f, 0.95f, 300f)
        schedule(0.55f) { if (state == LockGlyphState.Idle) hideAndReset() }
        startLoop()
    }

    private fun hideAndReset() {
        clearSchedules()
        state = LockGlyphState.Idle
        hiddenAtRest = true
        visibility = GONE
        stopLoop()
        loopStarted = false
        loopElapsed = 0f
        breathElapsed = 0f
        breathWaveValue = 0f
        spScale.snap(1f)
        spRootAlpha.snap(1f)
        spFrameDraw.snap(1f)
        spEyeDraw.snap(1f)
        spNoseDraw.snap(1f)
        spMouthDraw.snap(1f)
        spGlassFill.snap(1f)
        spFaceScale.snap(1f)
        spFaceAlpha.snap(1f)
        spRadius.snap(SQUARE_RADIUS)
        spSuccessMix.snap(0f)
        spErrorMix.snap(0f)
        spSaturation.snap(1f)
        spCheckDraw.snap(0f)
        spShakeX.snap(0f)
        spCometRot.snap(0f)
        spCometAlpha.snap(0f)
        spBreathWeight.snap(0f)
        spLensPhase.snap(0f)
        spLensAlpha.snap(0f)
        spRipple.snap(1f)
        onHidden?.invoke()
    }

    // ------------------------------------------------------------- frame clock

    private fun startLoop() {
        if (running) return
        running = true
        lastFrameNanos = 0L
        choreographer.postFrameCallback(frameCallback)
    }

    private fun stopLoop() {
        running = false
        lastFrameNanos = 0L
        choreographer.removeFrameCallback(frameCallback)
    }

    private fun step(dt: Float) {
        // Frame-based delays keep the choreography interruptible and exact.
        var index = 0
        while (index < scheduled.size) {
            val item = scheduled[index]
            item.delay -= dt
            if (item.delay <= 0f) {
                scheduled.removeAt(index)
                item.action()
            } else {
                index++
            }
        }

        if (state == LockGlyphState.Scanning) updateScanning(dt)

        spScale.step(dt)
        spRootAlpha.step(dt)
        spFrameDraw.step(dt)
        spEyeDraw.step(dt)
        spNoseDraw.step(dt)
        spMouthDraw.step(dt)
        spGlassFill.step(dt)
        spFaceScale.step(dt)
        spFaceAlpha.step(dt)
        spRadius.step(dt)
        spSuccessMix.step(dt)
        spErrorMix.step(dt)
        spSaturation.step(dt)
        spCheckDraw.step(dt)
        spShakeX.step(dt)
        spCometRot.step(dt)
        spCometAlpha.step(dt)
        spBreathWeight.step(dt)
        spLensPhase.step(dt)
        spLensAlpha.step(dt)
        spRipple.step(dt)
    }

    private fun updateScanning(dt: Float) {
        if (!loopStarted) {
            loopElapsed += dt
            if (loopElapsed < loopDelay) return
            val carry = loopElapsed - loopDelay
            loopElapsed = loopDelay
            loopStarted = true
            breathElapsed = 0f
            spCometAlpha.to(1f, 1f, 220f)
            spLensAlpha.to(1f, 1f, 220f)
            spBreathWeight.to(1f, 1f, 150f)
            advanceLoop(carry)
        } else {
            advanceLoop(dt)
        }
    }

    private fun advanceLoop(dt: Float) {
        spCometRot.snap((spCometRot.value + dt / COMET_PERIOD_SECONDS) % 1f)
        spLensPhase.snap((spLensPhase.value + dt / LENS_PERIOD_SECONDS) % 1f)
        breathElapsed += dt
        breathWaveValue =
            0.5f - 0.5f * cos(2.0 * Math.PI * (breathElapsed / BREATH_PERIOD_SECONDS)).toFloat()
    }

    private fun updateFrame() {
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return
        invalidate()
    }

    // ------------------------------------------------------------------ view

    override fun onDraw(canvas: Canvas) {
        if (dead) return
        try {
            val w = width
            val h = height
            if (w <= 0 || h <= 0) return
            val unit = glyphSizePx / VIEWPORT
            val originX = (w - VIEWPORT * unit) * 0.5f
            val originY = (h - VIEWPORT * unit) * 0.5f
            renderer.draw(canvas, this, unit, originX, originY)
        } catch (t: Throwable) {
            // Never let a drawing error propagate into SystemUI's draw pass.
            fail(t)
        }
    }

    override fun onDetachedFromWindow() {
        try {
            super.onDetachedFromWindow()
        } catch (_: Throwable) {
        }
        try {
            hideAndReset()
        } catch (t: Throwable) {
            try {
                Log.e(TAG, "Glyph detach cleanup failed", t)
            } catch (_: Throwable) {
            }
        }
    }
}
