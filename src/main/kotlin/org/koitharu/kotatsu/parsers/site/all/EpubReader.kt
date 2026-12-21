package org.koitharu.kotatsu.parsers.site.all

import org.jsoup.Jsoup
import org.jsoup.parser.Parser
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.exception.ParseException
import org.koitharu.kotatsu.parsers.util.nullIfEmpty
import org.koitharu.kotatsu.parsers.util.textOrNull
import org.koitharu.kotatsu.parsers.util.urlDecode
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.Locale
import java.util.zip.ZipInputStream

internal data class EpubChapter(
	val path: String,
	val title: String?,
)

internal class ParsedEpub(
	val title: String?,
	val authors: List<String>,
	val description: String?,
	val chapters: List<EpubChapter>,
	private val entries: Map<String, ByteArray>,
	private val entriesLower: Map<String, String>,
) {

	private fun findEntry(path: String): ByteArray? {
		val norm = EpubReader.normalizeZipPath(path)
		entries[norm]?.let { return it }
		val decoded = norm.urlDecode()
		entries[decoded]?.let { return it }
		entriesLower[norm.lowercase(Locale.ROOT)]?.let { entries[it]?.let { b -> return b } }
		entriesLower[decoded.lowercase(Locale.ROOT)]?.let { entries[it]?.let { b -> return b } }
		return null
	}

	fun renderChapterHtml(
		entryPath: String,
		context: MangaLoaderContext,
		remainingImageBudget: IntArray = intArrayOf(MAX_TOTAL_INLINE_IMAGE_BYTES),
		maxSingleImageBytes: Int = MAX_INLINE_IMAGE_BYTES,
	): String? {
		val bytes = findEntry(entryPath) ?: return null
		val doc = Jsoup.parse(String(bytes, Charsets.UTF_8))
		val body = doc.body().clone()
		body.select("script, style, iframe, ins, noscript").remove()

		val chapterDir = EpubReader.parentDir(entryPath)
		for (img in body.select("img[src]")) {
			val src = img.attr("src").trim()
			if (src.isEmpty() || src.startsWith("data:") || src.startsWith("http://") || src.startsWith("https://")) {
				continue
			}
			val resolved = EpubReader.resolveZipPath(chapterDir, src.substringBefore('#').substringBefore('?'))
			val imgBytes = findEntry(resolved)
			if (imgBytes != null && imgBytes.size <= maxSingleImageBytes && imgBytes.size <= remainingImageBudget[0]) {
				remainingImageBudget[0] -= imgBytes.size
				val mime = EpubReader.guessImageMime(resolved)
				img.attr("src", "data:$mime;base64,${context.encodeBase64(imgBytes)}")
			} else {
				img.remove()
			}
		}

		for (svgImg in body.select("image[xlink|href], image[href]")) {
			val href = svgImg.attr("xlink:href").ifBlank { svgImg.attr("href") }.trim()
			if (href.isEmpty() || href.startsWith("data:") || href.startsWith("http")) continue
			val resolved = EpubReader.resolveZipPath(chapterDir, href.substringBefore('#').substringBefore('?'))
			val imgBytes = findEntry(resolved)
			if (imgBytes != null && imgBytes.size <= maxSingleImageBytes && imgBytes.size <= remainingImageBudget[0]) {
				remainingImageBudget[0] -= imgBytes.size
				val mime = EpubReader.guessImageMime(resolved)
				val dataUri = "data:$mime;base64,${context.encodeBase64(imgBytes)}"
				if (svgImg.hasAttr("xlink:href")) svgImg.attr("xlink:href", dataUri)
				if (svgImg.hasAttr("href")) svgImg.attr("href", dataUri)
			} else {
				svgImg.remove()
			}
		}

		return body.html()
	}

	fun renderFullBookHtml(context: MangaLoaderContext): String {
		// Keep inline images tightly capped in single-document full-book mode so Chromium WebView
		// does not exceed tile memory limits on heavily illustrated EPUBs.
		val budget = intArrayOf(MAX_FULL_BOOK_INLINE_IMAGE_BYTES)
		val sb = StringBuilder()
		for (ch in chapters) {
			val html = renderChapterHtml(
				entryPath = ch.path,
				context = context,
				remainingImageBudget = budget,
				maxSingleImageBytes = MAX_FULL_BOOK_SINGLE_IMAGE_BYTES,
			)?.trim().orEmpty()
			if (html.isEmpty()) continue
			if (sb.isNotEmpty()) {
				sb.append("\n<hr/>\n")
			}
			val heading = ch.title?.trim()?.nullIfEmpty()
			if (heading != null && !html.startsWith("<h1", ignoreCase = true) && !html.startsWith("<h2", ignoreCase = true)) {
				sb.append("<h2>").append(EpubReader.escapeHtml(heading)).append("</h2>\n")
			}
			sb.append(html)
		}
		return sb.toString()
	}

	private companion object {
		const val MAX_INLINE_IMAGE_BYTES = 128 * 1024
		const val MAX_TOTAL_INLINE_IMAGE_BYTES = 1536 * 1024
		const val MAX_FULL_BOOK_SINGLE_IMAGE_BYTES = 48 * 1024
		const val MAX_FULL_BOOK_INLINE_IMAGE_BYTES = 128 * 1024
	}
}

