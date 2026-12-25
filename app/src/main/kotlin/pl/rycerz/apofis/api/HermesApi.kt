package pl.rycerz.apofis.api

import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import pl.rycerz.apofis.images.ImageFormat
import pl.rycerz.apofis.images.LABELS
import pl.rycerz.apofis.images.PICTURE_SUFFIXES
import pl.rycerz.apofis.images.sniff
import pl.rycerz.apofis.media.APP_PROTOCOL
import pl.rycerz.apofis.media.AddonLimits
import pl.rycerz.apofis.media.AddonStatus
import pl.rycerz.apofis.media.ServerSpeech

/**
 * Client for the Hermes Agent API server. [baseUrl] may carry a path prefix.
 * The constructor throws IllegalArgumentException for a malformed [baseUrl] (the connect screen validates it first).
 * Every call fails with [ApiError] or CancellationException; a malformed id throws IllegalArgumentException before any request.
 */
class HermesApi(baseUrl: String, private val apiKey: String, client: OkHttpClient = defaultClient()) {
    private val base: HttpUrl = baseUrl.toHttpUrl()

    // A redirect would resend private bodies and the Idempotency-Key elsewhere, so never follow one.
    private val client = client.newBuilder().followRedirects(false).followSslRedirects(false).build()

    private val refused = MutableStateFlow(false)

    /** True once an answer said the key is refused; false again after the next one that succeeds. */
    val keyRefused: StateFlow<Boolean> = refused.asStateFlow()

    suspend fun capabilities(): Capabilities = get(url("v1/capabilities"))

    /** Archived rows are never returned by the server (unless also pinned); read those with [getSession]. */
    suspend fun listSessions(limit: Int = 200, offset: Int = 0): SessionPage =
        get(url("api/sessions") { addQueryParameter("limit", "$limit").addQueryParameter("offset", "$offset") })

    /**
     * The [limit] chats of the API with the newest activity, and every pinned one past them. A small answer that is asked for
     * often while a lock is held, so it must come soon.
     */
    suspend fun newestSessions(limit: Int): SessionPage {
        val url = url("api/sessions") { addQueryParameter("limit", "$limit").addQueryParameter("source", "api_server") }
        return exchange(request(url).build(), seconds = 10) { decode(it) }
    }

    suspend fun getSession(id: String): SessionDto = get<SessionEnvelope>(url("api/sessions", id)).session

    /**
     * The created session (its title as the server accepted it), or null when the id already exists. A deleted id gives
     * [ApiError.Conflict] `session_deleted`; a title another chat holds gives [ApiError.Http] 400 `invalid_title`.
     */
    suspend fun createSession(id: String, title: String?, systemPrompt: String? = null): SessionDto? {
        val body = jsonBody {
            put("id", validId(id))
            if (title != null) put("title", title)
            if (systemPrompt != null) put("system_prompt", systemPrompt)
        }
        return try {
            exchange(post(url("api/sessions"), body)) { decode<SessionEnvelope>(it) }.session
        } catch (e: ApiError.Conflict) {
            if (e.code == "session_exists") null else throw e
        }
    }

    /** The changed session. [ApiError.NotFound] only when the server itself says so (`session_not_found`): any other 404 is [ApiError.Http], as in [deleteSession]. */
    suspend fun patchSession(id: String, title: String? = null, pinned: Boolean? = null, archived: Boolean? = null, hidden: Boolean? = null): SessionDto {
        val body = jsonBody {
            if (title != null) put("title", title)
            if (pinned != null) put("pinned", pinned)
            if (archived != null) put("archived", archived)
            if (hidden != null) put("hidden", hidden)
        }
        return exchange(request(url("api/sessions", id)).patch(body.toJsonRequestBody()).build(), checked = false) { response ->
            if (response.code == 404) codeOf(response.body.string()).let { throw if (it == "session_not_found") ApiError.NotFound else ApiError.Http(404, it) }
            if (!response.isSuccessful) throw errorOf(response)
            decode<SessionEnvelope>(response)
        }.session
    }

    /**
     * Returns only when [id] is gone: a 200 with the deleted object for exactly [id], or a 404 `session_not_found`.
     * Any other 2xx (201 and 202 too) is [ApiError.Protocol], any other 404 is [ApiError.Http], the rest maps as for every call.
     */
    suspend fun deleteSession(id: String) = exchange(request(url("api/sessions", id)).delete().build(), checked = false) { response ->
        when {
            response.code == 404 -> codeOf(response.body.string()).let { if (it != "session_not_found") throw ApiError.Http(404, it) }
            !response.isSuccessful -> throw errorOf(response)
            else -> {
                val o = decode<JsonObject>(response)
                fun field(key: String, quoted: Boolean) = (o[key] as? JsonPrimitive)?.takeIf { it.isString == quoted }?.content
                if (response.code != 200 || field("object", true) != "hermes.session.deleted" ||
                    field("id", true) != id || field("deleted", false) != "true"
                ) {
                    throw ApiError.Protocol
                }
            }
        }
    }

