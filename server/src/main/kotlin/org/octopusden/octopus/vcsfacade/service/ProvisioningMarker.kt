package org.octopusden.octopus.vcsfacade.service

/**
 * The marker a provisioned repository's root commit carries as a trailer, `Provisioning-Marker: <marker>`.
 */
object ProvisioningMarker {
    /**
     * The trailer key the state read looks for.
     */
    const val TRAILER_KEY = "Provisioning-Marker"

    private val trailerLine = Regex("^([A-Za-z0-9][A-Za-z0-9-]*)[ \\t]*:(.*)$")

    /**
     * The value of the marker trailer, or `null` when there is none.
     *
     * Follows Git's trailer block rule, simplified: the trailer block is the last paragraph, it is preceded by a blank
     * line (so the subject is never a trailer block), and every line in it is a `Key: value` line or a continuation
     * line starting with whitespace. Any other line means there is no trailer block. Git also accepts a block where
     * at least a quarter of the lines are trailers if it holds a Git-generated one such as `Signed-off-by`; this
     * deliberately does not. The key matches without regard to case, the value is trimmed, other trailers are
     * ignored. With several marker trailers the last one counts.
     */
    fun parse(message: String?): String? {
        if (message.isNullOrBlank()) return null
        val lines = message
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .trimEnd()
            .split('\n')
        val blankIndex = lines.indexOfLast { it.isBlank() }
        if (lines.take(blankIndex + 1).all { it.isBlank() }) return null
        val trailers = mutableListOf<Pair<String, StringBuilder>>()
        for (line in lines.drop(blankIndex + 1)) {
            if (line.first().isWhitespace()) {
                trailers
                    .lastOrNull()
                    ?.second
                    ?.append('\n')
                    ?.append(line) ?: return null
            } else {
                val (key, value) = trailerLine.matchEntire(line)?.destructured ?: return null
                trailers += key to StringBuilder(value)
            }
        }
        return trailers
            .lastOrNull { (key, _) -> key.equals(TRAILER_KEY, ignoreCase = true) }
            ?.second
            ?.toString()
            ?.replace(Regex("\\s*\\n\\s*"), " ")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
    }
}
