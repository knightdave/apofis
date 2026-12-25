package pl.rycerz.apofis.speech

import android.content.ComponentName
import android.content.Context
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.provider.Settings
import android.speech.SpeechRecognizer
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pl.rycerz.apofis.api.ApiError
import pl.rycerz.apofis.chat.Composer
import pl.rycerz.apofis.chat.NoteKind
import pl.rycerz.apofis.media.ServerSpeech
import pl.rycerz.apofis.settings.Preferences

/** Who turns speech into text, or reads a reply aloud: the user's Hermes server, or the service chosen in Android. */
enum class SpeechWay { HERMES, PHONE }

/**
 * Speech on its way into the draft of the chat that holds it; [id] names it. [heard]: the words so far, from a [way]
 * that tells them meanwhile. [problem]: why there is no text yet, only when [SpeechPhase.FAILED].
 */
data class SpeechState(
    val id: Long,
    val way: SpeechWay,
    val phase: SpeechPhase = SpeechPhase.LISTENING,
    val seconds: Int = 0,
    val heard: String = "",
    val problem: SpeechProblem? = null,
)

/** STOPPED: the time was up, or the chat or the app was left; it waits for the user. WORKING: it is turned into text. */
enum class SpeechPhase { LISTENING, STOPPED, WORKING, FAILED }

/**
 * NOT_OFFERED: the server cannot do it (now). NOT_READ: it tried, and could not turn the recording into text or read the
 * text aloud. NO_SOUND: Android lets the app play nothing now, during a call.
 */
enum class SpeechProblem { NO_CONNECTION, KEY_REJECTED, NOT_OFFERED, NOT_READ, NO_SOUND }

/**
 * The ways there are now, of turning speech into text or of reading aloud: [phone] is the name of the phone's service
 * (empty when Android does not tell it, null when there is none), [server] what the add-on said, [chosen] the setting.
 */
data class SpeechWays(val phone: String? = null, val server: ServerSpeech = ServerSpeech.UNKNOWN, val chosen: SpeechWay? = null) {
    /** A server that has not answered yet counts only for the user who chose it: a recording can wait for the connection. */
    fun has(way: SpeechWay): Boolean = when (way) {
        SpeechWay.PHONE -> phone != null
        SpeechWay.HERMES -> server == ServerSpeech.READY || server == ServerSpeech.UNKNOWN && chosen == SpeechWay.HERMES
    }

    val any: Boolean get() = SpeechWay.entries.any(::has)

    /** The one taken next; null when the user has to choose. A chosen one that is gone is never replaced. */
    val next: SpeechWay? get() = if (chosen != null) chosen.takeIf(::has) else SpeechWay.entries.singleOrNull(::has)
}

/**
 * The microphone: what the user speaks goes into the draft of the chat it was started in ([Composer.startSpeech]), also
 * when that chat was left meanwhile. One listens at a time; what waits for the user or for its text may be several. One
 * per app, like the composer, and only on the main thread. [transcribe] asks the server, [send] sends the draft of a
 * chat that is not on the screen.
 */
