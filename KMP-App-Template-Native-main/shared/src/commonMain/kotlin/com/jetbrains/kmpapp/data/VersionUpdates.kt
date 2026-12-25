package com.jetbrains.kmpapp.data

import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.Url
import io.ktor.utils.io.readRemaining
import kotlinx.io.readByteArray
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

private const val Project = "BCSDL/LanFileServer-Mobile-App"
private const val Official = "https://api.github.com/repos/$Project/releases/latest"
private const val MaxBytes = 131072

@Serializable
data class UpdateSettings(
    val enabled: Boolean = false,
    val channel: String = "",
    val skipped: String = "",
    val lastCheck: Long = 0,
    val latest: String = "",
    val page: String = "",
) {
    val current: String get() = "3.1.3"
    val available: Boolean get() = newerRelease(latest, current) && latest != skipped && validPage(page)
    fun due(now: Long): Boolean = enabled && (lastCheck <= 0 || now < lastCheck || now - lastCheck >= 86_400_000L)

    fun withChannel(value: String): UpdateSettings {
        val feed = value.trim()
        require(feed.isBlank() || validFeed(feed)) { "请输入有效的 HTTPS 更新清单地址，不能包含凭据、查询串或片段" }
        return if (feed == channel) this else UpdateSettings(enabled = enabled, channel = feed)
    }

    private fun validPage(value: String): Boolean = if (channel.isEmpty()) {
        value == "https://github.com/$Project/releases/latest"
    } else {
        validFeed(channel) && validFeed(value) && Url(value).host.equals(Url(channel).host, true)
    }

    fun parseRelease(text: String): UpdateSettings {
        require(text.length <= MaxBytes)
        val release = Json { ignoreUnknownKeys = true }.decodeFromString<ReleaseNotice>(text)
        val version = (if (channel.isEmpty()) release.tag_name else release.version).removePrefix("v")
        val link = if (channel.isEmpty()) "https://github.com/$Project/releases/latest" else release.url
        require(!release.prerelease && !release.draft && numericVersion(version) != null && validPage(link))
        return copy(latest = version, page = link)
    }

    /** 独立连接，不使用配对传输池、用户令牌或私有证书。 */
    suspend fun fetch(client: HttpClient): UpdateSettings {
        withChannel(channel)
        return client.prepareGet(channel.ifEmpty { Official }) {
            header("User-Agent", "LanFileServer-Mobile")
            header("Accept", "application/json")
        }.execute { response ->
            require(response.status.value == 200)
            val data = response.bodyAsChannel().readRemaining(MaxBytes + 1L).readByteArray()
            require(data.size <= MaxBytes)
            parseRelease(data.decodeToString())
        }
    }
}

@Serializable
private data class ReleaseNotice(
    val tag_name: String = "",
    val version: String = "",
    val url: String = "",
    val draft: Boolean = false,
    val prerelease: Boolean = false,
)

private fun validFeed(value: String): Boolean = value.length <= 512 &&
    Regex("""https://[A-Za-z0-9.-]+(?:/[A-Za-z0-9._~/-]*)?""").matches(value) &&
    runCatching { Url(value).host.split('.').all { it.isNotBlank() && !it.startsWith('-') && !it.endsWith('-') } }.getOrDefault(false)

private fun numericVersion(value: String): List<Int>? =
    if (Regex("""(0|[1-9][0-9]{0,5})(\.(0|[1-9][0-9]{0,5})){2}""").matches(value))
        value.split('.').map { it.toInt() } else null

internal fun newerRelease(candidate: String, current: String): Boolean {
    val a = numericVersion(candidate) ?: return false
    val b = numericVersion(current) ?: return false
    for (index in 0..2) if (a[index] != b[index]) return a[index] > b[index]
    return false
}
