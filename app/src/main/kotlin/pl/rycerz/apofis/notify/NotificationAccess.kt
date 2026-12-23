package pl.rycerz.apofis.notify

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationManager
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

const val NOTIFY_PREFS = "notify"
private const val ASKED = "permission_asked" // the first send happened (asked, or already granted then): never asked again automatically

/** What may show a notification; each part is shown separately in Settings. */
data class NotificationAccess(val runtime: Runtime, val appEnabled: Boolean, val repliesEnabled: Boolean, val answersEnabled: Boolean)

enum class Runtime { NOT_NEEDED, NEVER_ASKED, DENIED, GRANTED }

fun notificationAccess(context: Context, prefs: SharedPreferences): NotificationAccess {
    val nm = context.getSystemService(NotificationManager::class.java)
    fun enabled(channel: String) = nm.getNotificationChannel(channel)?.let { it.importance != NotificationManager.IMPORTANCE_NONE } == true
    return NotificationAccess(runtime(context, prefs), nm.areNotificationsEnabled(), enabled(CHANNEL_REPLIES), enabled(CHANNEL_ANSWERS))
}

private fun runtime(context: Context, prefs: SharedPreferences): Runtime = when {
    Build.VERSION.SDK_INT < 33 -> Runtime.NOT_NEEDED
    context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED -> Runtime.GRANTED
    prefs.getBoolean(ASKED, false) -> Runtime.DENIED
    else -> Runtime.NEVER_ASKED
}

/**
 * The one automatic question, decided and marked in one step (on IO): true when the dialog is to be shown. Already
 * granted uses the chance up too, so a later revocation is never asked about.
 */
@SuppressLint("UseKtx", "ApplySharedPref") // on IO, and durable before the dialog; androidx.core is not a direct dependency
@Synchronized
internal fun takeNotificationAsk(context: Context, prefs: SharedPreferences): Boolean {
    if (Build.VERSION.SDK_INT < 33 || prefs.getBoolean(ASKED, false)) return false
    prefs.edit().putBoolean(ASKED, true).commit()
    return context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
}

/**
 * For the first accepted send (and an explicit Settings tap): asks once ever, on API 33+, while never asked.
 * [onSettled] runs on the main thread once the mark is stored, and again after the dialog's answer, so a caller can read
 * the access again.
 */
@SuppressLint("InlinedApi") // launched only after takeNotificationAsk, which is API 33+
@Composable
fun rememberAskNotificationsOnce(prefs: SharedPreferences, onSettled: () -> Unit = {}): () -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val settled by rememberUpdatedState(onSettled)
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { settled() }
    return remember(launcher, prefs) {
        {
            scope.launch {
                if (withContext(Dispatchers.IO) { takeNotificationAsk(context, prefs) }) launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
                settled()
            }
        }
    }
}
