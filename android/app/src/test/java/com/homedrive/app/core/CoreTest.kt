package com.homedrive.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId

class JsonTest {
    @Test
    fun readsValues() {
        val j = Json.obj(
            """{"a":1,"b":1.7644700739954977E9,"c":"x\"y\\zé\n","d":[true,false,null],"e":{"f":-2.5e-3},"g":1764470073.9954977,"h":"\u00e9\ud83d\ude00"}""",
        )
        assertEquals(1L, j.long("a"))
        assertEquals(1.7644700739954977E9, j.double("b"), 0.0)
        assertEquals("x\"y\\zé\n", j.str("c"))
        assertEquals(listOf(true, false, null), j["d"])
        assertEquals(-2.5e-3, Json.asObj(j["e"])!!.double("f"), 0.0)
        assertEquals(1764470073.9954977, j.double("g"), 0.0) // file times keep every digit
        assertEquals("é\uD83D\uDE00", j.str("h"))
    }

    @Test
    fun writesWhatItReads() {
        val v = mapOf("name" to "a \"b\" \\ c\n\t\u0001\u2028", "n" to 3L, "x" to 1.5, "ok" to true, "none" to null, "list" to listOf(1L, "two"))
        assertEquals(v, Json.obj(Json.write(v)))
    }

    @Test
    fun missingOrWrongKindsGiveDefaults() {
        val j = Json.obj("""{"s":5,"n":"x"}""")
        assertNull(j.str("s"))
        assertEquals(0L, j.long("n"))
        assertEquals(0.0, j.double("missing"), 0.0)
        assertFalse(j.bool("missing"))
        assertTrue(j.objs("missing").isEmpty())
    }

    @Test
    fun refusesBrokenJson() {
        for (bad in listOf("", "{", "{\"a\":}", "{\"a\":1,}", "[1,2", "\"abc", "{\"a\":1} x", "tru", "{\"a\":\"\\x\"}")) {
            assertThrows("should refuse: $bad", JsonException::class.java) { Json.parse(bad) }
        }
    }
}

class AddressTest {
    @Test
    fun addsTheRightStart() {
        assertEquals("https://homedrive.tail1.ts.net", Address.clean("homedrive.tail1.ts.net"))
        assertEquals("https://homedrive.tail1.ts.net", Address.clean(" https://homedrive.tail1.ts.net/ "))
        assertEquals("http://192.168.1.20:8093", Address.clean("192.168.1.20:8093"))
        assertEquals("http://10.0.2.2:8093", Address.clean("10.0.2.2:8093"))
        assertEquals("http://localhost:8090", Address.clean("localhost:8090"))
        assertEquals("http://[::1]:8090", Address.clean("[::1]:8090"))
        assertEquals("https://example.com:8443/drive", Address.clean("https://example.com:8443/drive/"))
    }

    @Test
    fun refusesUnsafeOrBrokenAddresses() {
        for (bad in listOf("", "   ", "http://example.com", "ftp://host", "https://a:b@host.ts.net", "https://", "http://8.8.8.8")) {
            assertThrows("should refuse: $bad", AddressException::class.java) { Address.clean(bad) }
        }
    }

    @Test
    fun knowsHomeNetworks() {
        assertTrue(Address.localHost("192.168.0.5"))
        assertTrue(Address.localHost("10.1.2.3"))
        assertTrue(Address.localHost("172.16.0.1"))
        assertTrue(Address.localHost("127.0.0.1"))
        assertTrue(Address.localHost("[fd00::1]"))
        assertFalse(Address.localHost("8.8.8.8"))
        assertFalse(Address.localHost("homedrive.local.example.com"))
        assertFalse(Address.localHost("172.32.0.1"))
    }
}

class BackupRulesTest {
    private fun item(id: Long, added: Long, size: Long = 10, taken: Long = 0, name: String = "IMG_$id.jpg") =
        MediaItem(id, name, size, taken, added, false)

    @Test
    fun backsUpOldestFirstAndSkipsEmptyFiles() {
        val items = listOf(item(5, 200), item(3, 100), item(4, 200), item(6, 300, size = 0))
        assertEquals(listOf(3L, 4L, 5L), BackupRules.pending(items, BackupRules.Place.START).map { it.id })
    }

