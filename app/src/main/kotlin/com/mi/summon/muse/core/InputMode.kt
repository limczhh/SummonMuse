package com.mi.summon.muse.core

import android.content.ContentResolver
import android.provider.Settings

/**
 * Muse 唤起后的输入模式（内部三状态，为后续控制留出空间）。
 */
enum class InputMode(val value: String) {
    VOICE("voice"),
    TEXT("text"),
    TEXT_KEYBOARD("text_keyboard");

    companion object {
        const val SETTINGS_KEY = "summonmuse_input_mode"

        fun fromValue(raw: String?): InputMode =
            entries.firstOrNull { it.value == raw } ?: VOICE

        fun write(cr: ContentResolver, mode: InputMode) {
            Settings.Global.putString(cr, SETTINGS_KEY, mode.value)
        }

        fun read(cr: ContentResolver): InputMode =
            fromValue(Settings.Global.getString(cr, SETTINGS_KEY))
    }
}
