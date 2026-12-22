package tickerping.admin

import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.SocketChannel
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import tickerping.http.json
import tickerping.logging.log

private fun firewall(request: Map<String, Any>): Map<String, List<String>> =
    SocketChannel.open(StandardProtocolFamily.UNIX).use { socket ->
        CompletableFuture.delayedExecutor(5, TimeUnit.SECONDS).execute { socket.close() }
        socket.connect(UnixDomainSocketAddress.of("/run/tickerping-web-bans.sock"))
        Channels.newOutputStream(socket).write(json.writeValueAsBytes(request))
        socket.shutdownOutput()
        val result = json.readTree(Channels.newInputStream(socket).readNBytes(2048))
        listOf("blocked", "eligible", "protected", "automatic", "automaticReasons").associateWith { key ->
            if (key in setOf("automatic", "automaticReasons") && !result.has(key)) return@associateWith emptyList()
            result.required(key).also { require(it.isArray) }.map { it.asText() }
        }
    }

// Rebuild the selection on the server. A changed page or protection list requires fresh confirmation.
internal fun webBans(
    activity: Map<String, Any>, client: String?, selected: List<String>?,
    call: (Map<String, Any>) -> Map<String, List<String>> = ::firewall
): Map<String, Any>? {
    val rows = (activity["recent"] as? List<*>)?.filterIsInstance<Map<*, *>>().orEmpty()
    val ips = rows.map { it["ip"] as String }.distinct()
    if (ips.isEmpty()) return if (selected == null) activity else null
    val protected = rows.filter { it["operator"] == true ||
        (it["status"] == 429 && it["path"].toString().startsWith("/admin/"))
    }.map { it["ip"] as String }.distinct()
    if (selected != null && (selected.isEmpty() || selected.size > 7 || selected.any {
            it !in ips || it == client || it in protected
        })) return null
    return try {
        require(!client.isNullOrBlank())
        val result = call(mapOf("ips" to ips, "client" to client, "protected" to protected,
            "selected" to selected.orEmpty()))
        if (selected != null && !result.getValue("blocked").containsAll(selected)) null
        else activity + ("bans" to result)
    } catch (e: Exception) {
        if (selected != null) throw e
        log.warn("Статус блокировок недоступен", e)
        activity
    }
}
