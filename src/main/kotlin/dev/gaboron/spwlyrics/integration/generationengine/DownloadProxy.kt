package dev.gaboron.spwlyrics.integration.generationengine

import com.sun.jna.platform.win32.Advapi32Util
import com.sun.jna.platform.win32.WinReg
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI

/** Per-download alternatives only. Never change proxy settings for SPW or other plugins. */
internal object DownloadProxy {
    fun alternatives(host: String): List<Proxy> {
        val env = System.getenv()
        val bypass = env["no_proxy"] ?: env["NO_PROXY"]
        if (excluded(host, bypass, ',')) return emptyList()
        val configured = env["https_proxy"] ?: env["HTTPS_PROXY"]
        val windows = if (System.getProperty("os.name").startsWith("Windows")) {
            runCatching { windowsProxy(host) }.getOrNull()
        } else null
        return listOfNotNull(windows, configured?.let(::parse)).distinct()
    }

    private fun windowsProxy(host: String): Proxy? {
        val key = WinReg.HKEY_CURRENT_USER
        val path = "Software\\Microsoft\\Windows\\CurrentVersion\\Internet Settings"
        if (Advapi32Util.registryGetIntValue(key, path, "ProxyEnable") == 0) return null
        val bypass = if (Advapi32Util.registryValueExists(key, path, "ProxyOverride")) {
            Advapi32Util.registryGetStringValue(key, path, "ProxyOverride")
        } else null
        if (excluded(host, bypass, ';')) return null
        return parse(Advapi32Util.registryGetStringValue(key, path, "ProxyServer"))
    }

    internal fun excluded(host: String, rules: String?, separator: Char): Boolean =
        rules?.split(separator)?.any { rule ->
            val pattern = rule.trim().lowercase().removeSuffix(":443")
            val domain = pattern.removePrefix(".")
            when {
                pattern.isEmpty() -> false
                '*' in pattern -> Regex(pattern.split('*').joinToString(".*") { Regex.escape(it) })
                    .matches(host.lowercase())
                separator == ',' -> host.equals(domain, true) || host.endsWith(".$domain", true)
                else -> host.equals(pattern, true)
            }
        } == true

    internal fun parse(value: String): Proxy? {
        // Windows can store separate proxies for HTTP and HTTPS destinations.
        val address = if ('=' in value) {
            value.split(';').firstOrNull { it.trim().startsWith("https=", true) }
                ?.substringAfter('=')?.trim() ?: return null
        } else value.trim()
        val uri = runCatching { URI(if ("://" in address) address else "http://$address") }.getOrNull()
            ?: return null
        val host = uri.host ?: return null
        if (!uri.scheme.equals("http", true) || uri.userInfo != null || uri.port !in 1..65535) return null
        return Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved(host, uri.port))
    }
}
