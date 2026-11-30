package com.homedrive.app.core

import org.junit.AfterClass
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.ServerSocket
import java.nio.file.Files

/**
 * Runs a real HomeDrive server (the Go program; set HOMEDRIVE_BIN to it) and
 * talks to it exactly like the app does. Skipped when HOMEDRIVE_BIN isn't set.
 */
class TestServer private constructor(val base: String, private val proc: Process, private val bin: String, private val root: File) {
    private val data = File(root, "data")

    /** A pairing code, made on the server computer like `homedrive pair-code`. */
    fun pairCode(user: String = USER): String {
        val p = ProcessBuilder(bin, "pair-code", "-data", data.path, "-user", user).redirectError(File(root, "pair-code.log")).start()
        val out = p.inputStream.bufferedReader().readText().trim()
        check(p.waitFor() == 0 && out.length == 6) { "pair-code failed: $out" }
        return out
    }

    fun stop() {
        proc.destroy()
        proc.waitFor()
        root.deleteRecursively()
    }

    companion object {
        const val USER = "max"
        const val PASSWORD = "longpassword1"

        fun start(): TestServer {
            val bin = System.getenv("HOMEDRIVE_BIN")!!
            val root = Files.createTempDirectory("homedrive-test").toFile()
            val port = ServerSocket(0).use { it.localPort }
            val pb = ProcessBuilder(
                bin, "-files", File(root, "files").path, "-data", File(root, "data").path,
                "-admin", USER, "-listen", "127.0.0.1:$port", "-min-free-gb", "0.1",
            )
            pb.environment()["HOMEDRIVE_PASSWORD"] = PASSWORD
            pb.redirectErrorStream(true).redirectOutput(File(root, "server.log"))
            val proc = pb.start()
            val base = "http://127.0.0.1:$port"
            val deadline = System.currentTimeMillis() + 20_000
            while (true) {
                try {
                    Api(base).health()
                    break
                } catch (e: IOException) {
                    if (!proc.isAlive || System.currentTimeMillis() > deadline) {
                        throw IllegalStateException("HomeDrive didn't start: " + File(root, "server.log").readText())
                    }
                    Thread.sleep(100)
                }
            }
            return TestServer(base, proc, bin, root)
        }
    }
}

class ApiTest {
    companion object {
        private var server: TestServer? = null

        @BeforeClass
        @JvmStatic
        fun start() {
            if (System.getenv("HOMEDRIVE_BIN").isNullOrEmpty()) {
                // On CI these must run, not quietly skip.
                check(System.getenv("CI") != "true") { "HOMEDRIVE_BIN isn't set" }
                assumeTrue("set HOMEDRIVE_BIN to run these", false)
            }
            server = TestServer.start()
        }

        @AfterClass
        @JvmStatic
        fun stop() {
            server?.stop()
        }
    }

    private val s get() = server!!

    private fun signedIn(deviceName: String = "Pixel Test (Android)"): Api {
        val api = Api(s.base)
        val signIn = api.pair(s.pairCode(), TestServer.USER, TestServer.PASSWORD, deviceName)
        assertTrue(signIn.token.isNotEmpty() && signIn.deviceKey.isNotEmpty() && signIn.isAdmin)
        api.token = signIn.token
        api.deviceKey = signIn.deviceKey
        return api
    }

    @Test
    fun healthSaysPairingAndSync() {
        val h = Api(s.base).health()
        assertTrue(h.pairing)
        assertTrue(h.sync)
        assertTrue(h.version.isNotEmpty())
    }

    @Test
    fun signInIsNeeded() {
        val e = assertThrows(ApiException::class.java) { Api(s.base).list("") }
        assertTrue(e.status == 401 || e.status == 403)
    }

    @Test
    fun pairingChecksPasswordAndCode() {
        val api = Api(s.base)
        val code = s.pairCode()
        val wrongPassword = assertThrows(ApiException::class.java) { api.pair(code, TestServer.USER, "nope", "x") }
        assertEquals(401, wrongPassword.status)
        val wrongCode = assertThrows(ApiException::class.java) { api.pair("000000", TestServer.USER, TestServer.PASSWORD, "x") }
        assertEquals(401, wrongCode.status)
        assertTrue(wrongCode.message!!.contains("code"))
        // A wrong password doesn't use up the code.
        val ok = api.pair(code, TestServer.USER, TestServer.PASSWORD, "Second phone (Android)")
        assertTrue(ok.deviceKey.isNotEmpty())
        // ...but a code works only once.
        assertThrows(ApiException::class.java) { api.pair(code, TestServer.USER, TestServer.PASSWORD, "x") }
    }

