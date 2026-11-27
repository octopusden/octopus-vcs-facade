package org.octopusden.octopus.vcsfacade.service

/**
 * The marker a provisioned repository's root commit carries as a trailer, `Provisioning-Marker: <marker>`.
 */
object ProvisioningMarker {
    /**
     * The trailer key the state read looks for.
     */
    const val TRAILER_KEY = "Provisioning-Marker"

    private const val COMMENT_PREFIX = "#"
    private const val DEFAULT_COMMIT_MESSAGE = "Initial content"

    private val trailerLine = Regex("([A-Za-z0-9][A-Za-z0-9-]*)[ \\t]*:([^\n]*)")

    // Prefixes of the trailer lines Git generates itself, matched case-sensitively like Git does
    private val GIT_GENERATED_PREFIXES = listOf("Signed-off-by: ", "(cherry picked from commit ")

    /**
     * The message of the root commit: [message] (or a default when null or blank), a blank line, then the
     * trailer. The trailer is always the last paragraph, so [parse] finds this marker even when [message] ends
     * in a trailer of its own.
     */
    fun commitMessage(
        message: String?,
        marker: String,
    ): String = "${message?.trimEnd()?.takeIf { it.isNotBlank() } ?: DEFAULT_COMMIT_MESSAGE}\n\n$TRAILER_KEY: $marker"

    /**
     * The value of the marker trailer, or `null` when there is none.
     *
     * Follows Git's trailer block rule: the trailer block is the last paragraph, it is preceded by a blank line (so
     * the subject is never a trailer block), and it counts as a trailer block when either all of its lines are
     * trailers, or it holds a Git-generated trailer (`Signed-off-by: ` or `(cherry picked from commit `) and at least
     * a quarter of its lines are trailers. A trailer line is a `Key: value` line or a Git-generated one; a line
     * starting with whitespace continues the preceding trailer, and counts as prose after a non-trailer line or at
     * the start. The key matches without regard to case, continuation lines are joined with a single space, the value
     * is trimmed, other trailers are ignored. Lines starting with `#` are comments and ignored, as in Git: they count
     * neither as trailer nor as prose, trailing ones are dropped, and a continuation line right after one counts as
     * prose. With several marker trailers the last one counts.
     */
    fun parse(message: String?): String? {
        if (message.isNullOrBlank()) return null
        val lines = message
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .split('\n')
            .dropLastWhile { it.isBlank() || isComment(it) }
        val blankIndex = lines.indexOfLast { it.isBlank() }
        if (lines.take(blankIndex + 1).all { it.isBlank() }) return null
        val block = classify(lines.drop(blankIndex + 1))
        if (!block.isValid()) return null
        return block.trailers
            .lastOrNull { (key, _) -> key.equals(TRAILER_KEY, ignoreCase = true) }
            ?.second
            ?.toString()
            ?.replace(Regex("\\s*\\n\\s*"), " ")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
    }

    private fun isComment(line: String) = line.startsWith(COMMENT_PREFIX)

    // key is null for Git-generated lines without a Key: value shape
    private class TrailerBlock(
        val trailers: List<Pair<String?, StringBuilder>>,
        val trailerLines: Int,
        val nonTrailerLines: Int,
        val recognized: Boolean,
    ) {
        fun isValid() = (trailerLines > 0 && nonTrailerLines == 0) || (recognized && trailerLines * 3 >= nonTrailerLines)
    }

    private sealed interface BlockLine {
        object Comment : BlockLine

        object Continuation : BlockLine

        object Prose : BlockLine

        class Trailer(
            val key: String?,
            val value: String,
            val generated: Boolean,
        ) : BlockLine
    }

    private fun classifyLine(
        line: String,
        previousIsTrailer: Boolean,
    ): BlockLine {
        val match = trailerLine.matchEntire(line)
        val generated = GIT_GENERATED_PREFIXES.any { line.startsWith(it) }
        return when {
            isComment(line) -> BlockLine.Comment
            line.first().isWhitespace() -> if (previousIsTrailer) BlockLine.Continuation else BlockLine.Prose
            match != null || generated ->
                BlockLine.Trailer(match?.groupValues?.get(1), match?.groupValues?.get(2) ?: "", generated)
            else -> BlockLine.Prose
        }
    }

    private fun appendContinuation(
        value: StringBuilder,
        line: String,
    ) {
        value.append('\n').append(line)
    }

    private fun classify(blockLines: List<String>): TrailerBlock {
        val trailers = mutableListOf<Pair<String?, StringBuilder>>()
        var trailerLines = 0
        var nonTrailerLines = 0
        var recognized = false
        var previousIsTrailer = false
        for (line in blockLines) {
            when (val kind = classifyLine(line, previousIsTrailer)) {
                BlockLine.Comment -> previousIsTrailer = false
                BlockLine.Continuation -> appendContinuation(trailers.last().second, line)
                BlockLine.Prose -> {
                    nonTrailerLines++
                    previousIsTrailer = false
                }
                is BlockLine.Trailer -> {
                    trailerLines++
                    recognized = recognized || kind.generated
                    trailers += kind.key to StringBuilder(kind.value)
                    previousIsTrailer = true
                }
            }
        }
        return TrailerBlock(trailers, trailerLines, nonTrailerLines, recognized)
    }
}
