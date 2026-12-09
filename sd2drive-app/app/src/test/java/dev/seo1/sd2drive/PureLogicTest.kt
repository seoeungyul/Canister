package dev.seo1.sd2drive

import dev.seo1.sd2drive.data.api.PrivateNetwork
import dev.seo1.sd2drive.data.api.SchemaItem
import dev.seo1.sd2drive.ui.pairing.PairingViewModel
import dev.seo1.sd2drive.ui.settings.SchemaKinds
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PureLogicTest {
    @Test
    fun privateHosts() {
        listOf("192.168.0.84", "10.0.0.1", "172.16.5.4", "172.31.255.255", "100.100.1.1", "169.254.1.1",
            "127.0.0.1", "localhost", "raspberrypi.local", "fd12:3456::1", "fe80::1", "[fe80::1%wlan0]")
            .forEach { assertTrue(it, PrivateNetwork.isAllowedHost(it)) }
        listOf("8.8.8.8", "172.32.0.1", "example.com", "evil.local.example.com", "2001:4860::8888", "", "999.1.1.1", ".local")
            .forEach { assertFalse(it, PrivateNetwork.isAllowedHost(it)) }
    }

    @Test
    fun pairUri() {
        val p = PairingViewModel.parsePairUri("sd2drive://pair?name=seo1%20pi&host=192.168.0.84&port=8765&token=abc%2Bdef")
        assertNotNull(p)
        assertEquals("seo1 pi", p!!.name)
        assertEquals("192.168.0.84", p.host)
        assertEquals(8765, p.port)
        assertEquals("abc+def", p.token)
        assertEquals(8765, PairingViewModel.parsePairUri("sd2drive://pair?host=h.local&token=t")!!.port)
        assertNull(PairingViewModel.parsePairUri("https://pair?host=a&token=b"))
        assertNull(PairingViewModel.parsePairUri("sd2drive://pair?host=a"))
        assertNull(PairingViewModel.parsePairUri("not a uri at all %%%"))
    }

    @Test
    fun schemaInput() {
        val int = SchemaItem(key = "retry_max", type = "int", min = 0, max = 1000)
        assertEquals(JsonPrimitive(10L), SchemaKinds.parseInput(int, " 10 ").first)
        assertEquals(R.string.set_err_range, SchemaKinds.parseInput(int, "1001").second)
        assertEquals(R.string.set_err_number, SchemaKinds.parseInput(int, "abc").second)

        val bw = SchemaItem(key = "rclone_bwlimit", type = "string", nullable = true, pattern = "^\\d+(\\.\\d+)?[BKMGbkmg]?$")
        assertEquals(JsonNull, SchemaKinds.parseInput(bw, "").first)
        assertEquals(JsonPrimitive("2M"), SchemaKinds.parseInput(bw, "2M").first)
        assertEquals(R.string.set_err_pattern, SchemaKinds.parseInput(bw, "fast").second)

        assertTrue(SchemaKinds.isKnown(SchemaItem(type = "enum")))
        assertFalse(SchemaKinds.isKnown(SchemaItem(type = "map")))
    }
}
