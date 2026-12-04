package com.nudge.drive.data

import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.dnsoverhttps.DnsOverHttps
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Looks server names up over encrypted DNS (DNS over HTTPS) first, and only then with the phone's
 * normal DNS. Some internet providers (Jio in India, for one) block or redirect free domains at the
 * DNS level, so the app couldn't reach the server ("Unable to resolve host") although the server
 * itself is reachable. Encrypted lookups can't be intercepted that way.
 *
 * Names that only exist on the local network (no dot, .local, .lan, private addresses) and IP
 * addresses go straight to the normal DNS, so self-hosted servers at home keep working.
 */
object SecureDns : Dns {
    private const val TTL_MS = 10 * 60_000L
    private const val BACKOFF_MS = 10 * 60_000L

    private val bootstrap = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS).readTimeout(4, TimeUnit.SECONDS).callTimeout(6, TimeUnit.SECONDS)
        .build()

    private fun doh(url: String, vararg ips: String) = DnsOverHttps.Builder()
        .client(bootstrap)
        .url(url.toHttpUrl())
        // Fixed addresses, so reaching the resolver needs no (blockable) DNS lookup itself.
        .bootstrapDnsHosts(ips.map { InetAddress.getByName(it) })
        .build()

    private val resolvers: List<Dns> by lazy {
        listOf(
            doh("https://cloudflare-dns.com/dns-query", "1.1.1.1", "1.0.0.1", "2606:4700:4700::1111"),
            doh("https://dns.google/dns-query", "8.8.8.8", "8.8.4.4", "2001:4860:4860::8888"),
        )
    }

    private class Entry(val addresses: List<InetAddress>, val at: Long)
    private val cache = ConcurrentHashMap<String, Entry>()

    /** When both encrypted resolvers are unreachable (some networks block them), skip them for a while. */
    @Volatile private var dohDownUntil = 0L

    override fun lookup(hostname: String): List<InetAddress> {
        val host = hostname.lowercase()
        if (isLocal(host)) return Dns.SYSTEM.lookup(hostname)

        val now = System.currentTimeMillis()
        cache[host]?.takeIf { now - it.at < TTL_MS }?.let { return it.addresses }

        if (now >= dohDownUntil) {
            var reachedOne = false
            for (resolver in resolvers) {
                try {
                    val found = resolver.lookup(host)
                    if (found.isNotEmpty()) {
                        cache[host] = Entry(found, now)
                        return found
                    }
                } catch (e: Exception) {
                    // "No such name" (or a private address) still means the resolver was reachable.
                    if (!isNetworkFailure(e)) reachedOne = true
                }
            }
            if (!reachedOne) dohDownUntil = now + BACKOFF_MS
        }

        return try {
            Dns.SYSTEM.lookup(hostname).also { cache[host] = Entry(it, now) }
        } catch (e: UnknownHostException) {
            // Offline for a moment or blocked: an older answer is better than none.
            cache[host]?.addresses ?: throw e
        }
    }

    /** A connection problem (timeout, refused, TLS) somewhere in [e], as opposed to a DNS answer. */
    private fun isNetworkFailure(e: Throwable): Boolean =
        (e is java.io.IOException && e !is UnknownHostException) ||
            e.suppressed.any(::isNetworkFailure) || (e.cause?.let(::isNetworkFailure) ?: false)

    private fun isLocal(host: String): Boolean =
        host == "localhost" || '.' !in host || ':' in host ||
            host.all { it.isDigit() || it == '.' } ||
            host.endsWith(".local") || host.endsWith(".lan") || host.endsWith(".home") ||
            host.endsWith(".internal") || host.endsWith(".localhost")
}
