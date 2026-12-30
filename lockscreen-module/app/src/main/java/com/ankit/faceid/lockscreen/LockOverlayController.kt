package com.ankit.faceid.lockscreen

import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.ViewGroup
import java.lang.ref.WeakReference

/**
 * Owns every overlay view injected into SystemUI and serializes face-auth
 * signals from the hooks into glyph states.
 *
 * Two roots are supported because Android 17 SystemUI can run keyguard either
 * in the legacy KeyguardRootView or in the scene-container SceneWindowRootView.
 * Both are non-interactive containers inside the same shade window; only the
 * one belonging to the active variant is ever shown.
 *
 * Every entry point is exception-guarded. If the overlay itself fails more than
 * [MAX_FATAL_ERRORS] times, the controller permanently disables itself for the
 * lifetime of the SystemUI process rather than risk another crash.
 */
internal object LockOverlayController {
    private const val TAG = "FaceIdLockScreen"
    private const val OVERLAY_TAG = "com.ankit.faceid.lockscreen.OVERLAY"
    private const val MAX_FATAL_ERRORS = 3

    private val mainHandler = Handler(Looper.getMainLooper())
    private val roots = ArrayList<WeakReference<ViewGroup>>()
    private var faceRunning = false
    private var fatalErrors = 0
    private var disabled = false

    private fun runOnMain(where: String, block: () -> Unit) {
        val safeBlock = Runnable {
            if (disabled) return@Runnable
            try {
                block()
            } catch (t: Throwable) {
                try {
                    Log.e(TAG, "Controller.$where failed", t)
                } catch (_: Throwable) {
                }
            }
        }
        try {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                safeBlock.run()
            } else {
                mainHandler.post(safeBlock)
            }
        } catch (t: Throwable) {
            try {
                Log.e(TAG, "Controller.$where dispatch failed", t)
            } catch (_: Throwable) {
            }
        }
    }

    private fun isSupportedRoot(root: ViewGroup): Boolean {
        var type: Class<*>? = root.javaClass
        while (type != null) {
            val name = type.name
            if (name.endsWith("KeyguardRootView") ||
                name.endsWith("SceneWindowRootView") ||
                name.endsWith("WindowRootView") ||
                name.endsWith("NotificationShadeWindowView")
            ) {
                return true
            }
            type = type.superclass
        }
        return false
    }

    private fun overlayIn(root: ViewGroup): FaceIdLockView? {
        for (i in 0 until root.childCount) {
            val child = root.getChildAt(i)
            if (child is FaceIdLockView && child.tag == OVERLAY_TAG) return child
        }
        return null
    }

    private fun pruneRoots() {
        val iterator = roots.iterator()
        while (iterator.hasNext()) {
            val root = iterator.next().get()
            if (root == null || !root.isAttachedToWindow) iterator.remove()
        }
    }

    private fun activeOverlays(requireShown: Boolean): List<FaceIdLockView> {
        val result = ArrayList<FaceIdLockView>(2)
        for (ref in roots) {
            val root = ref.get() ?: continue
            if (!root.isAttachedToWindow) continue
            if (requireShown && !root.isShown) continue
            overlayIn(root)?.let { result.add(it) }
        }
        return result
    }

    private fun onOverlayFatal(root: ViewGroup, overlay: FaceIdLockView, t: Throwable) {
        try {
            Log.e(TAG, "Overlay disabled after internal error", t)
        } catch (_: Throwable) {
        }
        fatalErrors++
        if (fatalErrors >= MAX_FATAL_ERRORS) {
            disabled = true
        }
        // Always post the cleanup: this can be called from inside a draw pass,
        // and it must still run after the controller disabled itself.
        val cleanup = Runnable {
            try {
                (overlay.parent as? ViewGroup)?.removeView(overlay)
            } catch (_: Throwable) {
            }
            try {
                roots.removeAll { it.get() == null || it.get() === root }
            } catch (_: Throwable) {
            }
        }
        try {
            mainHandler.post(cleanup)
        } catch (_: Throwable) {
        }
    }

    /** Called once per root view after its container has been set up. */
    fun attach(root: ViewGroup) {
        runOnMain("attach") {
            if (disabled) return@runOnMain
            if (!isSupportedRoot(root)) {
                Log.w(TAG, "Ignoring unsupported root ${root.javaClass.name}")
                return@runOnMain
            }
            pruneRoots()
            if (overlayIn(root) != null) return@runOnMain
            val overlay = FaceIdLockView(root.context)
            overlay.tag = OVERLAY_TAG
            overlay.onFatalError = { t -> onOverlayFatal(root, overlay, t) }
            root.addView(
                overlay,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
            roots.add(WeakReference(root))
            Log.i(
                TAG,
                "Overlay attached to ${root.javaClass.simpleName}; running=$faceRunning",
            )
            if (faceRunning) overlay.startScanning()
        }
    }

    /**
     * Mirrors KeyguardUpdateMonitor.isFaceAuthOrDetectionRunning(). When face
     * auth stops we only dismiss a scan that is still in progress, so a
     * success or failure animation is never cut short by the running=false
     * notification that follows it.
     */
    fun onFaceRunning(running: Boolean) {
        runOnMain("onFaceRunning") {
            faceRunning = running
            if (running) {
                activeOverlays(requireShown = true).forEach { it.startScanning() }
            } else {
                activeOverlays(requireShown = false).forEach { it.dismissIfScanning() }
            }
        }
    }

    fun onFaceAuthenticated() {
        runOnMain("onFaceAuthenticated") {
            faceRunning = false
            activeOverlays(requireShown = false).forEach { it.playSuccess() }
        }
    }

    fun onFaceFailed() {
        runOnMain("onFaceFailed") {
            activeOverlays(requireShown = true).forEach { it.playFailure() }
        }
    }

    /**
     * FACE_ERROR_TIMEOUT (3) and FACE_ERROR_CANCELED (5) mean the scan simply
     * ended, so fade out instead of flashing an error. Lockout, hardware and
     * processing errors get the failure shake.
     */
    fun onFaceError(msgId: Int) {
        runOnMain("onFaceError") {
            if (msgId == FACE_ERROR_TIMEOUT || msgId == FACE_ERROR_CANCELED) {
                faceRunning = false
                activeOverlays(requireShown = false).forEach { it.dismissIfScanning() }
            } else {
                activeOverlays(requireShown = true).forEach { it.playFailure() }
            }
        }
    }

    private const val FACE_ERROR_TIMEOUT = 3
    private const val FACE_ERROR_CANCELED = 5
}
