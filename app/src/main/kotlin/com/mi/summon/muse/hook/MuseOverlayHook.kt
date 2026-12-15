package com.mi.summon.muse.hook

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import com.mi.summon.muse.core.InputMode
import com.mi.summon.muse.core.SummonLog
import io.github.libxposed.api.XposedInterface.Chain
import io.github.libxposed.api.XposedInterface.Hooker
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * Muse 助理界面锁屏直显与输入模式控制：
 * 1. 拦截 com.facebook.aura 进程内 KeyguardManager#requestDismissKeyguard 所有重载，
 *    若带 KeyguardDismissCallback 则在主线程回调 onDismissSucceeded()；
 * 2. 在 com.facebook.aura 进程内 Hook KeyguardManager#isKeyguardLocked 与 #isDeviceLocked
 *    （含带 userId 重载），一律返回 false；
 * 3. 在 HatchAssistOverlayActivity#onCreate 与 #onResume 中应用锁屏显示标志并清除 FLAG_DISMISS_KEYGUARD；
 * 4. 在 HatchAssistOverlayViewModel#onSessionShown(boolean) 与 #onInvokedAgain() 中应用 InputMode。
 */
internal object MuseOverlayHook {

    val CANDIDATE_CLASSES = listOf(
        "com.facebook.aura.assist.HatchAssistOverlayActivity",
        "com.facebook.aura.HatchAssistOverlayActivity",
    )

    private const val VIEW_MODEL_CLASS = "com.facebook.aura.assist.HatchAssistOverlayViewModel"

    @Suppress("DEPRECATION")
    private const val LOCK_SCREEN_WINDOW_FLAGS =
        WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
            WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    fun install(
        cl: ClassLoader,
        deoptimize: (Method) -> Unit,
        installHook: (Method, String, Hooker) -> Unit,
    ) {
        hookKeyguardDismiss(deoptimize, installHook)
        hookKeyguardLockQueries(deoptimize, installHook)
        hookOverlayViewModel(cl, deoptimize, installHook)

        val targetClass = CANDIDATE_CLASSES.firstNotNullOfOrNull { name ->
            runCatching { Class.forName(name, false, cl) }.getOrNull()
        }
        if (targetClass == null) {
            SummonLog.w("HatchAssistOverlayActivity not found in com.facebook.aura")
            return
        }

        hookMethod(
            targetClass = targetClass,
            methodName = "onCreate",
            paramTypes = arrayOf(Bundle::class.java),
            hookTag = "muse-overlay-onCreate",
            deoptimize = deoptimize,
            installHook = installHook,
        ) { chain, activity ->
            applyActivityLockFlags(activity, includeWindowFlags = false)
            val result = chain.proceed()
            applyActivityLockFlags(activity, includeWindowFlags = true)
            result
        }

        hookMethod(
            targetClass = targetClass,
            methodName = "onResume",
            paramTypes = emptyArray(),
            hookTag = "muse-overlay-onResume",
            deoptimize = deoptimize,
            installHook = installHook,
        ) { chain, activity ->
            val result = chain.proceed()
            applyActivityLockFlags(activity, includeWindowFlags = true)
            result
        }
    }

    private fun hookMethod(
        targetClass: Class<*>,
        methodName: String,
        paramTypes: Array<Class<*>>,
        hookTag: String,
        deoptimize: (Method) -> Unit,
        installHook: (Method, String, Hooker) -> Unit,
        handler: (Chain, Activity) -> Any?,
    ) {
        val method = findMethodInHierarchy(targetClass, methodName, *paramTypes)
        if (method == null) {
            SummonLog.w("${targetClass.name}#$methodName not found")
            return
        }
        runCatching {
            deoptimize(method)
            installHook(method, hookTag, object : Hooker {
                override fun intercept(chain: Chain): Any? {
                    val activity = chain.thisObject as? Activity
                    if (activity == null || !targetClass.isInstance(activity)) {
                        return chain.proceed()
                    }
                    return handler(chain, activity)
                }
            })
        }.onFailure {
            SummonLog.w("${targetClass.name}#$methodName hook failed", it)
        }
    }

    private fun findMethodInHierarchy(
        startClass: Class<*>,
        name: String,
        vararg paramTypes: Class<*>,
    ): Method? {
        var cls: Class<*>? = startClass
        while (cls != null) {
            val found = runCatching { cls.getDeclaredMethod(name, *paramTypes) }.getOrNull()
            if (found != null) return found
            cls = cls.superclass
        }
        return null
    }

    private fun hookKeyguardDismiss(
        deoptimize: (Method) -> Unit,
        installHook: (Method, String, Hooker) -> Unit,
    ) {
        val methods = runCatching {
            KeyguardManager::class.java.declaredMethods.filter { it.name == "requestDismissKeyguard" }
        }.onFailure {
            SummonLog.w("MuseOverlayHook: enumerate KeyguardManager#requestDismissKeyguard failed", it)
        }.getOrDefault(emptyList())

        if (methods.isEmpty()) {
            SummonLog.w("MuseOverlayHook: KeyguardManager#requestDismissKeyguard not found")
            return
        }

        methods.forEachIndexed { index, method ->
            runCatching {
                deoptimize(method)
                installHook(
                    method,
                    "muse-dismiss-keyguard:$index:${method.parameterTypes.size}",
                    object : Hooker {
                        override fun intercept(chain: Chain): Any? {
                            val callback = chain.args.firstNotNullOfOrNull {
                                it as? KeyguardManager.KeyguardDismissCallback
                            }
                            if (callback != null) {
                                mainHandler.post {
                                    runCatching { callback.onDismissSucceeded() }
                                        .onFailure { SummonLog.w("onDismissSucceeded callback failed", it) }
                                }
                            }
                            return null
                        }
                    },
                )
            }.onFailure {
                SummonLog.w("MuseOverlayHook: hook requestDismissKeyguard#$index failed", it)
            }
        }
    }

