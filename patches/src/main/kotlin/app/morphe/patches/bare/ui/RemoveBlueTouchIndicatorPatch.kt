package app.morphe.patches.bare.ui

import app.morphe.patcher.patch.Compatibility
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.rawResourcePatch
import org.brotli.dec.BrotliInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

private const val PAK_VERSION_5 = 5
private const val PAK_HEADER_SIZE = 12
private const val PAK_RESOURCE_ENTRY_SIZE = 6
private const val PAK_ALIAS_ENTRY_SIZE = 4

private const val GZIP_MAGIC_0: Byte = 0x1F
private const val GZIP_MAGIC_1: Byte = 0x8B.toByte()

private const val BROTLI_MAGIC_0: Byte = 0x1E
private const val BROTLI_MAGIC_1: Byte = 0x9B.toByte()
private const val BROTLI_HEADER_SIZE = 8 // 2-byte magic + 6-byte little-endian uncompressed size

private const val XHTML_NAMESPACE_URL = "http://www.w3.org/1999/xhtml"
private const val PATCH_MARKER = "/* morphe:remove-blue-touch-indicator */"
private const val TAP_HIGHLIGHT_RULE =
    "\n$PATCH_MARKER\n:root, html {\n    -webkit-tap-highlight-color: transparent;\n}\n"

private val HTML_DISPLAY_BLOCK_REGEX = Regex("""\bhtml\s*\{[^}]*\bdisplay\s*:\s*block\b""")
private val BODY_DISPLAY_BLOCK_REGEX = Regex("""\bbody\s*\{[^}]*\bdisplay\s*:\s*block\b""")

private data class PakMatch(
    val entryIndex: Int,
    val startOffset: Int,
    val endOffset: Int,
    val wasCompressed: Boolean,
    val cssText: String,
)

private fun isGzipped(bytes: ByteArray, start: Int, end: Int): Boolean =
    (end - start) >= 2 && bytes[start] == GZIP_MAGIC_0 && bytes[start + 1] == GZIP_MAGIC_1

private fun isBrotli(bytes: ByteArray, start: Int, end: Int): Boolean =
    (end - start) > BROTLI_HEADER_SIZE &&
        bytes[start] == BROTLI_MAGIC_0 &&
        bytes[start + 1] == BROTLI_MAGIC_1

private fun looksLikePlainCss(bytes: ByteArray, start: Int, end: Int): Boolean {
    var i = start
    if ((end - i) >= 3 &&
        bytes[i] == 0xEF.toByte() &&
        bytes[i + 1] == 0xBB.toByte() &&
        bytes[i + 2] == 0xBF.toByte()
    ) {
        i += 3
    }
    while (i < end) {
        val b = bytes[i].toInt() and 0xFF
        if (b == ' '.code || b == '\t'.code || b == '\r'.code || b == '\n'.code) {
            i++
            continue
        }
        return b == '@'.code || b == '/'.code
    }
    return false
}

private fun gunzipOrNull(bytes: ByteArray, start: Int, length: Int): String? =
    try {
        GZIPInputStream(ByteArrayInputStream(bytes, start, length)).use { stream ->
            stream.readBytes().toString(Charsets.UTF_8)
        }
    } catch (_: IOException) {
        null
    }

private fun unbrotliOrNull(bytes: ByteArray, start: Int, length: Int): String? =
    try {
        BrotliInputStream(
            ByteArrayInputStream(bytes, start + BROTLI_HEADER_SIZE, length - BROTLI_HEADER_SIZE),
        ).use { stream ->
            stream.readBytes().toString(Charsets.UTF_8)
        }
    } catch (_: Exception) {
        null
    }

private fun gzip(text: String): ByteArray {
    val output = ByteArrayOutputStream()
    GZIPOutputStream(output).use { stream ->
        stream.write(text.toByteArray(Charsets.UTF_8))
    }
    return output.toByteArray()
}

private fun isBlinkHtmlCss(css: String): Boolean {
    if (css.length < 5_000) return false
    if (!css.contains("@namespace") || !css.contains(XHTML_NAMESPACE_URL)) return false
    if (!css.contains("1__qem")) return false
    return HTML_DISPLAY_BLOCK_REGEX.containsMatchIn(css) &&
        BODY_DISPLAY_BLOCK_REGEX.containsMatchIn(css)
}

