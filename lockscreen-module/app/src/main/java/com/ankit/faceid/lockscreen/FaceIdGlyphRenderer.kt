package com.ankit.faceid.lockscreen

import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.RadialGradient
import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.graphics.SweepGradient
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

internal const val VIEWPORT = 100f
private const val CENTER = 50f
internal const val SQUARE_RADIUS = 30f
internal const val CIRCLE_RADIUS = 50f
private const val COMET_ARC_FRACTION = 110f / 360f
internal const val COMET_PERIOD_SECONDS = 0.9f
internal const val LENS_PERIOD_SECONDS = 1.4f
internal const val BREATH_PERIOD_SECONDS = 1.2f
private const val BREATH_AMOUNT = 0.022f
private const val LENS_BAND_HALF_WIDTH = 14f
private const val LENS_TRAVEL = 82f
private const val MAX_FRAME_RADIUS = 46f
private const val TAU = (PI * 2.0).toFloat()

private const val COLOR_WHITE = 0xFFFFFFFF.toInt()
private const val COLOR_BLACK = 0xFF000000.toInt()
private const val COLOR_SUCCESS = 0xFF34C759.toInt()
private const val COLOR_ERROR = 0xFFFF453A.toInt()
private const val COLOR_NEUTRAL = 0xFFC9CED6.toInt()

// Travel direction of the diagonal lens: 30 degrees below horizontal.
private val LENS_DIR_X = cos(PI.toFloat() / 6f)
private val LENS_DIR_Y = sin(PI.toFloat() / 6f)

/** Snapshot of every animated property consumed by the vector renderer. */
internal interface FaceIdRenderState {
    val baseScale: Float
    val rootAlpha: Float
    val frameDraw: Float
    val eyeDraw: Float
    val noseDraw: Float
    val mouthDraw: Float
    val glassFill: Float
    val faceScale: Float
    val faceAlpha: Float
    val radiusParam: Float
    val successMix: Float
    val errorMix: Float
    val saturation: Float
    val checkDraw: Float
    val shakeX: Float
    val cometRot: Float
    val cometAlpha: Float
    val breathWeight: Float
    val breathWave: Float
    val lensPhase: Float
    val lensAlpha: Float
    val rippleProgress: Float
}

/*
 * Pure Android Canvas port of the Compose renderer. Every Path, Paint,
 * Shader and array is allocated once; drawing only mutates paint state.
 */
internal class FaceIdGlyphRenderer {
    private val frame = Path()
    private val outerClip = Path()
    private val frameTrim = Path()
    private val faceTrim = Path()

    private val eyeLeft = Path().apply {
        moveTo(36f, 35.5f)
        lineTo(36f, 44.5f)
    }
    private val eyeRight = Path().apply {
        moveTo(64f, 35.5f)
        lineTo(64f, 44.5f)
    }
    private val nose = Path().apply {
        moveTo(50f, 34.5f)
        lineTo(50f, 49.5f)
        cubicTo(50f, 53.3f, 53.5f, 54.4f, 55.7f, 51.4f)
    }
    private val mouth = Path().apply {
        moveTo(38f, 60f)
        cubicTo(42.2f, 70.6f, 57.8f, 70.6f, 62f, 60f)
    }
    private val check = Path().apply {
        moveTo(33.2f, 51.2f)
        lineTo(44.4f, 62.4f)
        lineTo(67.2f, 38.4f)
    }

    private val measure = PathMeasure()
    private val pos = FloatArray(2)
    private val tan = FloatArray(2)
    private var builtRadius = Float.NaN
    private var builtOuterRadius = Float.NaN

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val paletteBase = GlassPalette(COLOR_WHITE, isBase = true)
    private val paletteSuccess = GlassPalette(COLOR_SUCCESS, isBase = false)
    private val paletteError = GlassPalette(COLOR_ERROR, isBase = false)
    private val paletteNeutral = GlassPalette(COLOR_NEUTRAL, isBase = false)

