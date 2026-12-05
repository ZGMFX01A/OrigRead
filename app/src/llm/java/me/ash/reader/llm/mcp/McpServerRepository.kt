package me.ash.reader.llm.mcp

import me.ash.reader.infrastructure.storage.storedEnum
import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import me.ash.reader.infrastructure.json.optCleanString
import me.ash.reader.infrastructure.backup.sameBackupEndpoint
import me.ash.reader.infrastructure.backup.webdav.ConfigurationChangeNotifier
import me.ash.reader.infrastructure.json.optNullableString
import me.ash.reader.infrastructure.translation.SecureSecretStore
import me.ash.reader.llm.runtime.LlmToolRisk
import org.json.JSONArray
import org.json.JSONObject

/** MCP 完整配置备份中的敏感部分；Tool Catalog 属于可重建缓存，不进入备份。 */
data class McpServerBackupSecrets(
    val bearerToken: String = "",
    val customHeaders: Map<String, String> = emptyMap(),
    val oauthClientConfig: McpOAuthClientConfig? = null,
    val oauthRegistration: McpOAuthClientRegistration? = null,
    val oauthTokenSet: McpOAuthTokenSet? = null,
    val oauthPendingScopes: Set<String> = emptySet(),
)

/** Remote MCP Server 与 Tool Catalog 的 LLM-edition 私有仓储。 */
@Singleton
class McpServerRepository @Inject constructor(
    @ApplicationContext context: Context,
    private val secretStore: SecureSecretStore,
) {
    private val preferences = context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
    private val _servers = MutableStateFlow(readServers())
    val servers: StateFlow<List<McpServerProfile>> = _servers.asStateFlow()

    @Synchronized
    fun currentServers(): List<McpServerProfile> = _servers.value

    @Synchronized
    fun addServer(
        name: String,
        endpoint: String,
        authType: McpAuthType = McpAuthType.NONE,
    ): String {
        val profile =
            McpServerProfile(
                name = normalizeName(name),
                endpoint = normalizeEndpoint(endpoint),
                authType = authType,
            )
        updateServers { it + profile }
        return profile.id
    }

    @Synchronized
    fun updateServer(profile: McpServerProfile) {
        val normalized =
            profile.copy(
                name = normalizeName(profile.name),
                endpoint = normalizeEndpoint(profile.endpoint),
            )
        updateServers { servers ->
            servers.map { if (it.id == profile.id) normalized else it }
        }
    }

    @Synchronized
    fun setEnabled(serverId: String, enabled: Boolean) {
        updateServers { servers ->
            servers.map { if (it.id == serverId) it.copy(enabled = enabled) else it }
        }
    }

    @Synchronized
    fun removeServer(serverId: String) {
        secretStore.remove(secretKey(serverId))
        secretStore.remove(customHeadersKey(serverId))
        secretStore.remove(oauthClientConfigKey(serverId))
        secretStore.remove(oauthRegistrationKey(serverId))
        secretStore.remove(oauthTokenKey(serverId))
        preferences.edit().remove(oauthPendingScopesKey(serverId)).apply()
        preferences.edit().remove(catalogKey(serverId)).apply()
        updateServers { servers -> servers.filterNot { it.id == serverId } }
    }

    @Synchronized
    fun setBearerToken(serverId: String, token: String) {
        secretStore.put(secretKey(serverId), token.trim())
    }

    @Synchronized
    fun bearerToken(serverId: String): String = secretStore.get(secretKey(serverId))

    @Synchronized
    fun hasBearerToken(serverId: String): Boolean = bearerToken(serverId).isNotBlank()

    /** 自定义 Header 可能包含 API Key 等敏感值，因此整体进入 Keystore 加密存储。 */
    @Synchronized
    fun setCustomHeaders(serverId: String, headers: Map<String, String>) {
        validateHeaders(headers)
        val payload = JSONObject()
        headers.forEach { (name, value) -> payload.put(name, value) }
        secretStore.put(customHeadersKey(serverId), payload.toString())
    }

    @Synchronized
    fun customHeaders(serverId: String): Map<String, String> =
        secretStore.get(customHeadersKey(serverId))
            .takeIf(String::isNotEmpty)
            ?.let { raw ->
                val root = JSONObject(raw)
                    buildMap {
                        root.keys().forEach { name ->
                            val value = root.optCleanString(name)
                            if (name.isNotBlank() && value.isNotBlank()) put(name, value)
                        }
                    }
            }
            ?: emptyMap()

    @Synchronized
    fun hasCustomHeaders(serverId: String): Boolean = customHeaders(serverId).isNotEmpty()

    /** 预注册 OAuth Client 可能包含 client_secret，因此整份配置使用 Keystore 加密。 */
    @Synchronized
    fun setOAuthClientConfig(serverId: String, config: McpOAuthClientConfig) {
        require(config.clientSecret.isBlank() || config.clientId.isNotBlank()) { "OAuth client ID is required" }
        if (config.clientId.isBlank() && config.clientSecret.isBlank()) {
            secretStore.remove(oauthClientConfigKey(serverId))
            return
        }
        secretStore.put(
            oauthClientConfigKey(serverId),
            JSONObject()
                .put("clientId", config.clientId.trim())
                .put("clientSecret", config.clientSecret)
                .put("authMethod", config.authMethod.name)
                .toString(),
        )
    }

    @Synchronized
    fun oauthClientConfig(serverId: String): McpOAuthClientConfig =
        secretStore.get(oauthClientConfigKey(serverId))
            .takeIf(String::isNotEmpty)
            ?.let { raw ->
                val root = JSONObject(raw)
                McpOAuthClientConfig(
                    clientId = root.optCleanString("clientId"),
                    clientSecret = root.optCleanString("clientSecret"),
                    authMethod =
                        storedEnum(root.optCleanString("authMethod"), McpOAuthClientAuthMethod.NONE),
                )
            }
            ?: McpOAuthClientConfig()

    /** DCR / 预注册最终使用的 Client 必须与发现出的 issuer 绑定，禁止跨 AS 复用。 */
    @Synchronized
    fun setOAuthRegistration(serverId: String, registration: McpOAuthClientRegistration) {
        require(registration.issuer.isNotBlank() && registration.clientId.isNotBlank()) { "Invalid OAuth registration" }
        secretStore.put(
            oauthRegistrationKey(serverId),
            JSONObject()
                .put("issuer", registration.issuer)
                .put("clientId", registration.clientId)
                .put("clientSecret", registration.clientSecret)
                .put("authMethod", registration.authMethod.name)
                .toString(),
        )
    }

    @Synchronized
    fun oauthRegistration(serverId: String): McpOAuthClientRegistration? =
        secretStore.get(oauthRegistrationKey(serverId))
            .takeIf(String::isNotEmpty)
            ?.let { raw ->
                val root = JSONObject(raw)
                McpOAuthClientRegistration(
                    issuer = root.getString("issuer"),
                    clientId = root.getString("clientId"),
                    clientSecret = root.optCleanString("clientSecret"),
                    authMethod =
                        storedEnum(root.optCleanString("authMethod"), McpOAuthClientAuthMethod.NONE),
                )
            }

    @Synchronized
    fun setOAuthTokenSet(serverId: String, tokenSet: McpOAuthTokenSet) {
        require(tokenSet.issuer.isNotBlank() && tokenSet.accessToken.isNotBlank()) { "Invalid OAuth token set" }
        secretStore.put(
            oauthTokenKey(serverId),
            JSONObject()
                .put("issuer", tokenSet.issuer)
                .put("accessToken", tokenSet.accessToken)
                .put("refreshToken", tokenSet.refreshToken)
                .put("tokenType", tokenSet.tokenType)
                .put("scope", tokenSet.scope)
                .put("expiresAt", tokenSet.expiresAtEpochMs)
                .toString(),
        )
    }

    @Synchronized
    fun oauthTokenSet(serverId: String): McpOAuthTokenSet? =
        secretStore.get(oauthTokenKey(serverId))
            .takeIf(String::isNotEmpty)
            ?.let { raw ->
                val root = JSONObject(raw)
                McpOAuthTokenSet(
                    issuer = root.getString("issuer"),
                    accessToken = root.getString("accessToken"),
                    refreshToken = root.optCleanString("refreshToken"),
                    tokenType = root.optNullableString("tokenType") ?: "Bearer",
                    scope = root.optCleanString("scope"),
                    expiresAtEpochMs = root.optLong("expiresAt", Long.MAX_VALUE),
                )
            }

    @Synchronized
    fun hasOAuthAuthorization(serverId: String): Boolean = oauthTokenSet(serverId)?.accessToken?.isNotBlank() == true

    @Synchronized
    fun clearOAuthAuthorization(serverId: String, keepClientConfig: Boolean = true) {
        if (!keepClientConfig) secretStore.remove(oauthClientConfigKey(serverId))
        secretStore.remove(oauthRegistrationKey(serverId))
        secretStore.remove(oauthTokenKey(serverId))
        preferences.edit().remove(oauthPendingScopesKey(serverId)).apply()
    }

    /** 403 insufficient_scope 后记录下一次人工重新授权需要并集申请的 scope。 */
    @Synchronized
    fun setOAuthPendingScopes(serverId: String, scopes: Set<String>) {
        val normalized = scopes.map(String::trim).filter(String::isNotBlank).distinct().sorted()
        preferences.edit()
            .putString(oauthPendingScopesKey(serverId), normalized.joinToString(" "))
            .apply()
    }

    @Synchronized
    fun oauthPendingScopes(serverId: String): Set<String> =
        preferences.getString(oauthPendingScopesKey(serverId), "").orEmpty()
            .split(' ')
            .map(String::trim)
            .filter(String::isNotBlank)
            .toSet()

    @Synchronized
    fun server(serverId: String): McpServerProfile? = _servers.value.firstOrNull { it.id == serverId }

    @Synchronized
    fun isConfigured(profile: McpServerProfile): Boolean =
        profile.enabled &&
            profile.endpoint.isNotBlank() &&
            when (profile.authType) {
                McpAuthType.NONE -> true
                McpAuthType.BEARER -> hasBearerToken(profile.id)
                McpAuthType.CUSTOM_HEADERS -> hasCustomHeaders(profile.id)
                McpAuthType.OAUTH -> hasOAuthAuthorization(profile.id)
            }

    /** Tool discovery 结果写入应用私有缓存；协议 TTL 决定是否可跳过下一次刷新。 */
    @Synchronized
    fun saveCatalog(catalog: McpToolCatalog) {
        preferences.edit().putString(catalogKey(catalog.serverId), catalog.toJson().toString()).apply()
    }

    @Synchronized
    fun cachedCatalog(serverId: String): McpToolCatalog? =
        preferences.getString(catalogKey(serverId), null)
            ?.let { raw -> catalogFromJson(JSONObject(raw)) }

    @Synchronized
    fun clearCatalog(serverId: String) {
        preferences.edit().remove(catalogKey(serverId)).apply()
    }

    /** 读取一台 Server 的可迁移凭据；返回值只能进入 ConfigurationBackup 的加密 secret 块。 */
    @Synchronized
    fun backupSecrets(serverId: String): McpServerBackupSecrets {
        val clientConfig = oauthClientConfig(serverId).takeUnless {
            it.clientId.isBlank() && it.clientSecret.isBlank()
        }
        return McpServerBackupSecrets(
            bearerToken = bearerToken(serverId),
            customHeaders = customHeaders(serverId),
            oauthClientConfig = clientConfig,
            oauthRegistration = oauthRegistration(serverId),
            oauthTokenSet = oauthTokenSet(serverId),
            oauthPendingScopes = oauthPendingScopes(serverId),
        )
    }

    /**
     * 完整配置恢复入口。Server 列表使用备份内容替换；无凭据备份仅保留 ID 与端点均未变的凭据。
     * discovery catalog 与远端 session 都是运行时缓存，恢复时统一丢弃，下一次使用会重新发现。
     */
    @Synchronized
    fun restoreBackup(
        servers: List<McpServerProfile>,
        secrets: Map<String, McpServerBackupSecrets> = emptyMap(),
        replaceSecrets: Boolean = false,
    ) {
        val normalized =
            servers.map { profile ->
                require(profile.id.isNotBlank()) { "MCP Server ID 不能为空" }
                require(profile.endpoint.isNotBlank()) { "MCP Server 地址不能为空：${profile.name}" }
                profile.copy(
                    name = normalizeName(profile.name),
                    endpoint = normalizeEndpoint(profile.endpoint),
                )
            }.distinctBy(McpServerProfile::id)
        require(normalized.size == servers.size) { "MCP 备份包含重复 Server ID" }

        if (replaceSecrets) {
            normalized.forEach { profile -> secrets[profile.id]?.let(::validateSecrets) }
        }

        val previousById = currentServers().associateBy(McpServerProfile::id)
        val incomingById = normalized.associateBy(McpServerProfile::id)
        (previousById.keys + incomingById.keys).forEach { serverId ->
            clearCatalog(serverId)
            val old = previousById[serverId]
            val incoming = incomingById[serverId]
            if (replaceSecrets || old == null || incoming == null || !sameBackupEndpoint(old.endpoint, incoming.endpoint)) {
                secretStore.remove(secretKey(serverId))
                secretStore.remove(customHeadersKey(serverId))
                secretStore.remove(oauthClientConfigKey(serverId))
                secretStore.remove(oauthRegistrationKey(serverId))
                secretStore.remove(oauthTokenKey(serverId))
                preferences.edit().remove(oauthPendingScopesKey(serverId)).apply()
            }
        }

        persistServers(normalized)
        _servers.value = normalized
        if (!replaceSecrets) return

        normalized.forEach { profile ->
            val snapshot = secrets[profile.id] ?: return@forEach
            snapshot.bearerToken.takeIf(String::isNotBlank)?.let { setBearerToken(profile.id, it) }
            if (snapshot.customHeaders.isNotEmpty()) setCustomHeaders(profile.id, snapshot.customHeaders)
            snapshot.oauthClientConfig?.let { setOAuthClientConfig(profile.id, it) }
            snapshot.oauthRegistration?.let { setOAuthRegistration(profile.id, it) }
            snapshot.oauthTokenSet?.let { setOAuthTokenSet(profile.id, it) }
            if (snapshot.oauthPendingScopes.isNotEmpty()) {
                setOAuthPendingScopes(profile.id, snapshot.oauthPendingScopes)
            }
        }
    }

    private fun validateSecrets(snapshot: McpServerBackupSecrets) {
        validateHeaders(snapshot.customHeaders)
        snapshot.oauthRegistration?.let {
            require(it.issuer.isNotBlank() && it.clientId.isNotBlank()) { "Invalid OAuth registration" }
        }
        snapshot.oauthTokenSet?.let {
            require(it.issuer.isNotBlank() && it.accessToken.isNotBlank()) { "Invalid OAuth token set" }
        }
        snapshot.oauthClientConfig?.let {
            require(it.clientSecret.isBlank() || it.clientId.isNotBlank()) { "OAuth client ID is required" }
        }
    }

    private fun validateHeaders(headers: Map<String, String>) {
        headers.forEach { (name, value) ->
            require(name.isNotBlank() && name.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in "!#$%&'*+-.^_`|~" }) { "Invalid MCP header name" }
            require(value.none { it == '\r' || it == '\n' }) { "Invalid MCP header value" }
        }
    }

    @Synchronized
    private fun updateServers(transform: (List<McpServerProfile>) -> List<McpServerProfile>) {
        val next = transform(_servers.value).distinctBy(McpServerProfile::id)
        persistServers(next)
        _servers.value = next
        ConfigurationChangeNotifier.notifyChanged("mcp_servers")
    }

    @Synchronized
    private fun readServers(): List<McpServerProfile> {
        val raw = preferences.getString(KEY_SERVERS, null)
        if (raw.isNullOrEmpty()) return emptyList()
        try {
            val array = JSONArray(raw)
            val servers = buildList {
                repeat(array.length()) { index ->
                    val item = array.getJSONObject(index)
                    val id = item.getString("id").trim()
                    val endpoint = item.getString("endpoint").trim()
                    require(id.isNotBlank() && endpoint.isNotBlank()) { "Invalid MCP server ID/endpoint" }
                    add(McpServerProfile(
                        id = id,
                        name = item.optNullableString("name") ?: "MCP Server",
                        endpoint = endpoint,
                        enabled = item.optBoolean("enabled", true),
                        authType = storedEnum(item.optCleanString("authType"), McpAuthType.NONE),
                    ))
                }
            }
            require(servers.map { it.id }.distinct().size == servers.size) { "Duplicate MCP server ID" }
            return servers
        } catch (cause: Exception) {
            throw IllegalStateException("MCP servers 配置损坏，原始偏好已保留", cause)
        }
    }

    @Synchronized
    private fun persistServers(servers: List<McpServerProfile>) {
        val array = JSONArray()
        servers.forEach { profile ->
            array.put(
                JSONObject()
                    .put("id", profile.id)
                    .put("name", profile.name)
                    .put("endpoint", profile.endpoint)
                    .put("enabled", profile.enabled)
                    .put("authType", profile.authType.name)
            )
        }
        preferences.edit().putString(KEY_SERVERS, array.toString()).apply()
    }

    @Synchronized
    private fun normalizeName(value: String): String = value.trim().take(MAX_NAME_LENGTH).ifBlank { "MCP Server" }

    @Synchronized
    private fun normalizeEndpoint(value: String): String = value.trim()

    @Synchronized
    private fun secretKey(serverId: String): String = "llm_mcp_bearer:$serverId"

    @Synchronized
    private fun customHeadersKey(serverId: String): String = "llm_mcp_headers:$serverId"

    @Synchronized
    private fun oauthClientConfigKey(serverId: String): String = "llm_mcp_oauth_client_config:$serverId"

    @Synchronized
    private fun oauthRegistrationKey(serverId: String): String = "llm_mcp_oauth_registration:$serverId"

    @Synchronized
    private fun oauthTokenKey(serverId: String): String = "llm_mcp_oauth_tokens:$serverId"

    @Synchronized
    private fun oauthPendingScopesKey(serverId: String): String = "oauth_pending_scopes:$serverId"

    @Synchronized
    private fun catalogKey(serverId: String): String = "catalog:$serverId"

    companion object {
        private const val PREFERENCES_NAME = "origread_llm_mcp"
        private const val KEY_SERVERS = "servers"
        private const val MAX_NAME_LENGTH = 80
    }
}

