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
        segment.equals(".git", ignoreCase = true) ||
            ntfsDotGit(segment) ||
            withoutIgnorables(segment).equals(".git", ignoreCase = true)

    /** Whether [segment] is, to Git on NTFS or HFS+, one of `.gitmodules`, `.gitattributes`, `.gitignore` or `.mailmap`. */
    fun isSpecialFile(segment: String): Boolean {
        val plain = withoutIgnorables(segment)
        return specialFiles.any { plain.equals(".${it.name}", ignoreCase = true) || ntfsDot(segment, it) }
    }

    private fun ntfsDotGit(segment: String): Boolean {
        val name = segment.substringBefore(':')
        return (name.startsWith(".git", ignoreCase = true) && onlySpacesAndPeriods(name, ".git".length)) ||
            (name.startsWith("git~1", ignoreCase = true) && onlySpacesAndPeriods(name, "git~1".length))
    }

    private fun ntfsDot(
        segment: String,
        special: Special,
    ): Boolean {
        val name = segment.substringBefore(':')
        val dotted = ".${special.name}"
        return when {
            name.startsWith(dotted, ignoreCase = true) -> onlySpacesAndPeriods(name, dotted.length)
            regularShortName(name, special) -> onlySpacesAndPeriods(name, SHORT_NAME_SEGMENT)
            else -> hashedShortName(name, special)
        }
    }

    /** `gitmod~1`: the first six letters of the name, `~` and a digit from 1 to 4. */
    private fun regularShortName(
        name: String,
        special: Special,
    ) = name.length >= SHORT_NAME_SEGMENT &&
        name.startsWith(special.name.take(SHORT_NAME_LENGTH), ignoreCase = true) &&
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
            name.take(tilde).equals(special.hashedPrefix.take(tilde), ignoreCase = true) &&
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
    private fun withoutIgnorables(segment: String) = segment.filterNot { it in IGNORABLES }
}
