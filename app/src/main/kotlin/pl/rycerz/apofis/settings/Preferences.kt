package pl.rycerz.apofis.settings

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import pl.rycerz.apofis.speech.SpeechWay
import kotlin.math.roundToInt

enum class ThemeMode { SYSTEM, LIGHT, DARK }

const val CHAT_FONT_SCALE_MIN = 0.85f
const val CHAT_FONT_SCALE_MAX = 1.5f

/** [value] clamped to the chat text size range and rounded to the nearest 0.05; not a number is the default 1. */
fun chatFontScaleStep(value: Float): Float =
    if (value.isNaN()) 1f else (value.coerceIn(CHAT_FONT_SCALE_MIN, CHAT_FONT_SCALE_MAX) * 20).roundToInt() / 20f

/** Appearance settings. Use the single instance in AppContainer: the flows do not see writes made by another instance. */
class Preferences(context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    private val mode = MutableStateFlow(
        prefs.getString(THEME_MODE, null)?.let { s -> ThemeMode.entries.firstOrNull { it.name == s } } ?: ThemeMode.SYSTEM,
    )
    private val dynamic = MutableStateFlow(prefs.getBoolean(DYNAMIC_COLOR, true))
    private val black = MutableStateFlow(prefs.getBoolean(PURE_BLACK, false))
    private val vibrate = MutableStateFlow(prefs.getBoolean(HAPTICS, true))
    private val enter = MutableStateFlow(prefs.getBoolean(ENTER_TO_SEND, false))
    private val frosted = MutableStateFlow(prefs.getBoolean(BLUR, false))
    private val speech = MutableStateFlow(way(SPEECH_WAY))
    private val voice = MutableStateFlow(way(VOICE_WAY))
    private val fontScale = MutableStateFlow(chatFontScaleStep(prefs.getFloat(CHAT_FONT_SCALE, 1f)))

    // StateFlows so the first frame already has the stored theme.
    val themeMode: StateFlow<ThemeMode> = mode
    val dynamicColor: StateFlow<Boolean> = dynamic
    val pureBlack: StateFlow<Boolean> = black
    val haptics: StateFlow<Boolean> = vibrate
    val enterToSend: StateFlow<Boolean> = enter // Return sends instead of starting a new line
    val blur: StateFlow<Boolean> = frosted // frosted glass behind the composer and the scroll button
    val chatFontScale: StateFlow<Float> = fontScale // the message list's text size
    val speechWay: StateFlow<SpeechWay?> = speech // who turns speech into text; null until the user chose
    val voiceWay: StateFlow<SpeechWay?> = voice // who reads a reply aloud; null until the user chose

    fun setThemeMode(value: ThemeMode) = write(mode, value) { putString(THEME_MODE, value.name) }
    fun setDynamicColor(value: Boolean) = write(dynamic, value) { putBoolean(DYNAMIC_COLOR, value) }
    fun setPureBlack(value: Boolean) = write(black, value) { putBoolean(PURE_BLACK, value) }
    fun setHaptics(value: Boolean) = write(vibrate, value) { putBoolean(HAPTICS, value) }
    fun setEnterToSend(value: Boolean) = write(enter, value) { putBoolean(ENTER_TO_SEND, value) }
    fun setSpeechWay(value: SpeechWay) = write(speech, value) { putString(SPEECH_WAY, value.name) }
    fun setVoiceWay(value: SpeechWay) = write(voice, value) { putString(VOICE_WAY, value.name) }
    fun setBlur(value: Boolean) = write(frosted, value) { putBoolean(BLUR, value) }
    fun setChatFontScale(value: Float) = chatFontScaleStep(value).let { write(fontScale, it) { putFloat(CHAT_FONT_SCALE, it) } }

    /** The chat open last, restored after the process was killed when it still exists. */
    var lastChat: String?
        get() = prefs.getString(LAST_CHAT, null)
        set(value) = prefs.edit { putString(LAST_CHAT, value) }

    private fun way(key: String) = prefs.getString(key, null)?.let { s -> SpeechWay.entries.firstOrNull { it.name == s } }

    /** Shown at once and stored in the background: the shown value and the memory cache are always the same. */
    private fun <T> write(flow: MutableStateFlow<T>, value: T, put: SharedPreferences.Editor.() -> Unit) {
        flow.value = value
        prefs.edit(action = put)
    }

    private companion object {
        const val THEME_MODE = "theme_mode"
        const val DYNAMIC_COLOR = "dynamic_color"
        const val PURE_BLACK = "pure_black"
        const val HAPTICS = "haptics"
        const val ENTER_TO_SEND = "enter_to_send"
        const val BLUR = "blur"
        const val CHAT_FONT_SCALE = "chat_font_scale"
        const val SPEECH_WAY = "speech_way"
        const val VOICE_WAY = "voice_way"
        const val LAST_CHAT = "last_chat"
    }
}