internal object EpubReader {

	private const val MAX_ENTRY_BYTES = 5 * 1024 * 1024
	private const val MAX_STREAM_IMAGE_ENTRY_BYTES = 48 * 1024
	private const val MAX_STREAM_IMAGE_TOTAL_BYTES = 256 * 1024
	private const val MAX_NESTED_EPUB_BYTES = 16 * 1024 * 1024
	private const val MAX_NESTED_EPUB_DEPTH = 3
	private val ZLIB_BROKEN_COVER_REGEX = Regex(
		"""^https?://covers\.z-lib\.[a-z0-9.-]+/(covers\d+/.*)$""",
		RegexOption.IGNORE_CASE,
	)
	private val TAG_STRIP_REGEX = Regex("""<[^>]+>""")
	private val HEADING_REGEX = Regex("""<(?:h[1-3]|title)[^>]*>([\s\S]*?)</(?:h[1-3]|title)>""", RegexOption.IGNORE_CASE)

	fun normalizeZLibCoverUrl(url: String?): String? {
		val trimmed = url?.trim()?.nullIfEmpty() ?: return null
		val rewritten = ZLIB_BROKEN_COVER_REGEX.matchEntire(trimmed)?.let {
			"https://s3proxy-alp2-covers.cdn-zlib.sk/${it.groupValues[1]}"
		} ?: trimmed
		// Z-Library EAPI sometimes omits the "userbooks" segment, emitting ".../collections//<hash>.jpg" (HTTP 404).
		return rewritten.replace("/collections//", "/collections/userbooks/")
	}

	fun parse(bytes: ByteArray, sourceUrl: String): ParsedEpub =
		parseStream(ByteArrayInputStream(bytes), sourceUrl, earlyStop = false)

	/**
	 * Parses a fully buffered archive through its central directory. Only EPUB metadata, spine text,
	 * navigation files, and a capped set of small images are inflated; earlier large media is skipped.
	 */
	fun parseIndexed(bytes: ByteArray, sourceUrl: String): ParsedEpub =
		parseIndexedArchive(bytes, sourceUrl, depth = 0)

