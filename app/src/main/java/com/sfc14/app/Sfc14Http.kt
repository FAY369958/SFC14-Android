package com.sfc14.app

import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import java.net.SocketTimeoutException
import java.net.URL
import javax.net.ssl.SSLException

/**
 * Shared, diagnosable HTTP transport for official Sporttery sources.
 * Retries transient failures only; never disguises an HTTP or parsing error.
 */
internal object Sfc14Http {
    fun getText(
        address: String,
        accept: String,
        userAgent: String,
        connectTimeoutMs: Int = 15_000,
        readTimeoutMs: Int = 20_000,
        requireOfficialSportteryHost: Boolean = false
    ): String {
        var lastError: Exception? = null
        repeat(3) { attempt ->
            val connection = try {
                val proxy = environmentProxy()
                ((if (proxy != null) URL(address).openConnection(proxy) else URL(address).openConnection()) as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = connectTimeoutMs
                    readTimeout = readTimeoutMs
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", userAgent)
                    setRequestProperty("Accept", accept)
                }
            } catch (error: Exception) {
                throw IOException("请求地址无效：${URL(address).host}；${describe(error)}", error)
            }

            try {
                val status = connection.responseCode
                val finalUrl = connection.url
                if (requireOfficialSportteryHost) {
                    val host = finalUrl.host.lowercase()
                    require(finalUrl.protocol == "https" &&
                        (host == "sporttery.cn" || host.endsWith(".sporttery.cn"))) {
                        "官方请求跳转到非官方地址，已拒绝：${finalUrl.host}"
                    }
                }
                if (status in 200..299) {
                    return connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                }

                val errorText = runCatching {
                    connection.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                        ?.take(240).orEmpty()
                }.getOrDefault("")
                val error = IOException(
                    "HTTP $status（${finalUrl.host}）" +
                        if (errorText.isBlank()) "" else "：${errorText.replace(Regex("\\s+"), " ")}"
                )
                if ((status == 429 || status in 500..599) && attempt < 2) {
                    lastError = error
                    val retryAfter = connection.getHeaderField("Retry-After")
                        ?.toLongOrNull()?.coerceIn(0, 4) ?: 0L
                    Thread.sleep(maxOf(700L shl attempt, retryAfter * 1000L))
                } else {
                    throw error
                }
            } catch (error: SocketTimeoutException) {
                lastError = error
                if (attempt == 2) {
                    throw IOException("连接超时（${URL(address).host}）：${error.message}", error)
                }
                Thread.sleep(700L shl attempt)
            } catch (error: SSLException) {
                throw IOException("TLS/证书握手失败（${URL(address).host}）：${error.message}", error)
            } catch (error: IOException) {
                if (error.message?.startsWith("HTTP ") == true && attempt < 2 &&
                    (error.message?.contains("HTTP 429") == true ||
                        Regex("HTTP 5\\d\\d").containsMatchIn(error.message.orEmpty()))) {
                    lastError = error
                    // Retry delay is handled by the next loop's bounded backoff.
                    Thread.sleep(700L shl attempt)
                } else if (attempt == 2 || error.message?.startsWith("HTTP ") == true) {
                    throw error
                } else {
                    lastError = error
                    Thread.sleep(700L shl attempt)
                }
            } catch (error: Exception) {
                throw IOException("请求失败（${URL(address).host}）：${describe(error)}", error)
            } finally {
                connection.disconnect()
            }
        }
        throw IOException("连续3次请求失败（${URL(address).host}）：${lastError?.let(::describe) ?: "未知错误"}", lastError)
    }

    /** Honor egress proxy variables in CI; Android normally uses ProxySelector. */
    private fun environmentProxy(): Proxy? {
        val raw = listOf("HTTPS_PROXY", "https_proxy", "ALL_PROXY", "all_proxy")
            .firstNotNullOfOrNull { System.getenv(it)?.takeIf { value -> value.isNotBlank() } }
            ?: return null
        return try {
            val uri = if (raw.contains("://")) URI(raw) else URI("http://$raw")
            val host = uri.host ?: return null
            val port = if (uri.port > 0) uri.port else 8080
            Proxy(Proxy.Type.HTTP, InetSocketAddress(host, port))
        } catch (_: Exception) { null }
    }

    private fun describe(error: Throwable): String = when (error) {
        is SocketTimeoutException -> "连接/读取超时"
        is SSLException -> "TLS/证书握手失败"
        is java.net.UnknownHostException -> "DNS域名解析失败"
        is java.net.ConnectException -> "无法建立TCP连接"
        else -> "${error.javaClass.simpleName}：${error.message ?: "无详细信息"}"
    }
}