    private val innerShadow: Shader = LinearGradient(
        0f, 4f, 0f, 96f,
        intArrayOf(
            withAlpha(COLOR_BLACK, 0.46f),
            withAlpha(COLOR_BLACK, 0.16f),
            withAlpha(COLOR_BLACK, 0.04f),
        ),
        floatArrayOf(0f, 0.55f, 1f),
        Shader.TileMode.CLAMP,
    )

    // ---- AGSL lens (API 33+, always available on the module's Android 17 target) ----
    private var lensShader: RuntimeShader? = null

    val lensEffect: RenderEffect? = runCatching {
        val shader = RuntimeShader(AGSL_LENS_SHADER)
        lensShader = shader
        RenderEffect.createRuntimeShaderEffect(shader, "content")
    }.getOrNull()

    /**
     * Updates the AGSL uniforms for this frame. Returns true when the shader
     * lens is active, in which case the vector lens sheen is dialled down.
     */
    fun updateLens(
        width: Int,
        height: Int,
        unit: Float,
        originX: Float,
        originY: Float,
        values: FaceIdRenderState,
        glass: Boolean,
    ): Boolean {
        val shader = lensShader ?: return false
        if (!glass) return false
        val rootA = values.rootAlpha.coerceIn(0f, 1f)
        val lensA = values.lensAlpha.coerceIn(0f, 1f) * rootA
        if (lensA <= 0.005f || width <= 0 || height <= 0) return false

        val s = values.successMix.coerceIn(0f, 1f)
        val e = values.errorMix.coerceIn(0f, 1f)
        val sat = values.saturation.coerceIn(0f, 1f)
        val wSuccess = s * (1f - e)
        val wError = e
        val neutralWeight = ((wSuccess + wError) * (1f - sat)).coerceIn(0f, 1f)

        val breath = 1f + values.breathWave.coerceIn(0f, 1f) *
            values.breathWeight.coerceIn(0f, 1f) * BREATH_AMOUNT
        val totalScale = values.baseScale * breath
        val travel = -LENS_TRAVEL + 2f * LENS_TRAVEL * values.lensPhase.coerceIn(-0.5f, 1.5f)
        val localX = CENTER + values.shakeX + LENS_DIR_X * travel * totalScale
        val localY = CENTER + LENS_DIR_Y * travel * totalScale
        val centerX = originX + localX * unit
        val centerY = originY + localY * unit
        val halfWidth = LENS_BAND_HALF_WIDTH * unit * totalScale.coerceAtLeast(0.1f)
        var tint = lerpColor(COLOR_WHITE, COLOR_SUCCESS, s * 0.42f)
        tint = lerpColor(tint, COLOR_ERROR, e * 0.78f)
        tint = lerpColor(tint, COLOR_NEUTRAL, neutralWeight)

        shader.setFloatUniform("lensCenter", centerX, centerY)
        shader.setFloatUniform("lensDir", LENS_DIR_X, LENS_DIR_Y)
        shader.setFloatUniform("bandHalfWidth", halfWidth)
        shader.setFloatUniform("refractStrength", halfWidth * 0.105f)
        shader.setFloatUniform("lensAlpha", lensA)
        shader.setFloatUniform("tint", Color.red(tint) / 255f, Color.green(tint) / 255f, Color.blue(tint) / 255f, 1f)
        return true
    }

    fun draw(
        canvas: Canvas,
        values: FaceIdRenderState,
        unit: Float,
        originX: Float,
        originY: Float,
        shaderLens: Boolean,
    ) {
        val rootAlpha = values.rootAlpha.coerceIn(0f, 1f)
        if (rootAlpha <= 0.0005f) return

        ensureFrame(values.radiusParam)
        val lensA = values.lensAlpha.coerceIn(0f, 1f) * rootAlpha
        val lensOverlayScale = if (shaderLens && lensA > 0.005f) 0.55f else 1f

        canvas.save()
        canvas.translate(originX, originY)
        canvas.scale(unit, unit)
        drawGlyphLocal(canvas, values, lensOverlayScale)
        canvas.restore()
    }

