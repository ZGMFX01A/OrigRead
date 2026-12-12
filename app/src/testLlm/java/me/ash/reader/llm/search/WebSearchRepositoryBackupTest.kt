package me.ash.reader.llm.search

import me.ash.reader.infrastructure.storage.SettingsTestEnvironment
import me.ash.reader.infrastructure.storage.testSecretStore
import org.junit.Assert.assertEquals
import org.junit.Test

class WebSearchRepositoryBackupTest {
    @Test
    fun secretlessRestoreClearsKeyAndLengthWhenEndpointOrKindChanges() {
        val repository = WebSearchRepository(SettingsTestEnvironment().context, testSecretStore())
        val provider = WebSearchProviderProfile(id = "search", kind = WebSearchProviderKind.EXA, endpoint = "https://example.com/search")
        fun restore(value: WebSearchProviderProfile, key: String? = null) {
            repository.restoreBackup(
                WebSearchSettings(providers = listOf(value)),
                key?.let { mapOf(value.id to it) }.orEmpty(),
                replaceSecrets = key != null,
            )
        }

        restore(provider, "local-key")
        restore(provider.copy(endpoint = " HTTPS://EXAMPLE.COM/search/ "))
        assertEquals("local-key", repository.getApiKey(provider.id))
        assertEquals(9, repository.apiKeyLength(provider.id))

        restore(provider.copy(endpoint = "https://other.example/search"))
        assertEquals("", repository.getApiKey(provider.id))
        assertEquals(0, repository.apiKeyLength(provider.id))

        restore(provider, "rollback")
        restore(provider.copy(kind = WebSearchProviderKind.TAVILY))
        assertEquals("", repository.getApiKey(provider.id))
        assertEquals(0, repository.apiKeyLength(provider.id))
    }
}
