// WitanimeSource.kt — Witanime provider.
// Re-written from the flow used by the Witanime provider in Abodabodd/re-3arabi (no code copied):
//   search   -> GET /search?q=
//   details  -> anime / movie page HTML
//   links    -> watch page (CSRF) -> POST .../sources -> per-server token -> "gate" redirect -> embed URL
// The site rate-limits the gate endpoints (HTTP 429). This provider stops at the first 429 and
// reports it instead of retrying. Embed pages are returned as EMBED links (opened in a WebView);
// no host-specific extractors are bundled, and TLS verification stays on.
// NOTE: Witanime rotates domains. Change BASE_URL when the site moves.
package com.amine.anime3rbtest.sources

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject
import org.jsoup.Jsoup
import java.net.URLEncoder

class WitanimeSource : AnimeSource {
    override val id = "witanime"
    override val displayName = "Witanime"

    private val baseUrl = BASE_URL
    private val baseHost = java.net.URI(BASE_URL).host
    private val http = SourceHttp(USER_AGENT)

    private class ServerItem(
        val quality: String,
        val label: String,
        val token: String,
        val isStream: Boolean
    )

    private sealed class Unlock {
        class Ok(val url: String) : Unlock()
        object RateLimited : Unlock()
        class Failed(val why: String) : Unlock()
    }

    override suspend fun search(query: String): List<SourceSearchItem> = withContext(Dispatchers.IO) {
        val text = query.trim()
        if (text.isEmpty()) throw SourceException("اكتب كلمة للبحث.")
        val reply = http.get(
            "$baseUrl/search?q=${URLEncoder.encode(text, "UTF-8")}",
            headers = documentHeaders("$baseUrl/")
        ).requireOk("بحث Witanime")
        val doc = Jsoup.parse(reply.body, baseUrl)

        doc.select("div.grid a[href*='/anime/'], div.grid a[href*='/movie/']").mapNotNull { card ->
            val title = card.selectFirst("h3")?.text()?.trim().orEmpty()
            val href = card.absUrl("href")
            if (title.isEmpty() || href.isEmpty()) return@mapNotNull null
            SourceSearchItem(
                title = title,
                url = href,
                posterUrl = card.selectFirst("img")?.absUrl("src")?.takeIf { it.isNotEmpty() },
                note = if (href.contains("/movie/")) "فيلم" else null
            )
        }.distinctBy { it.url }
    }

    override suspend fun details(url: String): SourceAnimeDetails = withContext(Dispatchers.IO) {
        val pageUrl = requireHostIn(url, baseHost)
        val reply = http.get(pageUrl, headers = documentHeaders("$baseUrl/")).requireOk("صفحة الأنمي")
        val doc = Jsoup.parse(reply.body, pageUrl)

        val title = doc.selectFirst("h1 span[dir=ltr]")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: doc.selectFirst("h1")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim().orEmpty()
        if (title.isEmpty()) throw SourceException("لم أجد عنوان الأنمي في الصفحة؛ غالبًا تغيّر تصميم الموقع.")

        val poster = doc.selectFirst("img[src*='/posters/']")?.absUrl("src")?.takeIf { it.isNotEmpty() }
            ?: doc.selectFirst("meta[property=og:image]")?.attr("content")?.takeIf { it.isNotEmpty() }
        val plot = doc.selectFirst("p.leading-relaxed")?.text()?.trim()
            ?: doc.selectFirst("meta[property=og:description]")?.attr("content")?.trim().orEmpty()

        val tags = doc.select("div.flex-wrap.gap-2 span.rounded-full")
            .map { it.text().trim() }.filter { it.isNotEmpty() }

        var year: Int? = null
        doc.select("div.grid > div").forEach { box ->
            val label = box.selectFirst("span")?.text()?.trim().orEmpty()
            val value = box.selectFirst("p")?.text()?.trim().orEmpty()
            if (label.contains("السنة")) {
                year = Regex("""\d{4}""").find(value)?.value?.toIntOrNull()
            }
        }
        val status = if (doc.selectFirst("span:contains(مستمر)") != null) "مستمر" else null

        val isMovie = pageUrl.contains("/movie/")
        val episodes: List<SourceEpisode> = if (isMovie) {
            val watch = doc.selectFirst("a[href*='/watch/movie/']")?.absUrl("href")?.takeIf { it.isNotEmpty() }
                ?: pageUrl
            listOf(SourceEpisode(1, title, watch))
        } else {
            doc.select("div[data-episode-list] a[href*='/watch/']").mapNotNull { tag ->
                val href = tag.absUrl("href")
                if (href.isEmpty()) return@mapNotNull null
                val number = Regex("""/(\d+)$""").find(href.substringBefore('?'))?.groupValues?.get(1)?.toIntOrNull()
                    ?: Regex("""\d+""").find(tag.text())?.value?.toIntOrNull()
                SourceEpisode(number, "الحلقة ${number ?: ""}".trim(), href)
            }.distinctBy { it.data }.sortedBy { it.number ?: Int.MAX_VALUE }
        }

        SourceAnimeDetails(
            title = title,
            url = pageUrl,
            posterUrl = poster,
            plot = plot,
            tags = tags,
            year = year,
            status = status,
            episodes = episodes
        )
    }