    private fun drawGlyphLocal(
        canvas: Canvas,
        values: FaceIdRenderState,
        lensOverlayScale: Float,
    ) {
        activeCanvas = canvas
        val rootA = values.rootAlpha.coerceIn(0f, 1f)
        val s = values.successMix.coerceIn(0f, 1f)
        val e = values.errorMix.coerceIn(0f, 1f)
        val sat = values.saturation.coerceIn(0f, 1f)

        val wBase = (1f - s) * (1f - e)
        val wSuccess = s * (1f - e)
        val wError = e
        val successW = wSuccess * sat
        val errorW = wError * sat
        val neutralW = (wSuccess + wError) * (1f - sat)

        var accent = lerpColor(COLOR_WHITE, COLOR_SUCCESS, s)
        accent = lerpColor(accent, COLOR_ERROR, e)
        accent = desaturate(accent, sat)

        val frameP = values.frameDraw.coerceIn(0f, 1f)
        val faceA = values.faceAlpha.coerceIn(0f, 1f) * rootA
        val glassA = values.glassFill.coerceIn(0f, 1f) * rootA
        val rimReveal = ((frameP - 0.45f) * 2.2f).coerceIn(0f, 1f)
        val rimA = glassA * rimReveal
        val cometA = values.cometAlpha.coerceIn(0f, 1f) * rootA
        val lensA = values.lensAlpha.coerceIn(0f, 1f) * rootA

        val breath = 1f + values.breathWave.coerceIn(0f, 1f) *
            values.breathWeight.coerceIn(0f, 1f) * BREATH_AMOUNT
        val totalScale = values.baseScale * breath

        canvas.save()
        canvas.translate(values.shakeX, 0f)
        canvas.scale(totalScale, totalScale, CENTER, CENTER)

        // 1. Soft outer glow, scanning only.
        if (cometA > 0.0005f) {
            drawGlowStroke(frame, accent, cometA * 0.040f, 36f)
            drawGlowStroke(frame, accent, cometA * 0.065f, 22f)
            drawGlowStroke(frame, accent, cometA * 0.095f, 13f)
            drawGlowStroke(frame, accent, cometA * 0.130f, 8.8f)
        }

        // 2. Translucent liquid body.
        if (glassA > 0.0005f) {
            canvas.save()
            canvas.clipPath(frame)
            if (wBase > 0.0005f) {
                setupFill(paletteBase.fill, glassA * wBase)
                canvas.drawRect(0f, 0f, VIEWPORT, VIEWPORT, fillPaint)
            }
            if (successW > 0.0005f) {
                setupFill(paletteSuccess.fill, glassA * successW)
                canvas.drawRect(0f, 0f, VIEWPORT, VIEWPORT, fillPaint)
            }
            if (errorW > 0.0005f) {
                setupFill(paletteError.fill, glassA * errorW)
                canvas.drawRect(0f, 0f, VIEWPORT, VIEWPORT, fillPaint)
            }
            if (neutralW > 0.0005f) {
                setupFill(paletteNeutral.fill, glassA * neutralW)
                canvas.drawRect(0f, 0f, VIEWPORT, VIEWPORT, fillPaint)
            }
            canvas.restore()
        }

        // 3. Inner shadow for thickness + inner refractive gloss.
        if (rimA > 0.0005f) {
            canvas.save()
            canvas.clipPath(frame)
            setupStroke(COLOR_BLACK, rimA * 0.92f, 13f, shader = innerShadow)
            canvas.drawPath(frame, strokePaint)
            if (wBase > 0.0005f) {
                setupStroke(COLOR_WHITE, rimA * wBase * 0.50f, 2.1f, BlendMode.SCREEN, paletteBase.innerRim)
                canvas.drawPath(frame, strokePaint)
            }
            if (successW > 0.0005f) {
                setupStroke(COLOR_WHITE, rimA * successW * 0.50f, 2.1f, BlendMode.SCREEN, paletteSuccess.innerRim)
                canvas.drawPath(frame, strokePaint)
            }
            if (errorW > 0.0005f) {
                setupStroke(COLOR_WHITE, rimA * errorW * 0.50f, 2.1f, BlendMode.SCREEN, paletteError.innerRim)
                canvas.drawPath(frame, strokePaint)
            }
            if (neutralW > 0.0005f) {
                setupStroke(COLOR_WHITE, rimA * neutralW * 0.50f, 2.1f, BlendMode.SCREEN, paletteNeutral.innerRim)
                canvas.drawPath(frame, strokePaint)
            }
            canvas.restore()
        }

        // 4. Face: capsule eyes, hooked nose, soft upward smile.
        if (faceA > 0.0005f) {
            canvas.save()
            canvas.scale(values.faceScale, values.faceScale, CENTER, CENTER)
            drawTrimmedPath(eyeLeft, values.eyeDraw, accent, faceA, 5.4f)
            drawTrimmedPath(eyeRight, values.eyeDraw, accent, faceA, 5.4f)
            drawTrimmedPath(nose, values.noseDraw, accent, faceA, 5.0f)
            drawTrimmedPath(mouth, values.mouthDraw, accent, faceA, 5.2f)
            canvas.restore()
        }

        // 5. Checkmark with a tiny spring overshoot on its scale.
        val checkP = values.checkDraw
        if (checkP > 0.0005f) {
            val overshoot = (checkP - 1f).coerceAtLeast(0f)
            val checkScale = 1f + overshoot * 0.55f
            canvas.save()
            canvas.scale(checkScale, checkScale, CENTER, CENTER)
            drawTrimmedPath(check, checkP, accent, rootA, 6.3f)
            canvas.restore()
        }

        // 6. Frame + liquid rim, or a clean flat stroke.
        if (rimA > 0.0005f) {
            setupStroke(COLOR_BLACK, rimA * 0.30f, 9.0f)
            canvas.drawPath(frame, strokePaint)

            if (wBase > 0.0005f) {
                setupStroke(COLOR_WHITE, rimA * wBase, 7.5f, shader = paletteBase.rim)
                canvas.drawPath(frame, strokePaint)
            }
            if (successW > 0.0005f) {
                setupStroke(COLOR_WHITE, rimA * successW, 7.5f, shader = paletteSuccess.rim)
                canvas.drawPath(frame, strokePaint)
            }
            if (errorW > 0.0005f) {
                setupStroke(COLOR_WHITE, rimA * errorW, 7.5f, shader = paletteError.rim)
                canvas.drawPath(frame, strokePaint)
            }
            if (neutralW > 0.0005f) {
                setupStroke(COLOR_WHITE, rimA * neutralW, 7.5f, shader = paletteNeutral.rim)
                canvas.drawPath(frame, strokePaint)
            }

            if (wBase > 0.0005f) {
                setupStroke(COLOR_WHITE, rimA * wBase, 1.75f, BlendMode.SCREEN, paletteBase.secondaryRim)
                canvas.drawPath(frame, strokePaint)
                setupStroke(COLOR_WHITE, rimA * wBase * 0.52f, 1.35f, BlendMode.SCREEN, paletteBase.innerRim)
                canvas.drawPath(frame, strokePaint)
            }
            if (successW > 0.0005f) {
                setupStroke(COLOR_WHITE, rimA * successW, 1.75f, BlendMode.SCREEN, paletteSuccess.secondaryRim)
                canvas.drawPath(frame, strokePaint)
                setupStroke(COLOR_WHITE, rimA * successW * 0.52f, 1.35f, BlendMode.SCREEN, paletteSuccess.innerRim)
                canvas.drawPath(frame, strokePaint)
            }
            if (errorW > 0.0005f) {
                setupStroke(COLOR_WHITE, rimA * errorW, 1.75f, BlendMode.SCREEN, paletteError.secondaryRim)
                canvas.drawPath(frame, strokePaint)
                setupStroke(COLOR_WHITE, rimA * errorW * 0.52f, 1.35f, BlendMode.SCREEN, paletteError.innerRim)
                canvas.drawPath(frame, strokePaint)
            }
            if (neutralW > 0.0005f) {
                setupStroke(COLOR_WHITE, rimA * neutralW, 1.75f, BlendMode.SCREEN, paletteNeutral.secondaryRim)
                canvas.drawPath(frame, strokePaint)
                setupStroke(COLOR_WHITE, rimA * neutralW * 0.52f, 1.35f, BlendMode.SCREEN, paletteNeutral.innerRim)
                canvas.drawPath(frame, strokePaint)
            }
        } else if (frameP > 0.0005f) {
            drawTrimmedPath(frame, frameP, accent, rootA, 7.5f)
        }

        // 7. Expanding ripple after success.
        val rippleP = values.rippleProgress.coerceIn(0f, 1f)
        if (rippleP < 0.999f) {
            val rippleScale = 1f + 0.35f * rippleP
            val rippleA = 0.55f * (1f - rippleP) * rootA
            canvas.save()
            canvas.scale(rippleScale, rippleScale, CENTER, CENTER)
            val rippleWeight = (successW + neutralW).coerceIn(0f, 1f)
            if (rippleWeight > 0.0005f) {
                setupStroke(
                    COLOR_WHITE,
                    rippleA * rippleWeight,
                    1.8f,
                    BlendMode.SCREEN,
                    if (successW > neutralW) paletteSuccess.rim else paletteNeutral.rim,
                )
                canvas.drawPath(frame, strokePaint)
            }
            canvas.restore()
        }

        // 8. Comet: layered fading tail and hot head riding on the rim.
        if (cometA > 0.0005f) {
            val rot = values.cometRot
            val head = ((rot % 1f) + 1f) % 1f
            drawCometArc(head, 1.00f, accent, cometA * 0.20f, 8.6f, BlendMode.SCREEN)
            drawCometArc(head, 0.68f, accent, cometA * 0.34f, 8.6f, BlendMode.SCREEN)
            drawCometArc(head, 0.42f, accent, cometA * 0.58f, 8.6f, BlendMode.SCREEN)
            drawCometArc(head, 0.20f, lerpColor(accent, COLOR_WHITE, 0.55f), cometA, 7.2f, BlendMode.PLUS)

            measure.setPath(frame, false)
            val length = measure.length
            if (length > 0f) {
                measure.getPosTan(length * head, pos, tan)
                canvas.save()
                canvas.translate(pos[0], pos[1])
                if (wBase > 0.0005f) {
                    setupFill(paletteBase.glow, cometA * wBase, BlendMode.PLUS)
                    canvas.drawCircle(0f, 0f, 11f, fillPaint)
                }
                if (successW > 0.0005f) {
                    setupFill(paletteSuccess.glow, cometA * successW, BlendMode.PLUS)
                    canvas.drawCircle(0f, 0f, 11f, fillPaint)
                }
                if (errorW > 0.0005f) {
                    setupFill(paletteError.glow, cometA * errorW, BlendMode.PLUS)
                    canvas.drawCircle(0f, 0f, 11f, fillPaint)
                }
                if (neutralW > 0.0005f) {
                    setupFill(paletteNeutral.glow, cometA * neutralW, BlendMode.PLUS)
                    canvas.drawCircle(0f, 0f, 11f, fillPaint)
                }
                setupFill(null, 1f, BlendMode.PLUS)
                fillPaint.color = lerpColor(accent, COLOR_WHITE, 0.72f)
                fillPaint.alpha = alphaToInt(cometA)
                canvas.drawCircle(0f, 0f, 3.3f, fillPaint)
                canvas.restore()
            }
        }

        // 9. Diagonal liquid lens: band axis at 120 degrees, travelling
        // top-left to bottom-right, clipped to the glyph bounds.
        if (lensA > 0.0005f) {
            val travel = -LENS_TRAVEL + 2f * LENS_TRAVEL * values.lensPhase.coerceIn(-0.5f, 1.5f)
            val layerA = lensA * lensOverlayScale
            canvas.save()
            canvas.clipPath(outerClip)
            canvas.rotate(30f, CENTER, CENTER)
            canvas.translate(travel, 0f)
            if (wBase > 0.0005f) {
                setupFill(paletteBase.lens, layerA * wBase, BlendMode.SCREEN)
                canvas.drawRect(-LENS_BAND_HALF_WIDTH, -90f, LENS_BAND_HALF_WIDTH, 90f, fillPaint)
            }
            if (successW > 0.0005f) {
                setupFill(paletteSuccess.lens, layerA * successW, BlendMode.SCREEN)
                canvas.drawRect(-LENS_BAND_HALF_WIDTH, -90f, LENS_BAND_HALF_WIDTH, 90f, fillPaint)
            }
            if (errorW > 0.0005f) {
                setupFill(paletteError.lens, layerA * errorW, BlendMode.SCREEN)
                canvas.drawRect(-LENS_BAND_HALF_WIDTH, -90f, LENS_BAND_HALF_WIDTH, 90f, fillPaint)
            }
            if (neutralW > 0.0005f) {
                setupFill(paletteNeutral.lens, layerA * neutralW, BlendMode.SCREEN)
                canvas.drawRect(-LENS_BAND_HALF_WIDTH, -90f, LENS_BAND_HALF_WIDTH, 90f, fillPaint)
            }
            canvas.restore()
        }

        canvas.restore()
    }

