package org.koitharu.kotatsu.parsers.site.ru.rulib

import androidx.collection.*
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.HttpStatusException
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaParserAuthProvider
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.PagedMangaParser
import org.koitharu.kotatsu.parsers.exception.AuthRequiredException
import org.koitharu.kotatsu.parsers.exception.ContentUnavailableException
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.network.UserAgents
import org.koitharu.kotatsu.parsers.util.*
import org.koitharu.kotatsu.parsers.util.json.*
import org.koitharu.kotatsu.parsers.util.suspendlazy.suspendLazy
import java.net.HttpURLConnection
import java.text.SimpleDateFormat
import java.util.*

internal abstract class LibSocialParser(
	context: MangaLoaderContext,
	source: MangaParserSource,
	protected val siteId: Int,
	siteDomains: Array<String>,
) : PagedMangaParser(context, source, pageSize = 60), MangaParserAuthProvider {

	protected val apiHost = "api.cdnlibs.org"

	override val userAgentKey = ConfigKey.UserAgent(UserAgents.CHROME_MOBILE)

	override val authUrl: String
		get() = "https://$domain/ru/front/auth"

	override suspend fun isAuthorized(): Boolean {
		val token = getAuthData()?.optJSONObject("token")?.getStringOrNull("access_token")
		return !token.isNullOrEmpty()
	}

	override suspend fun getUsername(): String = getAuthData()
		?.getJSONObject("auth")
		?.getString("username")
		?: throw AuthRequiredException(source)

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.UPDATED,
		SortOrder.POPULARITY,
		SortOrder.RATING,
		SortOrder.NEWEST,
		SortOrder.ALPHABETICAL,
		SortOrder.ALPHABETICAL_DESC,
	)

	final override val configKeyDomain = ConfigKey.Domain(*siteDomains)

	override val filterCapabilities: MangaListFilterCapabilities
		get() = MangaListFilterCapabilities(
			isMultipleTagsSupported = true,
			isTagsExclusionSupported = true,
			isSearchSupported = true,
			isSearchWithFiltersSupported = true,
		)

	override suspend fun getFilterOptions() = MangaListFilterOptions(
		availableTags = fetchAvailableTags(),
		availableStates = EnumSet.of(
			MangaState.ONGOING,
			MangaState.FINISHED,
			MangaState.ABANDONED,
			MangaState.PAUSED,
			MangaState.UPCOMING,
		),
	)

	final override fun intercept(chain: Interceptor.Chain): Response {
		// Auth data comes from the WebView storage and may be unavailable (no WebView, a JS failure):
		// an anonymous request is still valid
		val token = runCatching { runBlocking { getAuthData() } }
			.getOrNull()
			?.optJSONObject("token")
			?.getStringOrNull("access_token")
		val requestBuilder = chain.request().newBuilder()
		if (!token.isNullOrEmpty()) {
			requestBuilder.header("Authorization", "Bearer $token")
		}
		requestBuilder.header("Site-Id", siteId.toString())
		return chain.proceed(requestBuilder.build())
	}

	private val statesMap = intObjectMapOf(
		1, MangaState.ONGOING,
		2, MangaState.FINISHED,
		3, MangaState.UPCOMING,
		4, MangaState.PAUSED,
		5, MangaState.ABANDONED,
	)
	private val imageServers = suspendLazy(initializer = ::fetchServers)
	private val splitTranslationsKey = ConfigKey.SplitByTranslations(true)
	private val preferredServerKey = ConfigKey.PreferredImageServer(
		presetValues = mapOf(
			null to null,
			SERVER_MAIN to "Первый",
			SERVER_SECONDARY to "Второй",
			SERVER_COMPRESS to "Сжатия",
			SERVER_DOWNLOAD to "Загрузки",
			SERVER_CROP to "Обрезки",
		),
		defaultValue = null,
	)

	/**
	 * The API answers 403 to every request from an IP outside Russia (DDoS-Guard), whatever the
	 * request is like. Turn that specific status into a message a reader can act on instead of the
	 * bare "Access denied (403)" the app would show otherwise.
	 */
	private suspend fun Response.parseJsonChecked(): JSONObject = try {
		parseJson()
	} catch (e: HttpStatusException) {
		if (e.statusCode == HttpURLConnection.HTTP_FORBIDDEN) {
			throw ContentUnavailableException("This source is unavailable from outside Russia (403).")
		}
		throw e
	}

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		val urlBuilder = HttpUrl.Builder()
			.scheme(SCHEME_HTTPS)
			.host(apiHost)
			.addPathSegment("api")
			.addPathSegment("manga")
			.addQueryParameter("site_id[]", siteId.toString())
			.addQueryParameter("fields[]", "rate")
			.addQueryParameter("fields[]", "rate_avg")
			.addQueryParameter("page", page.toString())
		for (state in filter.states) {
			urlBuilder.addQueryParameter("status[]", statesMap.keyOf(state).toString())
		}
		for (tag in filter.tags) {
			urlBuilder.addQueryParameter("${tag.typeKey()}[]", tag.key.drop(1))
		}
		for (tag in filter.tagsExclude) {
			urlBuilder.addQueryParameter("${tag.typeKey()}_exclude[]", tag.key.drop(1))
		}
		if (!filter.query.isNullOrEmpty()) {
			urlBuilder.addQueryParameter("q", filter.query)
		}
		urlBuilder.addQueryParameter(
			"sort_by",
			when (order) {
				SortOrder.UPDATED -> "last_chapter_at"
				SortOrder.POPULARITY -> "views"
				SortOrder.RATING -> "rate_avg"
				SortOrder.NEWEST -> "created_at"
				SortOrder.ALPHABETICAL,
				SortOrder.ALPHABETICAL_DESC,
					-> "rus_name"

				else -> null
			},
		)
		urlBuilder.addQueryParameter(
			"sort_type",
			when (order) {
				SortOrder.UPDATED,
				SortOrder.POPULARITY,
				SortOrder.RATING,
				SortOrder.NEWEST,
				SortOrder.ALPHABETICAL_DESC,
					-> "desc"

				SortOrder.ALPHABETICAL -> "asc"
				else -> null
			},
		)
		val json = webClient.httpGet(urlBuilder.build()).parseJsonChecked()
		val data = json.getJSONArray("data")
		return data.mapJSON(::parseManga)
	}

	override suspend fun getDetails(manga: Manga): Manga = coroutineScope {
		val chaptersDeferred = async { fetchChapters(manga) }
		val url = HttpUrl.Builder()
			.scheme(SCHEME_HTTPS)
			.host(apiHost)
			.addPathSegment("api")
			.addPathSegment("manga")
			.addPathSegment(manga.url)
			.addQueryParameter("fields[]", "summary")
			.addQueryParameter("fields[]", "genres")
			.addQueryParameter("fields[]", "tags")
			.addQueryParameter("fields[]", "authors")
			.addQueryParameter("fields[]", "close_view")
			.build()
		val json = webClient.httpGet(url).parseJsonChecked().getJSONObject("data")
		val genres = json.getJSONArray("genres").mapJSON { jo ->
			MangaTag(title = jo.getString("name"), key = "g" + jo.getInt("id"), source = source)
		}
		val tags = json.getJSONArray("tags").mapJSON { jo ->
			MangaTag(title = jo.getString("name"), key = "t" + jo.getInt("id"), source = source)
		}
		val authors = json.getJSONArray("authors").mapJSONNotNullToSet {
			it.getStringOrNull("name")
		}
		val chapters = chaptersDeferred.await()
		val isRestricted = json.getIntOrDefault("close_view", 0) > 0
		manga.copy(
			title = json.getStringOrNull("rus_name") ?: manga.title,
			altTitles = setOfNotNull(json.getStringOrNull("name")),
			tags = tagsSetOf(tags, genres),
			state = if (chapters.isEmpty() && isRestricted) {
				MangaState.RESTRICTED
			} else {
				manga.state
			},
			authors = authors,
			contentRating = json.optJSONObject("ageRestriction")?.let {
				val id = it.getIntOrDefault("id", -1)
				if (id >= 4) ContentRating.SUGGESTIVE else sourceContentRating
			} ?: manga.contentRating,
			description = parseSummary(json.opt("summary")),
			chapters = chapters,
		)
	}

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> = coroutineScope {
		val pages = async {
			webClient.httpGet(
				concatUrl("https://$apiHost/api/manga/", chapter.url),
			).parseJsonChecked().getJSONObject("data")
		}
		val servers = imageServers.get()
		val json = pages.await()
		val primaryServer = getPrimaryImageServer(servers)
		json.getJSONArray("pages").mapJSON { jo ->
			val url = jo.getString("url")
			MangaPage(
				id = generateUid(jo.getLong("id")),
				url = concatUrl(primaryServer, url),
				preview = servers[SERVER_COMPRESS]?.let { concatUrl(it, url) },
				source = source,
			)
		}
	}

	private suspend fun fetchAvailableTags(): Set<MangaTag> = coroutineScope {
		val tags = async { fetchTags("tags") }
		val genres = async { fetchTags("genres") }
		tagsSetOf(tags.await(), genres.await())
	}

	override suspend fun getRelatedManga(seed: Manga): List<Manga> {
		val json = webClient.httpGet(
			HttpUrl.Builder()
				.scheme(SCHEME_HTTPS)
				.host(apiHost)
				.addPathSegment("api")
				.addPathSegment("manga")
				.addPathSegment(seed.url)
				.addPathSegment("similar")
				.build(),
		).parseJsonChecked().getJSONArray("data")
		return json.mapJSON { jo ->
			parseManga(jo.getJSONObject("media"))
		}
	}

	override suspend fun resolveLink(resolver: LinkResolver, link: HttpUrl): Manga? {
		return resolver.resolveManga(this, link.pathSegments.lastOrNull() ?: return null)
	}

	override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
		super.onCreateConfig(keys)
		keys.add(splitTranslationsKey)
		keys.add(preferredServerKey)
	}

	private fun parseManga(jo: JSONObject): Manga {
		val cover = jo.getJSONObject("cover")
		val isNsfwSource = jo.getJSONObject("ageRestriction").getIntOrDefault("id", 0) >= 3
		return Manga(
			id = generateUid(jo.getLong("id")),
			title = jo.getString("rus_name").ifEmpty { jo.getString("name") },
			altTitles = setOfNotNull(jo.getString("name")),
			url = jo.getString("slug_url"),
			publicUrl = "https://$domain/ru/manga/" + jo.getString("slug_url"),
			rating = jo.optJSONObject("rating")
				?.getFloatOrDefault("average", RATING_UNKNOWN * 10f)?.div(10f) ?: RATING_UNKNOWN,
			contentRating = sourceContentRating,
			coverUrl = cover.getString("thumbnail"),
			tags = setOf(),
			state = statesMap[jo.optJSONObject("status")?.getIntOrDefault("id", -1) ?: -1],
			authors = emptySet(),
			largeCoverUrl = cover.getString("default"),
			source = source,
		)
	}

	private fun getPrimaryImageServer(servers: ScatterMap<String, String>): String {
		val preferred = config[preferredServerKey]
		if (preferred != null) {
			servers[preferred]?.let { return it }
		}
		return checkNotNull(servers[SERVER_MAIN] ?: servers[SERVER_DOWNLOAD] ?: servers[SERVER_SECONDARY]) {
			"No available images servers"
		}
	}

	private suspend fun fetchChapters(manga: Manga): List<MangaChapter> {
		val url = HttpUrl.Builder()
			.scheme(SCHEME_HTTPS)
			.host(apiHost)
			.addPathSegment("api")
			.addPathSegment("manga")
			.addPathSegment(manga.url)
			.addPathSegment("chapters")
			.build()
		val json = webClient.httpGet(url).parseJsonChecked().getJSONArray("data")
		val builder = ChaptersListBuilder(json.length())
		val dateFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
		val useBranching = config[splitTranslationsKey]
		for (i in 0 until json.length()) {
			val jo = json.getJSONObject(i)
			val volume = jo.getIntOrDefault("volume", 0)
			val number = jo.getFloatOrDefault("number", 0f)
			val numberString = number.formatSimple()
			val name = jo.getStringOrNull("name")
			val branches = jo.getJSONArray("branches")
			for (j in 0 until branches.length()) {
				val bjo = branches.getJSONObject(j)
				val isRestricted = bjo.optJSONObject("restricted_view")?.let {
					!it.getBooleanOrDefault("is_open", true)
				} ?: false
				if (isRestricted) {
					continue
				}
				val id = bjo.getLong("id")
				val branchId = bjo.getLongOrDefault("branch_id", 0L)
				val team = bjo.getJSONArray("teams").optJSONObject(0)?.getStringOrNull("name")
				builder += MangaChapter(
					id = generateUid(id),
					title = name,
					number = number,
					volume = volume,
					url = buildString {
						append(manga.url)
						append("/chapter?number=")
						append(numberString)
						append("&volume=")
						append(volume)
						if (branchId != 0L) {
							append("&branch_id=")
							append(branchId)
						}
					},
					scanlator = team,
					uploadDate = dateFormat.parseSafe(bjo.getStringOrNull("created_at")),
					branch = if (useBranching) team else null,
					source = source,
				)
			}
		}
		return builder.toList()
	}

	private suspend fun fetchTags(type: String): List<MangaTag> {
		val data = webClient.httpGet(
			HttpUrl.Builder()
				.scheme(SCHEME_HTTPS)
				.host(apiHost)
				.addPathSegment("api").addPathSegment(type).build(),
		).parseJsonChecked().getJSONArray("data")
		val prefix = type.first().toString()
		return data.mapJSONNotNull { jo ->
			val sites = jo.getJSONArray("site_ids").toIntSet()
			if (siteId !in sites) {
				return@mapJSONNotNull null
			}
			MangaTag(
				title = jo.getString("name"),
				key = prefix + jo.getInt("id"),
				source = source,
			)
		}
	}

	private suspend fun fetchServers(): ScatterMap<String, String> {
		val json = webClient.httpGet(
			HttpUrl.Builder()
				.scheme(SCHEME_HTTPS)
				.host(apiHost)
				.addPathSegment("api")
				.addPathSegment("constants")
				.addQueryParameter("fields[]", "imageServers")
				.build(),
		).parseJsonChecked().getJSONObject("data").getJSONArray("imageServers")
		val result = MutableScatterMap<String, String>()
		for (i in 0 until json.length()) {
			val jo = json.getJSONObject(i)
			val sites = jo.getJSONArray("site_ids").toIntSet()
			if (siteId !in sites) {
				continue
			}
			result[jo.getString("id")] = jo.getString("url")
		}
		return result
	}

	private fun <V> IntObjectMap<V>.keyOf(value: V): Int {
		forEach { k, v ->
			if (v == value) {
				return k
			}
		}
		throw NoSuchElementException("No key associated with value $value")
	}

	private fun JSONArray.toIntSet(): IntSet {
		val result = MutableIntSet(length())
		for (i in 0 until length()) {
			result.add(getInt(i))
		}
		return result
	}

	/**
	 * The summary is either a plain string or a ProseMirror document
	 * like `{"type":"doc","content":[{"type":"paragraph","content":[{"type":"text","text":"..."}]}]}`,
	 * which the site began to return instead of the text. The text of its paragraphs
	 * is taken, one line per paragraph.
	 */
	private fun parseSummary(raw: Any?): String? = when (raw) {
		null, JSONObject.NULL -> null
		is String -> raw.nullIfEmpty()
		is JSONObject -> raw.optJSONArray("content")
			?.let { doc -> (0 until doc.length()).mapNotNull { i -> paragraphText(doc.optJSONObject(i)) } }
			?.filter { it.isNotEmpty() }
			?.joinToString("\n")
			?.nullIfEmpty()
		else -> null
	}

	private fun paragraphText(paragraph: JSONObject?): String? {
		val content = paragraph?.optJSONArray("content") ?: return null
		return buildString {
			for (i in 0 until content.length()) {
				val node = content.optJSONObject(i) ?: continue
				append(node.optString("text"))
			}
		}.nullIfEmpty()
	}

	private fun MangaTag.typeKey() = when (key.firstOrNull()) {
		'g' -> "genres"
		't' -> "tags"
		else -> throw IllegalArgumentException("Tag $key($title) is of unknown type")
	}

	private fun tagsSetOf(tags: Collection<MangaTag>, genres: Collection<MangaTag>): Set<MangaTag> {
		val result = ArraySet<MangaTag>(tags.size + genres.size)
		val names = HashSet<String>(tags.size + genres.size)
		genres.forEach { x -> if (names.add(x.title)) result.add(x) }
		tags.forEach { x -> if (names.add(x.title)) result.add(x) }
		return result
	}

	private suspend fun getAuthData(): JSONObject? {
		val raw = WebViewHelper(context).getLocalStorageValue(domain, "auth") ?: return null
		return JSONObject(raw.unescapeJson().removeSurrounding('"'))
	}

	protected companion object {

		const val SERVER_MAIN = "main"
		const val SERVER_SECONDARY = "secondary"
		const val SERVER_COMPRESS = "compress"
		const val SERVER_DOWNLOAD = "download"
		const val SERVER_CROP = "crop"
	}
}