private fun patchResourcesPak(bytes: ByteArray, fileName: String): ByteArray? {
    if (bytes.size < PAK_HEADER_SIZE) {
        throw PatchException("$fileName is too small to be a valid Chromium PAK file.")
    }

    val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    val version = buffer.getInt(0)
    if (version != PAK_VERSION_5) {
        throw PatchException("Unsupported Chromium PAK version $version in $fileName (expected $PAK_VERSION_5).")
    }

    val resourceCount = buffer.getShort(8).toInt() and 0xFFFF
    val aliasCount = buffer.getShort(10).toInt() and 0xFFFF

    val resourceTableEntries = resourceCount + 1
    val aliasTableOffset = PAK_HEADER_SIZE + resourceTableEntries * PAK_RESOURCE_ENTRY_SIZE
    val dataStart = aliasTableOffset + aliasCount * PAK_ALIAS_ENTRY_SIZE
    if (dataStart > bytes.size) {
        throw PatchException("Corrupt PAK header in $fileName: data start ($dataStart) exceeds file size (${bytes.size}).")
    }

    val offsets = IntArray(resourceTableEntries)
    for (i in 0 until resourceTableEntries) {
        val rawOffset = buffer.getInt(PAK_HEADER_SIZE + i * PAK_RESOURCE_ENTRY_SIZE + 2).toLong() and 0xFFFFFFFFL
        if (rawOffset > bytes.size.toLong()) {
            throw PatchException("PAK entry $i offset ($rawOffset) exceeds file size (${bytes.size}) in $fileName.")
        }
        offsets[i] = rawOffset.toInt()
        if (i > 0 && offsets[i] < offsets[i - 1]) {
            throw PatchException("PAK offsets are not monotonic at entry $i in $fileName.")
        }
    }

    if (offsets[0] < dataStart) {
        throw PatchException("First PAK entry offset (${offsets[0]}) overlaps header/tables ($dataStart) in $fileName.")
    }

    val matches = mutableListOf<PakMatch>()
    for (i in 0 until resourceCount) {
        val start = offsets[i]
        val end = offsets[i + 1]
        val length = end - start
        if (length <= 0) continue

        val gzipped = isGzipped(bytes, start, end)
        val brotli = !gzipped && isBrotli(bytes, start, end)
        val cssText = when {
            gzipped -> gunzipOrNull(bytes, start, length)
            brotli -> unbrotliOrNull(bytes, start, length)
            looksLikePlainCss(bytes, start, end) -> String(bytes, start, length, Charsets.UTF_8)
            else -> null
        } ?: continue

        if (isBlinkHtmlCss(cssText)) {
            matches += PakMatch(
                entryIndex = i,
                startOffset = start,
                endOffset = end,
                wasCompressed = gzipped || brotli,
                cssText = cssText,
            )
        }
    }

    if (matches.isEmpty()) return null
    if (matches.size > 1) {
        throw PatchException("Matched ${matches.size} candidate html.css entries in $fileName; expected exactly 1.")
    }

    val match = matches.single()
    if (match.cssText.contains(PATCH_MARKER)) {
        return bytes
    }

    val hasTrailingNul = match.cssText.endsWith('\u0000')
    val baseCss = match.cssText.trimEnd('\u0000')
    val updatedCss = baseCss + TAP_HIGHLIGHT_RULE + if (hasTrailingNul) "\u0000" else ""

    val newEntryBytes = if (match.wasCompressed) {
        gzip(updatedCss)
    } else {
        updatedCss.toByteArray(Charsets.UTF_8)
    }

    val oldEntryLength = match.endOffset - match.startOffset
    val delta = newEntryBytes.size - oldEntryLength
    val patchedBytes = ByteArray(bytes.size + delta)

    // Copy header, resource table, alias table, and all entries before html.css.
    System.arraycopy(bytes, 0, patchedBytes, 0, match.startOffset)
    // Write patched html.css payload.
    System.arraycopy(newEntryBytes, 0, patchedBytes, match.startOffset, newEntryBytes.size)
    // Copy remaining entries after html.css.
    System.arraycopy(
        bytes,
        match.endOffset,
        patchedBytes,
        match.startOffset + newEntryBytes.size,
        bytes.size - match.endOffset,
    )

    // Shift every offset after the modified entry (including the trailing sentinel).
    // The alias table maps aliasId -> entryIndex, so it does not need offset updates.
    val outBuffer = ByteBuffer.wrap(patchedBytes).order(ByteOrder.LITTLE_ENDIAN)
    for (j in (match.entryIndex + 1)..resourceCount) {
        val offsetFieldPos = PAK_HEADER_SIZE + j * PAK_RESOURCE_ENTRY_SIZE + 2
        outBuffer.putInt(offsetFieldPos, offsets[j] + delta)
    }

    return patchedBytes
}

@Suppress("unused")
val removeBlueTouchIndicatorPatch = rawResourcePatch(
    name = "Remove blue touch indicator",
    description = "Removes Chromium's default blue tap highlight by adding a gentle rule to Blink's built-in User-Agent stylesheet.",
) {
    compatibleWith(
        Compatibility(
            name = "Bare Browser",
            packageName = "org.barebrowser",
        ),
    )

    execute {
        val pakPaths = decode("assets/resources.pak*")
            .ifEmpty {
                val assetsDir = get("assets", copy = false)
                if (assetsDir.isDirectory) {
                    assetsDir.listFiles()
                        ?.filter { it.isFile && it.name.startsWith("resources.pak") }
                        ?.map { "assets/${it.name}" }
                        .orEmpty()
                } else {
                    emptyList()
                }
            }
            .sorted()

        if (pakPaths.isEmpty()) {
            throw PatchException("No assets/resources.pak* file found in Bare Browser APK.")
        }

        var patchedCount = 0
        for (pakPath in pakPaths) {
            val pakName = pakPath.substringAfterLast('/')
            val originalBytes = get(pakPath, copy = false).readBytes()
            val patchedBytes = patchResourcesPak(originalBytes, pakName) ?: continue

            get(pakPath, copy = true).writeBytes(patchedBytes)
            patchedCount++
        }

        if (patchedCount == 0) {
            throw PatchException(
                "Blink's html.css was not found in ${pakPaths.joinToString()}. " +
                    "A newer Chromium build may have changed its format or compression.",
            )
        }
    }
}
