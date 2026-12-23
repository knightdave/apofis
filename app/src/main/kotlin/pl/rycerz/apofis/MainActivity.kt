package pl.rycerz.apofis

import android.content.ComponentName
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import pl.rycerz.apofis.share.ShareIntent
import pl.rycerz.apofis.share.validateShare
import pl.rycerz.apofis.ui.AppNav
import pl.rycerz.apofis.ui.image.LocalImageStore
import pl.rycerz.apofis.ui.image.LocalThumbCache
import pl.rycerz.apofis.ui.theme.ApofisTheme
import pl.rycerz.apofis.ui.theme.isDarkTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val container = (application as ApofisApp).container
        handle(intent, fresh = savedInstanceState == null) // a recreated activity must not reopen a tapped chat
        // The activity's own lifecycle: Apofis has one activity (two for a moment, see AppContainer), and no foreground
        // service keeps streams alive.
        lifecycle.addObserver(
            LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_START -> container.onStart()
                    Lifecycle.Event.ON_STOP -> container.onStop()
                    else -> Unit
                }
            },
        )
        // Each Activity adds its own callback (removed with it) and enables it from the container's state, so Back
        // cancels a connect check before any frame and after rotation. Enabled at once from the current value.
        val connectBack = container.connectBack
        val back = object : OnBackPressedCallback(connectBack.busy.value) {
            override fun handleOnBackPressed() {
                if (connectBack.cancel()) moveTaskToBack(true) // while saving: consumed, nothing happens
            }
        }
        onBackPressedDispatcher.addCallback(this, back)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) { connectBack.busy.collect { back.isEnabled = it } }
        }
        lifecycleScope.launch { repeatOnLifecycle(Lifecycle.State.STARTED) { container.keepLooking() } }
        setContent {
            val prefs = container.preferences
            val mode by prefs.themeMode.collectAsState()
            val dynamicColor by prefs.dynamicColor.collectAsState()
            val pureBlack by prefs.pureBlack.collectAsState()
            val blur by prefs.blur.collectAsState()
            val connection by container.connection.collectAsState()
            val dark = isDarkTheme(mode)
            // System bar icons follow the app theme, which may differ from the system one.
            DisposableEffect(dark) {
                val style = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT) { dark }
                enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
                onDispose {}
            }
            // Frosted glass is the user's switch (off by default): its cost is judged on a phone, not measured here.
            ApofisTheme(mode, dynamicColor, pureBlack, hapticsEnabled = { prefs.haptics.value }, blur = blur) {
                // Test tags become resource ids, so the end-to-end tests find chat items by their opaque keys.
                // The image store is the container's; the thumbnails belong to the current connection.
                CompositionLocalProvider(LocalImageStore provides container.imageStore, LocalThumbCache provides connection?.thumbs) {
                    Box(Modifier.semantics { testTagsAsResourceId = true }) { AppNav(container) }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent, fresh = true)
    }

    /**
     * The only reader of launch and new intents: a share and a notification tap go to the container, anything else
     * changes nothing.
     */
    private fun handle(intent: Intent, fresh: Boolean) {
        val container = (application as ApofisApp).container
        val share = shareGate(intent, fresh)
        when {
            share != null -> container.offerShare(share) // read now, while the grant lasts; shown in a sheet until accepted
            // Only a chat of the current connection. In the container's scope, so it outlives this activity; on the main
            // thread, so taps are looked up in order.
            gate(intent, fresh, packageName) -> container.scope.launch(Dispatchers.Main.immediate) { container.openChat(intent) }
            else -> return
        }
        setIntent(Intent(this, MainActivity::class.java)) // handed over once: a later reader sees a plain start
    }
}

/** The non-exported alias of [MainActivity] that notification taps go through: no other app can start it. */
internal const val OPEN_CHAT = "pl.rycerz.apofis.OpenChat"

/**
 * The intent gate: true only for a notification tap, a VIEW whose component is the alias, delivered fresh (not to a
 * recreated activity) and not replayed from Recents. Everything else, an explicit VIEW at MainActivity and any extras
 * included, is ignored; a launcher start restores the stored chat by itself.
 */
internal fun gate(intent: Intent, fresh: Boolean, packageName: String): Boolean =
    fresh && intent.action == Intent.ACTION_VIEW && intent.component == ComponentName(packageName, OPEN_CHAT) &&
        intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0

/**
 * The share gate, the third kind: a share [validateShare] accepts, under the same two conditions as a tap (fresh, not
 * replayed from Recents), checked first so a recreated or replayed intent is not read at all.
 */
internal fun shareGate(intent: Intent, fresh: Boolean): ShareIntent? =
    if (fresh && intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0) validateShare(intent) else null
