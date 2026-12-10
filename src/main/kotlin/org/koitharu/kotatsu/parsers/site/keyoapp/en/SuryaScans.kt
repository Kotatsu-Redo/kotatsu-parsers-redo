package org.koitharu.kotatsu.parsers.site.keyoapp.en

import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser

/**
 * Keep source registration separate from the parser implementation: the implementation refers to its generated source
 * identity, while KSP needs to register that identity before it can compile the implementation.
 */
@MangaSourceParser("SURYASCANS", "GenzToon", "en")
internal class SuryaScans(context: MangaLoaderContext) : GenzToons(context)
