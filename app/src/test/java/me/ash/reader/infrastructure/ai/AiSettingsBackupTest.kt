package me.ash.reader.infrastructure.ai

import me.ash.reader.infrastructure.storage.SettingsTestEnvironment
import me.ash.reader.infrastructure.storage.testSecretStore
import org.junit.Assert.assertEquals
import org.junit.Test

class AiSettingsBackupTest {
    @Test
    fun secretlessRestoreKeepsKeyOnlyForSameProviderIdAndEndpoint() {
        val original = AiProviderProfile(id = "known", endpoint = "https://api.example.com/CaseSensitive")
        val secrets = testSecretStore(mapOf("ai_provider_api_key_new" to "orphaned"))
        val repository = AiSettingsRepository(SettingsTestEnvironment().context, secrets)
        repository.restoreBackup(AiSettings(providers = listOf(original)), mapOf("known" to "original"), replaceSecrets = true)

        val equivalent = original.copy(endpoint = " HTTPS://API.EXAMPLE.COM/CaseSensitive/ ")
        val newId = original.copy(id = "new")
        repository.restoreBackup(AiSettings(providers = listOf(equivalent, newId)))
        assertEquals("original", repository.getApiKey("known"))
        assertEquals("", repository.getApiKey("new"))

        repository.restoreBackup(AiSettings(providers = listOf(original.copy(endpoint = "API.EXAMPLE.COM/CaseSensitive/"))))
        assertEquals("original", repository.getApiKey("known"))

        val changed = original.copy(endpoint = "https://api.example.com/casesensitive")
        repository.restoreBackup(AiSettings(providers = listOf(changed)))
        assertEquals("", repository.getApiKey("known"))

        repository.restoreBackup(AiSettings(providers = listOf(original)), mapOf("known" to "rollback"), replaceSecrets = true)
        assertEquals("rollback", repository.getApiKey("known"))
    }

    @Test
    fun trailingSlashInQueryIsNotIgnoredWhenComparingCredentialDestination() {
        val original = AiProviderProfile(id = "ai", endpoint = "https://service.example/api?tenant=alice/")
        val repository = AiSettingsRepository(SettingsTestEnvironment().context, testSecretStore())
        repository.restoreBackup(AiSettings(providers = listOf(original)), mapOf("ai" to "key"), replaceSecrets = true)

        val equivalent = original.copy(endpoint = "https://SERVICE.EXAMPLE/api/?tenant=alice/")
        repository.restoreBackup(AiSettings(providers = listOf(equivalent)))
        assertEquals("key", repository.getApiKey("ai"))
        assertEquals("https://service.example/api/v1/chat/completions?tenant=alice/",
            resolveChatCompletionsEndpoint(repository.runtimeConfig("ai").endpoint))

        repository.restoreBackup(AiSettings(providers = listOf(original.copy(endpoint = "https://service.example/api?tenant=alice"))))
        assertEquals("", repository.getApiKey("ai"))
    }
}
