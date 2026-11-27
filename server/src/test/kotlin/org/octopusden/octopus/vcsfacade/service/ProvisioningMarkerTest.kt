package org.octopusden.octopus.vcsfacade.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class ProvisioningMarkerTest {
    @Test
    fun `the trailer key is Provisioning-Marker`() {
        assertEquals("Provisioning-Marker", ProvisioningMarker.TRAILER_KEY)
    }

    @Test
    fun `no trailer at all`() {
        assertNull(ProvisioningMarker.parse("Initial content"))
        assertNull(ProvisioningMarker.parse(""))
        assertNull(ProvisioningMarker.parse(null))
    }

    @Test
    fun `the trailer alone in the last paragraph`() {
        assertEquals("m-1", ProvisioningMarker.parse("Initial content\n\nProvisioning-Marker: m-1"))
    }

    @Test
    fun `the trailer among other trailers`() {
        val message = "Initial content\n\nSigned-off-by: A <a@example.org>\nProvisioning-Marker: m-1\nCo-authored-by: B <b@example.org>\n"
        assertEquals("m-1", ProvisioningMarker.parse(message))
    }

    @Test
    fun `other trailers only`() {
        assertNull(ProvisioningMarker.parse("Initial content\n\nSigned-off-by: A <a@example.org>"))
    }

    @Test
    fun `a trailer line that is not in the last paragraph does not count`() {
        assertNull(ProvisioningMarker.parse("Initial content\n\nProvisioning-Marker: m-1\n\nJust some more text"))
    }

    @Test
    fun `the key matches without regard to case`() {
        assertEquals("m-1", ProvisioningMarker.parse("s\n\nprovisioning-marker: m-1"))
        assertEquals("m-1", ProvisioningMarker.parse("s\n\nPROVISIONING-MARKER: m-1"))
    }

    @Test
    fun `surrounding whitespace is trimmed`() {
        assertEquals("m-1", ProvisioningMarker.parse("s\n\nProvisioning-Marker:   m-1  \t\n\n"))
        assertEquals("m-1", ProvisioningMarker.parse("s\n\nProvisioning-Marker:m-1"))
    }

    @Test
    fun `carriage return line endings are handled`() {
        assertEquals("m-1", ProvisioningMarker.parse("Initial content\r\n\r\nSigned-off-by: A\r\nProvisioning-Marker: m-1\r\n"))
    }

    @Test
    fun `a value with a colon keeps it`() {
        assertEquals("a:b c", ProvisioningMarker.parse("s\n\nProvisioning-Marker: a:b c"))
    }

    @Test
    fun `an empty value is no marker`() {
        assertNull(ProvisioningMarker.parse("s\n\nProvisioning-Marker:   "))
    }

    @Test
    fun `a key that only contains the marker key does not match`() {
        assertNull(ProvisioningMarker.parse("s\n\nX-Provisioning-Marker: m-1"))
    }

    @Test
    fun `a trailer line in a subject-only message is no trailer block`() {
        assertNull(ProvisioningMarker.parse("Subject\nProvisioning-Marker: m1"))
        assertNull(ProvisioningMarker.parse("Provisioning-Marker: m1"))
        assertNull(ProvisioningMarker.parse("\n\nProvisioning-Marker: m1"))
    }

    @Test
    fun `a trailer after a subject and body`() {
        assertEquals("m1", ProvisioningMarker.parse("Subject\n\nBody\n\nProvisioning-Marker: m1"))
    }

    @Test
    fun `a last paragraph mixing prose and the marker is no trailer block`() {
        assertNull(ProvisioningMarker.parse("Subject\n\nSome prose\nProvisioning-Marker: m1"))
        assertNull(ProvisioningMarker.parse("Subject\n\nProvisioning-Marker: m1\nSome prose"))
    }

    @Test
    fun `a continuation line extends the value`() {
        assertEquals("m1 and more", ProvisioningMarker.parse("Subject\n\nProvisioning-Marker: m1\n  and more"))
    }

    @Test
    fun `a continuation line cannot start the block`() {
        assertNull(ProvisioningMarker.parse("Subject\n\n  Provisioning-Marker: m1"))
    }

    @Test
    fun `a mixed block with a Signed-off-by trailer is a trailer block`() {
        assertEquals(
            "m1",
            ProvisioningMarker.parse("Subject\n\nSome prose\nSigned-off-by: Alice <alice@example.com>\nProvisioning-Marker: m1"),
        )
    }

    @Test
    fun `the same mixed block without a Git-generated trailer is not`() {
        assertNull(ProvisioningMarker.parse("Subject\n\nSome prose\nProvisioning-Marker: m1"))
    }

    @Test
    fun `a mixed block with too much prose is not a trailer block`() {
        val prose = (1..7).joinToString("\n") { "prose $it" }
        assertNull(ProvisioningMarker.parse("Subject\n\n$prose\nSigned-off-by: A <a@example.org>\nProvisioning-Marker: m1"))
        // 2 trailers against 6 prose lines is still accepted
        val lessProse = (1..6).joinToString("\n") { "prose $it" }
        assertEquals(
            "m1",
            ProvisioningMarker.parse("Subject\n\n$lessProse\nSigned-off-by: A <a@example.org>\nProvisioning-Marker: m1"),
        )
    }

    @Test
    fun `a cherry-pick line counts as a Git-generated trailer`() {
        assertEquals(
            "m1",
            ProvisioningMarker.parse("Subject\n\nSome prose\n(cherry picked from commit 0123abcd)\nProvisioning-Marker: m1"),
        )
        assertNull(ProvisioningMarker.parse("Subject\n\nSome prose\n(Cherry picked from commit 0123abcd)\nProvisioning-Marker: m1"))
    }

    @Test
    fun `a continuation line after prose counts as prose`() {
        assertNull(ProvisioningMarker.parse("Subject\n\nSome prose\n  more prose\nProvisioning-Marker: m1"))
    }

    @Test
    fun `comment lines do not count as prose`() {
        val comments = (1..7).joinToString("\n") { "# c$it" }
        assertEquals(
            "m1",
            ProvisioningMarker.parse("Subject\n\n$comments\nSigned-off-by: Alice <alice@example.com>\nProvisioning-Marker: m1"),
        )
        assertEquals("m1", ProvisioningMarker.parse("Subject\n\n# note\nProvisioning-Marker: m1"))
    }

    @Test
    fun `a paragraph of only comment lines is not a trailer block`() {
        assertNull(ProvisioningMarker.parse("Subject\n\n# note\n# other"))
    }

    @Test
    fun `trailing comment paragraphs are ignored`() {
        assertEquals("m1", ProvisioningMarker.parse("Subject\n\nProvisioning-Marker: m1\n\n# note\n\n# other\n"))
    }

    @Test
    fun `a continuation line after a comment line counts as prose`() {
        assertEquals(
            "m1",
            ProvisioningMarker.parse("Subject\n\nSigned-off-by: A <a@example.org>\nProvisioning-Marker: m1\n# note\n  cont"),
        )
        assertNull(ProvisioningMarker.parse("Subject\n\nProvisioning-Marker: m1\n# note\n  cont\nFoo: bar"))
    }

    @Test
    fun `a marker with a Unicode line terminator round-trips`() {
        listOf('\u0085', '\u2028', '\u2029').forEach { terminator ->
            val marker = "m${terminator}1"
            assertEquals(marker, ProvisioningMarker.parse("Subject\n\nProvisioning-Marker:  $marker  \n"))
        }
    }

    @Test
    fun `the commit message is the message, a blank line and the trailer`() {
        assertEquals("Seed\n\nProvisioning-Marker: m-1", ProvisioningMarker.commitMessage("Seed", "m-1"))
        assertEquals("Seed\n\nProvisioning-Marker: m-1", ProvisioningMarker.commitMessage("Seed\n\n  \n", "m-1"))
    }

    @Test
    fun `a null or blank message gets the default`() {
        val expected = "Initial content\n\nProvisioning-Marker: m-1"
        assertEquals(expected, ProvisioningMarker.commitMessage(null, "m-1"))
        assertEquals(expected, ProvisioningMarker.commitMessage("", "m-1"))
        assertEquals(expected, ProvisioningMarker.commitMessage(" \r\n\t\n", "m-1"))
    }

    @Test
    fun `the marker round-trips whatever the message is`() {
        listOf(
            null,
            "",
            "   ",
            "Seed",
            "Seed\n\nProvisioning-Marker: other",
            "Seed\n\nProvisioning-Marker: other\n\n",
            "Seed\r\n\r\nProvisioning-Marker: other\r\n",
            "Seed\r\n\r\nSigned-off-by: A\r\n",
            "Seed\rProvisioning-Marker: other",
            "Provisioning-Marker: other",
        ).forEach { message ->
            assertEquals("m-1", ProvisioningMarker.parse(ProvisioningMarker.commitMessage(message, "m-1")), "message: $message")
        }
    }

    @Test
    fun `any valid marker round-trips through the trailer block parser`() {
        val messages = listOf(
            null,
            "Seed",
            "Seed\r\n\r\nSigned-off-by: A <a@example.com>\r\n",
            "Seed\n\nBody\n\nProvisioning-Marker: other",
        )
        listOf("a:b", "key: value", "m-1 with spaces", "é日本", "x".repeat(255)).forEach { marker ->
            messages.forEach { message ->
                val parsed = ProvisioningMarker.parse(ProvisioningMarker.commitMessage(message, marker))
                assertEquals(marker, parsed, "marker: $marker, message: $message")
            }
        }
    }
}
