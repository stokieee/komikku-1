package eu.kanade.tachiyomi.util.storage

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.pdf.PdfDocument
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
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
        MERGE_ALL,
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
        val debugInfo: String = "",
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

        val rootDir = DocumentFile.fromTreeUri(context, treeUri)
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
            return@withContext ExportResult(
                filesCreated = 0,
                pagesExported = 0,
                skippedChapters = skipped,
                debugInfo = "No chapter files found on disk",
            )
        }

        val diagnostics = mutableListOf<String>()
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
                        pageIndex = appendChapterToPdf(context, document, item.file, pageIndex, diagnostics)
                    }
                    totalPages = pageIndex - 1
                    if (totalPages > 0) {
                        context.contentResolver.openOutputStream(outFile.uri)?.use { out ->
                            document.writeTo(out)
                        } ?: throw IllegalStateException("Cannot open output stream for PDF")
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
                    val folderName = sanitizePdfName(manga.title)
                    val mangaFolder = rootDir.findFile(folderName)?.takeIf { it.isDirectory }
                        ?: rootDir.createDirectory(folderName)
                        ?: rootDir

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
                            val nextPage = appendChapterToPdf(context, document, item.file, 1, diagnostics)
                            val written = nextPage - 1
                            if (written > 0) {
                                context.contentResolver.openOutputStream(outFile.uri)?.use { out ->
                                    document.writeTo(out)
                                } ?: throw IllegalStateException("Cannot open output stream for PDF")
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
                                pageIndex = appendChapterToPdf(context, document, item.file, pageIndex, diagnostics)
                            }
                            val written = pageIndex - 1
                            if (written > 0) {
                                context.contentResolver.openOutputStream(outFile.uri)?.use { out ->
                                    document.writeTo(out)
                                } ?: throw IllegalStateException("Cannot open output stream for PDF")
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
            debugInfo = diagnostics.firstOrNull().orEmpty(),
        )
    }

    private fun appendChapterToPdf(
        context: Context,
        document: PdfDocument,
        chapterFile: UniFile,
        startPageNumber: Int,
        diagnostics: MutableList<String>,
    ): Int {
        var pageNum = startPageNumber

        if (chapterFile.isDirectory) {
            val allFiles = chapterFile.listFiles().orEmpty()
            val imageFiles = allFiles
                .filter { it.isFile && isImageFileName(it.name) }
                .sortedWith { a, b ->
                    (a.name ?: "").compareToCaseInsensitiveNaturalOrder(b.name ?: "")
                }

            if (imageFiles.isEmpty()) {
                diagnostics.add("Dir '${chapterFile.name}' has ${allFiles.size} files (first: ${allFiles.firstOrNull()?.name})")
            }

            for (imgFile in imageFiles) {
                val bytes = readUniFileBytes(context, imgFile)
                if (drawBytesAsPage(document, bytes, pageNum, imgFile.name, diagnostics)) {
                    pageNum++
                }
            }
        } else {
            val entries = mutableListOf<Pair<String, ByteArray>>()
            var totalZipEntries = 0
            var firstEntryName: String? = null

            val rawStream = try {
                chapterFile.openInputStream()
            } catch (_: Exception) {
                context.contentResolver.openInputStream(chapterFile.uri)
            }

            if (rawStream == null) {
                diagnostics.add("Cannot open stream for '${chapterFile.name}'")
                return pageNum
            }

            rawStream.use { raw ->
                ZipInputStream(BufferedInputStream(raw)).use { zip ->
                    var entry = zip.nextEntry
                    while (entry != null) {
                        totalZipEntries++
                        if (firstEntryName == null) firstEntryName = entry.name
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

            if (entries.isEmpty()) {
                diagnostics.add("File '${chapterFile.name}' isDir=false zipEntries=$totalZipEntries first=$firstEntryName")
            }

            entries.sortWith { a, b -> a.first.compareToCaseInsensitiveNaturalOrder(b.first) }

            for ((entryName, bytes) in entries) {
                if (drawBytesAsPage(document, bytes, pageNum, entryName, diagnostics)) {
                    pageNum++
                }
            }
        }

        return pageNum
    }

    private fun readUniFileBytes(context: Context, file: UniFile): ByteArray {
        return try {
            file.openInputStream().use { it.readBytes() }
        } catch (_: Exception) {
            context.contentResolver.openInputStream(file.uri)?.use { it.readBytes() } ?: ByteArray(0)
        }
    }

    private fun drawBytesAsPage(
        document: PdfDocument,
        bytes: ByteArray,
        pageNumber: Int,
        label: String?,
        diagnostics: MutableList<String>,
    ): Boolean {
        if (bytes.isEmpty()) {
            diagnostics.add("Empty bytes for $label")
            return false
        }

        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, boundsOpts)
        if (boundsOpts.outWidth <= 0 || boundsOpts.outHeight <= 0) {
            diagnostics.add("Unsupported image format for $label (${bytes.size}B)")
            return false
        }

        var sampleSize = 1
        val maxDimension = 4096
        while (boundsOpts.outWidth / sampleSize > maxDimension || boundsOpts.outHeight / sampleSize > maxDimension) {
            sampleSize *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts)
        if (bitmap == null) {
            diagnostics.add("Bitmap decode null for $label")
            return false
        }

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

    private fun createUniquePdfFile(dir: DocumentFile, baseName: String): DocumentFile {
        var candidate = "$baseName.pdf"
        var counter = 1
        while (dir.findFile(candidate) != null) {
            candidate = "${baseName}_$counter.pdf"
            counter++
        }
        return dir.createFile("application/pdf", candidate.removeSuffix(".pdf"))
            ?: throw IllegalStateException("Failed to create PDF file: $candidate")
    }
}
