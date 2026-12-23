package pl.rycerz.apofis

import android.app.Application
import android.util.Log
import pl.rycerz.apofis.notify.ensureChannels
import pl.rycerz.apofis.push.PushRegistrar
import pl.rycerz.apofis.push.PublishWorker
import pl.rycerz.apofis.push.PushProvider
import pl.rycerz.apofis.push.TestPush
import pl.rycerz.apofis.push.WakeProvider
import pl.rycerz.apofis.push.WakeTarget
import pl.rycerz.apofis.sync.SendQueue
import pl.rycerz.apofis.sync.SendQueueProvider

class ApofisApp : Application(), SendQueueProvider, PushProvider, WakeProvider {
    val container by lazy { AppContainer(this) }

    override fun onCreate() {
        super.onCreate()
        ensureChannels(this) // also renames them after a language change
        // Push work left by the last process, and a fresh registration once per process.
        // Off the main thread: it reads preferences, and with push Off and nothing persisted it only does that.
        Thread { runCatching { PublishWorker.recover(this) }.onFailure { Log.w("Apofis", "Push recovery failed: ${it.javaClass.name}") } }.start()
    }

    override val sendQueue: SendQueue? get() = container.connected()?.sendQueue
    override val wakeTarget: WakeTarget? get() = container.connected()?.let { WakeTarget(it, it.generation, container.notifier) }
    override val testPush: TestPush get() = container.testPush
    override val pushRegistrar: PushRegistrar get() = container.push
}
