package pl.rycerz.apofis.push

import android.annotation.SuppressLint
import android.content.SharedPreferences
import java.io.IOException

/** The `push` prefs. PushReceiver writes [ENDPOINT_NEW], and turns push off. */
internal object Keys {
    const val INSTALL_ID = "install_id"
    const val GENERATION = "generation" // the connector instance is "g<generation>"
    const val SEQ = "seq"
    const val ENABLED = "enabled"
    const val REVOKE = "revoke" // instances still to unregister, one per line
    const val RECORD = "record"
    const val RECORD_TITLE = "record_title" // read by the end-to-end tests
    const val ENDPOINT = "endpoint" // the record's endpoint
    const val PUBLISHED_AT = "published_at"
    const val VERIFIED_AT = "verified_at" // the server's last answer about the current record was good
    const val FAILED = "server_undone" // the last step was refused and left something undone
    const val PENDING_ID = "pending_id"
    const val PENDING_ENDPOINT = "pending_endpoint"
    const val ENDPOINT_NEW = "endpoint_new" // what the distributor last said for the current instance
}

internal fun instanceOf(prefs: SharedPreferences) = "g" + prefs.getLong(Keys.GENERATION, 0)

// An earlier version stored more than the instance on each line, tab separated.
internal fun revocationsOf(prefs: SharedPreferences) = prefs.getString(Keys.REVOKE, null)?.lines()?.map { it.substringBefore('\t') }.orEmpty()

@SuppressLint("UseKtx") // the KTX edit drops commit()'s result
internal fun SharedPreferences.write(edit: SharedPreferences.Editor.() -> Unit) {
    if (!edit().apply(edit).commit()) throw IOException("push prefs not written")
}

/** Runs [block] while [instance] is the current one, so that no [revoke] falls between the check and what it writes. */
@Synchronized
internal fun whileCurrent(prefs: SharedPreferences, instance: String, block: () -> Boolean): Boolean = instance == instanceOf(prefs) && block()

/**
 * One commit: the current instance is to be unregistered, the next one is a new topic, and the record is left behind.
 * [off] also turns push off.
 */
@Synchronized
internal fun revoke(prefs: SharedPreferences, off: Boolean) = prefs.write {
    putString(Keys.REVOKE, (revocationsOf(prefs) + instanceOf(prefs)).joinToString("\n"))
    putLong(Keys.GENERATION, prefs.getLong(Keys.GENERATION, 0) + 1)
    if (off) putBoolean(Keys.ENABLED, false)
    for (k in listOf(Keys.RECORD, Keys.RECORD_TITLE, Keys.ENDPOINT, Keys.PUBLISHED_AT, Keys.VERIFIED_AT, Keys.FAILED,
        Keys.PENDING_ID, Keys.PENDING_ENDPOINT, Keys.ENDPOINT_NEW)) remove(k)
}
