package com.ankit.faceid

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.spring
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor

enum class FaceIdState { Idle, Scanning, Success, Failure }

/**
 * Optional time multiplier for demos and tests. 0.25f plays the whole
 * choreography in slow motion; production callers leave it at 1f.
 */
internal val LocalFaceIdTimeScale = staticCompositionLocalOf { 1f }

private const val TAU = (Math.PI * 2.0).toFloat()
private const val MIN_SCALE = 0.05f
private const val MAX_SCALE = 4f

/**
 * Every visual property is an [Animatable]. Retargeting any of them cancels
 * the previous spring while preserving the current value and velocity, which
 * makes every transition in this class safe to interrupt at any frame.
 */
@Stable
internal class FaceIdMotion : FaceIdGlyphValues {
    var timeScaleProvider: () -> Float = { 1f }
    var onScanCycle: (() -> Unit)? = null
    var onSettled: ((FaceIdState) -> Unit)? = null

    private val scaleAnim = Animatable(1f)
    private val rootAlphaAnim = Animatable(1f)
    private val frameDrawAnim = Animatable(1f)
    private val eyeDrawAnim = Animatable(1f)
    private val noseDrawAnim = Animatable(1f)
    private val mouthDrawAnim = Animatable(1f)
    private val glassFillAnim = Animatable(1f)
    private val faceScaleAnim = Animatable(1f)
    private val faceAlphaAnim = Animatable(1f)
    private val radiusAnim = Animatable(FACE_ID_SQUARE_RADIUS)
    private val successAnim = Animatable(0f)
    private val errorAnim = Animatable(0f)
    private val saturationAnim = Animatable(1f)
    private val checkAnim = Animatable(0f)
    private val shakeAnim = Animatable(0f)
    private val cometRotAnim = Animatable(0f)
    private val cometAlphaAnim = Animatable(0f)
    private val breathWeightAnim = Animatable(0f)
    private val breathWaveState = mutableFloatStateOf(0f)
    private val lensPhaseAnim = Animatable(0f)
    private val lensAlphaAnim = Animatable(0f)
    private val rippleAnim = Animatable(1f)

    override val baseScale: Float get() = scaleAnim.value
    override val rootAlpha: Float get() = rootAlphaAnim.value
    override val frameDraw: Float get() = frameDrawAnim.value
    override val eyeDraw: Float get() = eyeDrawAnim.value
    override val noseDraw: Float get() = noseDrawAnim.value
    override val mouthDraw: Float get() = mouthDrawAnim.value
    override val glassFill: Float get() = glassFillAnim.value
    override val faceScale: Float get() = faceScaleAnim.value
    override val faceAlpha: Float get() = faceAlphaAnim.value
    override val radiusParam: Float get() = radiusAnim.value
    override val successMix: Float get() = successAnim.value
    override val errorMix: Float get() = errorAnim.value
    override val saturation: Float get() = saturationAnim.value
    override val checkDraw: Float get() = checkAnim.value
    override val shakeX: Float get() = shakeAnim.value
    override val cometRot: Float get() = cometRotAnim.value
    override val cometAlpha: Float get() = cometAlphaAnim.value
    override val breathWeight: Float get() = breathWeightAnim.value
    override val breathWave: Float get() = breathWaveState.floatValue
    override val lensPhase: Float get() = lensPhaseAnim.value
    override val lensAlpha: Float get() = lensAlphaAnim.value
    override val rippleProgress: Float get() = rippleAnim.value

    private fun timeScale(): Float = timeScaleProvider().coerceIn(MIN_SCALE, MAX_SCALE)

    private fun spec(damping: Float, stiffness: Float, ts: Float = timeScale()): SpringSpec<Float> =
        spring(dampingRatio = damping.coerceIn(0.05f, 1f), stiffness = stiffness * ts * ts)

    private suspend fun waitScaled(millis: Float) {
        val targetSeconds = millis / 1000f
        if (targetSeconds <= 0f) return
        var elapsed = 0f
        var last = withFrameNanos { it }
        while (elapsed < targetSeconds) {
            val now = withFrameNanos { it }
            val dt = ((now - last) * 1e-9f).coerceIn(0f, 0.05f)
            last = now
            elapsed += dt * timeScale()
        }
    }