class Speech(
    private val context: Context,
    private val composer: Composer,
    private val preferences: Preferences,
    private val scope: CoroutineScope,
    private val transcribe: suspend (File) -> String,
    private val send: (sessionKey: String, run: String?) -> Unit,
) {
    private class Take(val id: Long, val way: SpeechWay) {
        /** Completed: it listens no longer. */
        val stop = CompletableDeferred<Unit>()
        var wish = CompletableDeferred<Wish>()
        var last: Wish? = null // for another try
    }

    /**
     * What the user wants done with the words: into the draft and, with [send], out (to the running reply [run], if any).
     * [photos]: the draft's that were still being prepared then.
     */
    private data class Wish(val send: Boolean, val run: String?, val photos: Set<Long>)

    private val takes = HashMap<Long, Take>()
    private val senders = HashMap<String, (String?) -> Unit>() // the chats on the screen
    private val folder = File(context.cacheDir, "speech")
    private val levels = MutableStateFlow(emptyList<Float>())
    private val service = MutableStateFlow<String?>(null)

    /** The newest [WAVE] levels of the voice that is heard now, 0 to 1. */
    val wave: StateFlow<List<Float>> = levels

    fun ways(server: Flow<ServerSpeech>): Flow<SpeechWays> = combine(service, server, preferences.speechWay, ::SpeechWays)

    /** What [ways] would tell first, for a first frame that is right. */
    fun waysNow(server: ServerSpeech) = SpeechWays(service.value, server, preferences.speechWay.value)

    fun choose(way: SpeechWay) = preferences.setSpeechWay(way)

    /** Looks for the phone's speech service again: it may have been installed, removed or changed. */
    suspend fun look() = withContext(Dispatchers.IO) { service.value = speechService(context) }

    /** Recordings a killed process left. */
    fun clearFiles() {
        folder.listFiles()?.forEach { it.delete() }
    }

    /** The chat came on the screen: what is spoken for it and to be sent goes through [send]. */
    fun shown(sessionKey: String, send: (run: String?) -> Unit) {
        senders[sessionKey] = send
    }

    /** That chat left the screen: nothing listens unseen. */
    fun left(sessionKey: String, send: (run: String?) -> Unit) {
        senders.remove(sessionKey, send)
        stopListening()
    }

    /** Listening ends and waits for the user (nothing is lost): the app or the chat was left. */
    fun stopListening() = takes.values.toList().forEach { it.stop.complete(Unit) } // a copy: a take may end at once

    fun start(sessionKey: String, way: SpeechWay) {
        stopListening() // one microphone
        val id = composer.startSpeech(sessionKey, way) ?: return
        val take = Take(id, way).also { takes[id] = it }
        val file = File(folder, "$id.ogg")
        levels.value = emptyList()
        scope.launch {
            try {
                coroutineScope {
                    val work = launch {
                        try {
                            follow(take, file)
                        } finally {
                            composer.endSpeech(id)
                        }
                    }
                    composer.hasSpeech(id).first { !it } // its text is in the draft, it was thrown away, or its chat is gone
                    work.cancel()
                }
            } finally {
                takes -= id
                file.delete()
            }
        }
    }

    /** The words are to go into the draft and, with [send], out; [run]: the reply that was running then. */
    fun done(sessionKey: String, send: Boolean, run: String?) {
        val take = takeOf(sessionKey) ?: return
        if (!take.wish.complete(Wish(send, run, unready(sessionKey)))) return
        composer.setSpeech(take.id) { it.copy(phase = SpeechPhase.WORKING) }
        take.stop.complete(Unit)
    }

    /** The same again after a failure. */
    fun retry(sessionKey: String) {
        val take = takeOf(sessionKey) ?: return
        take.last?.let { take.wish.complete(it.copy(photos = unready(sessionKey))) }
    }

    private fun unready(sessionKey: String) = composer.current(sessionKey).images.filter { it.processing }.mapTo(HashSet()) { it.id }

    /** Throws the recording away, or stops turning it into text. */
    fun drop(sessionKey: String) {
        takeOf(sessionKey)?.let { composer.endSpeech(it.id) }
    }

    private fun takeOf(sessionKey: String): Take? = composer.current(sessionKey).speech?.let { takes[it.id] }

    /** One recording from its first sound to its text in the draft. */
    private suspend fun follow(take: Take, file: File) {
        var words = ""
        val failed = listen(take, file) { heard ->
            words = heard
            composer.setSpeech(take.id) { it.copy(heard = heard) }
        }
        val note = failed ?: NoteKind.SPEECH_NOTHING.takeIf { take.way == SpeechWay.PHONE && words.isBlank() } // there is nothing to wait with
        if (note != null) {
            composer.endSpeech(take.id, words, note) // what was heard before the failure stays
            return
        }
        if (!take.wish.isCompleted) composer.setSpeech(take.id) { it.copy(phase = SpeechPhase.STOPPED) }
        while (true) {
            val wish = take.wish.await()
            composer.setSpeech(take.id) { it.copy(phase = SpeechPhase.WORKING, problem = null) }
            val text = try {
                if (take.way == SpeechWay.PHONE) words else transcribe(file)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) { // the recording is kept for another try
                take.last = wish
                take.wish = CompletableDeferred()
                composer.setSpeech(take.id) { it.copy(phase = SpeechPhase.FAILED, problem = problemOf(e)) }
                continue
            }
            val said = text.trim()
            val out = wish.send && said.isNotEmpty() && composer.awaitPhotos(take.id, wish.photos)
            val key = composer.endSpeech(take.id, said, NoteKind.SPEECH_NOTHING.takeIf { said.isEmpty() })
            if (key != null && out) senders[key]?.invoke(wish.run) ?: send(key, wish.run)
            return
        }
    }

    /** Listens until [Take.stop]; the note to show when it could not. */
    private suspend fun listen(take: Take, file: File, words: (String) -> Unit): NoteKind? = coroutineScope {
        val clock = launch {
            for (second in 1..MAX_SECONDS) {
                delay(1000)
                if (take.stop.isCompleted) return@launch
                composer.setSpeech(take.id) { it.copy(seconds = second) }
            }
            take.stop.complete(Unit)
        }
        // Music pauses meanwhile. A call ends the app's own recording; the phone's service may take the focus for itself.
        val audio = context.getSystemService(AudioManager::class.java)
        val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE).setOnAudioFocusChangeListener { change ->
            val lost = change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
            if (lost && take.way == SpeechWay.HERMES) take.stop.complete(Unit)
        }.build()
        audio.requestAudioFocus(focus)
        try {
            val level = { value: Float -> levels.update { (it + value.coerceIn(0f, 1f)).takeLast(WAVE) } }
            if (take.way == SpeechWay.PHONE) dictate(context, take.stop, level, words) else record(context, file, take.stop, level)
        } finally {
            audio.abandonAudioFocusRequest(focus)
            clock.cancel()
        }
    }

    internal companion object {
        const val MAX_SECONDS = 180
        const val WAVE = 80
    }
}

internal fun problemOf(e: Exception): SpeechProblem = when {
    e is ApiError.Network -> SpeechProblem.NO_CONNECTION
    e is ApiError.Unauthorized -> SpeechProblem.KEY_REJECTED
    e is ApiError.NotFound || e is ApiError.Unavailable || e is ApiError.Http && e.code == "speech_off" -> SpeechProblem.NOT_OFFERED
    e is NoSound -> SpeechProblem.NO_SOUND
    else -> SpeechProblem.NOT_READ
}

/** The app behind the speech service chosen in Android (Settings.Secure.VOICE_RECOGNITION_SERVICE, a hidden name). */
private fun speechService(context: Context): String? {
    if (!SpeechRecognizer.isRecognitionAvailable(context)) return null
    val chosen = Settings.Secure.getString(context.contentResolver, "voice_recognition_service")
    return appName(context, chosen?.let(ComponentName::unflattenFromString)?.packageName)
}

/** The name of the app [chosen] for something in Android; empty when Android does not tell it. */
internal fun appName(context: Context, chosen: String?): String = runCatching {
    val packages = context.packageManager
    packages.getApplicationLabel(packages.getApplicationInfo(checkNotNull(chosen), 0)).toString()
}.getOrDefault("")
