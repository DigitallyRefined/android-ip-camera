package com.github.digitallyrefined.androidipcamera.helpers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class InputValidatorTest {
    @Test fun `a password the settings screen accepts is usable exactly as it was typed`() {
        // The settings screen validates and stores the raw input, so whatever isValidPassword
        // accepts must survive the server-side check unchanged, punctuation included.
        for (password in listOf("Abc&12345", "Pa55word<>", "He said \"Hi1\"", "O'Brien99X", "Plain12345")) {
            assertEquals(password, InputValidator.validateAndSanitizePassword(password))
        }
    }

    @Test fun `passwords that fail the complexity rules are rejected`() {
        assertNull(InputValidator.validateAndSanitizePassword("Ab&c123"))      // 7 characters
        assertNull(InputValidator.validateAndSanitizePassword("abc12345"))     // no uppercase
        assertNull(InputValidator.validateAndSanitizePassword("ABC12345"))     // no lowercase
        assertNull(InputValidator.validateAndSanitizePassword("Abcdefgh"))     // no digit
        assertNull(InputValidator.validateAndSanitizePassword(""))
    }

    @Test fun `usernames keep their existing character restrictions`() {
        assertEquals("admin", InputValidator.validateAndSanitizeUsername("admin"))
        assertEquals("nvr_user-1", InputValidator.validateAndSanitizeUsername("nvr_user-1"))
        // The settings screen refuses these before they can be stored, so sanitising a stored
        // username cannot change it.
        assertFalse(InputValidator.isValidUsername("ad<min>"))
        assertNull(InputValidator.validateAndSanitizeUsername(""))
    }
}
