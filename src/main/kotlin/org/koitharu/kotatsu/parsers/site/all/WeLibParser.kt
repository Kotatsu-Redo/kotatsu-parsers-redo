package org.koitharu.kotatsu.parsers.site.all

import kotlinx.coroutines.delay
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.HttpStatusException
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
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
import org.koitharu.kotatsu.parsers.util.oneOrThrowIfMany
import org.koitharu.kotatsu.parsers.util.parseHtml
import org.koitharu.kotatsu.parsers.util.parseRaw
import org.koitharu.kotatsu.parsers.util.runCatchingCancellable
import org.koitharu.kotatsu.parsers.util.textOrNull
import org.koitharu.kotatsu.parsers.util.textPages
import org.koitharu.kotatsu.parsers.util.toAbsoluteUrl
import org.koitharu.kotatsu.parsers.util.urlDecode
import java.io.IOException
import java.util.Locale

@MangaSourceParser("WELIB", "WeLib", "", ContentType.BOOK)
internal class WeLibParser(context: MangaLoaderContext) :
	PagedMangaParser(context, MangaParserSource.WELIB, pageSize = 25, searchPageSize = 100) {

	override val configKeyDomain = ConfigKey.Domain(
		"welib.gl",
		"welib.org",
	)

	override val availableSortOrders: Set<SortOrder> = linkedSetOf(
		SortOrder.POPULARITY,
		SortOrder.POPULARITY_TODAY,
		SortOrder.POPULARITY_WEEK,
		SortOrder.POPULARITY_MONTH,
		SortOrder.RELEVANCE,
		SortOrder.NEWEST,
		SortOrder.UPDATED,
		SortOrder.NEWEST_ASC,
	)

	override val defaultSortOrder: SortOrder
		get() = SortOrder.POPULARITY

	override val filterCapabilities = MangaListFilterCapabilities(
		isSearchSupported = true,
		isSearchWithFiltersSupported = true,
	)

	override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
		super.onCreateConfig(keys)
		keys.add(userAgentKey)
	}

	override suspend fun getFilterOptions(): MangaListFilterOptions = MangaListFilterOptions(
		availableTags = setOf(
			MangaTag(title = "Fiction", key = "book_fiction", source = source),
			MangaTag(title = "Non-Fiction", key = "book_nonfiction", source = source),
			MangaTag(title = "Other Books", key = "book_unknown", source = source),
		),
	)

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		val query = filter.query?.trim()?.nullIfEmpty()
		val tag = filter.tags.oneOrThrowIfMany()

		// /popular is served without hCaptcha and supports full offset pagination
		if (query == null && tag == null && order in POPULAR_SORT_ORDERS) {
			val interval = when (order) {
				SortOrder.POPULARITY_WEEK -> "week"
				SortOrder.POPULARITY_MONTH -> "month"
				else -> "24h"
			}
			val offset = (page - 1) * pageSize
			val url = "https://$domain/popular".toHttpUrl().newBuilder()
				.addQueryParameter("interval", interval)
				.addQueryParameter("offset", offset.toString())
				.addQueryParameter("limit", pageSize.toString())
				.build()
				.toString()
			val html = fetchHtmlWithChallengeCheck(url)
			return parseBookCards(html, url, requireEpub = true)
		}

		val searchUrl = "https://$domain/search".toHttpUrl().newBuilder().apply {
			addQueryParameter("q", query ?: DEFAULT_BROWSE_QUERY)
			addQueryParameter("ext", "epub")
			// Restrict to LibGen-mirrored EPUBs so books stream directly without slow-download waitlists
			addQueryParameter("src", "lgli")
			val sortParam = when (order) {
				SortOrder.POPULARITY,
				SortOrder.POPULARITY_TODAY,
				SortOrder.POPULARITY_WEEK,
				SortOrder.POPULARITY_MONTH,
				-> "most_popular"
				SortOrder.NEWEST -> "newest"
				SortOrder.UPDATED -> "newest_added"
				SortOrder.NEWEST_ASC -> "oldest"
				else -> ""
			}
			if (sortParam.isNotEmpty()) {
				addQueryParameter("sort", sortParam)
			}
			if (tag != null) {
				addQueryParameter("content", tag.key)
			}
			if (page > 1) {
				addQueryParameter("page", page.toString())
			}
		}.build().toString()

		val html = fetchHtmlWithChallengeCheck(searchUrl)
		return parseBookCards(html, searchUrl, requireEpub = false)
	}

	internal fun parseBookCards(rawHtml: String, baseUrl: String, requireEpub: Boolean = false): List<Manga> {
		val doc = Jsoup.parse(rawHtml, baseUrl)
		val cards = doc.select("div.book-card")
		val seen = HashSet<String>()
		val results = ArrayList<Manga>(cards.size)

		for (card in cards) {
			val link = card.selectFirst("a[href*=/md5/]") ?: continue
			val md5 = extractMd5(link.attr("href")) ?: continue
			if (!seen.add(md5)) continue

			if (requireEpub && !cardHasEpubFormat(card)) {
				continue
			}

			val img = card.selectFirst("img[src], img[data-src]")
			val title = extractCardTitle(card, img) ?: continue
			val author = extractCardAuthor(card, img, title)
			val cover = extractImageUrl(img)
			val rating = extractCardRating(card)
			val description = extractCardDescription(card)
			val relUrl = "/md5/$md5"

			results.add(
				Manga(
					id = generateUid(relUrl),
					title = title,
					altTitles = emptySet(),
					url = relUrl,
					publicUrl = relUrl.toAbsoluteUrl(domain),
					rating = rating,
					contentRating = null,
					coverUrl = cover,
					largeCoverUrl = cover,
					tags = emptySet(),
					state = MangaState.FINISHED,
					authors = setOfNotNull(author),
					description = description,
					source = source,
				),
			)
		}
		return results
	}

	override suspend fun getDetails(manga: Manga): Manga {
		val md5 = extractMd5(manga.url)
			?: throw ParseException("Missing MD5 hash in WeLib URL", manga.publicUrl)
		val detailUrl = "https://$domain/md5/$md5"
		// If we already have metadata from /popular or /search, don't block opening the book on
		// WeLib's /verify_captcha gate (reading streams directly from LibGen mirrors by MD5).
		val doc = if (manga.title.isNotBlank()) {
			fetchHtmlOrNull(detailUrl)?.let { Jsoup.parse(it, detailUrl) }
		} else {
			Jsoup.parse(fetchHtmlWithChallengeCheck(detailUrl), detailUrl)
		}

		val pageTitle = doc?.let(::extractDetailTitle)
		val resolvedTitle = pageTitle ?: manga.title
		val pageAuthor = doc?.let { extractDetailAuthor(it, resolvedTitle) }
		val pageCover = doc?.let(::extractDetailCover) ?: manga.coverUrl
		val pageDescription = doc?.let(::extractDetailDescription)

		val chapterUrl = "/md5/$md5?entry=*"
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
			pageAuthor?.let(::add)
			if (isEmpty()) addAll(manga.authors)
		}

		return manga.copy(
			title = resolvedTitle,
			coverUrl = pageCover,
			largeCoverUrl = pageCover,
			authors = authors,
			description = pageDescription ?: manga.description,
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

		val epub = fetchEpub(md5, "https://$domain/md5/$md5")

		val html = if (entryPath == "*") {
			epub.renderFullBookHtml(context)
		} else {
			epub.renderChapterHtml(entryPath, context)
				?: throw ParseException("EPUB chapter not found: $entryPath", page.url)
		}
		return context.htmlPageUrl(html)
	}

	override suspend fun resolveLink(resolver: LinkResolver, link: HttpUrl): Manga? {
		if (!isSupportedHost(link.host)) return null
		val md5 = extractMd5(link.encodedPath) ?: return null
		val detailUrl = "https://$domain/md5/$md5"
		val relUrl = "/md5/$md5"

		val detailHtml = fetchHtmlOrNull(detailUrl)
		if (detailHtml != null) {
			val doc = Jsoup.parse(detailHtml, detailUrl)
			val title = extractDetailTitle(doc)
			if (title != null) {
				val author = extractDetailAuthor(doc, title)
				val cover = extractDetailCover(doc)
				val description = extractDetailDescription(doc)
				return Manga(
					id = generateUid(relUrl),
					title = title,
					altTitles = emptySet(),
					url = relUrl,
					publicUrl = detailUrl,
					rating = RATING_UNKNOWN,
					contentRating = null,
					coverUrl = cover,
					largeCoverUrl = cover,
					tags = emptySet(),
					state = MangaState.FINISHED,
					authors = setOfNotNull(author),
					description = description,
					source = source,
				)
			}
		}

		// Fallback to LibGen BibTeX metadata if WeLib /md5/ is gated by /verify_captcha
		fetchLibgenMetadata(md5, relUrl, detailUrl)?.let { return it }

		// Last resort: prompt WebView verification on WeLib
		val verifiedHtml = fetchHtmlWithChallengeCheck(detailUrl)
		val doc = Jsoup.parse(verifiedHtml, detailUrl)
		val title = extractDetailTitle(doc) ?: return null
		val author = extractDetailAuthor(doc, title)
		val cover = extractDetailCover(doc)
		return Manga(
			id = generateUid(relUrl),
			title = title,
			altTitles = emptySet(),
			url = relUrl,
			publicUrl = detailUrl,
			rating = RATING_UNKNOWN,
			contentRating = null,
			coverUrl = cover,
			largeCoverUrl = cover,
			tags = emptySet(),
			state = MangaState.FINISHED,
			authors = setOfNotNull(author),
			description = extractDetailDescription(doc),
			source = source,
		)
	}

	private suspend fun fetchHtmlOrNull(url: String): String? {
		val response = try {
			webClient.httpGet(url, Headers.headersOf("Cache-Control", "no-cache"))
		} catch (e: HttpStatusException) {
			if (e.statusCode == 403 || e.statusCode == 503 || e.statusCode == 429) {
				return null
			}
			throw e
		}
		val finalPath = response.request.url.encodedPath
		val html = response.parseRaw()
		return if (isChallengePage(html, finalPath)) null else html
	}

	private suspend fun fetchHtmlWithChallengeCheck(url: String): String {
		val response = try {
			webClient.httpGet(url, Headers.headersOf("Cache-Control", "no-cache"))
		} catch (e: HttpStatusException) {
			if (e.statusCode == 403 || e.statusCode == 503 || e.statusCode == 429) {
				context.requestCloudflareVerification(this, url)
			}
			throw e
		}
		val finalPath = response.request.url.encodedPath
		val html = response.parseRaw()
		if (isChallengePage(html, finalPath)) {
			context.requestCloudflareVerification(this, url)
		}
		return html
	}

	private suspend fun fetchEpub(md5: String, detailUrl: String): ParsedEpub {
		// 1. Fast path: stream directly from healthy LibGen mirrors by MD5 (no waitlist or CAPTCHA)
		for ((index, mirror) in LIBGEN_MIRRORS.withIndex()) {
			if (index > 0) {
				delay(400L * index)
			}
			val adsUrl = "https://$mirror/ads.php?md5=$md5"
			runCatchingCancellable { fetchFromLibgenAds(adsUrl) }.getOrNull()?.let { return it }
		}

		// 2. Fallback: hand off to the app browser for WeLib's own download page
		context.requestBrowserAction(this, detailUrl)
	}

	private suspend fun fetchFromLibgenAds(adsUrl: String): ParsedEpub? {
		val baseHost = adsUrl.toHttpUrl().host
		val adsDoc = webClient.httpGet(adsUrl).parseHtml()
		val dlHref = adsDoc.selectFirst("a[href^=get.php], a[href*=/get.php?]")
			?.attr("href")?.trim()?.nullIfEmpty()
			?: return null
		val dlUrl = if (dlHref.startsWith("http")) {
			dlHref
		} else {
			"https://$baseHost/${dlHref.trimStart('/')}"
		}
		return webClient.httpGet(dlUrl, Headers.headersOf("Referer", adsUrl)).use { response ->
			EpubReader.parseStream(response.body.byteStream(), adsUrl)
		}
	}

	private suspend fun fetchLibgenMetadata(md5: String, relUrl: String, detailUrl: String): Manga? {
		for (mirror in LIBGEN_MIRRORS) {
			val adsUrl = "https://$mirror/ads.php?md5=$md5"
			val doc = try {
				webClient.httpGet(adsUrl).parseHtml()
			} catch (_: IOException) {
				continue
			}
			val bibtex = doc.selectFirst("textarea#bibtext")?.text().orEmpty()
			val title = extractBibtexField(bibtex, "title") ?: continue
			val author = extractBibtexField(bibtex, "author")
			val cover = doc.selectFirst("a[href*=/covers/] img, a[href*=/fictioncovers/] img")
				?.attr("src")?.trim()?.nullIfEmpty()?.toAbsoluteUrl(mirror)
			return Manga(
				id = generateUid(relUrl),
				title = title,
				altTitles = emptySet(),
				url = relUrl,
				publicUrl = detailUrl,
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
		return null
	}

	private fun cardHasEpubFormat(card: Element): Boolean {
		val formatSpan = card.selectFirst("span.uppercase") ?: return true
		return formatSpan.text().contains("epub", ignoreCase = true)
	}

	private fun extractCardTitle(card: Element, img: Element?): String? {
		card.selectFirst("a[href*=/md5/] h2, h2")?.textOrNull()?.let(::cleanBookTitle)?.let { return it }
		img?.attr("data-title")?.let(::cleanBookTitle)?.let { return it }
		card.select("a[href*=/md5/]").firstOrNull { it.text().isNotBlank() }
			?.textOrNull()?.let(::cleanBookTitle)?.let { return it }
		return img?.attr("alt")?.let(::cleanBookTitle)
	}

	private fun extractCardAuthor(card: Element, img: Element?, title: String): String? {
		val linked = card.selectFirst("p a[href*=/search?q=]")?.textOrNull()?.let(::cleanAuthor)
		if (linked != null && !linked.equals(title, ignoreCase = true)) {
			return linked
		}
		return img?.attr("data-author")?.let(::cleanAuthor)
			?.takeUnless { it.equals(title, ignoreCase = true) }
	}

	private fun extractCardRating(card: Element): Float {
		val titleAttr = card.selectFirst("span[title*=/ 5]")?.attr("title") ?: return RATING_UNKNOWN
		val raw = RATING_REGEX.find(titleAttr)?.groupValues?.getOrNull(1)?.toFloatOrNull() ?: return RATING_UNKNOWN
		return if (raw > 0f) (raw / 5f).coerceIn(0f, 1f) else RATING_UNKNOWN
	}

	private fun extractCardDescription(card: Element): String? {
		val el = card.selectFirst("p.line-clamp-2") ?: return null
		val clone = el.clone()
		clone.select("button").remove()
		return clone.text().trim().nullIfEmpty()
	}

	private fun extractDetailTitle(doc: Document): String? {
		val h1 = doc.selectFirst("main h1, h1")
		if (h1 != null) {
			val clone = h1.clone()
			clone.select("span.select-none, a").remove()
			cleanBookTitle(clone.text())?.let { return it }
		}
		doc.selectFirst("meta[property=og:title]")?.attr("content")?.let(::cleanBookTitle)?.let { return it }
		return cleanBookTitle(doc.title())
	}

	private fun extractDetailAuthor(doc: Document, title: String): String? {
		val candidate = doc.selectFirst("div.flex.flex-col a[href*=/search?q=], main a[href*=/search?q=]")
			?.textOrNull()?.let(::cleanAuthor)
		return candidate?.takeUnless { it.equals(title, ignoreCase = true) }
	}

	private fun extractDetailCover(doc: Document): String? =
		extractImageUrl(doc.selectFirst("main img[src*=covers/proxy], div.md\\:flex-shrink-0 img[src], main img[src]"))

	private fun extractDetailDescription(doc: Document): String? {
		val box = doc.selectFirst("div.js-md5-top-box-description") ?: return null
		return box.selectFirst("div.owa")?.textOrNull() ?: box.textOrNull()
	}

	private fun extractImageUrl(img: Element?): String? {
		if (img == null) return null
		val raw = sequenceOf(img.attr("data-src"), img.attr("src"))
			.map { it.trim() }
			.firstOrNull { it.isNotEmpty() && !it.startsWith("data:") }
			?: return null
		val absolute = raw.toAbsoluteUrl(domain)
		return if (absolute.contains("img.y-cdn-y.com", ignoreCase = true)) {
			absolute
		} else {
			EpubReader.normalizeZLibCoverUrl(absolute)
		}
	}

	private fun cleanBookTitle(raw: String?): String? {
		var text = raw?.trim().orEmpty()
		if (text.isEmpty()) return null
		text = text.removeSuffix("🔍").trim()
		text = SITE_TITLE_SUFFIX.replace(text, "").trim()
		text = FORMAT_PAREN_SUFFIX.replace(text, "").trim()
		if (text.isEmpty() || text.equals("WeLib", ignoreCase = true)) {
			return null
		}
		return text
	}

	private fun cleanAuthor(raw: String?): String? {
		val text = raw?.trim()?.removeSuffix("🔍")?.trim().orEmpty()
		if (text.isEmpty() || text == "🔍" || text.equals("WeLib", ignoreCase = true)) {
			return null
		}
		return text
	}

	private fun isChallengePage(html: String, finalPath: String): Boolean {
		if (finalPath.contains("verify_captcha", ignoreCase = true)) {
			return true
		}
		val head = html.take(4096)
		return head.contains("Verify you are human", ignoreCase = true) ||
			head.contains("hcaptcha", ignoreCase = true) ||
			head.contains("DDoS-Guard", ignoreCase = true) ||
			head.contains("Just a moment", ignoreCase = true) ||
			head.contains("Attention Required! | Cloudflare", ignoreCase = true)
	}

	private fun isSupportedHost(host: String): Boolean =
		host.equals(domain, ignoreCase = true) ||
			configKeyDomain.presetValues.any { it.equals(host, ignoreCase = true) }

	private fun extractMd5(url: String): String? =
		MD5_PATH_REGEX.find(url)?.groupValues?.getOrNull(1)?.lowercase(Locale.ROOT)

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
		const val DEFAULT_BROWSE_QUERY = "a"
		val POPULAR_SORT_ORDERS = setOf(
			SortOrder.POPULARITY,
			SortOrder.POPULARITY_TODAY,
			SortOrder.POPULARITY_WEEK,
			SortOrder.POPULARITY_MONTH,
		)
		val LIBGEN_MIRRORS = listOf("libgen.bz", "libgen.la", "libgen.li", "libgen.gl")
		val MD5_PATH_REGEX = Regex("""/md5/([a-fA-F0-9]{32})""")
		val RATING_REGEX = Regex("""(\d+(?:\.\d+)?)\s*/\s*5""")
		val SITE_TITLE_SUFFIX = Regex("""\s*[-–—|]\s*WeLib\s*$""", RegexOption.IGNORE_CASE)
		val FORMAT_PAREN_SUFFIX = Regex("""\s*\(\s*(?:EPUB|PDF|MOBI|AZW3|FB2)\b[^)]*\)\s*$""", RegexOption.IGNORE_CASE)
	}
}
