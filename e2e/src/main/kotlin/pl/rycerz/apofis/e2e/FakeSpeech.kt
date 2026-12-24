package pl.rycerz.apofis.e2e

import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionService
import android.speech.SpeechRecognizer

/** The e2e APK's speech service: hears the same words whoever speaks, in part at once and in full when it is stopped. */
class FakeSpeech : RecognitionService() {
    override fun onStartListening(recognizerIntent: Intent, listener: Callback) {
        listener.readyForSpeech(Bundle())
        listener.rmsChanged(8f)
        listener.partialResults(words(PARTLY))
    }

    override fun onStopListening(listener: Callback) {
        listener.segmentResults(words(SAID))
        listener.endOfSegmentedSession()
    }

    override fun onCancel(listener: Callback) = Unit

    private fun words(text: String) = Bundle().apply { putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf(text)) }

    companion object {
        const val PARTLY = "reply with"
        const val SAID = "Reply with exactly: apofis-e2e-9"
    }
}
