package org.octopusden.octopus.vcsfacade.service

/**
 * Which path segments Git itself would treat as `.git`, or as one of its special files, when it checks a path out.
 * This mirrors Git's `verify_path` with `core.protectNTFS` and `core.protectHFS`, both on by default, since the
 * pushed files are checked out on any platform.
 *
 * Mirrored from Git's `path.c`:
 * - `is_ntfs_dotgit`: `.git` followed only by spaces and periods, the short name `git~1` likewise, and either with an
 *   alternate data stream (`.git::$INDEX_ALLOCATION`), all case-insensitive;
 * - `is_hfs_dotgit` and `is_hfs_dot_generic`: the name with the Unicode ignorable code points of HFS+ removed;
 * - `is_ntfs_dot_generic` for `.gitmodules`, `.gitattributes`, `.gitignore` and `.mailmap`: the dotted name, the
 *   regular short name (first six letters, `~1` to `~4`) and the hashed fall-back short name (`gi7eba~1`, `gi7d29~1`,
 *   `gi250a~1`, `maba30~1`), each followed only by spaces and periods or a stream.
 */
internal object GitPathRules {
    private class Special(
        val name: String,
        val hashedPrefix: String,
    )

    private val specialFiles =
        listOf(
            Special("gitmodules", "gi7eba"),
            Special("gitattributes", "gi7d29"),
            Special("gitignore", "gi250a"),
            Special("mailmap", "maba30"),
        )

    private val IGNORABLES = (('\u200c'..'\u200f') + ('\u202a'..'\u202e') + ('\u206a'..'\u206f') + '\ufeff').toSet()

    private const val SHORT_NAME_LENGTH = 6
    private const val SHORT_NAME_SEGMENT = 8
    private const val LAST_SHORT_INDEX = '4'
    private const val LAST_HASHED_INDEX = '9'

    /** Whether [segment] is, to Git on NTFS or HFS+, the `.git` directory. */
    fun isDotGit(segment: String): Boolean =
        segment.asciiEquals(".git") ||
            ntfsDotGit(segment) ||
            withoutIgnorables(segment).asciiEquals(".git")

    /** Whether [segment] is, to Git on NTFS or HFS+, one of `.gitmodules`, `.gitattributes`, `.gitignore` or `.mailmap`. */
    fun isSpecialFile(segment: String): Boolean {
        val plain = withoutIgnorables(segment)
        return specialFiles.any { plain.asciiEquals(".${it.name}") || ntfsDot(segment, it) }
    }

    private fun ntfsDotGit(segment: String): Boolean {
        val name = segment.substringBefore(':')
        return (name.asciiStartsWith(".git") && onlySpacesAndPeriods(name, ".git".length)) ||
            (name.asciiStartsWith("git~1") && onlySpacesAndPeriods(name, "git~1".length))
    }

    private fun ntfsDot(
        segment: String,
        special: Special,
    ): Boolean {
        val name = segment.substringBefore(':')
        val dotted = ".${special.name}"
        return when {
            name.asciiStartsWith(dotted) -> onlySpacesAndPeriods(name, dotted.length)
            regularShortName(name, special) -> onlySpacesAndPeriods(name, SHORT_NAME_SEGMENT)
            else -> hashedShortName(name, special)
        }
    }

    /** `gitmod~1`: the first six letters of the name, `~` and a digit from 1 to 4. */
    private fun regularShortName(
        name: String,
        special: Special,
    ) = name.length >= SHORT_NAME_SEGMENT &&
        name.asciiStartsWith(special.name.take(SHORT_NAME_LENGTH)) &&
        name[SHORT_NAME_LENGTH] == '~' &&
        name[SHORT_NAME_LENGTH + 1] in '1'..LAST_SHORT_INDEX

    /** `gi7eba~1`: the fall-back short name, the hashed prefix, `~` and digits, eight characters in all. */
    private fun hashedShortName(
        name: String,
        special: Special,
    ): Boolean {
        val tilde = name.indexOf('~')
        val digits = name.drop(tilde + 1).take(SHORT_NAME_SEGMENT - tilde - 1)
        return tilde in 0..SHORT_NAME_LENGTH &&
            name.take(tilde).asciiEquals(special.hashedPrefix.take(tilde)) &&
            name.length >= SHORT_NAME_SEGMENT &&
            digits.isNotEmpty() &&
            digits[0] in '1'..LAST_HASHED_INDEX &&
            digits.all { it in '0'..'9' } &&
            onlySpacesAndPeriods(name, SHORT_NAME_SEGMENT)
    }

    private fun onlySpacesAndPeriods(
        name: String,
        from: Int,
    ) = name.drop(from).all { it == ' ' || it == '.' }

    /** HFS+ ignores these code points when it compares names. */
    internal fun withoutIgnorables(segment: String) = segment.filterNot { it in IGNORABLES }

    /** Whether HFS+ ignores the code point [codePoint] when it compares names. */
    internal fun isIgnorable(codePoint: Int) = codePoint <= Char.MAX_VALUE.code && codePoint.toChar() in IGNORABLES
}

// Git compares these names with ASCII-only case folding (e.g. is_ntfs_dotgit), so `.gıt` with a dotless i is not `.git`.
// Kotlin's ignoreCase folds all of Unicode and would reject such names, which Git accepts.
private fun Char.asciiLower(): Char = if (this in 'A'..'Z') this + ('a' - 'A') else this

private fun String.asciiEquals(other: String): Boolean =
    length == other.length && indices.all { this[it].asciiLower() == other[it].asciiLower() }

private fun String.asciiStartsWith(prefix: String): Boolean = length >= prefix.length && take(prefix.length).asciiEquals(prefix)
