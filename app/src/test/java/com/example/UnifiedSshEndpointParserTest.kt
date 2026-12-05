package com.example

import com.example.domain.models.UnifiedSshEndpoint
import com.example.domain.models.UnifiedSshEndpointParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UnifiedSshEndpointParserTest {

    @Test
    fun `parses valid IPv4 and domain endpoints`() {
        val ipv4 = UnifiedSshEndpointParser.parse("192.0.2.10:443@cliente01:ClaveSegura99").getOrThrow()
        assertEquals(UnifiedSshEndpoint("192.0.2.10", 443, "cliente01", "ClaveSegura99"), ipv4)

        val domain = UnifiedSshEndpointParser.parse("ssh-us.example.com:22@alice:secret").getOrThrow()
        assertEquals(UnifiedSshEndpoint("ssh-us.example.com", 22, "alice", "secret"), domain)
    }

    @Test
    fun `parses bracketed IPv6 stripping brackets in domain model and prevents double bracketing on format`() {
        val parsed = UnifiedSshEndpointParser.parse("[2001:db8::1]:2222@user:pass").getOrThrow()
        assertEquals("2001:db8::1", parsed.host)
        assertEquals(2222, parsed.port)
        assertEquals("user", parsed.username)
        assertEquals("pass", parsed.password)

        val loopback = UnifiedSshEndpointParser.parse("[::1]:443@root:pw").getOrThrow()
        assertEquals("::1", loopback.host)

        val formattedRaw = UnifiedSshEndpointParser.format("2001:db8::1", 443, "usuario", "pass")
        assertEquals("[2001:db8::1]:443@usuario:pass", formattedRaw)

        val formattedBracketed = UnifiedSshEndpointParser.format("[2001:db8::1]", 443, "usuario", "pass")
        assertEquals("[2001:db8::1]:443@usuario:pass", formattedBracketed)
        assertFalse(formattedBracketed.contains("[["))
        assertFalse(formattedBracketed.contains("]]"))
    }

    @Test
    fun `preserves password literally including leading, internal, trailing spaces, delimiters, and unicode`() {
        val complexPassword = "  p@ss:w0rd con espacios 🔐 :@  "
        val raw = "vpn.example.org:443@usuario1:$complexPassword"
        val parsed = UnifiedSshEndpointParser.parse(raw).getOrThrow()

        assertEquals("vpn.example.org", parsed.host)
        assertEquals(443, parsed.port)
        assertEquals("usuario1", parsed.username)
        assertEquals(complexPassword, parsed.password)

        val emptyPass = UnifiedSshEndpointParser.parse("vpn.example.org:22@usuario1:").getOrThrow()
        assertEquals("", emptyPass.password)
    }

    @Test
    fun `round-trip format then parse is exact for all valid grammar inputs`() {
        val cases = listOf(
            UnifiedSshEndpoint("198.51.100.7", 1, "u1", "a"),
            UnifiedSshEndpoint("edge.tunnel.net", 65535, "user_99", "  sp@ce:pass🚀 "),
            UnifiedSshEndpoint("2001:db8:85a3::8a2e:370:7334", 443, "ipv6user", "x:y@z "),
            UnifiedSshEndpoint("::1", 22, "local", "")
        )

        for (expected in cases) {
            val formatted = UnifiedSshEndpointParser.format(
                host = expected.host,
                port = expected.port,
                username = expected.username,
                password = expected.password
            )
            val reparsed = UnifiedSshEndpointParser.parse(formatted).getOrThrow()
            assertEquals(expected, reparsed)
        }
    }

    @Test
    fun `accepts boundary ports 1 and 65535 and rejects invalid ports`() {
        assertEquals(1, UnifiedSshEndpointParser.parse("host.org:1@u:p").getOrThrow().port)
        assertEquals(65535, UnifiedSshEndpointParser.parse("host.org:65535@u:p").getOrThrow().port)

        assertTrue(UnifiedSshEndpointParser.parse("host.org:0@u:p").isFailure)
        assertTrue(UnifiedSshEndpointParser.parse("host.org:65536@u:p").isFailure)
        assertTrue(UnifiedSshEndpointParser.parse("host.org:-1@u:p").isFailure)
        assertTrue(UnifiedSshEndpointParser.parse("host.org:@u:p").isFailure)
        assertTrue(UnifiedSshEndpointParser.parse("host.org:abc@u:p").isFailure)
    }

    @Test
    fun `rejects invalid delimiters in username and host, unbracketed IPv6, and malformed brackets`() {
        val secretMarker = "SUPER_SECRET_PASSWORD_987654"
        val invalidInputs = listOf(
            "",
            "host.org:22",
            "host.org@user:$secretMarker",
            "2001:db8::1:443@user:$secretMarker",
            "[2001:db8::1:443@user:$secretMarker",
            "2001:db8::1]:443@user:$secretMarker",
            "[[2001:db8::1]]:443@user:$secretMarker",
            "[example.com]:443@user:$secretMarker",
            "[2001:db8::1]443@user:$secretMarker",
            ":443@user:$secretMarker",
            "bad host.org:443@user:$secretMarker",
            "host.org:443@:$secretMarker",
            "host.org:443@user@extra:$secretMarker",
            "host.org:443@userWithoutColon"
        )

        for (bad in invalidInputs) {
            val res = UnifiedSshEndpointParser.parse(bad)
            assertTrue("Expected failure for '$bad'", res.isFailure)
            val errMsg = res.exceptionOrNull()?.message.orEmpty()
            assertFalse("Error message leaked secret for '$bad': $errMsg", errMsg.contains(secretMarker))
        }
    }

    @Test
    fun `format throws IllegalArgumentException on malformed host, brackets, port, or username without leaking password`() {
        val secretMarker = "DO_NOT_LEAK_THIS_PASS"
        val badCalls = listOf<() -> String>(
            { UnifiedSshEndpointParser.format("", 443, "user", secretMarker) },
            { UnifiedSshEndpointParser.format("bad host", 443, "user", secretMarker) },
            { UnifiedSshEndpointParser.format("host@x", 443, "user", secretMarker) },
            { UnifiedSshEndpointParser.format("[2001:db8::1", 443, "user", secretMarker) },
            { UnifiedSshEndpointParser.format("[[2001:db8::1]]", 443, "user", secretMarker) },
            { UnifiedSshEndpointParser.format("[example.com]", 443, "user", secretMarker) },
            { UnifiedSshEndpointParser.format("example.com:443", 443, "user", secretMarker) },
            { UnifiedSshEndpointParser.format("example.com", 0, "user", secretMarker) },
            { UnifiedSshEndpointParser.format("example.com", 65536, "user", secretMarker) },
            { UnifiedSshEndpointParser.format("example.com", 443, "", secretMarker) },
            { UnifiedSshEndpointParser.format("example.com", 443, "user:bad", secretMarker) },
            { UnifiedSshEndpointParser.format("example.com", 443, "user@bad", secretMarker) }
        )

        for (call in badCalls) {
            val res = runCatching { call() }
            assertTrue(res.isFailure)
            val ex = res.exceptionOrNull()
            assertTrue(ex is IllegalArgumentException)
            assertFalse(ex?.message.orEmpty().contains(secretMarker))
        }
    }
}