    // ------------------------------------------------------------ paint helpers

    private fun setupFill(shader: Shader?, alpha: Float, blend: BlendMode = BlendMode.SRC_OVER) {
        fillPaint.shader = shader
        fillPaint.color = COLOR_WHITE
        fillPaint.blendMode = blend
        fillPaint.alpha = alphaToInt(alpha)
    }

    private fun setupStroke(
        color: Int,
        alpha: Float,
        width: Float,
        blend: BlendMode = BlendMode.SRC_OVER,
        shader: Shader? = null,
    ) {
        strokePaint.shader = shader
        strokePaint.color = color
        strokePaint.strokeWidth = width
        strokePaint.blendMode = blend
        strokePaint.alpha = alphaToInt(alpha)
    }

    private fun alphaToInt(alpha: Float): Int = (alpha.coerceIn(0f, 1f) * 255f + 0.5f).toInt()

    private lateinit var activeCanvas: Canvas

    private fun drawGlowStroke(path: Path, color: Int, alpha: Float, width: Float) {
        setupStroke(color, alpha, width, BlendMode.PLUS)
        activeCanvas.drawPath(path, strokePaint)
    }

    private fun drawTrimmedPath(
        source: Path,
        progress: Float,
        color: Int,
        alpha: Float,
        strokeWidth: Float,
    ) {
        val p = progress.coerceIn(0f, 1f)
        if (p <= 0.0005f || alpha <= 0.0005f) return
        setupStroke(color, alpha, strokeWidth)
        if (p >= 0.9995f) {
            activeCanvas.drawPath(source, strokePaint)
            return
        }
        measure.setPath(source, false)
        val length = measure.length
        faceTrim.rewind()
        if (length > 0f && measure.getSegment(0f, length * p, faceTrim, true)) {
            activeCanvas.drawPath(faceTrim, strokePaint)
        }
    }

