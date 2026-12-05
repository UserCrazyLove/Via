package dev.ujhhgtg.via.proxy

/**
 * One upstream proxy as the user typed it, e.g. `socks5://user:pass@host:1080` or
 * `http://user:pass@host:8080`. The engines are pointed at [LocalProxyServer] instead, because
 * neither of them can send proxy credentials on its own.
 */
data class ProxyEndpoint(
    val type: Type,
    val host: String,
    val port: Int,
    val username: String? = null,
    val password: String? = null,
) {
    enum class Type(val scheme: String, val defaultPort: Int) {
        HTTP("http", 8080),
        HTTPS("https", 8443),
        SOCKS5("socks5", 1080),
    }

    val isSocks: Boolean get() = type == Type.SOCKS5

    /** The address without the credentials, for the settings summary. */
    fun display(): String = "${type.scheme}://${if (host.contains(':')) "[$host]" else host}:$port"

    companion object {
        /**
         * Parses `[scheme://][user[:password]@]host[:port]`; a missing scheme means HTTP. Returns
         * null for anything the loopback proxy cannot speak, so the editor can reject it up front.
         */
        fun parse(raw: String): ProxyEndpoint? {
            val text = raw.trim()
            if (text.isEmpty()) return null
            val scheme = if (text.contains("://")) text.substringBefore("://").lowercase() else null
            val type = when (scheme) {
                null, "http" -> Type.HTTP
                "https" -> Type.HTTPS
                "socks", "socks5", "socks5h" -> Type.SOCKS5
                else -> return null
            }
            val authority = text.substringAfter("://", text).substringBefore('/').trim()
            if (authority.isEmpty()) return null
            val credentials = if (authority.contains('@')) authority.substringBeforeLast('@') else null
            val hostPort = authority.substringAfterLast('@')
            val bracketed = hostPort.startsWith("[")
            val host = if (bracketed) hostPort.substringAfter('[').substringBefore(']')
                else hostPort.substringBeforeLast(':', hostPort).trim()
            if (host.isEmpty()) return null
            val portText = if (bracketed) hostPort.substringAfter(']').removePrefix(":")
                else hostPort.substringAfterLast(':', "")
            val port = if (portText.isEmpty()) type.defaultPort else portText.toIntOrNull() ?: return null
            if (port !in 1..65535) return null
            return ProxyEndpoint(
                type = type,
                host = host,
                port = port,
                username = credentials?.substringBefore(':')?.takeIf(String::isNotEmpty),
                password = credentials?.substringAfter(':', "")?.takeIf { credentials.contains(':') },
            )
        }
    }
}