	private fun parseIndexedArchive(bytes: ByteArray, sourceUrl: String, depth: Int): ParsedEpub {
		if (depth > MAX_NESTED_EPUB_DEPTH) {
			throw ParseException("EPUB contains too many nested archives", sourceUrl)
		}
		val archive = IndexedZipArchive(bytes)
		val entries = LinkedHashMap<String, ByteArray>()
		val entriesLower = LinkedHashMap<String, String>()

		fun addEntry(entry: IndexedZipArchive.Entry, data: ByteArray) {
			val name = normalizeZipPath(entry.name)
			entries[name] = data
			entriesLower[name.lowercase(Locale.ROOT)] = name
		}

		val containerEntry = archive.find("META-INF/container.xml")
		val containerBytes = containerEntry?.let { archive.read(it, MAX_ENTRY_BYTES) }
		if (containerEntry != null && containerBytes != null) {
			addEntry(containerEntry, containerBytes)
		}
		val containerOpfPath = containerBytes?.let { data ->
			val containerDoc = Jsoup.parse(String(data, Charsets.UTF_8), "", Parser.xmlParser())
			containerDoc.selectFirst("rootfile[full-path]")?.attr("full-path")?.trim()?.nullIfEmpty()
		}
		val opfPath = containerOpfPath
			?: archive.entries.firstOrNull { it.name.endsWith(".opf", ignoreCase = true) }?.name
		val opfEntry = opfPath?.let(archive::find)
		val opfBytes = opfEntry?.let { archive.read(it, MAX_ENTRY_BYTES) }

		if (opfEntry == null || opfBytes == null) {
			if (containerEntry == null && opfEntry == null) {
				val nestedEpub = archive.entries.firstOrNull { it.name.endsWith(".epub", ignoreCase = true) }
				val nestedBytes = nestedEpub?.let { archive.read(it, MAX_NESTED_EPUB_BYTES) }
				if (nestedBytes != null) {
					return parseIndexedArchive(nestedBytes, sourceUrl, depth + 1)
				}
			}
			return parseEntries(entries, entriesLower, nestedEpubBytes = null, sourceUrl = sourceUrl)
		}
		addEntry(opfEntry, opfBytes)

		val opfDir = parentDir(opfEntry.name)
		val opfDoc = Jsoup.parse(String(opfBytes, Charsets.UTF_8), "", Parser.xmlParser())
		val manifestHref = LinkedHashMap<String, String>()
		val manifestMedia = HashMap<String, String>()
		var navPath: String? = null
		var ncxPath: String? = null
		for (item in opfDoc.select("manifest > item")) {
			val id = item.attr("id").trim().nullIfEmpty() ?: continue
			val href = item.attr("href").trim().nullIfEmpty() ?: continue
			val resolved = resolveZipPath(opfDir, href)
			val mediaType = item.attr("media-type").trim().lowercase(Locale.ROOT)
			val props = item.attr("properties").trim().lowercase(Locale.ROOT)
			manifestHref[id] = resolved
			manifestMedia[id] = mediaType
			if (navPath == null && props.split(' ').contains("nav")) navPath = resolved
			if (ncxPath == null && mediaType == "application/x-dtbncx+xml") ncxPath = resolved
		}
		val tocId = opfDoc.selectFirst("spine")?.attr("toc")?.trim()?.nullIfEmpty()
		if (tocId != null) manifestHref[tocId]?.let { ncxPath = it }

		val spinePaths = opfDoc.select("spine > itemref[idref]").mapNotNull { ref ->
			val idref = ref.attr("idref").trim()
			val media = manifestMedia[idref].orEmpty()
			if (media.isNotEmpty() && !media.contains("html") && !media.contains("xml")) {
				return@mapNotNull null
			}
			manifestHref[idref]
		}
		val textPaths = LinkedHashSet<String>()
		navPath?.let(textPaths::add)
		ncxPath?.let(textPaths::add)
		textPaths.addAll(spinePaths)
		if (spinePaths.isEmpty()) {
			archive.entries.asSequence()
				.filter { isChapterTextEntry(it.name) }
				.forEach { textPaths.add(it.name) }
		}
		for (path in textPaths) {
			val entry = archive.find(path) ?: continue
			if (!isTextOrMetadataEntry(entry.name.lowercase(Locale.ROOT))) continue
			val data = archive.read(entry, MAX_ENTRY_BYTES) ?: continue
			addEntry(entry, data)
		}

		var imageBytesStored = 0
		for (entry in archive.entries) {
			val lower = normalizeZipPath(entry.name).lowercase(Locale.ROOT)
			if (!isSmallImageEntry(lower) || imageBytesStored >= MAX_STREAM_IMAGE_TOTAL_BYTES) continue
			val cap = (MAX_STREAM_IMAGE_TOTAL_BYTES - imageBytesStored)
				.coerceAtMost(MAX_STREAM_IMAGE_ENTRY_BYTES)
			val data = archive.read(entry, cap) ?: continue
			addEntry(entry, data)
			imageBytesStored += data.size
		}
		return parseEntries(entries, entriesLower, nestedEpubBytes = null, sourceUrl = sourceUrl)
	}

