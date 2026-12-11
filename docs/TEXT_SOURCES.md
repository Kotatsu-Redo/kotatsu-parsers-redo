# Writing a novel or book source

Some sites serve chapters as text, not as images. The app shows these in a text reader (a WebView). A source like
that is written as any other parser (see [CONTRIBUTING.md](../CONTRIBUTING.md)), with three differences.

## 1. Declare the type

```kotlin
@MangaSourceParser("MYNOVELSITE", "My Novel Site", "en", ContentType.NOVEL)
```

- `ContentType.NOVEL` for web novels and light novels.
- `ContentType.BOOK` for books.

`BOOK` exists from contract version 2 (`ParsersApi.VERSION`). The app uses the type to pick the text reader, so do
not leave a text source as `MANGA`.

## 2. Deliver the chapter as one page

- `getPages(chapter)` returns **exactly one** `MangaPage`, whose `url` is the chapter's own url. Use `textPages`.
- `getPageUrl(page)` fetches the chapter and returns its HTML as
  `data:text/html;charset=utf-8;base64,<base64 of the UTF-8 HTML>`. Use `context.htmlPageUrl(html)`.
- **Never put the text into `MangaPage`.** Pages are parcelled and stored; the text would be copied around and saved.

## 3. The HTML is the chapter body only

Paragraphs, headings, emphasis, and images with absolute urls. No site navigation, no ads, no scripts, no styles from
the site. The app sanitises the HTML again anyway, but a clean body keeps the reader fast and the test meaningful.

## Helpers

All in `org.koitharu.kotatsu.parsers.util` (`TextChapters.kt`):

| Helper | Use |
|---|---|
| `textPages(chapter, source)` | The single page, with an id made from the chapter url as `generateUid` does. |
| `MangaLoaderContext.htmlPageUrl(html)` | The data url for `getPageUrl`. Uses `context.encodeBase64`, so no `java.util.Base64` (the app supports Android 6). |
| `plainTextToHtml(text)` | For sites serving plain text: escapes it, blank-line-separated paragraphs become `<p>`, single line breaks become `<br>`. |
| `Element.toChapterHtml(baseUrl)` | Removes `script`, `style`, `iframe`, `ins`, `noscript`; makes `img` `src`/`data-src`/`srcset` and `a` `href` absolute; returns the inner HTML. The element itself is not changed. |

## Skeleton

This is a sketch, not a file to copy as it is. The list and details parts are the same as for any source.

```kotlin
@MangaSourceParser("MYNOVELSITE", "My Novel Site", "en", ContentType.NOVEL)
internal class MyNovelSite(context: MangaLoaderContext) :
	PagedMangaParser(context, MangaParserSource.MYNOVELSITE, pageSize = 20) {

	override val configKeyDomain = ConfigKey.Domain("novels.example.org")

	// availableSortOrders, filterCapabilities, getFilterOptions, getListPage, getDetails: as usual.
	// Chapter urls are relative (without a domain), like every other url.

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> =
		textPages(chapter, source)

	override suspend fun getPageUrl(page: MangaPage): String {
		val url = page.url.toAbsoluteUrl(domain)
		val doc = webClient.httpGet(url).parseHtml()
		val body = doc.selectFirstOrThrow("div.chapter-content")
		return context.htmlPageUrl(body.toChapterHtml(url))
	}
}
```

For a site that serves plain text, build the HTML with `plainTextToHtml(text)` instead of `toChapterHtml`.

## Testing

`MangaParserTest.pages` checks a text source differently from an image one: `getPages` must return exactly one
page, and `getPageUrl` must return a `data:text/html;charset=utf-8;base64,` url that decodes to HTML with some
text. Run it as described in CONTRIBUTING.md, with the name of your source in `MangaSources.kt`.

The helpers have unit tests that need no network: `TextChaptersTest`.