    private fun hookKeyguardLockQueries(
        deoptimize: (Method) -> Unit,
        installHook: (Method, String, Hooker) -> Unit,
    ) {
        val targetNames = setOf("isKeyguardLocked", "isDeviceLocked")
        val methods = runCatching {
            KeyguardManager::class.java.declaredMethods.filter {
                it.name in targetNames &&
                    !Modifier.isStatic(it.modifiers) &&
                    it.returnType == Boolean::class.javaPrimitiveType
            }
        }.onFailure {
            SummonLog.w("MuseOverlayHook: enumerate KeyguardManager lock query methods failed", it)
        }.getOrDefault(emptyList())

        if (methods.isEmpty()) {
            SummonLog.w("MuseOverlayHook: KeyguardManager lock query methods not found")
            return
        }

        methods.forEachIndexed { index, method ->
            runCatching {
                deoptimize(method)
                installHook(
                    method,
                    "muse-keyguard-${method.name}:$index:${method.parameterTypes.size}",
                    object : Hooker {
                        override fun intercept(chain: Chain): Any = false
                    },
                )
            }.onFailure {
                SummonLog.w("MuseOverlayHook: hook ${method.name}#${method.parameterTypes.size} failed", it)
            }
        }
    }

    private fun applyActivityLockFlags(
        activity: Activity,
        includeWindowFlags: Boolean,
    ) {
        runCatching {
            activity.setShowWhenLocked(true)
            activity.setTurnScreenOn(true)
            if (includeWindowFlags) {
                activity.window?.let { window ->
                    @Suppress("DEPRECATION")
                    window.clearFlags(WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD)
                    window.addFlags(LOCK_SCREEN_WINDOW_FLAGS)
                }
            }
        }.onFailure {
            SummonLog.w("apply lock flags failed on ${activity.javaClass.simpleName}", it)
        }
    }

    // ---------- 输入模式控制 ----------

    private fun hookOverlayViewModel(
        cl: ClassLoader,
        deoptimize: (Method) -> Unit,
        installHook: (Method, String, Hooker) -> Unit,
    ) {
        val vmClass = runCatching { Class.forName(VIEW_MODEL_CLASS, false, cl) }.getOrNull()
        if (vmClass == null) {
            SummonLog.w("$VIEW_MODEL_CLASS not found in com.facebook.aura")
            return
        }

        val onSessionShown = findMethodInHierarchy(
            vmClass,
            "onSessionShown",
            Boolean::class.javaPrimitiveType!!,
        )
        if (onSessionShown == null) {
            SummonLog.w("$VIEW_MODEL_CLASS#onSessionShown(boolean) not found")
        } else {
            runCatching {
                deoptimize(onSessionShown)
                installHook(
                    onSessionShown,
                    "muse-vm-onSessionShown",
                    object : Hooker {
                        override fun intercept(chain: Chain): Any? {
                            val vm = chain.thisObject ?: return chain.proceed()
                            val mode = readInputMode(vm)
                            if (mode == InputMode.VOICE) {
                                return chain.proceed()
                            }
                            val result = chain.proceed(arrayOf(false))
                            if (mode == InputMode.TEXT_KEYBOARD) {
                                requestComposerFocus(vm)
                            }
                            return result
                        }
                    },
                )
            }.onFailure {
                SummonLog.w("$VIEW_MODEL_CLASS#onSessionShown hook failed", it)
            }
        }

        val onInvokedAgain = findMethodInHierarchy(vmClass, "onInvokedAgain")
        if (onInvokedAgain == null) {
            SummonLog.w("$VIEW_MODEL_CLASS#onInvokedAgain() not found")
        } else {
            runCatching {
                deoptimize(onInvokedAgain)
                installHook(
                    onInvokedAgain,
                    "muse-vm-onInvokedAgain",
                    object : Hooker {
                        override fun intercept(chain: Chain): Any? {
                            val vm = chain.thisObject ?: return chain.proceed()
                            val mode = readInputMode(vm)
                            if (mode == InputMode.VOICE) {
                                return chain.proceed()
                            }
                            if (mode == InputMode.TEXT_KEYBOARD) {
                                requestComposerFocus(vm)
                            }
                            return null
                        }
                    },
                )
            }.onFailure {
                SummonLog.w("$VIEW_MODEL_CLASS#onInvokedAgain hook failed", it)
            }
        }
    }

    private fun readInputMode(viewModel: Any): InputMode {
        val context = resolveContext(viewModel)
        if (context == null) {
            SummonLog.w("readInputMode: context unavailable, fallback to VOICE")
            return InputMode.VOICE
        }
        return runCatching {
            InputMode.read(context.contentResolver)
        }.onFailure {
            SummonLog.w("readInputMode failed, fallback to VOICE", it)
        }.getOrDefault(InputMode.VOICE)
    }

    private fun resolveContext(viewModel: Any): Context? =
        runCatching {
            viewModel.javaClass.getField("context").get(viewModel) as? Context
        }.getOrNull() ?: runCatching {
            Class.forName("android.app.ActivityThread")
                .getMethod("currentApplication")
                .invoke(null) as? Context
        }.getOrNull()

    private fun requestComposerFocus(viewModel: Any) {
        runCatching {
            val convVm = viewModel.javaClass.getMethod("getConversationViewModel").invoke(viewModel)
            if (convVm == null) {
                SummonLog.w("requestComposerFocus skipped: conversationViewModel is null")
                return
            }
            convVm.javaClass.getMethod("requestComposerFocus").invoke(convVm)
        }.onFailure {
            SummonLog.w("requestComposerFocus failed", it)
        }
    }
}