	private fun isChapterTextEntry(path: String): Boolean {
		val lower = normalizeZipPath(path).lowercase(Locale.ROOT)
		return lower.endsWith(".xhtml") || lower.endsWith(".html") || lower.endsWith(".htm")
	}

	/**
	 * Streams an EPUB ZIP archive, discarding fonts/media/large images and (when [earlyStop] is true)
	 * stopping early as soon as the OPF metadata, TOC, and every spine chapter entry have been read.
	 * This avoids downloading megabytes of trailing image assets on heavily throttled mirrors.
	 */
	fun parseStream(input: InputStream, sourceUrl: String, earlyStop: Boolean = true): ParsedEpub {
		val entries = LinkedHashMap<String, ByteArray>()
		val entriesLower = LinkedHashMap<String, String>()
		var expectedTextEntries: MutableSet<String>? = null
		var opfPathFromContainer: String? = null
		var imageBytesStored = 0
		var nestedEpubBytes: ByteArray? = null

		fun markExpectedIfReady(entryName: String, data: ByteArray) {
			val lower = entryName.lowercase(Locale.ROOT)
			if (lower == "meta-inf/container.xml") {
				val containerDoc = Jsoup.parse(String(data, Charsets.UTF_8), "", Parser.xmlParser())
				opfPathFromContainer = containerDoc.selectFirst("rootfile[full-path]")
					?.attr("full-path")?.trim()?.nullIfEmpty()?.let(::normalizeZipPath)
			}
			val opfTarget = opfPathFromContainer
			val isOpf = if (opfTarget != null) {
				lower == opfTarget.lowercase(Locale.ROOT)
			} else {
				lower.endsWith(".opf")
			}
			if (isOpf && expectedTextEntries == null) {
				val opfDir = parentDir(entryName)
				val opfDoc = Jsoup.parse(String(data, Charsets.UTF_8), "", Parser.xmlParser())
				val manifestHref = HashMap<String, String>()
				val manifestMedia = HashMap<String, String>()
				val expected = HashSet<String>()
				for (item in opfDoc.select("manifest > item")) {
					val id = item.attr("id").trim().nullIfEmpty() ?: continue
					val href = item.attr("href").trim().nullIfEmpty() ?: continue
					val resolved = resolveZipPath(opfDir, href)
					val media = item.attr("media-type").trim().lowercase(Locale.ROOT)
					manifestHref[id] = resolved
					manifestMedia[id] = media
				}
				// Only wait for spine chapter entries (not toc.ncx / nav.xhtml, which many EPUBs
				// store at the very end of the archive after megabytes of trailing image assets).
				val spineItems = opfDoc.select("spine > itemref[idref]").mapNotNull { ref ->
					val idref = ref.attr("idref").trim()
					val media = manifestMedia[idref].orEmpty()
					if (media.isNotEmpty() && !media.contains("html") && !media.contains("xml")) {
						return@mapNotNull null
					}
					manifestHref[idref]
				}
				if (spineItems.isNotEmpty()) {
					for (p in spineItems) {
						expected.add(p.urlDecode().lowercase(Locale.ROOT))
					}
					// Remove entries already read before the OPF appeared
					for (existing in entriesLower.keys) {
						expected.remove(existing.urlDecode())
					}
					expectedTextEntries = expected
				}
			}
		}

		ZipInputStream(input).use { zis ->
			var entry = zis.nextEntry
			while (entry != null) {
				if (!entry.isDirectory) {
					val name = normalizeZipPath(entry.name)
					val lower = name.lowercase(Locale.ROOT)
					when {
						lower.endsWith(".epub") && entries.isEmpty() -> {
							nestedEpubBytes = readEntryCapped(zis, MAX_NESTED_EPUB_BYTES)
							if (nestedEpubBytes != null) {
								break
							}
						}
						isTextOrMetadataEntry(lower) -> {
							val data = readEntryCapped(zis, MAX_ENTRY_BYTES)
							if (data != null) {
								entries[name] = data
								entriesLower[lower] = name
								expectedTextEntries?.remove(lower)
								expectedTextEntries?.remove(lower.urlDecode())
								markExpectedIfReady(name, data)
							}
						}
						isSmallImageEntry(lower) && imageBytesStored < MAX_STREAM_IMAGE_TOTAL_BYTES -> {
							val cap = (MAX_STREAM_IMAGE_TOTAL_BYTES - imageBytesStored)
								.coerceAtMost(MAX_STREAM_IMAGE_ENTRY_BYTES)
							val data = readEntryCapped(zis, cap)
							if (data != null) {
								entries[name] = data
								entriesLower[lower] = name
								imageBytesStored += data.size
							}
						}
						else -> {
							// Skip fonts, audio, video, and large images without buffering them in RAM
						}
					}
				}
				val remaining = expectedTextEntries
				if (earlyStop && remaining != null && remaining.isEmpty()) {
					break
				}
				zis.closeEntry()
				entry = zis.nextEntry
			}
		}

		return parseEntries(entries, entriesLower, nestedEpubBytes, sourceUrl)
	}

