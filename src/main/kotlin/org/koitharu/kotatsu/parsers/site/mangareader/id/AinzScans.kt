package org.koitharu.kotatsu.parsers.site.mangareader.id

import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.PagedMangaParser
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.util.*
import java.util.*

@MangaSourceParser("AINZSCANS", "AinzScans", "id")
internal class AinzScans(context: MangaLoaderContext) :
	PagedMangaParser(context, MangaParserSource.AINZSCANS, pageSize = 30, searchPageSize = 30) {

	override val configKeyDomain = ConfigKey.Domain("v1.ainzscans.uk")

	override val sourceLocale: Locale = Locale.ENGLISH

	override val defaultSortOrder: SortOrder
		get() = SortOrder.NEWEST

	override val availableSortOrders: Set<SortOrder>
		get() = EnumSet.of(
			SortOrder.UPDATED,
			SortOrder.POPULARITY,
			SortOrder.NEWEST,
			SortOrder.ALPHABETICAL,
			SortOrder.ALPHABETICAL_DESC,
		)

	override val filterCapabilities: MangaListFilterCapabilities
		get() = MangaListFilterCapabilities(
			isSearchSupported = true,
			isMultipleTagsSupported = true,
			isTagsExclusionSupported = false,
		)

	override suspend fun resolveLink(resolver: LinkResolver, link: HttpUrl): Manga? {
		val segments = link.pathSegments
		if (segments.firstOrNull() !in setOf("comic", "series") || segments.getOrNull(2) == "chapter") return null
		val slug = segments.getOrNull(1)?.nullIfEmpty() ?: return null
		// Keep the pre-migration series and chapter keys for existing libraries.
		return resolver.resolveManga(this, "/series/$slug")
	}

	override suspend fun getFilterOptions(): MangaListFilterOptions {
		return MangaListFilterOptions(
			availableTags = fetchGenreMap().values.toSet(),
			availableStates = EnumSet.of(MangaState.ONGOING, MangaState.FINISHED, MangaState.PAUSED),
			availableContentTypes = EnumSet.of(ContentType.MANGA, ContentType.MANHWA, ContentType.MANHUA),
		)
	}

	override fun getRequestHeaders(): Headers = super.getRequestHeaders().newBuilder()
		.add("Referer", "https://$domain/")
		.add("Origin", "https://$domain")
		.build()

	private var genreCache: Map<String, MangaTag>? = null

	private suspend fun fetchGenreMap(): Map<String, MangaTag> {
		genreCache?.let { return it }
		val url = "https://$domain/api/genres"
		val jsonStr = webClient.httpGet(url).body?.string() ?: return emptyMap()
		val map = mutableMapOf<String, MangaTag>()
		try {
			val array = org.json.JSONArray(jsonStr)
			for (i in 0 until array.length()) {
				val obj = array.getJSONObject(i)
				val name = obj.optString("name")
				val slug = obj.optString("slug")
				if (name.isEmpty() || slug.isEmpty()) continue
				map[slug] = MangaTag(
					title = name,
					key = slug,
					source = source,
				)
			}
		} catch (e: Exception) {
			e.printStackTrace()
		}
		if (map.isNotEmpty()) genreCache = map
		return map
	}

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		val url = buildString {
			append("https://")
			append(domain)
			append("/api/search?type=COMIC")
			append("&limit=").append(pageSize)
			append("&page=").append(page)

			if (!filter.query.isNullOrEmpty()) {
				append("&q=").append(filter.query.urlEncoded())
			}

			append("&sort=")
			append(
				when (order) {
					SortOrder.UPDATED -> "latest"
					SortOrder.POPULARITY -> "views"
					SortOrder.NEWEST -> "new"
					SortOrder.ALPHABETICAL -> "az"
					SortOrder.ALPHABETICAL_DESC -> "za"
					else -> "new"
				},
			)
			append("&order=desc")

			filter.tags.firstOrNull()?.let {
				append("&genre=").append(it.key)
			}

			filter.states.oneOrThrowIfMany()?.let { state ->
				append("&status=")
				append(
					when (state) {
						MangaState.ONGOING -> "ONGOING"
						MangaState.FINISHED -> "COMPLETED"
						MangaState.PAUSED -> "HIATUS"
						else -> ""
					},
				)
			}

			filter.types.oneOrThrowIfMany()?.let { type ->
				append("&comic_type=")
				append(
					when (type) {
						ContentType.MANGA -> "MANGA"
						ContentType.MANHWA -> "MANHWA"
						ContentType.MANHUA -> "MANHUA"
						else -> ""
					},
				)
			}
		}

		val json = webClient.httpGet(url).body?.string() ?: return emptyList()
		return parseListJson(json)
	}

	private fun parseListJson(json: String): List<Manga> {
		val result = mutableListOf<Manga>()
		val placeholders = mutableListOf<Manga>()
		try {
			val responseObj = org.json.JSONObject(json)
			val dataArray = responseObj.optJSONArray("data") ?: return emptyList()

			for (i in 0 until dataArray.length()) {
				val obj = dataArray.getJSONObject(i)
				val slug = obj.optString("slug")
				if (slug.isEmpty()) continue

				val relativeUrl = "/series/$slug"
				val rating = obj.optString("rating_average").toFloatOrNull()?.div(10f) ?: RATING_UNKNOWN
				val state = when (obj.optString("comic_status").uppercase()) {
					"ONGOING" -> MangaState.ONGOING
					"COMPLETED" -> MangaState.FINISHED
					"HIATUS" -> MangaState.PAUSED
					else -> null
				}

				val manga = Manga(
					id = generateUid(relativeUrl),
					url = relativeUrl,
					title = obj.optString("title").ifEmpty { slug },
					altTitles = emptySet(),
					publicUrl = "https://$domain/comic/$slug",
					rating = rating,
					contentRating = ContentRating.SAFE,
					coverUrl = coverUrl(obj),
					tags = emptySet(),
					state = state,
					authors = setOfNotNull(obj.optString("author_name").takeIf { it.isNotEmpty() }),
					source = source,
				)
				// Keep chapter-zero entries searchable, but list readable series first.
				if (obj.optDouble("comic_latest_chapter_number") == 0.0) {
					placeholders.add(manga)
				} else {
					result.add(manga)
				}
			}
		} catch (e: Exception) {
			e.printStackTrace()
		}
		return result + placeholders
	}

	override suspend fun getDetails(manga: Manga): Manga {
		val slug = manga.url.substringBefore('?').trimEnd('/').substringAfterLast('/')
		val url = "https://$domain/api/series/comic/$slug"

		val json = webClient.httpGet(url).body?.string()
			?: throw Exception("Failed to fetch manga details")
		return parseDetailsJson(json, manga)
	}

	private fun parseDetailsJson(json: String, manga: Manga): Manga {
		try {
			val obj = JSONObject(json)
			val slug = obj.optString("slug")
			val relativeUrl = "/series/$slug"

			val description = obj.optString("synopsis").nullIfEmpty()
			val rating = obj.optString("rating_average").toFloatOrNull()?.div(10f) ?: RATING_UNKNOWN
			val state = when (obj.optString("comic_status").uppercase()) {
				"ONGOING" -> MangaState.ONGOING
				"COMPLETED" -> MangaState.FINISHED
				"HIATUS" -> MangaState.PAUSED
				else -> null
			}

			val genres = obj.optJSONArray("genres")?.let { genresArray ->
				(0 until genresArray.length()).mapNotNull { i ->
					val genreObj = genresArray.optJSONObject(i) ?: return@mapNotNull null
					val slug = genreObj.optString("slug")
					val name = genreObj.optString("name")
					if (slug.isEmpty() || name.isEmpty()) return@mapNotNull null
					MangaTag(title = name, key = slug, source = source)
				}.toSet()
			} ?: emptySet()

			val chapters = parseUnitsJson(obj.optJSONArray("units"), relativeUrl, slug)

			return manga.copy(
				publicUrl = "https://$domain/comic/$slug",
				coverUrl = coverUrl(obj) ?: manga.coverUrl,
				title = obj.optString("title").takeIf { it.isNotEmpty() } ?: manga.title,
				description = description,
				rating = rating,
				state = state,
				authors = setOfNotNull(obj.optString("author_name").takeIf { it.isNotEmpty() }),
				tags = genres,
				chapters = chapters,
			)
		} catch (e: Exception) {
			e.printStackTrace()
			return manga
		}
	}

	private fun parseUnitsJson(array: org.json.JSONArray?, mangaUrl: String, seriesSlug: String): List<MangaChapter> {
		if (array == null) return emptyList()
		val result = mutableListOf<MangaChapter>()
		try {
			for (i in 0 until array.length()) {
				val obj = array.getJSONObject(i)
				val chapterSlug = obj.optString("slug")
				if (chapterSlug.isEmpty()) continue

				val chapterUrl = "/series/$seriesSlug/chapter/$chapterSlug"
				val numberStr = obj.optString("number")
				val number = numberStr.toFloatOrNull() ?: (result.size + 1).toFloat()

				val chapter = MangaChapter(
					id = generateUid(chapterUrl),
					url = chapterUrl,
					title = obj.optString("title").nullIfEmpty() ?: "Chapter $numberStr",
					number = number,
					volume = 0,
					branch = null,
					scanlator = null,
					uploadDate = parseChapterDate(obj.optString("created_at")),
					source = source,
				)
				result.add(chapter)
			}
		} catch (e: Exception) {
			e.printStackTrace()
		}
		return result.reversed()
	}

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
		val path = chapter.url.substringBefore('?').trimEnd('/')
		val seriesSlug = path.substringBefore("/chapter/").substringAfterLast('/')
		val chapterSlug = path.substringAfter("/chapter/")
		val url = HttpUrl.Builder().scheme("https").host(domain)
			.addPathSegments("api/series/comic")
			.addPathSegment(seriesSlug)
			.addPathSegment("chapter")
			.addPathSegment(chapterSlug)
			.build()
		val data = webClient.httpGet(url).parseJson().optJSONObject("chapter") ?: return emptyList()
		val pages = data.optJSONArray("pages") ?: return emptyList()
		return (0 until pages.length()).mapNotNull { i ->
			val item = pages.optJSONObject(i) ?: return@mapNotNull null
			val raw = item.optString("image_url").trim().takeIf { it.isNotEmpty() && it != "null" }
				?: return@mapNotNull null
			val image = normalizeImageUrl(raw)
			MangaPage(id = generateUid(image), url = image, preview = null, source = source)
		}
	}

	private fun coverUrl(obj: JSONObject): String? {
		val raw = obj.optString("poster_image_url").trim()
		if (raw.isEmpty() || raw == "null") return null
		val url = normalizeImageUrl(raw).toHttpUrlOrNull() ?: return null
		// Legacy WordPress paths have no matching upload on the new server.
		if (url.host == "ainzscans01.com" && url.encodedPath.startsWith("/wp-content/")) return null
		return url.toString()
	}

	// Cached pages can still contain the retired AinzScans mirror URL.
	override suspend fun getPageUrl(page: MangaPage): String {
		val url = super.getPageUrl(page)
		return url.toHttpUrlOrNull()?.let(::kiryuuImageUrl) ?: url
	}

	private fun kiryuuImageUrl(url: HttpUrl): String? {
		val image = if (url.host == domain && url.encodedPath == "/api/agc-mirror/image-proxy") {
			url.queryParameter("url")?.toHttpUrlOrNull() ?: return null
		} else {
			url
		}
		val prefix = "/wp-content/uploads/images/"
		if (image.host != "yuucdn.com" || !image.encodedPath.startsWith(prefix)) return null
		return HttpUrl.Builder()
			.scheme("https")
			.host("cdn.kiryuu.io")
			.encodedPath("/ycdn/images/" + image.encodedPath.removePrefix(prefix))
			.build()
			.toString()
	}

	private fun normalizeImageUrl(url: String): String {
		val httpUrl = "https://$domain/".toHttpUrlOrNull()?.resolve(url.trim()) ?: return url
		kiryuuImageUrl(httpUrl)?.let { return it }
		// The API still returns absolute upload URLs on retired AinzScans hosts.
		val current = if (httpUrl.encodedPath.startsWith("/api/uploads/") &&
			(httpUrl.host == "ainzscans01.com" || httpUrl.host.endsWith(".ainzscans01.com"))
		) {
			httpUrl.newBuilder().scheme("https").host(domain).port(443).build()
		} else {
			httpUrl
		}
		val builder = current.newBuilder().scheme("https")
		for (key in listOf("w", "width", "resize")) {
			if (key in current.queryParameterNames) builder.removeAllQueryParameters(key)
		}
		return builder.build().toString()
	}

	private fun parseChapterDate(dateStr: String?): Long {
		if (dateStr.isNullOrEmpty()) return 0
		return try {
			java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.ENGLISH)
				.parse(dateStr).time
		} catch (e: Exception) {
			0L
		}
	}

	private fun String?.nullIfEmpty(): String? = if (this.isNullOrEmpty()) null else this
}