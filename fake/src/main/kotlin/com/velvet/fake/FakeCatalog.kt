package com.velvet.fake

import com.velvet.core.model.StreamSource
import com.velvet.core.model.subtitles.SubtitleOffsetKey
import com.velvet.core.model.tracks.AudioOutput
import com.velvet.core.model.tracks.AudioTrackCandidate
import com.velvet.core.model.tracks.LiveAudioTrack
import com.velvet.core.model.tracks.LiveTextTrack
import com.velvet.core.model.tracks.PlayerTracks
import com.velvet.core.model.tracks.TextTrackCandidate
import com.velvet.core.model.tracks.TrackRef
import com.velvet.feature.api.CastInfo
import com.velvet.feature.api.CastPerson
import com.velvet.feature.api.ContinueItem
import com.velvet.feature.api.Episode
import com.velvet.feature.api.LibraryCatalog
import com.velvet.feature.api.LogoStyle
import com.velvet.feature.api.PlaybackItem
import com.velvet.feature.api.SearchResults
import com.velvet.feature.api.SkipSegment
import com.velvet.feature.api.SourceOption
import com.velvet.feature.api.Title
import com.velvet.feature.api.TitleDetails
import com.velvet.feature.api.TitleKind
import com.velvet.feature.api.TitleRatings
import com.velvet.feature.api.TrackOption
import com.velvet.feature.api.WatchProgress
import com.velvet.feature.api.catalogRuntimeMs
import com.velvet.feature.api.formatImdbRating
import com.velvet.feature.api.parseSizeBytes

internal class Seed(
    val id: String, val name: String, val year: String, val kind: TitleKind, val genres: List<String>,
    val runtime: Int, val age: String, val scene: String, val palette: String, val seed: Int,
    val logo: LogoStyle, val fx: Float, val synopsis: String, val imdbRating: String? = null,
)

object FakeCatalog {
    private val S = TitleKind.Series
    private val M = TitleKind.Movie

