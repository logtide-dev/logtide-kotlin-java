@file:JvmName("LogTideAi")
@file:JvmMultifileClass

package dev.logtide.sdk.ai

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.withContext
import java.util.function.Supplier

internal val conversation = ThreadLocal<String?>()

/** A conversation id set on this thread until [close]. See [openConversation]. */
class ConversationScope internal constructor(private val previous: String?) : AutoCloseable {
    override fun close() = conversation.set(previous)
}

/**
 * Carry [id] as `gen_ai.conversation.id` on every AI call started on this
 * thread until the returned scope is closed (try-with-resources in Java).
 */
fun openConversation(id: String): ConversationScope {
    val scope = ConversationScope(conversation.get())
    conversation.set(id)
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
suspend fun <T> withConversationSuspend(id: String, block: suspend CoroutineScope.() -> T): T =
    withContext(conversation.asContextElement(id), block)
