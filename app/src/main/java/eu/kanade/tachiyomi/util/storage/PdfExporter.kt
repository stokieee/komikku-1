package eu.kanade.tachiyomi.util.storage

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.pdf.PdfDocument
import android.net.Uri
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.util.lang.compareToCaseInsensitiveNaturalOrder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.service.SourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.BufferedInputStream
import java.util.zip.ZipInputStream

object PdfExporter {

    enum class ExportMode {
        /** Combines all selected books/chapters into a single PDF file. */
        MERGE_ALL,

        /** Creates a separate PDF for each chapter (single-book mode) or each book (multi-book mode). */
        SEPARATE_FILES,
    }

    data class BookExportRequest(
        val manga: Manga,
        val chapters: List<Chapter>,
    )

    data class ExportResult(
        val filesCreated: Int,
        val pagesExported: Int,
        val skippedChapters: Int,
    )

    suspend fun exportToDirectory(
        context: Context,
        treeUri: Uri,
        requests: List<BookExportRequest>,
        mode: ExportMode,
        mergedFileName: String = "Komikku_Export",
        onProgress: (current: Int, total: Int, label: String) -> Unit = { _, _, _ -> },
    ): ExportResult = withContext(Dispatchers.IO) {
        val downloadProvider: DownloadProvider = Injekt.get()
        val sourceManager: SourceManager = Injekt.get()

        val rootDir = UniFile.fromTreeUri(context, treeUri)
            ?: throw IllegalStateException("Unable to access selected destination folder")

        data class ResolvedChapter(
            val manga: Manga,
            val chapter: Chapter,
            val file: UniFile,
        )

        val resolved = mutableListOf<ResolvedChapter>()
        var skipped = 0

        for (req in requests) {
            val source = sourceManager.getOrStub(req.manga.source)
            val orderedChapters = req.chapters.sortedBy { it.chapterNumber }
            for (chapter in orderedChapters) {
                val chapterFile = downloadProvider.findChapterDir(
                    chapterName = chapter.name,
                    chapterScanlator = chapter.scanlator,
                    chapterUrl = chapter.url,
                    mangaTitle = req.manga.ogTitle,
                    source = source,
                )
                if (chapterFile != null && chapterFile.exists()) {
                    resolved.add(ResolvedChapter(req.manga, chapter, chapterFile))
                } else {
                    skipped++
                }
            }
        }

        if (resolved.isEmpty()) {
            return@withContext ExportResult(filesCreated = 0, pagesExported = 0, skippedChapters = skipped)
        }

        var filesCreated = 0
        var totalPages = 0

        when (mode) {
            ExportMode.MERGE_ALL -> {
                val safeName = sanitizePdfName(mergedFileName)
                val outFile = createUniquePdfFile(rootDir, safeName)
                val document = PdfDocument()
                var pageIndex = 1

                try {
                    resolved.forEachIndexed { idx, item ->
                        onProgress(idx + 1, resolved.size, "${item.manga.title} - ${item.chapter.name}")
                        pageIndex = appendChapterToPdf(document, item.file, pageIndex)
                    }
                    totalPages = pageIndex - 1
                    if (totalPages > 0) {
                        outFile.openOutputStream().use { out ->
                            document.writeTo(out)
                        }
                        filesCreated = 1
                    } else {
                        outFile.delete()
                    }
                } finally {
                    document.close()
                }
            }

            ExportMode.SEPARATE_FILES -> {
                if (requests.size == 1) {
                    val manga = requests.first().manga
                    val mangaFolder = rootDir.createDirectory(sanitizePdfName(manga.title)) ?: rootDir
                    resolved.forEachIndexed { idx, item ->
                        onProgress(idx + 1, resolved.size, item.chapter.name)
                        val chapterTitle = if (!item.chapter.scanlator.isNullOrBlank()) {
                            "${item.chapter.name} [${item.chapter.scanlator}]"
                        } else {
                            item.chapter.name
                        }
                        val outFile = createUniquePdfFile(mangaFolder, sanitizePdfName(chapterTitle))
                        val document = PdfDocument()
                        try {
                            val nextPage = appendChapterToPdf(document, item.file, 1)
                            val written = nextPage - 1
                            if (written > 0) {
                                outFile.openOutputStream().use { out ->
                                    document.writeTo(out)
                                }
                                filesCreated++
                                totalPages += written
                            } else {
                                outFile.delete()
                            }
                        } finally {
                            document.close()
                        }
                    }
                } else {
                    val byManga = resolved.groupBy { it.manga.id }
                    var step = 0
                    for ((_, items) in byManga) {
                        val manga = items.first().manga
                        val outFile = createUniquePdfFile(rootDir, sanitizePdfName(manga.title))
                        val document = PdfDocument()
                        var pageIndex = 1
                        try {
                            for (item in items) {
                                step++
                                onProgress(step, resolved.size, "${manga.title} - ${item.chapter.name}")
                                pageIndex = appendChapterToPdf(document, item.file, pageIndex)
                            }
                            val written = pageIndex - 1
                            if (written > 0) {
                                outFile.openOutputStream().use { out ->
                                    document.writeTo(out)
                                }
                                filesCreated++
                                totalPages += written
                            } else {
                                outFile.delete()
                            }
                        } finally {
                            document.close()
                        }
                    }
                }
            }
        }

        ExportResult(
            filesCreated = filesCreated,
            pagesExported = totalPages,
            skippedChapters = skipped,
        )
    }

