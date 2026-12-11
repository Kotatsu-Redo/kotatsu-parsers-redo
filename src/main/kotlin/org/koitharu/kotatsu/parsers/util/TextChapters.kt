package org.koitharu.kotatsu.parsers.util

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Element
import org.koitharu.kotatsu.parsers.InternalParsersApi
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.model.MangaChapter
import org.koitharu.kotatsu.parsers.model.MangaPage
import org.koitharu.kotatsu.parsers.model.MangaSource

/**
 * Helpers for text sources (`ContentType.NOVEL` and `ContentType.BOOK`). See docs/TEXT_SOURCES.md.
 */

private const val HTML_DATA_URL_PREFIX = "data:text/html;charset=utf-8;base64,"

private val PARAGRAPH_BREAK = Regex("\\n[ \\t]*\\n+")

/**
 * Builds the value a text source returns from `getPageUrl`: the chapter [html] as a data url.
 */
@InternalParsersApi
public fun MangaLoaderContext.htmlPageUrl(html: String): String =
	HTML_DATA_URL_PREFIX + encodeBase64(html.toByteArray(Charsets.UTF_8))

/**
 * The single page of a text chapter. Its url is the chapter's own url and its id is made from that url the same way
 * as `MangaParser.generateUid` does it.
 */
@InternalParsersApi
public fun textPages(chapter: MangaChapter, source: MangaSource): List<MangaPage> {
	var h = LONG_HASH_SEED
	source.name.forEach { c ->
		h = 31 * h + c.code
	}
	chapter.url.forEach { c ->
		h = 31 * h + c.code
	}
	return listOf(
		MangaPage(
			id = h,
			url = chapter.url,
			preview = null,
			source = source,
		),
	)
}

/**
 * For sites that serve plain text: escapes it, turns blank-line-separated paragraphs into `<p>` and single line
 * breaks inside a paragraph into `<br>`.
 */
@InternalParsersApi
public fun plainTextToHtml(text: String): String {
	val normalized = text.replace("\r\n", "\n").replace('\r', '\n').trim()
	if (normalized.isEmpty()) {
		return ""
	}
	return normalized.split(PARAGRAPH_BREAK)
		.map { it.trim() }
		.filter { it.isNotEmpty() }
		.joinToString(separator = "\n") { paragraph ->
			"<p>" + paragraph.escapeHtml().replace("\n", "<br>") + "</p>"
		}
}

/**
 * The chapter body of this element, ready for `htmlPageUrl`: scripts, styles, frames, ad blocks and `noscript` are
 * removed, and the urls of images (`src`, `data-src`, `srcset`) and links (`href`) are made absolute against
 * [baseUrl]. The element itself is not changed.
 */
@InternalParsersApi
public fun Element.toChapterHtml(baseUrl: String): String {
	val root = clone()
	root.select("script, style, iframe, ins, noscript").remove()
	for (img in root.select("img")) {
		val lazy = img.attr("data-src").trim()
		val src = img.attr("src").trim()
		val chosen = if (lazy.isNotEmpty()) lazy else src
		if (chosen.isNotEmpty()) {
			img.attr("src", chosen.resolveAgainst(baseUrl))
		}
		img.removeAttr("data-src")
		if (img.hasAttr("srcset")) {
			img.attr("srcset", img.attr("srcset").resolveSrcset(baseUrl))
		}
	}
	for (a in root.select("a[href]")) {
		a.attr("href", a.attr("href").trim().resolveAgainst(baseUrl))
	}
	return root.html()
}

private fun String.escapeHtml(): String {
	val sb = StringBuilder(length + 16)
	for (c in this) {
		when (c) {
			'&' -> sb.append("&amp;")
			'<' -> sb.append("&lt;")
			'>' -> sb.append("&gt;")
			'"' -> sb.append("&quot;")
			'\'' -> sb.append("&#39;")
			else -> sb.append(c)
		}
	}
	return sb.toString()
}

private fun String.resolveAgainst(baseUrl: String): String {
	if (isEmpty() || startsWith("#") || startsWith("data:") || startsWith("mailto:") || startsWith("javascript:")) {
		return this
	}
	return baseUrl.toHttpUrlOrNull()?.resolve(this)?.toString() ?: this
}

private fun String.resolveSrcset(baseUrl: String): String = split(',')
	.map { it.trim() }
	.filter { it.isNotEmpty() }
	.joinToString(", ") { candidate ->
		val url = candidate.substringBefore(' ')
		val descriptor = candidate.substring(url.length)
		url.resolveAgainst(baseUrl) + descriptor
	}