    private fun isAtIdleRest(): Boolean {
        return frameDrawAnim.value >= 0.999f &&
            rootAlphaAnim.value >= 0.999f &&
            abs(scaleAnim.value - 1f) <= 0.002f &&
            eyeDrawAnim.value >= 0.999f &&
            noseDrawAnim.value >= 0.999f &&
            mouthDrawAnim.value >= 0.999f &&
            glassFillAnim.value >= 0.999f &&
            abs(faceScaleAnim.value - 1f) <= 0.002f &&
            faceAlphaAnim.value >= 0.999f &&
            radiusAnim.value <= FACE_ID_SQUARE_RADIUS + 0.01f &&
            successAnim.value <= 0.001f &&
            errorAnim.value <= 0.001f &&
            saturationAnim.value >= 0.999f &&
            checkAnim.value <= 0.001f &&
            abs(shakeAnim.value) <= 0.01f &&
            cometAlphaAnim.value <= 0.002f &&
            breathWeightAnim.value <= 0.002f &&
            lensAlphaAnim.value <= 0.002f &&
            rippleAnim.value >= 0.999f
    }

    suspend fun run(state: FaceIdState) {
        when (state) {
            FaceIdState.Idle -> runIdle()
            FaceIdState.Scanning -> runScanning()
            FaceIdState.Success -> runSuccess()
            FaceIdState.Failure -> runFailure()
        }
    }

    // ---------------------------------------------------------------- Idle
    private suspend fun runIdle() {
        if (!isAtIdleRest()) {
            val ts = timeScale()
            coroutineScope {
                launch { scaleAnim.animateTo(1f, spec(0.62f, 360f, ts)) }
                launch { rootAlphaAnim.animateTo(1f, spec(0.90f, 380f, ts)) }
                launch { frameDrawAnim.animateTo(1f, spec(0.92f, 260f, ts)) }
                launch { eyeDrawAnim.animateTo(1f, spec(0.90f, 500f, ts)) }
                launch { noseDrawAnim.animateTo(1f, spec(0.90f, 500f, ts)) }
                launch { mouthDrawAnim.animateTo(1f, spec(0.90f, 500f, ts)) }
                launch { glassFillAnim.animateTo(1f, spec(0.90f, 360f, ts)) }
                launch { faceScaleAnim.animateTo(1f, spec(0.72f, 380f, ts)) }
                launch { faceAlphaAnim.animateTo(1f, spec(0.90f, 420f, ts)) }
                launch { radiusAnim.animateTo(FACE_ID_SQUARE_RADIUS, spec(0.70f, 420f, ts)) }
                launch { successAnim.animateTo(0f, spec(0.90f, 460f, ts)) }
                launch { errorAnim.animateTo(0f, spec(0.90f, 460f, ts)) }
                launch { saturationAnim.animateTo(1f, spec(0.90f, 460f, ts)) }
                launch { checkAnim.animateTo(0f, spec(1f, 650f, ts)) }
                launch { shakeAnim.animateTo(0f, spec(0.85f, 600f, ts)) }
                launch { cometAlphaAnim.animateTo(0f, spec(1f, 520f, ts)) }
                launch { lensAlphaAnim.animateTo(0f, spec(1f, 520f, ts)) }
                launch { breathWeightAnim.animateTo(0f, spec(1f, 420f, ts)) }
                launch { rippleAnim.animateTo(1f, spec(0.95f, 300f, ts)) }
            }
            // Both are fully transparent after the fades above, so resetting
            // their phase values is invisible and keeps the next cycle clean.
            cometRotAnim.snapTo(0f)
            lensPhaseAnim.snapTo(0f)
            breathWaveState.floatValue = 0f
        }
        onSettled?.invoke(FaceIdState.Idle)
    }