    internal val seeds: List<Seed> = listOf(
        Seed("meridian", "Saltwater Meridian", "2025", S, listOf("Mystery", "Drama"), 52, "16+", "sea", "0b1730,27477a,e08a5b,ffb37a,07101f", 11, LogoStyle.Serif, 0.7f,
            "A tide surveyor returns to the island that erased her family from its records, and finds the sea keeping a ledger of its own.", "8.9"),
        Seed("lantern", "The Lantern Cartographer", "2024", M, listOf("Adventure", "Fantasy"), 131, "12+", "peaks", "0a1026,23306b,6b5aa8,ffd58a,0a0b1c", 23, LogoStyle.Serif, 0.72f,
            "A mapmaker who can only chart places by night follows a single lantern across a mountain range no one admits exists.", "8.4"),
        Seed("ashfall", "Ashfall Protocol", "2026", M, listOf("Thriller", "Sci-Fi"), 118, "16+", "city", "12060f,4a1230,b3362f,ff7a45,0b0408", 37, LogoStyle.Condensed, 0.68f,
            "When a city loses power for nine minutes, one traffic engineer notices that nothing came back quite the same.", "7.8"),
        Seed("orchard", "Glass Orchard", "2023", M, listOf("Drama", "Romance"), 107, "12+", "forest", "0d1f1c,1f4a40,7fb59a,e9f5c9,081311", 41, LogoStyle.Spaced, 0.66f,
            "Two rival growers inherit the same greenhouse and one impossible season to keep it standing.", "8.1"),
        Seed("winters", "Nine Winters North", "2025", S, listOf("Crime", "Drama"), 58, "18+", "peaks", "0c1420,2a3d52,8fa6b8,dfeeff,0a1018", 53, LogoStyle.Condensed, 0.3f,
            "A retired trooper is the only witness to a crime that will not be committed for nine more years.", "8.6"),
        Seed("hollow", "Hollow Sun", "2026", M, listOf("Sci-Fi", "Adventure"), 144, "12+", "dunes", "2a0f2e,8a2f4f,f08a4b,ffd27a,1a0a14", 67, LogoStyle.Wide, 0.7f,
            "A desert convoy crosses a world whose star is slowly being emptied, carrying the one thing that might refill it.", "9.1"),
        Seed("tidewake", "Tidewake", "2024", M, listOf("Action", "Thriller"), 112, "16+", "sea", "041418,0d4750,17a39a,8ff5e0,031012", 71, LogoStyle.Wide, 0.4f,
            "A salvage diver has one tide to raise a wreck that three governments insist never sank."),
        Seed("engine", "The Quiet Engine", "2022", M, listOf("Drama"), 122, "12+", "road", "1c1230,5a2f6a,e0714f,ffc46b,120b1c", 83, LogoStyle.Serif, 0.5f,
            "A long-haul driver and a runaway mechanic rebuild a truck, and most of a life, between two coasts."),
        Seed("copper", "Copper Vale", "2025", S, listOf("Western", "Drama"), 49, "16+", "dunes", "241307,7a3c14,d98a3a,ffe0a0,150b04", 97, LogoStyle.Condensed, 0.35f,
            "A mining town votes to move itself, one building at a time, before the valley floods."),
        Seed("paper", "Paper Satellites", "2026", S, listOf("Sci-Fi", "Comedy"), 34, "12+", "orbit", "070a1f,1a1f5c,4a3fb0,9ad0ff,04061a", 101, LogoStyle.Geometric, 0.6f,
            "An underfunded space agency keeps its last station alive with office supplies and stubbornness."),
        Seed("marrow", "Marrow & Vine", "2023", M, listOf("Horror", "Mystery"), 101, "18+", "forest", "140a12,3a1530,7a2a4a,ff8fa3,0c060a", 113, LogoStyle.Serif, 0.4f,
            "A vineyard's oldest root cellar starts returning things its owners buried on purpose."),
        Seed("lullaby", "Low Orbit Lullaby", "2024", M, listOf("Animation", "Family"), 96, "6+", "orbit", "1a0b3a,4b2a8a,c05aa8,ffd0f0,10062a", 127, LogoStyle.Geometric, 0.45f,
            "A maintenance robot sings a broken satellite back to sleep and wakes something much larger."),
        Seed("kestrel", "Kestrel Road", "2025", M, listOf("Thriller", "Crime"), 109, "16+", "road", "07141c,17384a,3f7f8a,ffe9a8,050e14", 131, LogoStyle.Spaced, 0.6f,
            "One wrong turn, one borrowed car, and forty miles of road that locals do not drive after dark."),
        Seed("lighthouse", "The Ninth Lighthouse", "2022", S, listOf("Fantasy", "Mystery"), 55, "12+", "sea", "150c2a,3b2a70,8a5fc0,ffe2a8,0d0820", 149, LogoStyle.Serif, 0.62f,
            "Eight lighthouses guard the coast. The ninth only appears to ships that are already lost."),
        Seed("emberline", "Emberline", "2026", M, listOf("Action", "Drama"), 127, "16+", "figure", "170806,5a1a0c,c8501e,ffb05a,0d0504", 151, LogoStyle.Wide, 0.5f,
            "A wildfire crew chief walks the line between the blaze she can see and the one her brother started."),
        Seed("static", "Static Bloom", "2025", S, listOf("Anime", "Sci-Fi"), 24, "12+", "arcs", "0a0720,2a1a6a,6a2ac0,5ff0e0,070418", 163, LogoStyle.Geometric, 0.5f,
            "In a city tuned to a single frequency, a radio repair girl hears the one station that answers back."),
        Seed("vantablue", "Vantablue", "2024", M, listOf("Mystery", "Sci-Fi"), 115, "16+", "figure", "020814,0a2350,1f5fd0,8fd0ff,01040c", 173, LogoStyle.Spaced, 0.5f,
            "A colour chemist invents a blue so deep that people who look at it start remembering other lives."),
        Seed("thornfield", "Thornfield Signal", "2023", S, listOf("Drama", "History"), 47, "12+", "forest", "17140a,4a4320,a89a4a,fff0b0,0e0c06", 181, LogoStyle.Condensed, 0.6f,
            "A rural telegraph office becomes the quiet centre of a war fought entirely in messages."),
        Seed("halcyon", "Halcyon Drift", "2026", M, listOf("Sci-Fi", "Drama"), 136, "12+", "orbit", "03121a,0d3a4a,2a8a90,b0fff0,020b10", 191, LogoStyle.Wide, 0.68f,
            "The last crew of a generation ship debate whether to wake the passengers for a landing that may not hold."),
        Seed("ghosts", "Northbound Ghosts", "2025", M, listOf("Horror", "Road"), 98, "18+", "road", "0a0a12,22223a,55557a,d0d8ff,06060c", 197, LogoStyle.Condensed, 0.5f,
            "Every hitchhiker on this highway is heading north. None of them will say what is behind them."),
        Seed("sable", "Sable Harbor", "2024", S, listOf("Crime", "Thriller"), 51, "16+", "city", "050d16,12304a,1f6a8a,ffd48a,030910", 211, LogoStyle.Spaced, 0.55f,
            "A harbour pilot guides the wrong ship into port and becomes the only person who knows what it carried."),
        Seed("choir", "Dust Choir", "2023", M, listOf("Music", "Drama"), 104, "12+", "dunes", "20102a,5a2a5a,c06a7a,ffd8c0,140a1a", 223, LogoStyle.Serif, 0.55f,
            "Six strangers stranded by a sandstorm find the only thing they share is a song none of them wrote."),
    )
    private val seedById = seeds.associateBy { it.id }

