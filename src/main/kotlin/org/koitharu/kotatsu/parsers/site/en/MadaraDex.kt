package org.koitharu.kotatsu.parsers.site.en

import androidx.collection.LruCache
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.CacheControl
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.json.JSONTokener
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaParserAuthProvider
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.PagedMangaParser
import org.koitharu.kotatsu.parsers.exception.AuthRequiredException
import org.koitharu.kotatsu.parsers.exception.ParseException
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.util.*
import org.koitharu.kotatsu.parsers.util.json.getBooleanOrDefault
import org.koitharu.kotatsu.parsers.util.json.getLongOrDefault
import org.koitharu.kotatsu.parsers.util.json.getStringOrNull
import org.koitharu.kotatsu.parsers.util.suspendlazy.suspendLazy
import java.io.IOException
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.EnumSet
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

@MangaSourceParser("MADARADEX", "MadaraDex", "en", ContentType.HENTAI)
internal class MadaraDex(context: MangaLoaderContext) :
	PagedMangaParser(context, MangaParserSource.MADARADEX, 24),
	MangaParserAuthProvider {

	override val configKeyDomain = ConfigKey.Domain("madaradex.org")

	private val keys = KeyPairGenerator.getInstance("EC").apply {
		initialize(ECGenParameterSpec("secp256r1"))
	}.generateKeyPair()
	private val secureRandom = SecureRandom()
	private val grants = LruCache<String, Grant>(8)
	private val grantLock = Mutex()
	private val failures = LruCache<String, Failure>(8)
	private val availableTags = suspendLazy(initializer = ::fetchAvailableTags)

	init {
		context.cookieJar.insertCookies(domain, "wpmanga-adault=1", "mdxr_age_v1=1")
	}

	override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
		super.onCreateConfig(keys)
		keys.add(userAgentKey)
	}

	override fun getRequestHeaders() = super.getRequestHeaders().newBuilder()
		.set("Referer", "https://$domain/")
		.build()

	override val authUrl: String
		get() = "https://$domain"

	override suspend fun isAuthorized(): Boolean {
		return context.cookieJar.getCookies(domain).any {
			it.name.contains("cm_uaid")
		}
	}

	override suspend fun getUsername(): String {
		val body = webClient.httpGet("https://$domain/").parseHtml().body()
		return body.selectFirst(".c-user_name")?.textOrNull()
			?: run {
				throw if (body.selectFirst("#loginform") != null) {
					AuthRequiredException(source)
				} else {
					body.parseFailed("Cannot find username")
				}
			}
	}

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.UPDATED,
		SortOrder.NEWEST,
		SortOrder.NEWEST_ASC,
		SortOrder.POPULARITY,
		SortOrder.POPULARITY_TODAY,
		SortOrder.POPULARITY_WEEK,
		SortOrder.POPULARITY_MONTH,
		SortOrder.RATING,
		SortOrder.ALPHABETICAL,
		SortOrder.ALPHABETICAL_DESC,
	)

	override val filterCapabilities: MangaListFilterCapabilities
		get() = MangaListFilterCapabilities(
			isMultipleTagsSupported = true,
			isTagsExclusionSupported = true,
			isSearchSupported = true,
			isSearchWithFiltersSupported = true,
			isYearRangeSupported = true,
			isAuthorSearchSupported = true,
		)

	override suspend fun getFilterOptions() = MangaListFilterOptions(
		availableTags = availableTags.get(),
		availableStates = EnumSet.of(
			MangaState.ONGOING,
			MangaState.FINISHED,
			MangaState.PAUSED,
			MangaState.ABANDONED,
		),
		availableContentRating = EnumSet.of(ContentRating.SAFE, ContentRating.ADULT),
		availableContentTypes = EnumSet.of(
			ContentType.MANGA,
			ContentType.MANHWA,
			ContentType.MANHUA,
			ContentType.OTHER,
		),
	)

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		val url = urlBuilder()
			.addPathSegment("all")
			.addPathSegment("")
			.addQueryParameter("mdxr_index", "1")
			.apply {
				if (page > 1) {
					addQueryParameter("mdxr_page", page.toString())
				}
				if (!filter.query.isNullOrBlank()) {
					addQueryParameter("q", filter.query)
				}
				if (!filter.author.isNullOrBlank()) {
					addQueryParameter("author_q", filter.author)
				}
				addQueryParameter(
					"order",
					when (order) {
						SortOrder.UPDATED -> "latest"
						SortOrder.NEWEST -> "new"
						SortOrder.NEWEST_ASC -> "oldest"
						SortOrder.POPULARITY -> "views"
						SortOrder.POPULARITY_TODAY -> "popular_day"
						SortOrder.POPULARITY_WEEK -> "popular"
						SortOrder.POPULARITY_MONTH -> "popular_month"
						SortOrder.RATING -> "rating"
						SortOrder.ALPHABETICAL -> "az"
						SortOrder.ALPHABETICAL_DESC -> "za"
						else -> "latest"
					},
				)
				filter.types.oneOrThrowIfMany()?.let { type ->
					val typeParam = when (type) {
						ContentType.MANGA -> "Manga"
						ContentType.MANHWA -> "Manhwa"
						ContentType.MANHUA -> "Manhua"
						ContentType.OTHER -> "Other"
						else -> null
					}
					if (typeParam != null) {
						addQueryParameter("type", typeParam)
					}
				}
				filter.states.oneOrThrowIfMany()?.let { state ->
					val statusParam = when (state) {
						MangaState.ONGOING -> "on-going"
						MangaState.FINISHED -> "end"
						MangaState.PAUSED -> "on-hold"
						MangaState.ABANDONED -> "canceled"
						else -> null
					}
					if (statusParam != null) {
						addQueryParameter("status", statusParam)
					}
				}
				filter.contentRating.oneOrThrowIfMany()?.let { rating ->
					when (rating) {
						ContentRating.SAFE -> addQueryParameter("nsfw", "exclude")
						ContentRating.ADULT -> addQueryParameter("nsfw", "only")
						else -> Unit
					}
				}
				if (filter.yearFrom != YEAR_UNKNOWN) {
					addQueryParameter("year_min", filter.yearFrom.toString())
				}
				if (filter.yearTo != YEAR_UNKNOWN) {
					addQueryParameter("year_max", filter.yearTo.toString())
				}
				filter.tags.forEach { tag ->
					addQueryParameter("genre_state[${tag.key}]", "include")
				}
				filter.tagsExclude.forEach { tag ->
					addQueryParameter("genre_state[${tag.key}]", "exclude")
				}
			}
			.build()

		return parseMangaList(webClient.httpGet(url).parseHtml())
	}

	private fun parseMangaList(doc: Document): List<Manga> {
		return doc.select("article.mdxr-card").mapNotNull { card ->
			val link = card.selectFirst("h3 a") ?: return@mapNotNull null
			val href = link.attrAsRelativeUrlOrNull("href") ?: return@mapNotNull null
			val title = link.textOrNull() ?: link.attrOrNull("title") ?: return@mapNotNull null
			val statusAttr = card.selectFirst("[data-series-status]")?.attrOrNull("data-series-status")
			val authors = card.select(".mdxr-credit dd a").mapNotNullToSet { it.textOrNull() }
			val rating = parseRating(card.selectFirst(".mdxr-card-rating")?.textOrNull())
			Manga(
				id = generateUid(href),
				url = href,
				publicUrl = href.toAbsoluteUrl(domain),
				coverUrl = card.selectFirst("img")?.src(),
				title = title,
				altTitles = emptySet(),
				rating = rating,
				tags = emptySet(),
				authors = authors,
				state = parseStatus(statusAttr),
				source = source,
				contentRating = when (card.attr("data-nsfw")) {
					"true" -> ContentRating.ADULT
					"false" -> ContentRating.SAFE
					else -> if (isNsfwSource) ContentRating.ADULT else ContentRating.SAFE
				},
			)
		}
	}

	private suspend fun fetchAvailableTags(): Set<MangaTag> {
		val doc = webClient.httpGet("https://$domain/all/").parseHtml()
		return doc.select("div.mdxr-genre-control").mapNotNullToSet { div ->
			val key = div.selectFirst("button[data-genre]")?.attrOrNull("data-genre")
				?: return@mapNotNullToSet null
			val title = div.selectFirst("label[data-genre-fallback]")?.ownText()?.trim()
				?.toTitleCase(sourceLocale)
				?: return@mapNotNullToSet null
			MangaTag(
				key = key,
				title = title,
				source = source,
			)
		}
	}

	override suspend fun getDetails(manga: Manga): Manga {
		val fullUrl = manga.url.toAbsoluteUrl(domain)
		val doc = webClient.httpGet(fullUrl).parseHtml()
		val href = doc.selectFirst("head link[rel='canonical']")?.attrAsRelativeUrlOrNull("href")
			?: manga.url
		val title = doc.selectFirst("#mdxr-series-title")?.textOrNull() ?: manga.title
		val coverUrl = doc.selectFirst(".mdxr-series-cover img")?.src() ?: manga.coverUrl
		val description = doc.selectFirst("#mdxr-summary-text")?.html() ?: manga.description
		val authors = doc.select("[data-detail-field='author'] a, [data-detail-field='artist'] a")
			.mapNotNullToSet { it.textOrNull() }
			.ifEmpty { manga.authors }
		val statusAttr = doc.selectFirst("[data-detail-field='status'] [data-series-status]")
			?.attrOrNull("data-series-status")
			?: doc.selectFirst("[data-detail-field='status']")?.textOrNull()
		val altTitles = doc.select("[data-alternative-titles] bdi, [data-alternative-preview] bdi")
			.mapNotNullToSet { it.textOrNull() }
		val rating = parseRating(
			doc.selectFirst("[data-rating-value]")?.attrOrNull("data-rating-value")
				?: doc.selectFirst("[data-rating-average]")?.textOrNull(),
		).takeIf { it != RATING_UNKNOWN } ?: manga.rating
		val cachedTagsByTitle = availableTags.peek()?.associateBy { it.title.lowercase(Locale.ROOT) }.orEmpty()
		val tags = doc.select("[data-term-group='genres'] a.mdxr-detail-term")
			.mapNotNullToSet { a ->
				val tagTitle = a.textOrNull()?.toTitleCase(sourceLocale) ?: return@mapNotNullToSet null
				cachedTagsByTitle[tagTitle.lowercase(Locale.ROOT)] ?: run {
					val key = a.attrOrNull("href")?.removeSuffix("/")?.substringAfterLast('/')
						?.takeIf { it.isNotBlank() } ?: return@mapNotNullToSet null
					MangaTag(key = key, title = tagTitle, source = source)
				}
			}
		val chapters = getChapters(doc)

		return manga.copy(
			title = title,
			url = manga.url,
			publicUrl = href.toAbsoluteUrl(domain),
			coverUrl = coverUrl,
			rating = rating,
			description = description,
			authors = authors,
			altTitles = altTitles,
			tags = tags,
			state = parseStatus(statusAttr),
			chapters = chapters,
			contentRating = manga.contentRating
				?: if (isNsfwSource) ContentRating.ADULT else ContentRating.SAFE,
		)
	}

	private suspend fun getChapters(doc: Document): List<MangaChapter> {
		val allElements = ArrayList<Element>()
		var currentDoc = doc
		val visitedPages = HashSet<String>()
		while (true) {
			allElements.addAll(currentDoc.select("li.wp-manga-chapter"))
			val nextHref = currentDoc.selectFirst("a[rel=next][href*=mdxr_chapter_page]")
				?.attrAsAbsoluteUrlOrNull("href")
				?: break
			if (!visitedPages.add(nextHref)) break
			currentDoc = webClient.httpGet(nextHref).parseHtml()
		}

		return allElements.mapChapters(reversed = true) { i, li ->
			val a = li.selectFirstOrThrow("a")
			val href = a.attrAsRelativeUrl("href")
			val nameEl = li.selectFirst(".mdxr-chapter-name")
			val name = nameEl?.textOrNull() ?: a.textOrNull()
			val number = nameEl?.attrOrNull("data-chapter-number")?.toFloatOrNull() ?: (i + 1f)
			val uploadDate = nameEl?.attrOrNull("data-chapter-release")?.toLongOrNull()?.times(1000L) ?: 0L
			MangaChapter(
				id = generateUid(href),
				title = name,
				number = number,
				volume = 0,
				url = href,
				uploadDate = uploadDate,
				source = source,
				scanlator = null,
				branch = null,
			)
		}
	}

	private fun parseRating(raw: String?): Float {
		val value = raw?.trim()?.toFloatOrNull() ?: return RATING_UNKNOWN
		return if (value > 0f) (value / 5f).coerceIn(0f, 1f) else RATING_UNKNOWN
	}

	private fun parseStatus(raw: String?): MangaState? = when (raw?.lowercase(Locale.ROOT)?.trim()) {
		"on-going", "ongoing" -> MangaState.ONGOING
		"end", "completed", "complete", "finished" -> MangaState.FINISHED
		"on-hold", "on hold", "hiatus" -> MangaState.PAUSED
		"canceled", "cancelled", "dropped" -> MangaState.ABANDONED
		else -> null
	}

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
		val fullUrl = chapter.url.toAbsoluteUrl(domain)
		val doc = loadChapterDocument(fullUrl)
		val chapterUrl = doc.location().ifBlank { fullUrl }

		// Images are fetched via ECDSA-signed grant + AES-256-GCM cipher
		val claim = doc.selectFirst("img[data-mdx-chapter-claim]")?.attrOrNull("data-mdx-chapter-claim")
		if (claim != null) {
			val pageCount = authorize(doc, chapterUrl)
			val chapterPath = chapterUrl.toRelativeUrl(domain)
			return List(pageCount) { index ->
				MangaPage(
					id = generateUid("$chapterPath#$index"),
					url = buildPageUrl(chapterUrl, index),
					preview = null,
					source = source,
				)
			}
		}

		// Fallback for unprotected pages if any
		val images = doc.select("div.page-break img")
		if (images.isEmpty()) {
			throw ParseException("No images found, try to log in", fullUrl)
		}

		return images.mapNotNull { img ->
			val rawUrl = img.attr("data-src").ifBlank { img.attr("src") }.trim()
			if (rawUrl.isEmpty()) {
				return@mapNotNull null
			}
			val cleanUrl = rawUrl.toRelativeUrl(domain).substringBefore('#')
			MangaPage(
				id = generateUid(cleanUrl),
				url = cleanUrl,
				preview = null,
				source = source,
			)
		}
	}

	private fun buildPageUrl(chapterUrl: String, index: Int): String = chapterUrl.toHttpUrl().newBuilder()
		.host(PAGE_HOST)
		.setQueryParameter(PAGE_INDEX_PARAM, index.toString())
		.build()
		.toString()

	private suspend fun authorize(doc: Document, chapterUrl: String): Int = grantLock.withLock {
		authorizeLocked(doc, chapterUrl).also { failures.remove(chapterUrl) }.pages.size
	}

	private suspend fun getGrant(chapterUrl: String, rejected: Grant? = null): Grant = grantLock.withLock {
		grants[chapterUrl]?.takeIf { it !== rejected && !it.expired }?.let { return it }

		// A failed/cancelled check fails the chapter's other pages briefly instead of asking again for each
		failures[chapterUrl]?.takeIf { it.at.elapsedNow() < FAILURE_COOLDOWN }?.let { throw it.error }

		try {
			val doc = loadChapterDocument(chapterUrl)
			authorizeLocked(doc, chapterUrl).also { failures.remove(chapterUrl) }
		} catch (e: CancellationException) {
			throw e
		} catch (e: Exception) {
			failures.put(chapterUrl, Failure(chapterUrl, TimeSource.Monotonic.markNow(), e))
			throw e
		}
	}

	private suspend fun authorizeLocked(doc: Document, chapterUrl: String): Grant {
		val configJson = parseProtectionConfigJson(doc)
		val refreshPath = configJson?.getStringOrNull("refreshUrl") ?: DEFAULT_REFRESH_PATH
		val imagePrefix = configJson?.getStringOrNull("imagePrefix") ?: DEFAULT_IMAGE_PREFIX
		val siteKey = configJson?.getStringOrNull("siteKey").orEmpty()
		val action = configJson?.getStringOrNull("action").orEmpty()
		val scheme = configJson?.opt("scheme")?.toString().orEmpty()
		val claim = doc.selectFirst("img[data-mdx-chapter-claim]")?.attrOrNull("data-mdx-chapter-claim")
			?: throw ParseException("Missing chapter claim", chapterUrl)
		val chapterHttpUrl = chapterUrl.toHttpUrl()
		val origin = "${chapterHttpUrl.scheme}://${chapterHttpUrl.host}"
		val refreshUrl = chapterHttpUrl.resolve(refreshPath)
			?: "https://$domain$DEFAULT_REFRESH_PATH".toHttpUrl()
		// The claim and the reader key are posted here: never to another origin
		if (refreshUrl.scheme != "https" || refreshUrl.host != chapterHttpUrl.host) {
			throw ParseException("Unexpected chapter refresh URL", chapterUrl)
		}
		val publicKey = base64UrlEncode(keys.public.encoded)

		suspend fun access(step: String, vararg fields: Pair<String, String>): JSONObject {
			val formBody = FormBody.Builder()
				.add("chapter_claim", claim)
				.add("reader_public_key", publicKey)
				.add("reader_step", step)
				.apply { fields.forEach { (name, value) -> add(name, value) } }
				.build()

			val request = Request.Builder()
				.url(refreshUrl)
				.post(formBody)
				.tag(MangaSource::class.java, source)
				.headers(getRequestHeaders())
				.header("Origin", origin)
				.header("Referer", chapterUrl)
				.header("Accept", "*/*")
				.header("Sec-Fetch-Dest", "empty")
				.header("Sec-Fetch-Mode", "same-origin")
				.header("Sec-Fetch-Site", "same-origin")
				.build()

			return context.httpClient.newCall(request).await().use { response ->
				val isJson = response.body.contentType()?.subtype == "json"
				// A refused grant comes as a JSON 403
				if (!response.isSuccessful && (response.code != 403 || !isJson)) {
					if (response.code == 403) {
						context.requestCloudflareVerification(this, chapterUrl)
					}
					throw IOException("Failed to obtain chapter image grant (HTTP ${response.code})")
				}
				val bodyText = response.body.string()
				runCatchingCancellable { JSONObject(bodyText) }.getOrNull()
					?: throw ParseException("Invalid chapter grant response", chapterUrl)
			}
		}

		// A refused proof gets one fresh challenge, as the site's reader does
		repeat(2) { attempt ->
			val begin = access("challenge", "manual_verification" to if (attempt > 0) "1" else "0")
				.optJSONObject("data")
			val challenge = begin?.getStringOrNull("challenge")?.takeIf { it.isNotBlank() }
				?: throw IOException(ERROR_ACCESS_REFUSED)
			val signature = sign(CHALLENGE_LABEL, origin, claim, challenge)
			val token = if (begin.getBooleanOrDefault("turnstileRequired", false)) {
				val cData = base64UrlEncode(
					MessageDigest.getInstance("SHA-256").digest(signature.toByteArray(Charsets.UTF_8)),
				)
				val solved = if (siteKey.isNotBlank()) {
					solveTurnstile(chapterUrl, siteKey, action, cData)
				} else {
					null
				}
				solved ?: context.requestCloudflareVerification(this, chapterUrl)
			} else {
				""
			}

			val result = access(
				"grant",
				"chapter_challenge" to challenge,
				"reader_signature" to signature,
				"cf-turnstile-response" to token,
			)
			val rawData = result.optJSONObject("data")
			if (rawData?.getBooleanOrDefault("retryChallenge", false) == true && attempt == 0) {
				return@repeat
			}
			val schemeMatches = scheme.isBlank() || rawData?.opt("scheme")?.toString() == scheme
			val data = rawData?.takeIf { result.getBooleanOrDefault("success", false) && schemeMatches }
				?: throw IOException(ERROR_ACCESS_REFUSED)
			val grantToken = data.getStringOrNull("grant")
				?: throw ParseException("Missing grant token", chapterUrl)
			val grantId = grantToken.split('.').getOrNull(1)?.takeIf { it.isNotBlank() }
				?: throw ParseException("Invalid grant format", chapterUrl)
			val serverTime = data.getLongOrDefault("serverTime", 0L)
			val expiresAt = data.getLongOrDefault("expiresAt", 0L)
			val pagesArray = data.optJSONArray("pages")
				?: throw ParseException("Missing pages manifest", chapterUrl)

			val pages = ArrayList<Pair<String, String>>(pagesArray.length())
			for (i in 0 until pagesArray.length()) {
				val item = pagesArray.optJSONArray(i) ?: continue
				if (item.length() < 2) continue
				val path = item.optString(0)
				val ticket = item.optString(1)
				if (path.isNotBlank() && ticket.isNotBlank()) {
					pages.add(path to ticket)
				}
			}
			if (pages.isEmpty()) {
				throw ParseException("No images in chapter manifest", chapterUrl)
			}

			val cipherObj = data.optJSONObject("cipher")
			val cipherRevision = cipherObj?.getStringOrNull("revision")?.takeIf { it.isNotBlank() }
			val cipherRevisionProof = cipherObj?.getStringOrNull("revisionProof")?.takeIf { it.isNotBlank() }
			val cipherTicketsArr = cipherObj?.optJSONArray("tickets")
			val cipherTickets = if (cipherRevision != null && cipherRevisionProof != null &&
				cipherTicketsArr != null && cipherTicketsArr.length() == pages.size
			) {
				List(cipherTicketsArr.length()) { idx -> cipherTicketsArr.optString(idx) }
					.takeIf { tickets -> tickets.all { it.isNotBlank() } }
			} else {
				null
			}

			return Grant(
				chapterUrl = chapterUrl,
				imagePrefix = imagePrefix,
				token = grantToken,
				id = grantId,
				serverTime = serverTime,
				expiresAt = expiresAt,
				pages = pages,
				cipherRevision = cipherRevision.takeIf { cipherTickets != null },
				cipherRevisionProof = cipherRevisionProof.takeIf { cipherTickets != null },
				cipherTickets = cipherTickets,
			).also { grants.put(chapterUrl, it) }
		}
		throw IOException(ERROR_ACCESS_REFUSED)
	}

	private fun parseProtectionConfigJson(doc: Document): JSONObject? {
		val scriptData = doc.selectFirst("script:containsData(mdxImageProtection)")?.data() ?: return null
		val start = scriptData.indexOf('{')
		val end = scriptData.lastIndexOf('}')
		if (start !in 0 until end) return null
		return runCatching { JSONObject(scriptData.substring(start, end + 1)) }.getOrNull()
	}

	private suspend fun solveTurnstile(
		chapterUrl: String,
		siteKey: String,
		action: String,
		cData: String,
	): String? {
		val script = """
			(function() {
				if (window.__mdxTurnstileToken) return window.__mdxTurnstileToken;
				if (window.__mdxTurnstileError) return '$TURNSTILE_ERROR_SENTINEL';
				if (!document.body) return null;
				if (!window.__mdxTurnstileRender) {
					window.__mdxTurnstileRender = function() {
						if (!window.turnstile || window.__mdxTurnstileRendered) return;
						window.__mdxTurnstileRendered = true;
						var host = document.createElement('div');
						host.style.position = 'fixed';
						host.style.left = '-9999px';
						document.body.appendChild(host);
						try {
							window.turnstile.render(host, {
								sitekey: ${JSONObject.quote(siteKey)},
								action: ${JSONObject.quote(action)},
								cData: ${JSONObject.quote(cData)},
								callback: function(token) { window.__mdxTurnstileToken = token; },
								'error-callback': function() { window.__mdxTurnstileError = true; }
							});
						} catch (e) {
							window.__mdxTurnstileError = true;
						}
					};
				}
				if (window.turnstile) {
					window.__mdxTurnstileRender();
				} else if (!window.__mdxTurnstileScriptInjected) {
					window.__mdxTurnstileScriptInjected = true;
					window.__mdxTurnstileOnload = window.__mdxTurnstileRender;
					if (!document.querySelector('script[src*="challenges.cloudflare.com/turnstile"]')) {
						var s = document.createElement('script');
						s.src = 'https://challenges.cloudflare.com/turnstile/v0/api.js?render=explicit&onload=__mdxTurnstileOnload';
						s.async = true;
						s.defer = true;
						(document.head || document.documentElement).appendChild(s);
					}
				}
				return null;
			})()
		""".trimIndent()

		val raw = runCatchingCancellable {
			context.evaluateJs(chapterUrl, script, TURNSTILE_TIMEOUT_MS)
		}.getOrNull() ?: return null

		val unwrapped = (runCatchingCancellable { JSONTokener(raw).nextValue() as? String }.getOrNull() ?: raw).trim()
		return unwrapped.takeIf { it.isNotEmpty() && it != TURNSTILE_ERROR_SENTINEL }
	}

	override fun intercept(chain: Interceptor.Chain): Response {
		val request = chain.request()
		if (request.url.host != PAGE_HOST) {
			return super.intercept(chain)
		}
		val index = request.url.queryParameter(PAGE_INDEX_PARAM)?.toIntOrNull()
			?: return super.intercept(chain)
		val chapterUrl = request.url.newBuilder()
			.host(domain)
			.removeAllQueryParameters(PAGE_INDEX_PARAM)
			.build()
			.toString()

		return try {
			runBlocking { fetchPage(chapterUrl, index) }
		} catch (e: IOException) {
			throw e
		} catch (e: Exception) {
			throw IOException(e.message, e)
		}
	}

	private suspend fun fetchPage(chapterUrl: String, index: Int): Response {
		val grant = getGrant(chapterUrl)
		return grant.fetchPage(index)
			?: getGrant(chapterUrl, rejected = grant).fetchPage(index)
			?: throw IOException(ERROR_ACCESS_REFUSED)
	}

	private suspend fun Grant.fetchPage(index: Int): Response? = coroutineScope {
		val (path, ticket) = pages.getOrNull(index)
			?: throw IOException("Page index $index out of bounds (${pages.size})")
		val imageUrl = "https://$domain".toHttpUrl().resolve(path)
			?: throw IOException("Invalid image path: $path")
		// The grant and its proofs are sent with the image requests: only to the parser's own host
		if (imageUrl.scheme != "https" || imageUrl.host != domain) {
			throw IOException("Unexpected image host: ${imageUrl.host}")
		}

		val revision = cipherRevision
		val revisionProof = cipherRevisionProof
		val tickets = cipherTickets
		if (revision == null || revisionProof == null || tickets == null) {
			val proof = signProof(PROOF_LABEL_DIRECT, path, ticket, asset = null)
			val directRequest = Request.Builder()
				.url(imageUrl)
				.get()
				.tag(MangaSource::class.java, source)
				.headers(getRequestHeaders())
				.header("X-MDX-Reader-Grant", token)
				.header("X-MDX-Reader-Proof", proof)
				.header("Referer", chapterUrl)
				.header("Sec-Fetch-Dest", "empty")
				.header("Sec-Fetch-Mode", "same-origin")
				.header("Sec-Fetch-Site", "same-origin")
				.build()
			val response = context.httpClient.newCall(directRequest).await()
			if (!response.isSuccessful) {
				val code = response.code
				response.close()
				if (code == 403) return@coroutineScope null
				throw IOException("Failed to fetch image (HTTP $code)")
			}
			return@coroutineScope response
		}

		val asset = "$revision.${tickets[index]}"
		val cipherUrl = imageUrl.newBuilder()
			.encodedPath(CIPHER_PREFIX + path.removePrefix(imagePrefix))
			.addQueryParameter("mdx_asset", asset)
			.build()

		val encryptedRequest = Request.Builder()
			.url(cipherUrl)
			.get()
			.tag(MangaSource::class.java, source)
			.headers(getRequestHeaders())
			.header("Referer", chapterUrl)
			.header("Sec-Fetch-Dest", "empty")
			.header("Sec-Fetch-Mode", "same-origin")
			.header("Sec-Fetch-Site", "same-origin")
			.build()

		val proof = signProof(PROOF_LABEL_CIPHER, path, ticket, asset)
		val keyRequest = Request.Builder()
			.url(imageUrl)
			.post(EMPTY_BODY)
			.tag(MangaSource::class.java, source)
			.headers(getRequestHeaders())
			.header("X-MDX-Reader-Grant", token)
			.header("X-MDX-Reader-Proof", proof)
			.header("X-MDX-Cipher-Asset", asset)
			.header("X-MDX-Cipher-Revision", revisionProof)
			.header("Origin", "https://$domain")
			.header("Referer", chapterUrl)
			.header("Sec-Fetch-Dest", "empty")
			.header("Sec-Fetch-Mode", "same-origin")
			.header("Sec-Fetch-Site", "same-origin")
			.build()

		val encryptedDeferred = async { context.httpClient.newCall(encryptedRequest).await() }
		val keyResponse = try {
			context.httpClient.newCall(keyRequest).await()
		} catch (e: Throwable) {
			encryptedDeferred.cancel()
			runCatching { encryptedDeferred.await().close() }
			throw e
		}
		val encryptedResponse = try {
			encryptedDeferred.await()
		} catch (e: Throwable) {
			keyResponse.close()
			throw e
		}

		val failed = listOf(keyResponse, encryptedResponse).firstOrNull { !it.isSuccessful }
		if (failed != null) {
			val code = failed.code
			keyResponse.close()
			encryptedResponse.close()
			if (code == 403) return@coroutineScope null
			throw IOException("Failed to fetch encrypted image (HTTP $code)")
		}

		val rawKey = try {
			keyResponse.use { Base64.getDecoder().decode(it.body.string().trim()) }
		} catch (e: Throwable) {
			encryptedResponse.close()
			throw e
		}
		if (rawKey.size != 32) {
			encryptedResponse.close()
			throw IOException("Unexpected cipher key length: ${rawKey.size}")
		}

		val encryptedBytes = encryptedResponse.use { it.body.bytes() }
		if (encryptedBytes.size <= IV_SIZE + 17) {
			throw IOException("Invalid encrypted image payload (${encryptedBytes.size} bytes)")
		}

		val cipher = Cipher.getInstance("AES/GCM/NoPadding")
		cipher.init(
			Cipher.DECRYPT_MODE,
			SecretKeySpec(rawKey, "AES"),
			GCMParameterSpec(128, encryptedBytes, 0, IV_SIZE),
		)
		val plain = cipher.doFinal(encryptedBytes, IV_SIZE, encryptedBytes.size - IV_SIZE)
		val mimeType = CIPHER_TYPES.getOrNull(plain.firstOrNull()?.toInt()?.and(0xFF) ?: 0)
			?: throw IOException("Unknown decrypted image MIME index")
		val imageBytes = plain.copyOfRange(1, plain.size)

		encryptedResponse.newBuilder()
			.body(imageBytes.toResponseBody(mimeType.toMediaType()))
			.header("Content-Type", mimeType)
			.header("Content-Length", imageBytes.size.toString())
			.build()
	}

	// timestamp.nonce.ticket.signature, signed over label|grantId|timestamp|nonce|path[|asset]
	private fun Grant.signProof(label: String, path: String, ticket: String, asset: String?): String {
		val timestamp = now.toString()
		val nonceBytes = ByteArray(12).also(secureRandom::nextBytes)
		val nonce = nonceBytes.joinToString("") { "%02x".format(Locale.ROOT, it) }
		val signature = if (asset != null) {
			sign(label, id, timestamp, nonce, path, asset)
		} else {
			sign(label, id, timestamp, nonce, path)
		}
		return "$timestamp.$nonce.$ticket.$signature"
	}

	private fun sign(vararg parts: Any): String {
		val payload = parts.joinToString("|")
		val signature = Signature.getInstance("SHA256withECDSA").apply {
			initSign(keys.private)
			update(payload.toByteArray(Charsets.UTF_8))
		}.sign()
		return base64UrlEncode(signature)
	}

	private fun base64UrlEncode(bytes: ByteArray): String =
		Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

	private suspend fun loadChapterDocument(url: String): Document {
		val doc = fetchChapterDocument(url)
		if (doc != null && !isCloudflareDocument(doc)) {
			return doc
		}
		context.requestCloudflareVerification(this, url)
	}

	private suspend fun fetchChapterDocument(url: String): Document? {
		val request = Request.Builder()
			.url(url)
			.get()
			.cacheControl(CacheControl.FORCE_NETWORK)
			.tag(MangaSource::class.java, source)
			.headers(getRequestHeaders())
			.build()
		val response = runCatchingCancellable { context.httpClient.newCall(request).await() }
			.getOrElse { return null }
		return response.use { res ->
			if (!res.isSuccessful) {
				// Only a block page is worth a browser check: an ordinary HTTP error is just an error
				if (res.code != 403 && res.code != 503) throw IOException("Failed to load chapter (HTTP ${res.code})")
				return@use null
			}
			runCatchingCancellable { res.parseHtml() }.getOrNull()
		}
	}

	private fun isCloudflareDocument(doc: Document): Boolean {
		val title = doc.title().lowercase(Locale.ROOT)
		val hasBlockedTitle = title.contains("access denied")
		val hasActiveChallengeForm = doc.selectFirst("""form[action*="__cf_chl"]""") != null
		val hasChallengeScript = doc.selectFirst("""script[src*="challenge-platform"]""") != null
		return hasBlockedTitle || hasActiveChallengeForm || hasChallengeScript
	}

	private class Grant(
		val chapterUrl: String,
		val imagePrefix: String,
		val token: String,
		val id: String,
		private val serverTime: Long,
		private val expiresAt: Long,
		val pages: List<Pair<String, String>>,
		val cipherRevision: String?,
		val cipherRevisionProof: String?,
		val cipherTickets: List<String>?,
	) {
		private val received = TimeSource.Monotonic.markNow()
		val now: Long
			get() = serverTime + received.elapsedNow().inWholeSeconds
		val expired: Boolean
			get() = expiresAt > 0L && now >= expiresAt - 10
	}

	private class Failure(
		val chapterUrl: String,
		val at: TimeSource.Monotonic.ValueTimeMark,
		val error: Exception,
	)

	private companion object {
		const val PAGE_HOST = "madaradex.invalid"
		const val PAGE_INDEX_PARAM = "mdx_page"
		const val DEFAULT_REFRESH_PATH = "/mdx-reader-access/"
		const val DEFAULT_IMAGE_PREFIX = "/mdx-reader-image/"
		const val CIPHER_PREFIX = "/mdx-reader-cipher/v1/"
		const val PROOF_LABEL_CIPHER = "reader-cipher-key-v1"
		const val PROOF_LABEL_DIRECT = "reader-image-v1"
		const val CHALLENGE_LABEL = "reader-document-challenge-v1"
		const val IV_SIZE = 12
		const val TURNSTILE_TIMEOUT_MS = 25_000L
		const val TURNSTILE_ERROR_SENTINEL = "__MDX_TURNSTILE_ERR__"
		const val ERROR_ACCESS_REFUSED = "Chapter access refused, retry"
		val FAILURE_COOLDOWN = 10.seconds
		val EMPTY_BODY = ByteArray(0).toRequestBody(null)
		val CIPHER_TYPES = arrayOf(null, "image/avif", "image/gif", "image/jpeg", "image/png", "image/webp")
	}
}
