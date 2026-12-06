package com.zeroreader.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import com.github.junrar.Archive
import org.jsoup.Jsoup
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.util.zip.ZipFile

class BookEngine {

    enum class Format { PDF, CBZ, CBR, EPUB, NONE }

    var currentFormat = Format.NONE
    var totalPages = 0
        private set

    private var pdfRenderer: PdfRenderer? = null
    private var fileDescriptor: ParcelFileDescriptor? = null
    private var zipFile: ZipFile? = null
    private var entriesList: List<String> = emptyList()
    private var rarFile: File? = null
    private var lastBitmap: Bitmap? = null

    fun openFile(file: File, hintName: String = ""): Boolean {
        close()
        val detected = detectFormat(file, hintName)
        return try {
            when (detected) {
                Format.PDF -> {
                    currentFormat = Format.PDF
                    fileDescriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                    pdfRenderer = PdfRenderer(fileDescriptor!!)
                    totalPages = pdfRenderer!!.pageCount
                    totalPages > 0
                }
                Format.CBZ -> openAsZipComic(file)
                Format.CBR -> {
                    // Muchos .cbr son realmente archivos ZIP renombrados; si falla RAR, probamos ZIP
                    if (!openAsRarComic(file)) {
                        openAsZipComic(file)
                    } else {
                        true
                    }
                }
                Format.EPUB -> {
                    currentFormat = Format.EPUB
                    zipFile = ZipFile(file)
                    entriesList = zipFile!!.entries().asSequence()
                        .filter { !it.isDirectory && (it.name.endsWith(".html", true) || it.name.endsWith(".xhtml", true) || it.name.endsWith(".htm", true)) }
                        .map { it.name }
                        .sorted()
                        .toList()
                    totalPages = entriesList.size
                    totalPages > 0
                }
                else -> false
            }
        } catch (e: Exception) {
            e.printStackTrace()
            close()
            false
        }
    }

    private fun detectFormat(file: File, hintName: String): Format {
        val header = ByteArray(8)
        val readBytes = FileInputStream(file).use { it.read(header) }
        if (readBytes >= 4) {
            // Firma %PDF
            if (header[0] == 0x25.toByte() && header[1] == 0x50.toByte() &&
                header[2] == 0x44.toByte() && header[3] == 0x46.toByte()) {
                return Format.PDF
            }
            // Firma Rar! (0x52 0x61 0x72 0x21)
            if (header[0] == 0x52.toByte() && header[1] == 0x61.toByte() &&
                header[2] == 0x72.toByte() && header[3] == 0x21.toByte()) {
                return Format.CBR
            }
            // Firma PK\x03\x04 (ZIP -> puede ser CBZ o EPUB)
            if (header[0] == 0x50.toByte() && header[1] == 0x4B.toByte() &&
                header[2] == 0x03.toByte() && header[3] == 0x04.toByte()) {
                if (hintName.lowercase().endsWith(".epub")) return Format.EPUB
                return try {
                    val tempZip = ZipFile(file)
                    val isEpub = tempZip.getEntry("mimetype") != null ||
                        tempZip.entries().asSequence().any { it.name.endsWith(".opf", true) }
                    tempZip.close()
                    if (isEpub) Format.EPUB else Format.CBZ
                } catch (e: Exception) {
                    Format.CBZ
                }
            }
        }
        return when (hintName.substringAfterLast('.', "").lowercase()) {
            "pdf" -> Format.PDF
            "cbz" -> Format.CBZ
            "cbr" -> Format.CBR
            "epub" -> Format.EPUB
            else -> Format.NONE
        }
    }

    private fun openAsZipComic(file: File): Boolean {
        return try {
            currentFormat = Format.CBZ
            zipFile = ZipFile(file)
            entriesList = zipFile!!.entries().asSequence()
                .filter { !it.isDirectory && !it.name.contains("__MACOSX") && isImage(it.name) }
                .map { it.name }
                .sorted()
                .toList()
            totalPages = entriesList.size
            totalPages > 0
        } catch (e: Exception) {
            false
        }
    }

    private fun openAsRarComic(file: File): Boolean {
        return try {
            currentFormat = Format.CBR
            rarFile = file
            val archive = Archive(file)
            entriesList = archive.fileHeaders
                .filter { !it.isDirectory && isImage(it.fileName) }
                .map { it.fileName }
                .sorted()
            archive.close()
            totalPages = entriesList.size
            totalPages > 0
        } catch (e: Exception) {
            false
        }
    }