	private fun parseEntries(
		entries: LinkedHashMap<String, ByteArray>,
		entriesLower: LinkedHashMap<String, String>,
		nestedEpubBytes: ByteArray?,
		sourceUrl: String,
	): ParsedEpub {
		// Handle archives that wrap an .epub inside a .zip (occasionally served by mirrors)
		if (entries.keys.none { it.endsWith(".opf", ignoreCase = true) } &&
			!entriesLower.containsKey("meta-inf/container.xml")
		) {
			val nested = nestedEpubBytes
				?: entries.entries.firstOrNull { it.key.endsWith(".epub", ignoreCase = true) }?.value
			if (nested != null) {
				return parse(nested, sourceUrl)
			}
		}

		fun findEntry(path: String): Pair<String, ByteArray>? {
			val norm = normalizeZipPath(path)
			entries[norm]?.let { return norm to it }
			val decoded = norm.urlDecode()
			entries[decoded]?.let { return decoded to it }
			entriesLower[norm.lowercase(Locale.ROOT)]?.let { actual ->
				entries[actual]?.let { return actual to it }
			}
			entriesLower[decoded.lowercase(Locale.ROOT)]?.let { actual ->
				entries[actual]?.let { return actual to it }
			}
			return null
		}

		val opfPath = findEntry("META-INF/container.xml")?.second?.let { containerBytes ->
			val containerDoc = Jsoup.parse(String(containerBytes, Charsets.UTF_8), "", Parser.xmlParser())
			containerDoc.selectFirst("rootfile[full-path]")?.attr("full-path")?.trim()?.nullIfEmpty()
		} ?: entries.keys.firstOrNull { it.endsWith(".opf", ignoreCase = true) }
			?: throw ParseException("Not a valid EPUB archive (OPF missing)", sourceUrl)

		val opfPair = findEntry(opfPath)
			?: throw ParseException("OPF file missing in EPUB: $opfPath", sourceUrl)
		val opfDir = parentDir(opfPair.first)
		val opfDoc = Jsoup.parse(String(opfPair.second, Charsets.UTF_8), "", Parser.xmlParser())

		val title = opfDoc.selectFirst("metadata > dc|title, metadata > title")?.textOrNull()
		val authors = opfDoc.select("metadata > dc|creator, metadata > creator")
			.mapNotNull { it.text().trim().nullIfEmpty() }
		val description = opfDoc.selectFirst("metadata > dc|description, metadata > description")
			?.text()?.let { raw ->
				if (raw.contains('<')) Jsoup.parse(raw).text().trim() else raw.trim()
			}?.nullIfEmpty()

		val manifestHref = LinkedHashMap<String, String>()
		val manifestMedia = LinkedHashMap<String, String>()
		var navPath: String? = null
		var ncxPath: String? = null

		for (item in opfDoc.select("manifest > item")) {
			val id = item.attr("id").trim().nullIfEmpty() ?: continue
			val href = item.attr("href").trim().nullIfEmpty() ?: continue
			val resolved = resolveZipPath(opfDir, href)
			val mediaType = item.attr("media-type").trim().lowercase(Locale.ROOT)
			val props = item.attr("properties").trim().lowercase(Locale.ROOT)
			manifestHref[id] = resolved
			manifestMedia[id] = mediaType
			if (navPath == null && props.split(' ').contains("nav")) {
				navPath = resolved
			}
			if (ncxPath == null && mediaType == "application/x-dtbncx+xml") {
				ncxPath = resolved
			}
		}

		val spineEl = opfDoc.selectFirst("spine")
		val tocId = spineEl?.attr("toc")?.trim()?.nullIfEmpty()
		if (tocId != null) {
			manifestHref[tocId]?.let { ncxPath = it }
		}

		val tocTitles = LinkedHashMap<String, String>()
		navPath?.let { path ->
			findEntry(path)?.let { (actualPath, data) ->
				val navDir = parentDir(actualPath)
				val navDoc = Jsoup.parse(String(data, Charsets.UTF_8))
				val tocNav = navDoc.selectFirst("nav[epub|type=toc], nav[role=doc-toc], nav") ?: navDoc
				for (a in tocNav.select("a[href]")) {
					val href = a.attr("href").substringBefore('#').trim().nullIfEmpty() ?: continue
					val label = a.text().trim().nullIfEmpty() ?: continue
					val target = resolveZipPath(navDir, href)
					tocTitles.putIfAbsent(target.lowercase(Locale.ROOT), label)
				}
			}
		}
		if (tocTitles.isEmpty() && ncxPath != null) {
			findEntry(ncxPath!!)?.let { (actualPath, data) ->
				val ncxDir = parentDir(actualPath)
				val ncxDoc = Jsoup.parse(String(data, Charsets.UTF_8), "", Parser.xmlParser())
				for (point in ncxDoc.select("navPoint")) {
					val src = point.selectFirst("> content[src]")?.attr("src")
						?.substringBefore('#')?.trim()?.nullIfEmpty() ?: continue
					val label = point.selectFirst("> navLabel > text")?.text()?.trim()?.nullIfEmpty() ?: continue
					val target = resolveZipPath(ncxDir, src)
					tocTitles.putIfAbsent(target.lowercase(Locale.ROOT), label)
				}
			}
		}

		val spinePaths = opfDoc.select("spine > itemref[idref]").mapNotNull { ref ->
			val idref = ref.attr("idref").trim()
			val media = manifestMedia[idref].orEmpty()
			if (media.isNotEmpty() && !media.contains("html") && !media.contains("xml")) {
				return@mapNotNull null
			}
			manifestHref[idref]
		}.ifEmpty {
			entries.keys.filter { it.endsWith(".xhtml", true) || it.endsWith(".html", true) || it.endsWith(".htm", true) }
				.sorted()
		}

		val allSpineChapters = ArrayList<EpubChapter>(spinePaths.size)
		val textChapters = ArrayList<EpubChapter>(spinePaths.size)

		for (path in spinePaths) {
			val pair = findEntry(path) ?: continue
			val rawXhtml = String(pair.second, Charsets.UTF_8)
			// Fast regex check avoids parsing every chapter with Jsoup twice (once here and once on render)
			val strippedText = TAG_STRIP_REGEX.replace(rawXhtml, " ").trim()
			val tocTitle = tocTitles[pair.first.lowercase(Locale.ROOT)]
				?: tocTitles[path.lowercase(Locale.ROOT)]
			val fallbackTitle = if (tocTitle == null) {
				HEADING_REGEX.find(rawXhtml)?.groupValues?.getOrNull(1)
					?.let { TAG_STRIP_REGEX.replace(it, "").trim().nullIfEmpty() }
			} else {
				null
			}
			val ch = EpubChapter(path = pair.first, title = tocTitle ?: fallbackTitle)
			allSpineChapters.add(ch)
			if (strippedText.isNotEmpty()) {
				textChapters.add(ch)
			}
		}

		val finalChapters = (if (textChapters.isNotEmpty()) textChapters else allSpineChapters)
			.mapIndexed { idx, ch ->
				ch.copy(title = ch.title ?: "Chapter ${idx + 1}")
			}

		if (finalChapters.isEmpty()) {
			throw ParseException("EPUB contains no readable chapters", sourceUrl)
		}

		return ParsedEpub(
			title = title,
			authors = authors,
			description = description,
			chapters = finalChapters,
			entries = entries,
			entriesLower = entriesLower,
		)
	}

