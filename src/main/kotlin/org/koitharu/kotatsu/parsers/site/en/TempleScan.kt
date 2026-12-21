package org.koitharu.kotatsu.parsers.site.en

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.IOException
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import org.jsoup.HttpStatusException
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.SinglePageMangaParser
import org.koitharu.kotatsu.parsers.exception.ParseException
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.util.*
import org.koitharu.kotatsu.parsers.util.json.*
import java.time.Instant
import java.util.*

@MangaSourceParser("TEMPLESCAN", "TempleScan", "en")
internal class TempleScan(context: MangaLoaderContext) :
	SinglePageMangaParser(context, MangaParserSource.TEMPLESCAN) {

	override val configKeyDomain = ConfigKey.Domain("templecomic.com", "templetoons.com")

	private val webViewMutex = Mutex()

	override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
		super.onCreateConfig(keys)
		keys.add(userAgentKey)
		keys.add(ConfigKey.DisableUpdateChecking(defaultValue = true))
	}

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.POPULARITY,
		SortOrder.UPDATED,
		SortOrder.NEWEST,
		SortOrder.ALPHABETICAL,
		SortOrder.ALPHABETICAL_DESC,
	)

	override val filterCapabilities: MangaListFilterCapabilities
		get() = MangaListFilterCapabilities(
			isSearchSupported = true,
		)

	override suspend fun getFilterOptions() = MangaListFilterOptions(
		availableStates = EnumSet.of(
			MangaState.ONGOING,
			MangaState.PAUSED,
			MangaState.FINISHED,
			MangaState.ABANDONED,
		),
	)

	override suspend fun getList(order: SortOrder, filter: MangaListFilter): List<Manga> {
		val query = filter.query?.trim()?.ifEmpty { null }
		if (query != null && query.length == 1) {
			throw ParseException("Search query must be at least 2 characters", "https://$domain/comics")
		}

		val statuses = when {
			query != null -> STATUSES
			filter.states.isNotEmpty() -> filter.states.flatMap { state ->
				when (state) {
					MangaState.ONGOING -> listOf("Ongoing")
					MangaState.PAUSED -> listOf("Hiatus")
					MangaState.FINISHED -> listOf("Completed")
					MangaState.ABANDONED -> listOf("Canceled", "Dropped")
					else -> emptyList()
				}
			}.ifEmpty { STATUSES.take(1) }
			else -> STATUSES.take(1)
		}

		val (orderParam, direction) = when (order) {
			SortOrder.UPDATED -> "update_chapter" to "descendente"
			SortOrder.NEWEST -> "created_at" to "descendente"
			SortOrder.ALPHABETICAL -> "Title" to "ascendente"
			SortOrder.ALPHABETICAL_DESC -> "Title" to "descendente"
			else -> "total_views" to "descendente"
		}

		val args = JSONObject().apply {
			put("statuses", JSONArray(statuses))
			put("order", orderParam)
			put("direction", direction)
			if (query != null) put("query", query)
		}

		val result = evalPage("https://$domain/comics", CATALOG_SCRIPT, args)
		return parseCatalog(result)
	}

	override suspend fun resolveLink(resolver: LinkResolver, link: HttpUrl): Manga? {
		if (link.pathSegments.firstOrNull() != "comic") return null
		val slug = link.pathSegments.getOrNull(1)?.nullIfEmpty() ?: return null
		val url = "/comic/$slug"
		return resolver.resolveManga(this, url = url, id = generateUid(url))
	}

	override suspend fun getDetails(manga: Manga): Manga {
		val url = manga.url.toAbsoluteUrl(domain)
		val result = evalPage(url, SERIES_SCRIPT)
		val html = result.getStringOrNull("html")
			?: throw ParseException("Series page HTML missing", url)
		val doc = Jsoup.parse(html, url)
		return parseDetails(doc, manga)
	}

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
		val url = chapter.url.toAbsoluteUrl(domain)
		val result = evalPage(url, PAGES_SCRIPT)
		val pagesArray = result.optJSONArray("pages") ?: return emptyList()
		return buildList(pagesArray.length()) {
			for (i in 0 until pagesArray.length()) {
				val pageUrl = pagesArray.optString(i)
				if (pageUrl.toHttpUrlOrNull() == null) {
					throw ParseException("Unexpected page url from the site's reader", url)
				}
				add(
					MangaPage(
						id = generateUid(pageUrl),
						url = pageUrl,
						preview = null,
						source = source,
					),
				)
			}
		}
	}

	override fun intercept(chain: Interceptor.Chain): Response {
		val request = chain.request()
		if (request.url.host == domain) {
			return chain.proceed(request)
		}
		return runBlocking { fetchImageViaWebView(request, chain.call()) }
	}

	private suspend fun fetchImageViaWebView(request: Request, call: Call): Response {
		if (call.isCanceled()) throw IOException("Canceled")
		val url = request.url.toString()
		val host = request.url.host
		val script = IMAGE_FETCH_SCRIPT
			.replace("%HOST%", JSONObject.quote(host))
			.replace("%URL%", JSONObject.quote(url))
		val raw = webViewMutex.withLock {
			if (call.isCanceled()) throw IOException("Canceled")
			context.evaluateJs("https://$host/robots.txt", script, IMAGE_TIMEOUT_MS)
		} ?: throw IOException("Timed out loading image via WebView: $url")
		val json = JSONObject(JSONTokener(raw).nextValue() as? String ?: raw)
		json.getStringOrNull("error")?.let { error ->
			throw IOException("WebView image fetch failed ($url): $error")
		}
		val b64 = json.getStringOrNull("b64")
			?: throw IOException("Empty image data from WebView: $url")
		val bytes = context.decodeBase64(b64)
		val mimeType = json.getStringOrNull("type")?.substringBefore(';')?.trim()
			?.ifEmpty { null }
			?: "image/webp"
		return Response.Builder()
			.request(request)
			.protocol(Protocol.HTTP_1_1)
			.code(200)
			.message("OK")
			.body(bytes.toResponseBody(mimeType.toMediaTypeOrNull()))
			.build()
	}

	internal fun parseCatalog(catalog: JSONObject): List<Manga> {
		val baseUrl = "https://$domain"
		val cardsArray = catalog.optJSONArray("cards")
		val cards = buildList {
			if (cardsArray != null) {
				for (i in 0 until cardsArray.length()) {
					val html = cardsArray.optString(i)
					if (html.isBlank()) continue
					Jsoup.parse(html, baseUrl).select("a[href^=/comic/]:has(h2)").forEach { link ->
						cardToManga(link)?.let(::add)
					}
				}
			}
		}.distinctBy { it.url }

		val resultsHtml = catalog.getStringOrNull("results") ?: return cards
		val covers = cards.associate { it.url to it.coverUrl }
		return Jsoup.parse(resultsHtml, baseUrl).select("[role=option][href^=/comic/]").mapNotNull { option ->
			val slug = option.attrAsAbsoluteUrlOrNull("href")?.toHttpUrlOrNull()?.pathSegments?.getOrNull(1)
				?: return@mapNotNull null
			val url = "/comic/$slug"
			val info = option.selectFirst("> span:last-child") ?: return@mapNotNull null
			val title = info.selectFirst("> span")?.textOrNull() ?: return@mapNotNull null
			val metaSpans = info.select("> span:last-child > span")
			val rawGenre = metaSpans.getOrNull(1)?.textOrNull()
			val isAdult = rawGenre?.contains(RATING_REGEX) == true
			val genre = rawGenre?.withoutRating()
			Manga(
				id = generateUid(url),
				title = title,
				altTitles = emptySet(),
				url = url,
				publicUrl = url.toAbsoluteUrl(domain),
				rating = RATING_UNKNOWN,
				contentRating = if (isAdult) ContentRating.ADULT else null,
				coverUrl = covers[url],
				tags = genre?.let {
					setOf(MangaTag(key = it.lowercase(Locale.ROOT), title = it.toTitleCase(Locale.ROOT), source = source))
				}.orEmpty(),
				state = parseStatus(metaSpans.getOrNull(0)?.textOrNull()),
				authors = emptySet(),
				source = source,
			)
		}
	}

	private fun cardToManga(link: Element): Manga? {
		val card = link.parent() ?: return null
		val slug = link.attrAsAbsoluteUrlOrNull("href")?.toHttpUrlOrNull()?.pathSegments?.getOrNull(1)
			?: return null
		val url = "/comic/$slug"
		val title = link.textOrNull() ?: return null
		val rawGenre = card.selectFirst("> span")?.textOrNull()
		val isAdult = rawGenre?.contains(RATING_REGEX) == true
		val genre = rawGenre?.withoutRating()
		return Manga(
			id = generateUid(url),
			title = title,
			altTitles = emptySet(),
			url = url,
			publicUrl = url.toAbsoluteUrl(domain),
			rating = RATING_UNKNOWN,
			contentRating = if (isAdult) ContentRating.ADULT else null,
			coverUrl = card.selectFirst("img")?.src(),
			tags = genre?.let {
				setOf(MangaTag(key = it.lowercase(Locale.ROOT), title = it.toTitleCase(Locale.ROOT), source = source))
			}.orEmpty(),
			state = null,
			authors = emptySet(),
			source = source,
		)
	}

	internal fun parseDetails(doc: Document, manga: Manga): Manga {
		val ld = doc.comicSeriesLd()
		val ldGenres = ld?.optJSONArray("genre")?.let { arr ->
			(0 until arr.length()).mapNotNull { arr.optString(it).takeIf(String::isNotBlank) }
		}.orEmpty()
		val (adultMarkers, genreNames) = ldGenres.partition { it == "+18" }
		val stats = doc.select("ul[aria-label=\"Series stats\"] li")

		val authorsRaw = doc.info("Author") ?: ld?.optJSONObject("author")?.getStringOrNull("name")
		val authors = authorsRaw?.split('|')
			?.map(String::trim)
			?.filter(String::isNotEmpty)
			?.toSet()
			.orEmpty()

		val altTitlesRaw = ld?.getStringOrNull("alternateName") ?: doc.info("Also known as")
		val altTitles = altTitlesRaw?.split('|')
			?.map(String::trim)
			?.filter(String::isNotEmpty)
			?.toSet()
			.orEmpty()

		val tags = genreNames.mapToSet { name ->
			MangaTag(
				key = name.lowercase(Locale.ROOT),
				title = name.toTitleCase(Locale.ROOT),
				source = source,
			)
		}

		val state = stats.firstNotNullOfOrNull { parseStatus(it.textOrNull()) }

		return manga.copy(
			title = doc.selectFirst("#series-title")?.textOrNull() ?: manga.title,
			altTitles = altTitles,
			coverUrl = ld?.getStringOrNull("image") ?: manga.coverUrl,
			authors = authors,
			state = state,
			contentRating = if (adultMarkers.isNotEmpty()) ContentRating.ADULT else manga.contentRating,
			tags = tags,
			description = doc.selectFirst("#series-synopsis-text")?.textOrNull(),
			chapters = parseChapters(doc),
		)
	}

	internal fun parseChapters(doc: Document): List<MangaChapter> {
		return doc.select("a[id^=chapter-link-]").mapChapters(reversed = true) { index, row ->
			if (row.selectFirst("span:matchesOwn(^Premium$)") != null) {
				return@mapChapters null
			}
			val spans = row.select("div:has(> span > time) > span:not(:has(time))")
			val chapterLabel = spans.firstOrNull()?.textOrNull() ?: return@mapChapters null
			val chapterSubtitle = spans.getOrNull(1)?.textOrNull()
			val title = if (chapterSubtitle != null) "$chapterLabel: $chapterSubtitle" else chapterLabel
			val url = row.attrAsRelativeUrl("href")
			val number = CHAPTER_NUMBER_REGEX.find(chapterLabel)?.groupValues?.get(1)?.toFloatOrNull()
				?: (index + 1).toFloat()
			val uploadDate = row.selectFirst("time")?.attrOrNull("datetime")?.let {
				runCatching { Instant.parse(it).toEpochMilli() }.getOrDefault(0L)
			} ?: 0L

			MangaChapter(
				id = generateUid(url),
				title = title,
				number = number,
				volume = 0,
				url = url,
				scanlator = null,
				uploadDate = uploadDate,
				branch = null,
				source = source,
			)
		}
	}

	private suspend fun evalPage(url: String, script: String, args: JSONObject = JSONObject()): JSONObject =
		webViewMutex.withLock {
			val wrapped = "($RUN_SCRIPT)($script, $args)"
			val raw = context.evaluateJs(url, wrapped, BROWSER_TIMEOUT_MS)
				?: throw ParseException("The site did not answer in time", url)
			val json = JSONObject(JSONTokener(raw).nextValue() as? String ?: raw)
			if (json.optBoolean("check")) {
				context.requestCloudflareVerification(this, url)
			}
			val status = json.optInt("status", 0)
			if (status >= 400) {
				throw HttpStatusException("HTTP $status", status, url)
			}
			json.getStringOrNull("error")?.let { error ->
				throw ParseException(error, url)
			}
			json
		}

	private fun Document.info(label: String): String? = select("dl dt")
		.firstOrNull { it.text() == label }
		?.nextElementSibling()
		?.textOrNull()

	private fun Document.comicSeriesLd(): JSONObject? = select("script[type=application/ld+json]")
		.mapNotNull { it.data().toJSONObjectOrNull() }
		.firstOrNull { it.getStringOrNull("@type") == "ComicSeries" }

	private fun parseStatus(status: String?): MangaState? = when (status?.lowercase(Locale.ROOT)) {
		"ongoing" -> MangaState.ONGOING
		"hiatus" -> MangaState.PAUSED
		"completed" -> MangaState.FINISHED
		"canceled", "dropped" -> MangaState.ABANDONED
		else -> null
	}

	private fun String.withoutRating(): String? = replace(RATING_REGEX, " ").trim().ifEmpty { null }

	private companion object {
		const val BROWSER_TIMEOUT_MS = 60_000L
		const val IMAGE_TIMEOUT_MS = 20_000L

		val STATUSES = listOf("Ongoing", "Hiatus", "Completed", "Canceled", "Dropped")
		val RATING_REGEX = Regex("""\s*\+18\s*""")
		val CHAPTER_NUMBER_REGEX = Regex("""(\d+(?:\.\d+)?)""")

		const val IMAGE_FETCH_SCRIPT = """
			(() => {
				if (location.hostname !== %HOST%) return null;
				const xhr = new XMLHttpRequest();
				try {
					xhr.open('GET', %URL%, false);
					xhr.overrideMimeType('text/plain; charset=x-user-defined');
					xhr.send();
					if (xhr.status !== 200) return JSON.stringify({ error: 'HTTP ' + xhr.status });
					const raw = xhr.responseText;
					const len = raw.length;
					const bytes = new Uint8Array(len);
					for (let i = 0; i < len; i++) bytes[i] = raw.charCodeAt(i) & 0xff;
					let bin = '';
					for (let i = 0; i < len; i += 0x8000) {
						bin += String.fromCharCode.apply(null, bytes.subarray(i, i + 0x8000));
					}
					return JSON.stringify({
						type: xhr.getResponseHeader('content-type') || 'image/webp',
						b64: btoa(bin),
					});
				} catch (e) {
					return JSON.stringify({ error: String(e) });
				}
			})()
		"""

		const val RUN_SCRIPT = """
			(script, args) => {
				if (window._cf_chl_opt || location.pathname === '/challenge') {
					window.__tsCheckAt = window.__tsCheckAt || Date.now();
					return Date.now() - window.__tsCheckAt > 8000 ? JSON.stringify({ check: true }) : null;
				}
				const status = performance.getEntriesByType('navigation')[0]?.responseStatus || 200;
				if (status >= 400) return JSON.stringify({ status });
				window.__tsState = window.__tsState || {};
				const res = script(args, window.__tsState);
				return res ? JSON.stringify(res) : null;
			}
		"""

		const val CATALOG_SCRIPT = """
			(args, state) => {
				const selects = Array.from(document.querySelectorAll('select'));
				if (location.pathname !== '/comics' || selects.length === 0) return null;
				if (!selects.every(s => Object.keys(s).some(k => k.startsWith('__reactProps$')))) return null;

				const button = label => Array.from(document.querySelectorAll('button')).find(b => label.test(b.textContent.trim()));
				state.cards = state.cards || [];

				if (state.cards.length < args.statuses.length) {
					let changed = false;
					for (const value of [args.statuses[state.cards.length], args.order, args.direction]) {
						const select = selects.find(s => Array.from(s.options).some(o => o.value === value));
						if (!select) return { error: 'The site no longer has the filter option ' + value };
						if (select.value === value) continue;
						Object.getOwnPropertyDescriptor(HTMLSelectElement.prototype, 'value').set.call(select, value);
						select.dispatchEvent(new Event('change', { bubbles: true }));
						changed = true;
					}
					if (changed || state.loading) return null;

					if (button(/^load more$/i)) {
						state.loading = true;
						const loadMore = () => {
							const next = button(/^load more$/i);
							if (!next) return (state.loading = false);
							next.click();
							requestAnimationFrame(loadMore);
						};
						loadMore();
						return null;
					}
					state.cards.push(document.querySelector('main').outerHTML);
					return null;
				}
				if (!args.query) return { cards: state.cards };

				const input = Array.from(document.querySelectorAll('input[type=search]')).find(i => i.offsetParent);
				if (!input) return null;
				if (!state.typed) {
					input.focus();
					Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value').set.call(input, args.query);
					input.dispatchEvent(new Event('input', { bubbles: true }));
					state.typed = true;
					return null;
				}

				const text = document.body.innerText;
				if (/No results for/.test(text)) return { cards: state.cards, results: '' };
				if (/Search unavailable/.test(text)) return { error: 'The site search is unavailable, try again later' };
				const results = document.querySelector('[role=listbox]');
				if (!results) return null;
				const shown = /Showing (\d+) of (\d+)/.exec(text);
				if (shown && Number(shown[1]) < Number(shown[2])) {
					button(/^show more results$/i)?.click();
					return null;
				}
				return { cards: state.cards, results: results.outerHTML };
			}
		"""

		const val SERIES_SCRIPT = """
			() => (document.readyState === 'complete' && document.getElementById('series-title')
				? { html: document.documentElement.outerHTML }
				: null)
		"""

		const val PAGES_SCRIPT = """
			(_, state) => {
				if (!document.body) return null;
				if (/This chapter is early access/.test(document.body.innerText)) {
					return { error: 'This chapter is early access and needs a subscription' };
				}

				const readImage = image => {
					const box = image.closest('[data-index]');
					if (box && image.src) state.urls[box.dataset.index] = image.src;
				};
				if (!state.urls) {
					state.urls = {};
					new MutationObserver(records => {
						for (const record of records) {
							for (const node of record.addedNodes) {
								if (node.nodeType !== Node.ELEMENT_NODE) continue;
								if (node.tagName === 'IMG') readImage(node);
								node.querySelectorAll('img').forEach(readImage);
							}
							if (record.type === 'attributes') readImage(record.target);
						}
					}).observe(document.documentElement, { childList: true, subtree: true, attributes: true, attributeFilter: ['src'] });
				}
				document.querySelectorAll('[data-index] img').forEach(readImage);

				Array.from(document.querySelectorAll('button')).find(b => b.textContent.trim() === 'Yes, I am an adult')?.click();
				document.documentElement.style.zoom = '0.01';

				const boxes = Array.from(document.querySelectorAll('[data-index]'));
				if (boxes.length === 0) {
					if (document.readyState !== 'complete') return null;
					state.loadedAt = state.loadedAt || Date.now();
					return Date.now() - state.loadedAt > 8000 ? { pages: [] } : null;
				}
				if (!state.scroller) {
					state.scroller = setInterval(() => {
						document.querySelectorAll('[data-index] img').forEach(readImage);
						const next = Array.from(document.querySelectorAll('[data-index]')).find(b => !state.urls[b.dataset.index]);
						if (next) {
							next.scrollIntoView({ block: 'center' });
						} else {
							clearInterval(state.scroller);
						}
					}, 150);
				}
				const missing = boxes.find(box => !state.urls[box.dataset.index]);
				if (!missing) {
					clearInterval(state.scroller);
					return { pages: boxes.map(box => state.urls[box.dataset.index]) };
				}
				missing.scrollIntoView({ block: 'center' });
				return null;
			}
		"""
	}
}
