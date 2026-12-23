package pl.rycerz.apofis.push

import android.app.Application
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.unifiedpush.android.connector.UnifiedPush

/** The connector without tink: every step completes with PlainKeyManager and reaches the prefs and the wake. */
@RunWith(RobolectricTestRunner::class)
class ConnectorWithoutTinkTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val ctx = LogContext(app)

    private fun deliver(action: String, token: String, build: Intent.() -> Unit = {}) = PushReceiver().receive(
        ctx,
        Intent("org.unifiedpush.android.connector.$action").setPackage(app.packageName).putExtra("token", token).apply(build),
    )

    @Test
    fun registerDeliverAndUnregisterWithoutTink() {
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        resetConnectorStore(app)
        installDistributor(app, NTFY_PACKAGE)
        val prefs = pushPrefs(app)
        prefs.edit().putLong(Keys.GENERATION, 1).commit()
        RealUnifiedPush.register(ctx, NTFY_PACKAGE, "g1")
        val token = ctx.sent.single { it.action == "org.unifiedpush.android.distributor.REGISTER" }.getStringExtra("token")!!

        deliver("NEW_ENDPOINT", token) { putExtra("endpoint", VALID) }
        assertEquals(VALID, prefs.getString(Keys.ENDPOINT_NEW, null))
        deliver("MESSAGE", token) { putExtra("bytesMessage", "plain".toByteArray()) }
        assertEquals(1, WorkManager.getInstance(app).getWorkInfosForUniqueWork(WAKE_WORK).get().size)

        // Every sync registers again: the token, and so the topic, must stay.
        ctx.sent.clear()
        RealUnifiedPush.register(ctx, NTFY_PACKAGE, "g1")
        assertEquals(token, ctx.sent.single { it.action == "org.unifiedpush.android.distributor.REGISTER" }.getStringExtra("token"))

        ctx.sent.clear()
        RealUnifiedPush.unregister(ctx, "g1")
        assertEquals(token, ctx.sent.first { it.action == "org.unifiedpush.android.distributor.UNREGISTER" }.getStringExtra("token"))
        assertNull(UnifiedPush.getSavedDistributor(ctx))
    }
}