    /** The models of the server's configured providers, for the model sheet; never stored. */
    suspend fun modelOptions(): ModelOptions = withContext(Dispatchers.Default) { // a long list is mapped off the main thread
        get<ModelOptionsDto>(url("api/model/options") { addQueryParameter("include_unconfigured", "false") }).options()
    }

    suspend fun messages(sessionId: String, limit: Int = 500, offset: Int = 0): MessagePage = get(
        url("api/sessions", sessionId, "messages") {
            addQueryParameter("limit", "$limit").addQueryParameter("offset", "$offset")
                .addQueryParameter("order", "oldest").addQueryParameter("include_compacted", "true")
        },
    )

    /** The newest [limit] rows of a chat, oldest first, tool output cut short: enough to see how it ends. */
    suspend fun lastMessages(sessionId: String, limit: Int): MessagePage = get(
        url("api/sessions", sessionId, "messages") {
            addQueryParameter("limit", "$limit").addQueryParameter("order", "latest")
                .addQueryParameter("include_compacted", "true").addQueryParameter("tool_preview_chars", "80")
        },
    )

    /** Sends [bodyJson] unchanged, so a retry with the same [idempotencyKey] is byte-identical. */
    suspend fun startRun(bodyJson: String, idempotencyKey: String): RunStart {
        val req = request(url("v1/runs")).header("Idempotency-Key", idempotencyKey).post(bodyJson.toRequestBody(JSON)).build()
        return exchange(req) { decode(it) }
    }

    suspend fun runStatus(runId: String): RunStatus = get(url("v1/runs", runId))

    /** Completes when the server closes the stream, with or without a terminal event. */
    fun runEvents(runId: String, lastSeq: Long?): Flow<RunEvent> = channelFlow {
        val req = request(url("v1/runs", runId, "events")).header("Accept", "text/event-stream")
        // Last-Event-ID n replays seq > n, so the first attach must not send it.
        if (lastSeq != null) req.header("Last-Event-ID", lastSeq.toString())
        exchange(req.build(), stream = true) { response ->
            val type = response.body.contentType()
            if (type?.type != "text" || type.subtype != "event-stream") throw ApiError.Protocol
            SseReader.events(response.body.source()).collect { send(it) }
        }
    }

    suspend fun steer(runId: String, text: String) = control(url("v1/runs", runId, "steer")) { put("text", text) }

    suspend fun stop(runId: String) = control(url("v1/runs", runId, "stop")) { }

    suspend fun approve(runId: String, requestId: String, executionGeneration: Long, choice: ApprovalChoice): ControlResult =
        answer(runId, requestId, url("v1/runs", runId, "approval")) {
            put("request_id", requestId)
            put("execution_generation", executionGeneration)
            put("choice", choice.name.lowercase())
        }

    suspend fun clarify(runId: String, requestId: String, executionGeneration: Long, answer: String): ControlResult =
        answer(runId, requestId, url("v1/runs", runId, "clarify")) {
            put("request_id", requestId)
            put("execution_generation", executionGeneration)
            put("answer", answer)
        }

    suspend fun resolveUnknown(runId: String, admissionId: String, executionGeneration: Long) =
        control(url("v1/runs", runId, "resolve-unknown")) {
            put("admission_id", admissionId)
            put("execution_generation", executionGeneration)
        }

