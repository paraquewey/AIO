package com.example.vpn.tun

import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method

sealed interface HevNativeAvailability {
    data object Available : HevNativeAvailability
    data class Unavailable(
        val reason: String,
        val cause: Throwable? = null
    ) : HevNativeAvailability
}

sealed interface HevStartOutcome {
    data object CompletedCleanly : HevStartOutcome
    data class Failed(
        val reason: String,
        val enteredNativeLoop: Boolean,
        val cause: Throwable? = null
    ) : HevStartOutcome
}

interface HevTProxyBridge {
    fun probeAvailability(): HevNativeAvailability
    fun hasRunningProbe(): Boolean
    fun isRunning(): Boolean?
    fun startService(configPath: String, fd: Int): HevStartOutcome
    fun stopService(): Boolean
}

/**
 * Reflective defensive bridge to heiher/hev-socks5-tunnel (`hev.htproxy.TProxyService`).
 * Allows clean compilation when `app/libs/hev-socks5-tunnel.aar` is absent and traps all
 * ClassNotFoundException / ExceptionInInitializerError / LinkageError / UnsatisfiedLinkError cases.
 */
object HevReflectiveBridge : HevTProxyBridge {
    private const val TPROXY_CLASS_NAME = "hev.htproxy.TProxyService"

    @Volatile
    private var cachedResolution: ResolvedBindings? = null

    private data class ResolvedBindings(
        val availability: HevNativeAvailability,
        val startMethod: Method? = null,
        val stopMethod: Method? = null,
        val isRunningMethod: Method? = null,
        val getStatsMethod: Method? = null
    )

    override fun probeAvailability(): HevNativeAvailability = resolveBindings().availability

    override fun hasRunningProbe(): Boolean = resolveBindings().isRunningMethod != null

    override fun isRunning(): Boolean? {
        val bindings = resolveBindings()
        val method = bindings.isRunningMethod ?: return null
        return runCatching {
            when (val res = method.invoke(null)) {
                is Boolean -> res
                is Number -> res.toInt() != 0
                null -> null
                else -> null
            }
        }.getOrNull()
    }

    override fun startService(configPath: String, fd: Int): HevStartOutcome {
        val bindings = resolveBindings()
        if (bindings.availability !is HevNativeAvailability.Available || bindings.startMethod == null) {
            val reason = (bindings.availability as? HevNativeAvailability.Unavailable)?.reason
                ?: "TProxyStartService no disponible"
            return HevStartOutcome.Failed(reason = reason, enteredNativeLoop = false)
        }

        return try {
            val result = bindings.startMethod.invoke(null, configPath, fd)
            when (result) {
                null -> HevStartOutcome.CompletedCleanly
                is Boolean -> if (result) {
                    HevStartOutcome.CompletedCleanly
                } else {
                    HevStartOutcome.Failed(
                        reason = "TProxyStartService devolvió false",
                        enteredNativeLoop = true
                    )
                }
                is Number -> if (result.toInt() == 0) {
                    HevStartOutcome.CompletedCleanly
                } else {
                    HevStartOutcome.Failed(
                        reason = "TProxyStartService devolvió código ${result.toInt()}",
                        enteredNativeLoop = true
                    )
                }
                else -> HevStartOutcome.CompletedCleanly
            }
        } catch (ite: InvocationTargetException) {
            val target = ite.targetException ?: ite
            HevStartOutcome.Failed(
                reason = "Excepción nativa en TProxyStartService: ${target.message ?: target.javaClass.simpleName}",
                enteredNativeLoop = target !is UnsatisfiedLinkError && target !is LinkageError,
                cause = target
            )
        } catch (err: LinkageError) {
            HevStartOutcome.Failed(
                reason = "Error de enlace JNI en TProxyStartService: ${err.message ?: err.javaClass.simpleName}",
                enteredNativeLoop = false,
                cause = err
            )
        } catch (t: Throwable) {
            HevStartOutcome.Failed(
                reason = "Fallo invocando TProxyStartService: ${t.message ?: t.javaClass.simpleName}",
                enteredNativeLoop = false,
                cause = t
            )
        }
    }

    override fun stopService(): Boolean {
        val bindings = resolveBindings()
        val method = bindings.stopMethod ?: return false
        return runCatching {
            when (val res = method.invoke(null)) {
                null -> true
                is Boolean -> res
                is Number -> res.toInt() == 0
                else -> true
            }
        }.getOrDefault(false)
    }

    private fun resolveBindings(): ResolvedBindings {
        cachedResolution?.let { return it }
        synchronized(this) {
            cachedResolution?.let { return it }
            val resolved = loadBindingsInternal()
            cachedResolution = resolved
            return resolved
        }
    }

    private fun loadBindingsInternal(): ResolvedBindings {
        val clazz = try {
            // initialize = true forces static { System.loadLibrary(...) } inside our guarded try/catch.
            Class.forName(TPROXY_CLASS_NAME, true, HevReflectiveBridge::class.java.classLoader)
        } catch (e: ClassNotFoundException) {
            return ResolvedBindings(
                HevNativeAvailability.Unavailable(
                    "AAR hev-socks5-tunnel no empaquetado ($TPROXY_CLASS_NAME ausente)",
                    e
                )
            )
        } catch (e: ExceptionInInitializerError) {
            val root = e.exception ?: e
            return ResolvedBindings(
                HevNativeAvailability.Unavailable(
                    "Fallo inicializando librería nativa Hev (${root.javaClass.simpleName}: ${root.message})",
                    root
                )
            )
        } catch (e: UnsatisfiedLinkError) {
            return ResolvedBindings(
                HevNativeAvailability.Unavailable(
                    "Librería JNI libhev-socks5-tunnel.so no compatible o ausente (${e.message})",
                    e
                )
            )
        } catch (e: LinkageError) {
            return ResolvedBindings(
                HevNativeAvailability.Unavailable(
                    "Error de enlace nativo Hev (${e.javaClass.simpleName}: ${e.message})",
                    e
                )
            )
        } catch (t: Throwable) {
            return ResolvedBindings(
                HevNativeAvailability.Unavailable(
                    "No se pudo cargar Hev (${t.javaClass.simpleName}: ${t.message})",
                    t
                )
            )
        }

        val startMethod = runCatching {
            clazz.getDeclaredMethod("TProxyStartService", String::class.java, Int::class.javaPrimitiveType)
                .apply { isAccessible = true }
        }.getOrNull()

        val stopMethod = runCatching {
            clazz.getDeclaredMethod("TProxyStopService")
                .apply { isAccessible = true }
        }.getOrNull()

        if (startMethod == null || stopMethod == null) {
            return ResolvedBindings(
                HevNativeAvailability.Unavailable(
                    "Firmas JNI requeridas (TProxyStartService / TProxyStopService) no encontradas en $TPROXY_CLASS_NAME"
                )
            )
        }

        val isRunningMethod = runCatching {
            clazz.getDeclaredMethod("TProxyIsRunning").apply { isAccessible = true }
        }.getOrNull()

        val getStatsMethod = runCatching {
            clazz.getDeclaredMethod("TProxyGetStats").apply { isAccessible = true }
        }.getOrNull()

        return ResolvedBindings(
            availability = HevNativeAvailability.Available,
            startMethod = startMethod,
            stopMethod = stopMethod,
            isRunningMethod = isRunningMethod,
            getStatsMethod = getStatsMethod
        )
    }
}
