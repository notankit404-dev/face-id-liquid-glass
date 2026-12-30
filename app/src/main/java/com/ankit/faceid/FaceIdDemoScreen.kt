package com.ankit.faceid

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.text.BasicText
import kotlinx.coroutines.delay
import kotlin.random.Random

private val DemoSuccessTint = Color(0xFF34C759)
private val DemoErrorTint = Color(0xFFFF453A)
private val DemoScanTint = Color(0xFF64D2FF)
private val DemoSlowMoColor = Color(0xFFFFD60A)
private val DemoStageShape = RoundedCornerShape(50)

/**
 * Interactive black-stage demo. A first-launch auto-play runs one complete
 * Idle -> Scanning -> Success cycle; manual Scan resolves 70% success / 30%
 * failure. Slow-mo scales both the glyph's springs and the scan timer to 0.25x.
 */
@Composable
fun FaceIdDemoScreen(modifier: Modifier = Modifier) {
    var faceState by remember { mutableStateOf(FaceIdState.Idle) }
    var glass by remember { mutableStateOf(true) }
    var slowMotion by remember { mutableStateOf(false) }
    var scanCycles by remember { mutableIntStateOf(0) }
    var pendingScan by remember { mutableIntStateOf(0) }
    var forceNextSuccess by remember { mutableStateOf(false) }
    var userInteracted by remember { mutableStateOf(false) }
    var autoPlayed by remember { mutableStateOf(false) }

    val random = remember { Random(System.nanoTime()) }
    val latestSlowMotion = rememberUpdatedState(slowMotion)
    val latestFaceState = rememberUpdatedState(faceState)
    val latestPendingScan = rememberUpdatedState(pendingScan)
    val motionScale = if (slowMotion) 0.25f else 1f

    fun beginScan(forceSuccess: Boolean) {
        scanCycles = 0
        forceNextSuccess = forceSuccess
        faceState = FaceIdState.Scanning
        pendingScan += 1
    }

    // One complete Idle -> Scanning -> Success cycle on first launch.
    LaunchedEffect(Unit) {
        if (autoPlayed) return@LaunchedEffect
        autoPlayed = true
        delay(650L)
        if (!userInteracted && latestFaceState.value == FaceIdState.Idle && latestPendingScan.value == 0) {
            beginScan(forceSuccess = true)
        }
    }

    // Scan timer: 1.6 seconds in motion time, so 6.4 seconds at 0.25x.
    LaunchedEffect(pendingScan) {
        val token = pendingScan
        if (token == 0) return@LaunchedEffect
        var remainingMotionMillis = 1600f
        while (remainingMotionMillis > 0f) {
            delay(10L)
            val scale = if (latestSlowMotion.value) 0.25f else 1f
            remainingMotionMillis -= 10f * scale
        }
        if (latestFaceState.value == FaceIdState.Scanning && latestPendingScan.value == token) {
            val outcome = when {
                forceNextSuccess -> {
                    forceNextSuccess = false
                    FaceIdState.Success
                }
                random.nextFloat() < 0.7f -> FaceIdState.Success
                else -> FaceIdState.Failure
            }
            faceState = outcome
        }
        if (latestPendingScan.value == token) {
            pendingScan = 0
        }
    }

    val statusTitle: String
    val statusCaption: String
    val statusColor: Color
    when (faceState) {
        FaceIdState.Idle -> {
            statusTitle = "Ready"
            statusCaption = "Tap Scan to authenticate"
            statusColor = Color.White
        }
        FaceIdState.Scanning -> {
            statusTitle = "Scanning"
            statusCaption = if (scanCycles > 0) "Comet cycle $scanCycles · lens active" else "Drawing the glyph"
            statusColor = DemoScanTint
        }
        FaceIdState.Success -> {
            statusTitle = "Verified"
            statusCaption = "Authenticated with Face ID"
            statusColor = DemoSuccessTint
        }
        FaceIdState.Failure -> {
            statusTitle = "Not recognised"
            statusCaption = "Try again when you're ready"
            statusColor = DemoErrorTint
        }
    }

    val animatedStatusColor by animateColorAsState(
        targetValue = statusColor,
        animationSpec = spring(dampingRatio = 0.80f, stiffness = 220f),
        label = "statusColor",
    )
    val displayStatusColor = if (animatedStatusColor.alpha < 0.01f) statusColor else animatedStatusColor

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black)
            .windowInsetsPadding(WindowInsets.safeDrawing),
    ) {
        // Header
        Column(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 22.dp, start = 24.dp, end = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            DemoText(
                text = "LIQUID GLASS",
                color = Color.White.copy(alpha = 0.38f),
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 2.6.sp,
            )
            Spacer(Modifier.height(5.dp))
            DemoText(
                text = "Face ID",
                color = Color.White.copy(alpha = 0.94f),
                fontSize = 30.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = (-0.4).sp,
            )
        }

        // Glyph, 150.dp, dead-centre of the black stage.
        CompositionLocalProvider(LocalFaceIdTimeScale provides motionScale) {
            FaceIdScanAnimation(
                state = faceState,
                modifier = Modifier.align(Alignment.Center),
                size = 150.dp,
                tint = Color.White,
                successTint = DemoSuccessTint,
                errorTint = DemoErrorTint,
                glass = glass,
                onScanCycle = {
                    if (latestFaceState.value == FaceIdState.Scanning) {
                        scanCycles += 1
                    }
                },
                onSettled = { settled ->
                    // Failure settles back to Idle on its own; sync the demo state
                    // so the controls and labels follow immediately.
                    if (settled == FaceIdState.Failure) {
                        faceState = FaceIdState.Idle
                    }
                },
            )
        }

        // Status capsule + caption sit just below the 150.dp glyph.
        Column(
            modifier = Modifier
                .align(Alignment.Center)
                .offset(y = 122.dp)
                .padding(horizontal = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Row(
                modifier = Modifier
                    .clip(DemoStageShape)
                    .background(Color.White.copy(alpha = 0.065f), DemoStageShape)
                    .border(1.dp, Color.White.copy(alpha = 0.085f), DemoStageShape)
                    .padding(horizontal = 15.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .background(displayStatusColor, CircleShape),
                )
                Spacer(Modifier.width(8.dp))
                DemoText(
                    text = statusTitle,
                    color = Color.White.copy(alpha = 0.92f),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    letterSpacing = 0.2.sp,
                )
            }
            Spacer(Modifier.height(10.dp))
            DemoText(
                text = statusCaption,
                color = Color.White.copy(alpha = 0.38f),
                fontSize = 12.sp,
                fontWeight = FontWeight.Normal,
                letterSpacing = 0.1.sp,
                textAlign = TextAlign.Center,
            )
        }

        // Controls
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .widthIn(max = 430.dp)
                .fillMaxWidth()
                .padding(start = 22.dp, end = 22.dp, bottom = 18.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                DemoButton(
                    text = "Scan",
                    onClick = {
                        userInteracted = true
                        pendingScan = 0
                        beginScan(forceSuccess = false)
                    },
                    modifier = Modifier.weight(1.45f),
                    style = DemoButtonStyle.Primary,
                    enabled = faceState != FaceIdState.Scanning,
                )
                DemoButton(
                    text = "Reset",
                    onClick = {
                        userInteracted = true
                        pendingScan = 0
                        scanCycles = 0
                        faceState = FaceIdState.Idle
                    },
                    modifier = Modifier.weight(1f),
                    style = DemoButtonStyle.Quiet,
                )
            }
            Spacer(Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                DemoButton(
                    text = "Success",
                    onClick = {
                        userInteracted = true
                        pendingScan = 0
                        faceState = FaceIdState.Success
                    },
                    modifier = Modifier.weight(1f),
                    style = DemoButtonStyle.Secondary,
                    dotColor = DemoSuccessTint,
                )
                DemoButton(
                    text = "Failure",
                    onClick = {
                        userInteracted = true
                        pendingScan = 0
                        faceState = FaceIdState.Failure
                    },
                    modifier = Modifier.weight(1f),
                    style = DemoButtonStyle.Secondary,
                    dotColor = DemoErrorTint,
                )
            }
            Spacer(Modifier.height(14.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                DemoToggle(
                    label = "Glass",
                    checked = glass,
                    onCheckedChange = {
                        userInteracted = true
                        glass = it
                    },
                    activeColor = DemoScanTint,
                    modifier = Modifier.weight(1f),
                )
                DemoToggle(
                    label = "Slow-mo 0.25x",
                    checked = slowMotion,
                    onCheckedChange = {
                        userInteracted = true
                        slowMotion = it
                    },
                    activeColor = DemoSlowMoColor,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

private enum class DemoButtonStyle { Primary, Secondary, Quiet }

@Composable
private fun DemoButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    style: DemoButtonStyle = DemoButtonStyle.Secondary,
    enabled: Boolean = true,
    dotColor: Color? = null,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val pressScale by animateFloatAsState(
        targetValue = if (pressed) 0.965f else 1f,
        animationSpec = spring(dampingRatio = 0.60f, stiffness = 900f),
        label = "buttonPress",
    )
    val background = when (style) {
        DemoButtonStyle.Primary -> if (enabled) Color.White else Color.White.copy(alpha = 0.13f)
        DemoButtonStyle.Secondary -> Color.White.copy(alpha = 0.075f)
        DemoButtonStyle.Quiet -> Color.White.copy(alpha = 0.035f)
    }
    val borderColor = when (style) {
        DemoButtonStyle.Primary -> Color.Transparent
        DemoButtonStyle.Secondary -> Color.White.copy(alpha = 0.09f)
        DemoButtonStyle.Quiet -> Color.White.copy(alpha = 0.15f)
    }
    val contentColor = when (style) {
        DemoButtonStyle.Primary -> if (enabled) Color.Black else Color.White.copy(alpha = 0.34f)
        DemoButtonStyle.Secondary -> Color.White.copy(alpha = 0.90f)
        DemoButtonStyle.Quiet -> Color.White.copy(alpha = 0.82f)
    }
    val height = if (style == DemoButtonStyle.Secondary) 46.dp else 54.dp
    val shape = DemoStageShape

    Row(
        modifier = modifier
            .height(height)
            .graphicsLayer {
                scaleX = pressScale
                scaleY = pressScale
            }
            .clip(shape)
            .background(background, shape)
            .border(1.dp, borderColor, shape)
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            )
            .padding(horizontal = 12.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (dotColor != null) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .background(dotColor, CircleShape),
            )
            Spacer(Modifier.width(7.dp))
        }
        DemoText(
            text = text,
            color = contentColor,
            fontSize = if (style == DemoButtonStyle.Secondary) 14.sp else 15.sp,
            fontWeight = if (style == DemoButtonStyle.Primary) FontWeight.SemiBold else FontWeight.Medium,
            letterSpacing = 0.1.sp,
        )
    }
}

@Composable
private fun DemoToggle(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    activeColor: Color,
    modifier: Modifier = Modifier,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val pressScale by animateFloatAsState(
        targetValue = if (pressed) 0.97f else 1f,
        animationSpec = spring(dampingRatio = 0.60f, stiffness = 900f),
        label = "togglePress",
    )
    val background by animateColorAsState(
        targetValue = if (checked) activeColor.copy(alpha = 0.13f) else Color.White.copy(alpha = 0.055f),
        animationSpec = spring(dampingRatio = 0.78f, stiffness = 320f),
        label = "toggleBackground",
    )
    val borderColor by animateColorAsState(
        targetValue = if (checked) activeColor.copy(alpha = 0.42f) else Color.White.copy(alpha = 0.10f),
        animationSpec = spring(dampingRatio = 0.78f, stiffness = 320f),
        label = "toggleBorder",
    )
    val trackColor by animateColorAsState(
        targetValue = if (checked) activeColor else Color.White.copy(alpha = 0.17f),
        animationSpec = spring(dampingRatio = 0.75f, stiffness = 420f),
        label = "toggleTrack",
    )
    val labelColor by animateColorAsState(
        targetValue = if (checked) Color.White.copy(alpha = 0.95f) else Color.White.copy(alpha = 0.62f),
        animationSpec = spring(dampingRatio = 0.80f, stiffness = 320f),
        label = "toggleLabel",
    )
    val thumbOffset by animateDpAsState(
        targetValue = if (checked) 14.dp else 0.dp,
        animationSpec = spring(dampingRatio = 0.68f, stiffness = 520f),
        label = "toggleThumb",
    )
    val shape = DemoStageShape

    Row(
        modifier = modifier
            .height(46.dp)
            .graphicsLayer {
                scaleX = pressScale
                scaleY = pressScale
            }
            .clip(shape)
            .background(background, shape)
            .border(1.dp, borderColor, shape)
            .toggleable(
                value = checked,
                interactionSource = interaction,
                indication = null,
                role = Role.Switch,
                onValueChange = onCheckedChange,
            )
            .padding(start = 13.dp, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        DemoText(
            text = label,
            color = labelColor,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            letterSpacing = 0.1.sp,
            modifier = Modifier.weight(1f),
        )
        Box(
            modifier = Modifier
                .width(34.dp)
                .height(20.dp)
                .clip(DemoStageShape)
                .background(trackColor, DemoStageShape)
                .padding(3.dp),
        ) {
            Box(
                modifier = Modifier
                    .offset(x = thumbOffset)
                    .size(14.dp)
                    .background(Color.White, CircleShape),
            )
        }
    }
}

@Composable
private fun DemoText(
    text: String,
    color: Color,
    fontSize: androidx.compose.ui.unit.TextUnit,
    fontWeight: FontWeight,
    letterSpacing: androidx.compose.ui.unit.TextUnit,
    modifier: Modifier = Modifier,
    textAlign: TextAlign? = null,
) {
    BasicText(
        text = text,
        modifier = modifier,
        style = androidx.compose.ui.text.TextStyle(
            color = color,
            fontSize = fontSize,
            fontWeight = fontWeight,
            letterSpacing = letterSpacing,
            textAlign = textAlign ?: TextAlign.Start,
        ),
        maxLines = 1,
        softWrap = false,
    )
}

/* ---------------------------------------------------------------- Previews */

/*
 * Static preview values paint the canonical frame of each state through the
 * exact same vector renderer used at runtime, so Android Studio previews are
 * representative without running the state machine.
 */
private class FaceIdPreviewValues(private val state: FaceIdState) : FaceIdGlyphValues {
    override val baseScale: Float get() = if (state == FaceIdState.Failure) 0.985f else 1f
    override val rootAlpha: Float get() = 1f
    override val frameDraw: Float get() = 1f
    override val eyeDraw: Float get() = 1f
    override val noseDraw: Float get() = 1f
    override val mouthDraw: Float get() = 1f
    override val glassFill: Float get() = 1f
    override val faceScale: Float get() = if (state == FaceIdState.Success) 0.4f else 1f
    override val faceAlpha: Float get() = if (state == FaceIdState.Success) 0f else 1f
    override val radiusParam: Float get() = if (state == FaceIdState.Success) FACE_ID_CIRCLE_RADIUS else FACE_ID_SQUARE_RADIUS
    override val successMix: Float get() = if (state == FaceIdState.Success) 1f else 0f
    override val errorMix: Float get() = if (state == FaceIdState.Failure) 1f else 0f
    override val saturation: Float get() = if (state == FaceIdState.Failure) 0.18f else 1f
    override val checkDraw: Float get() = if (state == FaceIdState.Success) 1f else 0f
    override val shakeX: Float get() = if (state == FaceIdState.Failure) -3.6f else 0f
    override val cometRot: Float get() = if (state == FaceIdState.Scanning) 0.73f else 0f
    override val cometAlpha: Float get() = if (state == FaceIdState.Scanning) 1f else 0f
    override val breathWeight: Float get() = if (state == FaceIdState.Scanning) 1f else 0f
    override val breathWave: Float get() = if (state == FaceIdState.Scanning) 0.42f else 0f
    override val lensPhase: Float get() = if (state == FaceIdState.Scanning) 0.47f else 0f
    override val lensAlpha: Float get() = if (state == FaceIdState.Scanning) 1f else 0f
    override val rippleProgress: Float get() = if (state == FaceIdState.Success) 0.44f else 1f
}

@Composable
private fun FaceIdPreviewStage(
    state: FaceIdState,
    modifier: Modifier = Modifier,
    glass: Boolean = true,
    background: Color = Color.Black,
    tint: Color = Color.White,
    glyphSize: Dp = 150.dp,
) {
    val geometry = remember { FaceIdGlyphGeometry() }
    val brushes = remember(tint) { FaceIdBrushes(tint, DemoSuccessTint, DemoErrorTint) }
    val values = remember(state) { FaceIdPreviewValues(state) }
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(background)
            .padding(20.dp),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(glyphSize)
                .drawWithCache {
                    val unit = this.size.minDimension / FACE_ID_VIEWPORT
                    val origin = Offset(
                        (this.size.width - FACE_ID_VIEWPORT * unit) * 0.5f,
                        (this.size.height - FACE_ID_VIEWPORT * unit) * 0.5f,
                    )
                    onDrawBehind {
                        drawFaceIdGlyph(
                            geometry = geometry,
                            brushes = brushes,
                            values = values,
                            glass = glass,
                            shaderLens = false,
                            origin = origin,
                            unit = unit,
                        )
                    }
                },
        )
    }
}

@Preview(name = "Idle", showBackground = true, backgroundColor = 0xFF000000, widthDp = 360, heightDp = 480)
@Composable
private fun FaceIdIdlePreview() {
    FaceIdPreviewStage(state = FaceIdState.Idle)
}

@Preview(name = "Scanning", showBackground = true, backgroundColor = 0xFF000000, widthDp = 360, heightDp = 480)
@Composable
private fun FaceIdScanningPreview() {
    FaceIdPreviewStage(state = FaceIdState.Scanning)
}

@Preview(name = "Success", showBackground = true, backgroundColor = 0xFF000000, widthDp = 360, heightDp = 480)
@Composable
private fun FaceIdSuccessPreview() {
    FaceIdPreviewStage(state = FaceIdState.Success)
}

@Preview(name = "Failure", showBackground = true, backgroundColor = 0xFF000000, widthDp = 360, heightDp = 480)
@Composable
private fun FaceIdFailurePreview() {
    FaceIdPreviewStage(state = FaceIdState.Failure)
}

@Preview(name = "Glass on light", showBackground = true, backgroundColor = 0xFFF2F3F6, widthDp = 360, heightDp = 480)
@Composable
private fun FaceIdLightPreview() {
    FaceIdPreviewStage(
        state = FaceIdState.Idle,
        background = Color(0xFFF2F3F6),
        tint = Color(0xFF101318),
    )
}

@Preview(name = "Flat · Scanning", showBackground = true, backgroundColor = 0xFF000000, widthDp = 360, heightDp = 480)
@Composable
private fun FaceIdFlatPreview() {
    FaceIdPreviewStage(state = FaceIdState.Scanning, glass = false)
}
