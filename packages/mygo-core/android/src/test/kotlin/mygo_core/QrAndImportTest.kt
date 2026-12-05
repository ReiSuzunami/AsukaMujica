package mygo_core

import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.util.Date
import mygo_core.auth.AuthManager
import mygo_core.auth.QrRender
import mygo_core.runtime.LocalImport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class QrAndImportTest {
    // ---- QR ----

    @Test
    fun validatesSizeAndMatrix() {
        assertNull(QrRender.validate(21, List(21 * 21) { false }))
        assertNull(QrRender.validate(177, List(177 * 177) { true }))
        assertNotNull(QrRender.validate(20, List(400) { false }))
        assertNotNull(QrRender.validate(178, List(178 * 178) { false }))
        assertNotNull(QrRender.validate(21, List(21 * 21 - 1) { false }))
        assertNotNull(QrRender.validate(21, emptyList()))
    }

    @Test
    fun scaleIsIntegerAndCapped() {
        for (size in 21..177) {
            val side = QrRender.sidePx(size)
            assertTrue("size $size -> $side", side <= QrRender.MAX_PX)
            assertEquals(0, side % (size + 2 * QrRender.QUIET))
            assertTrue(QrRender.scale(size) >= 1)
        }
        assertEquals(35, QrRender.scale(21)) // 29 modules * 35 = 1015 px
        assertEquals(5, QrRender.scale(177)) // 185 modules * 5 = 925 px
    }

    @Test
    fun pixelsAreCrispModulesWithAQuietZone() {
        val size = 21
        // A diagonal of dark modules.
        val modules = List(size * size) { i -> i / size == i % size }
        val px = QrRender.pixels(size, modules)
        val s = QrRender.scale(size)
        val side = QrRender.sidePx(size)
        assertEquals(side * side, px.size)
        fun at(x: Int, y: Int) = px[y * side + x]
        // Quiet zone: the first 4 modules on every edge are white.
        for (i in 0 until QrRender.QUIET * s) {
            assertEquals(QrRender.LIGHT, at(i, i))
            assertEquals(QrRender.LIGHT, at(side - 1 - i, side - 1 - i))
        }
        // Module (0,0) and (20,20) fully dark, every pixel of them; (1,0) fully light.
        for (dy in 0 until s) for (dx in 0 until s) {
            assertEquals(QrRender.DARK, at((QrRender.QUIET) * s + dx, (QrRender.QUIET) * s + dy))
            assertEquals(QrRender.DARK, at((QrRender.QUIET + 20) * s + dx, (QrRender.QUIET + 20) * s + dy))
            assertEquals(QrRender.LIGHT, at((QrRender.QUIET + 1) * s + dx, (QrRender.QUIET) * s + dy))
        }
        // Only pure black or pure white: no blur.
        assertTrue(px.all { it == QrRender.DARK || it == QrRender.LIGHT })
        assertEquals(size * s * s, px.count { it == QrRender.DARK })
    }

    @Test
    fun fileNameIsTheAppsOwn() {
        val name = QrRender.fileName(Date(0))
        assertTrue(name, name.matches(Regex("""AsukaMujica-QR-\d{8}-\d{6}\.png""")))
    }

    // ---- SAF import ----

    private val zip = byteArrayOf('P'.code.toByte(), 'K'.code.toByte(), 3, 4) + ByteArray(100) { 7 }

    private fun temp(): File = Files.createTempDirectory("mygo-import").toFile()

    @Test
    fun copiesAZip() {
        val dir = temp()
        val dest = File(dir, "x.zip")
        LocalImport.copyValidated(ByteArrayInputStream(zip), dest, 1024)
        assertTrue(dest.readBytes().contentEquals(zip))
        val empty = byteArrayOf('P'.code.toByte(), 'K'.code.toByte(), 5, 6) + ByteArray(18)
        LocalImport.copyValidated(ByteArrayInputStream(empty), dest, 1024)
        assertEquals(22L, dest.length())
        dir.deleteRecursively()
    }

    @Test
    fun rejectsNonZipAndDeletesTheCopy() {
        val dir = temp()
        val dest = File(dir, "x.zip")
        for (bad in listOf("<html>not a zip</html>".toByteArray(), byteArrayOf('P'.code.toByte(), 'K'.code.toByte()), ByteArray(0))) {
            try {
                LocalImport.copyValidated(ByteArrayInputStream(bad), dest, 1024)
                fail("accepted ${bad.size} bytes")
            } catch (_: LocalImport.NotZip) {
            }
            assertFalse(dest.exists())
        }
        dir.deleteRecursively()
    }

    @Test
    fun countsBytesInsteadOfTrustingTheProvider() {
        val dir = temp()
        val dest = File(dir, "x.zip")
        var served = 0L
        // An endless "zip" (a provider lying about its size): stopped right past the limit.
        val endless = object : InputStream() {
            override fun read(): Int = throw UnsupportedOperationException()
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                for (i in 0 until len) b[off + i] = if (served + i < 4) zip[(served + i).toInt()] else 1
                served += len
                return len
            }
        }
        try {
            LocalImport.copyValidated(endless, dest, 200_000)
            fail("no size limit")
        } catch (_: LocalImport.TooLarge) {
        }
        assertFalse(dest.exists())
        assertTrue(served < 200_000 + 64 * 1024 + 1)
        dir.deleteRecursively()
    }

    @Test
    fun zipSignatureCheck() {
        assertTrue(LocalImport.isZipSignature(zip.copyOf(4)))
        assertFalse(LocalImport.isZipSignature(byteArrayOf(0x50, 0x4b, 7, 8)))
        assertFalse(LocalImport.isZipSignature(byteArrayOf(0x50)))
        assertEquals(256L * 1024 * 1024, LocalImport.MAX_BYTES)
    }

    // ---- deep links ----

    @Test
    fun authCompleteLinksAreRecognizedExactly() {
        assertTrue(AuthManager.isAuthComplete("mygo-music://auth-complete"))
        assertTrue(AuthManager.isAuthComplete("mygo-music://auth-complete?state=1"))
        assertTrue(AuthManager.isAuthComplete("MYGO-MUSIC://auth-complete/x"))
        assertFalse(AuthManager.isAuthComplete("mygo-music://auth-completed"))
        assertFalse(AuthManager.isAuthComplete("mygo-music://install?repo=a/b"))
        assertFalse(AuthManager.isAuthComplete("https://auth-complete"))
    }
}
