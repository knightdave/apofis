package pl.rycerz.apofis.media

import pl.rycerz.apofis.images.ImageFormat

/** The protocol of the picture add-on this app speaks; the release pin check compares it with the plugin's. */
const val APP_PROTOCOL = 1

/** What the app knows about the picture add-on; the ping never answers CHECKING. */
enum class AddonStatus { CHECKING, NEEDED, READY, NOT_READY, APP_OLD, ERROR }

/** Whether the add-on turns speech into text, or reads a text aloud. ADDON_OLD: it cannot yet; OFF: this Hermes is not set up for it. */
enum class ServerSpeech { UNKNOWN, READY, OFF, ADDON_OLD, ADDON_NEEDED, NOT_WORKING }

/** The negotiated offer of a READY add-on: the byte cap (at most 10 MiB) and the picture formats both sides know. */
data class AddonLimits(val maxBytes: Int, val types: Set<ImageFormat>)
