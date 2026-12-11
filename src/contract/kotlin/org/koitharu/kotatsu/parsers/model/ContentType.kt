package org.koitharu.kotatsu.parsers.model

public enum class ContentType {

	/**
	 * Standard manga, manhua, webtoons, etc
	 */
	MANGA,

	MANHWA,

	MANHUA,

	/**
	 * Use this if the source provides mostly nsfw content.
	 */
	HENTAI,

	/**
	 * Western comics
	 */
	COMICS,

	/**
	 * A text source: web novels and light novels. Chapters are text, not images.
	 *
	 * [org.koitharu.kotatsu.parsers.MangaParser.getPages] returns exactly one page, whose `url` is the chapter's own
	 * url, and [org.koitharu.kotatsu.parsers.MangaParser.getPageUrl] returns the chapter body as a
	 * `data:text/html;charset=utf-8;base64,...` url. The text is never put into a `MangaPage`.
	 */
	NOVEL,

	/**
	 * Use this type if no other suits your needs. For example, for an indie manga
	 */

	ONE_SHOT,
	DOUJINSHI,
	IMAGE_SET,
	ARTIST_CG,
	GAME_CG,
	OTHER,

	/**
	 * A text source: books. Chapters are text, not images, and are delivered exactly as for [NOVEL]: one page whose
	 * `url` is the chapter's own url, and a `data:text/html;charset=utf-8;base64,...` url from `getPageUrl`.
	 *
	 * Last, so that the positions of the values before it stay as they were in contract version 1.
	 */
	BOOK,
}
