package dev.logtide.sdk.ai

import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.function.Consumer

/**
 * The recording happens at the transport, which asynchronous calls and lazy
 * helpers reach later and on other threads. A wrapped client therefore takes the
 * conversation and the parent span when the application calls it, and sends the
 * call through a copy bound to them.
 *
 * Synchronous clients are delegating classes, so that everything they throw
 * reaches the caller as it is. Asynchronous ones, which only return futures, are
 * proxies over their interfaces.
 */
internal class Binding(
    /** Package of the client, whose `client` and `services` interfaces are followed. */
    private val library: String,
    /** Make the client built by this builder record its calls, taking their context from [Source]. */
    private val install: (builder: Any, source: Source) -> Unit,
    /** The delegating class of a synchronous client. */
    private val view: (client: Any, binding: Binding) -> Any,
    /**
     * Tell [Abort] when the caller gives up on what a call returned, where the
     * client does not; returns what to hand to the caller.
     */
    private val watch: ((result: Any, abort: Abort) -> Any)? = null,
) {

    /** A copy of a client or service that records with [source]; `withOptions` never changes the original. */
    fun rebind(service: Any, source: Source): Any =
        call(service, withOptions(service), arrayOf(Consumer<Any> { install(it, source) }))!!

    /** A synchronous [client] that records. */
    fun sync(client: Any): Any = view(rebind(client, Source.AtSend), this)

    /** An asynchronous client or service that records, seen as [type]. */
    fun async(service: Any, type: Class<*>): Any =
        proxy(type, rebind(service, Source.Fixed(Captured.EMPTY)))

    private fun proxy(type: Class<*>, target: Any): Any =
        Proxy.newProxyInstance(type.classLoader, arrayOf(type), Handler(target))

    private inner class Handler(private val target: Any) : InvocationHandler {

        /** The services already handed out, so that each is one object. */
        private val services = ConcurrentHashMap<Method, Any>()

        override fun invoke(proxy: Any, method: Method, args: Array<Any?>?): Any? {
            val arguments = args ?: emptyArray()
            when {
                method.name == "equals" && arguments.size == 1 -> return proxy === arguments[0]
                method.name == "hashCode" && arguments.isEmpty() -> return System.identityHashCode(proxy)
                method.name == "toString" && arguments.isEmpty() -> return target.toString()
                // the caller's modifier runs once; recording is installed again over its result
                method.name == "withOptions" && arguments.size == 1 ->
                    return async(call(target, method, arguments)!!, method.returnType)
                method.name == "close" -> return call(target, method, arguments)
            }
            if (arguments.isEmpty() && method.returnType.isInterface && method.returnType.name.startsWith("$library.")) {
                services[method]?.let { return it }
                val child = call(target, method, arguments) ?: return null
                val wrapped = if (method.name == "sync") sync(child) else proxy(method.returnType, child)
                return services.putIfAbsent(method, wrapped) ?: wrapped
            }
            val now = attempt { Captured.now() } ?: Captured.EMPTY
            var abort: Abort? = null
            val source = when {
                method.name == "thread" -> Source.AtEachSend(now)
                method.name == "toolRunner" -> Source.Fixed(now)
                watch != null && method.name.startsWith("create") -> Abort().let { abort = it; Source.Fixed(now, it) }
                !now.isEmpty -> Source.Fixed(now)
                else -> null
            }
            val bound = source?.let { attempt { rebind(target, it) } } ?: target
            val result = call(bound, method, arguments)
            val given = abort
            if (given == null || result == null) return result
            return attempt { watch?.invoke(result, given) } ?: result
        }
    }

    private fun withOptions(service: Any): Method = interfaces(service.javaClass).firstNotNullOf { type ->
        type.methods.firstOrNull { it.name == "withOptions" && it.parameterCount == 1 }
    }

    private fun interfaces(type: Class<*>): Sequence<Class<*>> = sequence {
        var current: Class<*>? = type
        while (current != null) {
            yieldAll(current.interfaces.asIterable())
            current = current.superclass
        }
    }

    private fun call(target: Any, method: Method, args: Array<Any?>): Any? = try {
        method.invoke(target, *args)
    } catch (e: InvocationTargetException) {
        // the client's own exception, as it was thrown
        throw e.targetException
    }

    companion object {
        fun isWrapped(client: Any): Boolean = client is Wrapped ||
            (Proxy.isProxyClass(client.javaClass) && Proxy.getInvocationHandler(client).javaClass == handlerClass)

        private val handlerClass = Handler::class.java
    }
}

/** A client that already records. */
internal interface Wrapped

/**
 * [view] if it implements all of [type], else [client]. A newer library may have
 * methods the delegating class does not know: calling one must not fail.
 */
internal inline fun <reified T : Any> complete(view: T, client: T): T {
    val missing = T::class.java.methods.any { method ->
        !Modifier.isStatic(method.modifiers) &&
            Modifier.isAbstract(view.javaClass.getMethod(method.name, *method.parameterTypes).modifiers)
    }
    return if (missing) client else view
}

internal fun notInstalled(library: String, error: Throwable) {
    System.getLogger("dev.logtide.sdk.ai").log(
        System.Logger.Level.WARNING,
        "LogTide could not wrap this $library client (${error.javaClass.name}): its calls are not recorded",
    )
}

/** [wrapped], or [client] itself when the recording cannot be installed. */
internal fun <T : Any> wrapping(library: String, client: T, type: Class<T>, wrapped: () -> Any): T {
    if (Binding.isWrapped(client)) return client
    return try {
        type.cast(wrapped())
    } catch (e: Exception) {
        notInstalled(library, e)
        client
    } catch (e: LinkageError) {
        notInstalled(library, e)
        client
    }
}
