package org.koitharu.kotatsu.parsers.site.mangahub

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.PagedMangaParser
import org.koitharu.kotatsu.parsers.exception.ParseException
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.util.*
import org.koitharu.kotatsu.parsers.util.json.getStringOrNull
import org.koitharu.kotatsu.parsers.util.suspendlazy.suspendLazy
import java.net.URLEncoder
import java.security.GeneralSecurityException
import java.time.Instant
import java.util.Base64
import java.util.EnumSet
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.random.Random

internal abstract class MangaHubParser(
	context: MangaLoaderContext,
	source: MangaParserSource,
	siteDomain: String,
	private val mangaSource: String,
) : PagedMangaParser(context, source, pageSize = PAGE_SIZE) {

	override val configKeyDomain = ConfigKey.Domain(siteDomain)

	private val availableTags = suspendLazy(initializer = ::fetchAvailableTags)
	private val refreshMutex = Mutex()
	@Volatile
	private var apiKey: String = context.cookieJar.getCookies(domain)
		.firstOrNull { it.name == "mhub_access" && it.value.isNotEmpty() }
		?.value
		?: generateRandomKey()

	override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
		super.onCreateConfig(keys)
		keys.add(userAgentKey)
	}

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.POPULARITY,
		SortOrder.UPDATED,
		SortOrder.ALPHABETICAL,
		SortOrder.NEWEST,
	)

	override val filterCapabilities: MangaListFilterCapabilities
		get() = MangaListFilterCapabilities(
			isSearchSupported = true,
			isSearchWithFiltersSupported = true,
			isMultipleTagsSupported = false,
		)

	override suspend fun getFilterOptions() = MangaListFilterOptions(
		availableTags = availableTags.get(),
		availableStates = EnumSet.of(MangaState.FINISHED),
		availableContentRating = EnumSet.of(ContentRating.SAFE),
	)

	override fun getRequestHeaders(): Headers = super.getRequestHeaders().newBuilder()
		.set("Referer", "https://$domain/")
		.set("Origin", "https://$domain")
		.set("Accept-Language", "en-US,en;q=0.5")
		.set("DNT", "1")
		.build()

	private val graphqlEndpoint: String
		get() = "https://$domain/graphql"

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		val query = filter.query?.trim().orEmpty()
		val genre = filter.tags.oneOrThrowIfMany()?.key?.trim().orEmpty().ifEmpty { "all" }
		val orderParam = if (MangaState.FINISHED in filter.states) {
			"COMPLETED"
		} else {
			when (order) {
				SortOrder.UPDATED -> "LATEST"
				SortOrder.ALPHABETICAL -> "ALPHABET"
				SortOrder.NEWEST -> "NEW"
				else -> "POPULAR"
			}
		}
		val hideNsfw = ContentRating.SAFE in filter.contentRating

		val data = postGraphQl(
			query = searchQuery(
				mangaSource = mangaSource,
				query = query,
				genre = genre,
				order = orderParam,
				hideNsfw = hideNsfw,
				page = page,
			),
			refreshUrl = null,
		)

		val rows = data.optJSONObject("search")
			?.optJSONArray("rows")
			?: JSONArray()

		val mangas = ArrayList<Manga>(rows.length())
		for (i in 0 until rows.length()) {
			val item = rows.optJSONObject(i) ?: continue
			val slug = item.getStringOrNull("slug")?.trim()?.nullIfEmpty() ?: continue
			val title = item.getStringOrNull("title")?.trim()?.nullIfEmpty() ?: continue
			val relativeUrl = "/manga/$slug"
			val coverPath = item.getStringOrNull("image")?.trim()?.trimStart('/').orEmpty()
			val coverUrl = if (coverPath.isBlank()) null else "$THUMB_CDN/$coverPath"
			mangas += Manga(
				id = generateUid(relativeUrl),
				url = relativeUrl,
				publicUrl = relativeUrl.toAbsoluteUrl(domain),
				title = title,
				altTitles = emptySet(),
				rating = RATING_UNKNOWN,
				contentRating = null,
				coverUrl = coverUrl,
				largeCoverUrl = coverUrl,
				tags = emptySet(),
				state = null,
				authors = emptySet(),
				source = source,
			)
		}
		return mangas
	}

	private suspend fun fetchAvailableTags(): Set<MangaTag> {
		val data = postGraphQl(query = GENRES_QUERY, refreshUrl = null)
		val genres = data.optJSONArray("genres") ?: return emptySet()
		val result = ArrayList<MangaTag>(genres.length())
		for (i in 0 until genres.length()) {
			val item = genres.optJSONObject(i) ?: continue
			val slug = item.getStringOrNull("slug")?.trim()?.nullIfEmpty() ?: continue
			val title = item.getStringOrNull("title")?.trim()?.toTitleCase(sourceLocale)?.nullIfEmpty() ?: continue
			result.add(MangaTag(key = slug, title = title, source = source))
		}
		result.sortBy { it.title }
		return result.toSet()
	}

	override suspend fun getDetails(manga: Manga): Manga {
		val slug = manga.url.removeSuffix("/").substringAfterLast('/')
		val mangaPublicUrl = manga.url.toAbsoluteUrl(domain)

		val detailsData = postGraphQl(
			query = mangaQuery(mangaSource = mangaSource, slug = slug),
			refreshUrl = mangaPublicUrl,
		)

		val rawManga = detailsData.optJSONObject("manga")
			?: throw ParseException("Missing manga details", mangaPublicUrl)
		val rawChapters = rawManga.optJSONArray("chapters") ?: JSONArray()

		val title = rawManga.getStringOrNull("title")?.trim()?.nullIfEmpty() ?: manga.title
		val coverPath = rawManga.getStringOrNull("image")?.trim()?.trimStart('/').orEmpty()
		val coverUrl = if (coverPath.isBlank()) manga.coverUrl else "$THUMB_CDN/$coverPath"
		val status = when (rawManga.getStringOrNull("status")?.lowercase(Locale.ROOT)) {
			"ongoing" -> MangaState.ONGOING
			"completed" -> MangaState.FINISHED
			else -> manga.state
		}

		val cachedTagsByTitle = availableTags.peek()
			?.associateBy { it.title.lowercase(Locale.ROOT) }
			.orEmpty()
		val tags = rawManga.getStringOrNull("genres")
			?.split(',')
			.orEmpty()
			.mapNotNullToSet { raw ->
				val name = raw.trim().toTitleCase(sourceLocale).nullIfEmpty() ?: return@mapNotNullToSet null
				cachedTagsByTitle[name.lowercase(Locale.ROOT)] ?: MangaTag(
					key = name.lowercase(Locale.ROOT).replace(NON_ALNUM_REGEX, "-").trim('-'),
					title = name,
					source = source,
				)
			}

		val altTitles = rawManga.getStringOrNull("alternativeTitle")
			?.split(';')
			?.mapNotNullToSet { it.trim().nullIfEmpty() }
			.orEmpty()

		val chapters = ArrayList<MangaChapter>(rawChapters.length())
		for (i in 0 until rawChapters.length()) {
			val chapter = rawChapters.optJSONObject(i) ?: continue
			val chapterNumber = chapter.optDouble("number", Double.NaN)
				.takeUnless(Double::isNaN)?.toFloat() ?: continue
			val numberText = chapterNumber.toNumberText()
			val titleText = chapter.getStringOrNull("title")?.trim()?.replace(SPACE_REGEX, " ").orEmpty()
			val chapterTitle = when {
				titleText.contains(numberText) -> titleText
				titleText.isNotBlank() -> "Chapter $numberText - $titleText"
				else -> "Chapter $numberText"
			}
			val chapterUrl = "/chapter/$slug/chapter-$chapterNumber"
			val chapterDate = parseInstant(chapter.getStringOrNull("date"))
			chapters += MangaChapter(
				id = generateUid(chapterUrl),
				title = chapterTitle,
				number = chapterNumber,
				volume = 0,
				url = chapterUrl,
				scanlator = null,
				uploadDate = chapterDate,
				branch = null,
				source = source,
			)
		}
		chapters.sortBy { it.number }

		val authors = buildSet {
			rawManga.getStringOrNull("author")?.trim()?.nullIfEmpty()?.let(::add)
			rawManga.getStringOrNull("artist")?.trim()?.nullIfEmpty()?.let(::add)
		}

		return manga.copy(
			title = title,
			publicUrl = mangaPublicUrl,
			coverUrl = coverUrl,
			largeCoverUrl = coverUrl,
			description = rawManga.getStringOrNull("description")?.trim()?.nullIfEmpty() ?: manga.description,
			altTitles = altTitles,
			state = status,
			authors = if (authors.isEmpty()) manga.authors else authors,
			tags = if (tags.isEmpty()) manga.tags else tags,
			chapters = chapters,
		)
	}

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
		val (slug, chapterNumber) = parseChapterSlugAndNumber(chapter.url) ?: return emptyList()
		val refreshUrl = "https://$domain/chapter/$slug/chapter-${chapterNumber.toNumberText()}"
		val data = postGraphQl(
			query = pagesQuery(
				mangaSource = mangaSource,
				slug = slug,
				number = chapterNumber,
			),
			refreshUrl = refreshUrl,
		)
		val chapterObj = data.optJSONObject("chapter") ?: return emptyList()
		val pagesRaw = chapterObj.getStringOrNull("pages")?.nullIfEmpty() ?: return emptyList()
		val pagesString = if (pagesRaw.startsWith("enc:v1")) {
			decryptPages(pagesRaw)
		} else {
			pagesRaw
		}

		val mangaId = chapterObj.optInt("mangaID", -1)
		if (mangaId >= 0) {
			val nowMs = System.currentTimeMillis().toString()
			val recently = JSONObject().put(
				nowMs,
				JSONObject()
					.put("mangaID", mangaId)
					.put("number", chapterObj.optDouble("number", chapterNumber.toDouble())),
			).toString()
			val encoded = URLEncoder.encode(recently, "UTF-8")
			context.cookieJar.insertCookies(domain, "recently=$encoded")
		}

		val pagePaths = parsePagePaths(pagesString)
		return pagePaths.mapIndexed { index, path ->
			val url = if (path.startsWith("http://") || path.startsWith("https://")) {
				path
			} else {
				"$IMG_CDN/${path.trimStart('/')}"
			}
			MangaPage(
				id = generateUid("${chapter.url}#$index"),
				url = url,
				preview = null,
				source = source,
			)
		}
	}

	private fun parseChapterSlugAndNumber(chapterUrl: String): Pair<String, Float>? {
		if (chapterUrl.contains(LEGACY_DELIMITER)) {
			val parts = chapterUrl.split(LEGACY_DELIMITER, limit = 2)
			val slug = parts.getOrNull(0)?.nullIfEmpty() ?: return null
			val num = parts.getOrNull(1)?.toFloatOrNull() ?: return null
			return slug to num
		}
		val segments = chapterUrl.trim('/').split('/')
		val slug = segments.getOrNull(1)?.nullIfEmpty() ?: return null
		val num = segments.getOrNull(2)?.substringAfter("chapter-")?.toFloatOrNull() ?: return null
		return slug to num
	}

	private fun parsePagePaths(pagesString: String): List<String> {
		val parsed = runCatching { JSONTokener(pagesString).nextValue() }.getOrNull() ?: return emptyList()
		return when (parsed) {
			is JSONObject -> {
				if (parsed.has("i")) {
					val prefix = parsed.optString("p").trim().trimStart('/')
					val arr = parsed.optJSONArray("i") ?: return emptyList()
					List(arr.length()) { idx -> arr.optString(idx).trim().trimStart('/') }
						.filter { it.isNotEmpty() }
						.map { "$prefix$it" }
				} else {
					val keys = parsed.keys().asSequence()
						.sortedWith(compareBy<String> { it.toIntOrNull() ?: Int.MAX_VALUE }.thenBy { it })
						.toList()
					keys.mapNotNull { key -> parsed.optString(key).trim().nullIfEmpty() }
				}
			}
			is JSONArray -> {
				List(parsed.length()) { idx -> parsed.optString(idx).trim() }
					.filter { it.isNotBlank() }
			}
			else -> emptyList()
		}
	}

	private suspend fun decryptPages(pages: String): String {
		val cryptoUrl = "https://$domain/api/chapter-crypto"
		val cryptoJson = webClient.httpGet(cryptoUrl, getApiHeaders()).parseJson()
		val parts = pages.split(':')
		if (parts.size < 6) {
			throw ParseException("Invalid encrypted pages format", cryptoUrl)
		}
		val keyId = parts[2]
		val iv = parts[3]
		val authTag = parts[4]
		val ciphertext = parts[5]

		val keysObj = cryptoJson.optJSONObject("keys")
		val keyData = keysObj?.getStringOrNull(keyId)
			?: cryptoJson.getStringOrNull("key")?.takeIf {
				val respKeyId = cryptoJson.getStringOrNull("keyId")
				respKeyId == null || respKeyId == keyId
			}
			?: throw GeneralSecurityException("Key not found for keyId: $keyId")

		val decoder = Base64.getUrlDecoder()
		val keyBytes = decoder.decode(keyData)
		val ivBytes = decoder.decode(iv)
		val authTagBytes = decoder.decode(authTag)
		val cipherBytes = decoder.decode(ciphertext)

		val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
			init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, ivBytes))
		}
		return cipher.doFinal(cipherBytes + authTagBytes).decodeToString()
	}

	private suspend fun postGraphQl(query: String, refreshUrl: String?): JSONObject {
		val first = executeGraphQl(query)
		first.data?.let { return it }
		val firstErr = first.errorMessage ?: "MangaHub API request failed"
		if (!API_ERROR_REGEX.containsMatchIn(firstErr)) {
			throw ParseException(firstErr, graphqlEndpoint)
		}

		val oldKey = apiKey
		refreshApiKey(refreshUrl, oldKey)
		if (apiKey != oldKey) {
			val second = executeGraphQl(query)
			second.data?.let { return it }
			val secondErr = second.errorMessage ?: firstErr
			if (!API_ERROR_REGEX.containsMatchIn(secondErr)) {
				throw ParseException(secondErr, graphqlEndpoint)
			}
		}

		apiKey = generateRandomKey()
		val third = executeGraphQl(query)
		third.data?.let { return it }
		throw ParseException(third.errorMessage ?: firstErr, graphqlEndpoint)
	}

	private suspend fun executeGraphQl(query: String): GraphQlResult {
		context.cookieJar.insertCookies(domain, "mhub_access=$apiKey")
		val payload = JSONObject().put("query", query)
		val response = webClient.httpPost(
			graphqlEndpoint.toHttpUrl(),
			payload,
			getApiHeaders(),
		).parseJson()

		val errors = response.optJSONArray("errors")
		if (errors == null || errors.length() == 0) {
			val data = response.optJSONObject("data")
			return if (data != null) {
				GraphQlResult(data = data, errorMessage = null)
			} else {
				GraphQlResult(data = null, errorMessage = "MangaHub API response has no data")
			}
		}

		val message = buildString {
			for (i in 0 until errors.length()) {
				val text = errors.optJSONObject(i)?.optString("message").orEmpty()
				if (text.isBlank()) continue
				if (isNotBlank()) append('\n')
				append(text)
			}
		}.ifBlank { errors.toString() }
		return GraphQlResult(data = null, errorMessage = message)
	}

	private suspend fun refreshApiKey(refreshUrl: String?, oldKey: String) = refreshMutex.withLock {
		if (apiKey != oldKey) return@withLock
		val targetUrl = (refreshUrl?.takeIf { it.isNotBlank() }
			?: "https://$domain/chapter/martial-peak/chapter-${Random.nextInt(1000, 3000)}").toHttpUrl()
		val slug = targetUrl.pathSegments.getOrNull(1)
		val referer = if (!slug.isNullOrBlank()) "https://$domain/manga/$slug" else "https://$domain/"
		val headers = getRequestHeaders().newBuilder()
			.set("Referer", referer)
			.build()

		val noRedirectClient = context.httpClient.newBuilder()
			.followRedirects(false)
			.build()

		for (attempt in 1..2) {
			val urlStr = if (attempt == 1) "$targetUrl?reloadKey=1" else targetUrl.toString()
			val req = Request.Builder()
				.url(urlStr)
				.get()
				.tag(MangaSource::class.java, source)
				.headers(headers)
				.build()
			val returnedKey = runCatchingCancellable {
				noRedirectClient.newCall(req).await().use { res ->
					res.headers("Set-Cookie")
						.firstNotNullOfOrNull { API_COOKIE_REGEX.find(it)?.groupValues?.get(1) }
				}
			}.getOrNull()

			if (!returnedKey.isNullOrEmpty() && returnedKey != oldKey) {
				apiKey = returnedKey
				context.cookieJar.insertCookies(domain, "mhub_access=$returnedKey")
				return@withLock
			}
		}
	}

	private fun getApiHeaders(): Headers = getRequestHeaders().newBuilder()
		.set("Accept", "application/json")
		.set("Content-Type", "application/json")
		.set("x-mhub-access", apiKey)
		.build()

	private fun generateRandomKey(): String =
		Random.nextBytes(16).joinToString("") { "%02x".format(Locale.ROOT, it) }

	private fun parseInstant(raw: String?): Long {
		if (raw.isNullOrBlank()) return 0L
		return runCatching { Instant.parse(raw).toEpochMilli() }.getOrDefault(0L)
	}

	private fun String.gqlEscape(): String =
		replace("\\", "\\\\")
			.replace("\"", "\\\"")
			.replace("\n", " ")
			.replace("\r", " ")

	private fun Float.toNumberText(): String =
		if (this % 1f == 0f) this.toInt().toString() else this.toString()

	private fun searchQuery(
		mangaSource: String,
		query: String,
		genre: String,
		order: String,
		hideNsfw: Boolean,
		page: Int,
	): String = """
		{
			search(x: $mangaSource, q: "${query.gqlEscape()}", genre: "${genre.gqlEscape()}", mod: $order, hideNSFW: $hideNsfw, hideYaoi: false, offset: ${(page - 1) * PAGE_SIZE}) {
				rows {
					title,
					slug,
					image
				}
			}
		}
	""".trimIndent()

	private fun mangaQuery(mangaSource: String, slug: String): String = """
		{
			manga(x: $mangaSource, slug: "${slug.gqlEscape()}") {
				title,
				slug,
				status,
				image,
				author,
				artist,
				genres,
				description,
				alternativeTitle,
				chapters {
					number,
					title,
					date
				}
			}
		}
	""".trimIndent()

	private fun pagesQuery(mangaSource: String, slug: String, number: Float): String = """
		{
			chapter(x: $mangaSource, slug: "${slug.gqlEscape()}", number: $number) {
				pages,
				mangaID,
				number
			}
		}
	""".trimIndent()

	private class GraphQlResult(
		val data: JSONObject?,
		val errorMessage: String?,
	)

	private companion object {
		const val PAGE_SIZE = 30
		const val IMG_CDN = "https://imgx.mghcdn.com"
		const val THUMB_CDN = "https://thumb.mghcdn.com"
		const val LEGACY_DELIMITER = "::"

		val API_COOKIE_REGEX = Regex("mhub_access=([^;]+)")
		val SPACE_REGEX = Regex("\\s+")
		val NON_ALNUM_REGEX = Regex("[^a-z0-9]+")
		val API_ERROR_REGEX = Regex("""rate\s*limit|api\s*key\s*(?:invalid)?|encryption(?:\s*error)?|mhub_access""", RegexOption.IGNORE_CASE)

		val GENRES_QUERY = """
			{
				genres {
					title,
					slug,
					group
				}
			}
		""".trimIndent()
	}
}
