// Anime3rbSource.kt — Anime3rb provider.
// Re-written from the flow used by the Anim3rb provider in Abodabodd/re-3arabi (no code copied):
//   search   -> Livewire component on the home page (POST /livewire/update)
//   details  -> series/episode page HTML (h1, p.synopsis, .video-list)
//   links    -> episode page -> video.vid3rb.com player page -> `var video_sources = [...]`
// Premium-only qualities are listed in the notes and never unlocked.
package com.amine.anime3rbtest.sources

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.jsoup.Jsoup

class Anime3rbSource : AnimeSource {
    override val id = "anime3rb"
    override val displayName = "Anime3rb"

    private val baseUrl = "https://anime3rb.com"
    private val playerBase = "https://video.vid3rb.com/"
    private val http = SourceHttp(USER_AGENT)

    override suspend fun search(query: String): List<SourceSearchItem> = withContext(Dispatchers.IO) {
        val text = query.trim()
        if (text.isEmpty()) throw SourceException("اكتب كلمة للبحث.")

        val home = http.get("$baseUrl/").requireOk("صفحة Anime3rb الرئيسية")
        val doc = Jsoup.parse(home.body, baseUrl)

        val scriptTag = doc.selectFirst("script[data-csrf]")
            ?: throw SourceException("لم أجد رمز CSRF في صفحة Anime3rb؛ غالبًا تغيّر تصميم الموقع.")
        val csrf = scriptTag.attr("data-csrf")
        val updateUrl = scriptTag.attr("data-update-uri").takeIf { it.isNotBlank() }
            ?.let { java.net.URI(baseUrl).resolve(it).toString() }
            ?: "$baseUrl/livewire/update"
        requireHostIn(updateUrl, "anime3rb.com")

        val snapshot = doc.selectFirst("form[wire:id]")?.attr("wire:snapshot")
            ?.takeIf { it.isNotBlank() }
            ?: throw SourceException("لم أجد نموذج البحث (Livewire) في صفحة Anime3rb؛ غالبًا تغيّر تصميم الموقع.")

        val payload = JSONObject()
            .put("_token", csrf)
            .put(
                "components",
                JSONArray().put(
                    JSONObject()
                        .put("snapshot", snapshot)
                        .put("updates", JSONObject().put("query", text))
                        .put("calls", JSONArray())
                )
            )

        val reply = http.post(
            updateUrl,
            headers = mapOf(
                "Accept" to "*/*",
                "X-Livewire" to "1",
                "Origin" to baseUrl,
                "Referer" to "$baseUrl/"
            ),
            body = payload.toString(),
            contentType = "application/json"
        ).requireOk("بحث Anime3rb")

        val html = try {
            JSONObject(reply.body)
                .getJSONArray("components")
                .getJSONObject(0)
                .getJSONObject("effects")
                .getString("html")
        } catch (e: JSONException) {
            throw SourceException("ردّ بحث Anime3rb بصيغة غير متوقعة.", e)
        }

        Jsoup.parse(html, baseUrl).select("a.simple-title-card").mapNotNull { card ->
            val title = cleanTitle(card.selectFirst("h4")?.text().orEmpty())
            val link = card.absUrl("href")
            if (title.isEmpty() || link.isEmpty()) return@mapNotNull null
            SourceSearchItem(
                title = title,
                url = link,
                posterUrl = card.selectFirst("img")?.absUrl("src")?.takeIf { it.isNotEmpty() },
                note = card.selectFirst(".badge")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            )
        }.distinctBy { it.url }
    }