    private fun drawCometArc(
        head: Float,
        arcFraction: Float,
        color: Int,
        alpha: Float,
        strokeWidth: Float,
        blend: BlendMode,
    ) {
        val arc = COMET_ARC_FRACTION * arcFraction
        if (arc <= 0f || alpha <= 0.0005f) return
        measure.setPath(frame, false)
        val length = measure.length
        if (length <= 0f) return
        setupStroke(color, alpha, strokeWidth, blend)
        val start = head - arc
        if (start < 0f) {
            frameTrim.rewind()
            if (measure.getSegment(length * (1f + start), length, frameTrim, true)) {
                activeCanvas.drawPath(frameTrim, strokePaint)
            }
            if (head > 0.0005f) {
                frameTrim.rewind()
                if (measure.getSegment(0f, length * head, frameTrim, true)) {
                    activeCanvas.drawPath(frameTrim, strokePaint)
                }
            }
        } else {
            frameTrim.rewind()
            if (measure.getSegment(length * start, length * head, frameTrim, true)) {
                activeCanvas.drawPath(frameTrim, strokePaint)
            }
        }
    }

    // ------------------------------------------------------------- frame geometry

    private fun ensureFrame(radiusParam: Float) {
        val radius = radiusParam.coerceIn(0f, MAX_FRAME_RADIUS)
        if (radius != builtRadius) {
            frame.rewind()
            buildRoundedSquare(frame, 4f, 4f, 96f, 96f, radius)
            builtRadius = radius
        }
        val outerRadius = (radius + 3.75f).coerceAtMost(49.75f)
        if (outerRadius != builtOuterRadius) {
            outerClip.rewind()
            buildRoundedSquare(outerClip, 0.25f, 0.25f, 99.75f, 99.75f, outerRadius)
            builtOuterRadius = outerRadius
        }
    }

