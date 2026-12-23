package pl.rycerz.apofis.push

import android.content.Context

/** Release: ntfy at https://ntfy.sh only. No other distributor, no loopback origin. */
val pushPolicy: PushPolicy = object : PushPolicy {
    override fun distributors(c: Context) = setOf(NTFY_PACKAGE)
    override fun origins(c: Context) = setOf(NTFY_ORIGIN)
    override fun loopbackOrigin(c: Context): String? = null
}
