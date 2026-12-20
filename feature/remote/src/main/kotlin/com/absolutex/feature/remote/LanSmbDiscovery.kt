package com.absolutex.feature.remote

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.UUID

/** Discovery mechanism that surfaced a LAN SMB host. */
enum class DiscoverySource(val priority: Int) {
    SUBNET_SCAN(0),
    WS_DISCOVERY(1),
    MDNS(2),
}

/** One discovered SMB server on the local network. */
data class DiscoveredSmbServer(
    val host: String,
    val name: String,
    val port: Int = DEFAULT_SMB_PORT,
    val source: DiscoverySource = DiscoverySource.SUBNET_SCAN,
)

/**
 * Pure helper: true when [address] is a valid RFC1918 private IPv4 literal
 * (`10.0.0.0/8`, `172.16.0.0/12`, or `192.168.0.0/16`).
 */
internal fun isPrivateIpv4(address: String): Boolean {
    val parts = address.trim().split('.')
    if (parts.size != 4) return false
    val octets = parts.map { part ->
        if (part.isEmpty() || part.length > 3 || !part.all { it in '0'..'9' }) return false
        val value = part.toIntOrNull() ?: return false
        if (value !in 0..255) return false
        value
    }
    return when {
        octets[0] == 10 -> true
        octets[0] == 172 && octets[1] in 16..31 -> true
        octets[0] == 192 && octets[1] == 168 -> true
        else -> false
    }
}

/**
 * Pure helper: enumerates usable host addresses (`.1`..`.254`) in the `/24` subnet of
 * [localIpv4]. Returns an empty list for non-private or malformed inputs.
 */
internal fun enumerateSubnet24Hosts(
    localIpv4: String,
    excludeSelf: Boolean = true,
): List<String> {
    val trimmed = localIpv4.trim()
    if (!isPrivateIpv4(trimmed)) return emptyList()
    val prefix = trimmed.substringBeforeLast('.')
    val selfOctet = trimmed.substringAfterLast('.').toIntOrNull() ?: return emptyList()
    return (1..254)
        .filter { !excludeSelf || it != selfOctet }
        .map { "$prefix.$it" }
}

/** Builds a minimal WS-Discovery SOAP Probe payload for `wsdp:Device` / SMB hosts. */
internal fun buildWsDiscoveryProbeMessage(messageId: String = UUID.randomUUID().toString()): ByteArray {
    val safeId = messageId.trim().ifEmpty { "00000000-0000-0000-0000-000000000000" }
    val xml = """
        <?xml version="1.0" encoding="utf-8"?>
        <soap:Envelope xmlns:soap="http://www.w3.org/2003/05/soap-envelope"
            xmlns:wsa="http://schemas.xmlsoap.org/ws/2004/08/addressing"
            xmlns:wsd="http://schemas.xmlsoap.org/ws/2005/04/discovery"
            xmlns:wsdp="http://schemas.xmlsoap.org/ws/2006/02/devprof">
          <soap:Header>
            <wsa:To>urn:schemas-xmlsoap-org:ws:2005:04:discovery</wsa:To>
            <wsa:Action>http://schemas.xmlsoap.org/ws/2005/04/discovery/Probe</wsa:Action>
            <wsa:MessageID>urn:uuid:$safeId</wsa:MessageID>
          </soap:Header>
          <soap:Body>
            <wsd:Probe>
              <wsd:Types>wsdp:Device</wsd:Types>
            </wsd:Probe>
          </soap:Body>
        </soap:Envelope>
    """.trimIndent()
    return xml.toByteArray(Charsets.UTF_8)
}

/**
 * Pure parser for UDP 3702 WS-Discovery `ProbeMatch` XML responses. Uses bounded regex
 * extraction instead of a DOM parser to stay lightweight and safe against malformed LAN packets.
 */
internal fun parseWsDiscoveryProbeMatch(
    xml: String,
    fallbackHost: String,
): List<DiscoveredSmbServer> {
    if (xml.isBlank() || xml.length > MAX_WSD_PACKET_CHARS) return emptyList()
    val blocks = PROBE_MATCH_REGEX.findAll(xml).map { it.value }.toList()
    if (blocks.isEmpty()) return emptyList()

    val results = mutableListOf<DiscoveredSmbServer>()
    for (block in blocks) {
        val xAddrsRaw = extractTagText(block, "XAddrs")
        val hostFromXAddr = xAddrsRaw
            ?.split(WHITESPACE_REGEX)
            ?.firstOrNull { it.isNotBlank() }
            ?.let(::extractHostFromUrl)
        val host = hostFromXAddr?.takeIf { it.isNotBlank() } ?: fallbackHost.trim()
        if (host.isEmpty()) continue
        val friendlyName = extractTagText(block, "FriendlyName")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: host
        results += DiscoveredSmbServer(
            host = host,
            name = friendlyName,
            port = DEFAULT_SMB_PORT,
            source = DiscoverySource.WS_DISCOVERY,
        )
    }
    return results.distinctBy { it.host }
}