    /** Whether the picture add-on is there, ready and compatible. Never throws but for cancellation. */
    suspend fun mediaPing(): MediaPing = try {
        exchange(request(url("apofis-media/v1/ping")).build(), checked = false) { response ->
            when {
                response.code == 404 || response.code == 405 -> MediaPing(AddonStatus.NEEDED, null, ServerSpeech.ADDON_NEEDED, ServerSpeech.ADDON_NEEDED)
                response.code != 200 -> MediaPing(AddonStatus.ERROR, null)
                else -> pingOf(response.bytesAtMost(BODY_MAX))
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        MediaPing(AddonStatus.ERROR, null)
    }

    /**
     * One picture by its add-on [path], a request field only. A 200 over [limits] is `Http(413, null)`, decided before
     * the type; any other bad 200 is [ApiError.Protocol]; a non-200 is mapped here, never by [errorOf].
     */
    suspend fun mediaFile(path: String, limits: AddonLimits): MediaFile =
        exchange(post(url("apofis-media/v1/file"), jsonBody { put("path", path) }), checked = false) { response ->
            when (response.code) {
                200 -> {
                    if (response.body.contentLength() > limits.maxBytes) throw ApiError.Http(413, null)
                    val bytes = response.bytesAtMost(limits.maxBytes.toLong())
                    if (bytes.size > limits.maxBytes) throw ApiError.Http(413, null)
                    val format = response.body.contentType()?.let { LABELS["${it.type}/${it.subtype}"] }
                    // The four formats differ within 12 bytes; a longer head only makes sniff walk unrelated boxes.
                    if (format == null || sniff(bytes.copyOf(minOf(bytes.size, 12))) != format || format !in limits.types) throw ApiError.Protocol
                    MediaFile(bytes, format)
                }
                401 -> throw ApiError.Unauthorized
                else -> throw ApiError.Http(
                    response.code,
                    response.bytesAtMost(BODY_MAX).takeIf { it.size <= BODY_MAX }?.decodeToString()?.let(::codeOf),
                )
            }
        }

    /**
     * The words of [recording] (Ogg), empty when none were heard. The add-on turns it into text with the server's own
     * settings, one recording at a time, so the answer may take a while. A missing route is [ApiError.NotFound].
     */
    suspend fun transcribe(recording: File): String {
        val request = request(url("apofis-media/v1/transcribe")).post(recording.asRequestBody(OGG)).build()
        return exchange(request, seconds = SPEECH_SECONDS) { decode<Spoken>(it) }.text
    }

    /**
     * The sound of [text], read with the voice set up on the server, into [sound]; no bytes when there was nothing to say.
     * A missing route is [ApiError.NotFound].
     */
    suspend fun speak(text: String, sound: File) {
        val bytes = exchange(post(url("apofis-media/v1/speak"), jsonBody { put("text", text) }), seconds = SPEECH_SECONDS) { it.bytesAtMost(MAX_SOUND) }
        if (bytes.size > MAX_SOUND) throw ApiError.Protocol
        withContext(Dispatchers.IO) { sound.writeBytes(bytes) }
    }

    private suspend fun control(url: HttpUrl, body: JsonObjectBuilder.() -> Unit) {
        exchange(post(url, jsonBody(body))) { }
    }

    /**
     * Only the documented bodies `{run_id, status, prompt_id}` naming this run and this request count; any other 2xx
     * body is [ApiError.Protocol], never an accepted answer. The server does not echo the generation (it refuses a
     * stale one with 409 instead), so it cannot be checked here.
     */
    private suspend fun answer(runId: String, requestId: String, url: HttpUrl, body: JsonObjectBuilder.() -> Unit): ControlResult =
        exchange(post(url, jsonBody(body))) { response ->
            val reply = decode<ControlReply>(response)
            if (reply.runId != runId || reply.promptId != requestId) throw ApiError.Protocol
            when (reply.status) {
                "resolved" -> ControlResult.RESOLVED
                "already_resolved" -> ControlResult.ALREADY_RESOLVED
                else -> throw ApiError.Protocol
            }
        }

    private fun url(vararg segments: String, query: HttpUrl.Builder.() -> Unit = {}): HttpUrl =
        base.newBuilder().apply {
            // The first part is a fixed path; the rest (ids and fixed names) are single encoded segments.
            // addPathSegments replaces a trailing empty segment, so "http://h/" and "http://h" give the same URL.
            addPathSegments(segments.first())
            segments.drop(1).forEach { addPathSegment(validId(it)) }
            query()
        }.build()

    /** At most [limit] + 1 bytes of the body, so "over the limit" is known without reading the rest. */
    private fun Response.bytesAtMost(limit: Long): ByteArray = body.source().run {
        request(limit + 1)
        buffer.readByteArray(minOf(buffer.size, limit + 1))
    }

    /** A 200 ping: the add-on by name, then its protocol, then its offer. Anything unreadable throws. */
    private fun pingOf(body: ByteArray): MediaPing {
        val text = body.decodeToString()
        val head = json.decodeFromString<PingHead>(text)
        if (head.name != "apofis-media") return MediaPing(AddonStatus.ERROR, null)
        if (head.protocol > APP_PROTOCOL) return MediaPing(AddonStatus.APP_OLD, null, ServerSpeech.NOT_WORKING, ServerSpeech.NOT_WORKING)
        val offer = json.decodeFromString<PingOffer>(text)
        fun able(said: Boolean?) = when (said) {
            null -> ServerSpeech.ADDON_OLD
            true -> ServerSpeech.READY
            false -> ServerSpeech.OFF
        }
        return when {
            head.protocol != APP_PROTOCOL.toLong() || !offer.ready -> MediaPing(AddonStatus.NOT_READY, null, ServerSpeech.NOT_WORKING, ServerSpeech.NOT_WORKING)
            offer.maxBytes <= 0 -> MediaPing(AddonStatus.ERROR, null)
            else -> MediaPing(AddonStatus.READY, AddonLimits(minOf(offer.maxBytes, MAX_PICTURE).toInt(), offer.types.mapNotNull(PICTURE_SUFFIXES::get).toSet()), able(offer.speech), able(offer.voice))
        }
    }

    private fun request(url: HttpUrl) = Request.Builder().url(url).header("Authorization", "Bearer $apiKey")

    private fun post(url: HttpUrl, body: JsonObject) = request(url).post(body.toJsonRequestBody()).build()

    private suspend inline fun <reified T> get(url: HttpUrl): T = exchange(request(url).build()) { decode<T>(it) }

    private inline fun <reified T> decode(response: Response): T {
        val text = response.body.string()
        return try {
            json.decodeFromString<T>(text)
        } catch (_: SerializationException) {
            throw ApiError.Protocol
        }
    }

    /**
     * Runs [request] on the IO dispatcher; cancelling the caller cancels the HTTP call at once. Every call but an event
     * [stream] keeps the client's overall deadline, or its own of [seconds]. With [checked] false, [onSuccess] gets every
     * status, not only 2xx.
     */
    private suspend fun <T> exchange(request: Request, stream: Boolean = false, checked: Boolean = true, seconds: Long? = null, onSuccess: suspend (Response) -> T): T = coroutineScope {
        val own = if (seconds == null) client else client.newBuilder().readTimeout(seconds, TimeUnit.SECONDS).callTimeout(seconds, TimeUnit.SECONDS).build()
        val call = own.newCall(request)
        if (stream) call.timeout().clearTimeout() // an event stream lasts as long as its run
        val work = async(Dispatchers.IO) {
            try {
                call.execute().use { response ->
                    if (response.code == 401) refused.value = true else if (response.isSuccessful) refused.value = false
                    if (checked && !response.isSuccessful) throw errorOf(response)
                    onSuccess(response)
                }
            } catch (e: IOException) {
                // A cancelled caller makes call.cancel() below fail the read: that is cancellation. Timeouts are Network.
                ensureActive()
                throw ApiError.Network(e)
            }
        }
        try {
            work.await()
        } finally {
            call.cancel()
        }
    }

    private fun errorOf(response: Response): ApiError {
        // Statuses that need no error code are mapped before the body is read, so a truncated body cannot mask them.
        when {
            response.code in 300..399 -> return ApiError.Http(response.code, null)
            response.code == 401 -> return ApiError.Unauthorized
            response.code == 404 -> return ApiError.NotFound
            response.code == 413 -> return ApiError.Http(413, null) // a size refusal: the status says it all; its body is neither needed nor kept
            response.code == 503 -> return ApiError.Unavailable
        }
        val text = response.body.string() // the code is needed to classify, so an IOException here is Network
        val code = codeOf(text)
        return if (response.code == 409 && code != null) ApiError.Conflict(code) else ApiError.Http(response.code, code)
    }

    // Only a short machine code survives, and never one that echoes the key.
    private fun codeOf(text: String): String? = runCatching { json.decodeFromString<ErrorEnvelope>(text).error.code }.getOrNull()
        ?.takeIf { codeFormat.matches(it) && apiKey !in it }

    companion object {
        /** One id rule for every method: a single path segment that cannot change the target resource. */
        private fun validId(id: String): String = id.also {
            require(it.isNotEmpty() && '/' !in it && '\\' !in it && it != "." && it != "..") { "invalid id" }
        }

        private val JSON = "application/json".toMediaType()
        private val OGG = "audio/ogg".toMediaType()

        /** Three minutes of speech on a slow server, behind another recording; also a piece of a reply read there. */
        private const val SPEECH_SECONDS = 300L
        private val codeFormat = Regex("[a-z0-9_]{1,64}")

        /** Ping bodies and error bodies are read to this many bytes plus one. */
        private const val BODY_MAX = 4096L

        private const val MAX_PICTURE = 10L * 1024 * 1024
        private const val MAX_SOUND = 10L * 1024 * 1024 // a piece of a reply: 100 KB of MP3, a few MB uncompressed
        internal val json = Json {
            ignoreUnknownKeys = true
            explicitNulls = false
        }

        /**
         * The server sends a keepalive every 10 s on event streams, so 60 s of silence means a dead connection. Other
         * calls also get an overall deadline: a response trickling in faster than the read timeout must still end.
         */
        fun defaultClient(): OkHttpClient = OkHttpClient.Builder().readTimeout(60, TimeUnit.SECONDS).callTimeout(120, TimeUnit.SECONDS).build()

        private fun jsonBody(block: JsonObjectBuilder.() -> Unit) = buildJsonObject(block)
        private fun JsonObject.toJsonRequestBody() = toString().toRequestBody(JSON)
    }
}

/** [speech] and [voice]: null when there was no answer that tells it. */
data class MediaPing(val status: AddonStatus, val limits: AddonLimits?, val speech: ServerSpeech? = null, val voice: ServerSpeech? = null)

class MediaFile(val bytes: ByteArray, val format: ImageFormat)