    override suspend fun links(episode: SourceEpisode): SourceLinksResult = withContext(Dispatchers.IO) {
        val watchUrl = requireHostIn(episode.data.substringBefore('?').trimEnd('/'), baseHost)

        val page = http.get(watchUrl, headers = documentHeaders("$baseUrl/")).requireOk("صفحة الحلقة")
        val finalWatchUrl = page.url
        val csrf = CSRF_META.find(page.body)?.groupValues?.get(1)
            ?: CSRF_DATA.find(page.body)?.groupValues?.get(1)
            ?: throw SourceException("لم أجد رمز CSRF في صفحة الحلقة؛ غالبًا تغيّر تصميم الموقع.")
        val sourcesPath = SOURCES_URL.find(page.body)?.groupValues?.get(1)?.replace("\\/", "/")
            ?: "${finalWatchUrl.substringBefore('?').trimEnd('/')}/sources"
        val sourcesUrl = requireHostIn(abs(sourcesPath), baseHost)

        delay(300)
        val sourcesReply = http.post(sourcesUrl, headers = ajaxHeaders(csrf, finalWatchUrl))
        if (sourcesReply.code == 429) {
            return@withContext SourceLinksResult(
                emptyList(), listOf("Witanime يحدّ الطلبات حاليًا (HTTP 429). أعد المحاولة بعد دقيقة.")
            )
        }
        sourcesReply.requireOk("قائمة السيرفرات")

        val servers = try {
            parseServers(JSONObject(sourcesReply.body))
        } catch (e: JSONException) {
            throw SourceException("قائمة سيرفرات Witanime بصيغة غير متوقعة.", e)
        }
        if (servers.isEmpty()) {
            return@withContext SourceLinksResult(emptyList(), listOf("لا توجد سيرفرات لهذه الحلقة."))
        }

        val ordered = servers.sortedByDescending { if (it.isStream) 1 else 0 }.take(MAX_SERVERS)
        val links = ArrayList<SourcePlayLink>()
        val notes = ArrayList<String>()

        for ((index, server) in ordered.withIndex()) {
            when (val result = unlock(server, csrf, finalWatchUrl)) {
                is Unlock.Ok -> links.add(
                    SourcePlayLink(
                        label = (if (server.isStream) "" else "تحميل · ") + server.label + " " + server.quality,
                        url = result.url,
                        kind = classifyUrl(result.url),
                        quality = qualityFromLabel(server.quality),
                        headers = mapOf("Referer" to "$baseUrl/")
                    )
                )
                is Unlock.Failed -> notes.add("السيرفر ${server.label}: ${result.why}")
                Unlock.RateLimited -> {
                    notes.add(
                        "توقّف الجلب عند السيرفر ${server.label} لأن Witanime أعاد HTTP 429. " +
                            "تم عرض ما نجح قبله فقط؛ أعد المحاولة لاحقًا."
                    )
                    break
                }
            }
            if (index < ordered.size - 1) delay(GATE_DELAY_MS)
        }
        SourceLinksResult(links.distinctBy { it.url }, notes)
    }

    private fun parseServers(root: JSONObject): List<ServerItem> {
        val out = ArrayList<ServerItem>()

        fun readGroup(group: JSONObject?, isStream: Boolean) {
            if (group == null) return
            for (quality in group.keys()) {
                val arr = group.optJSONArray(quality) ?: continue
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val token = obj.optString("token")
                    if (token.isEmpty()) continue
                    val label = obj.optString("label").ifBlank {
                        obj.optString("name", if (isStream) "Server" else "Download")
                    }
                    out.add(ServerItem(quality, label, token, isStream))
                }
            }
        }

