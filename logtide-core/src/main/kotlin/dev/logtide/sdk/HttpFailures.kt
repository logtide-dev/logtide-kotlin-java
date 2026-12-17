package dev.logtide.sdk

/**
 * Classification of failures that escape a request, without depending on any
 * web framework: types are recognised by name.
 */
object HttpFailures {

    private val CLIENT_ABORT_NAMES = setOf(
        "ClientAbortException", // Tomcat
        "AsyncRequestNotUsableException", // Spring 6.1+
        "EofException", // Jetty
        "ClosedChannelException",
        "ClosedWriteChannelException", // Ktor
        "ChannelWriteException",
        "CancellationException",
    )

    /** True when [error], or one of its causes, means the client went away. */
    @JvmStatic
    fun isClientAbort(error: Throwable): Boolean {
        var current: Throwable? = error
        var depth = 0
        while (current != null && depth++ < 16) {
            if (current.javaClass.simpleName in CLIENT_ABORT_NAMES) return true
            current = current.cause?.takeIf { it !== current }
        }
        return false
    }

    /**
     * The HTTP status the framework answers [error] with, when it says so:
     * Spring's `ErrorResponse` (which `ResponseStatusException` implements) or an
     * exception class annotated with `@ResponseStatus`. Null when unmapped.
     */
    @JvmStatic
    fun mappedStatus(error: Throwable): Int? {
        val type = error.javaClass
        if (implementsErrorResponse(type)) {
            runCatching {
                val code = type.getMethod("getStatusCode").invoke(error)
                val value = code.javaClass.getMethod("value").invoke(code) as Int
                if (value in 100..599) return value
            }
        }
        var cls: Class<*>? = type
        while (cls != null && cls != Any::class.java) {
            for (annotation in cls.annotations) {
                if (annotation.annotationClass.java.name == "org.springframework.web.bind.annotation.ResponseStatus") {
                    runCatching {
                        val annotationType = annotation.annotationClass.java
                        // `code` is an alias of `value`; either may be set
                        val code = annotationType.getMethod("code").invoke(annotation)
                        val value = annotationType.getMethod("value").invoke(annotation)
                        for (candidate in listOf(code, value)) {
                            val status = candidate.javaClass.getMethod("value").invoke(candidate) as Int
                            if (status != 500) return status
                        }
                        return 500
                    }
                }
            }
            cls = cls.superclass
        }
        return null
    }

    /**
     * The status the client ends up seeing: [responseStatus] when it is already an
     * error status or no error escaped, otherwise what the framework maps [error]
     * to, otherwise 500. Null for a client abort (there is no answer) or when
     * [responseStatus] is unknown and nothing escaped.
     */
    @JvmStatic
    fun finalStatus(responseStatus: Int?, error: Throwable?, escaped: Boolean): Int? {
        if (error != null && isClientAbort(error)) return null
        if (error != null && escaped) {
            return if (responseStatus != null && responseStatus >= 400) responseStatus else mappedStatus(error) ?: 500
        }
        return responseStatus
    }

    private fun implementsErrorResponse(type: Class<*>): Boolean {
        val seen = HashSet<Class<*>>()
        val queue = ArrayDeque<Class<*>>()
        queue.add(type)
        while (queue.isNotEmpty()) {
            val c = queue.removeFirst()
            if (!seen.add(c)) continue
            if (c.name == "org.springframework.web.ErrorResponse") return true
            c.superclass?.let { queue.add(it) }
            queue.addAll(c.interfaces)
        }
        return false
    }
}