    // ------------------------------------------------------------ Scanning
    private suspend fun runScanning() {
        val ts = timeScale()
        val appearFromRest = isAtIdleRest()

        if (appearFromRest) {
            // Appear phase: replay the entrance from an empty glyph. Every
            // value is snapped before the reveal springs start, so the view
            // never sees an intermediate state.
            scaleAnim.snapTo(0.80f)
            rootAlphaAnim.snapTo(0f)
            frameDrawAnim.snapTo(0f)
            eyeDrawAnim.snapTo(0f)
            noseDrawAnim.snapTo(0f)
            mouthDrawAnim.snapTo(0f)
            glassFillAnim.snapTo(0f)
            faceAlphaAnim.snapTo(1f)
            faceScaleAnim.snapTo(1f)
            radiusAnim.snapTo(FACE_ID_SQUARE_RADIUS)
            successAnim.snapTo(0f)
            errorAnim.snapTo(0f)
            saturationAnim.snapTo(1f)
            checkAnim.snapTo(0f)
            shakeAnim.snapTo(0f)
            rippleAnim.snapTo(1f)
            cometRotAnim.snapTo(0f)
            cometAlphaAnim.snapTo(0f)
            breathWeightAnim.snapTo(0f)
            breathWaveState.floatValue = 0f
            lensPhaseAnim.snapTo(0f)
            lensAlphaAnim.snapTo(0f)
        } else {
            if (cometAlphaAnim.value <= 0.05f) {
                // Hidden comet can safely restart at 12 o'clock.
                cometRotAnim.snapTo(0f)
            }
            if (lensAlphaAnim.value <= 0.05f) {
                // Hidden lens can safely restart from the top-left edge.
                lensPhaseAnim.snapTo(0f)
            }
        }

        coroutineScope {
            if (appearFromRest) {
                launch { scaleAnim.animateTo(1f, spec(0.72f, 380f, ts)) }
                launch { rootAlphaAnim.animateTo(1f, spec(0.88f, 300f, ts)) }
                launch { frameDrawAnim.animateTo(1f, spec(0.92f, 175f, ts)) }
                launch {
                    waitScaled(120f)
                    eyeDrawAnim.animateTo(1f, spec(0.90f, 620f, ts))
                }
                launch {
                    waitScaled(200f)
                    noseDrawAnim.animateTo(1f, spec(0.90f, 620f, ts))
                }
                launch {
                    waitScaled(270f)
                    mouthDrawAnim.animateTo(1f, spec(0.90f, 620f, ts))
                }
                launch {
                    waitScaled(120f)
                    glassFillAnim.animateTo(1f, spec(0.90f, 240f, ts))
                }
            } else {
                launch { scaleAnim.animateTo(1f, spec(0.72f, 380f, ts)) }
                launch { rootAlphaAnim.animateTo(1f, spec(0.88f, 320f, ts)) }
                launch { frameDrawAnim.animateTo(1f, spec(0.92f, 220f, ts)) }
                launch { eyeDrawAnim.animateTo(1f, spec(0.90f, 500f, ts)) }
                launch { noseDrawAnim.animateTo(1f, spec(0.90f, 500f, ts)) }
                launch { mouthDrawAnim.animateTo(1f, spec(0.90f, 500f, ts)) }
                launch { glassFillAnim.animateTo(1f, spec(0.90f, 300f, ts)) }
            }

            // Restore targets shared by every non-rest entry path.
            launch { faceScaleAnim.animateTo(1f, spec(0.74f, 400f, ts)) }
            launch { faceAlphaAnim.animateTo(1f, spec(0.90f, 420f, ts)) }
            launch { radiusAnim.animateTo(FACE_ID_SQUARE_RADIUS, spec(0.70f, 420f, ts)) }
            launch { successAnim.animateTo(0f, spec(0.90f, 700f, ts)) }
            launch { errorAnim.animateTo(0f, spec(0.90f, 800f, ts)) }
            launch { saturationAnim.animateTo(1f, spec(0.90f, 600f, ts)) }
            launch { checkAnim.animateTo(0f, spec(1f, 700f, ts)) }
            launch { shakeAnim.animateTo(0f, spec(0.85f, 500f, ts)) }
            launch { rippleAnim.animateTo(1f, spec(0.95f, 260f, ts)) }

            launch {
                waitScaled(if (appearFromRest) 390f else 120f)
                launch { cometAlphaAnim.animateTo(1f, spec(1f, 220f, ts)) }
                launch { lensAlphaAnim.animateTo(1f, spec(1f, 220f, ts)) }
                launch { breathWeightAnim.animateTo(1f, spec(1f, 150f, ts)) }
                scanningLoop()
            }
        }
    }