    private fun Seed.art(w: Int, h: Int, fx: Float, variant: Int, scene: String = this.scene, seed: Int = this.seed) =
        ArtSpec(scene, palette, seed, fx, variant, w, h).toUri()

    private fun Seed.toTitle() = Title(
        id = id, name = name, kind = kind, year = year, genres = genres, runtimeMinutes = runtime, ageRating = age,
        synopsis = synopsis, badges = listOf("4K", "Dolby Vision", "Atmos"), ratings = TitleRatings(imdb = formatImdbRating(imdbRating)),
        poster = art(400, 600, 0.5f, 1), landscape = art(800, 450, fx, 3), backdrop = art(1920, 1080, 0.7f, 0), logoStyle = logo,
    )

    val titles: List<Title> = seeds.map { it.toTitle() }
    private val byId = titles.associateBy { it.id }
    fun title(id: String): Title? = byId[id]
    private fun ids(vararg id: String) = id.map { byId.getValue(it) }

    val featured: List<Title> = ids("hollow", "lantern", "meridian", "ashfall", "halcyon", "static")
    val progress: Map<String, WatchProgress> = mapOf(
        "meridian" to WatchProgress(2, 4, 0.41f, 31),
        "winters" to WatchProgress(1, 7, 0.84f, 9),
        "paper" to WatchProgress(3, 2, 0.35f, 22),
        "engine" to WatchProgress(fraction = 0.61f, remainingMinutes = 48),
        "lantern" to WatchProgress(fraction = 0.22f, remainingMinutes = 100),
        "hollow" to WatchProgress(fraction = 0.50f, remainingMinutes = 72),
    )
    val continueWatching: List<ContinueItem> =
        listOf("meridian", "winters", "paper", "engine", "lantern").map { ContinueItem(byId.getValue(it), progress.getValue(it)) }
    val topPicks: List<Title> = ids("lantern", "ashfall", "orchard", "tidewake", "lullaby", "emberline", "halcyon", "choir", "vantablue", "kestrel")
    val newSeries: List<Title> = titles.filter { it.kind == TitleKind.Series }
    val thrillers: List<Title> = titles.filter { "Thriller" in it.genres || "Mystery" in it.genres }
    /** The demo addons' catalogs that Library can show, and what is in them. */
    private val libraryCatalogTitles: List<Pair<LibraryCatalog, List<Title>>> = listOf(
        LibraryCatalog("shelf-movies", "Downloads · Movies", "Home Shelf") to ids("tidewake", "engine", "lullaby", "marrow", "choir", "ghosts", "orchard", "emberline", "vantablue"),
        LibraryCatalog("shelf-series", "Downloads · Series", "Home Shelf") to ids("copper", "sable", "thornfield", "paper"),
        LibraryCatalog("reel-movies", "Night Cinema · Movies", "Open Reel") to ids("ashfall", "kestrel", "tidewake"),
        LibraryCatalog("reel-search", "Find a Film · Movies", "Open Reel", available = false) to emptyList(),
    )
    val libraryCatalogs: List<LibraryCatalog> = libraryCatalogTitles.map { it.first }
    internal fun titlesOf(catalog: LibraryCatalog): List<Title> = libraryCatalogTitles.first { it.first.key == catalog.key }.second
    val initialWatchlist: Set<String> = linkedSetOf("orchard", "lighthouse", "static", "halcyon", "sable", "copper")

