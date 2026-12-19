package org.koitharu.kotatsu.parsers.site.en

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.HttpStatusException
import org.koitharu.kotatsu.parsers.Broken
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaParserAuthProvider
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.SinglePageMangaParser
import org.koitharu.kotatsu.parsers.exception.AuthRequiredException
import org.koitharu.kotatsu.parsers.exception.NotFoundException
import org.koitharu.kotatsu.parsers.exception.ParseException
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.util.*
import org.koitharu.kotatsu.parsers.util.json.getBooleanOrDefault
import org.koitharu.kotatsu.parsers.util.json.getFloatOrDefault
import org.koitharu.kotatsu.parsers.util.json.getStringOrNull
import org.koitharu.kotatsu.parsers.util.json.mapJSONNotNull
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.EnumSet
import java.util.LinkedHashSet
import java.util.Locale
import java.util.TimeZone

@Broken("Requires a dedicated Partner API key")
@MangaSourceParser("THEBLANK", "TheBlank", "en", ContentType.HENTAI)
internal class TheBlank(context: MangaLoaderContext) :
	SinglePageMangaParser(context, MangaParserSource.THEBLANK),
	MangaParserAuthProvider {

	override val configKeyDomain = ConfigKey.Domain("theblank.net")

	private val apiUrl: String
		get() = "https://$domain/api/partner/v1"

	override val authUrl: String
		get() = "https://$domain/partner/login"

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.UPDATED,
		SortOrder.NEWEST,
		SortOrder.ALPHABETICAL,
		SortOrder.ALPHABETICAL_DESC,
	)

	override val filterCapabilities: MangaListFilterCapabilities
		get() = MangaListFilterCapabilities(
			isSearchSupported = true,
			isSearchWithFiltersSupported = true,
			isMultipleTagsSupported = true,
			isTagsExclusionSupported = true,
		)

	override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
		super.onCreateConfig(keys)
		keys.add(ConfigKey.InterceptCloudflare(defaultValue = true))
	}

	override fun getRequestHeaders(): Headers = super.getRequestHeaders().newBuilder()
		.apply {
			if (PARTNER_USER_AGENT.isNotEmpty()) set("User-Agent", PARTNER_USER_AGENT)
			if (PARTNER_AUTH.isNotEmpty()) set("Authorization", PARTNER_AUTH)
		}
		.set("Accept", "application/json")
		.build()

	private val apiHeaders: Headers
		get() = getRequestHeaders().newBuilder()
			.set("X-Requested-With", "XMLHttpRequest")
			.build()

	@Volatile
	private var resumeAtMs: Long = 0L

	private class AccountState(val cookiesHash: Int, val signedIn: Boolean)

	@Volatile
	private var account: AccountState? = null
	private val accountMutex = Mutex()

	private class MediaIds(val ids: List<String>, val fetchedAtMs: Long = System.currentTimeMillis()) {
		fun usable(notBeforeMs: Long): Boolean =
			fetchedAtMs >= notBeforeMs && (System.currentTimeMillis() - fetchedAtMs) < MEDIA_FRESH_FOR_MS
	}

	private val covers = HashMap<String, MediaIds>()

	private val chapterPages = object : LinkedHashMap<String, MediaIds>(MAX_CHAPTERS, 0.75f, true) {
		override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, MediaIds>?): Boolean = size > MAX_CHAPTERS
	}

	private val mediaFetchLock = Any()

	override suspend fun isAuthorized(): Boolean = runCatchingCancellable {
		fetchAccountState().signedIn
	}.getOrDefault(false)

	override suspend fun getUsername(): String {
		val me = webClient.httpGet("$apiUrl/me", apiHeaders).parseJson()
		val acc = me.optJSONObject("account")
		val required = acc?.getBooleanOrDefault("required", false) ?: false
		val signedIn = acc?.getBooleanOrDefault("signed_in", false) ?: false
		account = AccountState(apiCookiesHash(), !required || signedIn)
		if (required && !signedIn) {
			throw AuthRequiredException(source)
		}
		return acc?.getStringOrNull("username")
			?: acc?.getStringOrNull("name")
			?: acc?.getStringOrNull("email")
			?: "TheBlank Member"
	}

	override suspend fun getFilterOptions() = MangaListFilterOptions(
		availableTags = GENRES.mapTo(LinkedHashSet(GENRES.size)) { title ->
			MangaTag(key = title.lowercase(Locale.ENGLISH), title = title, source = source)
		},
		availableStates = EnumSet.of(
			MangaState.ONGOING,
			MangaState.FINISHED,
			MangaState.ABANDONED,
			MangaState.PAUSED,
			MangaState.UPCOMING,
		),
		availableContentTypes = EnumSet.of(
			ContentType.MANGA,
			ContentType.MANHWA,
			ContentType.COMICS,
			ContentType.DOUJINSHI,
		),
	)

	override suspend fun resolveLink(resolver: LinkResolver, link: HttpUrl): Manga? {
		if (link.pathSegments.firstOrNull() != "serie") return null
		val slug = link.pathSegments.getOrNull(1)?.nullIfEmpty() ?: return null
		val series = fetchSeries().firstOrNull { it.slug == slug } ?: return null
		return series.toManga()
	}

	override suspend fun getList(order: SortOrder, filter: MangaListFilter): List<Manga> {
		val query = filter.query?.trim().orEmpty()
		val included = filter.tags.mapTo(HashSet(filter.tags.size)) { it.key.lowercase(Locale.ENGLISH) }
		val excluded = filter.tagsExclude.mapTo(HashSet(filter.tagsExclude.size)) { it.key.lowercase(Locale.ENGLISH) }
		val wantedStates = filter.states
		val wantedTypes = filter.types.mapNotNullTo(HashSet()) { type ->
			when (type) {
				ContentType.MANGA -> "manga"
				ContentType.MANHWA -> "manhwa"
				ContentType.COMICS -> "comic"
				ContentType.DOUJINSHI -> "doujin"
				else -> null
			}
		}

		val filtered = fetchSeries()
			.distinctBy { it.uid }
			.filter { s ->
				val seriesGenres = s.genres.map { it.lowercase(Locale.ENGLISH) }
				(query.isEmpty() || (s.alternativeTitles + s.title).any { it.contains(query, ignoreCase = true) }) &&
					(included.isEmpty() || seriesGenres.containsAll(included)) &&
					(excluded.isEmpty() || seriesGenres.none { it in excluded }) &&
					(wantedTypes.isEmpty() || s.type?.lowercase(Locale.ENGLISH) in wantedTypes) &&
					(wantedStates.isEmpty() || parseState(s.status) in wantedStates)
			}

		val sorted = when (order) {
			SortOrder.UPDATED -> filtered.sortedByDescending { it.lastChapterAt.orEmpty() }
			SortOrder.NEWEST -> filtered.sortedByDescending { it.updatedAt }
			SortOrder.ALPHABETICAL -> filtered.sortedBy { it.title.lowercase(Locale.ENGLISH) }
			SortOrder.ALPHABETICAL_DESC -> filtered.sortedByDescending { it.title.lowercase(Locale.ENGLISH) }
			else -> filtered.sortedByDescending { it.lastChapterAt.orEmpty() }
		}

		return sorted.map { it.toManga() }
	}

	override suspend fun getDetails(manga: Manga): Manga {
		val uid = manga.url.trimStart('/')
		val seriesJson = apiGet("$apiUrl/series/$uid").parseJson().optJSONObject("data")
			?: throw ParseException("Missing series data", "$apiUrl/series/$uid")
		val series = parseSeries(seriesJson)
			?: throw ParseException("Invalid series data", "$apiUrl/series/$uid")
		putCovers(listOf(series))

		val rawChapters = fetchAll("$apiUrl/series/$uid/chapters") { parseChapter(it) }
		val chapters = rawChapters.toMangaChapters()

		return series.toManga().copy(chapters = chapters)
	}

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
		val uid = chapter.url.trimStart('/')
		val pagesDto = fetchChapterPages(uid)
		return pagesDto.pageUrls.indices.map { index ->
			val pageUrl = "https://$MEDIA_HOST/chapters/$uid/pages/$index?v=${pagesDto.pagesVersion}"
			MangaPage(
				id = generateUid("$uid/$index"),
				url = pageUrl,
				preview = null,
				source = source,
			)
		}
	}

	override fun intercept(chain: Interceptor.Chain): Response {
		val request = chain.request()
		if (request.url.host == MEDIA_HOST) {
			return resolveMedia(chain, request)
		}
		return proceedWithRetryAfter(chain, request)
	}

	private fun proceedWithRetryAfter(chain: Interceptor.Chain, request: Request): Response {
		var retries = 0
		while (true) {
			val waitMs = resumeAtMs - System.currentTimeMillis()
			if (waitMs > 0L) {
				Thread.sleep(waitMs)
			}
			val response = chain.proceed(request)
			if (response.code != 429 || retries >= 2) {
				return response
			}
			val seconds = response.header("Retry-After")?.toLongOrNull() ?: return response
			response.close()
			synchronized(this) {
				resumeAtMs = maxOf(resumeAtMs, System.currentTimeMillis() + seconds * 1000L)
			}
			retries++
		}
	}

	private fun resolveMedia(chain: Interceptor.Chain, request: Request): Response {
		val segments = request.url.pathSegments
		val uid = segments.getOrNull(1) ?: return chain.proceed(request)
		return when (segments.firstOrNull()) {
			"series" -> proceedResolved(chain, request) { coverUrl(uid, it) }
			"chapters" -> {
				val index = segments.getOrNull(3)?.toIntOrNull() ?: return chain.proceed(request)
				proceedResolved(chain, request) { pageUrl(uid, index, it) }
			}
			else -> chain.proceed(request)
		}
	}

	private fun proceedResolved(
		chain: Interceptor.Chain,
		request: Request,
		resolve: (notBeforeMs: Long) -> String,
	): Response {
		val attemptedAt = System.currentTimeMillis()
		val firstReq = request.newBuilder()
			.url(resolve(0L))
			.apply {
				if (PARTNER_USER_AGENT.isNotEmpty()) header("User-Agent", PARTNER_USER_AGENT)
				if (PARTNER_AUTH.isNotEmpty()) header("Authorization", PARTNER_AUTH)
			}
			.build()
		val response = proceedWithRetryAfter(chain, firstReq)
		if (response.code != 404) {
			return response
		}
		response.close()
		val retryReq = request.newBuilder()
			.url(resolve(attemptedAt))
			.apply {
				if (PARTNER_USER_AGENT.isNotEmpty()) header("User-Agent", PARTNER_USER_AGENT)
				if (PARTNER_AUTH.isNotEmpty()) header("Authorization", PARTNER_AUTH)
			}
			.build()
		return proceedWithRetryAfter(chain, retryReq)
	}

	private fun coverUrl(uid: String, notBeforeMs: Long): String {
		cachedCover(uid, notBeforeMs)?.let { return it }
		synchronized(mediaFetchLock) {
			cachedCover(uid, notBeforeMs)?.let { return it }
			runBlocking { fetchSeries() }
		}
		return cachedCover(uid, 0L) ?: throw IOException("Cover not found")
	}

	private fun cachedCover(uid: String, notBeforeMs: Long): String? = synchronized(covers) {
		covers[uid]?.takeIf { it.usable(notBeforeMs) }?.ids?.singleOrNull()?.let(::mediaUrl)
	}

	private fun pageUrl(uid: String, index: Int, notBeforeMs: Long): String {
		cachedPage(uid, index, notBeforeMs)?.let { return it }
		synchronized(mediaFetchLock) {
			cachedPage(uid, index, notBeforeMs)?.let { return it }
			runBlocking { fetchChapterPages(uid) }
		}
		return cachedPage(uid, index, 0L) ?: throw IOException("Page not found")
	}

	private fun cachedPage(uid: String, index: Int, notBeforeMs: Long): String? = synchronized(chapterPages) {
		chapterPages[uid]?.takeIf { it.usable(notBeforeMs) }?.ids?.getOrNull(index)?.let(::mediaUrl)
	}

	private fun mediaUrl(id: String): String = "$apiUrl/media/$id"

	private fun String.mediaId(): String = toHttpUrl().encodedPathSegments.last()

	private suspend fun fetchSeries(): List<SeriesDto> =
		fetchAll("$apiUrl/series") { parseSeries(it) }.also(::putCovers)

	private suspend fun fetchChapterPages(uid: String): ChapterPagesDto {
		val data = apiGet("$apiUrl/chapters/$uid").parseJson().optJSONObject("data")
			?: throw ParseException("Missing chapter pages data", "$apiUrl/chapters/$uid")
		val pages = data.optJSONArray("pages")?.mapJSONNotNull { it.getStringOrNull("url") }.orEmpty()
		return ChapterPagesDto(
			uid = data.getStringOrNull("uid") ?: uid,
			pagesVersion = data.getStringOrNull("pages_version").orEmpty(),
			pageUrls = pages,
		).also(::putPages)
	}

	private suspend fun <T> fetchAll(url: String, parse: (JSONObject) -> T?): List<T> {
		val result = ArrayList<T>()
		val firstPage = url.toHttpUrl().newBuilder().addQueryParameter("limit", "100").build()
		var cursor: String? = null
		do {
			val pageUrl = cursor?.let { firstPage.newBuilder().addQueryParameter("cursor", it).build() } ?: firstPage
			val json = apiGet(pageUrl).parseJson()
			json.optJSONArray("data")?.mapJSONNotNull { parse(it) }?.let { result.addAll(it) }
			cursor = json.getStringOrNull("next_cursor")
		} while (cursor != null)
		return result
	}

	private suspend fun apiGet(url: String): Response = apiGet(url.toHttpUrl())

	private suspend fun apiGet(url: HttpUrl): Response {
		checkAccount()
		return try {
			webClient.httpGet(url, apiHeaders)
		} catch (_: NotFoundException) {
			// A revoked or replaced account token only shows as a 404
			account = null
			checkAccount()
			webClient.httpGet(url, apiHeaders)
		} catch (e: HttpStatusException) {
			if (e.statusCode == 404) {
				account = null
				checkAccount()
				return webClient.httpGet(url, apiHeaders)
			}
			throw e
		}
	}

	private suspend fun checkAccount() {
		val state = fetchAccountState()
		if (!state.signedIn) {
			throw AuthRequiredException(source)
		}
	}

	private suspend fun fetchAccountState(): AccountState {
		val cookiesHash = apiCookiesHash()
		account?.takeIf { it.cookiesHash == cookiesHash }?.let { return it }
		return accountMutex.withLock {
			val currentHash = apiCookiesHash()
			account?.takeIf { it.cookiesHash == currentHash } ?: run {
				val me = webClient.httpGet("$apiUrl/me", apiHeaders).parseJson()
				val acc = me.optJSONObject("account")
				val required = acc?.getBooleanOrDefault("required", false) ?: false
				val signedIn = acc?.getBooleanOrDefault("signed_in", false) ?: false
				AccountState(currentHash, !required || signedIn).also { account = it }
			}
		}
	}

	private fun apiCookiesHash(): Int = context.cookieJar.loadForRequest("$apiUrl/me".toHttpUrl())
		.map { "${it.name}=${it.value}" }
		.sorted()
		.hashCode()

	private fun putCovers(series: List<SeriesDto>) = synchronized(covers) {
		val now = System.currentTimeMillis()
		for (s in series) {
			s.coverUrl?.let { url ->
				covers[s.uid] = MediaIds(listOf(url.mediaId()), now)
			}
		}
	}

	private fun putPages(chapter: ChapterPagesDto) = synchronized(chapterPages) {
		chapterPages[chapter.uid] = MediaIds(chapter.pageUrls.map { it.mediaId() })
	}

	private fun parseSeries(obj: JSONObject): SeriesDto? {
		val uid = obj.getStringOrNull("uid") ?: return null
		val title = obj.getStringOrNull("title") ?: return null
		val coverObj = obj.optJSONObject("cover")
		return SeriesDto(
			uid = uid,
			slug = obj.getStringOrNull("slug").orEmpty(),
			title = title,
			alternativeTitles = obj.optJSONArray("alternative_titles").toStringList(),
			synopsis = obj.getStringOrNull("synopsis"),
			coverUrl = coverObj?.getStringOrNull("url"),
			coverVersion = coverObj?.getStringOrNull("version").orEmpty(),
			authors = obj.optJSONArray("authors").toStringList(),
			artists = obj.optJSONArray("artists").toStringList(),
			genres = obj.optJSONArray("genres").toStringList(),
			type = obj.getStringOrNull("type"),
			status = obj.getStringOrNull("status").orEmpty(),
			updatedAt = obj.getStringOrNull("updated_at").orEmpty(),
			lastChapterAt = obj.getStringOrNull("last_chapter_at"),
		)
	}

	private fun parseChapter(obj: JSONObject): ChapterDto? {
		val uid = obj.getStringOrNull("uid") ?: return null
		val title = obj.getStringOrNull("title") ?: return null
		val number = obj.getFloatOrDefault("number", 0f)
		return ChapterDto(
			uid = uid,
			number = number,
			displayNumber = obj.getFloatOrDefault("display_number", number),
			title = title,
			publishedAt = obj.getStringOrNull("published_at"),
			seriesTeams = obj.optJSONArray("series_teams").toStringList(),
		)
	}

	private fun SeriesDto.toManga(): Manga {
		val publicUrl = if (slug.isNotEmpty()) {
			"https://$domain/serie/$slug"
		} else {
			"https://$domain/library?search=${title.urlEncoded()}"
		}
		val cover = coverUrl?.let { "https://$MEDIA_HOST/series/$uid/cover?v=$coverVersion" }
		val tagNames = buildList {
			type?.let { add(it) }
			addAll(genres)
		}
		return Manga(
			id = generateUid(uid),
			url = uid,
			publicUrl = publicUrl,
			title = title,
			altTitles = alternativeTitles.toSet(),
			coverUrl = cover,
			largeCoverUrl = cover,
			authors = (authors + artists).toSet(),
			description = synopsis,
			tags = tagNames.mapTo(LinkedHashSet()) { name ->
				MangaTag(key = name.lowercase(Locale.ENGLISH), title = name.toTitleCase(sourceLocale), source = source)
			},
			state = parseState(status),
			rating = RATING_UNKNOWN,
			contentRating = ContentRating.ADULT,
			source = source,
		)
	}

	private fun List<ChapterDto>.toMangaChapters(): List<MangaChapter> {
		var last = Float.NEGATIVE_INFINITY
		return sortedBy { it.number }.map { chapter ->
			last = if (chapter.displayNumber > last) chapter.displayNumber else last + 0.01f
			MangaChapter(
				id = generateUid(chapter.uid),
				title = chapter.title,
				number = last,
				volume = 0,
				url = chapter.uid,
				scanlator = chapter.seriesTeams.joinToString(", ").nullIfEmpty(),
				uploadDate = parseIsoDate(chapter.publishedAt),
				branch = null,
				source = source,
			)
		}
	}

	private fun parseIsoDate(value: String?): Long {
		if (value.isNullOrBlank()) return 0L
		val normalized = value.trim()
		val patterns = arrayOf(
			"yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
			"yyyy-MM-dd'T'HH:mm:ssXXX",
			"yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
			"yyyy-MM-dd'T'HH:mm:ss'Z'",
		)
		for (pattern in patterns) {
			val fmt = SimpleDateFormat(pattern, Locale.ROOT).apply {
				timeZone = TimeZone.getTimeZone("UTC")
			}
			val parsed = fmt.parseSafe(normalized)
			if (parsed != 0L) return parsed
		}
		return 0L
	}

	private fun parseState(value: String?): MangaState? = when (value?.lowercase(Locale.ENGLISH)) {
		"ongoing" -> MangaState.ONGOING
		"upcoming" -> MangaState.UPCOMING
		"finished" -> MangaState.FINISHED
		"dropped" -> MangaState.ABANDONED
		"onhold" -> MangaState.PAUSED
		else -> null
	}

	private fun JSONArray?.toStringList(): List<String> {
		if (this == null) return emptyList()
		return (0 until length()).mapNotNull { i -> optString(i).trim().nullIfEmpty() }
	}

	private class SeriesDto(
		val uid: String,
		val slug: String,
		val title: String,
		val alternativeTitles: List<String>,
		val synopsis: String?,
		val coverUrl: String?,
		val coverVersion: String,
		val authors: List<String>,
		val artists: List<String>,
		val genres: List<String>,
		val type: String?,
		val status: String,
		val updatedAt: String,
		val lastChapterAt: String?,
	)

	private class ChapterDto(
		val uid: String,
		val number: Float,
		val displayNumber: Float,
		val title: String,
		val publishedAt: String?,
		val seriesTeams: List<String>,
	)

	private class ChapterPagesDto(
		val uid: String,
		val pagesVersion: String,
		val pageUrls: List<String>,
	)

	private companion object {
		private const val PARTNER_USER_AGENT = ""
		private const val PARTNER_AUTH = ""
		private const val MEDIA_HOST = "theblank.invalid"
		private const val MEDIA_FRESH_FOR_MS = 50L * 60L * 1000L
		private const val MAX_CHAPTERS = 5

		private val GENRES = listOf(
			"Action", "Adaptation", "Adventure", "Agegap", "Ahjussi", "Ai", "Ajumma", "Alien", "Alpha", "Anal",
			"Animated", "Anthology", "Aunt", "Bald", "Bdsm", "Big breasts", "Big dick", "Bisexual", "Blackmail",
			"Blowjob", "Bondage", "Boys love", "Brother", "Bukkake", "Cheating/infidelity", "Childhood friend",
			"Cohabitation", "College", "Comedy", "Corruption", "Cousin", "Crime", "Cuckhold", "Cultivation",
			"Cunnilingus", "Different world", "Doujinshi", "Drama", "Elf", "Fantasy", "First time", "Folklore",
			"Friends to lovers", "Gender bender", "Guideverse", "Hardcore", "Harem", "Historical", "Horror",
			"Humiliation", "Hypnosis", "Isekai", "Josei", "Love triangle", "Married woman", "Martial arts", "Mature",
			"Milf", "Monsters", "Mother", "Mother and daughter", "Murim", "Mystery", "Noir", "Novel", "Ntr",
			"Office workers", "Old man", "Omegaverse", "Orgy", "Parody", "Psychological", "Raw", "Reincarnation",
			"Revenge", "Robots", "Romance", "School life", "Sci-fi", "Seinen", "Sex friend", "Short story", "Shoujo",
			"Shounen", "Showbiz", "Sister", "Sisters", "Slice of life", "Smut", "Sports", "Stepmother", "Supernatural",
			"Superpower", "Survival", "Suspense", "Swapping", "System", "Teacher", "Threesome", "Thriller",
			"Time travel", "Uncensored", "Vanilla", "Violence", "Wholesome", "Wife", "Workplace",
		)
	}
}