    @Test
    fun carriesOnFromItsPlace() {
        val items = listOf(item(5, 200), item(3, 100), item(4, 200), item(7, 300))
        assertEquals(listOf(5L, 7L), BackupRules.pending(items, BackupRules.Place(200, 4)).map { it.id })
        assertEquals(emptyList<Long>(), BackupRules.pending(items, BackupRules.Place.now(300)).map { it.id })
        assertEquals(listOf(7L), BackupRules.pending(items, BackupRules.Place.now(250)).map { it.id })
    }

    @Test
    fun placeSurvivesSaving() {
        val p = BackupRules.Place(1764470073, 42)
        assertEquals(p, BackupRules.Place.decode(p.encode()))
        assertEquals(BackupRules.Place.START, BackupRules.Place.decode(""))
        assertEquals(BackupRules.Place.START, BackupRules.Place.decode(null))
        assertEquals(BackupRules.Place(0, 0), BackupRules.Place.decode("garbage"))
    }

    @Test
    fun foldersByMonthTaken() {
        val utc = ZoneId.of("UTC")
        // Taken 2025-11-30 02:34 UTC, added much later: the date taken decides.
        assertEquals("Camera Uploads/2025-11", BackupRules.folderFor(item(1, 1800000000, taken = 1764470073000), utc))
        // No date taken: the date added.
        assertEquals("Camera Uploads/2027-01", BackupRules.folderFor(item(1, 1800000000), utc))
    }

    @Test
    fun recognizesWhatsAlreadyThere() {
        assertTrue(BackupRules.alreadyThere(item(1, 1, size = 10), mapOf("IMG_1.jpg" to 10L)))
        assertFalse(BackupRules.alreadyThere(item(1, 1, size = 11), mapOf("IMG_1.jpg" to 10L)))
        assertFalse(BackupRules.alreadyThere(item(1, 1), emptyMap()))
    }

    @Test
    fun cleansNames() {
        assertEquals("a_b.jpg", BackupRules.cleanName("a/b\u0001.jpg", 7))
        assertEquals("photo-7", BackupRules.cleanName("..", 7))
        assertEquals("photo-7", BackupRules.cleanName("  ", 7))
        assertEquals("ok.jpg", cleanFileName(" ok.jpg ", "Shared file"))
        assertEquals("_", cleanFileName("/", "Shared file"))
        assertEquals("Shared file", cleanFileName("\u0001", "Shared file"))
        assertEquals("a_b", cleanFileName("a\\b", "x"))
        // Long names are shortened to what HomeDrive can store, keeping the extension.
        val long = cleanFileName("日本".repeat(100) + ".jpeg", "x")
        assertTrue(long.toByteArray().size <= 200)
        assertTrue(long.endsWith(".jpeg") && long.startsWith("日本日本"))
        val emoji = cleanFileName("\uD83D\uDE00".repeat(80), "x")
        assertEquals(50, emoji.codePointCount(0, emoji.length)) // never splits a character in half
    }
}

class SmallThingsTest {
    @Test
    fun sizes() {
        assertEquals("1 byte", formatSize(1))
        assertEquals("999 bytes", formatSize(999))
        assertEquals("1.5 KB", formatSize(1500))
        assertEquals("25 MB", formatSize(25_000_000))
        assertEquals("1.2 TB", formatSize(1_234_000_000_000))
    }

    @Test
    fun versions() {
        assertTrue(Updates.newer("1.0.1", "1.0.0"))
        assertTrue(Updates.newer("1.2.10", "1.2.9"))
        assertTrue(Updates.newer("2.0", "1.9.9"))
        assertFalse(Updates.newer("1.0.0", "1.0.0"))
        assertFalse(Updates.newer("1.0", "1.0.0"))
        assertFalse(Updates.newer("0.9.9", "1.0.0"))
        assertTrue(Updates.newer("1.0.0", "1.0.0-beta.1"))
        assertTrue(Updates.newer("1.0.0-beta.2", "1.0.0-beta.1"))
        assertTrue(Updates.newer("1.0.0-beta.10", "1.0.0-beta.9"))
        assertFalse(Updates.newer("1.0.0-beta.1", "1.0.0"))
        assertTrue(Updates.newer("0.9.0", "0.0.0-build.57"))
    }

    @Test
    fun friendlyErrors() {
        assertTrue(friendlyError(java.net.ConnectException("x")).startsWith("Can't reach"))
        assertTrue(friendlyError(ApiException(401, "Not signed in")).contains("Sign in again"))
        assertTrue(friendlyError(ApiException(403, "This device isn't paired")).contains("removed"))
        assertEquals("Disk full", friendlyError(ApiException(507, "Disk full")))
    }
}
