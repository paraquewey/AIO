package com.example.engines.adapter

import android.os.SystemClock
import com.example.core.logger.AppLogger
import com.example.vpn.tun.DnsManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

object MonotonicClock {
    fun elapsedRealtimeMs(): Long = try {
        SystemClock.elapsedRealtime()
    } catch (_: Throwable) {
        System.nanoTime() / 1_000_000L
    }
}

enum class TransportHealthState {
    ACTIVE,
    RECONNECTING,
    STOPPED
}

enum class TransportDropCause {
    EXPLICIT_EOF,
    PRIMARY_SESSION_CLOSED,
    JUMP_SESSION_CLOSED,
    CONNECTION_RESET,
    KEEPALIVE_TIMEOUT,
    SOCKET_EXCEPTION,
    IO_EXCEPTION,
    AUTH_OR_PROTOCOL_FAILURE,
    MANUAL_DISCONNECT,
    NETWORK_LOST,
    TRAFFIC_STALL_TIMEOUT,
    UNKNOWN
}

class TransportReconnectingException(message: String) : IOException(message)

data class TransportGeneration(
    val epoch: Long,
    val state: TransportHealthState,
    val engine: TunnelEngine?,
    val dnsConfig: DnsManager.ResolvedDnsConfig?,
    val activatedAtElapsedMs: Long = 0L
)

interface TransportLease : Closeable {
    val generation: TransportGeneration
    val engine: TunnelEngine
    val isClosed: Boolean
    fun attachResource(resource: Closeable)
    fun attachCancelable(onCancel: () -> Unit)
    override fun close()
}

/**
 * Thread-safe versioned transport coordinator managing generation epochs and
 * atomic resource leases bound to the lifecycle of streams, DNS sessions, and proxies.
 */