    fun renderImagePage(index: Int, viewWidth: Int, viewHeight: Int): Bitmap? {
        if (index !in 0 until totalPages) return null
        lastBitmap?.recycle()
        lastBitmap = null

        val safeW = if (viewWidth > 0) viewWidth else 1024
        val safeH = if (viewHeight > 0) viewHeight else 600

        val bmp = when (currentFormat) {
            Format.PDF -> renderPdfPage(index, safeW, safeH)
            Format.CBZ -> renderCbzPage(index, safeW, safeH)
            Format.CBR -> renderCbrPage(index, safeW, safeH)
            else -> null
        }
        lastBitmap = bmp
        return bmp
    }

    private fun renderPdfPage(index: Int, targetW: Int, targetH: Int): Bitmap? {
        val page = pdfRenderer?.openPage(index) ?: return null
        val maxW = (targetW * 1.35f).toInt()
        val maxH = (targetH * 1.35f).toInt()
        val scale = minOf(maxW.toFloat() / page.width, maxH.toFloat() / page.height)
        val w = (page.width * scale).toInt().coerceAtLeast(1)
        val h = (page.height * scale).toInt().coerceAtLeast(1)

        // Android 8.1 PdfRenderer exige ARGB_8888 obligatoriamente
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)
        page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
        page.close()
        return bitmap
    }

    private fun renderCbzPage(index: Int, targetW: Int, targetH: Int): Bitmap? {
        val entry = zipFile?.getEntry(entriesList[index]) ?: return null
        val bytes = zipFile!!.getInputStream(entry).use { it.readBytes() }
        return decodeSampledBitmap(bytes, targetW, targetH)
    }

    private fun renderCbrPage(index: Int, targetW: Int, targetH: Int): Bitmap? {
        val file = rarFile ?: return null
        val targetName = entriesList[index]
        val archive = Archive(file)
        var result: Bitmap? = null
        for (header in archive.fileHeaders) {
            if (header.fileName == targetName) {
                val out = ByteArrayOutputStream()
                archive.extractFile(header, out)
                result = decodeSampledBitmap(out.toByteArray(), targetW, targetH)
                break
            }
        }
        archive.close()
        return result
    }

    fun renderEpubChapter(index: Int, nightMode: Boolean): String {
        if (currentFormat != Format.EPUB || index !in 0 until totalPages) return ""
        val entry = zipFile?.getEntry(entriesList[index]) ?: return ""
        val rawHtml = zipFile!!.getInputStream(entry).bufferedReader().use { it.readText() }
        val cleanBody = Jsoup.parse(rawHtml).body().html()

        val bg = if (nightMode) "#181818" else "#F4ECD8"
        val fg = if (nightMode) "#D0D0D0" else "#222222"

        return """
            <!DOCTYPE html>
            <html>
            <head>
            <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=4.0, user-scalable=yes">
            <style>
                body {
                    background-color: $bg;
                    color: $fg;
                    font-family: Georgia, serif;
                    font-size: 19px;
                    line-height: 1.65;
                    padding: 48px 20px 24px 20px;
                    margin: 0;
                    text-align: justify;
                }
                img { max-width: 100%; height: auto; }
            </style>
            </head>
            <body>$cleanBody</body>
            </html>
        """.trimIndent()
    }

    private fun decodeSampledBitmap(data: ByteArray, targetW: Int, targetH: Int): Bitmap? {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, options)

        var inSampleSize = 1
        val reqW = (targetW * 1.5f).toInt()
        val reqH = (targetH * 1.5f).toInt()
        if (options.outHeight > reqH || options.outWidth > reqW) {
            val halfHeight = options.outHeight / 2
            val halfWidth = options.outWidth / 2
            while ((halfHeight / inSampleSize) >= reqH && (halfWidth / inSampleSize) >= reqW) {
                inSampleSize *= 2
            }
        }

        val decodeOptions = BitmapFactory.Options().apply {
            this.inSampleSize = inSampleSize
            this.inPreferredConfig = Bitmap.Config.RGB_565
        }
        return BitmapFactory.decodeByteArray(data, 0, data.size, decodeOptions)
    }

    private fun isImage(name: String): Boolean {
        val lower = name.lowercase()
        return lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png") || lower.endsWith(".webp") || lower.endsWith(".gif")
    }

    fun close() {
        lastBitmap?.recycle()
        lastBitmap = null
        pdfRenderer?.close()
        pdfRenderer = null
        fileDescriptor?.close()
        fileDescriptor = null
        zipFile?.close()
        zipFile = null
        rarFile = null
        entriesList = emptyList()
        totalPages = 0
        currentFormat = Format.NONE
    }
}