    private suspend fun scanningLoop() {
        var rotations = cometRotAnim.value
        var lensPosition = lensPhaseAnim.value
        var elapsed = 0f
        var last = withFrameNanos { it }
        while (true) {
            val now = withFrameNanos { it }
            val rawDt = ((now - last) * 1e-9f).coerceIn(0f, 0.05f)
            last = now
            val dt = rawDt * timeScale()
            elapsed += dt

            val previousCycle = floor(rotations).toInt()
            rotations += dt / FACE_ID_COMET_PERIOD_SECONDS
            cometRotAnim.snapTo(rotations)
            if (floor(rotations).toInt() > previousCycle) {
                onScanCycle?.invoke()
            }

            lensPosition += dt / FACE_ID_LENS_PERIOD_SECONDS
            if (lensPosition >= 1f) lensPosition -= 1f
            lensPhaseAnim.snapTo(lensPosition)

            val phase = (elapsed / FACE_ID_BREATH_PERIOD_SECONDS) % 1f
            breathWaveState.floatValue = 0.5f - 0.5f * cos(TAU * phase)
        }
    }

    // ------------------------------------------------------------- Success
    private suspend fun runSuccess() {
        val ts = timeScale()
        coroutineScope {
            // 0-120 ms: comet accelerates out and fades; lens flashes once.
            launch {
                launch {
                    cometRotAnim.animateTo(cometRotAnim.value + 0.42f, spec(0.95f, 950f, ts))
                }
                cometAlphaAnim.animateTo(0f, spec(1f, 750f, ts))
            }
            launch {
                if (lensAlphaAnim.value < 0.05f) lensPhaseAnim.snapTo(0.06f)
                launch { lensAlphaAnim.animateTo(1f, spec(1f, 5200f, ts)) }
                val p = lensPhaseAnim.value
                val target = if (p <= 0.78f) 0.90f else 1.06f
                launch { lensPhaseAnim.animateTo(target, spec(0.94f, 950f, ts)) }
                launch {
                    waitScaled(55f)
                    lensAlphaAnim.animateTo(0f, spec(1f, 1150f, ts))
                }
            }
            launch { breathWeightAnim.animateTo(0f, spec(1f, 300f, ts)) }
            launch { shakeAnim.animateTo(0f, spec(0.85f, 500f, ts)) }

            // Restore in case Success interrupted an entrance or another state.
            launch { rootAlphaAnim.animateTo(1f, spec(0.90f, 450f, ts)) }
            launch { frameDrawAnim.animateTo(1f, spec(0.92f, 260f, ts)) }
            launch { eyeDrawAnim.animateTo(1f, spec(0.90f, 450f, ts)) }
            launch { noseDrawAnim.animateTo(1f, spec(0.90f, 450f, ts)) }
            launch { mouthDrawAnim.animateTo(1f, spec(0.90f, 450f, ts)) }
            launch { glassFillAnim.animateTo(1f, spec(0.90f, 360f, ts)) }
            launch { errorAnim.animateTo(0f, spec(0.90f, 800f, ts)) }
            launch { saturationAnim.animateTo(1f, spec(0.90f, 600f, ts)) }
            launch { rippleAnim.animateTo(1f, spec(0.95f, 420f, ts)) }
            launch { checkAnim.animateTo(0f, spec(1f, 900f, ts)) }

            // 80-420 ms: glass shifts into successTint while the frame morphs.
            launch {
                waitScaled(80f)
                successAnim.animateTo(1f, spec(0.82f, 280f, ts))
            }
            launch {
                waitScaled(120f)
                launch { radiusAnim.animateTo(FACE_ID_CIRCLE_RADIUS, spec(0.70f, 420f, ts)) }
                launch { faceScaleAnim.animateTo(0.4f, spec(0.85f, 380f, ts)) }
                faceAlphaAnim.animateTo(0f, spec(1f, 380f, ts))
            }

            // 300-700 ms: checkmark, pop, and the expanding glass ripple.
            launch {
                waitScaled(300f)
                launch {
                    checkAnim.animateTo(1f, spec(0.70f, 580f, ts))
                }
                launch {
                    launch { scaleAnim.animateTo(1.06f, spec(0.50f, 950f, ts)) }
                    waitScaled(135f)
                    scaleAnim.animateTo(1f, spec(0.58f, 380f, ts))
                }
                launch {
                    rippleAnim.snapTo(0f)
                    rippleAnim.animateTo(1f, spec(0.93f, 112f, ts))
                }
            }
        }
        onSettled?.invoke(FaceIdState.Success)
    }