    const val SEASONS = 3
    private val pool = listOf(
        "Dead Reckoning", "The Long Fetch", "Ground Swell", "Lee Shore", "Soundings", "Half Light", "Borrowed Hours", "Night Signals",
        "Undertow", "A Fair Wind", "Paper Charts", "The Narrow Channel", "Salt Road", "First Frost", "What the Map Kept", "Slow Fuse",
    )
    private val named = mapOf("winters.1.7" to "Thaw", "paper.3.2" to "Stapler")
    private val meridianSeason2 = listOf("Slack Water" to 54, "What the Chart Omits" to 51, "Neap" to 49, "The Tide Ledger" to 52, "Spring Line" to 56, "Low Water Mark" to 58)
    private val stillScenes = listOf("figure", "sea", "city", "peaks", "forest", "road", "dunes")

    private fun still(seed: Seed, season: Int, n: Int): String {
        val i = n + ((season + 1) % 3) * 10
        return seed.art(800, 450, 0.3f + ((i * 37) % 40) / 100f, 0, scene = stillScenes[i % stillScenes.size], seed = seed.seed + i * 13)
    }

    private val castFirst = listOf("Ines", "Tobias", "Mara", "Jonah", "Selin", "Arlo", "Petra", "Caius", "Noor", "Elias", "Wren", "Dario")
    private val castLast = listOf("Vey", "Arkwright", "Solano", "Brandt", "Okafor", "Lindqvist", "Marlowe", "Petrakis", "Hale", "Duret", "Ashby", "Kovan")
    private val roles = listOf("The Surveyor", "Harbour Master", "Archivist", "Ferry Captain", "The Cartographer", "Keeper", "Night Clerk", "Diver", "Inspector", "Lamplighter")

    private fun person(n: Int) = "${castFirst[n % castFirst.size]} ${castLast[(n * 7 + 3) % castLast.size]}"

    /**
     * Demo cast covering the overlay's three states with invented people: series get credited people
     * with generated portraits and per-episode guest stars (the TMDB look), rated movies get names only
     * (the addon look), and unrated movies have none, so the player hides Cast.
     */
    fun cast(titleId: String, season: Int?, episode: Int?): CastInfo? {
        val seed = seedById[titleId] ?: return null
        if (seed.kind == TitleKind.Series) {
            val regulars = (0 until 6).map { i ->
                CastPerson(person(seed.seed + i), roles[(seed.seed + i) % roles.size], seed.art(240, 320, 0.5f, 0, scene = "figure", seed = seed.seed + i * 17))
            }
            val ep = (season ?: 1) * 10 + (episode ?: 1)
            val taken = regulars.map { it.name }.toMutableSet()
            val guestNumbers = generateSequence(seed.seed + 40 + ep * 3) { it + 1 }.filter { taken.add(person(it)) }.take(2).toList()
            val guests = guestNumbers.mapIndexed { i, n ->
                CastPerson(person(n), roles[n % roles.size], seed.art(240, 320, 0.5f, 0, scene = "figure", seed = n * 31).takeIf { i == 0 }, guestStar = true)
            }
            return CastInfo.Credited(regulars + guests)
        }
        if (seed.imdbRating == null) return null
        return CastInfo.NamesOnly((0 until 5).map { person(seed.seed + it) }.distinct())
    }

