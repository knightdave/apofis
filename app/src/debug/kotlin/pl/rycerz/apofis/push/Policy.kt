package pl.rycerz.apofis.push

import android.content.Context

internal const val E2E_PACKAGE = "pl.rycerz.apofis.e2e"

// The key the emulator tests write into the push prefs; only a loopback origin changes anything.
internal const val E2E_ORIGIN = "e2e_origin"

private val LOOPBACK = Regex("http://127\\.0\\.0\\.1:([1-9][0-9]{0,4})")

/** Debug: ntfy first, then the e2e distributor; with the test key, its loopback origin. */
val pushPolicy: PushPolicy = object : PushPolicy {
    override fun distributors(c: Context) = setOf(NTFY_PACKAGE, E2E_PACKAGE)
    override fun origins(c: Context) = setOf(NTFY_ORIGIN)
    override fun loopbackOrigin(c: Context) =
        pushPrefs(c).getString(E2E_ORIGIN, null)?.takeIf { origin -> LOOPBACK.matchEntire(origin)?.let { it.groupValues[1].toInt() <= 65535 } == true }
}
