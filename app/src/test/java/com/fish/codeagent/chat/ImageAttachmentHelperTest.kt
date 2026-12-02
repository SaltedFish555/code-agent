package com.fish.codeagent.chat

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class ImageAttachmentHelperTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @After
    fun tearDown() {
        ImageAttachmentHelper.resetConfiguredAttachmentsDirForTest()
    }

    @Test
    fun `detectRawImageExtension recognizes jpeg png webp and gif magic headers`() {
        assertEquals("jpg", ImageAttachmentHelper.detectRawImageExtension(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())))
        assertEquals("png", ImageAttachmentHelper.detectRawImageExtension(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D)))
        assertEquals("webp", ImageAttachmentHelper.detectRawImageExtension("RIFF1234WEBP".toByteArray()))
        assertEquals("gif", ImageAttachmentHelper.detectRawImageExtension("GIF89a".toByteArray()))
        assertNull(ImageAttachmentHelper.detectRawImageExtension("plain text".toByteArray()))
    }

    @Test
    fun `mimeTypeForPath maps extensions accurately`() {
        assertEquals("image/jpeg", ImageAttachmentHelper.mimeTypeForPath("/a/b/img.jpg"))
        assertEquals("image/png", ImageAttachmentHelper.mimeTypeForPath("/a/b/img.PNG"))
        assertEquals("image/webp", ImageAttachmentHelper.mimeTypeForPath("/a/b/img.webp"))
        assertEquals("image/gif", ImageAttachmentHelper.mimeTypeForPath("/a/b/img.gif"))
    }

    @Test
    fun `encodePathsAsDataUrls enforces canonical containment image magic header and size cap`() {
        val filesDir = tmp.newFolder("app_files")
        ImageAttachmentHelper.configureAttachmentsDir(filesDir)
        val attachDir = File(filesDir, "attachments").apply { mkdirs() }

        val validJpg = File(attachDir, "ok.jpg").apply {
            writeBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10))
        }
        val fakeTextAsJpg = File(attachDir, "secret.jpg").apply {
            writeText("API_KEY=super_secret_env")
        }
        val outsideSecret = File(filesDir, "outside.jpg").apply {
            writeBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()))
        }
        val symlinkEscape = File(attachDir, "escape.jpg")
        Files.createSymbolicLink(symlinkEscape.toPath(), outsideSecret.toPath())

        val oversized = File(attachDir, "huge.jpg").apply {
            val bytes = ByteArray((ImageAttachmentHelper.MAX_ENCODED_IMAGE_BYTES + 16).toInt())
            bytes[0] = 0xFF.toByte()
            bytes[1] = 0xD8.toByte()
            bytes[2] = 0xFF.toByte()
            writeBytes(bytes)
        }

        val urls = ImageAttachmentHelper.encodePathsAsDataUrls(
            listOf(
                validJpg.absolutePath,
                fakeTextAsJpg.absolutePath,
                outsideSecret.absolutePath,
                symlinkEscape.absolutePath,
                oversized.absolutePath,
                "${attachDir.absolutePath}/../outside.jpg",
            ),
        )
        assertEquals(1, urls.size)
        assertTrue(urls.single().startsWith("data:image/jpeg;base64,"))
    }

    @Test
    fun `deleteAttachmentFiles removes only files inside attachments dir`() {
        val filesDir = tmp.newFolder("del_files")
        ImageAttachmentHelper.configureAttachmentsDir(filesDir)
        val attachDir = File(filesDir, "attachments").apply { mkdirs() }
        val inside = File(attachDir, "mine.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val outside = File(filesDir, "keep.txt").apply { writeText("important") }
        val symlink = File(attachDir, "link.jpg")
        Files.createSymbolicLink(symlink.toPath(), outside.toPath())

        ImageAttachmentHelper.deleteAttachmentFiles(
            listOf(inside.absolutePath, outside.absolutePath, symlink.absolutePath),
        )
        assertFalse(inside.exists())
        assertTrue("Outside file must never be deleted", outside.exists())
    }

    @Test
    fun `encodePathsJson and decodePathsJson handle empty and malformed input safely`() {
        assertEquals("", ImageAttachmentHelper.encodePathsJson(emptyList()))
        assertEquals(emptyList<String>(), ImageAttachmentHelper.decodePathsJson(""))
        assertEquals(emptyList<String>(), ImageAttachmentHelper.decodePathsJson("{not-json"))
        val encoded = ImageAttachmentHelper.encodePathsJson(listOf("/a.jpg", "/b.png"))
        assertEquals(listOf("/a.jpg", "/b.png"), ImageAttachmentHelper.decodePathsJson(encoded))
    }

    @Test
    fun `cloneAttachmentsJsonForFork clones inside files and drops outside paths`() {
        val filesDir = tmp.newFolder("fork_files")
        ImageAttachmentHelper.configureAttachmentsDir(filesDir)
        val attachDir = File(filesDir, "attachments").apply { mkdirs() }
        val inside = File(attachDir, "orig.jpg").apply {
            writeBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()))
        }
        val outside = File(filesDir, "secret.jpg").apply { writeText("nope") }

        val srcJson = ImageAttachmentHelper.encodePathsJson(listOf(inside.absolutePath, outside.absolutePath))
        val clonedJson = ImageAttachmentHelper.cloneAttachmentsJsonForFork(srcJson)
        val clonedPaths = ImageAttachmentHelper.decodePathsJson(clonedJson)

        assertEquals(1, clonedPaths.size)
        assertFalse(clonedPaths.single() == inside.absolutePath)
        assertTrue(File(clonedPaths.single()).isFile)
    }

    @Test
    fun `ImageExifReader parses little endian and big endian JPEG orientation tags safely`() {
        val leJpeg = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(), // SOI
            0xFF.toByte(), 0xE1.toByte(), 0x00, 0x22, // APP1 len=34
            'E'.code.toByte(), 'x'.code.toByte(), 'i'.code.toByte(), 'f'.code.toByte(), 0, 0,
            'I'.code.toByte(), 'I'.code.toByte(), 0x2A, 0x00, // LE TIFF
            0x08, 0x00, 0x00, 0x00, // IFD0 offset = 8
            0x01, 0x00, // 1 entry
            0x12, 0x01, 0x03, 0x00, 0x01, 0x00, 0x00, 0x00, 0x06, 0x00, 0x00, 0x00, // Orientation = 6 (90 CW)
            0x00, 0x00, 0x00, 0x00,
        )
        assertEquals(ImageExifReader.ORIENTATION_ROTATE_90, ImageExifReader.parseJpegBytes(leJpeg))

        val beJpeg = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(),
            0xFF.toByte(), 0xE1.toByte(), 0x00, 0x22,
            'E'.code.toByte(), 'x'.code.toByte(), 'i'.code.toByte(), 'f'.code.toByte(), 0, 0,
            'M'.code.toByte(), 'M'.code.toByte(), 0x00, 0x2A, // BE TIFF
            0x00, 0x00, 0x00, 0x08,
            0x00, 0x01,
            0x01, 0x12, 0x00, 0x03, 0x00, 0x00, 0x00, 0x01, 0x00, 0x08, 0x00, 0x00, // Orientation = 8 (270 CW)
            0x00, 0x00, 0x00, 0x00,
        )
        assertEquals(ImageExifReader.ORIENTATION_ROTATE_270, ImageExifReader.parseJpegBytes(beJpeg))
        assertEquals(ImageExifReader.ORIENTATION_NORMAL, ImageExifReader.parseJpegBytes("not a jpeg".toByteArray()))
    }

    @Test
    fun `isPathAllowed and encodePathsAsDataUrls fail closed when attachments dir is not configured`() {
        ImageAttachmentHelper.resetConfiguredAttachmentsDirForTest()
        val anyFile = tmp.newFile("unconfigured.jpg").apply {
            writeBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10))
        }
        assertFalse("isPathAllowed must fail closed when attachments root is unset", ImageAttachmentHelper.isPathAllowed(anyFile.absolutePath))
        assertTrue(
            "encodePathsAsDataUrls must fail closed when attachments root is unset",
            ImageAttachmentHelper.encodePathsAsDataUrls(listOf(anyFile.absolutePath)).isEmpty(),
        )
    }
}