/** Merges [incoming] into [existing] by host, preferring richer metadata and higher source priority. */
internal fun mergeDiscoveredServers(
    existing: List<DiscoveredSmbServer>,
    incoming: DiscoveredSmbServer,
): List<DiscoveredSmbServer> {
    val hostKey = incoming.host.trim()
    if (hostKey.isEmpty()) return existing
    val normalized = incoming.copy(host = hostKey)
    val index = existing.indexOfFirst { it.host == hostKey }
    if (index < 0) {
        return (existing + normalized).sortedWith(
            compareByDescending<DiscoveredSmbServer> { it.source.priority }
                .thenBy { it.name.lowercase() }
                .thenBy { it.host },
        )
    }
    val current = existing[index]
    val merged = when {
        normalized.source.priority > current.source.priority -> {
            val bestName = if (normalized.name != normalized.host) normalized.name else current.name
            normalized.copy(name = bestName)
        }
        normalized.source.priority == current.source.priority &&
            current.name == current.host &&
            normalized.name != normalized.host -> normalized
        else -> current
    }
    if (merged == current) return existing
    return existing.toMutableList().apply { set(index, merged) }.sortedWith(
        compareByDescending<DiscoveredSmbServer> { it.source.priority }
            .thenBy { it.name.lowercase() }
            .thenBy { it.host },
    )
}

/**
 * On-demand LAN SMB zero-config discoverer combining:
 * 1. `NsdManager` mDNS (`_smb._tcp.`),
 * 2. controlled UDP 3702 WS-Discovery multicast Probe (releases `MulticastLock` immediately),
 * 3. rate-limited TCP 445 probe across the local `/24` private subnet.
 *
 * All listeners, sockets, multicast locks and probe coroutines are torn down automatically
 * when the collecting flow is cancelled or the screen leaves composition.
 */
