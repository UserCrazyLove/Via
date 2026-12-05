package dev.ujhhgtg.via.proxy

import android.content.Context
import android.util.Log
import dev.ujhhgtg.via.data.BrowserPreferences
import dev.ujhhgtg.via.engine.EngineProxy
import dev.ujhhgtg.via.engine.Engines
import java.util.concurrent.Executors

/**
 * Keeps the loopback proxy in step with the preference and points the engine at it. The app has to
 * proxy its own traffic because neither engine can authenticate against the user's proxy.
 */
object ProxyManager {
    private const val TAG = "ViaProxy"

    private val setup = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "ViaProxySetup").apply { isDaemon = true }
    }
    @Volatile private var server: LocalProxyServer? = null
    /** The setting the running server was started from; null until the first [apply]. */
    @Volatile private var applied: String? = null

    /** Re-reads the preference and re-applies it; cheap when nothing changed. */
    fun apply(context: Context) {
        val preferences = BrowserPreferences(context.applicationContext)
        val raw = if (preferences.proxyEnabled) preferences.proxyUrl.trim() else ""
        if (raw == applied) return
        applied = raw
        val endpoint = ProxyEndpoint.parse(raw)
        if (raw.isNotEmpty() && endpoint == null) Log.w(TAG, "Ignoring an unsupported proxy address")
        setup.execute {
            server?.stop()
            server = null
            var proxy: EngineProxy? = null
            if (endpoint != null) {
                val local = LocalProxyServer(endpoint)
                val port = runCatching { local.start() }.getOrElse { error ->
                    Log.w(TAG, "Cannot start the loopback proxy", error)
                    0
                }
                if (port > 0) {
                    server = local
                    proxy = EngineProxy("127.0.0.1", port)
                }
            }
            Engines.backend.setProxy(proxy)
        }
    }

    /** The proxy in effect, for the settings summary; null when it is off or unusable. */
    fun describe(context: Context): String? {
        val preferences = BrowserPreferences(context.applicationContext)
        if (!preferences.proxyEnabled) return null
        val raw = preferences.proxyUrl.trim()
        if (raw.isEmpty()) return null
        return ProxyEndpoint.parse(raw)?.display() ?: raw
    }
}
