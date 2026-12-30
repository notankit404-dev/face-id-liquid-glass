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
 */
internal object LockOverlayController {
    private const val TAG = "FaceIdLockScreen"
    private const val OVERLAY_TAG = "com.ankit.faceid.lockscreen.OVERLAY"

    private val mainHandler = Handler(Looper.getMainLooper())
    private val roots = ArrayList<WeakReference<ViewGroup>>()
    private var faceRunning = false

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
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

    /** Called once per root view after its container has been set up. */
    fun attach(root: ViewGroup) {
        runOnMain {
            try {
                pruneRoots()
                if (overlayIn(root) != null) return@runOnMain
                val overlay = FaceIdLockView(root.context)
                overlay.tag = OVERLAY_TAG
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
            } catch (t: Throwable) {
                Log.e(TAG, "Unable to attach overlay to ${root.javaClass.simpleName}", t)
            }
        }
    }

    /**
     * Mirrors KeyguardUpdateMonitor.isFaceAuthOrDetectionRunning(). When face
     * auth stops we only dismiss a scan that is still in progress, so a
     * success or failure animation is never cut short by the running=false
     * notification that follows it.
     */
    fun onFaceRunning(running: Boolean) {
        runOnMain {
            faceRunning = running
            if (running) {
                activeOverlays(requireShown = true).forEach { it.startScanning() }
            } else {
                activeOverlays(requireShown = false).forEach { it.dismissIfScanning() }
            }
        }
    }

    fun onFaceAuthenticated() {
        runOnMain {
            faceRunning = false
            activeOverlays(requireShown = true).forEach { it.playSuccess() }
        }
    }

    fun onFaceFailed() {
        runOnMain {
            activeOverlays(requireShown = true).forEach { it.playFailure() }
        }
    }

    /**
     * FACE_ERROR_TIMEOUT (3) and FACE_ERROR_CANCELED (5) mean the scan simply
     * ended, so fade out instead of flashing an error. Lockout, hardware and
     * processing errors get the failure shake.
     */
    fun onFaceError(msgId: Int) {
        runOnMain {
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
