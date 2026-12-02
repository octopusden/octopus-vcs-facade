package org.octopusden.octopus.vcsfacade.service

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

class GitPathRulesTest {
    @ParameterizedTest
    @ValueSource(
        strings = [
            ".git", ".GIT", ".GiT", ".git.", ".git ", ".git. .", ".git...", "git~1", "GIT~1", "git~1.", "git~1 ",
            ".git::\$INDEX_ALLOCATION", ".git:stream", ".git.:x", ".g\u200cit", ".git\u200d", "\ufeff.git", ".GiT\u202e", ".\u206agit",
        ],
    )
    fun `what Git treats as the git directory is recognised`(segment: String) = assertTrue(GitPathRules.isDotGit(segment), segment)

    @ParameterizedTest
    @ValueSource(
        strings = [
            ".github", ".gitkeep", ".gitignore", ".gitmodules", "git~2", "git~10", "git", ".gi t", ".git-x", ".gitx", "xgit~1",
            "aux.c", "CON",
            "a:b", ".g\u200bit", "", ".", "..", "a.git",
            // Git folds case for ASCII only: a dotless i (U+0131) or a capital dotted I (U+0130) is not `i`.
            ".g\u0131t", ".G\u0130T", "g\u0131t~1",
        ],
    )
    fun `names Git allows are not the git directory`(segment: String) = assertFalse(GitPathRules.isDotGit(segment), segment)

    @ParameterizedTest
    @ValueSource(
        strings = [
            ".gitmodules", ".GITMODULES", "gitmod~1", "GITMOD~4", ".gitmodules.", ".gitmodules ", ".gitmodules::\$DATA",
            "gi7eba~1", "GI7EBA~9",
            ".gitattributes", "gitatt~1", "gi7d29~1", ".gitignore", "gitign~2", "gi250a~1", ".mailmap", "mailma~3", "maba30~1",
            ".g\u200citmodules", "\ufeff.mailmap", "~1234567",
        ],
    )
    fun `Git's special files, with their NTFS and HFS names, are recognised`(segment: String) =
        assertTrue(GitPathRules.isSpecialFile(segment), segment)

    @ParameterizedTest
    @ValueSource(
        strings = [
            "gitmodules", ".gitkeep", "gitmod~5", "gitmod~", "gitmod~1x", ".gitignorex", "readme", "mailmap", ".mailmapx",
            "gi7eba", "gi7eba~", "aux.c",
            ".git", "a:b", "",
            // Unicode would fold these to the special names; Git doesn't (U+0131 dotless i, U+0130 dotted capital I).
            ".g\u0131tmodules", ".G\u0130TATTRIBUTES", ".g\u0131tignore",
        ],
    )
    fun `other names are not special files`(segment: String) = assertFalse(GitPathRules.isSpecialFile(segment), segment)
}
