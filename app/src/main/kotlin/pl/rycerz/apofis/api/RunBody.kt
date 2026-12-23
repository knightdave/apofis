package pl.rycerz.apofis.api

import java.util.Base64
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** A chat's requested model, provider, reasoning level and fast mode; each is sent only when set. */
data class ChatModel(val model: String? = null, val provider: String? = null, val reasoning: String? = null, val fast: Boolean? = null)

/** A stored body names each image `apofis-image:<sha256>`; [expandImageRefs] turns it into a data URL at each attempt. */
const val IMAGE_REF = "apofis-image:"
const val MAX_BODY_BYTES = 9_000_000 // the server allows 10,000,000
const val MAX_IMAGES = 10 // the server commits at most 10 images per message

private const val DATA_URL = "data:image/jpeg;base64,"

const val RUN_INSTRUCTIONS: String = "The client for this run is Apofis. This paragraph replaces any earlier instruction about how this client renders replies. Its display supports Markdown. Use headings, bold, italic, labeled links, lists, tables and fenced code blocks where they help the reader. Plain prose is fine for a simple answer."
const val RUN_INSTRUCTIONS_READY: String = RUN_INSTRUCTIONS + " It also replaces any earlier instruction about MEDIA: tags. To show a picture, use the actual file returned by the image tool. For a new picture you create yourself, save it under cache/generated/images/ in this profile's Hermes home directory (the directory named by \$HERMES_HOME when that is set, usually .hermes in the home directory), and create that folder if it is missing. Use PNG, JPEG, GIF or WebP. On a separate line write MEDIA: immediately followed by the actual absolute file path. Keep that line plain: do not quote it, use a placeholder, put it in a code block, or wrap it in bold or italics."

/**
 * The exact JSON sent to `POST /v1/runs`; callers store it so a retry sends the same bytes. Without images `input` is
 * the text; with images it is one user message: a text part (empty without a caption), then one `image_url` part per
 * digest in order. Choice keys follow `input`, each only when set. Non-null [instructions] come last.
 */
fun buildRunBody(
    sessionId: String,
    text: String,
    images: List<String> = emptyList(),
    choice: ChatModel = ChatModel(),
    instructions: String? = null,
): String = buildJsonObject {
    put("session_id", sessionId)
    if (images.isEmpty()) {
        put("input", text)
    } else {
        putJsonArray("input") {
            addJsonObject {
                put("role", "user")
                putJsonArray("content") {
                    addJsonObject {
                        put("type", "text")
                        put("text", text)
                    }
                    for (d in images) {
                        addJsonObject {
                            put("type", "image_url")
                            putJsonObject("image_url") { put("url", IMAGE_REF + d) }
                        }
                    }
                }
            }
        }
    }
    choice.model?.let { put("model", it) }
    choice.provider?.let { put("provider", it) }
    if (choice.reasoning != null || choice.fast != null) {
        putJsonObject("model_options") {
            choice.reasoning?.let { put("reasoning_effort", it) }
            choice.fast?.let { put("fast", it) }
        }
    }
    instructions?.let { put("instructions", it) }
}.toString()

private const val REF_LENGTH = IMAGE_REF.length + 64 // the scheme and a SHA-256 digest, all ASCII

/** A reference as the builder writes it. A quote inside a text is escaped in JSON, so no text matches. */
private val IMAGE_URL = Regex("\"url\":\"$IMAGE_REF([0-9a-f]{64})\"")

/**
 * The exact UTF-8 size of [body] once [expandImageRefs] replaced each reference by a data URL of the given byte count, in
 * order: the data URL and the reference it replaces are ASCII and need no JSON escape.
 */
fun expandedSize(body: String, imageBytes: List<Long>): Long =
    body.encodeToByteArray().size + imageBytes.sumOf { DATA_URL.length + 4 * ((it + 2) / 3) - REF_LENGTH }

/** [body] with each picture reference replaced by the data URL of its file; null when one of the files is gone. */
fun expandImageRefs(body: String, bytes: (sha256: String) -> ByteArray?): String? {
    val urls = IMAGE_URL.findAll(body).map { it.groupValues[1] }.toSet().associateWith {
        "\"url\":\"$DATA_URL${Base64.getEncoder().encodeToString(bytes(it) ?: return null)}\""
    }
    return IMAGE_URL.replace(body) { urls.getValue(it.groupValues[1]) }
}
