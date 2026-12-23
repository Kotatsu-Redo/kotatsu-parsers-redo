package org.koitharu.kotatsu.parsers.site.all

import kotlinx.coroutines.delay
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.HttpStatusException
import org.jsoup.nodes.Document
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.PagedMangaParser
import org.koitharu.kotatsu.parsers.exception.ParseException
import org.koitharu.kotatsu.parsers.model.ContentType
import org.koitharu.kotatsu.parsers.model.Manga
import org.koitharu.kotatsu.parsers.model.MangaChapter
import org.koitharu.kotatsu.parsers.model.MangaListFilter
import org.koitharu.kotatsu.parsers.model.MangaListFilterCapabilities
import org.koitharu.kotatsu.parsers.model.MangaListFilterOptions
import org.koitharu.kotatsu.parsers.model.MangaPage
import org.koitharu.kotatsu.parsers.model.MangaParserSource
import org.koitharu.kotatsu.parsers.model.MangaState
import org.koitharu.kotatsu.parsers.model.MangaTag
import org.koitharu.kotatsu.parsers.model.RATING_UNKNOWN
import org.koitharu.kotatsu.parsers.model.SortOrder
import org.koitharu.kotatsu.parsers.util.LinkResolver
import org.koitharu.kotatsu.parsers.util.generateUid
import org.koitharu.kotatsu.parsers.util.htmlPageUrl
import org.koitharu.kotatsu.parsers.util.nullIfEmpty
import org.koitharu.kotatsu.parsers.util.parseHtml
import org.koitharu.kotatsu.parsers.util.runCatchingCancellable
import org.koitharu.kotatsu.parsers.util.textPages
import org.koitharu.kotatsu.parsers.util.toAbsoluteUrl
import org.koitharu.kotatsu.parsers.util.urlDecode
import java.io.IOException
import java.util.EnumSet
import java.util.Locale

