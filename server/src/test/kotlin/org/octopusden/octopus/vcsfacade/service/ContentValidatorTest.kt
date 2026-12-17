package org.octopusden.octopus.vcsfacade.service

import org.apache.commons.compress.archivers.zip.UnicodePathExtraField
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.octopusden.octopus.vcsfacade.client.common.exception.InvalidContentException
import org.octopusden.octopus.vcsfacade.exception.ContentTooLargeException
import org.octopusden.octopus.vcsfacade.service.ZipContentEntry.Type
import java.io.ByteArrayOutputStream
import java.time.Duration
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ContentValidatorTest {
    private val validator = ContentValidator(maxContentBytes = 1024 * 1024)

    private fun rejected(
        bytes: ByteArray,
        by: ContentValidator = validator,
    ) = assertThrows(InvalidContentException::class.java) { by.validate(bytes) }

    private fun rejectedNaming(
        name: String,
        bytes: ByteArray,
    ) = assertTrue(rejected(bytes).message!!.contains(name), "the message does not name $name")

    @Test
    fun `bytes that are not a zip, and an empty upload, are rejected`() {
        assertTrue(rejected("this is not a zip".toByteArray()).message!!.contains("zip", ignoreCase = true))
        rejected(ByteArray(0))
    }

    @ParameterizedTest
    @ValueSource(strings = [".git/config", "a/.git/HEAD", "a/b/.git/x", ".git", "a/.git", "a/../.git/config", ".GIT/config"])
    fun `an entry with a dot git segment is rejected and named`(name: String) =
        rejectedNaming(name, TestZips.zip { file("fine.txt").file(name) })

    @ParameterizedTest
    @ValueSource(
        strings = [
            ".git.", ".git ", "a/.git. ./x", "git~1/config", "a/GIT~1/x", ".git::\$INDEX_ALLOCATION/x", ".git:x",
            "\ufeff.git/config", "a/.g\u200cit/HEAD",
        ],
    )
    fun `a lookalike of the git directory is rejected and named`(name: String) {
        val exception = rejected(TestZips.zip { file("fine.txt").file(name) })
        assertTrue(exception.message!!.contains("`.git` path segment"), exception.message)
    }

    @Test
    fun `a symlink target with a git lookalike is rejected`() {
        rejected(TestZips.zip { symlink("l", "a/.git./x") })
        rejected(TestZips.zip { symlink("l", "git~1") })
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            ".gitmodules", "a/.gitattributes", ".gitignore", ".mailmap", "gitmod~1", "gi7eba~1", ".GITMODULES.", ".gitmodules::\$DATA",
        ],
    )
    fun `a symlink named like a Git special file is rejected, a regular file of that name is fine`(name: String) {
        val exception = rejected(TestZips.zip { symlink(name, "target.txt") })
        assertTrue(exception.message!!.contains("special file"), exception.message)
        assertEquals(1, validator.validate(TestZips.zip { file(name) }).entries.size)
    }

    @Test
    fun `names Git allows are accepted, Windows reserved names too`() {
        val zip = validator.validate(
            TestZips.zip {
                file(
                    ".github/workflows/ci.yml",
                ).file(".gitkeep").file("git~2/x").file("aux.c").file("CON").symlink("link", ".gitkeep")
            },
        )
        assertEquals(6, zip.entries.size)
    }

    @Test
    fun `files merely named like git files are fine`() {
        val zip = validator.validate(TestZips.zip { file(".gitignore").file(".github/workflows/ci.yml").file("a/.gitattributes") })
        assertEquals(listOf(".gitignore", ".github/workflows/ci.yml", "a/.gitattributes"), zip.entries.map { it.path })
    }

    @ParameterizedTest
    @ValueSource(strings = ["/x", "C:/x", "c:/dir/x", "/etc/passwd"])
    fun `an absolute path is rejected and named`(name: String) = rejectedNaming(name, TestZips.zip { file(name) })

    @ParameterizedTest
    @ValueSource(strings = ["../outside.txt", "a/../../outside.txt", "a/b/../../../x", "a/..\\..\\x", "x/y\\..\\..\\..\\z", ".."])
    fun `a path escaping the root is rejected and named`(name: String) = rejectedNaming(name, TestZips.zip { file(name) })

    @Test
    fun `dot dot that stays inside the root is normalised`() {
        val zip = validator.validate(TestZips.zip { file("a/../b.txt").file("c/./d.txt") })
        assertEquals(listOf("b.txt", "c/d.txt"), zip.entries.map { it.path })
    }

    @ParameterizedTest
    @ValueSource(strings = ["../x", "../../x", "/etc/passwd", "a/../../x", "C:/x", "..\\x"])
    fun `a symlink pointing outside the root is rejected and named`(target: String) =
        rejectedNaming("link", TestZips.zip { file("ok.txt").symlink("link", target) })

    @Test
    fun `a symlink pointing outside from a subdirectory is rejected`() {
        // a/b/link -> ../../../x climbs out of the root
        rejected(TestZips.zip { symlink("a/b/link", "../../../x") })
    }

    @Test
    fun `symlinks inside the root are kept as symlinks`() {
        val zip = validator.validate(
            TestZips.zip {
                file("target.txt")
                symlink("link", "target.txt")
                symlink("a/up", "../target.txt")
            },
        )
        val links = zip.entries.filter { it.type == Type.SYMLINK }
        assertEquals(listOf("link", "a/up"), links.map { it.path })
        assertEquals("target.txt".length.toLong(), links.first().size)
    }

    @Test
    fun `symlinks that climb out of the root through each other are rejected, in either order`() {
        val first = rejected(TestZips.zip { symlink("a", ".").symlink("b", "a/..") })
        assertTrue(first.message!!.contains("'b'"), first.message)
        rejected(TestZips.zip { symlink("b", "a/..").symlink("a", ".") })
        rejected(TestZips.zip { symlink("d/up", "..").symlink("x", "d/up/..") })
    }

    @Test
    fun `a target whose parent steps go through another symlink is judged after following it, in either order`() {
        // a -> dir/sub, so a/../.. is dir/sub/../.., the root: inside, though a plain reading of b climbs out
        validator.validate(TestZips.zip { directory("dir/sub/").symlink("a", "dir/sub").symlink("b", "a/../..") })
        validator.validate(TestZips.zip { directory("dir/sub/").symlink("b", "a/../..").symlink("a", "dir/sub") })
        rejected(TestZips.zip { directory("dir/sub/").symlink("a", "dir/sub").symlink("b", "a/../../..") })
    }

    @Test
    fun `a legitimate chain of symlinks is accepted, a dangling target inside the root too`() {
        val zip = validator.validate(
            TestZips.zip {
                symlink("x", "lib/file")
                symlink("lib", "sub")
                symlink("sub", "real")
                file("real/file")
                symlink("dangling", "nowhere/at/all")
            },
        )
        assertEquals(listOf("x", "lib", "sub", "real/file", "dangling"), zip.entries.map { it.path })
    }

    @Test
    fun `a symlink that climbs out only where the file system ignores case is rejected`() {
        // On a case-insensitive checkout D is d, which is '.', so D/.. is above the root.
        val first = rejected(TestZips.zip { symlink("d", ".").symlink("x", "D/..") })
        assertTrue(first.message!!.contains("'x'"), first.message)
        rejected(TestZips.zip { symlink("x", "D/..").symlink("d", ".") })
        // the folded name is also found through a directory
        rejected(TestZips.zip { directory("a/").symlink("a/d", ".").symlink("a/x", "D/../../..") })
    }

    @Test
    fun `a case-folded symlink that stays inside is accepted`() {
        validator.validate(TestZips.zip { directory("sub/").symlink("d", "sub").symlink("x", "D/..") })
    }

    @Test
    fun `a symlink that climbs out only where the file system ignores Unicode normalization is rejected`() {
        // NFC and NFD spellings of e-acute are one entry on macOS, so the link to '.' makes x/.. climb out of the root.
        rejected(TestZips.zip { symlink("\u00e9", ".").symlink("x", "e\u0301/..") })
        rejected(TestZips.zip { symlink("e\u0301", ".").symlink("x", "\u00e9/..") })
    }

    @Test
    fun `a symlink that climbs out only where the file system ignores HFS ignorable characters is rejected`() {
        rejected(TestZips.zip { symlink("d", ".").symlink("x", "d\u200c/..") })
    }

    @Test
    fun `a normalized symlink that stays inside is accepted`() {
        validator.validate(TestZips.zip { directory("sub/").symlink("\u00e9", "sub").symlink("x", "e\u0301/..") })
    }

    @Test
    fun `a symlink through names that differ only in case is rejected, exact or not, in any entry order`() {
        // d and D may be kept apart or merged by a checkout, so no link can be resolved through either
        rejected(TestZips.zip { directory("sub/").symlink("d", ".").symlink("D", "sub").symlink("x", "D/..") })
        rejected(TestZips.zip { directory("sub/").symlink("D", "sub").symlink("d", ".").symlink("x", "D/..") })
        rejected(TestZips.zip { directory("sub/").symlink("D", "sub").symlink("d", ".").symlink("x", "d/..") })
        val message = rejected(TestZips.zip { directory("d/").directory("D/").symlink("x", "d/..") }).message!!
        assertTrue(message.contains("cannot tell apart"), message)
    }

    @Test
    fun `a symlink inside a directory whose name differs from a sibling only in case is rejected, in any entry order`() {
        val first = TestZips.zip { symlink("d/x", "y/../..").symlink("D/y", ".") }
        val second = TestZips.zip { symlink("D/y", ".").symlink("d/x", "y/../..") }
        val message = rejected(first).message!!
        assertTrue(message.contains("'d/x'"), message)
        assertTrue(message.contains("cannot tell apart"), message)
        val reversed = rejected(second).message!!
        // D/y is a link inside an ambiguous directory too, and comes first here
        assertTrue(reversed.contains("cannot tell apart"), reversed)
    }

    @Test
    fun `a symlink below a directory whose name differs from a sibling only in case is rejected`() {
        val message = rejected(TestZips.zip { symlink("d/sub/x", "../y/../..").symlink("D/y", ".") }).message!!
        assertTrue(message.contains("'d/sub/x'"), message)
    }

    @Test
    fun `a symlink through names that differ only in Unicode normalization is rejected, exact or not, in any entry order`() {
        val first = TestZips.zip { directory("sub/").symlink("\u00e9", "sub").symlink("e\u0301", ".").symlink("x", "\u00c9/..") }
        val second = TestZips.zip { directory("sub/").symlink("e\u0301", ".").symlink("\u00e9", "sub").symlink("x", "\u00c9/..") }
        rejected(first)
        rejected(second)
        rejected(TestZips.zip { directory("sub/").symlink("\u00e9", "sub").symlink("e\u0301", ".").symlink("x", "\u00e9/..") })
    }

    @Test
    fun `names that differ only in case are accepted when no symlink goes through them`() {
        validator.validate(TestZips.zip { file("a").file("A").symlink("link", "other") })
        validator.validate(TestZips.zip { file("d/f").file("D/f").symlink("link", "other") })
    }

    @Test
    fun `a dangling target with no case-folded match is still allowed, and both names stay legal paths`() {
        validator.validate(TestZips.zip { symlink("p", "X/y").file("a").file("A") })
    }

    @Test
    fun `an entry name with a run of more than 30 combining characters is rejected, 30 are accepted`() {
        val marks = "\u0301"
        validator.validate(TestZips.zip { file("e" + marks.repeat(30)) })
        val message = rejected(TestZips.zip { file("dir/e" + marks.repeat(31)) }).message!!
        assertTrue(message.contains("more than 30 combining characters"), message)
        // Marks outside the BMP count as one each, and a base character in between starts a new run.
        rejected(TestZips.zip { file("e" + "\uD834\uDD65".repeat(31)) })
        validator.validate(TestZips.zip { file("e" + marks.repeat(30) + "e" + marks.repeat(30)) })
        // An HFS+ ignorable is removed before normalization, so it does not end a run.
        rejected(TestZips.zip { file("e" + marks.repeat(20) + "\u200c" + marks.repeat(20)) })
    }

    @Test
    fun `a symlink target with a run of more than 30 combining characters is rejected, 30 are accepted`() {
        val marks = "\u0301"
        validator.validate(TestZips.zip { symlink("link", "a/e" + marks.repeat(30) + "/..") })
        val message = rejected(TestZips.zip { symlink("link", "a/e" + marks.repeat(31) + "/..") }).message!!
        assertTrue(message.contains("more than 30 combining characters"), message)
        rejected(TestZips.zip { symlink("link", "a/e" + marks.repeat(20) + "\u200c" + marks.repeat(20) + "/..") })
    }

    @Test
    fun `an entry name segment of more than 255 bytes is rejected, 255 are accepted`() {
        validator.validate(TestZips.zip { file("a".repeat(255)) })
        val message = rejected(TestZips.zip { file("a".repeat(256)) }).message!!
        assertTrue(message.contains("path segment longer than 255 bytes"), message)
        rejected(TestZips.zip { file("dir/" + "a".repeat(256) + "/f") })
        rejected(TestZips.zip { file("dir\\" + "a".repeat(256)) })
    }

    @Test
    fun `segment bytes are counted in UTF-8, not characters`() {
        validator.validate(TestZips.zip { file("\u00e9".repeat(127)) })
        rejected(TestZips.zip { file("\u00e9".repeat(128)) })
    }

    @Test
    fun `a symlink target segment of more than 255 bytes is rejected, 255 are accepted`() {
        validator.validate(TestZips.zip { symlink("link", "a/" + "b".repeat(255) + "/..") })
        val message = rejected(TestZips.zip { symlink("link", "a/" + "b".repeat(256) + "/..") }).message!!
        assertTrue(message.contains("path segment longer than 255 bytes"), message)
        validator.validate(TestZips.zip { symlink("link", "\u00e9".repeat(127)) })
        rejected(TestZips.zip { symlink("link", "\u00e9".repeat(128)) })
    }

    @ParameterizedTest
    @ValueSource(strings = ["..\u0000/inside", "a\u0000b", "\u0000"])
    fun `a symlink target with a NUL is rejected, since checkout would cut it there`(target: String) {
        val message = rejected(TestZips.zip { symlink("link", target) }).message!!
        assertTrue(message.contains("NUL"), message)
    }

    @Test
    fun `an entry name with a NUL is rejected`() {
        val message = rejected(TestZips.zip { file("a\u0000b.txt") }).message!!
        assertTrue(message.contains("NUL"), message)
    }

    @Test
    fun `an entry name that is not valid UTF-8 is rejected, not silently renamed`() {
        val message = rejected(TestZips.zip { rawName(byteArrayOf('a'.code.toByte(), 0xFF.toByte())) }).message!!
        assertTrue(message.contains("not valid UTF-8"), message)
        // Two different bad names must not collapse into one and be reported as a duplicate.
        val both = rejected(
            TestZips.zip {
                rawName(byteArrayOf('a'.code.toByte(), 0xFE.toByte()))
                rawName(byteArrayOf('a'.code.toByte(), 0xFF.toByte()))
            },
        ).message!!
        assertTrue(both.contains("not valid UTF-8"), both)
    }

    @Test
    fun `a legacy code page name is rejected, since its code page can't be told from the bytes`() {
        // `café.txt` in CP437 (0x82 is é there, but it is another letter in CP866 or CP1252)
        val cp437 = byteArrayOf(99, 97, 102, -126, 46, 116, 120, 116)
        assertTrue(rejected(TestZips.zip { rawName(cp437) }).message!!.contains("not valid UTF-8"))
    }

    @Test
    fun `a Unicode path field is trusted only when the library used it, and only when it is valid UTF-8`() {
        val legacy = byteArrayOf(99, 97, 102, -126)
        // A matching field supplies the name: accepted under it.
        val good = UnicodePathExtraField("café", legacy)
        assertEquals(listOf("café"), validator.validate(TestZips.zip { rawName(legacy, unicodePath = good) }).entries.map { it.path })
        // A field whose CRC doesn't match the raw name is ignored, so the raw (non-UTF-8) name is judged.
        val stale = UnicodePathExtraField("café", legacy).apply { nameCRC32 = 0 }
        rejected(TestZips.zip { rawName(legacy, unicodePath = stale) })
        // A matching field whose own bytes are not valid UTF-8.
        val malformed = UnicodePathExtraField("café", legacy).apply { unicodeName = byteArrayOf(97, -1) }
        rejected(TestZips.zip { rawName(legacy, unicodePath = malformed) })
    }

    @Test
    fun `a valid non-ASCII entry name is accepted`() {
        assertEquals(listOf("café/ünïcødé.txt"), validator.validate(TestZips.zip { file("café/ünïcødé.txt") }).entries.map { it.path })
    }

    @Test
    fun `a symlink target that is not valid UTF-8 is rejected`() {
        val message = rejected(TestZips.zip { symlinkBytes("link", byteArrayOf('a'.code.toByte(), 0xFF.toByte())) }).message!!
        assertTrue(message.contains("not valid UTF-8"), message)
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `a chain of 40 symlinks is accepted and one of 41 is rejected, in either order`(reverse: Boolean) {
        fun chain(count: Int) =
            TestZips.zip {
                file("target.txt", "data")
                val indices = if (reverse) (count downTo 1) else (1..count)
                indices.forEach { symlink("l$it", if (it == count) "target.txt" else "l${it + 1}") }
            }
        validator.validate(chain(40))
        assertTrue(rejected(chain(41)).message!!.contains("more than 40 symlinks"))
    }

    @Test
    fun `symlinks that loop are rejected`() {
        val message = rejected(TestZips.zip { symlink("a", "b").symlink("b", "a") }).message!!
        assertTrue(message.contains("loop"), message)
        rejected(TestZips.zip { symlink("self", "self") })
    }

    @Test
    fun `a name that only Unicode case folding makes into git is kept, as Git keeps it`() {
        // `.gıt` has a dotless i (U+0131): Git compares ASCII case only, so this is an ordinary directory.
        val zip = validator.validate(TestZips.zip { file(".g\u0131t/file") })
        assertEquals(listOf(".g\u0131t/file"), zip.entries.map { it.path })
    }

    @Test
    fun `a whitespace symlink target is a file name and kept, only an empty target is missing`() {
        val zip = validator.validate(TestZips.zip { file(" ", "data").symlink("link", " ") })
        assertEquals(listOf(" ", "link"), zip.entries.map { it.path })
        val message = rejected(TestZips.zip { symlink("link", "") }).message!!
        assertTrue(message.contains("no target"), message)
    }

    @Test
    fun `a dangling target is followed by depth, so an escape behind it is still found`() {
        rejected(TestZips.zip { symlink("l", "missing/../../x") })
        rejected(TestZips.zip { symlink("d/l", "a/b/../../../../x") })
        validator.validate(TestZips.zip { symlink("l", "missing/../x").symlink("d/m", "a/b/../../../x") })
    }

    @Test
    fun `a very deep entry name validates quickly`() {
        val deep = List(20_000) { "a" }.joinToString("/") + "/f"
        assertTimeoutPreemptively(Duration.ofSeconds(5)) {
            assertEquals(1, validator.validate(TestZips.zip { file(deep).directory("a/") }).entries.size)
        }
    }

    @Test
    fun `many symlinks with long targets are checked within the step budget, and fast`() {
        val target = List(1500) { "a" }.joinToString("/")
        val zip = TestZips.zip { (1..300).forEach { symlink("l$it", target) } }
        assertTimeoutPreemptively(Duration.ofSeconds(5)) { validator.validate(zip) }
        // The same links, chained through one another, cost hops times the target length each.
        val chained = TestZips.zip { (1..300).forEach { symlink("c$it", "c${it % 300 + 1}/$target") } }
        assertTimeoutPreemptively(Duration.ofSeconds(10)) { rejected(chained) }
    }

    @Test
    fun `symlinks that take too many steps to check are rejected`() {
        val zip = TestZips.zip { (1..10).forEach { symlink("l$it", "a/b/c/d") } }
        val small = ContentValidator(1024 * 1024, ContentValidator.MAX_ENTRIES, 20)
        assertTrue(rejected(zip, small).message!!.contains("too many steps"))
        ContentValidator(1024 * 1024, ContentValidator.MAX_ENTRIES, 1000).validate(zip)
    }

    @Test
    fun `the walk up through the link's own directories counts towards the step budget`() {
        // 4 ancestor steps (c, b, a, root) and 1 target segment; without the ancestor steps it would cost 1.
        val zip = TestZips.zip { symlink("a/b/c/l", "x") }
        ContentValidator(1024 * 1024, ContentValidator.MAX_ENTRIES, 5).validate(zip)
        val small = ContentValidator(1024 * 1024, ContentValidator.MAX_ENTRIES, 4)
        assertTrue(rejected(zip, small).message!!.contains("too many steps"))
    }

    @Test
    fun `a file then a directory of the same path is rejected`() {
        rejected(TestZips.zip { file("a").directory("a/") })
        rejected(TestZips.zip { symlink("a", "b").directory("a/") })
    }

    @Test
    fun `a directory named twice is rejected, also after normalisation`() {
        rejected(TestZips.zip { directory("a/").directory("a/./") })
        rejected(TestZips.zip { directory("a/").directory("a/") })
    }

    @Test
    fun `a directory entry with data is rejected`() {
        val message = rejected(TestZips.zip { directory("a/", "data") }).message!!
        assertTrue(message.contains("directory with content"), message)
    }

    @Test
    fun `the root directory entry is measured and claimed once`() {
        val message = rejected(TestZips.zip { directory("./", "data") }).message!!
        assertTrue(message.contains("directory with content"), message)
        rejected(TestZips.zip { directory("./").directory("./") })
        rejected(TestZips.zip { directory("./").directory("a/../") })
        rejected(TestZips.zip { directory("./", "0".repeat(2500)) }, ContentValidator(maxContentBytes = 200))
        assertEquals(listOf("a/x"), validator.validate(TestZips.zip { directory("./").file("a/x") }).entries.map { it.path })
    }

    @Test
    fun `a directory below a file is rejected`() {
        rejected(TestZips.zip { file("a").directory("a/b/") })
    }

    @Test
    fun `a directory entry before or after the files below it is fine, and it is no entry itself`() {
        assertEquals(listOf("a/x"), validator.validate(TestZips.zip { file("a/x").directory("a/") }).entries.map { it.path })
        assertEquals(listOf("a/x"), validator.validate(TestZips.zip { directory("a/").file("a/x") }).entries.map { it.path })
    }

    @Test
    fun `a zip that holds no files is rejected`() {
        listOf(
            TestZips.zip { },
            TestZips.zip { directory("src/").directory("docs/") },
            TestZips.zip { directory("./") },
        ).forEach { assertEquals("The zip holds no files", rejected(it).message) }
    }

    @Test
    fun `a directory entry plus one file passes`() {
        assertEquals(listOf("src/a.txt"), validator.validate(TestZips.zip { directory("src/").file("src/a.txt") }).entries.map { it.path })
    }

    @Test
    fun `the bytes of a directory entry count towards the inflated total`() {
        rejected(TestZips.zip { directory("a/", "0".repeat(2500)) }, ContentValidator(maxContentBytes = 200))
    }

    @Test
    fun `a valid zip yields its entries with their modes, without directories`() {
        val zip = validator.validate(
            TestZips.zip {
                directory("scripts")
                executable("scripts/run.sh")
                file("README.md")
                symlink("docs-link", "README.md")
            },
        )
        assertEquals(
            listOf(
                ZipContentEntry("scripts/run.sh", Type.EXECUTABLE, "#!/bin/sh\n".length.toLong()),
                ZipContentEntry("README.md", Type.REGULAR, "content of README.md".length.toLong()),
                ZipContentEntry("docs-link", Type.SYMLINK, "README.md".length.toLong()),
            ),
            zip.entries,
        )
    }

    @Test
    fun `entries without Unix modes are regular files`() {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use {
            it.putNextEntry(ZipEntry("plain.txt"))
            it.write("x".toByteArray())
            it.closeEntry()
        }
        assertEquals(
            Type.REGULAR,
            validator
                .validate(out.toByteArray())
                .entries
                .single()
                .type,
        )
    }

    @Test
    fun `the file contents can be read back`() {
        val zip = validator.validate(TestZips.zip { file("a.txt", "hello").symlink("l", "a.txt") })
        val read = mutableMapOf<String, String>()
        zip.forEachFile { entry, stream -> read[entry.path] = String(stream.readBytes()) }
        assertEquals(mapOf("a.txt" to "hello", "l" to "a.txt"), read)
    }

    @Test
    fun `an entry below a file or symlink is rejected`() {
        rejected(TestZips.zip { file("a").file("a/b") })
        rejected(TestZips.zip { symlink("dir", "other").file("dir/x") })
    }

    @Test
    fun `the same path twice is rejected, also after normalisation`() {
        rejected(TestZips.zip { file("a.txt").file("a.txt") })
        rejected(TestZips.zip { file("a.txt").file("b/../a.txt") })
        rejected(TestZips.zip { file("a/b.txt").file("a//b.txt") })
    }

    @Test
    fun `the first offending entry is the one named`() {
        val exception = rejected(TestZips.zip { file("ok.txt").file("../first").file(".git/second") })
        assertTrue(exception.message!!.contains("../first"), exception.message)
        assertFalse(exception.message!!.contains(".git/second"), exception.message)
    }

    @Test
    fun `control characters in an entry name are escaped in the message`() {
        val exception = rejected(TestZips.zip { file("evil\nname\r\u2028\u007f/../../x") })
        val message = exception.message!!
        assertTrue(message.none { it < ' ' || it == '\u007f' || it == '\u2028' }, message)
        assertTrue(message.contains("evil\\u000aname\\u000d\\u2028\\u007f"), message)
    }

    @Test
    fun `a very long entry name is cut in the message`() {
        val message = rejected(TestZips.zip { file("../" + "n".repeat(1000)) }).message!!
        assertTrue(message.length < 400, "${message.length}")
    }

    @Test
    fun `an upload over the size limit is too large, one at the limit is not`() {
        assertThrows(ContentTooLargeException::class.java) { ContentValidator(maxContentBytes = 100).validate(ByteArray(101)) }
        val bytes = TestZips.zip { file("a.txt", "x") }
        ContentValidator(maxContentBytes = bytes.size.toLong()).validate(bytes)
    }

    @Test
    fun `a zip that inflates past ten times the limit is rejected`() {
        val bomb = TestZips.zip { file("zeros.bin", "0".repeat(2500)) }
        assertTrue(bomb.size < 200, "the sample must be small enough to pass the upload limit: ${bomb.size}")
        val message = rejected(bomb, ContentValidator(maxContentBytes = 200)).message!!
        assertTrue(message.contains("zeros.bin") && message.contains("uncompressed"), message)
    }

    @Test
    fun `the inflated total is summed over all entries`() {
        val bomb = TestZips.zip { (1..30).forEach { file("f$it.bin", "0".repeat(5000)) } }
        rejected(bomb, ContentValidator(maxContentBytes = 10_000, maxEntries = 1000))
    }

    @Test
    fun `the bytes actually read count when the declared size lies`() {
        // The header declares 10 bytes, so the declared total stays far under the limit; the entry holds 5000.
        val bytes = TestZips.zip { file("liar.bin", "0".repeat(5000)) }
        val lying = declareSize(bytes, 10)
        val exception = rejected(lying, ContentValidator(maxContentBytes = 400))
        assertTrue(exception.message!!.contains("liar.bin"), exception.message)
    }

    @Test
    fun `more entries than the limit are rejected`() {
        val many = TestZips.zip { (1..4).forEach { file("f$it.txt", "x") } }
        val exception = rejected(many, ContentValidator(1024 * 1024, maxEntries = 3))
        assertTrue(exception.message!!.contains("entries"), exception.message)
    }

    @Test
    fun `the default limits are ten times the size and 100000 entries`() {
        assertEquals(10L, ContentValidator.UNCOMPRESSED_FACTOR)
        assertEquals(100_000, ContentValidator.MAX_ENTRIES)
    }

    /**
     * Rewrites the uncompressed size in every local and central header of the zip.
     */
    private fun declareSize(
        zip: ByteArray,
        size: Int,
    ): ByteArray {
        val copy = zip.copyOf()

        fun putInt(
            at: Int,
            value: Int,
        ) = (0..3).forEach { copy[at + it] = (value ushr (8 * it)).toByte() }

        fun intAt(at: Int) = (0..3).sumOf { (copy[at + it].toInt() and 0xff) shl (8 * it) }
        var i = 0
        while (i < copy.size - 4) {
            val signature = intAt(i)
            if (signature == LOCAL_HEADER) putInt(i + 22, size)
            if (signature == CENTRAL_HEADER) putInt(i + 24, size)
            i++
        }
        return copy
    }

    private companion object {
        const val LOCAL_HEADER = 0x04034b50
        const val CENTRAL_HEADER = 0x02014b50
    }
}