	private fun isTextOrMetadataEntry(lowerPath: String): Boolean =
		lowerPath == "meta-inf/container.xml" ||
			lowerPath.endsWith(".opf") ||
			lowerPath.endsWith(".ncx") ||
			lowerPath.endsWith(".xhtml") ||
			lowerPath.endsWith(".html") ||
			lowerPath.endsWith(".htm") ||
			lowerPath.endsWith(".xml")

	private fun isSmallImageEntry(lowerPath: String): Boolean =
		lowerPath.endsWith(".jpg") ||
			lowerPath.endsWith(".jpeg") ||
			lowerPath.endsWith(".png") ||
			lowerPath.endsWith(".gif") ||
			lowerPath.endsWith(".webp") ||
			lowerPath.endsWith(".svg")

	private fun readEntryCapped(zis: ZipInputStream, maxBytes: Int): ByteArray? {
		val out = ByteArrayOutputStream()
		val buf = ByteArray(8192)
		var total = 0
		while (true) {
			val n = zis.read(buf)
			if (n <= 0) break
			total += n
			if (total > maxBytes) {
				return null
			}
			out.write(buf, 0, n)
		}
		return out.toByteArray()
	}

	fun normalizeZipPath(path: String): String =
		path.replace('\\', '/').trimStart('/')

