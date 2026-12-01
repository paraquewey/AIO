package com.example.engines.adapter

import com.example.core.logger.AppLogger
import com.example.vpn.tun.DnsManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

enum class TransportHealthState {
    ACTIVE,
    RECONNECTING,
    STOPPED
}

enum class TransportDropCause {
    EXPLICIT_EOF,
    CONNECTION_RESET,
    KEEPALIVE_TIMEOUT,
    SOCKET_EXCEPTION,
    AUTH_OR_PROTOCOL_FAILURE,
    MANUAL_DISCONNECT,
    NETWORK_LOST,
    UNKNOWN
}

class TransportReconnectingException(message: String) : IOException(message)

data class TransportGeneration(
    val epoch: Long,
    val state: TransportHealthState,
    val engine: TunnelEngine?,
    val dnsConfig: DnsManager.ResolvedDnsConfig?
)

interface TransportLease : Closeable {
    val generation: TransportGeneration
    val engine: TunnelEngine
    override fun close()
}

/**
 * Thread-safe versioned transport coordinator managing generation epochs and
 * atomic resource leases bound to the lifecycle of streams, DNS sessions, and proxies.
 */
class TunnelTransportHolder(
    initialEpoch: Long = 0L
) {
    private val generationRef = AtomicReference(
        TransportGeneration(
            epoch = initialEpoch,
            state = TransportHealthState.STOPPED,
            engine = null,
            dnsConfig = null
        )
    )

    private val leaseIdCounter = AtomicLong(1L)
    private val activeLeases = ConcurrentHashMap<Long, TransportLeaseImpl>()

    val currentEpoch: Long
        get() = generationRef.get().epoch

    val currentState: TransportHealthState
        get() = generationRef.get().state

    val currentEngine: TunnelEngine?
        get() = generationRef.get().engine

    val currentDnsConfig: DnsManager.ResolvedDnsConfig?
        get() = generationRef.get().dnsConfig

    val activeLeaseCount: Int
        get() = activeLeases.size

    fun activate(
        newEngine: TunnelEngine,
        newEpoch: Long,
        newDnsConfig: DnsManager.ResolvedDnsConfig?
    ): TransportGeneration {
        val nextGen = TransportGeneration(
            epoch = newEpoch,
            state = TransportHealthState.ACTIVE,
            engine = newEngine,
            dnsConfig = newDnsConfig
        )
        generationRef.set(nextGen)
        AppLogger.info(TAG, "TRANSPORT_ACTIVATED epoch=$newEpoch engine=${newEngine.engineName}")
        return nextGen
    }

    /**
     * Atomically acquires a lease linked to the lifecycle of an active resource.
     * Returns null if state is not ACTIVE, preventing new allocations during reconnection.
     */
    fun tryAcquireLease(): TransportLease? {
        while (true) {
            val gen = generationRef.get()
            if (gen.state != TransportHealthState.ACTIVE || gen.engine == null) {
                return null
            }
            val leaseId = leaseIdCounter.getAndIncrement()
            val lease = TransportLeaseImpl(leaseId, gen)
            activeLeases[leaseId] = lease

            // Double check that generation state didn't change mid-acquisition
            val currentGen = generationRef.get()
            if (currentGen.epoch != gen.epoch || currentGen.state != TransportHealthState.ACTIVE) {
                activeLeases.remove(leaseId)
                lease.markReleased()
                return null
            }
            return lease
        }
    }

    suspend fun openTcpTunnel(targetHost: String, targetPort: Int): TunnelStream {
        val lease = tryAcquireLease()
            ?: throw TransportReconnectingException("Transporte no activo o en reconexión (epoch=$currentEpoch, state=$currentState)")
        return try {
            val rawStream = lease.engine.openTcpTunnel(targetHost, targetPort)
            LeasedTunnelStream(rawStream, lease)
        } catch (t: Throwable) {
            lease.close()
            throw t
        }
    }

    suspend fun openControlTcpTunnel(targetHost: String, targetPort: Int): TunnelStream {
        val lease = tryAcquireLease()
            ?: throw TransportReconnectingException("Transporte no activo o en reconexión (epoch=$currentEpoch, state=$currentState)")
        return try {
            val rawStream = if (lease.engine is com.example.engines.ssh.SshTunnelEngine) {
                (lease.engine as com.example.engines.ssh.SshTunnelEngine).openControlTcpTunnel(targetHost, targetPort)
            } else {
                lease.engine.openTcpTunnel(targetHost, targetPort)
            }
            LeasedTunnelStream(rawStream, lease)
        } catch (t: Throwable) {
            lease.close()
            throw t
        }
    }

    /**
     * Marks the transport as RECONNECTING and waits up to [timeoutMs] (capped at 300ms)
     * for in-flight resource leases to drain. If any remain after the timeout,
     * they are forcefully marked/closed.
     */
    suspend fun markReconnecting(newEpoch: Long, timeoutMs: Long = 300L): Int = withContext(Dispatchers.IO) {
        val effectiveTimeout = timeoutMs.coerceIn(50L, 300L)
        val oldGen = generationRef.getAndUpdate { current ->
            TransportGeneration(
                epoch = newEpoch,
                state = TransportHealthState.RECONNECTING,
                engine = current.engine,
                dnsConfig = current.dnsConfig
            )
        }
        AppLogger.info(TAG, "TRANSPORT_MARK_RECONNECTING oldEpoch=${oldGen.epoch} newEpoch=$newEpoch activeLeases=${activeLeases.size}")

        val start = System.currentTimeMillis()
        var remainingLeases = activeLeases.size
        while (remainingLeases > 0 && (System.currentTimeMillis() - start) < effectiveTimeout) {
            delay(20L)
            remainingLeases = activeLeases.size
        }

        if (remainingLeases > 0) {
            AppLogger.warn(TAG, "Drenaje de leases acotado agotado ($remainingLeases leases pendientes tras ${effectiveTimeout}ms); forzando liberación.")
            val snapshot = activeLeases.values.toList()
            snapshot.forEach { lease ->
                lease.close()
            }
            activeLeases.clear()
        }
        remainingLeases
    }

    fun markStopped(epoch: Long) {
        generationRef.updateAndGet { current ->
            TransportGeneration(
                epoch = epoch,
                state = TransportHealthState.STOPPED,
                engine = null,
                dnsConfig = null
            )
        }
        val snapshot = activeLeases.values.toList()
        activeLeases.clear()
        snapshot.forEach { it.close() }
        AppLogger.info(TAG, "TRANSPORT_STOPPED epoch=$epoch")
    }

    private inner class TransportLeaseImpl(
        val leaseId: Long,
        override val generation: TransportGeneration
    ) : TransportLease {
        override val engine: TunnelEngine = generation.engine!!
        private val released = AtomicBoolean(false)

        fun markReleased() {
            released.set(true)
        }

        override fun close() {
            if (released.compareAndSet(false, true)) {
                activeLeases.remove(leaseId)
            }
        }
    }

    private class LeasedTunnelStream(
        private val delegate: TunnelStream,
        private val lease: TransportLease
    ) : TunnelStream {
        override val inputStream: InputStream = delegate.inputStream
        override val outputStream: OutputStream = delegate.outputStream

        override fun halfCloseOutput() {
            delegate.halfCloseOutput()
        }

        override fun close() {
            try {
                delegate.close()
            } finally {
                lease.close()
            }
        }
    }

    companion object {
        private const val TAG = "TunnelTransportHolder"
    }
}
