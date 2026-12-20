package org.koitharu.kotatsu.parsers.site.madara.en

import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.model.MangaParserSource
import org.koitharu.kotatsu.parsers.model.MangaTag
import org.koitharu.kotatsu.parsers.site.madara.MadaraParser
import org.koitharu.kotatsu.parsers.util.attrOrNull
import org.koitharu.kotatsu.parsers.util.mapNotNullToSet
import org.koitharu.kotatsu.parsers.util.parseHtml
import org.koitharu.kotatsu.parsers.util.toTitleCase

@MangaSourceParser("MANHUAUS", "ManhuaUs", "en")
internal class Manhuaus(context: MangaLoaderContext) :
	MadaraParser(context, MangaParserSource.MANHUAUS, "manhuaus.club") {

	override val withoutAjax: Boolean
		get() = true

	override suspend fun fetchAvailableTags(): Set<MangaTag> {
		val doc = webClient.httpGet("https://$domain/$listUrl").parseHtml()
		return doc.select("div#gchips a[href*=$tagPrefix]").mapNotNullToSet { a ->
			val href = a.attrOrNull("href")?.removeSuffix("/")?.substringAfterLast(tagPrefix, "")
				?.takeIf { it.isNotEmpty() } ?: return@mapNotNullToSet null
			MangaTag(
				key = href,
				title = a.ownText().toTitleCase(sourceLocale),
				source = source,
			)
		}
	}
}
