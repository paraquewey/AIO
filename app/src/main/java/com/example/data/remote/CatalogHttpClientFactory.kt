package com.example.data.remote

import com.example.core.logger.AppLogger
import kotlinx.coroutines.delay
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Protocol
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

internal class CatalogHttpClientFactory(
    private val httpClientOverride: OkHttpClient? = null,
    private val socksPortProvider: () -> Int? = { null },
    private val tunnelDnsResolver: ((String) -> List<InetAddress>?)? = null
) {
    private val clientLock = Any()

    @Volatile
    private var cachedSocksPort: Int? = Int.MIN_VALUE

    @Volatile
    private var cachedClient: OkHttpClient? = null

    fun resolveActiveSocksPort(): Int? =
        if (httpClientOverride != null) null else socksPortProvider()?.takeIf { it in 1..65535 }

    fun getClientForCurrentMode(): Pair<OkHttpClient, Int?> {
        httpClientOverride?.let { return it to null }
        val socksPort = resolveActiveSocksPort()
        synchronized(clientLock) {
            val existing = cachedClient
            if (existing != null && cachedSocksPort == socksPort) {
                return existing to socksPort
            }
            val built = buildOkHttpClient(socksPort)
            cachedSocksPort = socksPort
            cachedClient = built
            return built to socksPort
        }
    }

    private fun buildOkHttpClient(socksPort: Int?): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .writeTimeout(WRITE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .connectionPool(ConnectionPool(4, 90, TimeUnit.SECONDS))
            .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            .retryOnConnectionFailure(true)

        if (socksPort != null) {
            builder.proxy(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", socksPort)))
            if (tunnelDnsResolver != null) {
                builder.dns(object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> {
                        return if (isLocalOrNumericHost(hostname)) {
                            Dns.SYSTEM.lookup(hostname)
                        } else {
                            tunnelDnsResolver.invoke(hostname)?.takeIf { it.isNotEmpty() }
                                ?: Dns.SYSTEM.lookup(hostname)
                        }
                    }
                })
            }
        } else {
            builder.proxy(Proxy.NO_PROXY)
        }
        return builder.build()
    }

    suspend fun <T> executeWithRoutingAndRetry(
        tag: String,
        operationLabel: String,
        block: suspend (client: OkHttpClient, activeSocksPort: Int?) -> T
    ): T {
        val (client, socksPort) = getClientForCurrentMode()
        if (socksPort != null) {
            AppLogger.debug(tag, "$operationLabel vía SOCKS5 SSH (127.0.0.1:$socksPort)")
        } else {
            AppLogger.debug(tag, "$operationLabel vía conexión directa (Proxy.NO_PROXY)")
        }

        return try {
            block(client, socksPort)
        } catch (firstErr: IOException) {
            // In pure HTTP mode / disconnected mode (Proxy.NO_PROXY), retry once after 400ms on socket failure
            if (socksPort == null && httpClientOverride == null && isRetryableSocketError(firstErr)) {
                AppLogger.warn(
                    tag,
                    "$operationLabel falló (${firstErr.message ?: firstErr.javaClass.simpleName}); reintentando en ${DIRECT_RETRY_DELAY_MS}ms..."
                )
                delay(DIRECT_RETRY_DELAY_MS)
                val (retryClient, retryPort) = getClientForCurrentMode()
                try {
                    block(retryClient, retryPort)
                } catch (secondErr: IOException) {
                    throw IOException(formatNetworkError(secondErr), secondErr)
                }
            } else {
                throw IOException(formatNetworkError(firstErr), firstErr)
            }
        }
    }

    companion object {
        private const val CONNECT_TIMEOUT_SECONDS = 20L
        private const val READ_TIMEOUT_SECONDS = 30L
        private const val WRITE_TIMEOUT_SECONDS = 30L
        internal const val DIRECT_RETRY_DELAY_MS = 400L

        private fun isLocalOrNumericHost(hostname: String): Boolean {
            val clean = hostname.trim()
            if (clean.equals("localhost", ignoreCase = true) || clean == "127.0.0.1" || clean == "::1") {
                return true
            }
            val ipv4Parts = clean.split('.')
            if (ipv4Parts.size == 4 && ipv4Parts.all { part -> part.toIntOrNull()?.let { it in 0..255 } == true }) {
                return true
            }
            return clean.contains(':')
        }

        private fun isRetryableSocketError(err: IOException): Boolean {
            val msg = err.message.orEmpty().lowercase()
            return err is SocketTimeoutException ||
                err is SSLException ||
                msg.contains("reset") ||
                msg.contains("closed") ||
                msg.contains("eof") ||
                msg.contains("broken pipe") ||
                msg.contains("abort") ||
                err !is UnknownHostException
        }

        fun formatNetworkError(err: Throwable): String {
            val msg = err.message.orEmpty()
            val lower = msg.lowercase()
            return when {
                err is UnknownHostException -> "No se pudo resolver el dominio (${err.message ?: "DNS"})."
                err is SocketTimeoutException || lower.contains("timeout") -> "Tiempo de espera agotado al conectar con GitHub."
                lower.contains("connection reset") -> "Conexión reiniciada (Connection reset)."
                lower.contains("socket closed") || lower.contains("broken pipe") -> "El socket se cerró durante la transferencia."
                msg.isNotBlank() -> msg
                else -> err.javaClass.simpleName
            }
        }
    }
}