    private fun buildRoundedSquare(
        path: Path,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        radius: Float,
    ) {
        val r = radius.coerceIn(0f, (right - left) * 0.5f)
        val k = 0.5522848f * r
        val centerX = (left + right) * 0.5f

        // Start at 12 o'clock and travel clockwise so PathMeasure trims draw on.
        path.moveTo(centerX, top)
        path.lineTo(right - r, top)
        path.cubicTo(right - r + k, top, right, top + r - k, right, top + r)
        path.lineTo(right, bottom - r)
        path.cubicTo(right, bottom - r + k, right - r + k, bottom, right - r, bottom)
        path.lineTo(left + r, bottom)
        path.cubicTo(left + r - k, bottom, left, bottom - r + k, left, bottom - r)
        path.lineTo(left, top + r)
        path.cubicTo(left, top + r - k, left + r - k, top, left + r, top)
        path.lineTo(centerX, top)
        path.close()
    }

    // ---------------------------------------------------------------- gradients

    private class GlassPalette(color: Int, isBase: Boolean) {
        val fill: Shader
        val rim: Shader
        val innerRim: Shader
        val secondaryRim: Shader
        val lens: Shader
        val glow: Shader

        init {
            val topColor = if (isBase) COLOR_WHITE else lerpColor(color, COLOR_WHITE, 0.18f)
            val midColor = if (isBase) COLOR_WHITE else color
            val bottomColor = if (isBase) COLOR_WHITE else color

            fill = LinearGradient(
                0f, 4f, 0f, 96f,
                intArrayOf(
                    withAlpha(topColor, if (isBase) 0.14f else 0.30f),
                    withAlpha(midColor, if (isBase) 0.078f else 0.17f),
                    withAlpha(bottomColor, if (isBase) 0.04f else 0.065f),
                ),
                floatArrayOf(0f, 0.48f, 1f),
                Shader.TileMode.CLAMP,
            )

            val rimColor = if (isBase) COLOR_WHITE else lerpColor(color, COLOR_WHITE, 0.10f)
            rim = sweep(
                rimColor,
                floatArrayOf(0.000f, 0.18f, 0.125f, 0.09f, 0.170f, 0.15f, 0.210f, 0.10f, 0.380f, 0.18f, 0.500f, 0.32f, 0.560f, 0.52f, 0.625f, 0.94f, 0.690f, 0.62f, 0.780f, 0.40f, 0.880f, 0.26f, 1.000f, 0.18f),
            )

            secondaryRim = sweep(
                COLOR_WHITE,
                floatArrayOf(0.000f, 0.00f, 0.100f, 0.00f, 0.145f, 0.08f, 0.175f, 0.58f, 0.200f, 0.36f, 0.235f, 0.07f, 0.280f, 0.00f, 1.000f, 0.00f),
            )

            innerRim = sweep(
                rimColor,
                floatArrayOf(0.000f, 0.10f, 0.125f, 0.05f, 0.500f, 0.20f, 0.625f, 0.78f, 0.700f, 0.34f, 0.850f, 0.14f, 1.000f, 0.10f),
            )

            val lensTint = if (isBase) COLOR_WHITE else lerpColor(color, COLOR_WHITE, 0.30f)
            val lensCore = if (isBase) COLOR_WHITE else lerpColor(color, COLOR_WHITE, 0.52f)
            lens = LinearGradient(
                -LENS_BAND_HALF_WIDTH, 0f, LENS_BAND_HALF_WIDTH, 0f,
                intArrayOf(
                    withAlpha(lensTint, 0.00f),
                    withAlpha(lensTint, 0.025f),
                    withAlpha(lensTint, 0.14f),
                    withAlpha(lensCore, 0.33f),
                    withAlpha(lensTint, 0.13f),
                    withAlpha(lensTint, 0.025f),
                    withAlpha(lensTint, 0.00f),
                ),
                floatArrayOf(0f, 0.18f, 0.38f, 0.50f, 0.62f, 0.82f, 1f),
                Shader.TileMode.CLAMP,
            )

            val glowColor = if (isBase) COLOR_WHITE else lerpColor(color, COLOR_WHITE, 0.15f)
            glow = RadialGradient(
                0f, 0f, 11f,
                intArrayOf(
                    withAlpha(glowColor, 0.70f),
                    withAlpha(glowColor, 0.34f),
                    withAlpha(glowColor, 0.10f),
                    withAlpha(glowColor, 0.00f),
                ),
                floatArrayOf(0f, 0.30f, 0.65f, 1f),
                Shader.TileMode.CLAMP,
            )
        }

