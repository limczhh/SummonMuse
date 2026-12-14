package com.mi.summon.muse.core

import android.util.Log
import io.github.libxposed.api.XposedModule

/** 只记录失败，正常路径不打日志。 */
object SummonLog {
    @Volatile var module: XposedModule? = null

    fun w(message: String, tr: Throwable? = null) {
        Log.w("SummonMuse", message, tr)
        if (tr != null) module?.log(Log.WARN, "SummonMuse", message, tr)
        else module?.log(Log.WARN, "SummonMuse", message)
    }
}
