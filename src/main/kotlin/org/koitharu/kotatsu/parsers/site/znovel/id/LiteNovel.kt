package org.koitharu.kotatsu.parsers.site.znovel.id

import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.model.ContentRating
import org.koitharu.kotatsu.parsers.model.ContentType
import org.koitharu.kotatsu.parsers.model.Manga
import org.koitharu.kotatsu.parsers.model.MangaParserSource
import org.koitharu.kotatsu.parsers.model.MangaState
import org.koitharu.kotatsu.parsers.model.MangaTag
import org.koitharu.kotatsu.parsers.model.RATING_UNKNOWN
import org.koitharu.kotatsu.parsers.model.SortOrder
import org.koitharu.kotatsu.parsers.site.znovel.ZNovelParser
import org.koitharu.kotatsu.parsers.util.attrAsAbsoluteUrlOrNull
import org.koitharu.kotatsu.parsers.util.nullIfEmpty
import java.util.EnumSet
import java.util.Locale

@MangaSourceParser("LITENOVEL", "LiteNovel", "id", ContentType.NOVEL)
internal class LiteNovel(context: MangaLoaderContext) :
	ZNovelParser(context, MangaParserSource.LITENOVEL, "litenovel.id", "LiteNovel") {

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.UPDATED,
		SortOrder.NEWEST,
		SortOrder.POPULARITY,
		SortOrder.ALPHABETICAL,
	)

	override val authorSearchSupported: Boolean = false

	override val chapterDatePattern: String = "MMMM d, yyyy"

	override val includeAuthorYearTypeParams: Boolean = false

	override val throwOnMultipleStates: Boolean = true

	override val useKeyAsTagLabelFallback: Boolean = true

	override fun sortParam(order: SortOrder): String = when (order) {
		SortOrder.NEWEST -> "latest"
		SortOrder.POPULARITY -> "popular"
		SortOrder.ALPHABETICAL -> "title"
		else -> "update"
	}

	override fun Element.listTitle(link: Element): String? =
		link.attr("title").trim().nullIfEmpty()
			?: link.text().trim().nullIfEmpty()

	override fun Element.listCoverUrl(): String? =
		selectFirst("img")?.let { img ->
			img.attrAsAbsoluteUrlOrNull("src") ?: img.attrAsAbsoluteUrlOrNull("data-src")
		}

	override fun parseListRating(card: Element): Float =
		parseRating(card.selectFirst(".score")?.text())

	override fun Element.listContentRating(): ContentRating? = null

	override fun Element.listTags(): Set<MangaTag> = emptySet()

	override fun Element.listDescription(): String? =
		selectFirst(".synops p")?.text()?.trim()?.nullIfEmpty()

	override fun parseState(value: String?): MangaState? =
		when (value?.trim()?.lowercase(Locale.ROOT)) {
			"ongoing" -> MangaState.ONGOING
			"completed", "complete", "tamat", "finished" -> MangaState.FINISHED
			"hiatus", "paused" -> MangaState.PAUSED
			else -> null
		}

	override fun chapterRawTitle(a: Element): String? =
		a.attr("title").trim().nullIfEmpty()
			?: a.selectFirst("span:not(.date)")?.text()?.trim()?.nullIfEmpty()
			?: a.text().trim().nullIfEmpty()

	override fun chapterNumber(rawTitle: String?): Float = rawTitle?.let {
		CHAPTER_NUMBER.find(it)?.groupValues?.get(1)?.toFloatOrNull()
			?: VOLUME_NUMBER.find(it)?.groupValues?.get(1)?.toFloatOrNull()
	} ?: 0f

	override fun chapterTitle(rawTitle: String?, seriesTitle: String): String? = rawTitle

	override fun parseDetailTags(doc: Document): Set<MangaTag> =
		doc.select(".series-genres a[href]").mapNotNullTo(LinkedHashSet()) { a ->
			val name = a.text().trim().nullIfEmpty() ?: return@mapNotNullTo null
			val key = a.attr("href").trimEnd('/').substringAfterLast('/').nullIfEmpty() ?: name
			MangaTag(title = name, key = key, source = source)
		}

	override fun parseDetailCover(doc: Document, manga: Manga): String? =
		doc.selectFirst(".series-thumb img")?.let { img ->
			img.attrAsAbsoluteUrlOrNull("src") ?: img.attrAsAbsoluteUrlOrNull("data-src")
		} ?: manga.coverUrl

	override fun parseDetailRating(doc: Document, manga: Manga): Float =
		doc.selectFirst("[itemprop=ratingValue]")?.let { el ->
			parseRating(el.attr("content").ifBlank { el.text() })
		}?.takeIf { it != RATING_UNKNOWN } ?: manga.rating

	override fun selectChapterContainer(doc: Document): Element? =
		doc.selectFirst("div.tldariinggrissendiribrojangancopy")
			?: doc.selectFirst("#content")

	private fun parseRating(text: String?): Float {
		val value = text?.let { RATING_NUMBER.find(it)?.value?.replace(',', '.')?.toFloatOrNull() }
			?: return RATING_UNKNOWN
		return when {
			value <= 0f -> RATING_UNKNOWN
			value <= 1f -> value
			value <= 5f -> (value / 5f).coerceIn(0f, 1f)
			else -> (value / 10f).coerceIn(0f, 1f)
		}
	}

	private companion object {
		val CHAPTER_NUMBER = Regex("""(?i)\b(?:bab|chapter|chap|ch|episode)\s*[-:#]?\s*(\d+(?:\.\d+)?)""")
		val VOLUME_NUMBER = Regex("""(?i)\bvolume\s*[-:#]?\s*(\d+(?:\.\d+)?)""")
		val RATING_NUMBER = Regex("""\d+(?:[.,]\d+)?""")
	}
}
