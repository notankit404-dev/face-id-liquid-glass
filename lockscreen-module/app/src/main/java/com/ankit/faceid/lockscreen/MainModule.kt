package com.ankit.faceid.lockscreen

import android.graphics.Canvas
import android.util.Log
import android.view.ViewGroup
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * libxposed entry point. Runs inside com.android.systemui only.
 *
 * Every hook is resolved lazily and installed defensively: a missing class or
 * method, or an exception thrown while installing, is logged and skipped so a
 * slightly different PixelOS build can never stop SystemUI from starting.
 */
class MainModule : XposedModule() {

    override fun onPackageReady(param: XposedModuleInterface.PackageReadyParam) {
        if (param.packageName != TARGET_PACKAGE) return
        try {
            log(Log.INFO, TAG, "Preparing hooks for ${param.packageName}")
            installHooks(param.classLoader)
        } catch (t: Throwable) {
            log(Log.ERROR, TAG, "Hook installation failed", t)
        }
    }

    // ------------------------------------------------------------- installation

    private fun installHooks(cl: ClassLoader) {
        hookOverlayRoots(cl)
        hookFaceState(cl)
        hookStockFaceUi(cl)
        log(Log.INFO, TAG, "Hook installation finished")
    }

    private fun hookOverlayRoots(cl: ClassLoader) {
        // Legacy keyguard (SceneContainerFlag disabled): KeyguardRootViewBinder
        // receives the KeyguardRootView as its first argument.
        val binderClass = findClass(cl, "com.android.systemui.keyguard.ui.binder.KeyguardRootViewBinder")
        val bind = binderClass?.declaredMethods?.firstOrNull { m ->
            m.name == "bind" &&
                Modifier.isStatic(m.modifiers) &&
                m.parameterCount > 0 &&
                ViewGroup::class.java.isAssignableFrom(m.parameterTypes[0])
        }
        hookSafely(bind, "KeyguardRootViewBinder.bind", object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val result = chain.proceed()
                try {
                    (chain.getArg(0) as? ViewGroup)?.let { LockOverlayController.attach(it) }
                } catch (t: Throwable) {
                    Log.w(TAG, "Keyguard root attach failed", t)
                }
                return result
            }
        })

        // Scene container keyguard (SceneContainerFlag enabled): the real
        // window root is SceneWindowRootView; its init() runs once right after
        // inflation and before it is attached to the window.
        val sceneRootClass = findClass(cl, "com.android.systemui.scene.ui.view.SceneWindowRootView")
        val sceneInit = sceneRootClass?.declaredMethods?.firstOrNull { m ->
            m.name == "init" &&
                !Modifier.isStatic(m.modifiers) &&
                !Modifier.isAbstract(m.modifiers) &&
                m.parameterCount > 8
        }
        hookSafely(sceneInit, "SceneWindowRootView.init", object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val result = chain.proceed()
                try {
                    (chain.thisObject as? ViewGroup)?.let { LockOverlayController.attach(it) }
                } catch (t: Throwable) {
                    Log.w(TAG, "Scene root attach failed", t)
                }
                return result
            }
        })
    }

    private fun hookFaceState(cl: ClassLoader) {
        val kumClass = findClass(cl, "com.android.keyguard.KeyguardUpdateMonitor") ?: return
        val isRunning = findMethod(kumClass, "isFaceAuthOrDetectionRunning")?.also { m ->
            try {
                m.isAccessible = true
            } catch (t: Throwable) {
                log(Log.WARN, TAG, "Cannot make face-running getter accessible", t)
            }
        }

        val notifyRunning = findMethod(kumClass, "notifyFaceRunningStateChanged")
        hookSafely(notifyRunning, "KeyguardUpdateMonitor.notifyFaceRunningStateChanged", object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val result = chain.proceed()
                try {
                    val running = isRunning?.invoke(chain.thisObject) as? Boolean ?: false
                    LockOverlayController.onFaceRunning(running)
                } catch (t: Throwable) {
                    Log.w(TAG, "Reading face running state failed", t)
                }
                return result
            }
        })

        // Trigger before the original so the success glyph is already on screen
        // when SystemUI starts dismissing keyguard. handleFaceAuthenticated()
        // only reaches onFaceAuthenticated() after checking going-to-sleep and
        // the selected user, so this does not fire for aborted results.
        val authenticated = findMethod(
            kumClass,
            "onFaceAuthenticated",
            Int::class.javaPrimitiveType!!,
            Boolean::class.javaPrimitiveType!!,
        )
        hookSafely(authenticated, "KeyguardUpdateMonitor.onFaceAuthenticated", object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                try {
                    LockOverlayController.onFaceAuthenticated()
                } catch (t: Throwable) {
                    Log.w(TAG, "Success trigger failed", t)
                }
                return chain.proceed()
            }
        })

        val failed = findMethod(kumClass, "handleFaceAuthFailed")
        hookSafely(failed, "KeyguardUpdateMonitor.handleFaceAuthFailed", object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val result = chain.proceed()
                try {
                    LockOverlayController.onFaceFailed()
                } catch (t: Throwable) {
                    Log.w(TAG, "Failure trigger failed", t)
                }
                return result
            }
        })

        val error = findMethod(
            kumClass,
            "handleFaceError",
            Int::class.javaPrimitiveType!!,
            String::class.java,
        )
        hookSafely(error, "KeyguardUpdateMonitor.handleFaceError", object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val result = chain.proceed()
                try {
                    (chain.getArg(0) as? Int)?.let { LockOverlayController.onFaceError(it) }
                } catch (t: Throwable) {
                    Log.w(TAG, "Error trigger failed", t)
                }
                return result
            }
        })
    }

    private fun hookStockFaceUi(cl: ClassLoader) {
        // 1. "Recognizing face..." text shown while face auth is running.
        val kicClass = findClass(cl, "com.android.systemui.statusbar.KeyguardIndicationController")
        val showRecognizing = findVoidMethod(kicClass, "showFaceUnlockRecognizingMessage")
        hookSafely(showRecognizing, "KeyguardIndicationController.showFaceUnlockRecognizingMessage",
            object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    // Swallow the call: the Liquid Glass glyph is the indicator now.
                    return null
                }
            })

        // 2. Camera-cutout scanning rim from FaceScanningOverlay. Only the rim
        // is suppressed; drawCameraProtection() and its privacy dot keep working.
        val overlayClass = findClass(cl, "com.android.systemui.FaceScanningOverlay")
        val drawRim = findVoidMethod(overlayClass, "drawFaceScanningRim", Canvas::class.java)
        hookSafely(drawRim, "FaceScanningOverlay.drawFaceScanningRim", object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                return null
            }
        })
    }

    // ------------------------------------------------------------------ helpers

    private fun findClass(cl: ClassLoader, name: String): Class<*>? {
        return try {
            Class.forName(name, false, cl)
        } catch (t: Throwable) {
            log(Log.WARN, TAG, "Class not found: $name")
            null
        }
    }

    private fun findMethod(owner: Class<*>?, name: String, vararg params: Class<*>): Method? {
        if (owner == null) return null
        return try {
            owner.getDeclaredMethod(name, *params)
        } catch (t: Throwable) {
            log(Log.WARN, TAG, "Method not found: ${owner.name}#$name")
            null
        }
    }

    /**
     * Finds a method and verifies it returns void before installing a hook
     * that swallows it and returns null.
     */
    private fun findVoidMethod(owner: Class<*>?, name: String, vararg params: Class<*>): Method? {
        val method = findMethod(owner, name, *params) ?: return null
        if (method.returnType != Void.TYPE) {
            log(Log.WARN, TAG, "Skipping $name: unexpected return type ${method.returnType}")
            return null
        }
        return method
    }

    private fun hookSafely(method: Method?, label: String, hooker: XposedInterface.Hooker) {
        if (method == null) {
            log(Log.WARN, TAG, "Skipping $label (not present in this SystemUI)")
            return
        }
        try {
            hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(hooker)
            log(Log.INFO, TAG, "Hooked $label")
        } catch (t: Throwable) {
            log(Log.ERROR, TAG, "Unable to hook $label", t)
        }
    }

    private companion object {
        const val TAG = "FaceIdLockScreen"
        const val TARGET_PACKAGE = "com.android.systemui"
    }
}