        private fun sweep(color: Int, stops: FloatArray): Shader {
            val count = stops.size / 2
            val colors = IntArray(count)
            val positions = FloatArray(count)
            for (i in 0 until count) {
                positions[i] = stops[i * 2]
                colors[i] = withAlpha(color, stops[i * 2 + 1])
            }
            return SweepGradient(CENTER, CENTER, colors, positions)
        }
    }

    companion object {
        private const val AGSL_LENS_SHADER = """
            uniform shader content;
            uniform float2 lensCenter;
            uniform float2 lensDir;
            uniform float bandHalfWidth;
            uniform float refractStrength;
            uniform float lensAlpha;
            uniform float4 tint;

            half4 main(float2 coord) {
                if (lensAlpha <= 0.002) {
                    return content.eval(coord);
                }
                float2 p = coord - lensCenter;
                float d = dot(p, lensDir);
                float x = d / max(bandHalfWidth, 1.0);
                if (abs(x) > 3.0) {
                    return content.eval(coord);
                }
                float2 perp = float2(-lensDir.y, lensDir.x);
                float g = exp(-2.6 * x * x);
                float slope = -5.2 * x * g;
                float2 offset = perp * (slope * refractStrength * 0.58);

                half4 cr = content.eval(coord + offset * 1.18);
                half4 cg = content.eval(coord + offset);
                half4 cb = content.eval(coord + offset * 0.84);
                half3 base = half3(cr.r, cg.g, cb.b);
                half a = cg.a;

                float sheen = g * lensAlpha;
                half3 col = base * (1.0 + sheen * 0.46)
                    + tint.rgb * (sheen * 0.17 * a)
                    + half3(0.055, 0.055, 0.055) * (sheen * a);
                return half4(col, a);
            }
        """
    }
}

