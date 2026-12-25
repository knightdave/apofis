package pl.rycerz.apofis.speech

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import androidx.core.content.ContextCompat
import java.io.File
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.produce
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import pl.rycerz.apofis.media.ServerSpeech
import pl.rycerz.apofis.settings.Preferences

/** The reply [reply] (its key) of the chat [chat], read aloud by [way]; [problem]: why it was not, only when [ReadingPhase.FAILED]. */
data class Reading(val chat: String, val reply: String, val way: SpeechWay, val phase: ReadingPhase = ReadingPhase.PREPARING, val problem: SpeechProblem? = null) {
    val active: Boolean get() = phase != ReadingPhase.FAILED
}

/** PREPARING: not a word is heard yet. */
enum class ReadingPhase { PREPARING, SOUNDING, FAILED }

/**
 * Reads replies aloud, one at a time and in pieces ([speakable]): the next two are made while one is heard, so the first
 * words do not wait for the rest and a slow answer leaves no gap. The phone's voice and the server ([speak]) both make sound
 * files, and Apofis plays them itself ([play]): so it ends the same way for both, and it does not matter whether Android 17
 * lets the voice's own app, which is not on the screen, be heard. One per app, like [Speech], and only on the main thread.
 */
class ReadAloud(
    private val context: Context,
    private val preferences: Preferences,
    private val scope: CoroutineScope,
    private val speak: suspend (text: String, sound: File) -> Unit,
    private val play: suspend (File) -> Unit = ::playFile,
) {
    private val reading = MutableStateFlow<Reading?>(null)
    private val service = MutableStateFlow<String?>(null)
    private val folder = File(context.cacheDir, "voice")
    private var job: Job? = null
    private var count = 0

    /** What is read now, or what could not be; else null. */
    val now: StateFlow<Reading?> = reading

    fun ways(server: Flow<ServerSpeech>): Flow<SpeechWays> = combine(service, server, preferences.voiceWay, ::SpeechWays)

    /** What [ways] would tell first, for a first frame that is right. */
    fun waysNow(server: ServerSpeech) = SpeechWays(service.value, server, preferences.voiceWay.value)

    fun choose(way: SpeechWay) = preferences.setVoiceWay(way)

    /** Looks for the phone's voice again: it may have been installed, removed or changed. */
    suspend fun look() = withContext(Dispatchers.IO) { service.value = voiceService(context) }

    /** Sounds a killed process left. */
    fun clearFiles() {
        folder.listFiles()?.forEach { it.delete() }
    }

    fun start(chat: String, reply: String, text: String, way: SpeechWay) {
        stop()
        val mine = Reading(chat, reply, way)
        reading.value = mine
        val name = "${count++}-"
        job = scope.launch {
            val problem = try {
                read(text, way, name) { reading.value = mine.copy(phase = ReadingPhase.SOUNDING) }
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                problemOf(e)
            } finally {
                folder.listFiles { file -> file.name.startsWith(name) }?.forEach { it.delete() }
            }
            ensureActive() // else it was stopped meanwhile, and another may be read
            reading.value = problem?.let { mine.copy(phase = ReadingPhase.FAILED, problem = it) }
        }
    }

    /** Silent at once. */
    fun stop() {
        job?.cancel()
        job = null
        reading.value = null
    }

    /** That chat left the screen: nothing is read unseen. */
    fun left(chat: String) {
        if (reading.value?.chat == chat) stop()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun read(text: String, way: SpeechWay, name: String, sounding: () -> Unit) = coroutineScope {
        val pieces = withContext(Dispatchers.Default) { speakable(text) }
        val voice = if (way == SpeechWay.PHONE) PhoneVoice(context) else null
        try {
            folder.mkdirs()
            val sounds = produce(capacity = 1) {
                pieces.forEachIndexed { i, piece ->
                    val sound = File(folder, "$name$i")
                    val made = try {
                        if (voice != null) voice.speak(piece, sound) else speak(piece, sound)
                        Result.success(sound)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Result.failure(e) // told in its turn: what was made before is heard to its end
                    }
                    send(made)
                    if (made.isFailure) return@produce
                }
            }
            undisturbed {
                var heard = false
                for (made in sounds) {
                    val sound = made.getOrThrow()
                    if (sound.length() <= EMPTY_WAV) continue // nothing in it to say
                    heard = true
                    sounding()
                    play(sound)
                    sound.delete()
                }
                if (!heard) throw IOException("not a word was made") // the voice has no data for the language, or there are only names of files
            }
        } finally {
            voice?.close()
        }
    }

    /** Other sound pauses during [block]. A call, another app that starts to play or a headset that is pulled out ends the reading. */
    private suspend fun undisturbed(block: suspend () -> Unit) {
        val audio = context.getSystemService(AudioManager::class.java)
        val mine = currentCoroutineContext().job // the next reading takes the sound from this one: that must not end the next
        val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT).setAudioAttributes(VOICE).setOnAudioFocusChangeListener { change ->
            if (mine.isActive && (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)) stop()
        }.build()
        val unplugged = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = stop()
        }
        ContextCompat.registerReceiver(context, unplugged, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), ContextCompat.RECEIVER_NOT_EXPORTED)
        try {
            if (audio.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) throw NoSound()
            block()
        } finally {
            audio.abandonAudioFocusRequest(focus)
            context.unregisterReceiver(unplugged)
        }
    }
}

private const val EMPTY_WAV = 44L // bytes: only a header

internal class NoSound : IOException("Android lets the app play nothing now")

private val VOICE = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()

/** Plays [sound] to its end; cancelled, it is silent at once. */
private suspend fun playFile(sound: File) {
    val player = MediaPlayer()
    try {
        player.setAudioAttributes(VOICE)
        player.setDataSource(sound.path)
        withContext(Dispatchers.IO) { player.prepare() }
        suspendCancellableCoroutine { heard ->
            player.setOnCompletionListener { if (heard.isActive) heard.resume(Unit) }
            player.setOnErrorListener { _, _, _ ->
                if (heard.isActive) heard.resumeWithException(IOException("the sound cannot be played"))
                true
            }
            heard.invokeOnCancellation { player.release() }
            player.start()
        }
    } finally {
        player.release()
    }
}
