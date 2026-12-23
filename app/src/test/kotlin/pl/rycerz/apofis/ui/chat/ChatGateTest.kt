package pl.rycerz.apofis.ui.chat

import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Test
import pl.rycerz.apofis.api.ApprovalChoice

/** Every [ChatActions] method is dropped while the drawer covers the chat, and passed on once uncovered. */
class ChatGateTest {
    /** Passed even while covered: typing (dropping it could lose text) and what comes from a window above the drawer. */
    private val notActions = setOf(
        "onDraftChange", "onImagesPicked",
        "onConfirmRetry", "onDismissRetry", "onConfirmCancel", "onDismissCancel", "onConfirmDiscard", "onDismissDiscard",
        "closeSheet",
    )

    // getAttachments is left out: a read-only provider, not an action (as ChatScreen's currentState).
    private val methods: List<Method> = ChatActions::class.java.methods.filter { it.declaringClass == ChatActions::class.java && !Modifier.isStatic(it.modifiers) && it.name != "getAttachments" }

    private fun recorder(calls: MutableList<String>): ChatActions = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(ChatActions::class.java)) { _, m, _ ->
        calls += m.name
        if (m.returnType == java.lang.Boolean.TYPE) false else null
    } as ChatActions

    private fun args(m: Method): Array<Any?> = m.parameterTypes.map {
        when (it) {
            String::class.java -> "x"
            java.lang.Long.TYPE -> 0L
            java.lang.Boolean.TYPE -> false
            ApprovalChoice::class.java -> ApprovalChoice.ONCE
            pl.rycerz.apofis.chat.Command::class.java -> pl.rycerz.apofis.chat.Command.STOP
            List::class.java -> emptyList<Any>()
            else -> null
        }
    }.toTypedArray()

    private fun callAll(covered: Boolean): List<String> {
        val calls = ArrayList<String>()
        val gated = CoveredActions({ recorder(calls) }, Gate { covered })
        for (m in methods) m.invoke(gated, *args(m))
        return calls
    }

    @Test
    fun everyActionIsDroppedWhileCoveredAndPassedOtherwise() {
        assertEquals(notActions, callAll(covered = true).toSet())
        assertEquals(methods.map { it.name }.sorted(), callAll(covered = false).sorted())
    }
}