    // ------------------------------------------------------------- Failure
    private suspend fun runFailure() {
        val ts = timeScale()
        coroutineScope {
            // 0-120 ms: error tint floods the glass, desaturation begins.
            launch { errorAnim.animateTo(1f, spec(0.92f, 1100f, ts)) }
            launch { successAnim.animateTo(0f, spec(0.90f, 800f, ts)) }
            launch { saturationAnim.animateTo(0f, spec(0.95f, 520f, ts)) }
            launch { cometAlphaAnim.animateTo(0f, spec(1f, 500f, ts)) }
            launch { breathWeightAnim.animateTo(0f, spec(1f, 400f, ts)) }
            launch { rippleAnim.animateTo(1f, spec(0.95f, 420f, ts)) }

            // Restore targets so Failure is safe to trigger from any frame.
            launch { rootAlphaAnim.animateTo(1f, spec(0.90f, 450f, ts)) }
            launch { frameDrawAnim.animateTo(1f, spec(0.92f, 260f, ts)) }
            launch { eyeDrawAnim.animateTo(1f, spec(0.90f, 450f, ts)) }
            launch { noseDrawAnim.animateTo(1f, spec(0.90f, 450f, ts)) }
            launch { mouthDrawAnim.animateTo(1f, spec(0.90f, 450f, ts)) }
            launch { glassFillAnim.animateTo(1f, spec(0.90f, 360f, ts)) }
            launch { faceScaleAnim.animateTo(1f, spec(0.74f, 420f, ts)) }
            launch { faceAlphaAnim.animateTo(1f, spec(0.90f, 420f, ts)) }
            launch { radiusAnim.animateTo(FACE_ID_SQUARE_RADIUS, spec(0.70f, 420f, ts)) }
            launch { checkAnim.animateTo(0f, spec(1f, 700f, ts)) }

            // Lens sweep flashes errorTint across the glyph once.
            launch {
                if (lensAlphaAnim.value < 0.05f) lensPhaseAnim.snapTo(0.06f)
                launch { lensAlphaAnim.animateTo(1f, spec(1f, 5200f, ts)) }
                val p = lensPhaseAnim.value
                val target = if (p <= 0.78f) 0.92f else 1.06f
                launch { lensPhaseAnim.animateTo(target, spec(0.94f, 950f, ts)) }
                launch {
                    waitScaled(55f)
                    lensAlphaAnim.animateTo(0f, spec(1f, 1150f, ts))
                }
            }

            // Damped horizontal shake: quick throw, under-damped release,
            // then a critically damped catch so it stops cleanly.
            launch {
                launch { shakeAnim.animateTo(-9f, spec(0.90f, 4200f, ts)) }
                waitScaled(60f)
                launch { shakeAnim.animateTo(0f, spec(0.12f, 1300f, ts)) }
                waitScaled(300f)
                shakeAnim.animateTo(0f, spec(0.95f, 900f, ts))
            }

            // Scale dip to 0.97 and back.
            launch { scaleAnim.animateTo(0.97f, spec(0.72f, 1100f, ts)) }
            launch {
                waitScaled(330f)
                scaleAnim.animateTo(1f, spec(0.56f, 340f, ts))
            }

            // 200 ms desaturate + 500 ms hold.
            waitScaled(700f)
        }
        onSettled?.invoke(FaceIdState.Failure)

        // If the caller keeps state == Failure, settle the visuals back to
        // Idle on their own. If the caller switches to Idle inside
        // onSettled(Failure), this scope is cancelled and Idle takes over.
        coroutineScope {
            launch { errorAnim.animateTo(0f, spec(0.90f, 420f, ts)) }
            launch { successAnim.animateTo(0f, spec(0.90f, 420f, ts)) }
            launch { saturationAnim.animateTo(1f, spec(0.90f, 420f, ts)) }
            launch { shakeAnim.animateTo(0f, spec(0.86f, 520f, ts)) }
            launch { scaleAnim.animateTo(1f, spec(0.60f, 360f, ts)) }
            launch { cometAlphaAnim.animateTo(0f, spec(1f, 420f, ts)) }
            launch { breathWeightAnim.animateTo(0f, spec(1f, 420f, ts)) }
            launch { lensAlphaAnim.animateTo(0f, spec(1f, 420f, ts)) }
            launch { checkAnim.animateTo(0f, spec(1f, 650f, ts)) }
            launch { faceAlphaAnim.animateTo(1f, spec(0.90f, 420f, ts)) }
            launch { faceScaleAnim.animateTo(1f, spec(0.72f, 380f, ts)) }
            launch { radiusAnim.animateTo(FACE_ID_SQUARE_RADIUS, spec(0.70f, 420f, ts)) }
            launch { rootAlphaAnim.animateTo(1f, spec(0.90f, 380f, ts)) }
            launch { frameDrawAnim.animateTo(1f, spec(0.92f, 260f, ts)) }
            launch { eyeDrawAnim.animateTo(1f, spec(0.90f, 500f, ts)) }
            launch { noseDrawAnim.animateTo(1f, spec(0.90f, 500f, ts)) }
            launch { mouthDrawAnim.animateTo(1f, spec(0.90f, 500f, ts)) }
            launch { glassFillAnim.animateTo(1f, spec(0.90f, 360f, ts)) }
            launch { rippleAnim.animateTo(1f, spec(0.95f, 300f, ts)) }
        }
        breathWaveState.floatValue = 0f
        lensPhaseAnim.snapTo(0f)
        cometRotAnim.snapTo(0f)
        onSettled?.invoke(FaceIdState.Idle)
    }
}