private fun McpToolCatalog.toJson(): JSONObject =
    JSONObject()
        .put("serverId", serverId)
        .put("protocolVersion", protocolVersion)
        .put("era", era.name)
        .put("serverName", serverName)
        .put("fetchedAt", fetchedAtEpochMs)
        .put("ttlMs", ttlMs)
        .put("cacheScope", cacheScope)
        .put(
            "tools",
            JSONArray().apply {
                tools.forEach { tool ->
                    put(
                        JSONObject()
                            .put("name", tool.name)
                            .put("title", tool.title ?: JSONObject.NULL)
                            .put("description", tool.description)
                            .put("inputSchema", tool.inputSchemaJson)
                            .put("outputSchema", tool.outputSchemaJson ?: JSONObject.NULL)
                            .put("risk", tool.risk.name)
                    )
                }
            },
        )

private fun catalogFromJson(root: JSONObject): McpToolCatalog {
    val tools = root.optJSONArray("tools")
    return McpToolCatalog(
        serverId = root.getString("serverId"),
        protocolVersion = root.getString("protocolVersion"),
        era = McpProtocolEra.valueOf(root.getString("era")),
        serverName = root.optNullableString("serverName"),
        fetchedAtEpochMs = root.optLong("fetchedAt"),
        ttlMs = root.optLong("ttlMs"),
        cacheScope = root.optNullableString("cacheScope") ?: "private",
        tools =
            buildList {
                if (tools != null) {
                    repeat(tools.length()) { index ->
                        val item = tools.optJSONObject(index) ?: return@repeat
                        add(
                            McpToolDefinition(
                                name = item.getString("name"),
                                title = item.optNullableString("title"),
                                description = item.optCleanString("description"),
                                inputSchemaJson = item.optNullableString("inputSchema") ?: "{\"type\":\"object\"}",
                                outputSchemaJson = item.optNullableString("outputSchema"),
                                risk =
                                    storedEnum(item.optCleanString("risk"), LlmToolRisk.SENSITIVE),
                            )
                        )
                    }
                }
            },
    )
}
