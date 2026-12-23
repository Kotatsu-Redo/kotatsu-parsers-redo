package org.koitharu.kotatsu.parsers.site.iken.ar

import org.json.JSONArray
import org.json.JSONObject
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.model.Manga
import org.koitharu.kotatsu.parsers.model.MangaChapter
import org.koitharu.kotatsu.parsers.model.MangaPage
import org.koitharu.kotatsu.parsers.model.MangaParserSource
import org.koitharu.kotatsu.parsers.model.MangaState
import org.koitharu.kotatsu.parsers.model.MangaTag
import org.koitharu.kotatsu.parsers.model.RATING_UNKNOWN
import org.koitharu.kotatsu.parsers.site.iken.IkenParser
import org.koitharu.kotatsu.parsers.util.generateUid
import org.koitharu.kotatsu.parsers.util.json.asTypedList
import org.koitharu.kotatsu.parsers.util.json.getBooleanOrDefault
import org.koitharu.kotatsu.parsers.util.json.getFloatOrDefault
import org.koitharu.kotatsu.parsers.util.json.getIntOrDefault
import org.koitharu.kotatsu.parsers.util.json.getStringOrNull
import org.koitharu.kotatsu.parsers.util.json.mapJSONNotNullToSet
import org.koitharu.kotatsu.parsers.util.mapChapters
import org.koitharu.kotatsu.parsers.util.parseHtml
import org.koitharu.kotatsu.parsers.util.parseJson
import org.koitharu.kotatsu.parsers.util.parseJsonArray
import org.koitharu.kotatsu.parsers.util.parseSafe
import org.koitharu.kotatsu.parsers.util.src
import org.koitharu.kotatsu.parsers.util.toAbsoluteUrl
import org.koitharu.kotatsu.parsers.util.toTitleCase
import org.koitharu.kotatsu.parsers.util.urlEncoded
import java.text.SimpleDateFormat
import java.util.Locale

@MangaSourceParser("AZORAMOON", "Azorafly", "ar")
internal class Azoramoon(context: MangaLoaderContext) :
	IkenParser(context, MangaParserSource.AZORAMOON, "azorafly.com", 18, true) {

	override fun parseMangaList(json: JSONObject): List<Manga> {
		val posts = json.getJSONArray("posts")
		val filtered = JSONArray()
		for (i in 0 until posts.length()) {
			val item = posts.getJSONObject(i)
			val isNovel = item.getBooleanOrDefault("isNovel", false) ||
				item.getStringOrNull("seriesType").equals("NOVEL", ignoreCase = true) ||
				item.getStringOrNull("slug")?.contains("novel", ignoreCase = true) == true
			if (!isNovel) {
				filtered.put(item)
			}
		}
		return super.parseMangaList(JSONObject().put("posts", filtered))
	}

	override suspend fun getDetails(manga: Manga): Manga {
		val seriesSlug = manga.url.substringAfter("/series/").substringBefore('/')
		val json = webClient.httpGet("https://$defaultDomain/api/post?postSlug=${seriesSlug.urlEncoded()}").parseJson()
		val post = json.getJSONObject("post")
		val postId = post.getLong("id")
		val totalCount = json.getIntOrDefault("totalChapterCount", 0)
		val embedded = post.optJSONArray("chapters")
		val chaptersArray = if (embedded != null && embedded.length() > 0 && embedded.length() >= totalCount) {
			embedded
		} else {
			webClient.httpGet("https://$defaultDomain/api/chapters?postId=$postId&skip=0&take=900&order=desc&userid=")
				.parseJson()
				.getJSONObject("post")
				.getJSONArray("chapters")
		}
		val dateFormat = SimpleDateFormat(datePattern, Locale.ENGLISH)
		val chapters = chaptersArray.asTypedList<JSONObject>().mapChapters(reversed = true) { _, it ->
			if (it.isLocked()) return@mapChapters null
			val chapterUrl = "/series/$seriesSlug/${it.getString("slug")}"
			MangaChapter(
				id = it.getLong("id"),
				title = it.getStringOrNull("title"),
				number = it.getFloatOrDefault("number", 0f),
				volume = 0,
				url = chapterUrl,
				scanlator = null,
				uploadDate = dateFormat.parseSafe(it.getStringOrNull("createdAt")?.substringBefore("T")),
				branch = null,
				source = source,
			)
		}
		val tags = post.optJSONArray("genres")?.mapJSONNotNullToSet { genre ->
			val id = genre.getStringOrNull("id") ?: return@mapJSONNotNullToSet null
			val name = genre.getStringOrNull("name")?.trim()?.takeIf { it.isNotEmpty() }
				?: return@mapJSONNotNullToSet null
			MangaTag(
				key = id,
				title = name.toTitleCase(sourceLocale),
				source = source,
			)
		}.orEmpty()
		val rating = post.getFloatOrDefault("averageRating", 0f)
		return manga.copy(
			title = post.getStringOrNull("postTitle") ?: manga.title,
			altTitles = setOfNotNull(post.getStringOrNull("alternativeTitles")).ifEmpty { manga.altTitles },
			coverUrl = post.getStringOrNull("featuredImage") ?: manga.coverUrl,
			rating = if (rating > 0f) (rating / 10f).coerceAtMost(1f) else RATING_UNKNOWN,
			state = when (post.getStringOrNull("seriesStatus")?.uppercase()) {
				"ONGOING", "MASS_RELEASED" -> MangaState.ONGOING
				"COMPLETED" -> MangaState.FINISHED
				"HIATUS" -> MangaState.PAUSED
				"CANCELLED", "DROPPED" -> MangaState.ABANDONED
				"COMING_SOON" -> MangaState.UPCOMING
				else -> manga.state
			},
			authors = setOfNotNull(post.getStringOrNull("author"), post.getStringOrNull("artist"))
				.ifEmpty { manga.authors },
			tags = tags.ifEmpty { manga.tags },
			description = post.getStringOrNull("postContent") ?: manga.description,
			chapters = chapters,
		)
	}

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
		val fullUrl = chapter.url.toAbsoluteUrl(domain)
		val doc = webClient.httpGet(fullUrl).parseHtml()
		if (doc.selectFirst("svg.lucide-lock") != null) {
			throw Exception("Need to unlock chapter!")
		}
		return doc.select("img[data-reader-page-image]").mapNotNull { img ->
			val url = img.src() ?: return@mapNotNull null
			MangaPage(
				id = generateUid(url),
				url = url,
				preview = null,
				source = source,
			)
		}
	}

	override suspend fun fetchAvailableTags(): Set<MangaTag> {
		val array = webClient.httpGet("https://$defaultDomain/api/genres").parseJsonArray()
		val seenTitles = HashSet<String>(array.length())
		return array.mapJSONNotNullToSet { genre ->
			val id = genre.getStringOrNull("id") ?: return@mapJSONNotNullToSet null
			val title = genre.getStringOrNull("name")?.trim()?.takeIf { it.isNotEmpty() }
				?.toTitleCase(sourceLocale) ?: return@mapJSONNotNullToSet null
			if (!seenTitles.add(title)) return@mapJSONNotNullToSet null
			MangaTag(
				key = id,
				title = title,
				source = source,
			)
		}
	}

	private fun JSONObject.isLocked(): Boolean =
		getBooleanOrDefault("isLocked", false) ||
			getBooleanOrDefault("isTimeLocked", false) ||
			(!getBooleanOrDefault("chapterPurchased", false) && getIntOrDefault("price", 0) != 0)
}