// -------------------------------------------------------------------- colour utils

private fun alphaToInt(alpha: Float): Int = (alpha.coerceIn(0f, 1f) * 255f + 0.5f).toInt()

private fun withAlpha(color: Int, alpha: Float): Int =
    (color and 0x00FFFFFF) or (alphaToInt(alpha) shl 24)

private fun lerpColor(start: Int, stop: Int, fraction: Float): Int {
    val t = fraction.coerceIn(0f, 1f)
    val a = Color.alpha(start) + ((Color.alpha(stop) - Color.alpha(start)) * t).roundToInt()
    val r = Color.red(start) + ((Color.red(stop) - Color.red(start)) * t).roundToInt()
    val g = Color.green(start) + ((Color.green(stop) - Color.green(start)) * t).roundToInt()
    val b = Color.blue(start) + ((Color.blue(stop) - Color.blue(start)) * t).roundToInt()
    return Color.argb(a.coerceIn(0, 255), r.coerceIn(0, 255), g.coerceIn(0, 255), b.coerceIn(0, 255))
}

private fun desaturate(color: Int, saturation: Float): Int {
    if (saturation >= 0.999f) return color
    val gray = (0.299f * Color.red(color) + 0.587f * Color.green(color) + 0.114f * Color.blue(color))
        .roundToInt().coerceIn(0, 255)
    val grayColor = Color.argb(Color.alpha(color), gray, gray, gray)
    return lerpColor(grayColor, color, saturation.coerceIn(0f, 1f))
}
