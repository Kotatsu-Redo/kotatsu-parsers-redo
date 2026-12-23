package org.koitharu.kotatsu.parsers.site.all

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Response
import org.jsoup.HttpStatusException
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.koitharu.kotatsu.parsers.Broken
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
import java.net.InetAddress
import java.util.EnumSet
import java.util.Locale

@Broken("Anna's Archive shut down on 2026-12-16")
@MangaSourceParser("ANNAS_ARCHIVE", "Anna's Archive", "", ContentType.BOOK)
internal class AnnasArchiveParser(context: MangaLoaderContext) :
	PagedMangaParser(context, MangaParserSource.ANNAS_ARCHIVE, pageSize = 25) {

	private val knownHosts = setOf("annas-archive.gl", "annas-archive.gd", "annas-archive.pk", "annas-archive.org")

	override val configKeyDomain = ConfigKey.Domain(
		"annas-archive.gl",
		"annas-archive.gd",
		"annas-archive.pk",
		"annas-archive.org",
	)

	override val availableSortOrders: Set<SortOrder> = linkedSetOf(
		SortOrder.RELEVANCE,
		SortOrder.NEWEST,
		SortOrder.UPDATED,
		SortOrder.NEWEST_ASC,
	)

	override val filterCapabilities = MangaListFilterCapabilities(
		isSearchSupported = true,
		isSearchWithFiltersSupported = true,
	)

	override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
		super.onCreateConfig(keys)
		keys.add(userAgentKey)
	}

	override fun intercept(chain: Interceptor.Chain): Response {
		val request = chain.request()
		val host = request.url.host
		if (!host.endsWith("cdn-zlib.sk", ignoreCase = true) && !host.startsWith("covers.z-lib.", ignoreCase = true)) {
			return chain.proceed(request)
		}
		var response = chain.proceed(request)
		if (response.code != 502 && response.code != 503) {
			return response
		}
		// s3proxy-alp2-covers.cdn-zlib.sk returns transient 502 on cold S3 resize cache misses;
		// retrying the same URL or falling back to an alternate thumbnail size resolves them to 200.
		val path = request.url.encodedPath
		val fallbacks = buildList {
			add(request.url)
			when {
				path.startsWith("/covers400/") -> {
					add(request.url.newBuilder().encodedPath(path.replaceFirst("/covers400/", "/covers299/")).build())
					add(request.url.newBuilder().encodedPath(path.replaceFirst("/covers400/", "/covers200/")).build())
				}
				path.startsWith("/covers299/") -> {
					add(request.url.newBuilder().encodedPath(path.replaceFirst("/covers299/", "/covers400/")).build())
					add(request.url.newBuilder().encodedPath(path.replaceFirst("/covers299/", "/covers200/")).build())
				}
			}
		}
		for (candidateUrl in fallbacks) {
			response.close()
			try {
				Thread.sleep(200L)
			} catch (_: InterruptedException) {
				Thread.currentThread().interrupt()
				break
			}
			response = chain.proceed(request.newBuilder().url(candidateUrl).build())
			if (response.code != 502 && response.code != 503) {
				return response
			}
		}
		return response
	}

	override suspend fun getFilterOptions(): MangaListFilterOptions = MangaListFilterOptions(
		availableTags = setOf(
			MangaTag(title = "Fiction", key = "book_fiction", source = source),
			MangaTag(title = "Non-Fiction", key = "book_nonfiction", source = source),
			MangaTag(title = "Other Books", key = "book_unknown", source = source),
		),
	)

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		val query = filter.query?.trim()?.nullIfEmpty() ?: DEFAULT_BROWSE_QUERY
		val url = "https://$domain/search".toHttpUrl().newBuilder().apply {
			addQueryParameter("q", query)
			addQueryParameter("ext", "epub")
			// Restrict to LibGen-mirrored EPUBs so books can be streamed directly without slow-download waitlists
			addQueryParameter("src", "lgli")
			val isSearching = !filter.query.isNullOrBlank()
			val sortParam = when (order) {
				SortOrder.NEWEST -> "newest"
				SortOrder.UPDATED -> if (isSearching) "" else "newest_added"
				SortOrder.NEWEST_ASC -> "oldest"
				else -> ""
			}
			if (sortParam.isNotEmpty()) {
				addQueryParameter("sort", sortParam)
			}
			filter.tags.oneOrThrowIfMany()?.let { tag ->
				addQueryParameter("content", tag.key)
			}
			if (page > 1) {
				addQueryParameter("page", page.toString())
			}
		}.build().toString()

		val html = fetchHtmlWithChallengeCheck(url)
		return parseSearchResults(html, url)
	}

	internal fun parseSearchResults(rawHtml: String, baseUrl: String): List<Manga> {
		// Anna's Archive wraps lower result cards inside HTML comments for lazy rendering
		val uncommented = HTML_COMMENT_WRAPPER.replace(rawHtml, "$1")
		val doc = Jsoup.parse(uncommented, baseUrl)
		val links = doc.select("a[href*=/md5/]")
		val seen = HashSet<String>()
		val results = ArrayList<Manga>()

		for (link in links) {
			val href = link.attr("href").trim()
			val md5 = MD5_PATH_REGEX.find(href)?.groupValues?.getOrNull(1)?.lowercase(Locale.ROOT) ?: continue
			if (!seen.add(md5)) continue

			val card = findCardContainer(link)
			val title = extractCardTitle(card, link) ?: continue
			val author = extractCardAuthor(card, title)
			val coverEl = card.selectFirst("img[data-src], img[src]")
			val cover = (coverEl?.attr("data-src")?.trim()?.nullIfEmpty()
				?: coverEl?.attr("src")?.trim()?.nullIfEmpty())
				?.takeUnless { it.startsWith("data:") }
				?.toAbsoluteUrl(domain)
				?.let(EpubReader::normalizeZLibCoverUrl)
			val relUrl = "/md5/$md5"

			results.add(
				Manga(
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
				),
			)
		}
		return results
	}

	override suspend fun getDetails(manga: Manga): Manga {
		val md5 = extractMd5(manga.url)
			?: throw ParseException("Missing MD5 hash in Anna's Archive URL", manga.publicUrl)
		val detailUrl = "https://$domain/md5/$md5"
		// If we already have metadata from search/history, don't block opening the book on
		// Anna's Archive's /md5/ DDoS-Guard check (reading streams directly from LibGen by MD5).
		val doc = if (manga.title.isNotBlank()) {
			fetchHtmlOrNull(detailUrl)?.let { Jsoup.parse(it, detailUrl) }
		} else {
			Jsoup.parse(fetchHtmlWithChallengeCheck(detailUrl), detailUrl)
		}

		val pageTitle = doc?.let(::extractDetailTitle)
		val resolvedTitle = pageTitle ?: manga.title
		val pageAuthor = doc?.let { extractDetailAuthor(it, resolvedTitle) }
		val pageCover = doc?.let(::extractDetailCover) ?: manga.coverUrl?.let(EpubReader::normalizeZLibCoverUrl)
		val pageDescription = doc?.selectFirst("div.js-md5-top-box-description, div[class*=description]")?.textOrNull()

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
		if (!link.host.equals(domain, ignoreCase = true) && link.host.lowercase() !in knownHosts) return null
		val md5 = extractMd5(link.encodedPath) ?: return null
		val detailUrl = "https://$domain/md5/$md5"
		val html = fetchHtmlWithChallengeCheck(detailUrl)
		val doc = Jsoup.parse(html, detailUrl)
		val title = extractDetailTitle(doc) ?: return null
		val author = extractDetailAuthor(doc, title)
		val cover = extractDetailCover(doc)
		val relUrl = "/md5/$md5"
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

	private suspend fun fetchHtmlOrNull(url: String): String? {
		val html = try {
			webClient.httpGet(url, Headers.headersOf("Cache-Control", "no-cache")).parseRaw()
		} catch (e: HttpStatusException) {
			if (e.statusCode == 403 || e.statusCode == 503 || e.statusCode == 429) {
				return null
			}
			throw e
		}
		return if (isChallengePage(html)) null else html
	}

	private suspend fun fetchHtmlWithChallengeCheck(url: String): String {
		// Opening /md5/... in WebView causes Anna's Archive's DDoS-Guard to set path-scoped
		// cookies under /md5/ and loop; always verify on the root /search endpoint instead.
		val verifyUrl = if (url.contains("/md5/")) {
			"https://$domain/search?q=$DEFAULT_BROWSE_QUERY&ext=epub&src=lgli"
		} else {
			url
		}
		val html = try {
			webClient.httpGet(url, Headers.headersOf("Cache-Control", "no-cache")).parseRaw()
		} catch (e: HttpStatusException) {
			if (e.statusCode == 403 || e.statusCode == 503 || e.statusCode == 429) {
				context.requestCloudflareVerification(this, verifyUrl)
			}
			throw e
		}
		if (isChallengePage(html)) {
			context.requestCloudflareVerification(this, verifyUrl)
		}
		return html
	}

	private suspend fun fetchEpub(md5: String, detailUrl: String): ParsedEpub {
		// 1. Fast path: stream directly from LibGen (search results are filtered to src=lgli)
		// without paying an extra round-trip to re-fetch Anna's Archive's /md5/ page.
		val primaryLibgen = "https://libgen.li/ads.php?md5=$md5"
		runCatchingCancellable { fetchFromLibgenAds(primaryLibgen) }.getOrNull()?.let { return it }

		// 2. Fallback: inspect Anna's Archive /md5/ page for alternate LibGen mirrors or IPFS gateways
		val detailDoc = runCatchingCancellable {
			val html = fetchHtmlWithChallengeCheck(detailUrl)
			Jsoup.parse(html, detailUrl)
		}.getOrNull()

		val libgenCandidates = linkedSetOf<String>()
		val directCandidates = linkedSetOf<String>()
		if (detailDoc != null) {
			for (a in detailDoc.select("a.js-download-link[href], a[href]")) {
				val href = a.attr("abs:href").trim()
				when {
					href.contains("ads.php?md5=", ignoreCase = true) && href != primaryLibgen && isPublicHttpsUrl(href) ->
						libgenCandidates.add(href)
					href.contains("/ipfs/", ignoreCase = true) && isPublicHttpsUrl(href) -> directCandidates.add(href)
				}
			}
		}

		for (adsUrl in libgenCandidates) {
			runCatchingCancellable { fetchFromLibgenAds(adsUrl) }.getOrNull()?.let { return it }
		}

		for (ipfsUrl in directCandidates) {
			runCatchingCancellable {
				webClient.httpGet(ipfsUrl).use { response ->
					EpubReader.parseStream(response.body.byteStream(), ipfsUrl)
				}
			}.getOrNull()?.let { return it }
		}

		// 3. No direct mirror available — hand off to the app browser for the user
		context.requestBrowserAction(this, detailUrl)
	}

	private suspend fun fetchFromLibgenAds(adsUrl: String): ParsedEpub? {
		val baseHost = adsUrl.toHttpUrl().host
		repeat(3) { attempt ->
			if (attempt > 0) {
				delay(600L * attempt)
			}
			val adsDoc = webClient.httpGet(adsUrl).parseHtml()
			val dlHref = adsDoc.selectFirst("a[href^=get.php], a[href*=/get.php?]")
				?.attr("href")?.trim()?.nullIfEmpty()
				?: return null
			val dlUrl = if (dlHref.startsWith("http")) {
				dlHref
			} else {
				"https://$baseHost/${dlHref.trimStart('/')}"
			}
			try {
				return webClient.httpGet(dlUrl, Headers.headersOf("Referer", adsUrl)).use { response ->
					EpubReader.parseStream(response.body.byteStream(), adsUrl)
				}
			} catch (e: HttpStatusException) {
				if (e.statusCode != 503 && e.statusCode != 502 && e.statusCode != 429) {
					throw e
				}
			}
		}
		return null
	}

	private fun extractDetailTitle(doc: Document): String? {
		// Exact template selector from Anna's Archive aarecord.html:
		// <div class="font-semibold text-2xl leading-[1.2] ...">{{title}}<span class="select-none"><a ...>🔍</a></span></div>
		val primary = doc.selectFirst("div.font-semibold.text-2xl, div.text-3xl.font-bold")
		if (primary != null) {
			val clone = primary.clone()
			clone.select("span.select-none, a").remove()
			cleanBookTitle(clone.text())?.let { return it }
		}

		doc.selectFirst("meta[property=og:title]")?.attr("content")?.let { raw ->
			cleanBookTitle(raw)?.let { return it }
		}

		cleanBookTitle(doc.title())?.let { return it }

		return doc.selectFirst("main h1")?.textOrNull()?.let(::cleanBookTitle)
	}

	private fun extractDetailAuthor(doc: Document, title: String): String? {
		// Exact template selector from Anna's Archive aarecord.html:
		// <a href="/search?q=..." ...><span class="icon-[mdi--user-edit] ..."></span> {{ author }}</a>
		val iconAuthor = doc.selectFirst("a:has(span[class*=mdi--user-edit])")?.textOrNull()
			?.let(::cleanAuthor)
		if (iconAuthor != null && !iconAuthor.equals(title, ignoreCase = true)) {
			return iconAuthor
		}

		return doc.selectFirst("main div.italic, div.italic")?.textOrNull()
			?.let(::cleanAuthor)
			?.takeUnless { it.equals(title, ignoreCase = true) }
	}

	private fun extractDetailCover(doc: Document): String? =
		doc.selectFirst("div[id^=cover_aarecord_id_] img[src], main img[src], img[alt*=cover i]")
			?.attr("src")?.trim()?.nullIfEmpty()
			?.takeUnless { it.startsWith("data:") }
			?.toAbsoluteUrl(domain)
			?.let(EpubReader::normalizeZLibCoverUrl)

	private fun findCardContainer(link: Element): Element {
		var current = link
		repeat(5) {
			val parent = current.parent() ?: return current
			val distinctMd5s = parent.select("a[href*=/md5/]")
				.mapNotNull { extractMd5(it.attr("href")) }
				.distinct()
			if (distinctMd5s.size > 1) {
				return current
			}
			current = parent
		}
		return current
	}

	private fun extractCardTitle(card: Element, link: Element): String? {
		val candidates = listOfNotNull(
			card.selectFirst("a.js-vim-focus[href*=/md5/]"),
			card.selectFirst("h3"),
			card.selectFirst("a[href*=/md5/][class*=font-semibold], a[href*=/md5/][class*=text-lg]"),
			card.select("a[href*=/md5/]").firstOrNull { it.text().isNotBlank() },
			link.takeIf { it.text().isNotBlank() },
		)
		for (el in candidates) {
			cleanBookTitle(el.text())?.let { return it }
		}
		return card.selectFirst("img[alt]")?.attr("alt")?.let(::cleanBookTitle)
	}

	private fun extractCardAuthor(card: Element, title: String): String? {
		// Exact list-view selector from aarecord_list.html
		val iconAuthor = card.selectFirst("a:has(span[class*=mdi--user-edit])")?.textOrNull()
			?.let(::cleanAuthor)
		if (iconAuthor != null && !iconAuthor.equals(title, ignoreCase = true)) {
			return iconAuthor
		}
		// Compact-view selector from aarecord_list.html
		return card.selectFirst("div.italic")?.textOrNull()
			?.let(::cleanAuthor)
			?.takeUnless { it.equals(title, ignoreCase = true) }
	}

	private fun cleanBookTitle(raw: String?): String? {
		var text = raw?.trim().orEmpty()
		if (text.isEmpty()) return null
		text = text.removeSuffix("🔍").trim()
		text = SITE_TITLE_SUFFIX.replace(text, "").trim()
		if (text.isEmpty() || text.equals("Anna's Archive", ignoreCase = true) ||
			text.equals("Anna\u2019s Archive", ignoreCase = true)
		) {
			return null
		}
		return text
	}

	private fun cleanAuthor(raw: String?): String? {
		val text = raw?.trim()?.removeSuffix("🔍")?.trim().orEmpty()
		if (text.isEmpty() || text == "🔍" || text.equals("Anna's Archive", ignoreCase = true) ||
			text.equals("Anna\u2019s Archive", ignoreCase = true)
		) {
			return null
		}
		return text
	}

	private fun isChallengePage(html: String): Boolean {
		val head = html.take(4096)
		return head.contains("DDoS-Guard", ignoreCase = true) ||
			head.contains("ddos-guard", ignoreCase = true) ||
			head.contains("Just a moment", ignoreCase = true) ||
			head.contains("Attention Required! | Cloudflare", ignoreCase = true)
	}

	// Mirrors come from a page we do not control: only https hosts that resolve to public addresses are fetched
	private suspend fun isPublicHttpsUrl(url: String): Boolean {
		val parsed = url.toHttpUrlOrNull() ?: return false
		val host = parsed.host
		if (parsed.scheme != "https" || host == "localhost" || host.endsWith(".local") || host.endsWith(".internal")) {
			return false
		}
		return runCatchingCancellable {
			withContext(Dispatchers.IO) { InetAddress.getAllByName(host) }.none { it.isNonPublic() }
		}.getOrDefault(false)
	}

	private fun InetAddress.isNonPublic(): Boolean {
		val b = address
		val carrierGrade = b.size == 4 && (b[0].toInt() and 0xFF) == 100 && (b[1].toInt() and 0xC0) == 64
		val uniqueLocal = b.size == 16 && (b[0].toInt() and 0xFE) == 0xFC
		return isAnyLocalAddress || isLoopbackAddress || isLinkLocalAddress || isSiteLocalAddress ||
			isMulticastAddress || carrierGrade || uniqueLocal
	}

	private fun extractMd5(url: String): String? =
		MD5_PATH_REGEX.find(url)?.groupValues?.getOrNull(1)?.lowercase(Locale.ROOT)

	private companion object {
		const val DEFAULT_BROWSE_QUERY = "a"
		val MD5_PATH_REGEX = Regex("""/md5/([a-fA-F0-9]{32})""")
		val HTML_COMMENT_WRAPPER = Regex("""<!--\s*(<[^>]+>[\s\S]*?)\s*-->""")
		val SITE_TITLE_SUFFIX = Regex("""\s*[-–—|]\s*Anna['’]s Archive\s*$""", RegexOption.IGNORE_CASE)
	}
}