    @Test
    fun filesFromStartToFinish() {
        val api = signedIn()
        val me = api.me()
        assertEquals(TestServer.USER, me.username)
        assertTrue(me.isAdmin && me.total > 0 && me.cleanupDays == 30)

        api.ensureFolder("Phone Test/Sub")
        api.ensureFolder("Phone Test/Sub") // twice is fine
        val content = "hello from the phone ✓ ".repeat(5000).encodeToByteArray()
        var lastProgress = 0L
        val name = "café ✓ \"q\".txt"
        val saved = api.upload("Phone Test/Sub", name, content.size.toLong(), ByteArrayInputStream(content)) { lastProgress = it }
        assertEquals("Phone Test/Sub/$name", saved.path)
        assertEquals(content.size.toLong(), saved.size)
        assertEquals(content.size.toLong(), lastProgress)

        val again = api.upload("Phone Test/Sub", name, 3, ByteArrayInputStream("abc".encodeToByteArray()))
        assertEquals("Phone Test/Sub/café ✓ \"q\" (1).txt", again.path) // the same name gets (1)

        val list = api.list("Phone Test/Sub")
        assertEquals(2, list.size)
        assertTrue(list.all { !it.isDir && it.mime == "text/plain" })

        val out = ByteArrayOutputStream()
        assertEquals(content.size.toLong(), api.download(saved.path, out))
        assertArrayEquals(content, out.toByteArray())

        // An upload that comes up short is refused, and leaves nothing behind.
        assertThrows(IOException::class.java) { api.upload("Phone Test", "short.txt", 100, ByteArrayInputStream(ByteArray(10))) }
        assertTrue(api.list("Phone Test").none { it.name == "short.txt" })

        assertNull(api.thumbnail(saved.path, 128)) // no preview for text

        api.star("Phone Test", true)
        assertTrue(api.starred().any { it.path == "Phone Test" && it.starred })
        api.star("Phone Test", false)
        assertTrue(api.starred().none { it.path == "Phone Test" })

        assertTrue(api.search("café").any { it.path == saved.path })
        assertTrue(api.recent().any { it.path == saved.path })
        assertTrue(api.me().driveUsed >= content.size)

        val share = api.createShare(saved.path, 7, "pw")
        assertTrue(share.hasPassword)

        api.move(again.path, "Phone Test/renamed.txt")
        assertTrue(api.list("Phone Test").any { it.name == "renamed.txt" })
        val clash = assertThrows(ApiException::class.java) { api.mkdir("Phone Test/renamed.txt") }
        assertEquals(409, clash.status)

        // Trash: delete, find it there, put it back.
        api.delete("Phone Test")
        assertTrue(api.list("").none { it.name == "Phone Test" })
        val trashed = api.trash().first { it.original == "Phone Test" }
        assertTrue(trashed.entry.isDir && trashed.deleted > 0)
        val back = api.restore(trashed.trashName)
        assertEquals("Phone Test", back.path)
        assertTrue(api.list("Phone Test/Sub").any { it.name == name })
        api.delete("Phone Test")

        assertEquals(404, assertThrows(ApiException::class.java) { api.list("Nope") }.status)
    }

    @Test
    fun picturesHavePreviews() {
        val api = signedIn()
        // A tiny real PNG (1x1).
        val png = java.util.Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==",
        )
        val saved = api.upload("", "dot.png", png.size.toLong(), ByteArrayInputStream(png))
        val thumb = api.thumbnail(saved.path, 128)
        assertNotNull(thumb)
        assertTrue(thumb!![0] == 0xFF.toByte() && thumb[1] == 0xD8.toByte()) // a JPEG
        api.delete(saved.path)
    }

    @Test
    fun signInsLastAndDevicesCanBeRemoved() {
        val api = signedIn("Removable phone (Android)")
        // A plain password sign-in keeps the same device key.
        val again = Api(s.base, "", api.deviceKey).login(TestServer.USER, TestServer.PASSWORD)
        assertEquals("", again.deviceKey)
        assertTrue(again.token.isNotEmpty())

        val fresh = api.refreshToken()
        assertTrue(fresh.isNotEmpty())
        api.token = fresh
        assertEquals(TestServer.USER, api.me().username)

        val code = api.newPairCode()
        assertEquals(6, code.code.length)
        assertTrue(code.expires * 1000 > System.currentTimeMillis())

        val mine = api.devices().first { it.thisDevice }
        assertEquals("Removable phone (Android)", mine.name)
        api.removeDevice(mine.id)
        val gone = assertThrows(ApiException::class.java) { api.me() }
        assertTrue(gone.needsPairing)
        assertFalse(gone.signedOut)

        // A sign-in without this phone's device key is useless.
        val noKey = assertThrows(ApiException::class.java) { Api(s.base, fresh, "").me() }
        assertTrue(noKey.needsPairing)
    }
}
