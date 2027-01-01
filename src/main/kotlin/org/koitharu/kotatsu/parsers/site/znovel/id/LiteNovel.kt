package org.koitharu.kotatsu.parsers.site.znovel.id

import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.model.ContentRating
import org.koitharu.kotatsu.parsers.model.ContentType
import org.koitharu.kotatsu.parsers.model.MangaParserSource
import org.koitharu.kotatsu.parsers.model.MangaTag
import org.koitharu.kotatsu.parsers.model.SortOrder
import org.koitharu.kotatsu.parsers.site.znovel.ZNovelParser
import org.koitharu.kotatsu.parsers.util.nullIfEmpty
import java.util.EnumSet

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

	override fun Element.listTitle(link: Element): String? =
		link.attr("title").trim().nullIfEmpty()
			?: link.text().trim().nullIfEmpty()

	override fun Element.listContentRating(): ContentRating? = null

	override fun Element.listTags(): Set<MangaTag> = emptySet()

	override fun Element.listDescription(): String? =
		selectFirst(".synops p")?.text()?.trim()?.nullIfEmpty()

	override fun chapterRawTitle(a: Element): String? =
		a.attr("title").trim().nullIfEmpty()
			?: a.selectFirst("span:not(.date)")?.text()?.trim()?.nullIfEmpty()
			?: a.text().trim().nullIfEmpty()

	override fun parseDetailTags(doc: Document): Set<MangaTag> =
		doc.select(".series-genres a[href]").mapNotNullTo(LinkedHashSet()) { a ->
			val name = a.text().trim().nullIfEmpty() ?: return@mapNotNullTo null
			val key = a.attr("href").trimEnd('/').substringAfterLast('/').nullIfEmpty() ?: name
			MangaTag(title = name, key = key, source = source)
		}

	override fun selectChapterContainer(doc: Document): Element? =
		doc.selectFirst("div.tldariinggrissendiribrojangancopy")
			?: doc.selectFirst("#content")

}
