// Version = GitHub Actions run number, so Cloudstream sees every new build as an update
version = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()

cloudstream {
    description = "Adds “Play in StreamFix” as a video player. Sends the link, its headers, subtitles and backup mirrors to the StreamFix app (fixes bad HTTP 2004 / buffering)."
    authors = listOf("StreamFix")
    status = 1
    tvTypes = listOf("Movie", "TvSeries", "Anime", "AnimeMovie", "Cartoon", "Documentary", "AsianDrama", "Others")
    language = "en"
}