    fun episodes(titleId: String, season: Int): List<Episode> {
        val seed = seedById[titleId] ?: return emptyList()
        if (seed.kind != TitleKind.Series || season !in 1..SEASONS) return emptyList()
        if (titleId == "meridian" && season == 2) {
            return meridianSeason2.mapIndexed { i, (name, min) -> Episode(season, i + 1, name, min, still(seed, season, i + 1)) }
        }
        val off = seed.seed + season * 5
        return (1..8).map { n ->
            Episode(season, n, named["$titleId.$season.$n"] ?: pool[(off + n) % pool.size], seed.runtime + ((n * 7 + season) % 9) - 4, still(seed, season, n))
        }
    }

    private class Src(val q: String, val hdr: String, val audio: String, val size: String, val addon: String)
    private val sourceSeeds = listOf(
        Src("4K", "Dolby Vision", "TrueHD 7.1 Atmos", "61.2 GB", "Relay"),
        Src("4K", "Dolby Vision", "E-AC-3 Atmos", "24.8 GB", "Northwind"),
        Src("4K", "HDR10", "DTS-HD MA 5.1", "38.4 GB", "Relay"),
        Src("1080p", "SDR", "E-AC-3 5.1", "6.1 GB", "Harbor"),
    )

    fun sources(demoStreamUrl: String? = null): List<SourceOption> = sourceSeeds.mapIndexed { i, s ->
        val group = "${s.addon}-${s.q}-${s.hdr}".lowercase().replace(' ', '-')
        SourceOption(
            "src$i", s.q, s.hdr, s.audio, parseSizeBytes(s.size), s.addon, "TrueHD" in s.audio,
            demoStreamUrl?.let { StreamSource.DirectHttp(url = it, bingeGroup = group) }, group,
        )
    }

    fun audioTracks(source: SourceOption): List<TrackOption> = listOf(
        TrackOption("English", source.audio, if (source.decodesToPcm) "PCM 7.1" else null),
        TrackOption("English", "AC-3 5.1"), TrackOption("Spanish", "E-AC-3 5.1"), TrackOption("Commentary", "AAC 2.0"),
    )
    val subtitleTracks: List<TrackOption> = listOf(
        TrackOption("Off"), TrackOption("English"), TrackOption("English", "For the deaf and hard of hearing"),
        TrackOption("Spanish"), TrackOption("German"),
    )
    val introSegment = SkipSegment(50_000L, 181_000L, "Skip intro")

    private fun audio(g: Int, lang: String, label: String, out: AudioOutput, ch: Int, codec: String, def: Boolean = false, atmos: Boolean = false, comm: Boolean = false) =
        LiveAudioTrack(TrackRef(g, 0), AudioTrackCandidate(TrackRef(g, 0), lang, label, isDefault = def, flaggedCommentary = comm, output = out, isAtmos = atmos, channelCount = ch, codec = codec), false)

    private fun text(g: Int, lang: String, label: String, key: String, mime: String, hi: Boolean = false, ext: Boolean = false, adj: Boolean = true) =
        LiveTextTrack(TrackRef(g, 0), TextTrackCandidate(TrackRef(g, 0), lang, label, flaggedHearingImpaired = hi, external = ext), false, adj,
            if (ext) SubtitleOffsetKey.addonTrack(key) else SubtitleOffsetKey.embeddedTrack(key), mime)