@MangaSourceParser("LIBGEN", "Library Genesis", "", ContentType.BOOK)
internal class LibraryGenesisParser(context: MangaLoaderContext) :
	PagedMangaParser(context, MangaParserSource.LIBGEN, pageSize = 25) {

	override val configKeyDomain = ConfigKey.Domain("libgen.bz", "libgen.la", "libgen.li", "libgen.gl")

	@Volatile
	private var preferredMirror: String? = null

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.UPDATED,
		SortOrder.NEWEST,
	)

	override val filterCapabilities = MangaListFilterCapabilities(
		isSearchSupported = true,
		isSearchWithFiltersSupported = true,
		isMultipleTagsSupported = true,
	)

	override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
		super.onCreateConfig(keys)
		keys.add(userAgentKey)
	}

	override suspend fun getFilterOptions(): MangaListFilterOptions = MangaListFilterOptions(
		availableTags = setOf(
			MangaTag(title = "Fiction", key = "f", source = source),
			MangaTag(title = "Non-Fiction", key = "l", source = source),
			MangaTag(title = "Fiction (Russian)", key = "r", source = source),
		),
	)

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		val sanitizedQuery = filter.query?.trim()
			?.replace(SPHINX_SPECIAL_CHARS, " ")
			?.replace(MULTI_SPACE, " ")
			?.trim()
			?.nullIfEmpty()

		val topics = if (filter.tags.isNotEmpty()) {
			filter.tags.map { it.key }
		} else {
			listOf("f", "l")
		}

		var lastError: Exception? = null
		val mirrors = candidateDomains()
		for ((index, mirror) in mirrors.withIndex()) {
			if (index > 0) {
				delay(500L * index)
			}
			val url = buildListUrl(mirror, page, order, sanitizedQuery, topics)
			try {
				val doc = webClient.httpGet(url).parseHtml()
				val items = parseBookList(doc, mirror)
				if (items.isNotEmpty()) {
					preferredMirror = mirror
					return items
				}
				// Browsing EPUBs should always return results; an empty response indicates a transient Sphinx/mirror error.
				if (sanitizedQuery == null || isMirrorErrorPage(doc)) {
					continue
				}
				return emptyList()
			} catch (e: IOException) {
				if (e is HttpStatusException && e.statusCode in 400..499 && e.statusCode != 403 && e.statusCode != 429) {
					throw e
				}
				lastError = e
			}
		}
		if (lastError != null) {
			throw lastError
		}
		return emptyList()
	}

	private fun buildListUrl(
		mirror: String,
		page: Int,
		order: SortOrder,
		sanitizedQuery: String?,
		topics: List<String>,
	): HttpUrl = "https://$mirror/index.php".toHttpUrl().newBuilder().apply {
		if (sanitizedQuery != null) {
			addQueryParameter("req", "$sanitizedQuery ext:epub")
			addQueryParameter("gmode", "on")
			addQueryParameter("columns[]", "t")
			addQueryParameter("columns[]", "a")
		} else {
			// Querying the indexed extension column directly avoids slow Sphinx full-text scans
			addQueryParameter("req", "epub")
			addQueryParameter("columns[]", "e")
		}
		addQueryParameter("objects[]", "f")
		for (topic in topics) {
			addQueryParameter("topics[]", topic)
		}
		addQueryParameter("res", pageSize.toString())
		addQueryParameter("covers", "on")
		addQueryParameter("filesuns", "all")
		addQueryParameter("curtab", "f")
		when (order) {
			SortOrder.NEWEST -> {
				addQueryParameter("order", "year")
				addQueryParameter("ordermode", "desc")
			}
			else -> {
				addQueryParameter("order", "f_id")
				addQueryParameter("ordermode", "desc")
			}
		}
		if (page > 1) {
			addQueryParameter("page", page.toString())
		}
	}.build()

	private fun parseBookList(doc: Document, activeDomain: String): List<Manga> {
		val rows = doc.select("table#tablelibgen tbody tr, table.table tbody tr")
			.ifEmpty { doc.select("tr:has(a[href*=ads.php?md5=])") }
		val seen = HashSet<String>(rows.size)
		return rows.mapNotNull { row ->
			val adsLink = row.selectFirst("a[href*=ads.php?md5=]") ?: return@mapNotNull null
			val md5 = MD5_REGEX.find(adsLink.attr("href"))?.groupValues?.getOrNull(1)?.lowercase(Locale.ROOT)
				?: return@mapNotNull null
			if (!seen.add(md5)) {
				return@mapNotNull null
			}

			val tds = row.select("td")
			val titleCellIndex = tds.indexOfFirst { td ->
				td.selectFirst("img") == null && td.selectFirst("a[href*=edition.php]") != null
			}
			if (titleCellIndex < 0) {
				return@mapNotNull null
			}

			val titleCell = tds[titleCellIndex]
			val titleLink = titleCell.select("a[href*=edition.php]")
				.firstOrNull { it.text().isNotBlank() }
				?: return@mapNotNull null
			val title = titleLink.ownText().trim().nullIfEmpty()
				?: titleLink.text().trim().nullIfEmpty()
				?: return@mapNotNull null

			val author = tds.getOrNull(titleCellIndex + 1)?.text()?.trim()?.nullIfEmpty()
			val cover = row.selectFirst("img[src]")?.attr("src")?.trim()?.nullIfEmpty()?.toAbsoluteUrl(activeDomain)
			val relUrl = "/ads.php?md5=$md5"

			Manga(
				id = generateUid(relUrl),
				title = title,
				altTitles = emptySet(),
				url = relUrl,
				publicUrl = relUrl.toAbsoluteUrl(domain),
				rating = RATING_UNKNOWN,
				contentRating = null,
				coverUrl = cover,
				largeCoverUrl = cover?.replace("_small.", "."),
				tags = emptySet(),
				state = MangaState.FINISHED,
				authors = setOfNotNull(author),
				source = source,
			)
		}
	}

	override suspend fun getDetails(manga: Manga): Manga {
		val md5 = extractMd5(manga.url)
			?: throw ParseException("Missing MD5 hash in URL", manga.publicUrl)
		val (activeDomain, adsDoc) = fetchAdsDocument(md5)
		val adsUrl = "https://$activeDomain/ads.php?md5=$md5"

		val bibtex = adsDoc.selectFirst("textarea#bibtext")?.text().orEmpty()
		val adsTitle = extractBibtexField(bibtex, "title")
		val adsAuthor = extractBibtexField(bibtex, "author")
		val adsPublisher = extractBibtexField(bibtex, "publisher")
		val adsYear = extractBibtexField(bibtex, "year")
		val adsIsbn = extractBibtexField(bibtex, "isbn")

		val cover = adsDoc.selectFirst("a[href*=/covers/] img, a[href*=/fictioncovers/] img")
			?.attr("src")?.trim()?.nullIfEmpty()?.toAbsoluteUrl(activeDomain)
			?: manga.largeCoverUrl
			?: manga.coverUrl

		adsDoc.selectFirst("a[href^=get.php], a[href*=/get.php?]")?.attr("href")?.trim()?.nullIfEmpty()
			?: throw ParseException("Download link not found on Library Genesis page", adsUrl)

		val description = buildList {
			adsAuthor?.let { add("Author: $it") }
			adsPublisher?.let { add("Publisher: $it") }
			adsYear?.let { add("Year: $it") }
			adsIsbn?.let { add("ISBN: $it") }
		}.joinToString("\n").nullIfEmpty() ?: manga.description

		val resolvedTitle = adsTitle?.nullIfEmpty() ?: manga.title
		val chapterUrl = "/ads.php?md5=$md5&entry=*"
		val chapters = listOf(
			MangaChapter(
				id = generateUid(chapterUrl),
				title = resolvedTitle,
				number = 1f,
				volume = 0,
				url = chapterUrl,
				scanlator = null,
				uploadDate = 0L,
				branch = null,
				source = source,
			),
		)

		val authors = linkedSetOf<String>().apply {
			adsAuthor?.nullIfEmpty()?.let(::add)
			if (isEmpty()) {
				addAll(manga.authors)
			}
		}

		return manga.copy(
			title = resolvedTitle,
			coverUrl = cover,
			largeCoverUrl = cover,
			authors = authors,
			description = description,
			state = MangaState.FINISHED,
			chapters = chapters,
		)
	}

	override suspend fun getRelatedManga(seed: Manga): List<Manga> = emptyList()

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> =
		textPages(chapter, source)

	override suspend fun getPageUrl(page: MangaPage): String {
		val md5 = extractMd5(page.url)
			?: throw ParseException("Missing MD5 hash in chapter URL", page.url)
		val entryPath = EpubReader.extractQueryParam(page.url, "entry")?.urlDecode() ?: "*"

		val epub = fetchEpub(md5)

		val html = if (entryPath == "*") {
			epub.renderFullBookHtml(context)
		} else {
			epub.renderChapterHtml(entryPath, context)
				?: throw ParseException("EPUB chapter not found: $entryPath", page.url)
		}
		return context.htmlPageUrl(html)
	}

	override suspend fun resolveLink(resolver: LinkResolver, link: HttpUrl): Manga? {
		if (candidateDomains().none { it.equals(link.host, ignoreCase = true) }) return null
		val md5 = link.queryParameter("md5")?.lowercase(Locale.ROOT)
			?.takeIf { it.length == 32 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } }
			?: return null
		val relUrl = "/ads.php?md5=$md5"
		val (activeDomain, adsDoc) = fetchAdsDocument(md5)
		val bibtex = adsDoc.selectFirst("textarea#bibtext")?.text().orEmpty()
		val title = extractBibtexField(bibtex, "title") ?: return null
		val author = extractBibtexField(bibtex, "author")
		val cover = adsDoc.selectFirst("a[href*=/covers/] img, a[href*=/fictioncovers/] img")
			?.attr("src")?.trim()?.nullIfEmpty()?.toAbsoluteUrl(activeDomain)
		return Manga(
			id = generateUid(relUrl),
			title = title,
			altTitles = emptySet(),
			url = relUrl,
			publicUrl = relUrl.toAbsoluteUrl(domain),
			rating = RATING_UNKNOWN,
			contentRating = null,
			coverUrl = cover,
			largeCoverUrl = cover,
			tags = emptySet(),
			state = MangaState.FINISHED,
			authors = setOfNotNull(author),
			source = source,
		)
	}

	private suspend fun fetchAdsDocument(md5: String): Pair<String, Document> {
		var lastError: Exception? = null
		val mirrors = candidateDomains()
		for ((index, mirror) in mirrors.withIndex()) {
			if (index > 0) {
				delay(500L * index)
			}
			val adsUrl = "https://$mirror/ads.php?md5=$md5"
			try {
				val doc = webClient.httpGet(adsUrl).parseHtml()
				if (doc.selectFirst("a[href^=get.php], a[href*=/get.php?]") != null) {
					preferredMirror = mirror
					return mirror to doc
				}
			} catch (e: IOException) {
				if (e is HttpStatusException && e.statusCode in 400..499 && e.statusCode != 403 && e.statusCode != 429) {
					throw e
				}
				lastError = e
			}
		}
		throw lastError ?: ParseException("Download link not found on Library Genesis page", "https://$domain/ads.php?md5=$md5")
	}

	private suspend fun fetchEpub(md5: String): ParsedEpub {
		var lastError: Exception? = null
		val mirrors = candidateDomains()
		for ((index, mirror) in mirrors.withIndex()) {
			if (index > 0) {
				delay(400L * index)
			}
			val adsUrl = "https://$mirror/ads.php?md5=$md5"
			val result = runCatchingCancellable {
				val currentDoc = webClient.httpGet(adsUrl).parseHtml()
				val dlHref = currentDoc.selectFirst("a[href^=get.php], a[href*=/get.php?]")
					?.attr("href")?.trim()?.nullIfEmpty()
					?: return@runCatchingCancellable null
				val dlUrl = if (dlHref.startsWith("http")) {
					dlHref
				} else {
					"https://$mirror/${dlHref.trimStart('/')}"
				}
				val headers = Headers.headersOf("Referer", adsUrl)
				webClient.httpGet(dlUrl, headers).use { response ->
					EpubReader.parseStream(response.body.byteStream(), adsUrl)
				}
			}
			result.getOrNull()?.let {
				preferredMirror = mirror
				return it
			}
			result.exceptionOrNull()?.let { err ->
				if (err is HttpStatusException && err.statusCode in 400..499 && err.statusCode != 403 && err.statusCode != 429) {
					throw err
				}
				if (err is Exception) {
					lastError = err
				}
			}
		}
		throw lastError ?: ParseException("Failed to download EPUB from Library Genesis", "https://$domain/ads.php?md5=$md5")
	}

	private fun candidateDomains(): List<String> = buildList {
		preferredMirror?.let(::add)
		val configured = domain
		if (none { it.equals(configured, ignoreCase = true) }) {
			add(configured)
		}
		for (preset in configKeyDomain.presetValues) {
			if (none { it.equals(preset, ignoreCase = true) }) {
				add(preset)
			}
		}
	}

	private fun isMirrorErrorPage(doc: Document): Boolean {
		if (doc.selectFirst("table#tablelibgen") != null) return false
		val text = doc.text()
		return text.contains("connection to", ignoreCase = true) ||
			text.contains("sphinx", ignoreCase = true) ||
			text.contains("too many connections", ignoreCase = true) ||
			text.contains("sql", ignoreCase = true) ||
			text.contains("service unavailable", ignoreCase = true) ||
			text.contains("bad gateway", ignoreCase = true) ||
			text.length < 200
	}

	private fun extractMd5(url: String): String? =
		MD5_REGEX.find(url)?.groupValues?.getOrNull(1)?.lowercase(Locale.ROOT)

	private fun extractBibtexField(bibtex: String, field: String): String? {
		val match = Regex("""\b$field\s*=\s*\{""", RegexOption.IGNORE_CASE).find(bibtex) ?: return null
		var depth = 1
		var i = match.range.last + 1
		val start = i
		while (i < bibtex.length && depth > 0) {
			when (bibtex[i]) {
				'{' -> depth++
				'}' -> depth--
			}
			i++
		}
		if (depth != 0) return null
		return bibtex.substring(start, i - 1)
			.replace("{", "")
			.replace("}", "")
			.trim()
			.nullIfEmpty()
	}

	private companion object {
		val MD5_REGEX = Regex("""md5=([a-fA-F0-9]{32})""")
		val SPHINX_SPECIAL_CHARS = Regex("""[:|!@/^$()\"'~*\\-]+""")
		val MULTI_SPACE = Regex("""\s+""")
	}
}
