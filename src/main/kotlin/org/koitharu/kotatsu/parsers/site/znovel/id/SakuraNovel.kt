package org.koitharu.kotatsu.parsers.site.znovel.id

import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.model.ContentType
import org.koitharu.kotatsu.parsers.model.MangaParserSource
import org.koitharu.kotatsu.parsers.model.SortOrder
import org.koitharu.kotatsu.parsers.site.znovel.ZNovelParser
import java.util.EnumSet

@MangaSourceParser("SAKURANOVEL", "SakuraNovel", "id", ContentType.NOVEL)
internal class SakuraNovel(context: MangaLoaderContext) :
	ZNovelParser(context, MangaParserSource.SAKURANOVEL, "sakuranovel.id", "SakuraNovel") {

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.UPDATED, SortOrder.NEWEST, SortOrder.POPULARITY,
		SortOrder.RATING, SortOrder.ALPHABETICAL, SortOrder.ALPHABETICAL_DESC,
	)

	override val decodeBase64ChapterContent: Boolean = true

	override val chapterAdSelectors: String = ".ads, .advertisement, .adsbygoogle, [data-index]"

	override fun selectChapterContainer(doc: Document): Element? =
		doc.selectFirst("#chapter-content")
}
