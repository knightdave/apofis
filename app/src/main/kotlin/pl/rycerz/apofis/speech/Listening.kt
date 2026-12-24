package pl.rycerz.apofis.speech

import android.content.Context
import android.content.Intent
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import java.io.File
import java.io.IOException
import kotlin.math.log10
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import pl.rycerz.apofis.chat.NoteKind
import pl.rycerz.apofis.chat.joinWords

/**
 * Records the microphone into [file] (Opus, mono, about 0.5 MB for three minutes) until [stop], telling its [level] ten
 * times a second. The note to show when there is no recording, else null.
 */
internal suspend fun record(context: Context, file: File, stop: Deferred<Unit>, level: (Float) -> Unit): NoteKind? = withContext(Dispatchers.IO) {
    file.parentFile?.mkdirs()
    val recorder = MediaRecorder(context)
    var started = false
    try {
        recorder.setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
        recorder.setOutputFormat(MediaRecorder.OutputFormat.OGG)
        recorder.setAudioEncoder(MediaRecorder.AudioEncoder.OPUS)
        recorder.setAudioChannels(1)
        recorder.setAudioSamplingRate(16_000)
        recorder.setAudioEncodingBitRate(24_000)
        recorder.setOutputFile(file)
        recorder.prepare()
        recorder.start()
        started = true
        while (withTimeoutOrNull(100) { stop.await() } == null) level(1 + 20 * log10(recorder.maxAmplitude.coerceAtLeast(1) / 32767f) / 50) // -50 dB is silence
        recorder.stop()
        null
    } catch (_: IOException) {
        NoteKind.MIC_BUSY
    } catch (_: RuntimeException) { // start: no microphone to be had; stop: not a sound was written yet
        if (started) NoteKind.SPEECH_NOTHING else NoteKind.MIC_BUSY
    } finally {
        recorder.release()
    }
}

private const val END_WAIT = 30_000L // ms the service may say nothing after it was told to stop: it may still be loading its model
private const val AT_ONCE = 1_000L // ms: a session shorter than this never listened, another client may still have the service
private const val BUSY_WAIT = 300L // ms, then it is asked again
private const val TRIES = 10

private sealed interface Heard {
    data class Level(val db: Float) : Heard
    data class Partly(val text: String) : Heard // the utterance as far as it is worked out
    data class Said(val text: String, val last: Boolean) : Heard // an utterance; [last]: the session ended with it
    data class Ended(val error: Int?) : Heard
    data object Stop : Heard
}

/**
 * Lets the phone's speech service listen until [stop], telling all [words] so far with each change. A service that ends
 * by itself at a pause is started again. The note to show when it failed, else null.
 */
internal suspend fun dictate(context: Context, stop: Deferred<Unit>, level: (Float) -> Unit, words: (String) -> Unit): NoteKind? {
    val events = Channel<Heard>(Channel.UNLIMITED)
    val recognizer = SpeechRecognizer.createSpeechRecognizer(context) // never the on-device one: that passes by the service the user chose
    var said = ""
    var partly = "" // the utterance that is being worked out: once the user has seen it, it counts
    var failed = 0 // sessions in a row that ended at once
    var stopping = false
    var since = SystemClock.elapsedRealtime()
    try {
        recognizer.setRecognitionListener(Listener(events))
        recognizer.startListening(speechIntent())
        while (true) {
            val event = if (stopping) {
                withTimeoutOrNull(END_WAIT) { events.receive() } ?: return NoteKind.SPEECH_FAILED
            } else {
                select { stop.onAwait { Heard.Stop }; events.onReceive { it } }
            }
            var ended = false
            when (event) {
                Heard.Stop -> {
                    stopping = true
                    recognizer.stopListening()
                }
                is Heard.Level -> level((event.db + 2) / 12) // from -2 to 10 by custom
                is Heard.Partly -> {
                    partly = event.text
                    words(joinWords(said, partly))
                }
                is Heard.Said -> {
                    said = joinWords(said, event.text.ifEmpty { partly })
                    partly = ""
                    words(said)
                    ended = event.last
                }
                is Heard.Ended -> {
                    noteOf(event.error)?.let { return it }
                    said = joinWords(said, partly)
                    partly = ""
                    ended = true
                }
            }
            if (!ended) continue
            if (stopping) return null
            failed = if (SystemClock.elapsedRealtime() - since < AT_ONCE) failed + 1 else 0
            if (failed > TRIES) return NoteKind.SPEECH_FAILED
            if (failed > 0) delay(BUSY_WAIT)
            if (stop.isCompleted) return null
            since = SystemClock.elapsedRealtime()
            recognizer.startListening(speechIntent())
        }
    } finally {
        recognizer.destroy() // also cancels
    }
}

/** The note for an error that ends the listening; null for one after which it goes on: silence, or another client's session. */
private fun noteOf(error: Int?): NoteKind? = when (error) {
    null, SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT, SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> null
    SpeechRecognizer.ERROR_AUDIO -> NoteKind.MIC_BUSY
    // It has no model, or may not use the microphone itself.
    SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE, SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> NoteKind.SPEECH_NOT_SET_UP
    else -> NoteKind.SPEECH_FAILED
}

/** Free speech with the words as they come and, where Android has it (13), one session across the pauses. */
private fun speechIntent() = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
    .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
    .apply {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return@apply
        putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS)
        putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, Speech.MAX_SECONDS * 1000)
    }

private class Listener(private val events: Channel<Heard>) : RecognitionListener {
    private fun textOf(results: Bundle?) = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty().trim()
    private fun tell(event: Heard) {
        events.trySend(event)
    }

    override fun onRmsChanged(rmsdB: Float) = tell(Heard.Level(rmsdB))
    override fun onPartialResults(partialResults: Bundle?) = tell(Heard.Partly(textOf(partialResults)))
    override fun onSegmentResults(segmentResults: Bundle) = tell(Heard.Said(textOf(segmentResults), last = false))
    override fun onEndOfSegmentedSession() = tell(Heard.Ended(null))
    override fun onResults(results: Bundle?) = tell(Heard.Said(textOf(results), last = true))
    override fun onError(error: Int) = tell(Heard.Ended(error))
    override fun onReadyForSpeech(params: Bundle?) = Unit
    override fun onBeginningOfSpeech() = Unit
    override fun onBufferReceived(buffer: ByteArray?) = Unit
    override fun onEndOfSpeech() = Unit
    override fun onEvent(eventType: Int, params: Bundle?) = Unit
}
