package com.mi.summon.muse.hook

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.provider.Settings
import com.mi.summon.muse.core.InputMode
import com.mi.summon.muse.core.SummonLog
import io.github.libxposed.api.XposedInterface.Chain
import io.github.libxposed.api.XposedInterface.Hooker
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.HotReloadedParam
import io.github.libxposed.api.XposedModuleInterface.HotReloadingParam
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
import io.github.libxposed.api.XposedModuleInterface.SystemServerStartingParam
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * 长按电源键：超级小爱 -> Muse 数字助理。
 *
 * - 拦截 ShortCutActionsUtils#launchVoiceAssistant 的 long_press_power_key
 *   及 PhoneWindowManager 中小爱/助理相关方法
 * - 小爱 power_wakeup 偏好恒为 false，阻止它抢回电源键
 * - 默认助理设置指向 Muse 的 VoiceInteractionService 并拦截开机回写
 * - 拦截后显示 Muse 自己的助理会话
 *
 * 前提：Muse 需被授予 HyperOS「后台弹出界面」权限，否则其助理
 * Activity 在其他应用前台时会被系统挡住，界面不出现。
 */
class HookEntry : XposedModule() {

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        super.onModuleLoaded(param)
        SummonLog.module = this
    }

    @Volatile private var systemHooksInstalled = false

    override fun onSystemServerStarting(param: SystemServerStartingParam) {
        super.onSystemServerStarting(param)
        installSystemHooks(param.classLoader)
    }

    override fun onPackageReady(param: PackageReadyParam) {
        super.onPackageReady(param)
        when (param.packageName) {
            // system_server 首包回调被 onSystemServerStarting 替代，这里仅兜底
            "android" -> installSystemHooks(param.classLoader)
            "com.miui.voiceassist" -> {
                installXiaoAiDisable(param.classLoader)
                VoiceWakeHook.installVoiceAssistHooks(
                    param.classLoader,
                    ::deoptimize,
                    ::installHook,
                    ::currentApplication,
                )
            }
            "com.miui.voicetrigger" -> {
                VoiceWakeHook.installVoiceTriggerHooks(
                    param.classLoader,
                    ::deoptimize,
                    ::installHook,
                    ::currentApplication,
                )
            }
            "com.facebook.aura" -> {
                MuseOverlayHook.install(
                    param.classLoader,
                    ::deoptimize,
                    ::installHook,
                )
            }
        }
    }

    private fun installSystemHooks(cl: ClassLoader) {
        if (systemHooksInstalled) return
        systemHooksInstalled = true
        installPowerKeyHooks(cl)
        installAssistantPersist(cl)
    }

    // ---------- 热重载（API 102） ----------

    override fun onHotReloading(param: HotReloadingParam): Boolean {
        unregisterUserReceiver()
        return true
    }

    override fun onHotReloaded(param: HotReloadedParam) {
        super.onHotReloaded(param)
        SummonLog.module = this
        param.oldHookHandles.forEach { runCatching { it.unhook() } }
        val cl = findTargetClassLoader(param) ?: return
        val process = param.processName
        when {
            process == "system" || process == "system_server" -> {
                systemHooksInstalled = false
                installSystemHooks(cl)
                val sysCtx = systemContext()
                writeAssistantSettings(sysCtx)
                registerUserReceiver(sysCtx)
            }
            process == "com.miui.voiceassist" || process.startsWith("com.miui.voiceassist:") -> {
                installXiaoAiDisable(cl)
                VoiceWakeHook.installVoiceAssistHooks(
                    cl,
                    ::deoptimize,
                    ::installHook,
                    ::currentApplication,
                )
            }
            process == "com.miui.voicetrigger" || process.startsWith("com.miui.voicetrigger:") -> {
                VoiceWakeHook.installVoiceTriggerHooks(
                    cl,
                    ::deoptimize,
                    ::installHook,
                    ::currentApplication,
                )
            }
            process == "com.facebook.aura" || process.startsWith("com.facebook.aura:") -> {
                MuseOverlayHook.install(
                    cl,
                    ::deoptimize,
                    ::installHook,
                )
            }
            else -> SummonLog.w("onHotReloaded skipped unknown process=$process")
        }
    }

    private fun findTargetClassLoader(param: HotReloadedParam): ClassLoader? {
        val candidates = listOfNotNull(
            currentApplication()?.classLoader,
            param.oldHookHandles.firstOrNull()?.executable?.declaringClass?.classLoader,
            systemContext()?.classLoader,
            ClassLoader.getSystemClassLoader(),
            Thread.currentThread().contextClassLoader,
            javaClass.classLoader?.parent,
        ).distinct()
        val process = param.processName
        val probeClasses = when {
            process == "system" || process == "system_server" ->
                listOf("com.android.server.policy.PhoneWindowManager")
            process == "com.miui.voiceassist" || process.startsWith("com.miui.voiceassist:") ->
                listOf("com.xiaomi.voiceassistant.VoiceService")
            process == "com.miui.voicetrigger" || process.startsWith("com.miui.voicetrigger:") ->
                listOf("com.miui.voicetrigger.VoiceTriggerService")
            process == "com.facebook.aura" || process.startsWith("com.facebook.aura:") ->
                MuseOverlayHook.CANDIDATE_CLASSES
            else -> emptyList()
        }
        if (probeClasses.isNotEmpty()) {
            for (candidate in candidates) {
                if (probeClasses.any { runCatching { Class.forName(it, false, candidate) }.isSuccess }) {
                    return candidate
                }
            }
        }
        return candidates.firstOrNull()
    }

    private fun installHook(method: Method, id: String, hooker: Hooker) {
        val builder = hook(method)
        if (apiVersion >= 102) builder.setId("summonmuse:$id")
        builder.intercept(hooker)
    }

    // ---------- 电源键拦截 ----------

    private fun installPowerKeyHooks(cl: ClassLoader) {
        runCatching {
            val clazz = Class.forName(
                "com.miui.server.input.util.ShortCutActionsUtils", false, cl
            )
            val method = clazz.getDeclaredMethod(
                "launchVoiceAssistant", String::class.java, Bundle::class.java
            )
            deoptimize(method)
            installHook(method, "shortcut-launchVoiceAssistant", object : Hooker {
                override fun intercept(chain: Chain): Any? {
                    if (chain.args.firstOrNull() != "long_press_power_key") {
                        return chain.proceed()
                    }
                    val context = findContext(chain.thisObject) ?: currentApplication()
                    if (context != null && summon(context, InputMode.TEXT_KEYBOARD)) return true
                    return chain.proceed()
                }
            })
        }.onFailure { SummonLog.w("ShortCutActionsUtils hook failed", it) }

        runCatching {
            val pwm = Class.forName(
                "com.android.server.policy.PhoneWindowManager", false, cl
            )
            for (method in pwm.declaredMethods) {
                if (!shouldHookPowerMethod(method)) continue
                runCatching {
                    deoptimize(method)
                    installHook(
                        method,
                        "pwm:${method.name}:${method.parameterTypes.size}",
                        object : Hooker {
                            override fun intercept(chain: Chain): Any? {
                                val context = findContext(chain.thisObject)
                                    ?: currentApplication()
                                if (context != null && summon(context, InputMode.TEXT_KEYBOARD)) {
                                    return interceptResult(method)
                                }
                                return chain.proceed()
                            }
                        }
                    )
                }.onFailure { SummonLog.w("hook PWM#${method.name} failed", it) }
            }
        }.onFailure { SummonLog.w("PhoneWindowManager hook failed", it) }
    }

    private fun shouldHookPowerMethod(method: Method): Boolean {
        val name = method.name
        val known = name.contains("XiaoAi") || name.contains("xiaoAi") ||
            name.contains("AiKey") ||
            name == "launchAssistAction" || name == "launchAssistantAction" ||
            name == "launchVoiceAssist" || name == "launchVoiceAssistant" ||
            name == "launchVoiceAssistWithWakeLock"
        if (!known || Modifier.isStatic(method.modifiers)) return false
        val rt = method.returnType
        return rt == Void.TYPE || rt == Boolean::class.javaPrimitiveType ||
            rt == Int::class.javaPrimitiveType
    }

    private fun interceptResult(method: Method): Any? = when (method.returnType) {
        Boolean::class.javaPrimitiveType -> true
        Int::class.javaPrimitiveType -> 0
        else -> null
    }

    // ---------- 小爱抢占禁用 ----------

    private fun installXiaoAiDisable(cl: ClassLoader) {
        runCatching {
            val editor = Class.forName(
                "android.app.SharedPreferencesImpl\$EditorImpl", false, cl
            )
            val putBoolean = editor.getDeclaredMethod(
                "putBoolean", String::class.java, Boolean::class.javaPrimitiveType
            )
            installHook(putBoolean, "xiaoai-putBoolean", object : Hooker {
                override fun intercept(chain: Chain): Any? {
                    if (chain.args.firstOrNull() == "power_wakeup") {
                        return chain.proceed(arrayOf(chain.args[0], false))
                    }
                    return chain.proceed()
                }
            })
        }.onFailure { SummonLog.w("XiaoAi putBoolean hook failed", it) }

        runCatching {
            val impl = Class.forName("android.app.SharedPreferencesImpl", false, cl)
            val getBoolean = impl.getDeclaredMethod(
                "getBoolean", String::class.java, Boolean::class.javaPrimitiveType
            )
            installHook(getBoolean, "xiaoai-getBoolean", object : Hooker {
                override fun intercept(chain: Chain): Any? {
                    if (chain.args.firstOrNull() == "power_wakeup") return false
                    return chain.proceed()
                }
            })
        }.onFailure { SummonLog.w("XiaoAi getBoolean hook failed", it) }
    }

    // ---------- 默认助理持久化 ----------

    @Volatile private var blockBootRewrite = true
    @Volatile private var receiverRegistered = false
    @Volatile private var userReceiver: BroadcastReceiver? = null
    @Volatile private var receiverContext: Context? = null

    private fun installAssistantPersist(cl: ClassLoader) {
        runCatching {
            val sysServer = Class.forName("com.android.server.SystemServer", false, cl)
            for (method in sysServer.declaredMethods.filter { it.name == "startOtherServices" }) {
                installHook(
                    method,
                    "sysserver-startOtherServices:${method.parameterTypes.size}",
                    object : Hooker {
                        override fun intercept(chain: Chain): Any? {
                            val result = chain.proceed()
                            val context = systemContext()
                            writeAssistantSettings(context)
                            registerUserReceiver(context)
                            return result
                        }
                    }
                )
            }
        }.onFailure { SummonLog.w("SystemServer hook failed", it) }

        runCatching {
            for (method in Settings.Secure::class.java.declaredMethods
                .filter { it.name == "putStringForUser" }) {
                installHook(
                    method,
                    "settings-putStringForUser:${method.parameterTypes.size}",
                    object : Hooker {
                        override fun intercept(chain: Chain): Any? {
                            if (!blockBootRewrite || chain.args.size < 3) {
                                return chain.proceed()
                            }
                            val key = chain.args[1] as? String ?: return chain.proceed()
                            val value = chain.args[2] as? String ?: return chain.proceed()
                            val wantsXiaoAi = value.contains("voiceassist") ||
                                value.contains("xiaomi.voiceassistant")
                            if (wantsXiaoAi &&
                                (key == "assistant" || key == "voice_interaction_service")
                            ) {
                                val args = chain.args.toTypedArray()
                                args[2] = MUSE_VIS
                                return chain.proceed(args)
                            }
                            return chain.proceed()
                        }
                    }
                )
            }
        }.onFailure { SummonLog.w("putStringForUser hook failed", it) }
    }

    private fun registerUserReceiver(context: Context?) {
        if (context == null || receiverRegistered) return
        runCatching {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_USER_UNLOCKED)
                addAction(Intent.ACTION_BOOT_COMPLETED)
                addAction(VoiceWakeHook.ACTION_VOICE_WAKE)
            }
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(receiverContext: Context, intent: Intent) {
                    when (intent.action) {
                        Intent.ACTION_BOOT_COMPLETED -> {
                            blockBootRewrite = false
                        }
                        VoiceWakeHook.ACTION_VOICE_WAKE ->
                            summon(receiverContext, InputMode.VOICE)
                        else -> writeAssistantSettings(receiverContext)
                    }
                }
            }
            context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            userReceiver = receiver
            receiverContext = context
            receiverRegistered = true
        }.onFailure { SummonLog.w("register receiver failed", it) }
    }

    private fun unregisterUserReceiver() {
        runCatching {
            val receiver = userReceiver
            if (receiver != null) receiverContext?.unregisterReceiver(receiver)
        }
        userReceiver = null
        receiverContext = null
        receiverRegistered = false
    }

    private fun writeAssistantSettings(context: Context?) {
        if (context == null) return
        runCatching {
            val cr = context.contentResolver
            Settings.Secure.putString(cr, "assistant", MUSE_VIS)
            Settings.Secure.putString(cr, "voice_interaction_service", MUSE_VIS)
            Settings.Secure.putString(cr, "voice_recognition_service", MUSE_RECOG)
            Settings.Secure.putInt(cr, "assist_structure_enabled", 1)
            Settings.Secure.putInt(cr, "assist_screenshot_enabled", 1)
            Settings.Global.putInt(cr, "power_button_long_press", 5)
            Settings.System.putString(cr, "long_press_power_key", "launch_voice_assistant")
        }.onFailure { SummonLog.w("write assistant settings failed", it) }
    }

    // ---------- 唤起 Muse 助理 ----------

    @Volatile private var lastSummonAt = 0L

    private fun summon(context: Context, mode: InputMode): Boolean {
        val now = System.currentTimeMillis()
        if (now - lastSummonAt < 1500) return true
        writeAssistantSettings(context)
        runCatching {
            InputMode.write(context.contentResolver, mode)
        }.onFailure { SummonLog.w("write input mode failed", it) }
        val ok = showVoiceInteractionSession()
        if (ok) lastSummonAt = now
        return ok
    }

    private fun showVoiceInteractionSession(): Boolean = runCatching {
        val sm = Class.forName("android.os.ServiceManager")
        val binder = sm.getMethod("getService", String::class.java)
            .invoke(null, "voiceinteraction") as? android.os.IBinder
            ?: return@runCatching false
        val stub = Class.forName(
            "com.android.internal.app.IVoiceInteractionManagerService\$Stub"
        )
        val service = stub.getMethod("asInterface", android.os.IBinder::class.java)
            .invoke(null, binder) ?: return@runCatching false
        val method = (service.javaClass.methods.asSequence() +
            service.javaClass.declaredMethods.asSequence())
            .firstOrNull {
                it.name == "showSessionForActiveService" && isKnownSignature(it)
            } ?: run {
                SummonLog.w("showSessionForActiveService signature not found")
                return@runCatching false
            }
        method.isAccessible = true
        val args = method.parameterTypes.map { type ->
            when (type) {
                Bundle::class.java -> Bundle().apply {
                    // 6 = 原生电源键唤起路径
                    putInt("invocation_type", 6)
                    putString("invocation_source", "POWER_LONG_PRESS")
                    putBoolean("request_assist_structure", true)
                    putBoolean("request_assist_screenshot", true)
                }
                // SHOW_WITH_ASSIST | SHOW_SOURCE_ASSIST_GESTURE
                Int::class.javaPrimitiveType, Integer::class.java -> 5
                Boolean::class.javaPrimitiveType, java.lang.Boolean::class.java -> false
                else -> null
            }
        }.toTypedArray()
        method.invoke(service, *args) != false
    }.onFailure { SummonLog.w("showSession failed", it) }.getOrDefault(false)

    private fun isKnownSignature(method: Method): Boolean {
        var hasBundle = false
        var hasFlags = false
        for (type in method.parameterTypes) {
            when {
                type == Bundle::class.java -> hasBundle = true
                type == Int::class.javaPrimitiveType || type == Integer::class.java ->
                    hasFlags = true
                type == Boolean::class.javaPrimitiveType ||
                    type == java.lang.Boolean::class.java -> Unit
                type == String::class.java -> Unit
                type == android.os.IBinder::class.java -> Unit
                type.isInterface && type.simpleName.endsWith("Callback") -> Unit
                else -> return false
            }
        }
        return hasBundle && hasFlags
    }

    // ---------- 工具 ----------

    private fun findContext(target: Any?): Context? {
        var clazz: Class<*>? = target?.javaClass ?: return null
        while (clazz != null) {
            for (field in clazz.declaredFields) {
                if (Context::class.java.isAssignableFrom(field.type)) {
                    runCatching {
                        field.isAccessible = true
                        (field.get(target) as? Context)?.let { return it }
                    }
                }
            }
            clazz = clazz.superclass
        }
        return null
    }

    private fun currentApplication(): Context? = runCatching {
        Class.forName("android.app.ActivityThread")
            .getMethod("currentApplication").invoke(null) as? Context
    }.getOrNull()

    private fun systemContext(): Context? = runCatching {
        val at = Class.forName("android.app.ActivityThread")
        val thread = at.getMethod("currentActivityThread").invoke(null)
        thread.javaClass.getMethod("getSystemContext").invoke(thread) as? Context
    }.getOrNull() ?: currentApplication()

    companion object {
        private const val MUSE_VIS =
            "com.facebook.aura/com.facebook.aura.assist.HatchVoiceInteractionService"
        private const val MUSE_RECOG =
            "com.facebook.aura/com.facebook.aura.assist.HatchRecognitionService"
    }
}
