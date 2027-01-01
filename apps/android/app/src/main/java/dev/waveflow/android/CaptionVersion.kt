package dev.waveflow.android

private val releaseSources = listOf(
    Regex("""\bweb[ ._-]?(?:dl|rip)\b""", RegexOption.IGNORE_CASE),
    Regex("""\b(?:blu[ ._-]?ray|bd[ ._-]?(?:rip|remux))\b""", RegexOption.IGNORE_CASE),
    Regex("""\b(?:hdtv|tvrip)\b""", RegexOption.IGNORE_CASE),
    Regex("""\bdvd(?:rip)?\b""", RegexOption.IGNORE_CASE),
)
private val editionNames = listOf("extended", "director's cut", "theatrical", "uncut", "加长版", "导演剪辑版")

internal fun versionFit(version: String, candidate: String): Int {
    if (version.isBlank()) { return 0 }
    val source = releaseSources.indexOfFirst { it.containsMatchIn(version) }
    val other = releaseSources.indexOfFirst { it.containsMatchIn(candidate) }
    val edition = editionNames.indexOfFirst { version.contains(it, true) }
    val match = editionNames.indexOfFirst { candidate.contains(it, true) }
    if (source >= 0 && other >= 0 && source != other || edition >= 0 && match >= 0 && edition != match) {
        return -1
    }
    return when {
        edition >= 0 && edition == match -> 2
        source >= 0 && source == other -> 1
        else -> 0
    }
}
