package dev.gaboron.spwlyrics.provider

import dev.gaboron.spwlyrics.domain.LyricsSource
import dev.gaboron.spwlyrics.domain.ProviderSearchPhase
import dev.gaboron.spwlyrics.domain.ProviderSearchStatus
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeoutException
import javax.net.ssl.SSLException

/** Only short, known reasons reach the UI; raw responses and stack traces stay out. */
internal object ProviderSearchFailure {
    fun status(source: LyricsSource, error: Throwable): ProviderSearchStatus {
        val causes = generateSequence(error) { it.cause }.take(12).toList()
        val timeout = causes.any { it is SocketTimeoutException || it is TimeoutException }
        val httpStatus = causes.filterIsInstance<ProviderHttpStatusException>().firstOrNull()?.statusCode
        val detail = when {
            timeout -> "请求超时，请稍后重试。"
            causes.any { it is SSLException } -> "TLS 握手失败，请检查网络或代理。"
            causes.any { it is UnknownHostException } -> "域名解析失败，请检查网络。"
            causes.any { it is ConnectException } -> "连接失败，请检查网络或代理。"
            httpStatus == 503 -> "服务繁忙（HTTP 503），请稍后重试。"
            httpStatus == 429 -> "请求过于频繁（HTTP 429），请稍后重试。"
            httpStatus != null -> "HTTP $httpStatus"
            else -> causes.firstNotNullOfOrNull { Regex("HTTP \\d{3}").find(it.message.orEmpty())?.value }
                ?: "接口响应或索引处理失败，请稍后重试。"
        }
        return ProviderSearchStatus(source, if (timeout) ProviderSearchPhase.TIMED_OUT else ProviderSearchPhase.FAILED, detail)
    }
}
