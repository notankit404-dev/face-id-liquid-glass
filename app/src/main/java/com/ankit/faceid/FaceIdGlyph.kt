package com.ankit.faceid

import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathMeasure
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asAndroidPath
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.lerp
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

internal const val FACE_ID_VIEWPORT = 100f
internal const val FACE_ID_CENTER = 50f
internal const val FACE_ID_SQUARE_RADIUS = 30f
internal const val FACE_ID_CIRCLE_RADIUS = 50f
internal const val FACE_ID_COMET_ARC_FRACTION = 110f / 360f
internal const val FACE_ID_COMET_PERIOD_SECONDS = 0.9f
internal const val FACE_ID_LENS_PERIOD_SECONDS = 1.4f
internal const val FACE_ID_BREATH_PERIOD_SECONDS = 1.2f
internal const val FACE_ID_BREATH_AMOUNT = 0.022f
internal const val FACE_ID_LENS_BAND_HALF_WIDTH = 14f
internal const val FACE_ID_LENS_TRAVEL = 82f
private const val LENS_BAND_ANGLE_RADIANS = PI.toFloat() / 6f // travel direction: 30° below horizontal
private const val MAX_FRAME_RADIUS = 46f
private const val TAU = (PI * 2.0).toFloat()

private val Center = Offset(50f, 50f)
private val CenterRotationPivot = Center

/*
 * Render values consumed by the pure vector renderer. Keeping this as an
 * interface lets the motion layer own the Animatable instances while the
 * draw pass only reads primitives, with zero per-frame object allocation.
 */
internal interface FaceIdGlyphValues {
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
 * All source and scratch Path objects live here. They are allocated once per
 * composition and only rewound/mutated during drawing, never re-created.
 */
internal class FaceIdGlyphGeometry {
    val frame = Path()
    val outerClip = Path()
    val frameTrim = Path()
    val faceTrim = Path()
    val checkTrim = Path()

    val eyeLeft = Path()
    val eyeRight = Path()
    val nose = Path()
    val mouth = Path()
    val check = Path()

    val measure = PathMeasure()
    // Platform measure fills the preallocated arrays, so locating the comet
    // head costs zero allocations per frame.
    val platformMeasure = android.graphics.PathMeasure()
    val pos = FloatArray(2)
    val tan = FloatArray(2)

    private var builtRadius = Float.NaN
    private var builtOuterRadius = Float.NaN

    init {
        eyeLeft.moveTo(36f, 35.5f)
        eyeLeft.lineTo(36f, 44.5f)

        eyeRight.moveTo(64f, 35.5f)
        eyeRight.lineTo(64f, 44.5f)

        nose.moveTo(50f, 34.5f)
        nose.lineTo(50f, 49.5f)
        nose.cubicTo(50f, 53.3f, 53.5f, 54.4f, 55.7f, 51.4f)

        mouth.moveTo(38f, 60f)
        mouth.cubicTo(42.2f, 70.6f, 57.8f, 70.6f, 62f, 60f)

        check.moveTo(33.2f, 51.2f)
        check.lineTo(44.4f, 62.4f)
        check.lineTo(67.2f, 38.4f)
    }

    /** Rebuilds the frame parameterised by corner radius. Returns clamped radius. */
    fun ensureFrame(radiusParam: Float): Float {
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
        return radius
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

        // Start at 12 o'clock and travel clockwise: PathMeasure trims draw on.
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
}

/*
 * Optional API 33+ AGSL lens. It refracts the composited glyph layer inside
 * the moving band (true per-channel displacement) and adds a specular sheen.
 * On older APIs, or if the driver rejects the shader, the renderer falls back
 * to the purely vector lens band.
 *
 * The effect is installed on the glyph's graphicsLayer. This method is called
 * from that layer's lambda, so it re-runs whenever a lens value changes and
 * never forces a recomposition or an extra draw pass.
 */
internal interface LensRefraction {
    fun configureLayer(scope: GraphicsLayerScope, values: FaceIdGlyphValues, glass: Boolean)
}

@RequiresApi(33)
private class AgslLensRefraction : LensRefraction {
    private val shader = RuntimeShader(AGSL_LENS_SHADER)
    private val effect = RenderEffect.createRuntimeShaderEffect(shader, "content").asComposeRenderEffect()