/**
 * Native Liquid Glass Face ID animation. All motion is spring driven and
 * fully interruptible: changing [state] mid-flight retargets every property
 * from its current value and velocity.
 *
 * @param onScanCycle invoked once per full clockwise comet rotation while Scanning.
 * @param onSettled invoked when a state's choreography settles. Failure also
 * settles its visuals back to Idle; if the caller keeps [state] as Failure this
 * is reported as a final Idle settle after the Failure settle.
 */
@Composable
fun FaceIdScanAnimation(
    state: FaceIdState,
    modifier: Modifier = Modifier,
    size: Dp = 96.dp,
    tint: Color = Color.White,
    successTint: Color = Color(0xFF34C759),
    errorTint: Color = Color(0xFFFF453A),
    glass: Boolean = true,
    onScanCycle: (() -> Unit)? = null,
    onSettled: ((FaceIdState) -> Unit)? = null,
) {
    val timeScale = LocalFaceIdTimeScale.current
    val latestTimeScale = rememberUpdatedState(timeScale)
    val latestOnScanCycle = rememberUpdatedState(onScanCycle)
    val latestOnSettled = rememberUpdatedState(onSettled)

    val motion = remember { FaceIdMotion() }
    motion.timeScaleProvider = { latestTimeScale.value }
    motion.onScanCycle = { latestOnScanCycle.value?.invoke() }
    motion.onSettled = { settled -> latestOnSettled.value?.invoke(settled) }

    val geometry = remember { FaceIdGlyphGeometry() }
    val brushes = remember(tint, successTint, errorTint) { FaceIdBrushes(tint, successTint, errorTint) }
    val refraction = remember { createLensRefractionOrNull() }
    // Read inside the draw / layer lambdas so toggling Glass takes effect
    // immediately, even if a cache block is not rebuilt on recomposition.
    val latestGlass = rememberUpdatedState(glass)
    val latestRefraction = rememberUpdatedState(refraction)
    val latestBrushes = rememberUpdatedState(brushes)

    LaunchedEffect(state) {
        motion.run(state)
    }

    val stateLabel = when (state) {
        FaceIdState.Idle -> "Face ID, idle"
        FaceIdState.Scanning -> "Face ID, scanning"
        FaceIdState.Success -> "Face ID, verified"
        FaceIdState.Failure -> "Face ID, not recognised"
    }

    Box(
        modifier = modifier
            .size(size)
            .semantics(mergeDescendants = true) {
                contentDescription = stateLabel
                stateDescription = state.name
            },
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .then(
                    if (refraction != null) {
                        Modifier.graphicsLayer {
                            // The AGSL lens lives on this layer, so the whole
                            // glyph refracts without an extra render pass.
                            val lens = latestRefraction.value
                            if (lens != null) {
                                lens.configureLayer(this, motion, latestGlass.value)
                            } else {
                                renderEffect = null
                            }
                        }
                    } else {
                        Modifier
                    },
                )
                .drawWithCache {
                    val unit = this.size.minDimension / FACE_ID_VIEWPORT
                    val origin = Offset(
                        (this.size.width - FACE_ID_VIEWPORT * unit) * 0.5f,
                        (this.size.height - FACE_ID_VIEWPORT * unit) * 0.5f,
                    )
                    onDrawBehind {
                        drawFaceIdGlyph(
                            geometry = geometry,
                            brushes = latestBrushes.value,
                            values = motion,
                            glass = latestGlass.value,
                            shaderLens = latestRefraction.value != null,
                            origin = origin,
                            unit = unit,
                        )
                    }
                },
        )
    }
}