    fun previewTracks(): PlayerTracks = PlayerTracks(
        audio = listOf(
            audio(0, "en", "DDP 5.1 Atmos", AudioOutput.PASSTHROUGH, 6, "audio/eac3-joc", def = true, atmos = true),
            audio(1, "en", "TrueHD 7.1 Atmos", AudioOutput.DECODED, 8, "audio/true-hd", atmos = true),
            audio(2, "pl", "Polish 5.1", AudioOutput.PASSTHROUGH, 6, "audio/ac3"),
            audio(3, "en", "Director Commentary", AudioOutput.DECODED, 2, "audio/mp4a-latm", comm = true),
        ),
        text = listOf(
            text(4, "en", "English", "demo-en-srt", "application/x-subrip"),
            text(5, "en", "English SDH", "demo-en-sdh", "application/x-subrip", hi = true, ext = true),
            text(6, "pl", "Polish", "demo-pl-srt", "application/x-subrip", ext = true),
            text(7, "en", "English PGS", "demo-en-pgs", "application/pgs", adj = false),
        ),
    )

    fun details(titleId: String): TitleDetails? {
        val t = byId[titleId] ?: return null
        return TitleDetails(t, if (t.kind == TitleKind.Series) (1..SEASONS).toList() else emptyList(), progress[titleId],
            titles.filter { x -> x != t && x.genres.any { it in t.genres } }.take(8))
    }

    fun playback(titleId: String, season: Int?, episode: Int?, demoStreamUrl: String? = null): PlaybackItem? {
        val t = byId[titleId] ?: return null
        val ep = if (season != null && episode != null) episodes(titleId, season).getOrNull(episode - 1) ?: return null else null
        val durationMs = catalogRuntimeMs(t, ep)
        val p = progress[titleId]?.takeIf { it.season == season && it.episode == episode }
        val all = sources(demoStreamUrl)
        return PlaybackItem(
            t, ep, durationMs, p?.let { (durationMs * it.fraction).toLong() } ?: 0L,
            sources = all, audioTracks = audioTracks(all.first()), subtitleTracks = subtitleTracks,
            skipSegments = listOf(introSegment), videoId = if (ep != null) "${t.id}:${ep.season}:${ep.number}" else t.id,
            previewTracks = previewTracks(),
        )
    }

    private val topics = mapOf(
        "tide" to listOf("meridian", "lighthouse", "sable", "halcyon"), "sea" to listOf("meridian", "tidewake", "lighthouse", "sable"),
        "space" to listOf("paper", "lullaby", "halcyon", "hollow"), "night" to listOf("lantern", "kestrel", "ghosts", "ashfall"),
        "desert" to listOf("hollow", "copper", "choir"), "forest" to listOf("orchard", "marrow", "thornfield"),
        "road" to listOf("engine", "kestrel", "ghosts"),
    )

    fun trending(): SearchResults {
        val top = ids("hollow", "meridian", "static", "winters")
        return SearchResults("", top, titles.filter { it !in top }.take(12))
    }

    fun search(query: String): SearchResults {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return trending()
        val hits = LinkedHashSet<Title>()
        titles.filterTo(hits) { t -> t.name.lowercase().split(Regex("\\s+")).any { it.startsWith(q) } }
        titles.filterTo(hits) { q in it.name.lowercase() }
        topics.filterKeys { it.startsWith(q) }.values.forEach { list -> list.forEach { hits += byId.getValue(it) } }
        titles.filterTo(hits) { t -> t.genres.any { it.lowercase().startsWith(q) } }
        val rest = titles.filter { t -> t !in hits && hits.any { h -> h.genres.any { it in t.genres } } }
        val ordered = hits.toList()
        return SearchResults(query, ordered.take(4), (ordered.drop(4) + rest).take(12))
    }
}
