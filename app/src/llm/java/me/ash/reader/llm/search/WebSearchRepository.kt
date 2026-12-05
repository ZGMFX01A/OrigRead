package me.ash.reader.llm.search

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import me.ash.reader.infrastructure.backup.sameBackupEndpoint
import me.ash.reader.infrastructure.backup.webdav.ConfigurationChangeNotifier
import me.ash.reader.infrastructure.json.optCleanString
import me.ash.reader.infrastructure.translation.SecureSecretStore
import org.json.JSONArray
import org.json.JSONObject

/**
 * LLM edition 独立的 Web Search Provider 配置仓储。
 *
 * API Key 不写入普通 SharedPreferences，继续复用项目已有 Android Keystore 加密存储。
 */
@Singleton
class WebSearchRepository @Inject constructor(
    @ApplicationContext context: Context,
    private val secretStore: SecureSecretStore,
) {
    private val preferences =
        context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
    private val _settings = MutableStateFlow(readSettings())
    val settings: StateFlow<WebSearchSettings> = _settings.asStateFlow()

    @Synchronized
    fun current(): WebSearchSettings = _settings.value

    /** 新增 Provider；同类型允许存在多份配置，便于以后接自定义网关或不同 Key。 */
    @Synchronized
    fun addProvider(kind: WebSearchProviderKind): String {
        val profile = WebSearchProviderProfile(kind = kind)
        update { state ->
            state.copy(
                providers = state.providers + profile,
                defaultProviderId = state.defaultProviderId ?: profile.id,
            )
        }
        return profile.id
    }

    @Synchronized
    fun removeProvider(providerId: String) {
        val state = current()
        if (state.providers.none { it.id == providerId }) return
        secretStore.remove(secretKey(providerId))
        preferences.edit().remove(secretLengthKey(providerId)).apply()
        update { current ->
            val remaining = current.providers.filterNot { it.id == providerId }
            current.copy(
                providers = remaining,
                defaultProviderId =
                    if (current.defaultProviderId == providerId) {
                        remaining.firstOrNull(WebSearchProviderProfile::enabled)?.id
                            ?: remaining.firstOrNull()?.id
                    } else {
                        current.defaultProviderId
                    },
            )
        }
    }

    @Synchronized
    fun setProviderName(providerId: String, value: String) =
        updateProvider(providerId) { it.copy(name = value.trim().take(MAX_NAME_LENGTH)) }

    @Synchronized
    fun setProviderEndpoint(providerId: String, value: String) =
        updateProvider(providerId) { it.copy(endpoint = value.trim()) }

    /**
     * 启停 Provider 时同步归一化默认项。
     * 禁用当前默认 Provider 后立即切到下一个启用项，避免设置页“默认”标记与 Runtime 实际 fallback 不一致。
     */
    @Synchronized
    fun setProviderEnabled(providerId: String, value: Boolean) {
        update { state ->
            val providers =
                state.providers.map { profile ->
                    if (profile.id == providerId) profile.copy(enabled = value) else profile
                }
            state.copy(
                providers = providers,
                defaultProviderId = normalizedDefaultProviderId(providers, state.defaultProviderId),
            )
        }
    }

    @Synchronized
    fun setDefaultProvider(providerId: String) {
        val profile = current().providers.firstOrNull { it.id == providerId && it.enabled } ?: return
        update { it.copy(defaultProviderId = profile.id) }
    }

    @Synchronized
    fun setMaxResults(value: Int) {
        update { it.copy(maxResults = normalizeWebSearchMaxResults(value)) }
    }

    /**
     * 保存 Web Search API Key，并单独记录可公开展示的长度元数据。
     *
     * Secret 本体仍只进入 [SecureSecretStore]。长度用于设置页生成真实长度遮罩，避免为了画遮罩而在每次
     * Compose 重组时读取 Secret。
     */
    @Synchronized
    fun setApiKey(providerId: String, value: String) {
        val normalized = value.trim()
        if (normalized.isBlank()) {
            secretStore.remove(secretKey(providerId))
            preferences.edit().remove(secretLengthKey(providerId)).apply()
            return
        }
        secretStore.put(secretKey(providerId), normalized)
        preferences.edit().putInt(secretLengthKey(providerId), normalized.length).apply()
    }

    @Synchronized
    fun getApiKey(providerId: String): String = secretStore.get(secretKey(providerId))

    @Synchronized
    fun hasApiKey(providerId: String): Boolean = getApiKey(providerId).isNotBlank()

    /**
     * 返回设置页遮罩所需的真实 Secret 长度，不返回 Secret 本体。
     *
     * 旧版没有保存长度元数据，因此仅在首次迁移时读取一次旧 Secret 并回填长度；新保存的 Key 后续只读
     * SharedPreferences 中的长度，不会因为 UI 重组反复解密 Secret。
     */
    @Synchronized
    fun apiKeyLength(providerId: String): Int {
        val metadataKey = secretLengthKey(providerId)
        if (preferences.contains(metadataKey)) {
            return preferences.getInt(metadataKey, 0).coerceAtLeast(0)
        }
        val legacyLength = getApiKey(providerId).length
        // 0 也要回填，避免无 Key Provider 在后续设置变更时重复访问 SecretStore。
        preferences.edit().putInt(metadataKey, legacyLength).apply()
        return legacyLength
    }

    /** Provider 完成配置条件由其鉴权能力决定；SearXNG 等自托管服务允许无 Key。 */
    @Synchronized
    fun isConfigured(providerId: String): Boolean {
        val profile = current().providers.firstOrNull { it.id == providerId } ?: return false
        return profile.enabled &&
            profile.endpoint.isNotBlank() &&
            (!profile.kind.requiresApiKey || hasApiKey(providerId))
    }

    @Synchronized
    fun configuredProviders(): List<WebSearchProviderProfile> =
        current().providers.filter { isConfigured(it.id) }

    /**
     * 完整配置备份恢复入口。
     * 无凭据备份只为 ID、服务类型与端点均未变化的 Provider 保留本机 Key。
     */
    @Synchronized
    fun restoreBackup(
        settings: WebSearchSettings,
        apiKeys: Map<String, String> = emptyMap(),
        replaceSecrets: Boolean = false,
    ) {
        val previousById = current().providers.associateBy(WebSearchProviderProfile::id)
        val normalized = normalize(settings)
        val incomingById = normalized.providers.associateBy(WebSearchProviderProfile::id)
        (previousById.keys + incomingById.keys).forEach { id ->
            val old = previousById[id]
            val incoming = incomingById[id]
            if (replaceSecrets || old == null || incoming == null || old.kind != incoming.kind ||
                !sameBackupEndpoint(old.endpoint, incoming.endpoint)
            ) {
                secretStore.remove(secretKey(id))
                preferences.edit().remove(secretLengthKey(id)).apply()
            }
        }
        if (replaceSecrets) {
            normalized.providers.forEach { provider ->
                apiKeys[provider.id]?.trim()?.takeIf(String::isNotBlank)?.let { value ->
                    secretStore.put(secretKey(provider.id), value)
                    preferences.edit().putInt(secretLengthKey(provider.id), value.length).apply()
                }
            }
        }
        persist(normalized)
        _settings.value = normalized
    }

    @Synchronized
    private fun updateProvider(
        providerId: String,
        transform: (WebSearchProviderProfile) -> WebSearchProviderProfile,
    ) {
        update { state ->
            state.copy(
                providers =
                    state.providers.map { profile ->
                        if (profile.id == providerId) transform(profile) else profile
                    }
            )
        }
    }

    @Synchronized
    private fun update(transform: (WebSearchSettings) -> WebSearchSettings) {
        val next = normalize(transform(_settings.value))
        persist(next)
        _settings.value = next
        ConfigurationChangeNotifier.notifyChanged("web_search_settings")
    }

    @Synchronized
    private fun readSettings(): WebSearchSettings =
        try {
                val raw = preferences.getString(KEY_PROVIDERS, null).orEmpty()
                val providers =
                    if (raw.isEmpty()) {
                        emptyList()
                    } else {
                        val array = JSONArray(raw)
                        buildList {
                            repeat(array.length()) { index ->
                                val item = array.getJSONObject(index)
                                val kind = WebSearchProviderKind.valueOf(item.getString("kind"))
                                add(
                                    WebSearchProviderProfile(
                                        id = item.optCleanString("id"),
                                        kind = kind,
                                        name = item.optCleanString("name", kind.defaultDisplayName),
                                        endpoint = item.optCleanString("endpoint", kind.defaultEndpoint),
                                        enabled = item.optBoolean("enabled", true),
                                    )
                                )
                            }
                        }
                    }
                normalize(
                    WebSearchSettings(
                        providers = providers,
                        defaultProviderId = preferences.getString(KEY_DEFAULT_PROVIDER, null),
                        maxResults =
                            preferences.getInt(
                                KEY_MAX_RESULTS,
                                DEFAULT_WEB_SEARCH_MAX_RESULTS,
                            ),
                    )
                )
            } catch (cause: Exception) {
                throw IllegalStateException("Web Search providers 配置损坏，原始偏好已保留", cause)
            }

    @Synchronized
    private fun normalize(settings: WebSearchSettings): WebSearchSettings {
        require(settings.providers.all { it.id.isNotBlank() }) { "Web Search Provider ID 不能为空" }
        require(settings.providers.map { it.id }.distinct().size == settings.providers.size) {
            "Web Search 配置包含重复 Provider ID"
        }
        val providers = settings.providers.map { it.copy(name = it.name.trim().take(MAX_NAME_LENGTH), endpoint = it.endpoint.trim()) }
        val defaultId = normalizedDefaultProviderId(providers, settings.defaultProviderId)
        return WebSearchSettings(
            providers = providers,
            defaultProviderId = defaultId,
            maxResults = normalizeWebSearchMaxResults(settings.maxResults),
        )
    }

    @Synchronized
    private fun persist(settings: WebSearchSettings) {
        val providers =
            JSONArray().apply {
                settings.providers.forEach { profile ->
                    put(
                        JSONObject()
                            .put("id", profile.id)
                            .put("kind", profile.kind.name)
                            .put("name", profile.name)
                            .put("endpoint", profile.endpoint)
                            .put("enabled", profile.enabled)
                    )
                }
            }
        preferences.edit()
            .putString(KEY_PROVIDERS, providers.toString())
            .putString(KEY_DEFAULT_PROVIDER, settings.defaultProviderId)
            .putInt(KEY_MAX_RESULTS, settings.maxResults)
            .apply()
    }

    @Synchronized
    private fun secretKey(providerId: String): String = "llm_web_search_api_key:$providerId"

    @Synchronized
    private fun secretLengthKey(providerId: String): String = "llm_web_search_api_key_length:$providerId"

    companion object {
        private const val PREFERENCES_NAME = "origread_llm_web_search"
        private const val KEY_PROVIDERS = "providers"
        private const val KEY_DEFAULT_PROVIDER = "default_provider"
        private const val KEY_MAX_RESULTS = "max_results"
        private const val MAX_NAME_LENGTH = 80
    }
}

/** 默认项优先指向仍启用的原 Provider；否则切换到第一个启用项，最后才回退到任意现存项。 */
internal fun normalizedDefaultProviderId(
    providers: List<WebSearchProviderProfile>,
    currentDefaultProviderId: String?,
): String? =
    currentDefaultProviderId
        ?.takeIf { id -> providers.any { it.id == id && it.enabled } }
        ?: providers.firstOrNull(WebSearchProviderProfile::enabled)?.id
        ?: providers.firstOrNull()?.id

