package com.deniscerri.ytdl.util

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetscapeCookieFileTest {
    @Test
    fun acceptsExportedNetscapeCookieFile() {
        val content = """
            # Netscape HTTP Cookie File
            .youtube.com	TRUE	/	TRUE	1893456000	SID	session-value
            #HttpOnly_.youtube.com	TRUE	/	TRUE	1893456000	__Secure-1PSID	http-only-value
        """.trimIndent()

        assertTrue(NetscapeCookieFile.isValid(content))
    }

    @Test
    fun rejectsMalformedCookieRows() {
        val content = """
            # Netscape HTTP Cookie File
            .youtube.com	TRUE	/	yes	not-an-expiry	SID	value
        """.trimIndent()

        assertFalse(NetscapeCookieFile.isValid(content))
    }

    @Test
    fun rejectsFilesWithoutHeaderOrCookieRows() {
        assertFalse(NetscapeCookieFile.isValid("not a cookie file"))
    }

    @Test
    fun rejectsHeaderOnlyFilesAndCookieRowsWithoutHeader() {
        assertFalse(NetscapeCookieFile.isValid("# Netscape HTTP Cookie File"))
        assertFalse(
            NetscapeCookieFile.isValid(
                ".youtube.com\tTRUE\t/\tTRUE\t1893456000\tSID\tvalue"
            )
        )
    }
}
