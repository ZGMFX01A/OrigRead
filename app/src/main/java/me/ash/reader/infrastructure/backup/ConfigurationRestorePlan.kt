package me.ash.reader.infrastructure.backup

import me.ash.reader.infrastructure.sync.core.LocalFeedConfigStore
import me.ash.reader.infrastructure.sync.core.LocalConfigStore
import me.ash.reader.infrastructure.translation.TranslationProviderType
import me.ash.reader.ui.ext.restoreConfigurationPreferences
import me.ash.reader.ui.ext.validateConfigurationPreferencesJSONString

/** 解析、解密并校验全部恢复内容；该阶段禁止任何持久化写入。 */
internal fun ConfigurationBackupService.prepareRestore(content: String, password: String): PreparedConfigurationRestore {
    val backup = decodeAndValidateEnvelope(content)
    val secrets = decryptSecretsBeforeMutation(backup, password)

    // 所有可静态校验的内容必须在任何写入发生前完成校验。
    val preferencesJson = backup.preferences.toString()
    preferencesJson.validateConfigurationPreferencesJSONString()
    val websiteRulesJson = backup.websiteRules.toString()
    val jsonRulesJson = backup.jsonRules.toString()
    val filterRulesJson = backup.articleFilters.toString()
    val websitePreferencesJson = backup.websiteParsePreferences.toString()
    websiteRuleRepository.validateBackup(websiteRulesJson)
    jsonRuleRepository.validateBackup(jsonRulesJson)
    articleFilterRepository.validateBackup(filterRulesJson)
    websiteParsePreferenceRepository.validateBackup(websitePreferencesJson)
    validateSubscriptions(backup.subscriptions)
    editionBackupExtension.validateBackup(
        configuration = backup.editionConfiguration,
        secrets = secrets?.editionSecrets,
    )

    // 提前转换并校验所有枚举/Provider 模型，避免恢复中途因未知枚举失败。
    val rssHubSettings = backup.rssHub.toSettings()
    val translationSettings = backup.translation.toSettings()
    val aiSettings = backup.ai.toSettings()
    val accountSettings = backup.accountSettings.toValidatedSettings()

    return PreparedConfigurationRestore(
        backup = backup,
        secrets = secrets,
        preferencesJson = preferencesJson,
        websiteRulesJson = websiteRulesJson,
        jsonRulesJson = jsonRulesJson,
        filterRulesJson = filterRulesJson,
        websitePreferencesJson = websitePreferencesJson,
        rssHubSettings = rssHubSettings,
        translationSettings = translationSettings,
        aiSettings = aiSettings,
        accountSettings = accountSettings,
    )
}

/** 已通过完整预校验后才进入的实际写入阶段。 */
internal suspend fun ConfigurationBackupService.applyPreparedRestore(
    prepared: PreparedConfigurationRestore, jsonRulesSnapshot: String? = null, targetAccountId: Int? = null,
): ConfigurationRestoreResult {
    val backup = prepared.backup
    val secrets = prepared.secrets

    val accountId = targetAccountId ?: accountService.getCurrentAccountId()

    val feedIdMap =
        syncMutations.captureLibraryMutation(accountId) {
            restoreSubscriptions(backup.subscriptions, accountId)
        }
    restoreAccountSettings(prepared.accountSettings, accountId)

    val websiteRuleCount =
        syncMutations.captureWebsiteRulesMutation(
            accountId = accountId,
            store = LocalConfigStore(websiteRuleRepository::listSyncRules) { websiteRuleRepository.replaceSyncRules(it) },
        ) {
            websiteRuleRepository.restoreBackup(prepared.websiteRulesJson)
        }
    val jsonRuleCount =
        syncMutations.captureJsonRulesMutation(
            accountId = accountId,
            store = LocalConfigStore(jsonRuleRepository::listSyncRules) { jsonRuleRepository.replaceSyncRules(it) },
        ) {
            if (jsonRulesSnapshot == null) jsonRuleRepository.restoreBackup(prepared.jsonRulesJson, feedIdMap)
            else jsonRuleRepository.restoreBackup(jsonRulesSnapshot)
        }
    val filterRuleCount =
        syncMutations.captureFilterRulesMutation(
            accountId = accountId,
            store = LocalConfigStore(articleFilterRepository::getAll) { articleFilterRepository.replaceRules(it) },
        ) {
            articleFilterRepository.restoreBackup(prepared.filterRulesJson, feedIdMap)
        }
    restoreSyncPreferences(accountId, prepared, feedIdMap)
    restoreSyncSubscriptionSources(accountId, backup, feedIdMap)

    restoreApplicationSettings(prepared)

    return ConfigurationRestoreResult(
        restoredGroups = backup.subscriptions.groups.size,
        restoredSubscriptions = feedIdMap.size,
        restoredWebsiteRules = websiteRuleCount,
        restoredJsonRules = jsonRuleCount,
        restoredFilterRules = filterRuleCount,
        restoredSecrets = secrets != null,
    )
}

