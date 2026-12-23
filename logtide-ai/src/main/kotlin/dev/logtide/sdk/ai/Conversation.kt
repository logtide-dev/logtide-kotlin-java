@file:JvmName("LogTideAi")
@file:JvmMultifileClass

package dev.logtide.sdk.ai

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.withContext
import java.util.function.Supplier

/** One `withConversation` block: [open] until it ends. */
internal class Conversation(val id: String) {
    @Volatile
    var open = true
}

internal val conversation = ThreadLocal<Conversation?>()

/** A conversation id set on this thread until [close]. See [openConversation]. */
class ConversationScope internal constructor(
    private val own: Conversation,
    private val previous: Conversation?,
) : AutoCloseable {
    override fun close() {
        own.open = false
        conversation.set(previous)
    }
}

/**
 * Carry [id] as `gen_ai.conversation.id` on every AI call started on this
 * thread until the returned scope is closed (try-with-resources in Java).
 */
fun openConversation(id: String): ConversationScope {
    val own = Conversation(id)
    val scope = ConversationScope(own, conversation.get())
    conversation.set(own)
    return scope
}

/**
 * Run [block] so that every AI call started inside it carries [id]. In
 * coroutines that switch thread use [withConversationSuspend].
 */
@JvmSynthetic
fun <T> withConversation(id: String, block: () -> T): T = openConversation(id).use { block() }

/** [withConversation] for Java. */
fun <T> withConversation(id: String, block: Supplier<T>): T = openConversation(id).use { block.get() }

/** [withConversation] for Java, without a result. */
fun withConversation(id: String, block: Runnable): Unit = openConversation(id).use { block.run() }

/** Coroutine variant of [withConversation]: the id follows the coroutine and its children. */
suspend fun <T> withConversationSuspend(id: String, block: suspend CoroutineScope.() -> T): T {
    val own = Conversation(id)
    try {
        return withContext(conversation.asContextElement(own), block)
    } finally {
        own.open = false
    }
}
