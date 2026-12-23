package pl.rycerz.apofis.push

import android.app.Application
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The connector without tink: every step completes with PlainKeyManager and reaches the prefs and the sink. */
@RunWith(RobolectricTestRunner::class)
class ConnectorWithoutTinkTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private var pushes = 0
    private val ctx = LogContext(app, EventLog(), pushSink = PushSink { _, _ -> pushes++; true })

    private fun deliver(action: String, token: String, build: Intent.() -> Unit = {}) = PushReceiver().receive(
        ctx,
        Intent("org.unifiedpush.android.connector.$action").setPackage(app.packageName).putExtra("token", token).apply(build),
        finish = {}, schedule = {},
    )

    @Test
    fun registerDeliverAndUnregisterWithoutTink() {
        resetConnectorStore(app)
        installDistributor(app, NTFY_PACKAGE)
        val prefs = pushPrefs(app)
        prefs.edit().putLong(Keys.GENERATION, 1).commit()
        RealUnifiedPush.save(ctx, NTFY_PACKAGE)
        RealUnifiedPush.register(ctx, "g1") { d, t -> prefs.edit().putString(Keys.REGISTRATION, Registration("g1", d, t, 0).encode()).commit() }
        val token = ctx.sent.single { it.action == "org.unifiedpush.android.distributor.REGISTER" }.getStringExtra("token")!!

        deliver("NEW_ENDPOINT", token) { putExtra("endpoint", VALID) }
        assertEquals(VALID, prefs.getString(Keys.ENDPOINT_NEW, null))
        deliver("MESSAGE", token) { putExtra("bytesMessage", "plain".toByteArray()) }
        assertEquals(1, pushes)

        ctx.sent.clear()
        RealUnifiedPush.unregister(ctx, Registration("g1", NTFY_PACKAGE, token), connector = true)
        assertEquals(token, ctx.sent.first { it.action == "org.unifiedpush.android.distributor.UNREGISTER" }.getStringExtra("token"))
        assertNull(RealUnifiedPush.saved(ctx))
    }
}
