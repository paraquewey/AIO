package com.example

import android.util.Base64
import com.example.data.import_export.ConfigParserAndExporter
import com.example.domain.models.ProfileSecrets
import com.example.domain.models.SshAuthMethod
import com.example.domain.models.TunnelProfile
import com.example.domain.models.TunnelProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.charset.StandardCharsets

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConfigParserAndExporterTest {

    @Test
    fun `export json excludes secrets by default and re-imports cleanly`() {
        val profile = TunnelProfile(
            name = "Edge SSH",
            protocol = TunnelProtocol.SSH,
            host = "vpn.example.org",
            port = 2222,
            username = "ops",
            category = "Trabajo",
            tags = listOf("ssh", "prod")
        )
        val secrets = ProfileSecrets(password = "SuperSecret123!")

        val exported = ConfigParserAndExporter.exportProfilesToJson(
            profiles = listOf(profile to secrets),
            includeSecrets = false
        )
        assertFalse(exported.contains("SuperSecret123!"))

        val parsed = ConfigParserAndExporter.importFromText(exported)
        assertTrue(parsed.isSuccess)
        val entries = parsed.getOrThrow()
        assertEquals(1, entries.size)
        assertEquals("Edge SSH", entries[0].profile.name)
        assertEquals("vpn.example.org", entries[0].profile.host)
        assertEquals(2222, entries[0].profile.port)
        assertEquals("", entries[0].secrets.password)
    }

    @Test
    fun `export json with opt-in preserves secrets`() {
        val profile = TunnelProfile(
            name = "SSH Jump Auth",
            protocol = TunnelProtocol.SSH_JUMP,
            host = "ssh.example.net",
            port = 22,
            username = "alice"
        )
        val secrets = ProfileSecrets(password = "OptInPass99")

        val exported = ConfigParserAndExporter.exportProfilesToJson(
            profiles = listOf(profile to secrets),
            includeSecrets = true
        )
        val parsed = ConfigParserAndExporter.importFromText(exported).getOrThrow()
        assertEquals("OptInPass99", parsed[0].secrets.password)
    }

    @Test
    fun `parse ssh uri with jump host and private key auth`() {
        val uri = "ssh://admin@target.internal:22?jump=bastion@jump.example.com:2222&auth=key#Internal%20Node"
        val entries = ConfigParserAndExporter.importFromText(uri).getOrThrow()
        assertEquals(1, entries.size)
        val p = entries[0].profile
        assertEquals("Internal Node", p.name)
        assertEquals(TunnelProtocol.SSH_JUMP, p.protocol)
        assertEquals("target.internal", p.host)
        assertEquals(22, p.port)
        assertTrue(p.jumpHostEnabled)
        assertEquals("jump.example.com", p.jumpHost)
        assertEquals(2222, p.jumpPort)
        assertEquals("bastion", p.jumpUsername)
        assertEquals(SshAuthMethod.PRIVATE_KEY, p.authMethod)
    }

    @Test
    fun `rejects non-ssh uris while importing valid ssh uris cleanly`() {
        val vmessJson = """{"v":"2","ps":"Demo VMess","add":"vm.example.com","port":"443","id":"00000000-0000-0000-0000-000000000000","tls":"tls","sni":"vm.example.com"}"""
        val vmessB64 = Base64.encodeToString(vmessJson.toByteArray(StandardCharsets.UTF_8), Base64.NO_WRAP)

        listOf(
            "socks5://u:p@198.51.100.10:1080#SocksNode",
            "http://proxy.example.com:80#HttpNode",
            "https://proxy.example.com:443#HttpsNode",
            "vless://uuid@edge.example.com:443?security=reality#RealityNode",
            "vmess://$vmessB64",
            "trojan://pass@edge.example.com:443#TrojanNode",
            "ss://YWVzLTEyOC1nY206cGFzcw@1.1.1.1:8388#SsNode"
        ).forEach { retiredUri ->
            assertTrue("Expected rejection for $retiredUri", ConfigParserAndExporter.importFromText(retiredUri).isFailure)
        }

        val validSsh = ConfigParserAndExporter.importFromText("ssh://alice:pass@198.51.100.10:443#SshOk").getOrThrow()
        assertEquals(1, validSsh.size)
        assertEquals(TunnelProtocol.SSH, validSsh[0].profile.protocol)
        assertEquals(443, validSsh[0].profile.port)
    }

    @Test
    fun `parse sing-box ssh outbound and clash ssh subset while ignoring non-ssh outbounds`() {
        val singBox = """
            {
              "outbounds": [
                {"type": "direct", "tag": "direct"},
                {"type": "socks", "tag": "SB Socks", "server": "203.0.113.5", "server_port": 1080},
                {"type": "ssh", "tag": "SB SSH", "server": "203.0.113.9", "server_port": 2222, "user": "ops", "password": "pw"}
              ]
            }
        """.trimIndent()
        val sbEntries = ConfigParserAndExporter.importFromText(singBox).getOrThrow()
        assertEquals(1, sbEntries.size)
        assertEquals(TunnelProtocol.SSH, sbEntries[0].profile.protocol)
        assertEquals("203.0.113.9", sbEntries[0].profile.host)
        assertEquals("ops", sbEntries[0].profile.username)

        val clashSsh = """
            proxies:
              - name: Clash-SSH
                type: ssh
                server: 192.0.2.20
                port: 22
                username: alice
                password: secret
        """.trimIndent()
        val clashEntries = ConfigParserAndExporter.importFromText(clashSsh).getOrThrow()
        assertEquals(1, clashEntries.size)
        assertEquals(TunnelProtocol.SSH, clashEntries[0].profile.protocol)
        assertEquals("Clash-SSH", clashEntries[0].profile.name)

        val clashRetired = """
            proxies:
              - name: Clash-Socks
                type: socks5
                server: 192.0.2.20
                port: 1080
        """.trimIndent()
        assertTrue(ConfigParserAndExporter.importFromText(clashRetired).isFailure)
    }

    @Test
    fun `reject invalid port, blank host, and empty payloads`() {
        assertTrue(ConfigParserAndExporter.importFromText("").isFailure)
        assertTrue(ConfigParserAndExporter.importFromText("ssh://badhost:99999").isFailure)
        assertTrue(ConfigParserAndExporter.importFromText("not-a-valid-uri").isFailure)
    }
}