        readGroup(root.optJSONObject("players"), true)
        readGroup(root.optJSONObject("downloads"), false)
        root.optJSONObject("versions")?.let { versions ->
            for (name in versions.keys()) {
                val version = versions.optJSONObject(name) ?: continue
                readGroup(version.optJSONObject("players"), true)
                readGroup(version.optJSONObject("downloads"), false)
            }
        }
        return out
    }

    private fun unlock(server: ServerItem, csrf: String, watchUrl: String): Unlock {
        return try {
            val token = URLEncoder.encode(server.token, "UTF-8")
            if (server.isStream) unlockStream(token, csrf, watchUrl) else unlockDownload(token, csrf, watchUrl)
        } catch (e: SourceException) {
            Unlock.Failed(e.message ?: "فشل")
        } catch (e: JSONException) {
            Unlock.Failed("ردّ غير متوقع")
        } catch (e: IllegalArgumentException) {
            Unlock.Failed("عنوان غير صالح في ردّ الموقع")
        }
    }

    private fun unlockStream(token: String, csrf: String, watchUrl: String): Unlock {
        val source = http.post("$baseUrl/watch/stream-source/$token", headers = ajaxHeaders(csrf, watchUrl))
        if (source.code == 429) return Unlock.RateLimited
        if (source.code !in 200..299) return Unlock.Failed("HTTP ${source.code} من stream-source")

        var gatePath = "/watch/stream-gate/$token"
        var referrerPolicy = "no-referrer"
        runCatching { JSONObject(source.body) }.getOrNull()?.let { json ->
            json.optString("gateUrl").takeIf { it.isNotBlank() }?.let { gatePath = it }
            json.optString("referrerPolicy").takeIf { it.isNotBlank() }?.let { referrerPolicy = it }
        }
        val gateUrl = requireHostIn(abs(gatePath), baseHost)

        val gateHeaders = HashMap<String, String>(documentHeaders(null))
        gateHeaders["Sec-Fetch-Site"] = "same-origin"
        gateHeaders["Sec-Fetch-Dest"] = "iframe"
        if (referrerPolicy.equals("origin", ignoreCase = true)) gateHeaders["Referer"] = "$baseUrl/"

        val gate = http.get(gateUrl, headers = gateHeaders, followRedirects = false)
        if (gate.code == 429) return Unlock.RateLimited

        var embed = gate.header("Location")
        if (embed.isNullOrBlank()) {
            val body = gate.body
            embed = Jsoup.parse(body, gateUrl).selectFirst("iframe[src]")?.absUrl("src")
                ?: Regex("""url=['"]([^'"]+)['"]""").find(body)?.groupValues?.get(1)
                ?: Regex("""href=["'](https?://[^"']+)["']""").find(body)?.groupValues?.get(1)
        }
        return finishUnlock(embed)
    }

    private fun unlockDownload(token: String, csrf: String, watchUrl: String): Unlock {
        val source = http.post("$baseUrl/watch/download-source/$token", headers = ajaxHeaders(csrf, watchUrl))
        if (source.code == 429) return Unlock.RateLimited
        if (source.code !in 200..299) return Unlock.Failed("HTTP ${source.code} من download-source")

        val gateHeaders = HashMap<String, String>(documentHeaders(watchUrl))
        val gate = http.get("$baseUrl/watch/download-gate/$token", headers = gateHeaders, followRedirects = false)
        if (gate.code == 429) return Unlock.RateLimited
        return finishUnlock(gate.header("Location"))
    }

    private fun finishUnlock(rawUrl: String?): Unlock {
        val resolved = rawUrl?.trim()?.takeIf { it.isNotEmpty() }?.let { abs(it) }
            ?: return Unlock.Failed("لم يعطِ الموقع رابطًا")
        if (!resolved.startsWith("https://")) return Unlock.Failed("الرابط غير مشفّر (HTTPS فقط)")
        return Unlock.Ok(resolved)
    }

    private fun abs(path: String): String = java.net.URI(baseUrl).resolve(path.trim()).toString()

    private fun documentHeaders(referer: String?): Map<String, String> {
        val headers = HashMap<String, String>()
        headers["Accept"] = "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
        headers["Upgrade-Insecure-Requests"] = "1"
        headers["Sec-Fetch-Dest"] = "document"
        headers["Sec-Fetch-Mode"] = "navigate"
        if (referer != null) {
            headers["Referer"] = referer
            headers["Sec-Fetch-Site"] = "same-origin"
        } else {
            headers["Sec-Fetch-Site"] = "none"
        }
        return headers
    }

    private fun ajaxHeaders(csrf: String, referer: String): Map<String, String> = mapOf(
        "Accept" to "application/json",
        "X-CSRF-TOKEN" to csrf,
        "Origin" to baseUrl,
        "Referer" to referer,
        "Sec-Fetch-Site" to "same-origin",
        "Sec-Fetch-Mode" to "cors",
        "Sec-Fetch-Dest" to "empty"
    )

    private companion object {
        const val BASE_URL = "https://witanime.site"
        const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        const val MAX_SERVERS = 8
        const val GATE_DELAY_MS = 2000L
        val CSRF_META = Regex("""name=['"]csrf-token['"]\s+content=['"]([^'"]+)['"]""")
        val CSRF_DATA = Regex("""data-csrf=['"]([^'"]+)['"]""")
        val SOURCES_URL = Regex("""sourcesUrl\s*:\s*['"]([^'"]+)['"]""")
    }
}