    override suspend fun details(url: String): SourceAnimeDetails = withContext(Dispatchers.IO) {
        val pageUrl = requireHostIn(url, "anime3rb.com")
        val reply = http.get(pageUrl).requireOk("صفحة الأنمي")
        val doc = Jsoup.parse(reply.body, pageUrl)

        val h1 = doc.selectFirst("h1")?.text().orEmpty()
        val title = EPISODE_SUFFIX.replace(h1, "").trim()
            .ifEmpty { doc.title().trim() }
        if (title.isEmpty()) throw SourceException("لم أجد عنوان الأنمي في الصفحة؛ غالبًا تغيّر تصميم الموقع.")

        val poster = doc.selectFirst("img[alt*='بوستر']")?.absUrl("src")?.takeIf { it.isNotEmpty() }
        val plot = doc.selectFirst("p.synopsis")?.text()?.trim()
            ?: doc.selectFirst("meta[name=description]")?.attr("content")?.trim().orEmpty()

        val episodes = doc.select(".video-list a").mapNotNull { element ->
            val href = element.absUrl("href")
            if (href.isEmpty()) return@mapNotNull null
            val data = element.selectFirst(".video-data")
            val numberText = data?.children()?.getOrNull(0)?.text().orEmpty()
            val nameText = data?.children()?.getOrNull(1)?.text().orEmpty()
            val number = numberText.filter { it.isDigit() }.toIntOrNull()
            SourceEpisode(
                number = number,
                title = nameText.ifBlank { numberText }.ifBlank { "حلقة" },
                data = href
            )
        }.distinctBy { it.data }.sortedBy { it.number ?: Int.MAX_VALUE }

        SourceAnimeDetails(
            title = title,
            url = pageUrl,
            posterUrl = poster,
            plot = plot,
            tags = emptyList(),
            year = null,
            status = null,
            episodes = episodes
        )
    }

    override suspend fun links(episode: SourceEpisode): SourceLinksResult = withContext(Dispatchers.IO) {
        val episodeUrl = requireHostIn(episode.data, "anime3rb.com")
        val page = http.get(episodeUrl).requireOk("صفحة الحلقة")

        val match = PLAYER_URL.find(page.body)
            ?: return@withContext SourceLinksResult(
                emptyList(),
                listOf("لم أجد مشغّل video.vid3rb.com في صفحة الحلقة (قد تكون الحلقة غير متاحة أو تغيّرت الصفحة).")
            )
        val playerUrl = match.value.replace("\\", "").replace("&amp;", "&")
        requireHostIn(playerUrl, "vid3rb.com")

        val player = http.get(
            playerUrl,
            headers = mapOf("Referer" to "$baseUrl/", "Sec-Fetch-Dest" to "iframe")
        ).requireOk("صفحة المشغّل")

        val notes = ArrayList<String>()
        val links = ArrayList<SourcePlayLink>()
        var premiumSkipped = 0
        var arrays = 0

        for (m in VIDEO_SOURCES.findAll(player.body)) {
            arrays++
            val list = try {
                JSONArray(m.groupValues[1])
            } catch (e: JSONException) {
                notes.add("تعذّر قراءة قائمة المصادر من المشغّل.")
                continue
            }
            for (i in 0 until list.length()) {
                val item = list.optJSONObject(i) ?: continue
                val src = item.optString("src").replace("&amp;", "&").trim()
                if (src.isEmpty()) continue
                if (item.optBoolean("premium", false)) {
                    premiumSkipped++
                    continue
                }
                val label = item.optString("label").ifBlank { "Unknown" }
                links.add(
                    SourcePlayLink(
                        label = "Anime3rb $label",
                        url = src,
                        kind = classifyUrl(src).let { if (it == PlayKind.EMBED) PlayKind.DIRECT else it },
                        quality = qualityFromLabel(label),
                        headers = mapOf("Referer" to playerBase, "User-Agent" to USER_AGENT)
                    )
                )
            }
        }

        if (arrays == 0) notes.add("صفحة المشغّل لا تحتوي قائمة video_sources (غالبًا تغيّر المشغّل).")
        if (premiumSkipped > 0) notes.add("تم تجاهل $premiumSkipped جودة مخصصة للمشتركين (premium).")
        SourceLinksResult(links.distinctBy { it.url }.sortedByDescending { it.quality ?: 0 }, notes)
    }

    private fun cleanTitle(raw: String): String =
        raw.replace(Regex("بترجمة.*"), "").replace(Regex("\\s+"), " ").trim()

    private companion object {
        const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
        val EPISODE_SUFFIX = Regex("الحلقة\\s*\\d+")
        val PLAYER_URL =
            Regex("""https:(?:\\/|/){2}video\.vid3rb\.com(?:\\/|/)player(?:\\/|/)[^"'\s<]+""")
        val VIDEO_SOURCES =
            Regex("""var\s+video_sources\s*=\s*(\[.*?\]);""", RegexOption.DOT_MATCHES_ALL)
    }
}