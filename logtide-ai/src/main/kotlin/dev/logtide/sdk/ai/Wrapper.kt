package dev.logtide.sdk.ai

import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.function.Consumer

/**
 * A thin proxy over the client interfaces. The recording itself happens at the
 * transport, which some calls reach later and on another thread: helpers that
 * send lazily and every asynchronous call. The proxy takes the conversation and
 * the parent span when the application makes such a call, and sends it through
 * a copy of the client bound to them.
 */
internal class Wrapper(
    /** The application's client, never modified. */
    private val raw: Any,
    private val type: Class<*>,
    /** A copy of a client that records its calls, bound to what was captured. */
    private val record: (client: Any, captured: Captured?) -> Any,
    private val packages: List<String>,
) {

    private class Step(val method: Method, val args: Array<Any?>)

    fun build(): Any = proxy(type, record(raw, null), emptyList(), isAsync(type))

    private fun isAsync(type: Class<*>) = type.simpleName.endsWith("Async") || ".async." in type.name

    private fun proxy(type: Class<*>, target: Any, path: List<Step>, async: Boolean): Any =
        Proxy.newProxyInstance(type.classLoader, arrayOf(type), Handler(target, path, async))

    private inner class Handler(
        private val target: Any,
        private val path: List<Step>,
        private val async: Boolean,
    ) : InvocationHandler {

        val wrapper: Wrapper get() = this@Wrapper

        override fun invoke(proxy: Any, method: Method, args: Array<Any?>?): Any? {
            val arguments = args ?: emptyArray()
            when {
                method.name == "equals" && arguments.size == 1 -> return proxy === arguments[0]
                method.name == "hashCode" && arguments.isEmpty() -> return System.identityHashCode(proxy)
                method.name == "toString" && arguments.isEmpty() -> return target.toString()
                method.name == "withOptions" && arguments.size == 1 -> return derive(arguments)
            }
            val returns = method.returnType
            if (arguments.isEmpty() && returns.isInterface && isService(returns)) {
                val child = call(target, method, arguments) ?: return null
                val nowAsync = if (method.name == "async") true else if (method.name == "sync") false else async
                // a synchronous client is only followed where a lazy helper can be reached
                if (!nowAsync && !leadsToLazyHelper(returns)) return child
                return proxy(returns, child, path + Step(method, arguments), nowAsync)
            }
            if (async || method.name in LAZY) {
                val captured = attempt { Captured.now().takeUnless { it.isEmpty } }
                if (captured != null) {
                    attempt { bound(captured) }?.let { return call(it, method, arguments) }
                }
            }
            return call(target, method, arguments)
        }

        private fun isService(type: Class<*>) = packages.any { type.name.startsWith(it) }

        private fun leadsToLazyHelper(type: Class<*>): Boolean =
            type.methods.any { it.name in LAZY } ||
                type.methods.any {
                    it.parameterCount == 0 && (it.name == "beta" || it.name == "messages") && it.returnType.isInterface &&
                        leadsToLazyHelper(it.returnType)
                }

        /** The same service on a copy of the client bound to [captured]. */
        private fun bound(captured: Captured): Any =
            path.fold(record(raw, captured)) { service, step -> call(service, step.method, step.args)!! }

        /** `withOptions` of the client or of one of its services. */
        private fun derive(args: Array<Any?>): Any {
            @Suppress("UNCHECKED_CAST")
            val modifier = args[0] as Consumer<Any?>
            val method = target.javaClass.methods.first { it.name == "withOptions" && it.parameterCount == 1 }
                .also { safe { it.isAccessible = true } }
            if (path.isEmpty()) {
                val derived = call(raw, method.takeIf { it.declaringClass.isInstance(raw) } ?: withOptions(raw), args)!!
                return Wrapper(derived, type, record, packages).build()
            }
            val service = withOptions(target)
            val step = Step(service, arrayOf<Any?>(modifier))
            val declared = path.last().method.returnType
            return proxy(declared, call(target, service, step.args)!!, path + step, async)
        }
    }

    private fun withOptions(client: Any): Method = interfaceMethod(client, "withOptions", 1)

    /** The method as declared by a public interface of [client]: its class may not be public. */
    private fun interfaceMethod(client: Any, name: String, parameters: Int): Method =
        interfaces(client.javaClass).firstNotNullOf { type ->
            type.methods.firstOrNull { it.name == name && it.parameterCount == parameters }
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
        /** Helpers that send their requests after the call that creates them. */
        private val LAZY = setOf("toolRunner", "thread")

        fun isWrapped(client: Any): Boolean =
            Proxy.isProxyClass(client.javaClass) && Proxy.getInvocationHandler(client) is Handler
    }
}
