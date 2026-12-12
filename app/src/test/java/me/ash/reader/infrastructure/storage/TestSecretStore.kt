package me.ash.reader.infrastructure.storage

import me.ash.reader.infrastructure.translation.SecureSecretStore
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

internal fun testSecretStore(initial: Map<String, String> = emptyMap()): SecureSecretStore {
    val values = initial.toMutableMap()
    return mock<SecureSecretStore>().also { store ->
        whenever(store.get(any())).thenAnswer { values[it.getArgument<String>(0)].orEmpty() }
        whenever(store.contains(any())).thenAnswer { values.containsKey(it.getArgument<String>(0)) }
        doAnswer {
            values[it.getArgument(0)] = it.getArgument<String>(1)
            null
        }.whenever(store).put(any(), any())
        doAnswer {
            values.remove(it.getArgument<String>(0))
            null
        }.whenever(store).remove(any())
    }
}
