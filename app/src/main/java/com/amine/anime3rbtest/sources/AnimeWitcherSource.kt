// AnimeWitcherSource.kt — AnimeWitcher provider.
// Re-written from the flow used by the Animewitcher provider in Abodabodd/re-3arabi (no code copied):
//   search   -> Algolia index "series"
//   details  -> Algolia object + Firestore REST (anime_list/{id}/episodes_summery/summery)
//   links    -> Firestore REST servers list, then a per-host resolver
// The Algolia / Firebase keys below are the public client keys the AnimeWitcher site itself ships;
// Algolia keys are re-read from Firestore (Settings/constants) when a request is rejected.
package com.amine.anime3rbtest.sources

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.jsoup.Jsoup
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

class AnimeWitcherSource : AnimeSource {
    override val id = "animewitcher"
    override val displayName = "AnimeWitcher"

    private val baseUrl = "https://animewitcher.com"
    private val http = SourceHttp(USER_AGENT)

    @Volatile private var algoliaAppId = "TVNESH8OZY"
    @Volatile private var algoliaApiKey = "b56c01ef52540ef334bcdbaa00ded9e4"
    private val wordsCache = ConcurrentHashMap<String, ServerWords>()

    private class ServerWords(val w1: String?, val w2: String?, val w3: String?, val w4: String?)
    private class RawServer(
        val name: String,
        val link: String,
        val quality: String?,
        val originalLink: String?
    )

    override suspend fun search(query: String): List<SourceSearchItem> = withContext(Dispatchers.IO) {
        val text = query.trim()
        if (text.isEmpty()) throw SourceException("اكتب كلمة للبحث.")
        val attributes = URLEncoder.encode(
            """["objectID","name","poster_uri","type","details","english_title"]""", "UTF-8"
        )
        val hits = algoliaQuery(
            "series",
            "attributesToRetrieve=$attributes&hitsPerPage=50&page=0&query=${URLEncoder.encode(text, "UTF-8")}"
        )
        val out = ArrayList<SourceSearchItem>()
        for (i in 0 until hits.length()) {
            val hit = hits.optJSONObject(i) ?: continue
            val title = hit.optString("name")
            val objectId = hit.optString("objectID")
            if (title.isEmpty() || objectId.isEmpty()) continue
            out.add(
                SourceSearchItem(
                    title = title,
                    url = watchUrl(objectId),
                    posterUrl = hit.optString("poster_uri").takeIf { it.isNotEmpty() },
                    note = hit.optString("english_title").takeIf { it.isNotEmpty() }
                )
            )
        }
        out
    }

    override suspend fun details(url: String): SourceAnimeDetails = withContext(Dispatchers.IO) {
        val safeUrl = requireHostIn(url, "animewitcher.com")
        val animeId = idFromWatchUrl(safeUrl)
        if (animeId.isEmpty()) throw SourceException("معرّف الأنمي غير موجود في الرابط.")

        // The Algolia object carries title / plot / poster. If it is unreachable we still try the
        // episode list, but the title falls back to the id (reported honestly, not invented).
        val hit = runCatching {
            algoliaQuery("series", "filters=" + URLEncoder.encode("objectID:\"$animeId\"", "UTF-8"))
                .optJSONObject(0)
        }.getOrNull()

        val docPath = hit?.optString("doc_ref")?.takeIf { it.isNotEmpty() }
            ?: hit?.optString("path")?.takeIf { it.isNotEmpty() }
            ?: "anime_list/$animeId"
        val cleanPath = docPath.substringAfter("anime_list/").removePrefix("/")

        val episodes = fetchEpisodes(cleanPath)

        val info = hit?.optJSONObject("details")
        val tags = hit?.optJSONArray("tags")?.let { arr ->
            (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotEmpty() } }
        } ?: emptyList()

