package org.koitharu.kotatsu.parsers.site.madara.es

import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.model.MangaParserSource
import org.koitharu.kotatsu.parsers.model.MangaTag
import org.koitharu.kotatsu.parsers.site.madara.MadaraParser
import org.koitharu.kotatsu.parsers.util.attrOrNull
import org.koitharu.kotatsu.parsers.util.mapNotNullToSet
import org.koitharu.kotatsu.parsers.util.parseHtml
import org.koitharu.kotatsu.parsers.util.selectFirstOrThrow
import org.koitharu.kotatsu.parsers.util.textOrNull
import org.koitharu.kotatsu.parsers.util.toTitleCase

@MangaSourceParser("YURIONLINE", "YuriOnline", "es")
internal class YuriOnline(context: MangaLoaderContext) :
	MadaraParser(context, MangaParserSource.YURIONLINE, "yuri-online.com", 42) {

	override suspend fun fetchAvailableTags(): Set<MangaTag> {
		val doc = webClient.httpGet("https://$domain/$listUrl").parseHtml()
		val root = doc.body().selectFirstOrThrow("div.form-group.checkbox-group")
		val list = root.select("div.checkbox")
		val keySet = HashSet<String>(list.size)
		return list.mapNotNullToSet { div ->
			val input = div.selectFirst("input[name='genre[]']") ?: return@mapNotNullToSet null
			val label = div.selectFirst("label") ?: return@mapNotNullToSet null
			val key = input.attrOrNull("value")?.trim() ?: return@mapNotNullToSet null
			if (key.isEmpty() || !keySet.add(key)) {
				return@mapNotNullToSet null
			}
			MangaTag(
				key = key,
				title = (label.textOrNull() ?: key).toTitleCase(sourceLocale),
				source = source,
			)
		}
	}
}
