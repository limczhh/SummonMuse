package com.mi.summon.muse.hook

import android.content.Context
import android.content.Intent
import com.mi.summon.muse.core.SummonLog
import io.github.libxposed.api.XposedInterface.Chain
import io.github.libxposed.api.XposedInterface.Hooker
import java.lang.reflect.Method

/**
 * 语音唤醒拦截与广播转发：拦截超级小爱的唤醒触发与预唤醒通知，
 * 通过广播交由 system_server 唤起 Muse。
 */
internal object VoiceWakeHook {

    private const val ACTION_VOICE_TRIGGER_START_VOICEASSIST =
        "com.miui.voicetrigger.ACTION_VOICE_TRIGGER_START_VOICEASSIST"
    private const val ACTION_PRE_WAKEUP_NOTIFY =
        "com.miui.voicetrigger.ACTION_PRE_WAKEUP_NOTIFY"
    internal const val ACTION_VOICE_WAKE =
        "com.mi.summon.muse.ACTION_VOICE_WAKE"

    fun installVoiceTriggerHooks(
        cl: ClassLoader,
        deoptimize: (Method) -> Unit,
        installHook: (Method, String, Hooker) -> Unit,
        getAppContext: () -> Context?,
    ) {
        for (methodName in listOf("startForegroundService", "startService")) {
            val target = resolveServiceStartMethod(cl, methodName)
            if (target == null) {
                SummonLog.w("$methodName not found in ContextImpl or ContextWrapper")
                continue
            }
            val (ownerName, method) = target
            runCatching {
                deoptimize(method)
                installHook(method, "voicewake-vt-$methodName", object : Hooker {
                    override fun intercept(chain: Chain): Any? {
                        val intent = chain.args.firstOrNull() as? Intent
                        when (intent?.action) {
                            ACTION_VOICE_TRIGGER_START_VOICEASSIST -> {
                                sendVoiceWakeBroadcast(intent, getAppContext)
                                return intent.component
                            }
                            ACTION_PRE_WAKEUP_NOTIFY -> {
                                return intent.component
                            }
                        }
                        return chain.proceed()
                    }
                })
            }.onFailure {
                SummonLog.w("$ownerName.$methodName hook failed", it)
            }
        }
    }

    fun installVoiceAssistHooks(
        cl: ClassLoader,
        deoptimize: (Method) -> Unit,
        installHook: (Method, String, Hooker) -> Unit,
        getAppContext: () -> Context?,
    ) {
        val className = "com.xiaomi.voiceassistant.VoiceService"
        runCatching {
            val clazz = Class.forName(className, false, cl)
            val method = clazz.getDeclaredMethod("processIntent", Intent::class.java)
            deoptimize(method)
            installHook(method, "voicewake-va-${clazz.simpleName}-processIntent", object : Hooker {
                override fun intercept(chain: Chain): Any? {
                    val intent = chain.args.firstOrNull() as? Intent
                    when (intent?.action) {
                        ACTION_VOICE_TRIGGER_START_VOICEASSIST -> {
                            sendVoiceWakeBroadcast(intent, getAppContext)
                            return null
                        }
                        ACTION_PRE_WAKEUP_NOTIFY -> {
                            return null
                        }
                    }
                    return chain.proceed()
                }
            })
        }.onFailure {
            SummonLog.w("$className.processIntent hook failed", it)
        }
    }

    private fun sendVoiceWakeBroadcast(
        intent: Intent,
        getAppContext: () -> Context?,
    ) {
        val context = getAppContext() ?: run {
            SummonLog.w("voice wake broadcast skipped: null context")
            return
        }
        val wakeupWord = runCatching { intent.getStringExtra("wakeup_word") }.getOrNull()
        val requestId = runCatching { intent.getStringExtra("request_id") }.getOrNull()
        val wakeIntent = Intent(ACTION_VOICE_WAKE).apply {
            setPackage("android")
            addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
            if (wakeupWord != null) putExtra("wakeup_word", wakeupWord)
            if (requestId != null) putExtra("request_id", requestId)
        }
        runCatching {
            context.sendBroadcast(wakeIntent)
        }.onFailure {
            SummonLog.w("voice wake broadcast failed", it)
        }
    }


    private fun resolveServiceStartMethod(cl: ClassLoader, methodName: String): Pair<String, Method>? {
        val candidates = listOf(
            "android.app.ContextImpl" to "ContextImpl",
            "android.content.ContextWrapper" to "ContextWrapper",
        )
        for ((className, shortName) in candidates) {
            val method = runCatching {
                Class.forName(className, false, cl)
                    .getDeclaredMethod(methodName, Intent::class.java)
            }.getOrNull()
            if (method != null) return shortName to method
        }
        return null
    }
}
