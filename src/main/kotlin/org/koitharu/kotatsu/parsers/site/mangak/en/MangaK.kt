package org.koitharu.kotatsu.parsers.site.mangak.en

import okhttp3.Interceptor
import okhttp3.Response
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.model.ContentType
import org.koitharu.kotatsu.parsers.model.MangaParserSource
import org.koitharu.kotatsu.parsers.site.mangak.MangaKParser
import java.io.IOException

@MangaSourceParser("MANGAKIO", "MangaKIO", "en", ContentType.MANGA)
internal class MangaK(context: MangaLoaderContext) :
	MangaKParser(context, MangaParserSource.MANGAKIO, "mangak.io") {

	// Chapter images are served from rx.qvzr?.org, which accepts ?v=1 or falls back to rx.rzyn.net.
	override fun intercept(chain: Interceptor.Chain): Response {
		val request = chain.request()
		if (!request.url.host.matches(IMAGE_FALLBACK_REGEX)) {
			return chain.proceed(request)
		}
		val urls = listOf(
			request.url,
			request.url.newBuilder().setQueryParameter("v", "1").build(),
			request.url.newBuilder().host(FALLBACK_IMAGE_HOST).build(),
		)
		for (url in urls.dropLast(1)) {
			val response = try {
				chain.proceed(request.newBuilder().url(url).build())
			} catch (e: IOException) {
				if (chain.call().isCanceled()) throw e
				continue
			}
			if (response.isSuccessful) return response
			response.close()
		}
		return chain.proceed(request.newBuilder().url(urls.last()).build())
	}

	private companion object {

		const val FALLBACK_IMAGE_HOST = "rx.rzyn.net"

		val IMAGE_FALLBACK_REGEX = Regex("rx\\.qvzr[a-z]\\.org")
	}
}