class LanSmbDiscovery(
    private val context: Context,
) {
    fun discover(): Flow<List<DiscoveredSmbServer>> = callbackFlow {
        var found: List<DiscoveredSmbServer> = emptyList()
        val stateLock = Any()

        fun publish(server: DiscoveredSmbServer) {
            val next = synchronized(stateLock) {
                val updated = mergeDiscoveredServers(found, server)
                if (updated == found) return
                found = updated
                updated
            }
            trySend(next)
        }

        val nsdManager = context.getSystemService(Context.NSD_SERVICE) as? NsdManager
        val discoveryListener = startMdns(nsdManager, ::publish)

        val workerJob = launch {
            coroutineScope {
                launch(Dispatchers.IO) { runWsDiscovery(::publish) }
                launch(Dispatchers.IO) { runSubnetScan(::publish) }
            }
        }

        awaitClose {
            workerJob.cancel()
            if (nsdManager != null && discoveryListener != null) {
                runCatching { nsdManager.stopServiceDiscovery(discoveryListener) }
            }
        }
    }

    private fun startMdns(
        nsdManager: NsdManager?,
        onFound: (DiscoveredSmbServer) -> Unit,
    ): NsdManager.DiscoveryListener? {
        if (nsdManager == null) return null
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String?) = Unit
            override fun onDiscoveryStopped(serviceType: String?) = Unit
            override fun onServiceLost(serviceInfo: NsdServiceInfo?) = Unit
            override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) = Unit
            override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) = Unit

            override fun onServiceFound(serviceInfo: NsdServiceInfo?) {
                val info = serviceInfo ?: return
                runCatching {
                    @Suppress("DEPRECATION")
                    nsdManager.resolveService(
                        info,
                        object : NsdManager.ResolveListener {
                            override fun onResolveFailed(serviceInfo: NsdServiceInfo?, errorCode: Int) = Unit
                            override fun onServiceResolved(resolved: NsdServiceInfo?) {
                                val r = resolved ?: return
                                @Suppress("DEPRECATION")
                                val host = r.host?.hostAddress ?: return
                                val port = if (r.port in 1..65535) r.port else DEFAULT_SMB_PORT
                                val name = r.serviceName?.trim().takeUnless { it.isNullOrEmpty() } ?: host
                                onFound(
                                    DiscoveredSmbServer(
                                        host = host,
                                        name = name,
                                        port = port,
                                        source = DiscoverySource.MDNS,
                                    ),
                                )
                            }
                        },
                    )
                }
            }
        }
        return if (runCatching {
                nsdManager.discoverServices(MDNS_SMB_SERVICE, NsdManager.PROTOCOL_DNS_SD, listener)
            }.isSuccess
        ) {
            listener
        } else {
            null
        }
    }

    private suspend fun runWsDiscovery(onFound: (DiscoveredSmbServer) -> Unit) {
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val lock = wifi?.createMulticastLock("absolutex-wsd")?.apply { setReferenceCounted(false) }
        var socket: DatagramSocket? = null
        try {
            runCatching { lock?.acquire() }
            socket = DatagramSocket().apply {
                soTimeout = WSD_RECEIVE_TIMEOUT_MS
            }
            val payload = buildWsDiscoveryProbeMessage()
            val group = InetAddress.getByName(WSD_MULTICAST_ADDR)
            val probePacket = DatagramPacket(payload, payload.size, group, WSD_PORT)
            socket.send(probePacket)

            val buffer = ByteArray(WSD_BUFFER_BYTES)
            val deadlineNs = System.nanoTime() + WSD_WINDOW_NS
            while (System.nanoTime() < deadlineNs) {
                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    socket.receive(packet)
                } catch (_: Exception) {
                    break
                }
                val xml = String(packet.data, packet.offset, packet.length, Charsets.UTF_8)
                val fallback = packet.address?.hostAddress.orEmpty()
                parseWsDiscoveryProbeMatch(xml, fallback).forEach(onFound)
            }
        } catch (_: Exception) {
            // Best-effort LAN probe; failures degrade silently to manual entry.
        } finally {
            runCatching { socket?.close() }
            runCatching { if (lock?.isHeld == true) lock.release() }
        }
    }

    private suspend fun runSubnetScan(onFound: (DiscoveredSmbServer) -> Unit) {
        val localIp = findLocalPrivateIpv4() ?: return
        val hosts = enumerateSubnet24Hosts(localIp)
        if (hosts.isEmpty()) return
        val limiter = Semaphore(SUBNET_MAX_CONCURRENCY)
        coroutineScope {
            hosts.forEach { host ->
                launch {
                    limiter.withPermit {
                        if (isPortOpen(host, DEFAULT_SMB_PORT, SUBNET_CONNECT_TIMEOUT_MS)) {
                            onFound(
                                DiscoveredSmbServer(
                                    host = host,
                                    name = host,
                                    port = DEFAULT_SMB_PORT,
                                    source = DiscoverySource.SUBNET_SCAN,
                                ),
                            )
                        }
                    }
                }
            }
        }
    }

    private fun findLocalPrivateIpv4(): String? = runCatching {
        val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
        while (interfaces.hasMoreElements()) {
            val iface = interfaces.nextElement()
            if (!iface.isUp || iface.isLoopback) continue
            val addresses = iface.inetAddresses
            while (addresses.hasMoreElements()) {
                val addr = addresses.nextElement()
                if (addr is Inet4Address && !addr.isLoopbackAddress) {
                    val host = addr.hostAddress ?: continue
                    if (isPrivateIpv4(host)) return host
                }
            }
        }
        null
    }.getOrNull()

    private suspend fun isPortOpen(host: String, port: Int, timeoutMs: Int): Boolean =
        withContext(Dispatchers.IO) {
            runCatching {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress(host, port), timeoutMs)
                    true
                }
            }.getOrDefault(false)
        }
}

private fun extractTagText(xml: String, localName: String): String? {
    val pattern = Regex(
        pattern = "<(?:[a-zA-Z0-9_-]+:)?$localName[^>]*>(.*?)</(?:[a-zA-Z0-9_-]+:)?$localName>",
        options = setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
    )
    return pattern.find(xml)?.groupValues?.getOrNull(1)?.trim()
}

private fun extractHostFromUrl(url: String): String? {
    val withoutScheme = url.substringAfter("://", url)
    val authority = withoutScheme.substringBefore('/')
    if (authority.startsWith('[')) {
        return authority.substringAfter('[').substringBefore(']').takeIf { it.isNotEmpty() }
    }
    return authority.substringBefore(':').trim().takeIf { it.isNotEmpty() }
}

private const val DEFAULT_SMB_PORT = 445
private const val MDNS_SMB_SERVICE = "_smb._tcp."
private const val WSD_MULTICAST_ADDR = "239.255.255.250"
private const val WSD_PORT = 3702
private const val WSD_BUFFER_BYTES = 16 * 1024
private const val WSD_RECEIVE_TIMEOUT_MS = 600
private const val WSD_WINDOW_NS = 2_500_000_000L
private const val MAX_WSD_PACKET_CHARS = 32 * 1024
private const val SUBNET_MAX_CONCURRENCY = 24
private const val SUBNET_CONNECT_TIMEOUT_MS = 250

private val WHITESPACE_REGEX = Regex("\\s+")
private val PROBE_MATCH_REGEX = Regex(
    pattern = "<(?:[a-zA-Z0-9_-]+:)?ProbeMatch\\b[^>]*>.*?</(?:[a-zA-Z0-9_-]+:)?ProbeMatch>",
    options = setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
)
