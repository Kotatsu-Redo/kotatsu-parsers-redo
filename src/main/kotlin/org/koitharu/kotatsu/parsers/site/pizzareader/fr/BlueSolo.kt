package org.koitharu.kotatsu.parsers.site.pizzareader.fr

import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.model.MangaParserSource
import org.koitharu.kotatsu.parsers.site.pizzareader.PizzaReaderParser

@MangaSourceParser("BLUESOLO", "BlueSolo", "fr")
internal class BlueSolo(context: MangaLoaderContext) :
	PizzaReaderParser(context, MangaParserSource.BLUESOLO, "bluesolo.org") {
	override val ongoingFilter = "en cours"
	override val completedFilter = "finished"
	override val abandonedFilter = "cancelled"
}
