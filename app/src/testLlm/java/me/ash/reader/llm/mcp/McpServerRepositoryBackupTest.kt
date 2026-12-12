package me.ash.reader.llm.mcp

import me.ash.reader.infrastructure.storage.SettingsTestEnvironment
import me.ash.reader.infrastructure.storage.testSecretStore
import org.junit.Assert.assertEquals
import org.junit.Test

class McpServerRepositoryBackupTest {
    @Test
    fun secretlessRestoreKeepsOrRemovesAllCredentialsTogether() {
        val repository = McpServerRepository(SettingsTestEnvironment().context, testSecretStore())
        val server = McpServerProfile(id = "tools", name = "Tools", endpoint = "https://example.com/mcp")
        val credentials = McpServerBackupSecrets(
            bearerToken = "bearer",
            customHeaders = mapOf("X-Test" to "header-secret"),
            oauthClientConfig = McpOAuthClientConfig(clientId = "client", clientSecret = "secret"),
            oauthRegistration = McpOAuthClientRegistration(issuer = "https://example.com", clientId = "registered"),
            oauthTokenSet = McpOAuthTokenSet(issuer = "https://example.com", accessToken = "access", refreshToken = "refresh"),
            oauthPendingScopes = setOf("scope"),
        )
        repository.restoreBackup(listOf(server), mapOf(server.id to credentials), replaceSecrets = true)
        val saved = repository.backupSecrets(server.id)

        repository.restoreBackup(listOf(server.copy(endpoint = " HTTPS://EXAMPLE.COM/mcp/ ")))
        assertEquals(saved, repository.backupSecrets(server.id))
        assertEquals(setOf("scope"), repository.oauthPendingScopes(server.id))

        repository.restoreBackup(listOf(server.copy(endpoint = "https://other.example/mcp")))
        assertEquals(McpServerBackupSecrets(), repository.backupSecrets(server.id))
        assertEquals(emptySet<String>(), repository.oauthPendingScopes(server.id))

        repository.restoreBackup(listOf(server), mapOf(server.id to credentials), replaceSecrets = true)
        assertEquals(saved, repository.backupSecrets(server.id))
    }
}
