package com.tyust.course.academic.plugin

import java.io.IOException
import java.io.InterruptedIOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ProtocolException
import java.net.Proxy
import java.net.SocketTimeoutException
import java.security.cert.CertificateException
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import okhttp3.Call
import okhttp3.Connection
import okhttp3.Dns
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Protocol
import okhttp3.Response
import okio.BufferedSink
import okio.Timeout

/**
 * Shared DNS wrapper that preserves a single [Dns] identity across retries (so OkHttp's
 * [okhttp3.ConnectionPool] can reuse connections opened on fallback attempts) and demotes
 * recently failed addresses (for example, broken IPv6 endpoints) for subsequent requests.
 */
internal class PluginFallbackDns(
    private val delegate: Dns = Dns.SYSTEM,
    private val clockNanos: () -> Long = System::nanoTime,
    private val failureTtlNanos: Long = TimeUnit.MINUTES.toNanos(5),
) : Dns {
    private val lock = Any()
    private val failed = object : LinkedHashMap<String, MutableMap<InetAddress, Long>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, MutableMap<InetAddress, Long>>?) = size > 64
    }
    private val override = ThreadLocal<Pair<String, List<InetAddress>>?>()

    override fun lookup(hostname: String): List<InetAddress> {
        val activeOverride = override.get()
        if (activeOverride != null && activeOverride.first == hostname) {
            return activeOverride.second
        }
        val resolved = delegate.lookup(hostname)
        if (resolved.size <= 1) return resolved
        val bad = synchronized(lock) {
            val map = failed[hostname] ?: return resolved
            val now = clockNanos()
            val iterator = map.entries.iterator()
            while (iterator.hasNext()) {
                if (now - iterator.next().value >= failureTtlNanos) iterator.remove()
            }
            if (map.isEmpty()) {
                failed.remove(hostname)
                return resolved
            }
            map.keys.toSet()
        }
        val (deprioritized, healthy) = resolved.partition { it in bad }
        return if (healthy.isEmpty() || deprioritized.isEmpty()) resolved else healthy + deprioritized
    }

    fun markFailed(hostname: String, address: InetAddress) = synchronized(lock) {
        val now = clockNanos()
        val map = failed.getOrPut(hostname) { mutableMapOf() }
        map[address] = now
    }

    fun markSucceeded(hostname: String, address: InetAddress) = synchronized(lock) {
        val map = failed[hostname] ?: return@synchronized
        map.remove(address)
        if (map.isEmpty()) failed.remove(hostname)
    }

    fun <T> withOverride(hostname: String, addresses: List<InetAddress>, block: () -> T): T {
        val previous = override.get()
        override.set(hostname to addresses)
        try {
            return block()
        } finally {
            if (previous == null) override.remove() else override.set(previous)
        }
    }
}

/**
 * OkHttp is configured with `retryOnConnectionFailure(false)` because plugin mutations must not be
 * replayed once the request has been sent. This wrapper only retries connection establishment:
 * a failed address is only followed by the next one if the request headers were never started.
 */
