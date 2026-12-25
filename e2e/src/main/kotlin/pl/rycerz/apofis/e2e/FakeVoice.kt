package pl.rycerz.apofis.e2e

import android.media.AudioFormat
import android.speech.tts.SynthesisCallback
import android.speech.tts.SynthesisRequest
import android.speech.tts.TextToSpeech
import android.speech.tts.TextToSpeechService
import kotlin.math.sin

/** The e2e APK's voice: five seconds of a tone, whatever it is to say. */
class FakeVoice : TextToSpeechService() {
    override fun onIsLanguageAvailable(lang: String?, country: String?, variant: String?) = if (lang == "eng") TextToSpeech.LANG_AVAILABLE else TextToSpeech.LANG_NOT_SUPPORTED
    override fun onLoadLanguage(lang: String?, country: String?, variant: String?) = onIsLanguageAvailable(lang, country, variant)
    override fun onGetLanguage() = arrayOf("eng", "", "")
    override fun onStop() = Unit

    override fun onSynthesizeText(request: SynthesisRequest, callback: SynthesisCallback) {
        callback.start(RATE, AudioFormat.ENCODING_PCM_16BIT, 1)
        val tone = ByteArray(5 * RATE * 2)
        for (i in tone.indices step 2) (9000 * sin(i / 12.0)).toInt().let { tone[i] = it.toByte(); tone[i + 1] = (it shr 8).toByte() }
        for (at in tone.indices step callback.maxBufferSize) callback.audioAvailable(tone, at, minOf(callback.maxBufferSize, tone.size - at))
        callback.done()
    }

    private companion object {
        const val RATE = 16_000
    }
}