/** 共享规则和来源提交后，按原顺序恢复翻译、AI、版本扩展和应用偏好。 */
private suspend fun ConfigurationBackupService.restoreApplicationSettings(prepared: PreparedConfigurationRestore) {
    val backup = prepared.backup
    val secrets = prepared.secrets
    val translationKeys =
        secrets?.translationApiKeys.orEmpty().mapNotNull { (name, value) ->
            runCatching { TranslationProviderType.valueOf(name) }.getOrNull()?.let { it to value }
        }.toMap()
    translationSettingsRepository.restoreBackup(
        settings = prepared.translationSettings,
        apiKeys = translationKeys,
        replaceSecrets = secrets != null,
    )
    aiSettingsRepository.restoreBackup(
        settings = prepared.aiSettings,
        apiKeys = secrets?.aiApiKeys.orEmpty(),
        replaceSecrets = secrets != null,
    )
    editionBackupExtension.restoreBackup(
        configuration = backup.editionConfiguration,
        secrets = secrets?.editionSecrets,
        replaceSecrets = secrets != null,
    )
    prepared.preferencesJson.restoreConfigurationPreferences(context)
}

/** 解析偏好按映射后的来源身份入账，不把旧设备的本地 ID 写入操作。 */
private suspend fun ConfigurationBackupService.restoreSyncPreferences(
    accountId: Int, prepared: PreparedConfigurationRestore, feedIdMap: Map<String, String>,
) {
    val websitePreferenceFeedIds =
        websiteParsePreferenceRepository.mappedBackupFeedIds(
            prepared.websitePreferencesJson,
            feedIdMap,
        )
    syncMutations.captureWebsiteParsePreferencesMutation(
        accountId = accountId,
        store = LocalFeedConfigStore(
            feedIds = websitePreferenceFeedIds,
            read = { websiteParsePreferenceRepository.listUserSyncStates(websitePreferenceFeedIds) },
            replace = { states ->
                websitePreferenceFeedIds.forEach { feedId ->
                    websiteParsePreferenceRepository.applyUserSyncState(
                        feedId,
                        states[feedId],
                    )
                }
            },
        ),
    ) {
        websiteParsePreferenceRepository.restoreBackup(
            prepared.websitePreferencesJson,
            feedIdMap,
        )
    }
    syncMutations.captureRssHubSettingsMutation(
        accountId = accountId,
        store = LocalConfigStore(rssHubSettingsRepository::current) { rssHubSettingsRepository.replaceSyncSettings(it) },
    ) {
        rssHubSettingsRepository.restoreBackup(prepared.rssHubSettings)
    }
}

/** 恢复 RSSHub 逻辑来源；失败时连同恢复前的实例描述一起还原。 */
private suspend fun ConfigurationBackupService.restoreSyncSubscriptionSources(
    accountId: Int, backup: ConfigurationBackup, feedIdMap: Map<String, String>,
) {
    val rssHubSourceFeedIds =
        (backup.rssHubSourceUrls.keys + backup.rssHubSubscriptions.keys).mapNotNullTo(linkedSetOf()) { feedIdMap[it] }
    val previousRssHubDescriptors = rssHubSubscriptionRepository.exportDescriptors(rssHubSourceFeedIds)
    syncMutations.captureRssHubSubscriptionSourcesMutation(
        accountId = accountId,
        store = LocalFeedConfigStore(
            feedIds = rssHubSourceFeedIds,
            read = { rssHubSubscriptionRepository.listSyncSources(rssHubSourceFeedIds) },
            replace = { states ->
                rssHubSourceFeedIds.forEach { feedId ->
                    val previous = previousRssHubDescriptors[feedId]
                    if (previous != null && previous.originalInput == states[feedId]) {
                        rssHubSubscriptionRepository.record(feedId, previous)
                    } else {
                        rssHubSubscriptionRepository.replaceSyncSource(feedId, states[feedId])
                    }
                }
            },
        ),
    ) {
        rssHubSubscriptionRepository.restoreMappings(backup.rssHubSourceUrls, feedIdMap)
        rssHubSubscriptionRepository.restoreDescriptors(
            backup.rssHubSubscriptions.mapValues { (_, descriptor) -> descriptor.toDescriptor() },
            feedIdMap,
        )
    }
}

internal fun ConfigurationBackupService.decodeAndValidateEnvelope(content: String): ConfigurationBackup {
    val backup = json.decodeFromString<ConfigurationBackup>(content)
    require(backup.schemaVersion == 1) { "不支持的配置备份版本：${backup.schemaVersion}" }
    require(backup.appName == "OrigRead") { "这不是 OrigRead 配置备份" }
    require(backup.sourceVersion.isNotBlank()) { "备份缺少来源版本" }
    return backup
}

private fun ConfigurationBackupService.decryptSecretsBeforeMutation(
    backup: ConfigurationBackup,
    password: String,
): ConfigurationBackupSecrets? {
    val encrypted = backup.encryptedSecrets ?: return null
    val plainText = try {
        ConfigurationBackupCrypto.decrypt(encrypted, password)
    } catch (error: Exception) {
        throw IllegalArgumentException("备份密码错误或凭据数据已损坏", error)
    }
    return runCatching { json.decodeFromString<ConfigurationBackupSecrets>(plainText) }
        .getOrElse { error -> throw IllegalArgumentException("加密凭据格式无效", error) }
}