	fun parentDir(path: String): String {
		val norm = normalizeZipPath(path)
		val idx = norm.lastIndexOf('/')
		return if (idx >= 0) norm.substring(0, idx) else ""
	}

	fun resolveZipPath(baseDir: String, relative: String): String {
		val clean = relative.replace('\\', '/')
		val combined = if (clean.startsWith("/") || baseDir.isEmpty()) {
			clean.trimStart('/')
		} else {
			"$baseDir/$clean"
		}
		val stack = ArrayList<String>()
		for (segment in combined.split('/')) {
			when {
				segment.isEmpty() || segment == "." -> Unit
				segment == ".." -> if (stack.isNotEmpty()) stack.removeAt(stack.lastIndex)
				else -> stack.add(segment)
			}
		}
		return stack.joinToString("/")
	}

	fun guessImageMime(path: String): String = when (path.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
		"png" -> "image/png"
		"gif" -> "image/gif"
		"webp" -> "image/webp"
		"svg" -> "image/svg+xml"
		else -> "image/jpeg"
	}

	fun escapeHtml(text: String): String {
		val sb = StringBuilder(text.length + 16)
		for (c in text) {
			when (c) {
				'&' -> sb.append("&amp;")
				'<' -> sb.append("&lt;")
				'>' -> sb.append("&gt;")
				'"' -> sb.append("&quot;")
				'\'' -> sb.append("&#39;")
				else -> sb.append(c)
			}
		}
		return sb.toString()
	}

	fun extractQueryParam(url: String, key: String): String? {
		val query = url.substringAfter('?', "").nullIfEmpty() ?: return null
		for (pair in query.split('&')) {
			val eq = pair.indexOf('=')
			if (eq > 0 && pair.substring(0, eq) == key) {
				return pair.substring(eq + 1)
			}
		}
		return null
	}
}