    private fun appendChapterToPdf(
        document: PdfDocument,
        chapterFile: UniFile,
        startPageNumber: Int,
    ): Int {
        var pageNum = startPageNumber

        if (chapterFile.isDirectory) {
            val imageFiles = chapterFile.listFiles()
                .orEmpty()
                .filter { it.isFile && isImageFileName(it.name) }
                .sortedWith { a, b ->
                    (a.name ?: "").compareToCaseInsensitiveNaturalOrder(b.name ?: "")
                }

            for (imgFile in imageFiles) {
                val bytes = imgFile.openInputStream().use { it.readBytes() }
                if (drawBytesAsPage(document, bytes, pageNum)) {
                    pageNum++
                }
            }
        } else {
            // Read all image entries from the CBZ/ZIP archive in a single pass
            val entries = mutableListOf<Pair<String, ByteArray>>()
            chapterFile.openInputStream().use { raw ->
                ZipInputStream(BufferedInputStream(raw)).use { zip ->
                    var entry = zip.nextEntry
                    while (entry != null) {
                        val entryName = entry.name
                        if (!entry.isDirectory && isImageFileName(entryName)) {
                            val bytes = zip.readBytes()
                            if (bytes.isNotEmpty()) {
                                entries.add(entryName to bytes)
                            }
                        }
                        zip.closeEntry()
                        entry = zip.nextEntry
                    }
                }
            }
            entries.sortWith { a, b -> a.first.compareToCaseInsensitiveNaturalOrder(b.first) }

            for ((_, bytes) in entries) {
                if (drawBytesAsPage(document, bytes, pageNum)) {
                    pageNum++
                }
            }
        }

        return pageNum
    }

    private fun drawBytesAsPage(
        document: PdfDocument,
        bytes: ByteArray,
        pageNumber: Int,
    ): Boolean {
        if (bytes.isEmpty()) return false

        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, boundsOpts)
        if (boundsOpts.outWidth <= 0 || boundsOpts.outHeight <= 0) return false

        var sampleSize = 1
        val maxDimension = 4096
        while (boundsOpts.outWidth / sampleSize > maxDimension || boundsOpts.outHeight / sampleSize > maxDimension) {
            sampleSize *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts) ?: return false

        return try {
            val pageInfo = PdfDocument.PageInfo.Builder(bitmap.width, bitmap.height, pageNumber).create()
            val page = document.startPage(pageInfo)
            page.canvas.drawBitmap(bitmap, 0f, 0f, null)
            document.finishPage(page)
            true
        } finally {
            bitmap.recycle()
        }
    }

    private fun isImageFileName(name: String?): Boolean {
        if (name == null) return false
        val lower = name.substringAfterLast('/').lowercase()
        if (lower.startsWith(".")) return false
        return lower.endsWith(".jpg") ||
            lower.endsWith(".jpeg") ||
            lower.endsWith(".png") ||
            lower.endsWith(".webp") ||
            lower.endsWith(".gif") ||
            lower.endsWith(".bmp") ||
            lower.endsWith(".avif")
    }

    private fun sanitizePdfName(raw: String): String {
        return DiskUtil.buildValidFilename(raw).ifBlank { "Export" }
    }

    private fun createUniquePdfFile(dir: UniFile, baseName: String): UniFile {
        var candidate = "$baseName.pdf"
        var counter = 1
        while (dir.findFile(candidate) != null) {
            candidate = "${baseName}_$counter.pdf"
            counter++
        }
        return dir.createFile(candidate)
            ?: throw IllegalStateException("Failed to create PDF file: $candidate")
    }
}
