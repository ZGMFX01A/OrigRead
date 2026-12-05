package me.ash.reader.infrastructure.backup

import java.net.URI
import java.net.URISyntaxException
import me.ash.reader.infrastructure.net.trimEndpointPathSlashes

/** Compare the saved credential destination without changing the request URL. */
internal fun sameBackupEndpoint(first: String, second: String): Boolean {
    val old = first.trimEndpointPathSlashes()
    val restored = second.trimEndpointPathSlashes()
    if (old == restored) return true
    return try {
        // URI equality ignores scheme and host case, but preserves case in paths and queries.
        URI(old) == URI(restored)
    } catch (_: URISyntaxException) {
        false
    }
}