        SourceAnimeDetails(
            title = hit?.optString("name")?.takeIf { it.isNotEmpty() } ?: animeId,
            url = safeUrl,
            posterUrl = hit?.optString("poster_uri")?.takeIf { it.isNotEmpty() },
            plot = hit?.optString("story").orEmpty(),
            tags = tags,
            year = info?.optString("year")?.toIntOrNull(),
            status = info?.optString("state")?.takeIf { it.isNotEmpty() },
            episodes = episodes.map {
                SourceEpisode(it.number, it.name, "$cleanPath|${it.docId}")
            }
        )
    }

    override suspend fun links(episode: SourceEpisode): SourceLinksResult = withContext(Dispatchers.IO) {
        val parts = episode.data.split('|')
        if (parts.size < 2 || parts[0].isBlank() || parts[1].isBlank()) {
            throw SourceException("بيانات الحلقة غير صالحة.")
        }
        val animePath = parts[0].trim()
        val episodeId = parts[1].trim()

        val servers = fetchServers(animePath, episodeId)
        if (servers.isEmpty()) {
            return@withContext SourceLinksResult(emptyList(), listOf("لا توجد سيرفرات لهذه الحلقة في AnimeWitcher."))
        }

        // The four copy-able servers are always kept, even when the list is longer than MAX_SERVERS.
        val chosen = servers.filter { isCopyable(it) } + servers.filterNot { isCopyable(it) }.take(MAX_SERVERS)

        val gate = Semaphore(4)
        val resolved = coroutineScope {
            chosen.map { server ->
                async {
                    gate.withPermit {
                        try {
                            Result.success(resolve(server))
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            // One dead server must not drop the others.
                            Result.failure(e)
                        }
                    }
                }
            }.awaitAll()
        }

        val links = ArrayList<SourcePlayLink>()
        val notes = ArrayList<String>()
        resolved.forEachIndexed { index, result ->
            val server = chosen[index]
            val link = result.getOrNull()
            if (link == null) {
                notes.add("السيرفر ${server.name}: ${result.exceptionOrNull()?.message ?: "فشل"}")
                if (isCopyable(server)) {
                    // Resolution failed, but the published link can still be copied.
                    links.add(
                        SourcePlayLink(
                            label = "${server.name} ${server.quality.orEmpty()} (تعذّر الحل، للنسخ فقط)".replace("  ", " "),
                            url = server.link,
                            kind = classifyUrl(server.link),
                            quality = qualityFromLabel(server.quality),
                            headers = emptyMap(),
                            serverCode = serverCode(server),
                            copyUrl = server.link
                        )
                    )
                }
            } else {
                links.add(link)
            }
        }
        // Keyed by server code too, so MF and MF2 never swallow each other when they share a URL.
        SourceLinksResult(
            links.distinctBy { (it.serverCode ?: "") + "|" + it.url }.sortedByDescending { it.quality ?: 0 },
            notes
        )
    }

    private fun serverCode(server: RawServer): String = server.name.trim().uppercase()

    private fun isCopyable(server: RawServer): Boolean = serverCode(server) in COPYABLE_SERVERS

    // ---------- Algolia ----------

    private fun algoliaQuery(index: String, params: String): JSONArray {
        fun call(): HttpReply = http.post(
            "https://$algoliaAppId-dsn.algolia.net/1/indexes/$index/query",
            headers = mapOf(
                "X-Algolia-Application-Id" to algoliaAppId,
                "X-Algolia-API-Key" to algoliaApiKey
            ),
            body = JSONObject().put("params", params).toString(),
            contentType = "application/json; charset=UTF-8"
        )

        var reply = call()
        if (reply.code == 401 || reply.code == 403 || reply.code == 404) {
            // Keys rotated? Re-read them from the site's own Firestore settings once.
            if (refreshAlgoliaKeys()) reply = call()
        }
        reply.requireOk("بحث AnimeWitcher (Algolia)")
        return try {
            JSONObject(reply.body).optJSONArray("hits") ?: JSONArray()
        } catch (e: JSONException) {
            throw SourceException("ردّ Algolia بصيغة غير متوقعة.", e)
        }
    }

    private fun refreshAlgoliaKeys(): Boolean {
        return try {
            val reply = http.get(firestoreUrl("Settings/constants"))
            if (reply.code != 200) return false
            val settings = JSONObject(reply.body).optJSONObject("fields")
                ?.optJSONObject("search_settings")
                ?.optJSONObject("mapValue")
                ?.optJSONObject("fields") ?: return false
            val newApp = settings.optJSONObject("app_id_v3")?.optString("stringValue")?.takeIf { it.isNotEmpty() }
                ?: settings.optJSONObject("app_id")?.optString("stringValue")?.takeIf { it.isNotEmpty() }
                ?: settings.optJSONObject("app_id_v2")?.optString("stringValue")?.takeIf { it.isNotEmpty() }
            val newKey = settings.optJSONObject("api_key")?.optString("stringValue")?.takeIf { it.isNotEmpty() }
            if (newApp != null && newKey != null && (newApp != algoliaAppId || newKey != algoliaApiKey)) {
                algoliaAppId = newApp
                algoliaApiKey = newKey
                true
            } else false
        } catch (e: SourceException) {
            false
        } catch (e: JSONException) {
            false
        }
    }

    // ---------- Firestore REST ----------

    private class EpisodeInfo(val docId: String, val name: String, val number: Int?)

    private fun firestoreUrl(path: String): String =
        "https://firestore.googleapis.com/v1/projects/$FIREBASE_PROJECT/databases/(default)/documents/$path?key=$FIREBASE_KEY"

    private fun enc(segment: String): String = URLEncoder.encode(segment, "UTF-8").replace("+", "%20")

    private fun fetchEpisodes(animePath: String): List<EpisodeInfo> {
        val reply = http.get(firestoreUrl("anime_list/${enc(animePath)}/episodes_summery/summery"))
        if (reply.code == 404) return emptyList()
        reply.requireOk("قائمة حلقات AnimeWitcher")
        val values: JSONArray? = try {
            JSONObject(reply.body).optJSONObject("fields")
                ?.optJSONObject("episodes")
                ?.optJSONObject("arrayValue")
                ?.optJSONArray("values")
        } catch (e: JSONException) {
            throw SourceException("قائمة الحلقات بصيغة غير متوقعة.", e)
        }
        if (values == null) return emptyList()

        val out = ArrayList<EpisodeInfo>()
        for (i in 0 until values.length()) {
            val fields = values.optJSONObject(i)?.optJSONObject("mapValue")?.optJSONObject("fields") ?: continue
            val docId = fields.optJSONObject("doc_id")?.optString("stringValue").orEmpty()
            if (docId.isEmpty()) continue
            val arName = fields.optJSONObject("title_translated")
                ?.optJSONObject("mapValue")?.optJSONObject("fields")
                ?.optJSONObject("ar")?.optString("stringValue")?.takeIf { it.isNotEmpty() }
            val plainName = fields.optJSONObject("name")?.optString("stringValue")?.takeIf { it.isNotEmpty() }
            val numberObj = fields.optJSONObject("number")
            val number = (numberObj?.optString("integerValue")?.takeIf { it.isNotEmpty() }
                ?: numberObj?.optString("stringValue"))?.toIntOrNull()
            out.add(EpisodeInfo(docId, arName ?: plainName ?: "الحلقة ${number ?: (i + 1)}", number))
        }
        return out.sortedBy { it.number ?: Int.MAX_VALUE }
    }

    private fun fetchServers(animePath: String, episodeId: String): List<RawServer> {
        val base = "anime_list/${enc(animePath)}/episodes/${enc(episodeId)}"

        // Newer layout: one document holding an array of servers.
        val combined = http.get(firestoreUrl("$base/servers2/all_servers"))
        if (combined.code == 200) {
            val arr = try {
                JSONObject(combined.body).optJSONObject("fields")?.optJSONObject("servers")
                    ?.optJSONObject("arrayValue")?.optJSONArray("values")
            } catch (e: JSONException) {
                null
            }
            if (arr != null) {
                val list = ArrayList<RawServer>()
                for (i in 0 until arr.length()) {
                    val f = arr.optJSONObject(i)?.optJSONObject("mapValue")?.optJSONObject("fields") ?: continue
                    parseServer(f)?.let { list.add(it) }
                }
                if (list.isNotEmpty()) return list.sortedByDescending { qualityFromLabel(it.quality) ?: 0 }
            }
        } else if (combined.code != 404) {
            combined.requireOk("سيرفرات الحلقة")
        }

        // Older layout: one document per server.
        val collection = http.get(firestoreUrl("$base/servers"))
        if (collection.code == 404) return emptyList()
        collection.requireOk("سيرفرات الحلقة")
        val docs = try {
            JSONObject(collection.body).optJSONArray("documents") ?: JSONArray()
        } catch (e: JSONException) {
            throw SourceException("قائمة السيرفرات بصيغة غير متوقعة.", e)
        }
        val list = ArrayList<RawServer>()
        for (i in 0 until docs.length()) {
            val f = docs.optJSONObject(i)?.optJSONObject("fields") ?: continue
            val visible = f.optJSONObject("visible")?.optBoolean("booleanValue", true) ?: true
            if (visible) parseServer(f)?.let { list.add(it) }
        }
        return list.sortedByDescending { qualityFromLabel(it.quality) ?: 0 }
    }

    private fun parseServer(f: JSONObject): RawServer? {
        val name = f.optJSONObject("name")?.optString("stringValue").orEmpty()
        val link = f.optJSONObject("link")?.optString("stringValue").orEmpty()
        if (name.isEmpty() || link.isEmpty()) return null
        return RawServer(
            name = name,
            link = link,
            quality = f.optJSONObject("quality")?.optString("stringValue")?.takeIf { it.isNotEmpty() },
            originalLink = f.optJSONObject("original_link")?.optString("stringValue")?.takeIf { it.isNotEmpty() }
        )
    }

    private fun serverWords(name: String): ServerWords? {
        wordsCache[name]?.let { return it }
        return try {
            val reply = http.get(firestoreUrl("Settings/servers/servers/${enc(name)}"))
            if (reply.code != 200) return null
            val f = JSONObject(reply.body).optJSONObject("fields") ?: return null
            fun word(key: String) = f.optJSONObject(key)?.optString("stringValue")?.takeIf { it.isNotEmpty() }
            ServerWords(word("word1"), word("word2"), word("word3"), word("word4")).also { wordsCache[name] = it }
        } catch (e: SourceException) {
            null
        } catch (e: JSONException) {
            null
        }
    }

    // ---------- per-host resolution ----------

    private fun resolve(server: RawServer): SourcePlayLink {
        val label = "${server.name} ${server.quality.orEmpty()}".trim()
        val quality = qualityFromLabel(server.quality)
        val key = serverCode(server)

        fun make(url: String, kind: PlayKind, headers: Map<String, String> = emptyMap()) =
            SourcePlayLink(label, url, kind, quality, headers, serverCode = key, copyUrl = server.link)

        fun fromUrl(url: String, headers: Map<String, String> = emptyMap()) = make(url, classifyUrl(url), headers)

        return when (key) {
            "QI" -> fromUrl(server.originalLink ?: server.link)

            "AR" -> {
                // Follow redirects without downloading the body; the final URL is the media link.
                val reply = http.get(server.link, followRedirects = true, readBody = false)
                fromUrl(reply.url.takeIf { it.startsWith("https://") } ?: server.link)
            }

            "WC" -> {
                val reply = http.get(server.link, followRedirects = false, readBody = false)
                val location = reply.header("Location")
                    ?: throw SourceException("لم يعطِ السيرفر رابط تحميل.")
                fromUrl(java.net.URL(java.net.URL(server.link), location).toString())
            }

            // Observed in AnimeWitcher 1.5.2: PD links are handed to its player as-is (no host-specific code),
            // so they are direct media URLs. Only a pixeldrain "/u/ID" page link is rewritten to the file API.
            "PD" -> {
                val pageId = PIXELDRAIN_PAGE.find(server.link)?.groupValues?.get(1)
                if (pageId != null) make("https://pixeldrain.com/api/file/$pageId", PlayKind.DIRECT)
                else make(server.link, PlayKind.DIRECT)
            }

            // Observed in AnimeWitcher 1.5.2 (MediaFireResolver): follow redirects by hand, read the page's
            // download button, end at downloadNNNN.mediafire.com.
            "MF", "MF2" -> make(resolveMediaFire(server.link), PlayKind.DIRECT)

            // Observed in AnimeWitcher 1.5.2: GF is a gofile.io/d/<id> share page that the app hands to its
            // separate "AW Player" app; there is no direct link to resolve here, so it stays a page link.
            "GF" -> make(server.link, PlayKind.EMBED)

            "KF" -> {
                val words = serverWords(server.name)
                val w1 = words?.w1
                val w2 = words?.w2
                if (w1 == null || w2 == null) fromUrl(server.link)
                else {
                    val html = http.get(server.link).requireOk("صفحة السيرفر").body
                    val middle = html.substringAfter(w1, "").substringBefore(w2, "")
                        .replace("amp;", "")
                    if (middle.isBlank()) throw SourceException("تعذّر استخراج رابط الفيديو من الصفحة.")
                    fromUrl("https://$middle", mapOf("Referer" to "https://krakenfiles.com/"))
                }
            }

            "VT" -> {
                val words = serverWords(server.name)
                val w1 = words?.w1
                val w2 = words?.w2
                val w3 = words?.w3
                val w4 = words?.w4
                if (w1 == null || w2 == null || w3 == null || w4 == null) {
                    fromUrl(server.link)
                } else {
                    val first = http.get(server.link).requireOk("صفحة السيرفر").body
                    val part = first.substringAfter(w1, "").substringBefore(w2, "")
                        .replace("\">", "").trim()
                    if (part.isEmpty()) throw SourceException("تعذّر قراءة الخطوة الأولى.")
                    val second = http.get("https://vidtube.one$part").requireOk("صفحة السيرفر الثانية").body
                    val tail = second.substringAfter(w3, "").substringBefore(w4, "")
                    if (tail.isBlank()) throw SourceException("تعذّر استخراج رابط الفيديو.")
                    fromUrl("https://$tail")
                }
            }

            // Hosts whose link is already the page/file URL (MF, MF2, ST, MG, SF, BU, ...).
            else -> fromUrl(server.link)
        }
    }

    // Same steps as the app's MediaFireResolver: at most MEDIAFIRE_HOPS requests, never leave mediafire.com
    // (except to a download host), never accept URLs with user:password.
    private fun resolveMediaFire(start: String): String {
        var current = start.trim().let { if (it.startsWith("//")) "https:$it" else it }
        val seen = HashSet<String>()
        for (hop in 0 until MEDIAFIRE_HOPS) {
            val uri = try {
                java.net.URI(current)
            } catch (e: java.net.URISyntaxException) {
                throw SourceException("رابط MediaFire غير صالح.", e)
            }
            if (uri.userInfo != null) throw SourceException("رابط MediaFire يحتوي بيانات دخول؛ تم رفضه.")
            val host = uri.host?.lowercase().orEmpty()
            if (isMediaFireDownload(host, uri.rawPath)) return current
            if (host != "mediafire.com" && host != "www.mediafire.com" && host != "m.mediafire.com") {
                throw SourceException("MediaFire حوّل إلى مضيف غير متوقع: $host")
            }
            if (!seen.add(current)) break

            val reply = http.get(current, headers = mapOf("Accept" to "text/html"), followRedirects = false)
            val next: String? = if (reply.code in 300..399) {
                reply.header("Location")
            } else {
                reply.requireOk("صفحة MediaFire")
                val doc = Jsoup.parse(reply.body, current)
                doc.selectFirst("a#downloadButton[href], #download_link a[aria-label='Download file'][href]")
                    ?.attr("href")
                    ?: doc.select("a[href]").map { it.attr("href") }.firstOrNull { href ->
                        val abs = resolveAgainst(current, href)
                        abs != null && java.net.URI(abs).host?.let { isMediaFireDownload(it.lowercase(), java.net.URI(abs).rawPath) } == true
                    }
            }
            if (next.isNullOrBlank()) {
                throw SourceException("لم أجد زر التنزيل في صفحة MediaFire (قد يكون الملف محذوفًا أو محميًا).")
            }
            current = resolveAgainst(current, next)
                ?: throw SourceException("MediaFire أعاد رابطًا غير صالح.")
        }
        throw SourceException("MediaFire: عدد التحويلات أكبر من المسموح ($MEDIAFIRE_HOPS).")
    }

    private fun isMediaFireDownload(host: String, rawPath: String?): Boolean =
        MEDIAFIRE_DOWNLOAD_HOST.matches(host) && (rawPath?.length ?: 0) > 1

    private fun resolveAgainst(base: String, href: String): String? = try {
        java.net.URI(base).resolve(href.trim()).toString()
    } catch (e: IllegalArgumentException) {
        null
    }

    private fun watchUrl(objectId: String): String = "$baseUrl/watch/${enc(objectId)}"

    private fun idFromWatchUrl(url: String): String =
        URLDecoder.decode(url.substringAfterLast('/').substringBefore('?'), "UTF-8")

    private companion object {
        const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
        const val FIREBASE_PROJECT = "animewitcher-1c66d"
        const val FIREBASE_KEY = "AIzaSyAcbWRwfFNnCpoydDXlEALWnM_TYVcJOMU"
        const val MAX_SERVERS = 14
        // Servers that get a "copy link" button in the UI.
        val COPYABLE_SERVERS = setOf("PD", "MF", "MF2", "GF")
        val PIXELDRAIN_PAGE = Regex("""^https://(?:www\.)?pixeldrain\.com/u/([A-Za-z0-9_-]+)""")
        val MEDIAFIRE_DOWNLOAD_HOST = Regex("""download[0-9]*\.mediafire\.com""")
        const val MEDIAFIRE_HOPS = 6
    }
}