class TunnelTransportHolder(
    initialEpoch: Long = 0L,
    private val clockMs: () -> Long = { MonotonicClock.elapsedRealtimeMs() }
) {
    private class GenerationSlot(
        val generation: TransportGeneration
    ) {
        val active = AtomicBoolean(generation.state == TransportHealthState.ACTIVE)
        val leases = ConcurrentHashMap<Long, TransportLeaseImpl>()
        val drainedSignal = CompletableDeferred<Unit>()
    }

    private val stateLock = Any()
    @Volatile
    private var currentSlot = GenerationSlot(
        TransportGeneration(
            epoch = initialEpoch,
            state = TransportHealthState.STOPPED,
            engine = null,
            dnsConfig = null,
            activatedAtElapsedMs = clockMs()
        )
    )

    private val leaseIdCounter = AtomicLong(1L)
    private val totalActiveLeases = AtomicInteger(0)

    val currentEpoch: Long
        get() = currentSlot.generation.epoch

    val currentState: TransportHealthState
        get() = currentSlot.generation.state

    val currentEngine: TunnelEngine?
        get() = currentSlot.generation.engine

    val currentDnsConfig: DnsManager.ResolvedDnsConfig?
        get() = currentSlot.generation.dnsConfig

    val activeLeaseCount: Int
        get() = totalActiveLeases.get().coerceAtLeast(0)

    fun activeGeneration(): TransportGeneration = currentSlot.generation

    fun isEpochActive(epoch: Long): Boolean {
        val slot = currentSlot
        return slot.active.get() &&
            slot.generation.epoch == epoch &&
            slot.generation.state == TransportHealthState.ACTIVE
    }

    fun activate(
        newEngine: TunnelEngine,
        newEpoch: Long,
        newDnsConfig: DnsManager.ResolvedDnsConfig?
    ): TransportGeneration {
        val nextGen = TransportGeneration(
            epoch = newEpoch,
            state = TransportHealthState.ACTIVE,
            engine = newEngine,
            dnsConfig = newDnsConfig,
            activatedAtElapsedMs = clockMs()
        )
        val prevSlot: GenerationSlot
        synchronized(stateLock) {
            prevSlot = currentSlot
            prevSlot.active.set(false)
            currentSlot = GenerationSlot(nextGen)
        }
        if (prevSlot.leases.isEmpty()) {
            prevSlot.drainedSignal.complete(Unit)
        }
        AppLogger.info(TAG, "TRANSPORT_ACTIVATED epoch=$newEpoch engine=${newEngine.engineName}")
        return nextGen
    }

    /**
     * Atomically checks generation state and registers a lease bound to the lifetime
     * of the caller's resource. Returns null immediately if not ACTIVE.
     */
    fun tryAcquireLease(): TransportLease? {
        synchronized(stateLock) {
            val slot = currentSlot
            if (!slot.active.get() ||
                slot.generation.state != TransportHealthState.ACTIVE ||
                slot.generation.engine == null
            ) {
                return null
            }
            val leaseId = leaseIdCounter.getAndIncrement()
            val lease = TransportLeaseImpl(leaseId, slot)
            slot.leases[leaseId] = lease
            totalActiveLeases.incrementAndGet()
            return lease
        }
    }

    suspend fun openTcpTunnel(targetHost: String, targetPort: Int): TunnelStream {
        val lease = tryAcquireLease()
            ?: throw TransportReconnectingException(
                "Transporte no activo o en reconexión (epoch=$currentEpoch, state=$currentState)"
            )
        return try {
            val rawStream = lease.engine.openTcpTunnel(targetHost, targetPort)
            if (lease.isClosed || !isEpochActive(lease.generation.epoch)) {
                runCatching { rawStream.close() }
                lease.close()
                throw TransportReconnectingException(
                    "Generación ${lease.generation.epoch} invalidada durante apertura TCP hacia $targetHost:$targetPort"
                )
            }
            LeasedTunnelStream(rawStream, lease)
        } catch (t: Throwable) {
            lease.close()
            throw t
        }
    }

    suspend fun openControlTcpTunnel(
        targetHost: String,
        targetPort: Int,
        timeoutOverrideMs: Int? = null
    ): TunnelStream {
        val lease = tryAcquireLease()
            ?: throw TransportReconnectingException(
                "Transporte no activo o en reconexión (epoch=$currentEpoch, state=$currentState)"
            )
        return try {
            val rawStream = if (lease.engine is com.example.engines.ssh.SshTunnelEngine) {
                (lease.engine as com.example.engines.ssh.SshTunnelEngine)
                    .openControlTcpTunnel(targetHost, targetPort, timeoutOverrideMs)
            } else {
                lease.engine.openTcpTunnel(targetHost, targetPort)
            }
            if (lease.isClosed || !isEpochActive(lease.generation.epoch)) {
                runCatching { rawStream.close() }
                lease.close()
                throw TransportReconnectingException(
                    "Generación ${lease.generation.epoch} invalidada durante apertura control hacia $targetHost:$targetPort"
                )
            }
            LeasedTunnelStream(rawStream, lease)
        } catch (t: Throwable) {
            lease.close()
            throw t
        }
    }

    /**
     * Atomically transitions the holder to RECONNECTING on [newEpoch], blocks new leases,
     * waits up to [timeoutMs] (capped at 300ms) for natural lease release on the previous generation,
     * and forcibly closes any remaining bound resources if the drain budget expires.
     *
     * @return the count of leases that had to be force-closed after the drain deadline (0 if drained naturally).
     */
    suspend fun markReconnecting(
        newEpoch: Long,
        timeoutMs: Long = 300L,
        onReleaseOldEngine: ((TunnelEngine) -> Unit)? = null
    ): Int = withContext(Dispatchers.IO) {
        val effectiveTimeout = timeoutMs.coerceIn(50L, 300L)
        val oldSlot: GenerationSlot
        synchronized(stateLock) {
            oldSlot = currentSlot
            oldSlot.active.set(false)
            currentSlot = GenerationSlot(
                TransportGeneration(
                    epoch = newEpoch,
                    state = TransportHealthState.RECONNECTING,
                    engine = null,
                    dnsConfig = oldSlot.generation.dnsConfig,
                    activatedAtElapsedMs = clockMs()
                )
            )
            if (oldSlot.leases.isEmpty()) {
                oldSlot.drainedSignal.complete(Unit)
            }
        }
        AppLogger.info(
            TAG,
            "TRANSPORT_MARK_RECONNECTING oldEpoch=${oldSlot.generation.epoch} newEpoch=$newEpoch activeLeases=${oldSlot.leases.size}"
        )

        if (oldSlot.leases.isNotEmpty()) {
            withTimeoutOrNull(effectiveTimeout) {
                oldSlot.drainedSignal.await()
            }
        }

        val remainingSnapshot = oldSlot.leases.values.toList()
        val forcedCount = remainingSnapshot.size
        if (forcedCount > 0) {
            AppLogger.warn(
                TAG,
                "Drenaje de leases acotado agotado ($forcedCount leases pendientes tras ${effectiveTimeout}ms); cerrando recursos dependientes."
            )
            remainingSnapshot.forEach { lease ->
                runCatching { lease.close() }
            }
        }
        oldSlot.generation.engine?.let { oldEngine ->
            runCatching { onReleaseOldEngine?.invoke(oldEngine) }
        }
        forcedCount
    }

    fun markStopped(
        epoch: Long,
        onReleaseOldEngine: ((TunnelEngine) -> Unit)? = null
    ) {
        val oldSlot: GenerationSlot
        synchronized(stateLock) {
            oldSlot = currentSlot
            oldSlot.active.set(false)
            currentSlot = GenerationSlot(
                TransportGeneration(
                    epoch = epoch,
                    state = TransportHealthState.STOPPED,
                    engine = null,
                    dnsConfig = null,
                    activatedAtElapsedMs = clockMs()
                )
            )
            if (oldSlot.leases.isEmpty()) {
                oldSlot.drainedSignal.complete(Unit)
            }
        }
        val snapshot = oldSlot.leases.values.toList()
        snapshot.forEach { runCatching { it.close() } }
        oldSlot.generation.engine?.let { oldEngine ->
            runCatching { onReleaseOldEngine?.invoke(oldEngine) }
        }
        AppLogger.info(TAG, "TRANSPORT_STOPPED epoch=$epoch forcedLeases=${snapshot.size}")
    }

    private inner class TransportLeaseImpl(
        val leaseId: Long,
        private val slot: GenerationSlot
    ) : TransportLease {
        override val generation: TransportGeneration = slot.generation
        override val engine: TunnelEngine = slot.generation.engine!!
        private val released = AtomicBoolean(false)
        private val resourceLock = Any()
        private val attachedResources = mutableListOf<Closeable>()
        private val cancelCallbacks = mutableListOf<() -> Unit>()

        override val isClosed: Boolean
            get() = released.get()

        override fun attachResource(resource: Closeable) {
            val shouldCloseNow = synchronized(resourceLock) {
                if (released.get()) {
                    true
                } else {
                    attachedResources.add(resource)
                    false
                }
            }
            if (shouldCloseNow) {
                runCatching { resource.close() }
            }
        }

        override fun attachCancelable(onCancel: () -> Unit) {
            val shouldCancelNow = synchronized(resourceLock) {
                if (released.get()) {
                    true
                } else {
                    cancelCallbacks.add(onCancel)
                    false
                }
            }
            if (shouldCancelNow) {
                runCatching { onCancel() }
            }
        }

        override fun close() {
            if (!released.compareAndSet(false, true)) return
            val removed = slot.leases.remove(leaseId)
            if (removed != null) {
                totalActiveLeases.updateAndGet { (it - 1).coerceAtLeast(0) }
            }
            if (!slot.active.get() && slot.leases.isEmpty()) {
                slot.drainedSignal.complete(Unit)
            }
            val resourcesToClose: List<Closeable>
            val callbacksToRun: List<() -> Unit>
            synchronized(resourceLock) {
                resourcesToClose = attachedResources.toList()
                attachedResources.clear()
                callbacksToRun = cancelCallbacks.toList()
                cancelCallbacks.clear()
            }
            callbacksToRun.forEach { cb -> runCatching { cb() } }
            resourcesToClose.forEach { res -> runCatching { res.close() } }
        }
    }

    private class LeasedTunnelStream(
        private val delegate: TunnelStream,
        private val lease: TransportLease
    ) : TunnelStream {
        init {
            lease.attachResource(delegate)
        }

        override val inputStream: InputStream = delegate.inputStream
        override val outputStream: OutputStream = delegate.outputStream

        override fun halfCloseOutput() {
            delegate.halfCloseOutput()
        }

        override fun close() {
            lease.close()
        }
    }

    companion object {
        private const val TAG = "TunnelTransportHolder"
    }
}
