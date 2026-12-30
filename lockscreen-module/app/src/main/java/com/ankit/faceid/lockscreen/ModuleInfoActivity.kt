package com.ankit.faceid.lockscreen

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * Launcher screen for the module: a live preview of the glyph plus install
 * instructions. The actual lock-screen work happens in [MainModule] inside
 * com.android.systemui.
 */
class ModuleInfoActivity : Activity() {
    private var preview: FaceIdLockView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "Face ID Lock Screen"

        val density = resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density + 0.5f).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(32), dp(24), dp(32))
            setBackgroundColor(Color.rgb(11, 13, 18))
        }

        root.addView(TextView(this).apply {
            text = "Liquid Glass Face ID"
            setTextColor(Color.WHITE)
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 26f)
            setTypeface(Typeface.create("sans-serif", Typeface.BOLD))
            gravity = Gravity.CENTER
        })

        root.addView(TextView(this).apply {
            text = "LSPosed module for PixelOS SystemUI"
            setTextColor(Color.rgb(154, 163, 178))
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 14f)
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, dp(20))
        })

        val previewBox = FrameLayout(this).apply {
            background = rounded(
                fill = Color.rgb(18, 22, 30),
                stroke = Color.rgb(38, 46, 60),
                radiusDp = 28f,
                density = density,
            )
            clipChildren = false
            clipToOutline = true
        }
        preview = FaceIdLockView(this).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
        previewBox.addView(
            preview,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        root.addView(
            previewBox,
            LinearLayout.LayoutParams(dp(260), dp(210)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            },
        )

        val buttonRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(18), 0, dp(18))
        }
        buttonRow.addView(makeButton("Scan", density) { preview?.apply { forceHide(); startScanning() } })
        buttonRow.addView(makeButton("Success", density) { preview?.playSuccess() })
        buttonRow.addView(makeButton("Failure", density) { preview?.playFailure() })
        root.addView(buttonRow)

        root.addView(TextView(this).apply {
            text = "Install\n\n" +
                "1. Enable “Face ID Lock Screen” in LSPosed.\n" +
                "2. Keep com.android.systemui in scope (enabled by default).\n" +
                "3. Reboot, or restart SystemUI from LSPosed.\n" +
                "4. Lock the phone and look at it. After a reboot, unlock once " +
                "with your PIN/pattern so face unlock can start.\n\n" +
                "What changes on the lock screen\n\n" +
                "• The “Recognizing face…” line is hidden.\n" +
                "• The camera-cutout scanning rim is hidden; the camera privacy " +
                "dot still works.\n" +
                "• The Liquid Glass glyph fades in while face auth runs, turns " +
                "green with a rippling circle on success, and shakes red on failure.\n\n" +
                "Troubleshooting\n\n" +
                "If nothing appears, check LSPosed logs and logcat filtered by " +
                "“FaceIdLockScreen”. Every hook is optional, so a mismatch logs " +
                "“Skipping …” and leaves stock SystemUI untouched."
            setTextColor(Color.rgb(190, 198, 212))
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 14f)
            setLineSpacing(dp(3).toFloat(), 1f)
        })

        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.rgb(11, 13, 18))
            isFillViewport = true
            addView(root, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ))
        }
        scroll.setOnApplyWindowInsetsListener { view, insets ->
            val bars = insets.getInsets(
                android.view.WindowInsets.Type.systemBars() or
                    android.view.WindowInsets.Type.displayCutout(),
            )
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        setContentView(scroll)
    }

    private fun makeButton(label: String, density: Float, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            isAllCaps = false
            setTextColor(Color.WHITE)
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 14f)
            background = rounded(
                fill = Color.rgb(30, 38, 51),
                stroke = Color.rgb(52, 64, 84),
                radiusDp = 22f,
                density = density,
            )
            stateListAnimator = null
            minWidth = 0
            minHeight = 0
            setPadding(dp(16), dp(10), dp(16), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(5); marginEnd = dp(5) }
            setOnClickListener { onClick() }
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    private fun rounded(fill: Int, stroke: Int, radiusDp: Float, density: Float): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(fill)
            setStroke((1f * density + 0.5f).toInt(), stroke)
            cornerRadius = radiusDp * density
        }
    }

    override fun onResume() {
        super.onResume()
        preview?.startScanning()
    }

    override fun onPause() {
        preview?.forceHide()
        preview?.visibility = View.GONE
        super.onPause()
    }
}
