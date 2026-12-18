package dev.logtide.sdk.ktor

import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import java.lang.reflect.Method

/**
 * Reads the matched route of a call on Ktor 2.x and 3.x with the same jar.
 *
 * The routing event and the route classes were renamed in Ktor 3 (`Routing` became
 * `RoutingRoot`, `Route` became an interface), so they cannot be linked at compile
 * time. Everything is looked up by name once and cached; when something is missing
 * the route is simply unknown and the span is named by the method only.
 */
internal object RouteLookup {

    private class Resolved(
        val event: Any,
        val subscribe: Method,
        val callRoute: Method,
        val routeSelector: Method,
        val routeParent: Method,
    )

    private val resolved: Resolved? by lazy {
        try {
            val loader = Application::class.java.classLoader
            val rootClass = runCatching { Class.forName("io.ktor.server.routing.RoutingRoot", false, loader) }
                .getOrElse { Class.forName("io.ktor.server.routing.Routing", false, loader) }
            val plugin = rootClass.getField("Plugin").get(null)
            val event = plugin.javaClass.getMethod("getRoutingCallStarted").invoke(plugin)
            val callClass = runCatching { Class.forName("io.ktor.server.routing.RoutingCall", false, loader) }
                .getOrElse { Class.forName("io.ktor.server.routing.RoutingApplicationCall", false, loader) }
            val routeClass = Class.forName("io.ktor.server.routing.Route", false, loader)
            val eventsClass = Class.forName("io.ktor.events.Events", false, loader)
            val definitionClass = Class.forName("io.ktor.events.EventDefinition", false, loader)
            Resolved(
                event = event,
                subscribe = eventsClass.getMethod("subscribe", definitionClass, kotlin.jvm.functions.Function1::class.java),
                callRoute = callClass.getMethod("getRoute"),
                routeSelector = routeClass.getMethod("getSelector"),
                routeParent = routeClass.getMethod("getParent"),
            )
        } catch (_: Throwable) {
            null
        }
    }

    /** Calls [onMatched] with the call and its route template once routing has matched. No-op if unavailable. */
    fun onRouteMatched(application: Application, onMatched: (ApplicationCall, String?) -> Unit) {
        try {
            val r = resolved ?: return
            val environment = application.environment
            val monitor = environment.javaClass.getMethod("getMonitor").invoke(environment)
            val handler: (Any) -> Unit = { routingCall ->
                try {
                    (routingCall as? ApplicationCall)?.let { onMatched(it, template(r, r.callRoute.invoke(routingCall))) }
                } catch (_: Throwable) {
                }
            }
            r.subscribe.invoke(monitor, r.event, handler)
        } catch (_: Throwable) {
        }
    }

    /**
     * Route template (`/users/{id}`): constant and parameter segments only,
     * without method, header or query selectors.
     */
    private fun template(r: Resolved, route: Any?): String? {
        val segments = ArrayDeque<String>()
        var current = route
        while (current != null) {
            val text = r.routeSelector.invoke(current).toString()
            if (text.isNotEmpty() && text != "/" && !text.startsWith("(") && !text.startsWith("[")) {
                segments.addFirst(text.trim('/'))
            }
            current = r.routeParent.invoke(current)
        }
        val path = segments.filter { it.isNotEmpty() }.joinToString("/")
        return if (path.isEmpty()) null else "/$path"
    }
}
