package org.koitharu.kotatsu.parsers.site.all

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.HttpStatusException
import org.jsoup.Jsoup
import org.jsoup.parser.Parser
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaParserAuthProvider
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.PagedMangaParser
import org.koitharu.kotatsu.parsers.exception.AuthRequiredException
import org.koitharu.kotatsu.parsers.exception.ParseException
import org.koitharu.kotatsu.parsers.model.ContentType
import org.koitharu.kotatsu.parsers.model.Favicon
import org.koitharu.kotatsu.parsers.model.Favicons
import org.koitharu.kotatsu.parsers.model.Manga
import org.koitharu.kotatsu.parsers.model.MangaChapter
import org.koitharu.kotatsu.parsers.model.MangaListFilter
import org.koitharu.kotatsu.parsers.model.MangaListFilterCapabilities
import org.koitharu.kotatsu.parsers.model.MangaListFilterOptions
import org.koitharu.kotatsu.parsers.model.MangaPage
import org.koitharu.kotatsu.parsers.model.MangaParserSource
import org.koitharu.kotatsu.parsers.model.MangaState
import org.koitharu.kotatsu.parsers.model.RATING_UNKNOWN
import org.koitharu.kotatsu.parsers.model.SortOrder
import org.koitharu.kotatsu.parsers.model.YEAR_UNKNOWN
import org.koitharu.kotatsu.parsers.util.LinkResolver
import org.koitharu.kotatsu.parsers.util.generateUid
import org.koitharu.kotatsu.parsers.util.getCookies
import org.koitharu.kotatsu.parsers.util.htmlPageUrl
import org.koitharu.kotatsu.parsers.util.json.getIntOrDefault
import org.koitharu.kotatsu.parsers.util.json.getStringOrNull
import org.koitharu.kotatsu.parsers.util.json.mapJSONNotNull
import org.koitharu.kotatsu.parsers.util.mapChapters
import org.koitharu.kotatsu.parsers.util.nullIfEmpty
import org.koitharu.kotatsu.parsers.util.parseHtml
import org.koitharu.kotatsu.parsers.util.parseRaw
import org.koitharu.kotatsu.parsers.util.runCatchingCancellable
import org.koitharu.kotatsu.parsers.util.textPages
import org.koitharu.kotatsu.parsers.util.toAbsoluteUrl
import org.koitharu.kotatsu.parsers.util.urlDecode
import org.koitharu.kotatsu.parsers.util.urlEncoded
import java.io.IOException
import java.util.EnumSet
import java.util.Locale
import java.util.concurrent.TimeUnit