    override fun configureLayer(scope: GraphicsLayerScope, values: FaceIdGlyphValues, glass: Boolean) {
        val rootA = values.rootAlpha.coerceIn(0f, 1f)
        val lensA = values.lensAlpha.coerceIn(0f, 1f) * rootA
        if (!glass || lensA <= 0.005f) {
            scope.renderEffect = null
            return
        }
        val s = values.successMix.coerceIn(0f, 1f)
        val e = values.errorMix.coerceIn(0f, 1f)
        val sat = values.saturation.coerceIn(0f, 1f)
        val wSuccess = s * (1f - e)
        val wError = e
        val neutralWeight = ((wSuccess + wError) * (1f - sat)).coerceIn(0f, 1f)

        val unit = min(scope.size.width, scope.size.height) / FACE_ID_VIEWPORT
        if (unit <= 0f) {
            scope.renderEffect = null
            return
        }
        val origin = Offset(
            (scope.size.width - FACE_ID_VIEWPORT * unit) * 0.5f,
            (scope.size.height - FACE_ID_VIEWPORT * unit) * 0.5f,
        )
        // Mirror the draw-time glyph transform (shake + breathing scale) so
        // the refracted band stays glued to the vector sheen during a shake.
        val breath = 1f + values.breathWave.coerceIn(0f, 1f) * values.breathWeight.coerceIn(0f, 1f) * FACE_ID_BREATH_AMOUNT
        val totalScale = values.baseScale * breath
        val travel = -FACE_ID_LENS_TRAVEL + 2f * FACE_ID_LENS_TRAVEL * values.lensPhase
        val localX = FACE_ID_CENTER + values.shakeX + LensTravelDir.x * travel * totalScale
        val localY = FACE_ID_CENTER + LensTravelDir.y * travel * totalScale
        val centerPx = Offset(origin.x + localX * unit, origin.y + localY * unit)
        val bandHalfWidthPx = FACE_ID_LENS_BAND_HALF_WIDTH * unit * totalScale.coerceAtLeast(0.1f)
        val tint = lerp(
            lerp(Color.White, SuccessAccentPreview, s * 0.42f),
            ErrorAccentPreview,
            e * 0.78f,
        ).let { lerp(it, NeutralGlassColor, neutralWeight) }

        shader.setFloatUniform("lensCenter", centerPx.x, centerPx.y)
        shader.setFloatUniform("lensDir", LensTravelDir.x, LensTravelDir.y)
        shader.setFloatUniform("bandHalfWidth", bandHalfWidthPx)
        shader.setFloatUniform("refractStrength", bandHalfWidthPx * 0.105f)
        shader.setFloatUniform("lensAlpha", lensA)
        shader.setFloatUniform("tint", tint.red, tint.green, tint.blue, 1f)

        // The layer block reads lensAlpha/lensPhase/rootAlpha, so it re-runs
        // every frame the lens moves and re-records the shader with fresh
        // uniforms. Re-assigning the same effect keeps this cheap.
        scope.renderEffect = effect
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

// Uniform tints used only by the AGSL sheen. The vector layers keep the
// caller's exact colours; these mirror the API defaults.
private val SuccessAccentPreview = Color(0xFF34C759)
private val ErrorAccentPreview = Color(0xFFFF453A)
private val NeutralGlassColor = Color(0xFFC9CED6)

internal fun isAgslRefractionSupported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU

internal fun createLensRefractionOrNull(): LensRefraction? {
    if (!isAgslRefractionSupported()) return null
    return runCatching { AgslLensRefraction() }.getOrNull()
}

/* Static brushes for one material tier (base white, success, error, neutral). */
internal class FaceIdGlassPalette(color: Color, isBase: Boolean) {
    val fill: Brush
    val rim: Brush
    val innerRimBrush: Brush
    val secondaryRim: Brush
    val lens: Brush
    val glow: Brush

    init {
        val topColor = if (isBase) Color.White else lerp(color, Color.White, 0.18f)
        val midColor = if (isBase) Color.White else color
        val bottomColor = if (isBase) Color.White else color

        fill = Brush.verticalGradient(
            0.00f to topColor.copy(alpha = if (isBase) 0.14f else 0.30f),
            0.48f to midColor.copy(alpha = if (isBase) 0.078f else 0.17f),
            1.00f to bottomColor.copy(alpha = if (isBase) 0.04f else 0.065f),
            startY = 4f,
            endY = 96f,
        )

        val rimColor = if (isBase) Color.White else lerp(color, Color.White, 0.10f)
        rim = sweepGradient(
            center = Center,
            stops = floatArrayOf(
                0.000f, 0.18f,
                0.125f, 0.09f,
                0.170f, 0.15f,
                0.210f, 0.10f,
                0.380f, 0.18f,
                0.500f, 0.32f,
                0.560f, 0.52f,
                0.625f, 0.94f,
                0.690f, 0.62f,
                0.780f, 0.40f,
                0.880f, 0.26f,
                1.000f, 0.18f,
            ),
            color = rimColor,
        )

        secondaryRim = sweepGradient(
            center = Center,
            stops = floatArrayOf(
                0.000f, 0.00f,
                0.100f, 0.00f,
                0.145f, 0.08f,
                0.175f, 0.58f,
                0.200f, 0.36f,
                0.235f, 0.07f,
                0.280f, 0.00f,
                1.000f, 0.00f,
            ),
            color = Color.White,
        )

        innerRimBrush = sweepGradient(
            center = Center,
            stops = floatArrayOf(
                0.000f, 0.10f,
                0.125f, 0.05f,
                0.500f, 0.20f,
                0.625f, 0.78f,
                0.700f, 0.34f,
                0.850f, 0.14f,
                1.000f, 0.10f,
            ),
            color = rimColor,
        )

        val lensTint = if (isBase) Color.White else lerp(color, Color.White, 0.30f)
        val lensCore = if (isBase) Color.White else lerp(color, Color.White, 0.52f)
        lens = Brush.horizontalGradient(
            0.00f to lensTint.copy(alpha = 0.00f),
            0.18f to lensTint.copy(alpha = 0.025f),
            0.38f to lensTint.copy(alpha = 0.14f),
            0.50f to lensCore.copy(alpha = 0.33f),
            0.62f to lensTint.copy(alpha = 0.13f),
            0.82f to lensTint.copy(alpha = 0.025f),
            1.00f to lensTint.copy(alpha = 0.00f),
            startX = -FACE_ID_LENS_BAND_HALF_WIDTH,
            endX = FACE_ID_LENS_BAND_HALF_WIDTH,
        )

        val glowColor = if (isBase) Color.White else lerp(color, Color.White, 0.15f)
        glow = Brush.radialGradient(
            0.00f to glowColor.copy(alpha = 0.70f),
            0.30f to glowColor.copy(alpha = 0.34f),
            0.65f to glowColor.copy(alpha = 0.10f),
            1.00f to glowColor.copy(alpha = 0.00f),
            center = Offset.Zero,
            radius = 11f,
        )
    }

    private fun sweepGradient(center: Offset, stops: FloatArray, color: Color): Brush {
        val pairs = Array(stops.size / 2) { index ->
            stops[index * 2] to color.copy(alpha = color.alpha * stops[index * 2 + 1])
        }
        return Brush.sweepGradient(*pairs, center = center)
    }
}

internal class FaceIdBrushes(tint: Color, successTint: Color, errorTint: Color) {
    val base = FaceIdGlassPalette(Color.White, isBase = true)
    val success = FaceIdGlassPalette(successTint, isBase = false)
    val error = FaceIdGlassPalette(errorTint, isBase = false)
    val neutral = FaceIdGlassPalette(NeutralGlassColor, isBase = false)

    val innerShadow: Brush = Brush.verticalGradient(
        0.00f to Color.Black.copy(alpha = 0.46f),
        0.55f to Color.Black.copy(alpha = 0.16f),
        1.00f to Color.Black.copy(alpha = 0.04f),
        startY = 4f,
        endY = 96f,
    )

    // Retained so call sites can read the canonical colours without recomputing.
    val accentBase: Color = tint
    val accentSuccess: Color = successTint
    val accentError: Color = errorTint

    companion object {
        val NeutralGlassColor: Color = Color(0xFFC9CED6)
    }
}

// Reused DrawStyles: allocated once for the lifetime of the process.
private val FrameStroke = Stroke(7.5f, cap = StrokeCap.Round, join = StrokeJoin.Round)
private val FrameEdgeStroke = Stroke(9.0f, cap = StrokeCap.Round, join = StrokeJoin.Round)
private val RimSecondaryStroke = Stroke(1.75f, cap = StrokeCap.Round, join = StrokeJoin.Round)
private val RimInnerStroke = Stroke(1.35f, cap = StrokeCap.Round, join = StrokeJoin.Round)
private val InnerShadowStroke = Stroke(13f, cap = StrokeCap.Round, join = StrokeJoin.Round)
private val InnerGlossStroke = Stroke(2.1f, cap = StrokeCap.Round, join = StrokeJoin.Round)
private val EyeStroke = Stroke(5.4f, cap = StrokeCap.Round, join = StrokeJoin.Round)
private val NoseStroke = Stroke(5.0f, cap = StrokeCap.Round, join = StrokeJoin.Round)
private val MouthStroke = Stroke(5.2f, cap = StrokeCap.Round, join = StrokeJoin.Round)
private val CheckStroke = Stroke(6.3f, cap = StrokeCap.Round, join = StrokeJoin.Round)
private val RippleStroke = Stroke(1.8f, cap = StrokeCap.Round, join = StrokeJoin.Round)
private val CometBaseStroke = Stroke(8.6f, cap = StrokeCap.Round, join = StrokeJoin.Round)
private val CometCoreStroke = Stroke(7.2f, cap = StrokeCap.Round, join = StrokeJoin.Round)
private val GlowOuterStroke = Stroke(36f, cap = StrokeCap.Round, join = StrokeJoin.Round)
private val GlowMidStroke = Stroke(22f, cap = StrokeCap.Round, join = StrokeJoin.Round)
private val GlowInnerStroke = Stroke(13f, cap = StrokeCap.Round, join = StrokeJoin.Round)
private val GlowRimStroke = Stroke(8.8f, cap = StrokeCap.Round, join = StrokeJoin.Round)
private val FullRectTopLeft = Offset.Zero
private val FullRectSize = Size(100f, 100f)
private val CometHalfSize = Size(FACE_ID_LENS_BAND_HALF_WIDTH, 90f)
private val CometTopLeft = Offset(-FACE_ID_LENS_BAND_HALF_WIDTH, -90f)
private val LensTravelDir = Offset(cos(LENS_BAND_ANGLE_RADIANS), sin(LENS_BAND_ANGLE_RADIANS))

/*
 * Root draw entry. The canvas is mapped from the 100x100 viewport to pixels
 * first. When the API 33+ AGSL lens is active, the composable's graphicsLayer
 * carries the RenderEffect, so this pass only dials the vector sheen down to
 * let the refracted layer read as the dominant highlight.
 */
internal fun DrawScope.drawFaceIdGlyph(
    geometry: FaceIdGlyphGeometry,
    brushes: FaceIdBrushes,
    values: FaceIdGlyphValues,
    glass: Boolean,
    shaderLens: Boolean,
    origin: Offset,
    unit: Float,
) {
    geometry.ensureFrame(values.radiusParam)
    val rootAlpha = values.rootAlpha.coerceIn(0f, 1f)
    if (rootAlpha <= 0.0005f) return

    val lensA = values.lensAlpha.coerceIn(0f, 1f) * rootAlpha
    val lensOverlayScale = if (glass && shaderLens && lensA > 0.005f) 0.55f else 1f

    withTransform({
        translate(origin.x, origin.y)
        scale(unit, unit, pivot = Offset.Zero)
    }) {
        drawGlyphLocal(geometry, brushes, values, glass, lensOverlayScale)
    }
}

private fun DrawScope.drawGlyphLocal(
    geometry: FaceIdGlyphGeometry,
    brushes: FaceIdBrushes,
    values: FaceIdGlyphValues,
    glass: Boolean,
    lensOverlayScale: Float,
) {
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

    val accentRaw = lerp(lerp(brushes.accentBase, brushes.accentSuccess, s), brushes.accentError, e)
    val accent = desaturate(accentRaw, sat)
    val frameP = values.frameDraw.coerceIn(0f, 1f)
    val faceA = values.faceAlpha.coerceIn(0f, 1f) * rootA
    val glassA = values.glassFill.coerceIn(0f, 1f) * rootA
    val rimReveal = ((frameP - 0.45f) * 2.2f).coerceIn(0f, 1f)
    val rimA = glassA * rimReveal
    val cometA = values.cometAlpha.coerceIn(0f, 1f) * rootA
    val lensA = values.lensAlpha.coerceIn(0f, 1f) * rootA

    val breath = 1f + values.breathWave * values.breathWeight * FACE_ID_BREATH_AMOUNT
    val totalScale = values.baseScale * breath

    withTransform({
        translate(values.shakeX, 0f)
        scale(totalScale, totalScale, pivot = CenterRotationPivot)
    }) {
        // 1. Soft outer glow, scanning only (present while the comet is alive).
        if (glass && cometA > 0.0005f) {
            drawPath(geometry.frame, accent, alpha = cometA * 0.040f, style = GlowOuterStroke, blendMode = BlendMode.Plus)
            drawPath(geometry.frame, accent, alpha = cometA * 0.065f, style = GlowMidStroke, blendMode = BlendMode.Plus)
            drawPath(geometry.frame, accent, alpha = cometA * 0.095f, style = GlowInnerStroke, blendMode = BlendMode.Plus)
            drawPath(geometry.frame, accent, alpha = cometA * 0.130f, style = GlowRimStroke, blendMode = BlendMode.Plus)
        }

        // 2. Translucent liquid body.
        if (glass && glassA > 0.0005f) {
            clipPath(geometry.frame) {
                drawRect(brushes.base.fill, FullRectTopLeft, FullRectSize, alpha = glassA * wBase)
                if (successW > 0.0005f) {
                    drawRect(brushes.success.fill, FullRectTopLeft, FullRectSize, alpha = glassA * successW)
                }
                if (errorW > 0.0005f) {
                    drawRect(brushes.error.fill, FullRectTopLeft, FullRectSize, alpha = glassA * errorW)
                }
                if (neutralW > 0.0005f) {
                    drawRect(brushes.neutral.fill, FullRectTopLeft, FullRectSize, alpha = glassA * neutralW)
                }
            }
        }

        // 3. Inner shadow for thickness + inner refractive gloss.
        if (glass && rimA > 0.0005f) {
            clipPath(geometry.frame) {
                drawPath(geometry.frame, brushes.innerShadow, alpha = rimA * 0.92f, style = InnerShadowStroke)
                if (wBase > 0.0005f) {
                    drawPath(
                        geometry.frame,
                        brushes.base.innerRimBrush,
                        alpha = rimA * wBase * 0.50f,
                        style = InnerGlossStroke,
                        blendMode = BlendMode.Screen,
                    )
                }
                if (successW > 0.0005f) {
                    drawPath(
                        geometry.frame,
                        brushes.success.innerRimBrush,
                        alpha = rimA * successW * 0.50f,
                        style = InnerGlossStroke,
                        blendMode = BlendMode.Screen,
                    )
                }
                if (errorW > 0.0005f) {
                    drawPath(
                        geometry.frame,
                        brushes.error.innerRimBrush,
                        alpha = rimA * errorW * 0.50f,
                        style = InnerGlossStroke,
                        blendMode = BlendMode.Screen,
                    )
                }
                if (neutralW > 0.0005f) {
                    drawPath(
                        geometry.frame,
                        brushes.neutral.innerRimBrush,
                        alpha = rimA * neutralW * 0.50f,
                        style = InnerGlossStroke,
                        blendMode = BlendMode.Screen,
                    )
                }
            }
        }

        // 4. Face: two capsule eyes, a hooked nose and a soft upward smile.
        if (faceA > 0.0005f) {
            withTransform({
                scale(values.faceScale, values.faceScale, pivot = CenterRotationPivot)
            }) {
                drawTrimmedPath(geometry, geometry.eyeLeft, values.eyeDraw, accent, faceA, EyeStroke)
                drawTrimmedPath(geometry, geometry.eyeRight, values.eyeDraw, accent, faceA, EyeStroke)
                drawTrimmedPath(geometry, geometry.nose, values.noseDraw, accent, faceA, NoseStroke)
                drawTrimmedPath(geometry, geometry.mouth, values.mouthDraw, accent, faceA, MouthStroke)
            }
        }

        // 5. Checkmark with a tiny spring overshoot on its scale.
        val checkP = values.checkDraw
        if (checkP > 0.0005f) {
            val overshoot = (checkP - 1f).coerceAtLeast(0f)
            val checkScale = 1f + overshoot * 0.55f
            withTransform({
                scale(checkScale, checkScale, pivot = CenterRotationPivot)
            }) {
                drawTrimmedPath(geometry, geometry.check, checkP, accent, rootA, CheckStroke)
            }
        }

        // 6. Frame + liquid rim, or clean flat stroke when glass is disabled.
        if (glass) {
            if (rimA > 0.0005f) {
                // Thin dark keyline gives the glass edge definition on light backgrounds.
                drawPath(geometry.frame, Color.Black, alpha = rimA * 0.30f, style = FrameEdgeStroke)

                if (wBase > 0.0005f) {
                    drawPath(geometry.frame, brushes.base.rim, alpha = rimA * wBase, style = FrameStroke)
                }
                if (successW > 0.0005f) {
                    drawPath(geometry.frame, brushes.success.rim, alpha = rimA * successW, style = FrameStroke)
                }
                if (errorW > 0.0005f) {
                    drawPath(geometry.frame, brushes.error.rim, alpha = rimA * errorW, style = FrameStroke)
                }
                if (neutralW > 0.0005f) {
                    drawPath(geometry.frame, brushes.neutral.rim, alpha = rimA * neutralW, style = FrameStroke)
                }

                // Bottom-right secondary glint + inner rim refraction.
                if (wBase > 0.0005f) {
                    drawPath(
                        geometry.frame,
                        brushes.base.secondaryRim,
                        alpha = rimA * wBase,
                        style = RimSecondaryStroke,
                        blendMode = BlendMode.Screen,
                    )
                    drawPath(
                        geometry.frame,
                        brushes.base.innerRimBrush,
                        alpha = rimA * wBase * 0.52f,
                        style = RimInnerStroke,
                        blendMode = BlendMode.Screen,
                    )
                }
                if (successW > 0.0005f) {
                    drawPath(
                        geometry.frame,
                        brushes.success.secondaryRim,
                        alpha = rimA * successW,
                        style = RimSecondaryStroke,
                        blendMode = BlendMode.Screen,
                    )
                    drawPath(
                        geometry.frame,
                        brushes.success.innerRimBrush,
                        alpha = rimA * successW * 0.52f,
                        style = RimInnerStroke,
                        blendMode = BlendMode.Screen,
                    )
                }
                if (errorW > 0.0005f) {
                    drawPath(
                        geometry.frame,
                        brushes.error.secondaryRim,
                        alpha = rimA * errorW,
                        style = RimSecondaryStroke,
                        blendMode = BlendMode.Screen,
                    )
                    drawPath(
                        geometry.frame,
                        brushes.error.innerRimBrush,
                        alpha = rimA * errorW * 0.52f,
                        style = RimInnerStroke,
                        blendMode = BlendMode.Screen,
                    )
                }
                if (neutralW > 0.0005f) {
                    drawPath(
                        geometry.frame,
                        brushes.neutral.secondaryRim,
                        alpha = rimA * neutralW,
                        style = RimSecondaryStroke,
                        blendMode = BlendMode.Screen,
                    )
                    drawPath(
                        geometry.frame,
                        brushes.neutral.innerRimBrush,
                        alpha = rimA * neutralW * 0.52f,
                        style = RimInnerStroke,
                        blendMode = BlendMode.Screen,
                    )
                }
            }
        } else {
            drawTrimmedPath(geometry, geometry.frame, frameP, accent, rootA, FrameStroke)
        }

        // 7. Glass ripple after success (flat variant: a simple accent ring).
        val rippleP = values.rippleProgress.coerceIn(0f, 1f)
        if (rippleP < 0.999f) {
            val rippleScale = 1f + 0.35f * rippleP
            val rippleA = 0.55f * (1f - rippleP) * rootA
            withTransform({
                scale(rippleScale, rippleScale, pivot = CenterRotationPivot)
            }) {
                if (glass) {
                    val rippleWeight = (successW + neutralW).coerceIn(0f, 1f)
                    if (rippleWeight > 0.0005f) {
                        drawPath(
                            geometry.frame,
                            if (successW > neutralW) brushes.success.rim else brushes.neutral.rim,
                            alpha = rippleA * rippleWeight,
                            style = RippleStroke,
                            blendMode = BlendMode.Screen,
                        )
                    }
                } else {
                    drawPath(geometry.frame, accent, alpha = rippleA, style = RippleStroke)
                }
            }
        }

        // 8. Comet: layered fading tail, hot head glow, riding on the rim.
        if (cometA > 0.0005f) {
            val rot = values.cometRot
            val head = ((rot % 1f) + 1f) % 1f
            if (glass) {
                drawCometArc(geometry, head, 1.00f, accent, cometA * 0.20f, CometBaseStroke, BlendMode.Screen)
                drawCometArc(geometry, head, 0.68f, accent, cometA * 0.34f, CometBaseStroke, BlendMode.Screen)
                drawCometArc(geometry, head, 0.42f, accent, cometA * 0.58f, CometBaseStroke, BlendMode.Screen)
                drawCometArc(
                    geometry,
                    head,
                    0.20f,
                    lerp(accent, Color.White, 0.55f),
                    cometA,
                    CometCoreStroke,
                    BlendMode.Plus,
                )
            } else {
                drawCometArc(geometry, head, 0.72f, accent, cometA * 0.55f, FrameStroke, BlendMode.SrcOver)
                drawCometArc(geometry, head, 0.28f, accent, cometA, FrameStroke, BlendMode.SrcOver)
            }

            geometry.platformMeasure.setPath(geometry.frame.asAndroidPath(), false)
            geometry.platformMeasure.getPosTan(
                geometry.platformMeasure.length * head,
                geometry.pos,
                geometry.tan,
            )
            val headX = geometry.pos[0]
            val headY = geometry.pos[1]
            withTransform({
                translate(headX, headY)
            }) {
                if (glass) {
                    if (wBase > 0.0005f) {
                        drawCircle(brushes.base.glow, radius = 11f, center = Offset.Zero, alpha = cometA * wBase, blendMode = BlendMode.Plus)
                    }
                    if (successW > 0.0005f) {
                        drawCircle(brushes.success.glow, radius = 11f, center = Offset.Zero, alpha = cometA * successW, blendMode = BlendMode.Plus)
                    }
                    if (errorW > 0.0005f) {
                        drawCircle(brushes.error.glow, radius = 11f, center = Offset.Zero, alpha = cometA * errorW, blendMode = BlendMode.Plus)
                    }
                    if (neutralW > 0.0005f) {
                        drawCircle(brushes.neutral.glow, radius = 11f, center = Offset.Zero, alpha = cometA * neutralW, blendMode = BlendMode.Plus)
                    }
                }
                drawCircle(
                    lerp(accent, Color.White, 0.72f),
                    radius = 3.3f,
                    center = Offset.Zero,
                    alpha = cometA,
                    blendMode = if (glass) BlendMode.Plus else BlendMode.SrcOver,
                )
            }
        }

        // 9. Diagonal liquid lens: travels top-left -> bottom-right, band axis at 120°.
        if (glass && lensA > 0.0005f) {
            val travel = -FACE_ID_LENS_TRAVEL + 2f * FACE_ID_LENS_TRAVEL * values.lensPhase
            val layerA = lensA * lensOverlayScale
            clipPath(geometry.outerClip) {
                withTransform({
                    rotate(degrees = 30f, pivot = CenterRotationPivot)
                    translate(travel, 0f)
                }) {
                    if (wBase > 0.0005f) {
                        drawRect(brushes.base.lens, CometTopLeft, CometHalfSize, alpha = layerA * wBase, blendMode = BlendMode.Screen)
                    }
                    if (successW > 0.0005f) {
                        drawRect(brushes.success.lens, CometTopLeft, CometHalfSize, alpha = layerA * successW, blendMode = BlendMode.Screen)
                    }
                    if (errorW > 0.0005f) {
                        drawRect(brushes.error.lens, CometTopLeft, CometHalfSize, alpha = layerA * errorW, blendMode = BlendMode.Screen)
                    }
                    if (neutralW > 0.0005f) {
                        drawRect(brushes.neutral.lens, CometTopLeft, CometHalfSize, alpha = layerA * neutralW, blendMode = BlendMode.Screen)
                    }
                }
            }
        }
    }
}

private fun desaturate(color: Color, saturation: Float): Color {
    if (saturation >= 0.999f) return color
    val gray = (0.299f * color.red + 0.587f * color.green + 0.114f * color.blue).coerceIn(0f, 1f)
    return lerp(Color(gray, gray, gray, color.alpha), color, saturation.coerceIn(0f, 1f))
}

private fun DrawScope.drawTrimmedPath(
    geometry: FaceIdGlyphGeometry,
    source: Path,
    progress: Float,
    color: Color,
    alpha: Float,
    stroke: Stroke,
) {
    val p = progress.coerceIn(0f, 1f)
    if (p <= 0.0005f || alpha <= 0.0005f) return
    if (p >= 0.9995f) {
        drawPath(source, color, alpha = alpha, style = stroke)
        return
    }
    geometry.measure.setPath(source, false)
    val length = geometry.measure.length
    geometry.faceTrim.rewind()
    if (length > 0f && geometry.measure.getSegment(0f, length * p, geometry.faceTrim, true)) {
        drawPath(geometry.faceTrim, color, alpha = alpha, style = stroke)
    }
}

private fun DrawScope.drawCometArc(
    geometry: FaceIdGlyphGeometry,
    head: Float,
    arcFraction: Float,
    color: Color,
    alpha: Float,
    stroke: Stroke,
    blendMode: BlendMode,
) {
    val arc = FACE_ID_COMET_ARC_FRACTION * arcFraction
    if (arc <= 0f || alpha <= 0.0005f) return
    geometry.measure.setPath(geometry.frame, false)
    val length = geometry.measure.length
    if (length <= 0f) return
    val start = head - arc
    if (start < 0f) {
        geometry.frameTrim.rewind()
        if (geometry.measure.getSegment(length * (1f + start), length, geometry.frameTrim, true)) {
            drawPath(geometry.frameTrim, color, alpha = alpha, style = stroke, blendMode = blendMode)
        }
        if (head > 0.0005f) {
            geometry.frameTrim.rewind()
            if (geometry.measure.getSegment(0f, length * head, geometry.frameTrim, true)) {
                drawPath(geometry.frameTrim, color, alpha = alpha, style = stroke, blendMode = blendMode)
            }
        }
    } else {
        geometry.frameTrim.rewind()
        if (geometry.measure.getSegment(length * start, length * head, geometry.frameTrim, true)) {
            drawPath(geometry.frameTrim, color, alpha = alpha, style = stroke, blendMode = blendMode)
        }
    }
}

