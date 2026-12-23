package pl.rycerz.apofis.push

import java.io.IOException
import java.net.Proxy
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.CookieJar
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

internal const val TEST_WINDOW_MS = 60_000L
private val BODY = """{"kind":"test"}""".toByteArray()

enum class TestPushResult { SENT, SEND_FAILED, WAKE_ARRIVED, NO_WAKE }

/**
 * The Settings test push, body-blind: the app POSTs `{"kind":"test"}` to its own endpoint, and a wake delivered within
 * [TEST_WINDOW_MS] after a 2xx answer counts as "a push arrived". Accepted limit: a wake delivered before that answer is
 * not counted (the user sends again). Nothing here reads a push or posts a notification. [validate] is the endpoint rule
 * with the build's origins.
 */
class TestPush(client: OkHttpClient, private val scope: CoroutineScope, private val validate: (String) -> String?) {
    private val client = client.newBuilder()
        .followRedirects(false).followSslRedirects(false).proxy(Proxy.NO_PROXY).cookieJar(CookieJar.NO_COOKIES)
        .callTimeout(10, TimeUnit.SECONDS)
        .build()
    private val result = MutableStateFlow<TestPushResult?>(null)
    val lastResult: StateFlow<TestPushResult?> = result.asStateFlow()

    // Guarded by this.
    private var round = 0 // moves on with every send and clear: an older one writes nothing any more
    private var arrival: CompletableDeferred<Unit>? = null
    private var window: Job? = null

    /** True when the endpoint took the test. */
    suspend fun send(endpoint: String): Boolean {
        val mine = synchronized(this) { clear(); round }
        val url = validate(endpoint)
        val ok = url != null && try {
            val request = Request.Builder().url(url).header("X-UnifiedPush", "1").post(BODY.toRequestBody("application/json".toMediaType())).build()
            withContext(Dispatchers.IO) { client.newCall(request).execute().use { it.isSuccessful } }
        } catch (_: IOException) {
            false
        }
        synchronized(this) {
            if (mine != round) return ok
            result.value = if (ok) TestPushResult.SENT else TestPushResult.SEND_FAILED
            if (ok) {
                val wake = CompletableDeferred<Unit>().also { arrival = it }
                window = scope.launch {
                    val came = withTimeoutOrNull(TEST_WINDOW_MS) { wake.await() } != null
                    synchronized(this@TestPush) { if (mine == round) result.value = if (came) TestPushResult.WAKE_ARRIVED else TestPushResult.NO_WAKE }
                }
            }
        }
        return ok
    }

    /** Called by PushReceiver for every delivered message of the current registration. */
    @Synchronized
    fun onWake() {
        arrival?.complete(Unit)
    }

    /** The registration it was sent for is gone. */
    @Synchronized
    fun clear() {
        round++
        arrival = null
        window?.cancel()
        result.value = null
    }
}