internal class PluginConnectFallbackCall(
    private val baseClient: OkHttpClient,
    private val baseListener: EventListener,
    private val request: Request,
    private val maxAttempts: Int,
    private val handshakeTimeoutMillis: Long = 0L,
) : Call {
    private val lock = Any()
    private var executed = false
    @Volatile
    private var canceled = false
    private var activeCall: Call? = null
    private val callTimeout = Timeout()
        .timeout(baseClient.callTimeoutMillis.toLong(), TimeUnit.MILLISECONDS)

    init {
        require(maxAttempts > 0)
        require(!baseClient.retryOnConnectionFailure)
    }

    override fun request(): Request = request

    override fun execute(): Response {
        synchronized(lock) {
            check(!executed) { "Already Executed" }
            executed = true
            if (canceled) throw IOException("Canceled")
        }

        val deadline = deadlineAtStart()
        // OkHttp may follow a 503 Retry-After: 0 even with connection retries disabled.
        val wireRequest = request.body?.let { body ->
            request.newBuilder().method(request.method, object : RequestBody() {
                override fun contentType() = body.contentType()
                override fun contentLength() = body.contentLength()
                override fun isDuplex() = body.isDuplex()
                override fun isOneShot() = true
                override fun writeTo(sink: BufferedSink) = body.writeTo(sink)
            }).build()
        } ?: request
        val fallbackDns = baseClient.dns as? PluginFallbackDns
        val attempted = mutableSetOf<InetAddress>()
        var addresses = emptyList<InetAddress>()
        for (attempt in 0 until maxAttempts) {
            requireTimeRemaining(deadline)
            val tracker = Tracker(deadline)
            val builder = baseClient.newBuilder().eventListener(tracker)
            builder.addNetworkInterceptor { chain ->
                // Bodyless requests may be mutations too. Block native follow-ups before send,
                // and reject calls whose pre-send handshake timer already fired.
                synchronized(tracker.handshakeLock) {
                    if (tracker.handshakeTimedOut) throw SocketTimeoutException("Connect/TLS handshake timed out")
                    if (tracker.requestSent) throw ProtocolException("Plugin HTTP requests cannot be replayed")
                    tracker.markHeadersPending()
                }
                chain.proceed(chain.request())
            }
            if (attempt > 0 && fallbackDns == null) {
                builder.dns(RemainingDns(request.url.host, addresses, baseClient.dns))
            }
            val attemptClient = builder.build()
            val call = attemptClient.newCall(wireRequest)
            // The native timeout stays active through response-body consumption.
            call.timeout().clearTimeout().clearDeadline()
            if (deadline != null) call.timeout().deadlineNanoTime(deadline)
            val cancelNow = synchronized(lock) {
                activeCall = call
                canceled
            }
            if (cancelNow) call.cancel()
            try {
                val response = if (attempt > 0 && fallbackDns != null) {
                    fallbackDns.withOverride(request.url.host, addresses) { call.execute() }
                } else {
                    call.execute()
                }
                tracker.cancelHandshakeTimer()
                tracker.connectedAddress?.let { fallbackDns?.markSucceeded(request.url.host, it) }
                return response
            } catch (e: IOException) {
                tracker.cancelHandshakeTimer()
                release(call)
                val timedOutBeforeSend = tracker.handshakeTimedOut && !tracker.requestSent
                val failed = tracker.failedAddress ?: if (timedOutBeforeSend) tracker.currentAddress else null
                val callerCancelled = canceled || (!timedOutBeforeSend && call.isCanceled())
                if (callerCancelled || tracker.requestSent || failed == null ||
                    (!timedOutBeforeSend && !recoverable(e)) || attempt + 1 == maxAttempts) {
                    if (timedOutBeforeSend && !canceled) throw SocketTimeoutException("Connect/TLS handshake timed out")
                    throw e
                }
                fallbackDns?.markFailed(request.url.host, failed)
                if (attempt == 0) addresses = tracker.addresses.distinct()
                attempted += failed
                addresses = addresses.filterNot { it in attempted }
                if (addresses.isEmpty()) {
                    if (timedOutBeforeSend && !canceled) throw SocketTimeoutException("Connect/TLS handshake timed out")
                    throw e
                }
            }
        }
        error("No connection attempt made")
    }

    private fun deadlineAtStart(): Long? {
        val now = System.nanoTime()
        val duration = callTimeout.timeoutNanos()
        val relativeDeadline = if (duration == 0L) null else now + duration
        if (!callTimeout.hasDeadline()) return relativeDeadline
        val explicitDeadline = callTimeout.deadlineNanoTime()
        return if (relativeDeadline == null || explicitDeadline - now < relativeDeadline - now)
            explicitDeadline else relativeDeadline
    }

    private fun requireTimeRemaining(deadline: Long?) {
        if (canceled) throw IOException("Canceled")
        if (deadline != null && deadline - System.nanoTime() <= 0) {
            // No native watchdog is active between attempts; preserve timeout cancellation here.
            cancel()
            throw InterruptedIOException("timeout")
        }
        callTimeout.throwIfReached()
    }

    private fun release(call: Call) {
        synchronized(lock) {
            if (activeCall === call) activeCall = null
        }
    }

    private fun recoverable(e: IOException): Boolean = when (e) {
        is ProtocolException -> false
        is InterruptedIOException -> e is SocketTimeoutException
        is SSLHandshakeException -> e.cause !is CertificateException
        is SSLPeerUnverifiedException -> false
        else -> true
    }

    override fun enqueue(responseCallback: okhttp3.Callback) {
        throw UnsupportedOperationException("Plugin HTTP calls execute synchronously")
    }

    override fun cancel() {
        val call = synchronized(lock) {
            canceled = true
            activeCall
        }
        call?.cancel()
    }

    override fun isExecuted(): Boolean = synchronized(lock) { executed }

    override fun isCanceled(): Boolean = synchronized(lock) { canceled }

    override fun timeout(): Timeout = callTimeout

    override fun clone(): Call = PluginConnectFallbackCall(baseClient, baseListener, request, maxAttempts, handshakeTimeoutMillis)

    private inner class Tracker(private val callDeadline: Long?) : EventListener() {
        val handshakeLock = Any()
        var addresses = emptyList<InetAddress>()
            private set
        var currentAddress: InetAddress? = null
            private set
        var connectedAddress: InetAddress? = null
            private set
        var failedAddress: InetAddress? = null
            private set
        @Volatile
        var requestSent = false
            private set
        @Volatile
        var handshakeTimedOut = false
            private set
        private var headersPending = false
        private var handshakeTask: ScheduledFuture<*>? = null

        fun markHeadersPending() {
            headersPending = true
            handshakeTask?.cancel(false)
            handshakeTask = null
        }

        fun cancelHandshakeTimer() {
            synchronized(handshakeLock) {
                handshakeTask?.cancel(false)
                handshakeTask = null
            }
        }

        private fun armHandshakeTimer(call: Call) {
            if (handshakeTimeoutMillis <= 0L) return
            val delayMillis = if (callDeadline == null) handshakeTimeoutMillis else {
                val remaining = TimeUnit.NANOSECONDS.toMillis(callDeadline - System.nanoTime())
                if (remaining <= 0L) return
                minOf(handshakeTimeoutMillis, remaining)
            }
            synchronized(handshakeLock) {
                if (requestSent || headersPending || handshakeTimedOut || canceled) return
                handshakeTask?.cancel(false)
                handshakeTask = handshakeScheduler.schedule({
                    val shouldCancel = synchronized(handshakeLock) {
                        if (requestSent || headersPending || canceled) false
                        else {
                            handshakeTimedOut = true
                            true
                        }
                    }
                    if (shouldCancel) {
                        val active = synchronized(lock) { activeCall }
                        if (active === call) call.cancel()
                    }
                }, delayMillis, TimeUnit.MILLISECONDS)
            }
        }

        override fun callStart(call: Call) = baseListener.callStart(call)
        override fun dnsStart(call: Call, domainName: String) = baseListener.dnsStart(call, domainName)
        override fun dnsEnd(call: Call, domainName: String, inetAddressList: List<InetAddress>) {
            if (domainName == request.url.host) {
                addresses = inetAddressList.toList()
                if (addresses.distinct().size > 1) armHandshakeTimer(call)
            }
            baseListener.dnsEnd(call, domainName, inetAddressList)
        }
        override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
            if (proxy.type() == Proxy.Type.DIRECT) currentAddress = inetSocketAddress.address
            baseListener.connectStart(call, inetSocketAddress, proxy)
        }
        override fun connectFailed(
            call: Call,
            inetSocketAddress: InetSocketAddress,
            proxy: Proxy,
            protocol: Protocol?,
            ioe: IOException,
        ) {
            // Proxy routing and authentication remain under OkHttp's original no-retry policy.
            if (proxy.type() == Proxy.Type.DIRECT) failedAddress = inetSocketAddress.address
            baseListener.connectFailed(call, inetSocketAddress, proxy, protocol, ioe)
        }
        override fun secureConnectStart(call: Call) = baseListener.secureConnectStart(call)
        override fun secureConnectEnd(call: Call, handshake: okhttp3.Handshake?) =
            baseListener.secureConnectEnd(call, handshake)
        override fun connectionAcquired(call: Call, connection: Connection) {
            if (connection.route().proxy.type() == Proxy.Type.DIRECT) {
                connectedAddress = connection.route().socketAddress.address
            }
            baseListener.connectionAcquired(call, connection)
        }
        override fun requestHeadersStart(call: Call) {
            synchronized(handshakeLock) {
                requestSent = true
                handshakeTask?.cancel(false)
                handshakeTask = null
            }
            baseListener.requestHeadersStart(call)
        }
        override fun responseHeadersStart(call: Call) = baseListener.responseHeadersStart(call)
        override fun responseHeadersEnd(call: Call, response: Response) =
            baseListener.responseHeadersEnd(call, response)
        override fun responseBodyEnd(call: Call, byteCount: Long) =
            baseListener.responseBodyEnd(call, byteCount)
        override fun canceled(call: Call) {
            if (handshakeTimedOut) return
            canceled = true
            baseListener.canceled(call)
        }
        override fun callEnd(call: Call) {
            cancelHandshakeTimer()
            release(call)
            baseListener.callEnd(call)
        }
        override fun callFailed(call: Call, ioe: IOException) {
            cancelHandshakeTimer()
            release(call)
            baseListener.callFailed(call, ioe)
        }
    }

    private data class RemainingDns(
        val hostname: String,
        val addresses: List<InetAddress>,
        val delegate: Dns,
    ) : Dns {
        override fun lookup(hostname: String): List<InetAddress> =
            if (hostname == this.hostname) addresses else delegate.lookup(hostname)
    }

    private companion object {
        val handshakeScheduler = Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "PluginHandshakeWatchdog").apply { isDaemon = true }
        }
    }
}

internal object PluginConnectFallback {
    const val MAX_ATTEMPTS = 4
    const val HANDSHAKE_TIMEOUT_MILLIS = 8_000L
}
