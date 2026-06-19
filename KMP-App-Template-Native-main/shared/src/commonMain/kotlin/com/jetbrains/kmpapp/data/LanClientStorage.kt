package com.jetbrains.kmpapp.data

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.random.Random

class LanClientStorage(
    private val settings: KeyValueStore,
    private val json: Json,
) {
    /** 返回稳定客户端 ID；首次启动时生成并持久化，后续配对请求都会复用。 */
    fun getOrCreateClientId(): String {
        val existing = settings.getString(ClientIdKey)
        if (!existing.isNullOrBlank()) {
            return existing
        }

        val created = newClientId()
        settings.putString(ClientIdKey, created)
        return created
    }

    /** 返回展示给服务端管理员看的客户端名称。 */
    fun clientName(): String {
        return settings.getString(ClientNameKey)
            ?.takeIf { it.isNotBlank() }
            ?: defaultClientName().ifBlank { "Mobile Client" }
    }

    /** 读取用户选择的主题模式；旧数据异常时回到跟随系统。 */
    fun themeMode(): ThemeMode {
        return runCatching {
            ThemeMode.valueOf(settings.getString(ThemeModeKey) ?: ThemeMode.System.name)
        }.getOrDefault(ThemeMode.System)
    }

    fun saveThemeMode(mode: ThemeMode) {
        settings.putString(ThemeModeKey, mode.name)
    }

    fun fileSortKey(): FileSortKey {
        return runCatching {
            FileSortKey.valueOf(settings.getString(FileSortKeyKey) ?: FileSortKey.Name.name)
        }.getOrDefault(FileSortKey.Name)
    }

    fun sortDirection(): SortDirection {
        return runCatching {
            SortDirection.valueOf(settings.getString(SortDirectionKey) ?: SortDirection.Asc.name)
        }.getOrDefault(SortDirection.Asc)
    }

    fun saveSort(sortKey: FileSortKey, direction: SortDirection) {
        settings.putString(FileSortKeyKey, sortKey.name)
        settings.putString(SortDirectionKey, direction.name)
    }

    fun saveClientName(name: String) {
        settings.putString(ClientNameKey, name.trim().ifBlank { defaultClientName() })
    }

    /** 返回本地保存的所有已配对服务器。 */
    fun servers(): List<PairedServer> {
        val stored = settings.getString(ServersKey) ?: return emptyList()
        return runCatching { json.decodeFromString<StoredServers>(stored).servers }
            .getOrDefault(emptyList())
    }

    /** 整体保存服务器列表，供增删改操作统一落盘。 */
    fun saveServers(servers: List<PairedServer>) {
        settings.putString(ServersKey, json.encodeToString(StoredServers(servers)))
    }

    /** 新增或替换同一 serverId 的服务器，并把它放到列表最前面。 */
    fun upsertServer(server: PairedServer): List<PairedServer> {
        val updated = listOf(server) + servers().filterNot { it.serverId == server.serverId }
        saveServers(updated)
        return updated
    }

    /** 原地更新某台已保存服务器，用于权限等轻量字段同步。 */
    fun updateServer(serverId: String, transform: (PairedServer) -> PairedServer): List<PairedServer> {
        val updated = servers().map { server ->
            if (server.serverId == serverId) transform(server) else server
        }
        saveServers(updated)
        return updated
    }

    fun removeServer(serverId: String): List<PairedServer> {
        val updated = servers().filterNot { it.serverId == serverId }
        saveServers(updated)
        return updated
    }

    private fun newClientId(): String {
        val alphabet = "abcdefghijklmnopqrstuvwxyz0123456789"
        val suffix = buildString {
            repeat(10) {
                append(alphabet[Random.nextInt(alphabet.length)])
            }
        }
        return "client-$suffix"
    }

    private companion object {
        const val ClientIdKey = "lan.client.id"
        const val ClientNameKey = "lan.client.name"
        const val ServersKey = "lan.servers"
        const val ThemeModeKey = "lan.theme.mode"
        const val FileSortKeyKey = "lan.file.sort.key"
        const val SortDirectionKey = "lan.file.sort.direction"
    }
}
