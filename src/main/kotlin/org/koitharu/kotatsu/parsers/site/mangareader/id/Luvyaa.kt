package org.koitharu.kotatsu.parsers.site.mangareader.id

import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import org.jsoup.nodes.Element
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.bitmap.Bitmap
import org.koitharu.kotatsu.parsers.bitmap.Rect
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.PagedMangaParser
import org.koitharu.kotatsu.parsers.exception.ParseException
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.util.*
import java.text.SimpleDateFormat
import java.util.*

@MangaSourceParser("LUVYAA", "Luvyaa", "id", ContentType.HENTAI)
internal class Luvyaar(context: MangaLoaderContext) :
	PagedMangaParser(context, MangaParserSource.LUVYAA, pageSize = 24) {

	override val configKeyDomain = ConfigKey.Domain("v7.luvyaa.co")

	override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
		super.onCreateConfig(keys)
		keys.add(userAgentKey)
	}

	override fun getRequestHeaders(): Headers = super.getRequestHeaders().newBuilder()
		.set("Referer", "https://$domain/")
		.build()

	override val availableSortOrders: Set<SortOrder> =
		EnumSet.of(SortOrder.UPDATED, SortOrder.POPULARITY, SortOrder.RATING, SortOrder.ALPHABETICAL)

	override val filterCapabilities: MangaListFilterCapabilities
		get() = MangaListFilterCapabilities(
			isMultipleTagsSupported = true,
			isSearchSupported = true,
		)

	override suspend fun getFilterOptions() = MangaListFilterOptions(
		availableTags = fetchTags(),
		availableStates = EnumSet.of(MangaState.ONGOING, MangaState.FINISHED, MangaState.PAUSED, MangaState.ABANDONED),
		availableContentTypes = EnumSet.of(ContentType.MANGA, ContentType.MANHWA, ContentType.MANHUA),
	)

	private suspend fun fetchTags(): Set<MangaTag> {
		val doc = webClient.httpGet("https://$domain/komik").parseHtml()
		return doc.select("input[name=genres]").mapNotNullTo(LinkedHashSet()) { input ->
			val title = input.parent()?.text().orEmpty()
			if (title.isEmpty()) null else MangaTag(key = input.attr("value"), title = title, source = source)
		}
	}

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		val query = filter.query
		val url = "https://$domain".toHttpUrl().newBuilder()
		if (!query.isNullOrEmpty()) {
			url.addPathSegment("cari").addQueryParameter("q", query)
		} else {
			url.addPathSegment("komik")
			url.addQueryParameter(
				"sort",
				when (order) {
					SortOrder.POPULARITY -> "popular"
					SortOrder.RATING -> "rating"
					SortOrder.ALPHABETICAL -> "title"
					else -> "latest"
				},
			)
			if (filter.tags.size == 1) {
				url.addQueryParameter("genre", filter.tags.first().slug())
			} else if (filter.tags.size > 1) {
				filter.tags.forEach { url.addQueryParameter("genres", it.slug()) }
				url.addQueryParameter("genreMode", "and")
			}
			filter.states.firstOrNull()?.let {
				val status = when (it) {
					MangaState.ONGOING -> "ongoing"
					MangaState.FINISHED -> "completed"
					MangaState.PAUSED -> "hiatus"
					MangaState.ABANDONED -> "cancelled"
					else -> null
				}
				if (status != null) url.addQueryParameter("status", status)
			}
			filter.types.firstOrNull()?.let { url.addQueryParameter("type", it.name.lowercase(Locale.ROOT)) }
		}
		if (page > 1) url.addQueryParameter("page", page.toString())

		val doc = webClient.httpGet(url.build()).parseHtml()
		return doc.select("article.ui-card").mapNotNull { card ->
			val link = card.selectFirst("a[href^=/komik/]") ?: return@mapNotNull null
			val href = link.attr("href")
			val img = card.selectFirst("img")
			val rating = link.selectFirst("span:has(> svg.fill-current)")?.ownText()?.toFloatOrNull()
			Manga(
				id = generateUid(href),
				title = card.selectFirst("h3")?.text() ?: img?.attr("alt").orEmpty(),
				altTitles = emptySet(),
				url = href,
				publicUrl = href.toAbsoluteUrl(domain),
				rating = rating?.div(10f) ?: RATING_UNKNOWN,
				contentRating = if (link.select("span").any { it.ownText() == "18+" }) ContentRating.ADULT else null,
				coverUrl = img?.attr("src")?.toAbsoluteUrl(domain),
				tags = emptySet(),
				state = null,
				authors = emptySet(),
				source = source,
			)
		}
	}

	private fun MangaTag.slug(): String = if (key.all { it.isDigit() }) {
		title.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]+"), "-").trim('-')
	} else {
		key
	}

	override suspend fun getDetails(manga: Manga): Manga {
		val doc = webClient.httpGet(manga.url.toAbsoluteUrl(domain)).parseHtml()
		val info = doc.select("dl > div").associate {
			it.selectFirst("dt")?.text().orEmpty() to it.selectFirst("dd")?.text().orEmpty()
		}
		val dateFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT).apply {
			timeZone = TimeZone.getTimeZone("UTC")
		}
		val rows = doc.select("#chapter-list-container a.chapter-row").toList()
		val lockedUrls = rows.filter { it.isLocked() }.mapTo(HashSet()) { it.attr("href") }
		val comicId = doc.selectFirst("#chapter-explorer-section")?.attr("data-comic-public-id").orEmpty()
		val chapters = if (comicId.isNotEmpty()) {
			fetchChapters(comicId).mapChapters { index, item ->
				val href = "/baca/${item.getString("publicId")}"
				val number = item.optString("chapterNumber").toFloatOrNull()
				val freeAt = if (item.isNull("freeAt")) 0L else dateFormat.parseSafe(item.optString("freeAt"))
				val premium = item.optBoolean("isPremium") && (freeAt == 0L || freeAt > System.currentTimeMillis())
				newChapter(
					href = href,
					rawNumber = number?.toString()?.removeSuffix(".0") ?: item.optString("chapterNumber"),
					number = number ?: (index + 1f),
					locked = premium || href in lockedUrls,
					uploadDate = dateFormat.parseSafe(item.optString("createdAt")),
				)
			}
		} else {
			rows.asReversed().mapChapters { index, row ->
				val href = row.attr("href")
				val rawNumber = row.attr("data-chapter-num")
				newChapter(
					href = href,
					rawNumber = rawNumber,
					number = rawNumber.toFloatOrNull() ?: (index + 1f),
					locked = href in lockedUrls,
					uploadDate = dateFormat.parseSafe(row.selectFirst("time")?.attr("datetime")),
				)
			}
		}
		return manga.copy(
			title = doc.selectFirst("h1")?.text() ?: manga.title,
			altTitles = doc.selectFirst("h1 + p")?.text()
				?.split(" / ")?.filter { it.isNotBlank() }?.toSet().orEmpty(),
			coverUrl = doc.selectFirst(".ui-detail-poster img")?.attr("src")?.toAbsoluteUrl(domain) ?: manga.coverUrl,
			description = doc.selectFirst("#comic-synopsis-text")?.text(),
			tags = doc.select("a[href^=/genre/]").mapTo(LinkedHashSet()) {
				MangaTag(key = it.attr("href").substringAfterLast('/'), title = it.text(), source = source)
			},
			state = when (info["Status"]?.lowercase(Locale.ROOT)) {
				"ongoing" -> MangaState.ONGOING
				"tamat", "completed" -> MangaState.FINISHED
				"hiatus" -> MangaState.PAUSED
				"dibatalkan", "cancelled" -> MangaState.ABANDONED
				else -> null
			},
			authors = listOfNotNull(info["Penulis"], info["Ilustrator"]).filter { it.isNotBlank() }.toSet(),
			chapters = chapters,
		)
	}

	private suspend fun fetchChapters(comicId: String): List<JSONObject> {
		val result = ArrayList<JSONObject>()
		var page = 1
		do {
			val url = "https://$domain/api/v1/comics/$comicId/chapters?page=$page&limit=100&order=asc"
			val data = webClient.httpGet(url).parseJson().getJSONObject("data")
			val items = data.getJSONArray("items")
			for (i in 0 until items.length()) {
				result.add(items.getJSONObject(i))
			}
			page++
		} while (data.optBoolean("hasMore") && items.length() > 0 && page <= 100)
		return result
	}

	private fun newChapter(
		href: String,
		rawNumber: String,
		number: Float,
		locked: Boolean,
		uploadDate: Long,
	) = MangaChapter(
		id = generateUid(href),
		title = "${if (locked) "🔒 " else ""}Chapter $rawNumber",
		number = number,
		volume = 0,
		url = href,
		scanlator = null,
		uploadDate = uploadDate,
		branch = null,
		source = source,
	)

	// Chapter terkunci tetap ditampilkan, hanya diberi gembok
	private fun Element.isLocked(): Boolean =
		selectFirst("svg path[d^=M12 15v2], [title*=Terkunci], [aria-label*=Terkunci]") != null ||
			text().contains("Premium", ignoreCase = true) ||
			text().contains("Koin", ignoreCase = true)

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
		val chapterUrl = chapter.url.toAbsoluteUrl(domain)
		val chapterId = chapter.url.trimEnd('/').substringAfterLast('/')
		val request = Request.Builder()
			.url("https://$domain/api/v1/chapters/$chapterId/images")
			.headers(getRequestHeaders())
			.header("Referer", chapterUrl)
			.header("Accept", "application/json")
			.header("x-view-ctx", "1")
			.tag(MangaSource::class.java, source)
			.build()
		val (code, body) = context.httpClient.newCall(request).await().use { it.code to it.body.string() }
		val json = runCatching { JSONObject(body) }.getOrNull()
		if (json == null || !json.optBoolean("success")) {
			val error = json?.optJSONObject("error")
			if (error?.optString("code") == "CHALLENGE_REQUIRED") {
				context.requestBrowserAction(this, chapterUrl)
			}
			throw ParseException(
				error?.optString("message")?.nullIfEmpty() ?: "Gagal memuat gambar (HTTP $code)",
				chapterUrl,
			)
		}
		val images = json.getJSONObject("data").getJSONArray("images")
		return (0 until images.length())
			.map { images.getJSONObject(it) }
			.sortedBy { it.optInt("pageNumber") }
			.mapNotNull { item ->
				val number = item.optInt("pageNumber")
				val encrypted = item.optString("eu")
				val url = if (encrypted.isNotEmpty()) {
					decryptUrl(encrypted, chapterId, number)
				} else {
					item.optString("url").nullIfEmpty()
				} ?: return@mapNotNull null
				val key = item.optString("sk")
				val scramble = if (key.isNotEmpty()) {
					decryptKey(key, chapterId, number)
						?: throw ParseException("Kunci gambar tidak dikenali", chapterUrl)
				} else {
					item.optJSONObject("scramble")?.let {
						val v = it.getInt("v")
						Scramble(v, it.getLong("s").toInt(), it.getInt(if (v == 1) "n" else "c"), it.optInt("r"))
					}
				}
				val absolute = url.toAbsoluteUrl(domain)
				MangaPage(
					id = generateUid("$chapterId/$number"),
					url = if (scramble == null) {
						absolute
					} else {
						"$absolute#lvs=${scramble.v},${scramble.seed},${scramble.a},${scramble.b}"
					},
					preview = null,
					source = source,
				)
			}
	}

	override fun intercept(chain: Interceptor.Chain): Response {
		val fragment = chain.request().url.fragment
		val response = chain.proceed(chain.request())
		if (fragment == null || !fragment.startsWith("lvs=") || !response.isSuccessful) {
			return response
		}
		val values = fragment.removePrefix("lvs=").split(',').map { it.toInt() }
		return context.redrawImageResponse(response) { bitmap ->
			unscramble(bitmap, Scramble(values[0], values[1], values[2], values[3]))
		}
	}

	private fun unscramble(bitmap: Bitmap, s: Scramble): Bitmap {
		val width = bitmap.width
		val height = bitmap.height
		val result = context.createBitmap(width, height)
		fun copy(sx: Int, sy: Int, w: Int, h: Int, dx: Int, dy: Int) {
			if (w > 0 && h > 0) {
				result.drawBitmap(bitmap, Rect(sx, sy, sx + w, sy + h), Rect(dx, dy, dx + w, dy + h))
			}
		}
		copy(0, 0, width, height, 0, 0)

		if (s.v == 1) {
			val parts = s.a.coerceIn(4, 20)
			val stripHeight = height / parts / 8 * 8
			if (height < 16 || stripHeight < 8) return result
			val count = minOf(parts, height / stripHeight)
			if (count < 2) return result
			val order = shuffleMulberry(s.seed, count)
			for (i in 0 until count) {
				copy(0, i * stripHeight, width, stripHeight, 0, order[i] * stripHeight)
			}
		} else {
			val gridCols = s.a.coerceIn(2, 10)
			val gridRows = s.b.coerceIn(2, 10)
			if (width < 8 || height < 8) return result
			val tileWidth = width / gridCols / 8 * 8
			val tileHeight = height / gridRows / 8 * 8
			if (tileWidth < 8 || tileHeight < 8) return result
			val cols = minOf(gridCols, width / tileWidth)
			val count = cols * minOf(gridRows, height / tileHeight)
			if (count < 2) return result
			val order = if (s.v == 3) shuffleMurmur(s.seed, count) else shuffleMulberry(s.seed, count)
			for (i in 0 until count) {
				val target = order[i]
				copy(
					i % cols * tileWidth, i / cols * tileHeight, tileWidth, tileHeight,
					target % cols * tileWidth, target / cols * tileHeight,
				)
			}
		}
		return result
	}

	private class Scramble(val v: Int, val seed: Int, val a: Int, val b: Int)

	private fun keyStream(label: String, size: Int): ByteArray {
		var hash = 0x811c9dc5.toInt()
		for (c in label) hash = (hash xor c.code) * 16777619
		return ByteArray(size) {
			hash += 0x9E3779B9.toInt()
			mix(hash).toByte()
		}
	}

	private fun mix(value: Int): Int {
		var x = value
		x = (x xor (x ushr 16)) * 0x85EBCA6B.toInt()
		x = (x xor (x ushr 13)) * 0xC2B2AE35.toInt()
		return x xor (x ushr 16)
	}

	private fun checksum(data: ByteArray, size: Int): Int {
		var sum = 167
		for (i in 0 until size) {
			sum = sum xor (data[i].toInt() and 0xff)
			sum = ((sum shl 3) or (sum ushr 5)) and 0xff
		}
		return sum
	}

	private fun unmask(value: String, label: String): ByteArray? {
		val data = runCatching { Base64.getUrlDecoder().decode(value.trim()) }.getOrNull() ?: return null
		val stream = keyStream(label, data.size)
		return ByteArray(data.size) { (data[it].toInt() xor stream[it].toInt()).toByte() }
	}

	private fun decryptUrl(value: String, chapterId: String, page: Int): String? {
		val data = unmask(value, "$chapterId:$page:lvu1") ?: return null
		if (data.size < 3 || data[0].toInt() != 1) return null
		if ((data.last().toInt() and 0xff) != checksum(data, data.size - 1)) return null
		return String(data, 1, data.size - 2, Charsets.UTF_8).nullIfEmpty()
	}

	private fun decryptKey(value: String, chapterId: String, page: Int): Scramble? {
		val data = unmask(value, "$chapterId:$page:lv3k") ?: return null
		if (data.size != 9 || data[3].toInt() != 0) return null
		if ((data[8].toInt() and 0xff) != checksum(data, 8)) return null
		var seed = 0
		for (i in 4..7) seed = (seed shl 8) or (data[i].toInt() and 0xff)
		return Scramble(data[0].toInt(), seed, data[1].toInt(), data[2].toInt())
	}

	private fun shuffle(size: Int, random: (bound: Int) -> Int): IntArray {
		val order = IntArray(size) { it }
		for (i in size - 1 downTo 1) {
			val j = random(i + 1)
			val tmp = order[i]
			order[i] = order[j]
			order[j] = tmp
		}
		if (size > 1 && order.indices.all { order[it] == it }) {
			order[0] = 1
			order[1] = 0
		}
		return order
	}

	private fun shuffleMurmur(seed: Int, size: Int): IntArray {
		var state = seed
		return shuffle(size) { bound ->
			state += 0x9E3779B9.toInt()
			((mix(state).toLong() and 0xffffffffL) % bound).toInt()
		}
	}

	private fun shuffleMulberry(seed: Int, size: Int): IntArray {
		var state = seed
		return shuffle(size) { bound ->
			state += 0x6D2B79F5
			var t = (state xor (state ushr 15)) * (state or 1)
			t = (t + (t xor (t ushr 7)) * (t or 61)) xor t
			val unsigned = (t xor (t ushr 14)).toLong() and 0xffffffffL
			(unsigned / 4294967296.0 * bound).toInt()
		}
	}

}
