package org.octopusden.octopus.vcsfacade.security

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.octopusden.octopus.vcsfacade.VcsFacadeApplication
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration

class UserDetailsExclusionTest {
    @Test
    fun `the application leaves out the generated user`() {
        val excluded = VcsFacadeApplication::class.java.getAnnotation(SpringBootApplication::class.java).exclude
        assertTrue(UserDetailsServiceAutoConfiguration::class in excluded.toList())
    }
}
