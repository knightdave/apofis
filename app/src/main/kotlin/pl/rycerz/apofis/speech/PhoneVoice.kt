package pl.rycerz.apofis.speech

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.textclassifier.TextClassificationManager
import android.view.textclassifier.TextLanguage
import java.io.File
import java.io.IOException
import java.util.Locale
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private const val SPEAK_WAIT = 60_000L // ms for one piece; the voice may still be loading its model
private const val SURE = 0.5f

/** The voice chosen in Android, connected until [close]: it may hold a model of some hundred megabytes. */
internal class PhoneVoice(private val context: Context) {
    private val ready = CompletableDeferred<Boolean>()
    private val engine = TextToSpeech(context) { status -> ready.complete(status == TextToSpeech.SUCCESS) }

    /** The sound of [text] into [sound], in the language it is written in when the voice speaks it. */
    suspend fun speak(text: String, sound: File) = withContext(Dispatchers.IO) {
        val made = withTimeoutOrNull(SPEAK_WAIT) {
            if (!ready.await()) return@withTimeoutOrNull false
            languageOf(text)?.let(::choose) // else the one before
            val end = CompletableDeferred<Boolean>()
            engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) = Unit
                override fun onDone(utteranceId: String?) {
                    end.complete(true)
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    end.complete(false)
                }

                override fun onStop(utteranceId: String?, interrupted: Boolean) {
                    end.complete(false)
                }
            })
            engine.synthesizeToFile(text, Bundle(), sound, "apofis") == TextToSpeech.SUCCESS && end.await()
        }
        if (made != true) throw IOException("the phone's voice made no sound")
    }

    fun close() = engine.shutdown()

    /** The voice the user chose for this language in Android; for another language the one the service has for it. */
    private fun choose(language: Locale) {
        val chosen = engine.defaultVoice
        if (chosen != null && chosen.locale.language == language.language) {
            engine.voice = chosen
        } else if (engine.isLanguageAvailable(language) >= TextToSpeech.LANG_AVAILABLE) {
            engine.language = language
        }
    }

    /** The language of [text], as Android finds it on the phone itself; null when it is not sure. */
    private fun languageOf(text: String): Locale? {
        val classifier = context.getSystemService(TextClassificationManager::class.java)?.textClassifier ?: return null
        val found = classifier.detectLanguage(TextLanguage.Request.Builder(text).build())
        if (found.localeHypothesisCount == 0) return null
        val best = found.getLocale(0)
        return best.toLocale().takeIf { found.getConfidenceScore(best) >= SURE }
    }
}

/** The app behind the voice chosen in Android; empty when Android does not tell it, null when there is none. */
internal fun voiceService(context: Context): String? {
    val voices = context.packageManager.queryIntentServices(Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE), 0).mapNotNull { it.serviceInfo?.packageName }
    if (voices.isEmpty()) return null
    val chosen = Settings.Secure.getString(context.contentResolver, Settings.Secure.TTS_DEFAULT_SYNTH)
    return appName(context, chosen.takeIf { it in voices } ?: voices.singleOrNull())
}
