package me.ash.reader.infrastructure.net

/** Remove directory separators without changing a query or fragment value. */
internal fun String.trimEndpointPathSlashes(): String {
    val endpoint = trim()
    val suffixStart = endpoint.indexOfAny(charArrayOf('?', '#'))
    if (suffixStart < 0) return endpoint.trimEnd('/')
    return endpoint.substring(0, suffixStart).trimEnd('/') + endpoint.substring(suffixStart)
}
