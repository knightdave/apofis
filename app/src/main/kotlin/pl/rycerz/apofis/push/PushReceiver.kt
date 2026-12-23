package pl.rycerz.apofis.push

import android.content.Context
import android.content.Intent
import android.util.Log
import java.util.concurrent.Executors
import org.unifiedpush.android.connector.FailedReason
import org.unifiedpush.android.connector.MessagingReceiver
import org.unifiedpush.android.connector.data.PushEndpoint
import org.unifiedpush.android.connector.data.PushMessage
import org.unifiedpush.android.connector.keys.KeyManager

private const val EXTRA_NEW_DISTRIBUTOR = "newDistributor"

/** Implemented by the Application class. */
interface PushProvider {
    val testPush: TestPush? get() = null
    val pushRegistrar: PushRegistrar? get() = null
}

// One thread for every event, so they are handled in delivery order.
private val events = Executors.newSingleThreadExecutor()

/**
 * The only UnifiedPush receiver (the library's own is removed in the manifest). The connector drops an event whose token
 * it does not know, and sends its ACK after the callback returns: whatever must survive is stored before that, and a
 * callback that throws is not ACKed. A callback acts only for the current instance. A message is only a wake: its bytes
 * are never read.
 */
class PushReceiver : MessagingReceiver() {
    override fun getKeyManager(context: Context): KeyManager = PlainKeyManager

    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        events.execute {
            try {
                receive(context, intent)
            } finally {
                pending?.finish()
            }
        }
    }

    internal fun receive(context: Context, intent: Intent) {
        try {
            // Distributor migrations are never followed: UNREGISTERED stays an unregistration, TEMP_UNAVAILABLE does nothing.
            super.onReceive(context, Intent(intent).apply { removeExtra(EXTRA_NEW_DISTRIBUTOR) })
        } catch (e: Exception) {
            // A broadcast can carry anything; only the class name is logged.
            Log.w("Apofis", "PushReceiver: event not handled: ${e.javaClass.name}")
        }
    }

    override fun onNewEndpoint(context: Context, endpoint: PushEndpoint, instance: String) {
        val prefs = pushPrefs(context)
        // Every register is answered with the endpoint again: an unchanged one schedules nothing, or the job would loop.
        val new = whileCurrent(prefs, instance) {
            (prefs.getString(Keys.ENDPOINT_NEW, null) != endpoint.url).also { if (it) prefs.write { putString(Keys.ENDPOINT_NEW, endpoint.url) } }
        }
        if (new) PublishWorker.recover(context, prefs)
    }

    override fun onUnregistered(context: Context, instance: String) = off(context, instance)

    override fun onRegistrationFailed(context: Context, reason: FailedReason, instance: String) = off(context, instance)

    private fun off(context: Context, instance: String) {
        val prefs = pushPrefs(context)
        val revoked = whileCurrent(prefs, instance) { prefs.getBoolean(Keys.ENABLED, false).also { if (it) revoke(prefs, off = true) } }
        if (revoked) PublishWorker.recover(context, prefs)
    }

    override fun onMessage(context: Context, message: PushMessage, instance: String) {
        if (instance != instanceOf(pushPrefs(context))) return
        (context.applicationContext as? PushProvider)?.testPush?.onWake()
        Wake.push(context) // stored before the ACK
    }
}
