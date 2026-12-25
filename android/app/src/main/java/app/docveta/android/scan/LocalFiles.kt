package app.docveta.android.scan

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.Build
import android.os.ParcelFileDescriptor
import app.docveta.android.data.Library
import app.docveta.android.data.PageText
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** What the server does with a new file, done on the phone: a small picture of it, its page count and its text. */
object LocalFiles {
    private const val THUMB_WIDTH = 400

    /** Wide enough for the text reader, small enough for a phone's memory. */
    private const val READ_WIDTH = 1600

    private fun <T> pdf(f: File, block: (PdfRenderer) -> T): T =
        ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY).use { fd -> PdfRenderer(fd).use(block) }

    private fun render(r: PdfRenderer, page: Int, width: Int): Bitmap = r.openPage(page).use { p ->
        val h = (width.toLong() * p.height / p.width.coerceAtLeast(1)).toInt().coerceIn(1, width * 4)
        Bitmap.createBitmap(width, h, Bitmap.Config.ARGB_8888).also {
            it.eraseColor(Color.WHITE)
            p.render(it, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
        }
    }

    /** Makes the thumbnail and counts the pages. A file that can't be drawn (a password, another format) just has neither. */
    fun prepare(library: Library, id: String) {
        val d = library.get(id) ?: return
        val f = library.file(d)
        var pages: Int? = null
        val picture = runCatching {
            when {
                d.doc.isPdf -> pdf(f) { r -> pages = r.pageCount; render(r, 0, THUMB_WIDTH) }
                d.doc.isImage -> {
                    pages = 1
                    val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(f.path, size)
                    var sample = 1
                    while (size.outWidth / (sample * 2) >= THUMB_WIDTH) sample *= 2
                    ImageIO.decodeUpright({ f.inputStream() }, ImageIO.orientationOf { f.inputStream() }, THUMB_WIDTH * 2)
                }
                else -> null
            }
        }.getOrNull()
        if (picture != null) runCatching {
            ImageIO.saveJpeg(picture, library.thumbnail(id), 80)
            picture.recycle()
        }
        library.change(id) { it.copy(doc = it.doc.copy(pageCount = pages, hasThumbnail = library.thumbnail(id).isFile)) }
    }

    /** UTF-8 or UTF-16, as Windows' Notepad saves it, else Windows' own characters. */
    fun decodeText(b: ByteArray): String = when {
        b.size >= 2 && b[0] == 0xFF.toByte() && b[1] == 0xFE.toByte() -> String(b, 2, b.size - 2, Charsets.UTF_16LE)
        b.size >= 2 && b[0] == 0xFE.toByte() && b[1] == 0xFF.toByte() -> String(b, 2, b.size - 2, Charsets.UTF_16BE)
        else -> runCatching { Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(b)).toString().removePrefix("\uFEFF") }
            .getOrElse { String(b, charset("windows-1252")) }
    }

    /** The text of a file, page by page; null when there is none to be found here. */
    suspend fun read(ctx: Context, f: File, mime: String, script: String): List<PageText>? = withContext(Dispatchers.Default) {
        when {
            mime == "text/plain" -> f.inputStream().use { i -> listOf(PageText(decodeText(i.readNBytesCompat(2_000_000)), 1)) }
            mime == "application/pdf" -> {
                own(f)?.let { return@withContext it }
                if (!PhoneOcr.supported(ctx)) return@withContext null
                PhoneOcr.reader(ctx).use { ocr ->
                    val n = pdf(f) { it.pageCount }
                    (0 until n.coerceAtMost(MAX_PAGES)).map { i ->
                        ensureActive()
                        val bmp = pdf(f) { render(it, i, READ_WIDTH) }
                        PageText(PhoneOcr.textOf(ocr.readPage(ImageIO.toRaster(bmp).also { bmp.recycle() }, listOf(script))), i + 1)
                    }
                }
            }
            mime.startsWith("image/") -> {
                if (!PhoneOcr.supported(ctx)) return@withContext null
                PhoneOcr.reader(ctx).use { ocr ->
                    val bmp = ImageIO.decodeUpright({ f.inputStream() }, ImageIO.orientationOf { f.inputStream() }, READ_WIDTH * 2)
                    listOf(PageText(PhoneOcr.textOf(ocr.readPage(ImageIO.toRaster(bmp).also { bmp.recycle() }, listOf(script))), 1))
                }
            }
            else -> null
        }?.takeIf { l -> l.any { it.text.isNotBlank() } }
    }

    private fun java.io.InputStream.readNBytesCompat(max: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        while (out.size() < max) {
            val n = read(buf, 0, minOf(buf.size, max - out.size()))
            if (n < 0) break
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    /** The PDF's own text (Android 15 and newer can give it), when all of it has some. */
    @SuppressLint("NewApi")
    private fun own(f: File): List<PageText>? {
        if (Build.VERSION.SDK_INT < 35) return null
        return runCatching {
            pdf(f) { r -> (0 until r.pageCount.coerceAtMost(500)).map { i -> r.openPage(i).use { p -> PageText(p.textContents.joinToString("\n") { it.text }.trim(), i + 1) } } }
        }.getOrNull()?.takeIf { l -> l.any { it.text.isNotBlank() } }
    }

    /** ponytail: the first 60 pages of a scanned PDF are read on the phone; a server reads all of them. */
    private const val MAX_PAGES = 60
}
