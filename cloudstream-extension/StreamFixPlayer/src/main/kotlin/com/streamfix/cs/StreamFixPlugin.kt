package com.streamfix.cs

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import com.lagradost.cloudstream3.actions.VideoClickAction
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.lagradost.cloudstream3.ui.result.LinkLoadingResult
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.utils.UiText
import org.json.JSONArray
import org.json.JSONObject

/**
 * Cloudstream only offers a fixed list of external players (VLC, MPV, ...).
 * This extension adds StreamFix to that list: "Play in StreamFix" appears when you
 * tap or long-press an episode/movie, and it can be picked as the default player in
 * Settings → Player → Player.
 *
 * Unlike the built-in VLC/MPV handoff, it also passes each link's headers
 * (Referer / User-Agent / Cookie), all subtitles and every backup mirror, so the
 * StreamFix app can avoid the 403 → "bad HTTP 2004" error and switch mirror on failure.
 */
@CloudstreamPlugin
class StreamFixPlugin : Plugin() {
    override fun load(context: Context) {
        registerVideoClickAction(StreamFixAction())
    }
}

class StreamFixAction : VideoClickAction() {
    companion object {
        const val PACKAGE = "com.streamfix"
        const val ACTIVITY = "com.streamfix.MainActivity"
    }

    override val name: UiText = UiText.DynamicString("Play in StreamFix")

    /** Can be chosen as the one-tap default player in Cloudstream settings. */
    override val isPlayer = true

    /** Cloudstream shows its source picker first; the picked link plays, the rest become backups. */
    override val oneSource = true

    override fun shouldShow(context: Context?, video: ResultEpisode?): Boolean {
        if (context == null) return true
        return try {
            context.packageManager.getPackageInfo(PACKAGE, 0)
            true
        } catch (e: Throwable) {
            // Package visibility can hide it on some devices – show anyway, launching will tell.
            true
        }
    }

    override suspend fun runAction(
        context: Context?,
        video: ResultEpisode,
        result: LinkLoadingResult,
        index: Int?
    ) {
        val links = result.links
        if (links.isEmpty()) return
        val chosen = (if (index != null) links.getOrNull(index) else null) ?: links.first()
        val ordered = listOf(chosen) + links.filter { it !== chosen }

        val mirrors = JSONArray()
        for (link in ordered) {
            try {
                val h = JSONObject()
                link.headers.forEach { (k, v) -> h.put(k, v) }
                val ref = link.referer
                if (ref.isNotBlank() && !h.has("Referer") && !h.has("referer")) h.put("Referer", ref)
                val m = JSONObject()
                m.put("url", link.url)
                m.put("name", safe { link.name } ?: "Source")
                m.put("source", safe { link.source } ?: "")
                m.put("quality", safe { link.quality } ?: 0)
                m.put("type", safe { link.type.name } ?: "")
                m.put("headers", h)
                mirrors.put(m)
            } catch (e: Throwable) {
            }
        }

        val subs = JSONArray()
        for (sub in result.subs) {
            try {
                val sh = JSONObject()
                safe { sub.headers }?.forEach { (k, v) -> sh.put(k, v) }
                val s = JSONObject()
                s.put("url", sub.url)
                s.put("name", safe { sub.name } ?: safe { sub.originalName } ?: "Subtitle")
                s.put("lang", safe { sub.languageCode } ?: "")
                s.put("headers", sh)
                subs.put(s)
            } catch (e: Throwable) {
            }
        }

        // Headers of the chosen link, as a Bundle (what most external players read)
        val headerBundle = Bundle()
        mirrors.optJSONObject(0)?.optJSONObject("headers")?.let { h ->
            val keys = h.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                headerBundle.putString(k, h.optString(k))
            }
        }

        val title = buildTitle(video)

        val intent = Intent(Intent.ACTION_VIEW).apply {
            component = ComponentName(PACKAGE, ACTIVITY)
            setDataAndType(Uri.parse(chosen.url), "video/*")
            putExtra("title", title)
            putExtra("headers", headerBundle)
            putExtra("streamfix_links", mirrors.toString())
            putExtra("streamfix_subs", subs.toString())
            putExtra("streamfix_id", safe { video.id.toString() } ?: "")
            val pos = safe { video.position } ?: 0L
            if (pos > 0) putExtra("position", pos)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        launch(intent)
    }

    private fun buildTitle(video: ResultEpisode): String {
        val header = safe { video.headerName } ?: ""
        val season = safe { video.season }
        val episode = safe { video.episode }
        val epName = safe { video.name }
        val sb = StringBuilder(header)
        if (season != null && episode != null && episode > 0) sb.append("  S").append(season).append(":E").append(episode)
        else if (episode != null && episode > 0 && (epName != null && epName != header)) sb.append("  E").append(episode)
        if (!epName.isNullOrBlank() && epName != header) sb.append(" · ").append(epName)
        return sb.toString().ifBlank { "StreamFix" }
    }

    private inline fun <T> safe(block: () -> T): T? = try {
        block()
    } catch (e: Throwable) {
        null
    }
}
