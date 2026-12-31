package org.koitharu.kotatsu.parsers.site.znovel.id

import org.jsoup.nodes.Document
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.model.ContentType
import org.koitharu.kotatsu.parsers.model.MangaParserSource
import org.koitharu.kotatsu.parsers.model.MangaTag
import org.koitharu.kotatsu.parsers.model.SortOrder
import org.koitharu.kotatsu.parsers.site.znovel.ZNovelParser
import java.util.EnumSet

@MangaSourceParser("INDOWEBNOVEL", "IndoWebNovel", "id", ContentType.NOVEL)
internal class IndoWebNovel(context: MangaLoaderContext) :
	ZNovelParser(context, MangaParserSource.INDOWEBNOVEL, "indowebnovel.id", "IndoWebNovel") {

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.UPDATED,
		SortOrder.POPULARITY,
		SortOrder.ALPHABETICAL,
		SortOrder.ALPHABETICAL_DESC,
	)

	override val chapterDatePattern: String = "MMMM d, yyyy"

	override fun sortParam(order: SortOrder): String = when (order) {
		SortOrder.ALPHABETICAL -> "title"
		SortOrder.ALPHABETICAL_DESC -> "titlereverse"
		SortOrder.POPULARITY -> "popular"
		SortOrder.UPDATED -> "update"
		else -> "update"
	}

	override fun parseDetailTags(doc: Document): Set<MangaTag> =
		(doc.select(".series-genres a[href]") + doc.select(".series-infolist li a[href*=/tag/]"))
			.mapTo(LinkedHashSet()) { it.toTag() }
}
