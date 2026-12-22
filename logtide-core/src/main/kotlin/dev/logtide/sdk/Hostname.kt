package dev.logtide.sdk

import java.net.InetAddress

/** The name of the host, for logs and spans. Used by the client and by `logtide-otel`. */
object Hostname {

    private const val MAX = 255

    private val detected: String? by lazy {
        // an Android device has no host name worth sending, and looking it up may touch the network
        if (System.getProperty("java.vendor")?.contains("Android") == true) {
            null
        } else {
            (System.getenv("HOSTNAME")?.takeIf { it.isNotBlank() }
                ?: System.getenv("COMPUTERNAME")?.takeIf { it.isNotBlank() }
                ?: runCatching { InetAddress.getLocalHost().hostName }.getOrNull())
        }
    }

    /** [option] when set, the host's own name when null; null for none, asked for with `""`. */
    @JvmStatic
    fun resolve(option: String?): String? = (option ?: detected)?.take(MAX)?.takeIf { it.isNotBlank() }
}
