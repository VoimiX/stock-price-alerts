package tickerping.admin

import java.net.InetAddress
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.SocketChannel
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import tickerping.http.json
import tickerping.logging.log

private fun exchange(request: Map<String, Any>, limit: Int): com.fasterxml.jackson.databind.JsonNode =
    SocketChannel.open(StandardProtocolFamily.UNIX).use { socket ->
        CompletableFuture.delayedExecutor(5, TimeUnit.SECONDS).execute { socket.close() }
        socket.connect(UnixDomainSocketAddress.of("/run/tickerping-web-bans.sock"))
        Channels.newOutputStream(socket).write(json.writeValueAsBytes(request))
        socket.shutdownOutput()
        val bytes = Channels.newInputStream(socket).readNBytes(limit + 1)
        require(bytes.size <= limit)
        json.readTree(bytes)
    }

private fun firewall(request: Map<String, Any>): Map<String, List<String>> {
    val result = exchange(request, 2048)
    return listOf("blocked", "eligible", "protected", "automatic", "automaticReasons").associateWith { key ->
        if (key in setOf("automatic", "automaticReasons") && !result.has(key)) return@associateWith emptyList()
        result.required(key).also { require(it.isArray) }.map { it.asText() }
    }
}

// Look up the global ranking after any page action, without changing its selection or cached rows.
internal fun withTopBlocks(
    activity: Map<String, Any>,
    lookup: (List<String>) -> com.fasterxml.jackson.databind.JsonNode = {
        exchange(mapOf("topStatus" to it), 8192).required("statuses")
    }
): Map<String, Any> {
    val ips = (activity["ips"] as? List<*>)?.filterIsInstance<Map<*, *>>()
        ?.mapNotNull { it["ip"] as? String }?.distinct()?.take(10).orEmpty()
    if (ips.isEmpty()) return activity
    return try {
        val statuses = lookup(ips)
        require(statuses.isObject)
        activity + ("ipBlocks" to statuses)
    } catch (e: Exception) {
        log.warn("Статус блокировок для топ-10 IP недоступен", e)
        activity
    }
}

internal fun liveBlocks(): BlockIndex {
    val networks = exchange(mapOf("webSnapshot" to true), 1_048_576).required("addresses")
    require(networks.isObject)
    return BlockIndex(networks.properties().associate { it.key to it.value.asText() })
}

// Exact host matches only. Normalize IPv6 spelling without resolving hostnames.
internal class BlockIndex(addresses: Map<String, String>) {
    private val byAddress = addresses.mapKeys { (ip, _) -> normalize(ip) }

    private fun normalize(ip: String): String =
        if (':' in ip) InetAddress.getByName(ip).hostAddress else ip

    fun reason(ip: String): String? = try {
        byAddress[normalize(ip)]
    } catch (_: java.net.UnknownHostException) {
        null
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
        val result = call(mapOf("source" to "http", "ips" to ips, "client" to client, "protected" to protected,
            "selected" to selected.orEmpty()))
        if (selected != null && !result.getValue("blocked").containsAll(selected)) null
        else activity + ("bans" to result)
    } catch (e: Exception) {
        if (selected != null) throw e
        log.warn("Статус блокировок недоступен", e)
        activity
    }
}