@MangaSourceParser("ZLIBRARY", "Z-Library", "", ContentType.BOOK)
internal class ZLibraryParser(context: MangaLoaderContext) :
	PagedMangaParser(context, MangaParserSource.ZLIBRARY, pageSize = 24),
	MangaParserAuthProvider {

	override val configKeyDomain = ConfigKey.Domain(
		"z-lib.gd",
		"z-lib.gl",
		"z-library.sk",
		"1lib.sk",
		"z-library.ec",
	)

	override val authUrl: String
		get() = "https://$domain/login"

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.POPULARITY,
		SortOrder.UPDATED,
		SortOrder.NEWEST,
		SortOrder.RELEVANCE,
	)

	override val filterCapabilities = MangaListFilterCapabilities(
		isSearchSupported = true,
		isSearchWithFiltersSupported = true,
		isYearRangeSupported = true,
	)

	private class LiteraSession(
		val readerOrigin: String,
		val readOnlineUrl: String,
		val sourceId: String,
		val csrfToken: String,
		val fileAccessToken: String,
		val accessToken: String,
		val bookInfoToken: String,
		val opfPrefix: String,
		val chapters: List<EpubChapter>,
		val signedUrls: Map<String, String>,
	)

	override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
		super.onCreateConfig(keys)
		keys.add(userAgentKey)
	}

	override fun intercept(chain: Interceptor.Chain): Response {
		val original = chain.request()
		val host = original.url.host.lowercase(Locale.ROOT)
		val isCdn = host.endsWith("cdn-zlib.sk")
		val isReader = host.startsWith("reader.")
		val isApiHost = isReader || host == domain.lowercase(Locale.ROOT) ||
			configKeyDomain.presetValues.any { host == it.lowercase(Locale.ROOT) }
		if (!isCdn && !isApiHost) {
			return chain.proceed(original)
		}

		// reader.z-lib.gd / z-lib.gd sit behind Angie proxy where individual upstream workers
		// occasionally wedge for 60s (504 Gateway Timeout) while healthy workers answer in ~300ms.
		// Using a short per-request read timeout + Connection: close + fast retry recovers in <1s.
		val readTimeoutSec = when {
			isReader && original.url.encodedPath.contains("prepare-book") -> 15
			isReader -> 10
			isCdn -> 15
			else -> 12
		}
		var req = if (isApiHost && original.header("Connection") == null) {
			original.newBuilder().header("Connection", "close").build()
		} else {
			original
		}
		// Repair malformed Z-Library cover paths ("/collections//") even for previously saved entries.
		if (isCdn && req.url.encodedPath.contains("/collections//")) {
			val fixedUrl = req.url.newBuilder()
				.encodedPath(req.url.encodedPath.replace("/collections//", "/collections/userbooks/"))
				.build()
			req = req.newBuilder().url(fixedUrl).build()
		}
		val timedChain = chain
			.withConnectTimeout(10, TimeUnit.SECONDS)
			.withReadTimeout(readTimeoutSec, TimeUnit.SECONDS)
			.withWriteTimeout(10, TimeUnit.SECONDS)
		val maxAttempts = if (isReader) 3 else 2

		var lastError: IOException? = null
		for (attempt in 1..maxAttempts) {
			try {
				var response = timedChain.proceed(req)
				if (isCdn && (response.code == 404 || response.code == 502 || response.code == 503)) {
					val path = req.url.encodedPath
					val altPaths = when {
						path.startsWith("/covers299/") -> listOf(
							path.replaceFirst("/covers299/", "/covers400/"),
							path.replaceFirst("/covers299/", "/covers200/"),
						)
						path.startsWith("/covers400/") -> listOf(
							path.replaceFirst("/covers400/", "/covers299/"),
							path.replaceFirst("/covers400/", "/covers200/"),
						)
						else -> emptyList()
					}
					for (altPath in altPaths) {
						response.close()
						val altReq = req.newBuilder()
							.url(req.url.newBuilder().encodedPath(altPath).build())
							.build()
						response = timedChain.proceed(altReq)
						if (response.isSuccessful) {
							return response
						}
					}
				}
				if ((response.code == 502 || response.code == 503 || response.code == 504) && attempt < maxAttempts) {
					response.close()
					try {
						Thread.sleep(200L * attempt)
					} catch (_: InterruptedException) {
						Thread.currentThread().interrupt()
						throw IOException("Interrupted during retry")
					}
					continue
				}
				return response
			} catch (e: IOException) {
				lastError = e
				if (attempt >= maxAttempts) {
					throw e
				}
				try {
					Thread.sleep(200L * attempt)
				} catch (_: InterruptedException) {
					Thread.currentThread().interrupt()
					throw e
				}
			}
		}
		throw lastError ?: IOException("Z-Library request failed: ${req.url}")
	}

	override suspend fun getFavicons(): Favicons = Favicons(
		listOf(Favicon("https://reader.z-lib.gd/favicon/favicon.png?v=2", 64, null)),
		domain,
	)

	private fun findAuthCredentials(): Pair<String, String>? {
		val domains = linkedSetOf(domain)
		domains.addAll(configKeyDomain.presetValues)
		for (host in domains) {
			val cookies = context.cookieJar.getCookies(host)
			val userId = cookies.firstOrNull { it.name == COOKIE_USER_ID && it.value.isNotBlank() }?.value
			val userKey = cookies.firstOrNull { it.name == COOKIE_USER_KEY && it.value.isNotBlank() }?.value
			if (userId != null && userKey != null) {
				return userId to userKey
			}
		}
		return null
	}

	override suspend fun isAuthorized(): Boolean = findAuthCredentials() != null

	override suspend fun getUsername(): String {
		val json = eapiGet("/eapi/user/profile")
		val user = json.optJSONObject("user") ?: throw AuthRequiredException(source)
		return user.getStringOrNull("name")
			?: user.getStringOrNull("email")
			?: throw AuthRequiredException(source)
	}

	override suspend fun getFilterOptions(): MangaListFilterOptions = MangaListFilterOptions()

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		val query = filter.query?.trim()?.nullIfEmpty()
		val hasYearFilter = filter.yearFrom != YEAR_UNKNOWN || filter.yearTo != YEAR_UNKNOWN
		val authorized = isAuthorized()

		// Public browse works without login via /eapi/book/most-popular (100 books, sliced into pages)
		if (query == null && !hasYearFilter && (!authorized || order == SortOrder.POPULARITY)) {
			val json = eapiGet("/eapi/book/most-popular")
			val all = (json.optJSONArray("books") ?: JSONArray()).mapJSONNotNull { it.toManga() }
			val from = ((page - 1).coerceAtLeast(0)) * pageSize
			if (from >= all.size) {
				return emptyList()
			}
			return all.subList(from, (from + pageSize).coerceAtMost(all.size))
		}

		if (authorized) {
			val form = LinkedHashMap<String, String>()
			form["message"] = query ?: "a"
			form["extensions[]"] = "epub"
			form["page"] = page.toString()
			form["limit"] = pageSize.toString()
			form["order"] = orderParam(order)
			if (filter.yearFrom != YEAR_UNKNOWN) {
				form["yearFrom"] = filter.yearFrom.toString()
			}
			if (filter.yearTo != YEAR_UNKNOWN) {
				form["yearTo"] = filter.yearTo.toString()
			}

			val eapiResults = runCatchingCancellable {
				val json = eapiPost("/eapi/book/search", form)
				val books = json.optJSONArray("books") ?: return@runCatchingCancellable emptyList()
				books.mapJSONNotNull { it.toManga() }
			}.getOrNull()
			if (eapiResults != null) {
				return eapiResults
			}
		}

		return webSearch(page, order, filter)
	}

	private fun orderParam(order: SortOrder): String = when (order) {
		SortOrder.POPULARITY -> "popular"
		SortOrder.UPDATED -> "date"
		SortOrder.NEWEST -> "year"
		else -> "bestmatch"
	}

	private suspend fun webSearch(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		val query = filter.query?.trim()?.nullIfEmpty()
		val encodedPath = query?.urlEncoded()?.replace("+", "%20").orEmpty()
		val url = buildString {
			append("https://")
			append(domain)
			append("/s/")
			append(encodedPath)
			append("?extensions%5B%5D=epub&page=")
			append(page)
			append("&order=")
			append(orderParam(order))
			if (filter.yearFrom != YEAR_UNKNOWN) {
				append("&yearFrom=")
				append(filter.yearFrom)
			}
			if (filter.yearTo != YEAR_UNKNOWN) {
				append("&yearTo=")
				append(filter.yearTo)
			}
		}
		val html = fetchSearchHtml(url)
		return parseWebSearchResults(html, url)
	}

	private suspend fun fetchSearchHtml(url: String): String {
		val headers = Headers.Builder()
			.add("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
			.add("Accept-Language", "en-US,en;q=0.9")
			.add("Referer", "https://$domain/")
			.add("Connection", "close")
			.build()
		val html = try {
			webClient.httpGet(url, headers).parseRaw()
		} catch (e: HttpStatusException) {
			if (e.statusCode == 403 || e.statusCode == 503 || e.statusCode == 513 || e.statusCode == 429) {
				context.requestCloudflareVerification(this, url)
			}
			throw e
		}
		if (isBrowserChallengeHtml(html)) {
			context.requestCloudflareVerification(this, url)
		}
		return html
	}

	private fun isBrowserChallengeHtml(html: String): Boolean {
		if (html.isBlank()) return true
		val lower = html.lowercase(Locale.ROOT)
		return lower.contains("checking your browser") ||
			lower.contains("verifying your browser") ||
			lower.contains("diamwall") ||
			lower.contains("cf-browser-verification") ||
			lower.contains("just a moment") ||
			lower.contains("ddos-guard")
	}

	internal fun parseWebSearchResults(html: String, baseUrl: String): List<Manga> {
		val doc = Jsoup.parse(html, baseUrl)
		val seen = LinkedHashSet<String>()
		val results = ArrayList<Manga>()

		fun resolveCover(raw: String?): String? {
			val clean = raw?.trim()?.nullIfEmpty() ?: return null
			if (clean.startsWith("data:") || clean.contains("cover-not-exists", ignoreCase = true)) {
				return null
			}
			val abs = when {
				clean.startsWith("//") -> "https:$clean"
				clean.startsWith("http://") || clean.startsWith("https://") -> clean
				else -> clean.toAbsoluteUrl(domain)
			}
			return EpubReader.normalizeZLibCoverUrl(abs)
		}

		fun addBook(href: String, rawTitle: String?, rawAuthor: String?, rawCover: String?, rawRating: String?) {
			val ref = parseBookRef(href) ?: return
			val relUrl = ref.relUrl
			if (!seen.add(relUrl)) return
			val title = rawTitle?.trim()?.nullIfEmpty() ?: return
			val authors = rawAuthor?.split(',', ';')
				?.map { it.trim() }
				?.filter { it.isNotEmpty() }
				?.toSet()
				.orEmpty()
			val cover = resolveCover(rawCover)
			val rating = rawRating?.toFloatOrNull()?.takeIf { it > 0f }?.let { (it / 5f).coerceIn(0f, 1f) }
				?: RATING_UNKNOWN
			val publicUrl = when {
				href.startsWith("http://") || href.startsWith("https://") -> href
				href.startsWith("/") -> href.toAbsoluteUrl(domain)
				else -> relUrl.toAbsoluteUrl(domain)
			}
			results += Manga(
				id = generateUid(relUrl),
				title = title,
				altTitles = emptySet(),
				url = relUrl,
				publicUrl = publicUrl,
				rating = rating,
				contentRating = null,
				coverUrl = cover,
				largeCoverUrl = cover,
				tags = emptySet(),
				state = MangaState.FINISHED,
				authors = authors,
				source = source,
			)
		}

		// 1. Modern Z-Library <z-bookcard> web components
		for (card in doc.select("z-bookcard")) {
			val href = card.attr("href").trim().nullIfEmpty()
				?: card.selectFirst("a[href*=/book/]")?.attr("href")?.trim()?.nullIfEmpty()
				?: continue
			val title = card.selectFirst("[slot=title]")?.text()?.trim()?.nullIfEmpty()
				?: card.attr("title").trim().nullIfEmpty()
				?: card.selectFirst("h3, .title")?.text()?.trim()?.nullIfEmpty()
			val author = card.selectFirst("[slot=author]")?.text()?.trim()?.nullIfEmpty()
				?: card.attr("author").trim().nullIfEmpty()
			val img = card.selectFirst("img[slot=cover], img")
			val rawCover = img?.attr("data-src")?.trim()?.nullIfEmpty()
				?: img?.attr("data-srcset")?.substringBefore(',')?.substringBefore(' ')?.trim()?.nullIfEmpty()
				?: img?.attr("src")?.trim()?.nullIfEmpty()
			val rating = card.attr("rating").trim().nullIfEmpty()
			addBook(href, title, author, rawCover, rating)
		}
		if (results.isNotEmpty()) {
			return results
		}

		// 2. Classic .resItemBox / .book-item layout fallback
		for (card in doc.select(".resItemBox, .book-item, [data-book_id]")) {
			val link = card.selectFirst("h3 a[href*=/book/], a[href*=/book/]") ?: continue
			val href = link.attr("href").trim()
			val title = card.selectFirst("h3 a, [itemprop=name], .title")?.text()?.trim()?.nullIfEmpty()
				?: link.text().trim().nullIfEmpty()
			val author = card.select(".authors a, [itemprop=author], .author")
				.mapNotNull { it.text().trim().nullIfEmpty() }
				.joinToString(", ")
				.nullIfEmpty()
			val img = card.selectFirst("img[data-src], img[src]")
			val rawCover = img?.attr("data-src")?.trim()?.nullIfEmpty()
				?: img?.attr("src")?.trim()?.nullIfEmpty()
			addBook(href, title, author, rawCover, null)
		}
		return results
	}

	override suspend fun getDetails(manga: Manga): Manga {
		val ref = parseBookRef(manga.url)
			?: throw ParseException("Invalid Z-Library book URL", manga.publicUrl)

		val detailJson = eapiGet(ref.eapiPath)
		var bookObj = detailJson.optJSONObject("book") ?: detailJson
		val parsedMeta = bookObj.toManga() ?: manga

		// Resolve numeric id + hash from the EAPI payload (needed when manga.url uses the new /book/<slug> format)
		var targetId = bookObj.opt("id")?.toString()?.trim()?.nullIfEmpty()
			?: (ref as? BookRef.IdHash)?.id
			?: throw ParseException("Missing book ID in Z-Library details", manga.publicUrl)
		var targetHash = bookObj.getStringOrNull("hash")
			?: (ref as? BookRef.IdHash)?.hash
			?: throw ParseException("Missing book hash in Z-Library details", manga.publicUrl)
		var targetMd5 = bookObj.getStringOrNull("md5")?.lowercase(Locale.ROOT)
		var readOnlineUrl = bookObj.getStringOrNull("readOnlineUrl")
		if (readOnlineUrl.isNullOrBlank()) {
			val formatsJson = runCatchingCancellable { eapiGet("/eapi/book/$targetId/$targetHash/formats") }.getOrNull()
			val formats = formatsJson?.optJSONArray("books")
			if (formats != null) {
				for (i in 0 until formats.length()) {
					val f = formats.optJSONObject(i) ?: continue
					if (f.getStringOrNull("extension")?.equals("epub", ignoreCase = true) == true) {
						val fId = f.opt("id")?.toString()?.nullIfEmpty()
						val fHash = f.getStringOrNull("hash")
						if (fId != null && fHash != null) {
							targetId = fId
							targetHash = fHash
							f.getStringOrNull("md5")?.lowercase(Locale.ROOT)?.let { targetMd5 = it }
							val altDetail = runCatchingCancellable {
								eapiGet("/eapi/book/$fId/$fHash")
							}.getOrNull()?.let { it.optJSONObject("book") ?: it }
							altDetail?.getStringOrNull("readOnlineUrl")?.let { readOnlineUrl = it }
							if (altDetail != null) {
								bookObj = altDetail
							}
							break
						}
					}
				}
			}
		}

		val chapterUrl = "/book/$targetId/$targetHash?entry=*" +
			(targetMd5?.let { "&md5=$it" }.orEmpty())
		val chapters = listOf(
			MangaChapter(
				id = generateUid(chapterUrl),
				title = parsedMeta.title,
				number = 1f,
				volume = 0,
				url = chapterUrl,
				scanlator = null,
				uploadDate = 0L,
				branch = null,
				source = source,
			),
		)

		return parsedMeta.copy(
			id = manga.id,
			url = manga.url,
			publicUrl = manga.publicUrl,
			chapters = chapters,
		)
	}

	override suspend fun getRelatedManga(seed: Manga): List<Manga> = emptyList()

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> =
		textPages(chapter, source)

	override suspend fun getPageUrl(page: MangaPage): String {
		val (bookId, bookHash) = parseBookIdHash(page.url)
			?: throw ParseException("Invalid Z-Library chapter URL", page.url)
		val entryPath = EpubReader.extractQueryParam(page.url, "entry")?.urlDecode() ?: "*"
		val isLitera = EpubReader.extractQueryParam(page.url, "litera") == "1"
		val md5 = EpubReader.extractQueryParam(page.url, "md5")?.lowercase(Locale.ROOT)

		if (isLitera && entryPath != "*") {
			val html = fetchLiteraChapterHtml(bookId, bookHash, entryPath, page.url)
			return context.htmlPageUrl(html)
		}

		// Primary fast guest path: await the pre-warmed Litera Reader session and fetch all spine
		// chapters in parallel directly from CDN (~1-2s, no login required).
		if (entryPath == "*") {
			val fullHtml = runCatchingCancellable {
				fetchLiteraFullBookHtml(bookId, bookHash, page.url)
			}.getOrNull()
			if (!fullHtml.isNullOrBlank()) {
				return context.htmlPageUrl(fullHtml)
			}
		}

		val epub = fetchEpub(bookId, bookHash, md5, "https://$domain/book/$bookId/$bookHash")
		val html = if (entryPath == "*") {
			epub.renderFullBookHtml(context)
		} else {
			epub.renderChapterHtml(entryPath, context)
				?: throw ParseException("EPUB chapter not found: $entryPath", page.url)
		}
		return context.htmlPageUrl(html)
	}

	override suspend fun resolveLink(resolver: LinkResolver, link: HttpUrl): Manga? {
		if (link.host != domain) return null
		val ref = parseBookRef(link.encodedPath) ?: return null
		val detailJson = eapiGet(ref.eapiPath)
		return (detailJson.optJSONObject("book") ?: detailJson).toManga()
	}

	private suspend fun initLiteraSession(readOnlineUrl: String, includeToc: Boolean = false): LiteraSession {
		val parsedUrl = readOnlineUrl.toHttpUrl()
		val readerOrigin = "${parsedUrl.scheme}://${parsedUrl.host}"
		val html = webClient.httpGet(
			readOnlineUrl,
			Headers.headersOf("Referer", "https://$domain/"),
		).parseRaw()

		val doc = Jsoup.parse(html, readOnlineUrl)
		val csrfToken = doc.selectFirst("meta[name=csrf-token]")?.attr("content")?.trim()?.nullIfEmpty()
			?: throw ParseException("Missing reader CSRF token", readOnlineUrl)
		val bootstrapRaw = doc.selectFirst("script#reader-bootstrap")?.data()?.trim()?.nullIfEmpty()
			?: throw ParseException("Missing reader bootstrap JSON", readOnlineUrl)
		val bootstrap = JSONObject(bootstrapRaw)
		val conn = bootstrap.optJSONObject("connectionInfo")
			?: throw ParseException("Missing reader connectionInfo", readOnlineUrl)

		val fileAccessToken = conn.getStringOrNull("file_access_token")
			?: throw ParseException("Missing file_access_token", readOnlineUrl)
		val sourceId = conn.getStringOrNull("source").orEmpty()
		val clientKey = conn.getStringOrNull("client_key").orEmpty()
		val signature = conn.getStringOrNull("signature").orEmpty()
		val extension = conn.getStringOrNull("extension").orEmpty()

		// 1. Exchange bootstrap connectionInfo for a short-lived access_token
		val credHeaders = Headers.headersOf(
			"Accept",
			"application/json",
			"X-CSRF-TOKEN",
			csrfToken,
			"Referer",
			readOnlineUrl,
		)
		val credsJson = JSONObject(
			webClient.httpPost("$readerOrigin/api/auth/get-credentials".toHttpUrl(), conn, credHeaders).parseRaw(),
		)
		val accessToken = credsJson.getStringOrNull("access_token")
			?: throw ParseException("Missing reader access_token", readOnlineUrl)

		val authHeaders = Headers.headersOf(
			"Accept",
			"application/json",
			"X-CSRF-TOKEN",
			csrfToken,
			"X-File-Access-Token",
			fileAccessToken,
			"Referer",
			readOnlineUrl,
		)

		// 2. Prepare book on Litera Reader backend
		val prepUrl = "$readerOrigin/api/prepare-book".toHttpUrl().newBuilder()
			.addQueryParameter("source", sourceId)
			.addQueryParameter("extension", extension)
			.addQueryParameter("client_key", clientKey)
			.addQueryParameter("signature", signature)
			.addQueryParameter("access_token", accessToken)
			.build()
		val prepJson = JSONObject(webClient.httpGet(prepUrl, authHeaders).parseRaw())
		val prepRes = prepJson.optJSONObject("result") ?: prepJson
		val resolvedSource = prepRes.getStringOrNull("source") ?: sourceId
		val prepBookId = prepRes.opt("bookId")?.toString().orEmpty()
		val fileIdentifier = prepRes.getStringOrNull("fileIdentifier").orEmpty()
		val prepExt = prepRes.getStringOrNull("extension") ?: extension

		// 3. Fetch reader config (OPF URL + book_info_token)
		val cfgUrl = "$readerOrigin/api/fetch-config".toHttpUrl().newBuilder()
			.addQueryParameter("source", resolvedSource)
			.addQueryParameter("book_id", prepBookId)
			.addQueryParameter("file_identifier", fileIdentifier)
			.addQueryParameter("extension", prepExt)
			.addQueryParameter("client_key", clientKey)
			.addQueryParameter("signature", signature)
			.addQueryParameter("access_token", accessToken)
			.build()
		val cfgJson = JSONObject(webClient.httpGet(cfgUrl, authHeaders).parseRaw())
		val cfgRes = cfgJson.optJSONObject("result") ?: cfgJson
		val configUrl = cfgRes.getStringOrNull("configURL")
			?: throw ParseException("Missing configURL from Litera Reader", readOnlineUrl)
		val bookInfoToken = cfgRes.getStringOrNull("book_info_token")
			?: throw ParseException("Missing book_info_token from Litera Reader", readOnlineUrl)

		val lastSlash = configUrl.lastIndexOf('/')
		val opfPrefix = if (lastSlash >= 0) configUrl.substring(0, lastSlash + 1) else configUrl
		val opfKey = if (lastSlash >= 0) configUrl.substring(lastSlash + 1) else "content.opf"

		val baseSession = LiteraSession(
			readerOrigin = readerOrigin,
			readOnlineUrl = readOnlineUrl,
			sourceId = resolvedSource,
			csrfToken = csrfToken,
			fileAccessToken = fileAccessToken,
			accessToken = accessToken,
			bookInfoToken = bookInfoToken,
			opfPrefix = opfPrefix,
			chapters = emptyList(),
			signedUrls = emptyMap(),
		)

		// 4. Sign & fetch content.opf, then batch-sign linear spine chapters
		val opfSignedUrl = signLiteraKeys(baseSession, listOf(opfKey))[opfKey]
			?: throw ParseException("Failed to sign OPF URL", configUrl)
		val opfXml = webClient.httpGet(opfSignedUrl).parseRaw()
		val (chapters, signedUrls) = parseLiteraOpfChapters(baseSession, opfXml, includeToc)
		if (chapters.isEmpty()) {
			throw ParseException("Litera Reader OPF contains no chapters", configUrl)
		}

		return LiteraSession(
			readerOrigin = readerOrigin,
			readOnlineUrl = readOnlineUrl,
			sourceId = resolvedSource,
			csrfToken = csrfToken,
			fileAccessToken = fileAccessToken,
			accessToken = accessToken,
			bookInfoToken = bookInfoToken,
			opfPrefix = opfPrefix,
			chapters = chapters,
			signedUrls = signedUrls,
		)
	}

	private suspend fun parseLiteraOpfChapters(
		session: LiteraSession,
		opfXml: String,
		includeToc: Boolean,
	): Pair<List<EpubChapter>, Map<String, String>> {
		val opfDoc = Jsoup.parse(opfXml, "", Parser.xmlParser())
		val manifestHref = LinkedHashMap<String, String>()
		val manifestMedia = LinkedHashMap<String, String>()
		var navPath: String? = null
		var ncxPath: String? = null

		for (item in opfDoc.select("manifest > item")) {
			val id = item.attr("id").trim().nullIfEmpty() ?: continue
			val href = item.attr("href").trim().nullIfEmpty()?.let(EpubReader::normalizeZipPath) ?: continue
			val media = item.attr("media-type").trim().lowercase(Locale.ROOT)
			val props = item.attr("properties").trim().lowercase(Locale.ROOT)
			manifestHref[id] = href
			manifestMedia[id] = media
			if (navPath == null && props.split(' ').contains("nav")) {
				navPath = href
			}
			if (ncxPath == null && media == "application/x-dtbncx+xml") {
				ncxPath = href
			}
		}

		val spineToc = opfDoc.selectFirst("spine")?.attr("toc")?.trim()?.nullIfEmpty()
		if (spineToc != null) {
			manifestHref[spineToc]?.let { ncxPath = it }
		}

		val allSpineRefs = opfDoc.select("spine > itemref[idref]")
		val linearPaths = ArrayList<String>(allSpineRefs.size)
		val allPaths = ArrayList<String>(allSpineRefs.size)
		for (ref in allSpineRefs) {
			val idref = ref.attr("idref").trim()
			val media = manifestMedia[idref].orEmpty()
			if (media.isNotEmpty() && !media.contains("html") && !media.contains("xml")) {
				continue
			}
			val path = manifestHref[idref] ?: continue
			allPaths += path
			if (!ref.attr("linear").equals("no", ignoreCase = true)) {
				linearPaths += path
			}
		}
		// Skip non-linear auxiliary entries (e.g. dozens of separate footnote files) when linear spine exists
		val spinePaths = if (linearPaths.isNotEmpty()) linearPaths else allPaths

		val tocPath = if (includeToc) (navPath ?: ncxPath) else null
		val keysToSign = LinkedHashSet<String>(spinePaths.size + 1).apply {
			tocPath?.let(::add)
			addAll(spinePaths)
		}
		// Sign in chunks of 25 keys in parallel so /api/fetch-sections stays fast even on huge books
		val signedMap = coroutineScope {
			keysToSign.toList().chunked(25).map { chunk ->
				async {
					runCatchingCancellable {
						signLiteraKeys(session, chunk)
					}.getOrDefault(emptyMap())
				}
			}.awaitAll().fold(HashMap<String, String>(keysToSign.size)) { acc, m ->
				acc.putAll(m)
				acc
			}
		}

		// Fetch TOC only when individual chapter names are requested
		val tocTitles = LinkedHashMap<String, String>()
		if (tocPath != null) {
			signedMap[tocPath]?.let { signedToc ->
				runCatchingCancellable {
					val tocBody = webClient.httpGet(signedToc).parseRaw()
					val tocDir = EpubReader.parentDir(tocPath)
					if (tocPath == navPath) {
						val navDoc = Jsoup.parse(tocBody)
						val tocNav = navDoc.selectFirst("nav[epub|type=toc], nav[role=doc-toc], nav") ?: navDoc
						for (a in tocNav.select("a[href]")) {
							val href = a.attr("href").substringBefore('#').trim().nullIfEmpty() ?: continue
							val label = a.text().trim().nullIfEmpty() ?: continue
							val target = EpubReader.resolveZipPath(tocDir, href).urlDecode().lowercase(Locale.ROOT)
							tocTitles.putIfAbsent(target, label)
						}
					} else {
						val ncxDoc = Jsoup.parse(tocBody, "", Parser.xmlParser())
						for (point in ncxDoc.select("navPoint")) {
							val src = point.selectFirst("> content[src]")?.attr("src")
								?.substringBefore('#')?.trim()?.nullIfEmpty() ?: continue
							val label = point.selectFirst("> navLabel > text")?.text()?.trim()?.nullIfEmpty() ?: continue
							val target = EpubReader.resolveZipPath(tocDir, src).urlDecode().lowercase(Locale.ROOT)
							tocTitles.putIfAbsent(target, label)
						}
					}
				}
			}
		}

		val chapters = spinePaths.mapIndexed { idx, path ->
			val key = path.urlDecode().lowercase(Locale.ROOT)
			val title = tocTitles[key] ?: "Section ${idx + 1}"
			EpubChapter(path = path, title = title)
		}
		return chapters to signedMap
	}

	private suspend fun signLiteraKeys(session: LiteraSession, relativeKeys: List<String>): Map<String, String> {
		if (relativeKeys.isEmpty()) return emptyMap()
		// Group by directory prefix, matching Litera Reader's groupSectionSourcesByPrefix()
		val grouped = LinkedHashMap<String, LinkedHashSet<String>>()
		for (rel in relativeKeys) {
			val full = session.opfPrefix + rel.trimStart('/')
			val slash = full.lastIndexOf('/')
			val prefix = if (slash >= 0) full.substring(0, slash + 1) else ""
			val key = if (slash >= 0) full.substring(slash + 1) else full
			grouped.getOrPut(prefix) { linkedSetOf() }.add(key)
		}

		val sourcesArray = JSONArray()
		for ((prefix, keys) in grouped) {
			val keysArr = JSONArray()
			keys.forEach { keysArr.put(it) }
			sourcesArray.put(
				JSONObject().apply {
					put("prefix", prefix)
					put("keys", keysArr)
				},
			)
		}

		val body = JSONObject().apply {
			put("section_sources", sourcesArray)
		}
		val url = "${session.readerOrigin}/api/fetch-sections".toHttpUrl().newBuilder()
			.addQueryParameter("source", session.sourceId)
			.addQueryParameter("access_token", session.accessToken)
			.build()
		val headers = Headers.headersOf(
			"Accept",
			"application/json",
			"X-CSRF-TOKEN",
			session.csrfToken,
			"X-File-Access-Token",
			session.fileAccessToken,
			"X-Book-Info-Token",
			session.bookInfoToken,
			"Referer",
			session.readOnlineUrl,
		)
		val raw = webClient.httpPost(url, body, headers).parseRaw().trimStart()
		val fullUrlMap = HashMap<String, String>()
		if (raw.startsWith("[")) {
			val arr = JSONArray(raw)
			for (i in 0 until arr.length()) {
				val group = arr.optJSONObject(i) ?: continue
				val p = group.optString("prefix", "")
				val keysObj = group.optJSONObject("keys") ?: continue
				val it = keysObj.keys()
				while (it.hasNext()) {
					val k = it.next()
					val signedSuffix = keysObj.optString(k, "").nullIfEmpty() ?: continue
					fullUrlMap[p + k] = p + signedSuffix
				}
			}
		} else if (raw.startsWith("{")) {
			val obj = JSONObject(raw)
			val it = obj.keys()
			while (it.hasNext()) {
				val k = it.next()
				val v = obj.optString(k, "").nullIfEmpty() ?: continue
				fullUrlMap[k] = v
			}
		}

		val result = HashMap<String, String>(relativeKeys.size)
		for (rel in relativeKeys) {
			val full = session.opfPrefix + rel.trimStart('/')
			fullUrlMap[full]?.let { result[rel] = it }
		}
		return result
	}

	private suspend fun fetchLiteraFullBookHtml(
		bookId: String,
		bookHash: String,
		sourceUrl: String,
	): String {
		val detailJson = eapiGet("/eapi/book/$bookId/$bookHash")
		val readOnlineUrl = (detailJson.optJSONObject("book") ?: detailJson).getStringOrNull("readOnlineUrl")
			?: throw ParseException("Online reader URL unavailable for this book", sourceUrl)
		val session = initLiteraSession(readOnlineUrl)

		// Fetch all spine chapters concurrently over HTTP/2 CDN (8 in-flight)
		val semaphore = Semaphore(8)
		val parts = coroutineScope {
			session.chapters.map { ch ->
				async {
					semaphore.withPermit {
						// A missing chapter fails the whole book, so the caller falls back to the EPUB instead of
						// returning a truncated text
						val signedUrl = session.signedUrls[ch.path]
							?: throw ParseException("Missing signed URL for ${ch.path}", sourceUrl)
						val xhtml = webClient.httpGet(signedUrl).parseRaw()
						val doc = Jsoup.parse(xhtml)
						val body = doc.body()
						body.select("script, style, iframe, ins, noscript").remove()
						for (img in body.select("img[src]")) {
							val src = img.attr("src").trim()
							if (!src.startsWith("http://") && !src.startsWith("https://") && !src.startsWith("data:")) {
								img.remove()
							}
						}
						val inner = body.html().trim()
						if (inner.isEmpty() || body.text().isBlank()) "" else inner
					}
				}
			}.awaitAll()
		}

		val sb = StringBuilder()
		for (part in parts) {
			if (part.isEmpty()) continue
			if (sb.isNotEmpty()) {
				sb.append("\n<hr/>\n")
			}
			sb.append(part)
		}
		if (sb.isEmpty()) {
			throw ParseException("Litera Reader returned empty book text", sourceUrl)
		}
		return sb.toString()
	}

	private suspend fun fetchLiteraChapterHtml(
		bookId: String,
		bookHash: String,
		entryPath: String,
		sourceUrl: String,
	): String {
		val detailJson = eapiGet("/eapi/book/$bookId/$bookHash")
		val readOnlineUrl = (detailJson.optJSONObject("book") ?: detailJson).getStringOrNull("readOnlineUrl")
			?: throw ParseException("Online reader URL unavailable for this book", sourceUrl)
		val session = initLiteraSession(readOnlineUrl)

		val signedUrl = session.signedUrls[entryPath]
			?: signLiteraKeys(session, listOf(entryPath))[entryPath]
			?: throw ParseException("Unable to sign chapter section: $entryPath", sourceUrl)
		val xhtml = webClient.httpGet(signedUrl).parseRaw()
		val doc = Jsoup.parse(xhtml)
		val body = doc.body().clone()
		body.select("script, style, iframe, ins, noscript").remove()

		val chapterDir = EpubReader.parentDir(entryPath)
		val relImgPaths = LinkedHashSet<String>()
		val imgTargets = ArrayList<Pair<org.jsoup.nodes.Element, String>>()
		for (img in body.select("img[src]")) {
			val src = img.attr("src").trim()
			if (src.isEmpty() || src.startsWith("data:") || src.startsWith("http://") || src.startsWith("https://")) {
				continue
			}
			val resolved = EpubReader.resolveZipPath(chapterDir, src.substringBefore('#').substringBefore('?'))
			relImgPaths.add(resolved)
			imgTargets.add(img to resolved)
		}
		if (relImgPaths.isNotEmpty()) {
			val signedImgs = runCatchingCancellable {
				signLiteraKeys(session, relImgPaths.toList())
			}.getOrDefault(emptyMap())
			for ((img, resolved) in imgTargets) {
				val url = signedImgs[resolved]
				if (url != null) {
					img.attr("src", url)
				} else {
					img.remove()
				}
			}
		}

		return body.html()
	}

	private suspend fun fetchEpub(
		bookId: String,
		bookHash: String,
		md5: String?,
		sourceUrl: String,
	): ParsedEpub {
		// 1. If signed into Z-Library, stream directly from Z-Library EAPI
		if (isAuthorized()) {
			val fileJson = eapiGet("/eapi/book/$bookId/$bookHash/file")
			val fileObj = fileJson.optJSONObject("file")
				?: throw ParseException("Download info missing from Z-Library response", sourceUrl)
			val downloadLink = fileObj.getStringOrNull("downloadLink")
				?: throw ParseException("Download link unavailable (check daily limit or account status)", sourceUrl)

			// The account headers go only to Z-Library itself: the link may name another file host
			val sameHost = downloadLink.toHttpUrlOrNull()?.host == domain
			val headers = if (sameHost) eapiHeaders() else Headers.headersOf("Referer", "https://$domain/")
			return webClient.httpGet(downloadLink, headers).use { response ->
				EpubReader.parseStream(response.body.byteStream(), sourceUrl)
			}
		}

		// 2. If not signed in, try streaming the same EPUB by MD5 from LibGen before asking the user to sign in
		if (!md5.isNullOrBlank()) {
			runCatchingCancellable { fetchEpubFromLibgen(md5) }.getOrNull()?.let { return it }
		}

		// 3. Otherwise prompt the user to sign into Z-Library in the app WebView
		throw AuthRequiredException(source)
	}

	private suspend fun fetchEpubFromLibgen(md5: String): ParsedEpub? {
		val adsUrl = "https://libgen.li/ads.php?md5=$md5"
		val adsDoc = webClient.httpGet(adsUrl).parseHtml()
		val dlHref = adsDoc.selectFirst("a[href^=get.php], a[href*=/get.php?]")?.attr("href")?.trim()?.nullIfEmpty()
			?: return null
		val dlUrl = if (dlHref.startsWith("http")) dlHref else "https://libgen.li/${dlHref.trimStart('/')}"
		return webClient.httpGet(dlUrl, Headers.headersOf("Referer", adsUrl)).use { response ->
			EpubReader.parseStream(response.body.byteStream(), adsUrl)
		}
	}

	private fun eapiHeaders(): Headers {
		val creds = findAuthCredentials()
		return Headers.Builder().apply {
			add("Accept", "application/json")
			add("Referer", "https://$domain/")
			add("Connection", "close")
			if (creds != null) {
				add("remix-userid", creds.first)
				add("remix-userkey", creds.second)
			}
		}.build()
	}

	private suspend fun eapiGet(path: String): JSONObject {
		val url = "https://$domain$path"
		val raw = try {
			webClient.httpGet(url, eapiHeaders()).parseRaw()
		} catch (e: HttpStatusException) {
			handleHttpError(e)
		}
		return parseEapiResponse(raw, url)
	}

	private suspend fun eapiPost(path: String, form: Map<String, String>): JSONObject {
		val url = "https://$domain$path"
		val raw = try {
			webClient.httpPost(url.toHttpUrl(), form, eapiHeaders()).parseRaw()
		} catch (e: HttpStatusException) {
			handleHttpError(e)
		}
		return parseEapiResponse(raw, url)
	}

	private fun handleHttpError(e: HttpStatusException): Nothing {
		when (e.statusCode) {
			400, 401 -> throw AuthRequiredException(source)
			403, 503, 513 -> context.requestCloudflareVerification(this, "https://$domain/")
			else -> throw e
		}
	}

	private fun parseEapiResponse(raw: String, url: String): JSONObject {
		val trimmed = raw.trimStart()
		if (!trimmed.startsWith("{")) {
			context.requestCloudflareVerification(this, url)
		}
		val json = JSONObject(trimmed)
		if (json.getIntOrDefault("success", 1) == 0) {
			val error = json.getStringOrNull("error").orEmpty()
			if (error.contains("auth", ignoreCase = true) ||
				error.contains("login", ignoreCase = true) ||
				error.contains("denied", ignoreCase = true) ||
				error.contains("unauthorized", ignoreCase = true)
			) {
				throw AuthRequiredException(source)
			}
			throw ParseException(error.ifEmpty { "Z-Library request failed" }, url)
		}
		return json
	}

	internal fun JSONObject.toManga(): Manga? {
		val id = opt("id")?.toString()?.trim()?.nullIfEmpty() ?: return null
		val hash = getStringOrNull("hash")
			?: getStringOrNull("href")?.let { BOOK_PATH_REGEX.find(it)?.groupValues?.getOrNull(2) }
			?: return null
		val rawTitle = getStringOrNull("title") ?: return null
		val title = Parser.unescapeEntities(rawTitle, false).trim().nullIfEmpty() ?: return null
		val relUrl = "/book/$id/$hash"
		val cover = getStringOrNull("cover")
			?.takeUnless { it.contains("cover-not-exists") }
			?.toAbsoluteUrl(domain)
			?.let(EpubReader::normalizeZLibCoverUrl)
		val author = getStringOrNull("author")
			?.let { Parser.unescapeEntities(it, false).trim() }
			?.takeUnless { it.isEmpty() || it.equals("unknown", ignoreCase = true) }
		val description = getStringOrNull("description")
			?.let { Parser.unescapeEntities(it, false).trim() }
			?.nullIfEmpty()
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
			description = description,
			source = source,
		)
	}

	private sealed interface BookRef {
		val relUrl: String
		val eapiPath: String

		data class IdHash(val id: String, val hash: String) : BookRef {
			override val relUrl: String get() = "/book/$id/$hash"
			override val eapiPath: String get() = "/eapi/book/$id/$hash"
		}

		data class Slug(val code: String) : BookRef {
			override val relUrl: String get() = "/book/$code"
			override val eapiPath: String get() = "/eapi/book/$code"
		}
	}

	private fun parseBookIdHash(url: String): Pair<String, String>? {
		val match = BOOK_PATH_REGEX.find(url) ?: return null
		return match.groupValues[1] to match.groupValues[2]
	}

	private fun parseBookRef(url: String): BookRef? {
		val legacy = BOOK_PATH_REGEX.find(url)
		if (legacy != null) {
			return BookRef.IdHash(legacy.groupValues[1], legacy.groupValues[2])
		}
		val slug = BOOK_SLUG_PATH_REGEX.find(url) ?: return null
		return BookRef.Slug(slug.groupValues[1])
	}

	private companion object {
		const val COOKIE_USER_ID = "remix_userid"
		const val COOKIE_USER_KEY = "remix_userkey"
		val BOOK_PATH_REGEX = Regex("""/book/(\d+)/([a-zA-Z0-9]+)(?:/|\?|#|$)""")
		val BOOK_SLUG_PATH_REGEX = Regex("""/book/([a-zA-Z0-9_-]{4,})(?:/|\?|#|$)""")
	}
}
