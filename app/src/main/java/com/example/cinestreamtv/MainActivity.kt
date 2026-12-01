@file:OptIn(
    androidx.media3.common.util.UnstableApi::class,
    androidx.compose.ui.ExperimentalComposeUiApi::class
)

package com.example.cinestreamtv

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.util.Base64
import android.util.LruCache
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.Toast
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.key.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.zIndex
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.PlayerView
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import kotlin.math.abs
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // YouTube's inline video surface needs the Activity window to be hardware accelerated.
        window.setFlags(
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
        )
        setContent { CinestreamApp() }
    }
}

// ======================= Data Models =======================

@Immutable
data class Title(
    val id: Int,
    val type: String,
    val name: String,
    val overview: String,
    val year: String,
    val rating: Double,
    val poster: String?,
    val backdrop: String?,
    val progress: Float = 0f,
    val savedPosMs: Long = 0L,
    val imdbId: String? = null
) {
    val key: String get() = "$type-$id"

    fun toJson(): JSONObject {
        val o = JSONObject()
        o.put("id", id)
        o.put("type", type)
        o.put("name", name)
        o.put("overview", overview)
        o.put("year", year)
        o.put("rating", rating)
        o.put("poster", poster ?: "")
        o.put("backdrop", backdrop ?: "")
        o.put("progress", progress.toDouble())
        o.put("savedPosMs", savedPosMs)
        o.put("imdbId", imdbId ?: "")
        return o
    }

    companion object {
        fun from(o: JSONObject): Title = Title(
            o.getInt("id"),
            o.getString("type"),
            o.getString("name"),
            o.optString("overview", ""),
            o.optString("year", ""),
            o.optDouble("rating", 0.0),
            o.optString("poster", "").ifEmpty { null },
            o.optString("backdrop", "").ifEmpty { null },
            o.optDouble("progress", 0.0).toFloat(),
            o.optLong("savedPosMs", 0L),
            o.optString("imdbId", "").ifEmpty { null }
        )
    }
}

@Immutable
class RowData(val title: String, val list: List<Title>)

data class SeasonInfo(val number: Int, val name: String, val count: Int)

data class Episode(
    val number: Int,
    val name: String,
    val overview: String,
    val still: String?,
    val runtime: Int,
    val air: String
)

class TitleExtra(
    val runtime: String,
    val genres: String,
    val seasons: List<SeasonInfo>,
    val releaseDate: String,
    val director: String,
    val cast: String,
    val voteCount: Int,
    val logoPath: String?,
    val imdbId: String?
)

enum class Tab(val label: String) {
    Home("Home"), Movies("Movies"), TVShows("TV Shows"), Search("Search"), Library("Watchlist"), Settings("Settings")
}

class Sizes(val posterH: Dp = 250.dp, val posterW: Dp = 170.dp, val cwH: Dp = 185.dp, val cwW: Dp = 328.dp)
val DefaultSizes = Sizes()

// ======================= Storage Engine =======================

class Store(ctx: Context) {
    private val p = ctx.getSharedPreferences("cinestream_v4", Context.MODE_PRIVATE)

    fun get(k: String): String = p.getString(k, "") ?: ""
    fun put(k: String, v: String) {
        p.edit().putString(k, v).apply()
    }

    private fun readList(k: String): List<Title> {
        val raw = get(k).ifEmpty { "[]" }
        val arr = try { JSONArray(raw) } catch (e: Exception) { JSONArray() }
        val out = ArrayList<Title>()
        for (i in 0 until arr.length()) {
            try { out.add(Title.from(arr.getJSONObject(i))) } catch (e: Exception) { }
        }
        return out
    }

    private fun writeList(k: String, l: List<Title>) {
        val arr = JSONArray()
        l.forEach { arr.put(it.toJson()) }
        put(k, arr.toString())
    }

    fun recent(): List<Title> = readList("recent")
    fun saved(): List<Title> = readList("saved")

    fun removeFromRecent(t: Title): List<Title> {
        val l = recent().filter { it.key != t.key }
        writeList("recent", l)
        return l
    }

    fun updateProgress(t: Title, currentPosMs: Long, totalDurationMs: Long): List<Title> {
        if (totalDurationMs <= 0L) return recent()
        val pct = (currentPosMs.toFloat() / totalDurationMs.toFloat()).coerceIn(0.01f, 0.98f)
        val updated = t.copy(progress = pct, savedPosMs = currentPosMs)
        val l = (listOf(updated) + recent().filter { it.key != t.key }).take(15)
        writeList("recent", l)
        return l
    }

    fun toggleSaved(t: Title): List<Title> {
        val cur = saved()
        val l = if (cur.any { it.key == t.key }) cur.filter { it.key != t.key } else listOf(t) + cur
        writeList("saved", l)
        return l
    }
}

// ======================= Debrid Stream Resolver (Comet & Torrentio) =======================

object DebridStreamResolver {
    private val COMET_INSTANCES = listOf(
        "https://comet.elfhosted.com",
        "https://cometfortheweebs.midnightignite.me"
    )
    private const val TORRENTIO_BASE = "https://torrentio.strem.fun"

    suspend fun resolveStreams(
        title: Title,
        extra: TitleExtra?,
        season: Int = 1,
        episode: Int = 1,
        torboxKey: String
    ): List<String> = withContext(Dispatchers.IO) {
        if (torboxKey.isBlank()) return@withContext emptyList()

        val targetImdbId = extra?.imdbId ?: title.imdbId
        val stId = if (!targetImdbId.isNullOrEmpty()) {
            if (title.type == "tv") "$targetImdbId:$season:$episode" else targetImdbId
        } else {
            if (title.type == "tv") "tmdb:${title.id}:$season:$episode" else "tmdb:${title.id}"
        }

        val configJson = JSONObject().apply {
            put("debridService", "torbox")
            put("debridApiKey", torboxKey.trim())
            put("debridStreamProxyPassword", "")
        }
        val encodedConfig = Base64.encodeToString(
            configJson.toString().toByteArray(StandardCharsets.UTF_8),
            Base64.URL_SAFE or Base64.NO_WRAP
        )

        val discoveredUrls = mutableListOf<String>()

        val cometDeferred = COMET_INSTANCES.map { instance ->
            async {
                val url = "$instance/$encodedConfig/stream/${title.type}/$stId.json"
                fetchStreamsFromUrl(url)
            }
        }
        cometDeferred.awaitAll().flatten().forEach { if (it !in discoveredUrls) discoveredUrls.add(it) }

        if (discoveredUrls.isNotEmpty()) return@withContext discoveredUrls

        val torrentioConfig = "torbox=${torboxKey.trim()}"
        val torrentioUrl = "$TORRENTIO_BASE/$torrentioConfig/stream/${title.type}/$stId.json"
        val torrentioStreams = fetchStreamsFromUrl(torrentioUrl)
        torrentioStreams.forEach { if (it !in discoveredUrls) discoveredUrls.add(it) }

        discoveredUrls
    }

    private fun fetchStreamsFromUrl(requestUrl: String): List<String> {
        val list = mutableListOf<String>()
        try {
            val url = URL(requestUrl)
            val conn = url.openConnection() as HttpURLConnection
            conn.requestMethod = "GET"
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64)")
            conn.connectTimeout = 6000
            conn.readTimeout = 6000

            if (conn.responseCode == 200) {
                val text = conn.inputStream.bufferedReader().use { it.readText() }
                val json = JSONObject(text)
                val streams = json.optJSONArray("streams")
                if (streams != null) {
                    for (i in 0 until streams.length()) {
                        val streamObj = streams.optJSONObject(i) ?: continue
                        val directUrl = streamObj.optString("url", "")
                        if (directUrl.isNotEmpty() && (directUrl.startsWith("http://") || directUrl.startsWith("https://"))) {
                            list.add(directUrl)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            // Fetch error
        }
        return list
    }
}

// ======================= TMDB Engine & Trailer Resolution =======================

object Tmdb {
    private const val BASE = "https://api.themoviedb.org/3"

    private class RowDef(val title: String, val path: String, val type: String?)

    private fun JSONObject.str(k: String): String? =
        if (isNull(k)) null else optString(k).ifEmpty { null }

    private fun get(path: String, key: String, params: String = ""): JSONObject? {
        return try {
            val bearer = key.startsWith("eyJ")
            val sb = StringBuilder(BASE).append(path).append("?language=en-US")
            if (params.isNotEmpty()) sb.append("&").append(params)
            if (!bearer) sb.append("&api_key=").append(key)
            val c = URL(sb.toString()).openConnection() as HttpURLConnection
            c.connectTimeout = 8000
            c.readTimeout = 8000
            c.setRequestProperty("accept", "application/json")
            if (bearer) c.setRequestProperty("Authorization", "Bearer $key")
            if (c.responseCode != 200) {
                null
            } else {
                val text = c.inputStream.bufferedReader().use { it.readText() }
                JSONObject(text)
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun parse(arr: JSONArray?, defType: String?): List<Title> {
        if (arr == null) return emptyList()
        val out = ArrayList<Title>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val type = o.str("media_type") ?: defType ?: "movie"
            if (type != "movie" && type != "tv") continue
            val name = o.str("title") ?: o.str("name") ?: continue
            val poster = o.str("poster_path")
            val backdrop = o.str("backdrop_path")
            if (poster == null) continue
            val date = o.str("release_date") ?: o.str("first_air_date") ?: ""
            out.add(
                Title(
                    o.optInt("id"),
                    type,
                    name,
                    o.str("overview") ?: "",
                    date.take(4),
                    o.optDouble("vote_average", 0.0),
                    poster,
                    backdrop
                )
            )
        }
        return out.distinctBy { it.key }
    }

    private suspend fun list(path: String, key: String, defType: String?): List<Title> =
        withContext(Dispatchers.IO) {
            parse(get(path, key)?.optJSONArray("results"), defType)
        }

    suspend fun loadRows(key: String): List<RowData> = coroutineScope {
        val defs = listOf(
            RowDef("Trending This Week", "/trending/all/week", null),
            RowDef("Action & Adventure", "/discover/movie", "movie"),
            RowDef("Popular TV Shows", "/tv/popular", "tv"),
            RowDef("Sci-Fi & Fantasy", "/discover/movie", "movie"),
            RowDef("Critically Acclaimed", "/movie/top_rated", "movie"),
            RowDef("Animation Hits", "/discover/movie", "movie"),
            RowDef("Binge-Worthy Series", "/tv/top_rated", "tv"),
            RowDef("Comedy Movies", "/discover/movie", "movie")
        )
        
        val params = mapOf(
            "Action & Adventure" to "with_genres=28",
            "Sci-Fi & Fantasy" to "with_genres=878",
            "Animation Hits" to "with_genres=16",
            "Comedy Movies" to "with_genres=35"
        )

        defs.map { d ->
            async {
                val queryParams = params[d.title] ?: ""
                RowData(d.title, list(if (queryParams.isNotEmpty()) "${d.path}?$queryParams" else d.path, key, d.type))
            }
        }.awaitAll().filter { it.list.isNotEmpty() }
    }

    suspend fun loadMovieRows(key: String): List<RowData> = coroutineScope {
        val defs = listOf(
            RowDef("Trending Movies", "/trending/movie/week", "movie"),
            RowDef("Action Movies", "/discover/movie", "movie"),
            RowDef("Top Rated Movies", "/movie/top_rated", "movie"),
            RowDef("Comedy Movies", "/discover/movie", "movie"),
            RowDef("Sci-Fi Movies", "/discover/movie", "movie")
        )
        val params = mapOf(
            "Action Movies" to "with_genres=28",
            "Comedy Movies" to "with_genres=35",
            "Sci-Fi Movies" to "with_genres=878"
        )
        defs.map { d ->
            async {
                val qp = params[d.title] ?: ""
                RowData(d.title, list(if (qp.isNotEmpty()) "${d.path}?$qp" else d.path, key, d.type))
            }
        }.awaitAll().filter { it.list.isNotEmpty() }
    }

    suspend fun loadTvRows(key: String): List<RowData> = coroutineScope {
        val defs = listOf(
            RowDef("Trending TV Shows", "/trending/tv/week", "tv"),
            RowDef("Popular TV Shows", "/tv/popular", "tv"),
            RowDef("Top Rated Shows", "/tv/top_rated", "tv"),
            RowDef("Sci-Fi & Fantasy TV", "/discover/tv", "tv"),
            RowDef("Animation Series", "/discover/tv", "tv")
        )
        val params = mapOf(
            "Sci-Fi & Fantasy TV" to "with_genres=10765",
            "Animation Series" to "with_genres=16"
        )
        defs.map { d ->
            async {
                val qp = params[d.title] ?: ""
                RowData(d.title, list(if (qp.isNotEmpty()) "${d.path}?$qp" else d.path, key, d.type))
            }
        }.awaitAll().filter { it.list.isNotEmpty() }
    }

    suspend fun search(q: String, key: String): List<Title> = withContext(Dispatchers.IO) {
        val enc = URLEncoder.encode(q, "UTF-8")
        parse(get("/search/multi", key, "query=$enc&include_adult=false")?.optJSONArray("results"), null)
            .filter { it.poster != null }
    }

    suspend fun details(t: Title, key: String): TitleExtra = withContext(Dispatchers.IO) {
        val o = get("/${t.type}/${t.id}", key, params = "append_to_response=credits,images,external_ids") ?: return@withContext TitleExtra("", "", emptyList(), "", "", "", 0, null, null)
        
        val runtime = if (t.type == "tv") {
            val m = o.optJSONArray("episode_run_time")?.optInt(0, 0) ?: 0
            if (m > 0) "${m}m" else ""
        } else {
            val m = o.optInt("runtime", 0)
            if (m > 0) "${m / 60}h ${m % 60}m" else ""
        }

        val genres = o.optJSONArray("genres")?.let { g ->
            (0 until g.length()).joinToString(" ÃÂÃÂÃÂÃÂ· ") { g.getJSONObject(it).optString("name") }
        } ?: ""

        val seasons = o.optJSONArray("seasons")?.let { s ->
            (0 until s.length()).map { i ->
                val so = s.getJSONObject(i)
                SeasonInfo(so.optInt("season_number"), so.optString("name"), so.optInt("episode_count"))
            }
        }?.filter { it.number > 0 } ?: emptyList()

        val releaseDate = o.optString("release_date").ifEmpty { o.optString("first_air_date", "") }
        val voteCount = o.optInt("vote_count", 0)

        val credits = o.optJSONObject("credits")
        val director = if (t.type == "movie") {
            val crew = credits?.optJSONArray("crew")
            var dir = ""
            if (crew != null) {
                for (i in 0 until crew.length()) {
                    val c = crew.getJSONObject(i)
                    if (c.optString("job") == "Director") {
                        dir = c.optString("name")
                        break
                    }
                }
            }
            dir
        } else {
            val creators = o.optJSONArray("created_by")
            if (creators != null && creators.length() > 0) {
                creators.getJSONObject(0).optString("name")
            } else ""
        }

        val castArr = credits?.optJSONArray("cast")
        val cast = if (castArr != null) {
            (0 until minOf(5, castArr.length())).joinToString(", ") { castArr.getJSONObject(it).optString("name") }
        } else ""

        val images = o.optJSONObject("images")
        val logos = images?.optJSONArray("logos")
        var logoPath: String? = null
        if (logos != null) {
            for (i in 0 until logos.length()) {
                val l = logos.getJSONObject(i)
                if (l.optString("iso_639_1") == "en" || l.optString("iso_639_1").isEmpty()) {
                    logoPath = l.optString("file_path")
                    break
                }
            }
            if (logoPath == null && logos.length() > 0) {
                logoPath = logos.getJSONObject(0).optString("file_path")
            }
        }

        val extIds = o.optJSONObject("external_ids")
        val imdbId = extIds?.optString("imdb_id")?.ifEmpty { null }

        TitleExtra(runtime, genres, seasons, releaseDate, director, cast, voteCount, logoPath, imdbId)
    }

    suspend fun season(id: Int, n: Int, key: String): List<Episode> = withContext(Dispatchers.IO) {
        val arr = get("/tv/$id/season/$n", key)?.optJSONArray("episodes")
            ?: return@withContext emptyList<Episode>()
        (0 until arr.length()).map { i ->
            val e = arr.getJSONObject(i)
            Episode(
                e.optInt("episode_number"),
                e.optString("name"),
                e.optString("overview"),
                e.str("still_path"),
                e.optInt("runtime", 0),
                e.optString("air_date")
            )
        }
    }

    private val trailerKeyCache = java.util.concurrent.ConcurrentHashMap<String, String>()

    suspend fun fetchTrailerKey(t: Title, key: String): String? = withContext(Dispatchers.IO) {
        val cacheId = "${t.type}:${t.id}"
        trailerKeyCache[cacheId]?.let { return@withContext it.ifEmpty { null } }

        val o = get("/${t.type}/${t.id}/videos", key)
            ?: return@withContext null
        val results = o.optJSONArray("results") ?: return@withContext null

        var selectedKey: String? = null
        // Prefer an official YouTube trailer; fall back to another YouTube trailer/teaser.
        for (i in 0 until results.length()) {
            val v = results.optJSONObject(i) ?: continue
            if (v.optString("site") == "YouTube" &&
                v.optString("type") == "Trailer" &&
                v.optString("key").isNotBlank()) {
                selectedKey = v.optString("key")
                if (v.optString("official").equals("true", ignoreCase = true)) break
            }
        }
        if (selectedKey.isNullOrBlank()) {
            for (i in 0 until results.length()) {
                val v = results.optJSONObject(i) ?: continue
                if (v.optString("site") == "YouTube" &&
                    (v.optString("type") == "Teaser" || v.optString("type") == "Clip") &&
                    v.optString("key").isNotBlank()) {
                    selectedKey = v.optString("key")
                    break
                }
            }
        }
        trailerKeyCache[cacheId] = selectedKey ?: ""
        selectedKey
    }

}

// ======================= Image Engine =======================

fun img(path: String?, size: String): String? =
    if (path.isNullOrEmpty()) null else "https://image.tmdb.org/t/p/$size$path"

fun vivid(argb: Int): Color {
    val hsv = FloatArray(3)
    android.graphics.Color.colorToHSV(argb, hsv)
    hsv[1] = (hsv[1] * 1.2f).coerceIn(0.25f, 0.85f)
    hsv[2] = hsv[2].coerceIn(0.7f, 1f)
    return Color(android.graphics.Color.HSVToColor(hsv))
}

fun averageColor(b: Bitmap): Color {
    val s = Bitmap.createScaledBitmap(b, 8, 8, true)
    var r = 0L; var g = 0L; var bl = 0L
    for (x in 0 until 8) {
        for (y in 0 until 8) {
            val p = s.getPixel(x, y)
            r += (p shr 16) and 0xFF
            g += (p shr 8) and 0xFF
            bl += p and 0xFF
        }
    }
    val n = 64
    return vivid(android.graphics.Color.rgb((r / n).toInt(), (g / n).toInt(), (bl / n).toInt()))
}

fun placeholder(id: Int): List<Color> {
    val h = ((id * 47) % 360).toFloat()
    val a = Color(android.graphics.Color.HSVToColor(floatArrayOf(h, 0.35f, 0.65f)))
    val b = Color(android.graphics.Color.HSVToColor(floatArrayOf((h + 40f) % 360f, 0.45f, 0.4f)))
    return listOf(a, b)
}

class Loaded(val bitmap: Bitmap, val color: Color)

object Img {
    private val cache = object : LruCache<String, Loaded>(48 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Loaded): Int = value.bitmap.byteCount
    }

    suspend fun load(url: String): Loaded? {
        val hit = cache.get(url)
        if (hit != null) return hit
        return withContext(Dispatchers.IO) {
            try {
                val c = URL(url).openConnection() as HttpURLConnection
                c.connectTimeout = 6000
                c.readTimeout = 6000
                val bmp = c.inputStream.use { BitmapFactory.decodeStream(it) }
                if (bmp == null) {
                    null
                } else {
                    val loaded = Loaded(bmp, averageColor(bmp))
                    cache.put(url, loaded)
                    loaded
                }
            } catch (e: Exception) {
                null
            }
        }
    }
}

@Composable
fun RemoteImage(url: String?, modifier: Modifier = Modifier, contentScale: ContentScale = ContentScale.Crop) {
    var loaded by remember(url) { mutableStateOf<Loaded?>(null) }
    LaunchedEffect(url) {
        if (url != null) loaded = Img.load(url)
    }
    val bmp = remember(loaded) { loaded?.bitmap?.asImageBitmap() }
    val fade by animateFloatAsState(if (bmp != null) 1f else 0f, tween(150), label = "imgFade")
    if (bmp != null) {
        Image(bitmap = bmp, contentDescription = null, contentScale = contentScale, modifier = modifier.graphicsLayer { alpha = fade })
    }
}

// ======================= Smooth Horizontal & Vertical Scrolling =======================

suspend fun LazyListState.centerItem(index: Int, durationMs: Int = 140) {
    val item = layoutInfo.visibleItemsInfo.firstOrNull { it.index == index }
    if (item == null) {
        animateScrollToItem(index)
    } else {
        val viewportCenter = (layoutInfo.viewportStartOffset + layoutInfo.viewportEndOffset) / 2f
        val itemCenter = item.offset + item.size / 2f
        val delta = itemCenter - viewportCenter
        if (abs(delta) > 1f) {
            animateScrollBy(delta, tween(durationMs, easing = FastOutSlowInEasing))
        }
    }
}

// ======================= Apple Liquid Glass Styling =======================

fun Modifier.appleGlass(shape: Shape, focused: Boolean): Modifier = this
    .clip(shape)
    .background(Color.White.copy(alpha = if (focused) 0.18f else 0.05f))
    .border(
        width = if (focused) 2.dp else 1.dp,
        brush = Brush.verticalGradient(
            listOf(
                Color.White.copy(alpha = if (focused) 0.8f else 0.15f),
                Color.White.copy(alpha = if (focused) 0.2f else 0.03f)
            )
        ),
        shape = shape
    )

@Composable
fun GlassButton(
    text: String,
    primary: Boolean = false,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(8.dp)

    val background = when {
        focused -> Color.White
        primary -> Color.White.copy(alpha = 0.9f)
        else -> Color(0xFF262626).copy(alpha = 0.7f)
    }

    val contentColor = if (focused || primary) Color(0xFF141414) else Color.White

    Box(
        modifier = modifier
            .focusable()
            .onFocusChanged { focused = it.isFocused }
            .clip(shape)
            .background(background)
            .border(1.dp, Color.White.copy(alpha = if (focused) 1f else 0.2f), shape)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick
            )
            .padding(horizontal = 28.dp, vertical = 12.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text,
            color = contentColor,
            fontSize = 16.sp,
            fontWeight = FontWeight.Bold
        )
    }
}

// ======================= Universal Player with Automatic Debrid Resolution =======================

@Composable
fun CinematicPlayerScreen(
    title: String,
    titleObj: Title,
    titleExtra: TitleExtra?,
    season: Int,
    episode: Int,
    torboxKey: String,
    store: Store,
    onProgressUpdate: (List<Title>) -> Unit,
    onBack: () -> Unit
) {
    val ctx = LocalContext.current
    var isPlaying by remember { mutableStateOf(false) }
    var duration by remember { mutableStateOf(0L) }
    var currentPos by remember { mutableStateOf(0L) }
    var activeWatchedMs by remember { mutableStateOf(0L) }
    var hasQualifiedForRecent by remember { mutableStateOf(false) }

    var showControls by remember { mutableStateOf(true) }
    var resolutionState by remember { mutableStateOf("searching") }
    var activeStreamUrl by remember { mutableStateOf<String?>(null) }
    var streamCandidateIndex by remember { mutableStateOf(0) }
    var discoveredStreams by remember { mutableStateOf<List<String>>(emptyList()) }
    var lastBackPress by remember { mutableStateOf(0L) }

    val playPauseFocus = remember { FocusRequester() }
    val rewindFocus = remember { FocusRequester() }
    val forwardFocus = remember { FocusRequester() }

    // Automatic background debrid stream resolution
    LaunchedEffect(titleObj.key, season, episode) {
        resolutionState = "searching"
        val streams = DebridStreamResolver.resolveStreams(titleObj, titleExtra, season, episode, torboxKey)
        discoveredStreams = streams
        if (streams.isNotEmpty()) {
            activeStreamUrl = streams[0]
            streamCandidateIndex = 0
            resolutionState = "ready"
        } else {
            resolutionState = "failed"
        }
    }

    val exoPlayer = remember { ExoPlayer.Builder(ctx).build() }

    LaunchedEffect(activeStreamUrl) {
        val url = activeStreamUrl
        if (!url.isNullOrEmpty()) {
            exoPlayer.stop()
            val dataSourceFactory = DefaultHttpDataSource.Factory()
                .setUserAgent("CinestreamTV/4.0 (Linux; Android)")
                .setAllowCrossProtocolRedirects(true)

            val uri = Uri.parse(url)
            val mediaSource = if (url.contains(".m3u8")) {
                HlsMediaSource.Factory(dataSourceFactory).createMediaSource(MediaItem.fromUri(uri))
            } else {
                ProgressiveMediaSource.Factory(dataSourceFactory).createMediaSource(MediaItem.fromUri(uri))
            }

            exoPlayer.setMediaSource(mediaSource)
            exoPlayer.prepare()
            if (titleObj.savedPosMs > 0L) {
                exoPlayer.seekTo(titleObj.savedPosMs)
            }
            exoPlayer.playWhenReady = true
        }
    }

    DisposableEffect(exoPlayer) {
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
            }
            override fun onPlayerError(error: PlaybackException) {
                val nextIdx = streamCandidateIndex + 1
                if (nextIdx < discoveredStreams.size) {
                    streamCandidateIndex = nextIdx
                    activeStreamUrl = discoveredStreams[nextIdx]
                } else {
                    resolutionState = "failed"
                }
            }
        }
        exoPlayer.addListener(listener)
        onDispose {
            val pos = exoPlayer.currentPosition
            val dur = exoPlayer.duration
            if (hasQualifiedForRecent) {
                val updated = store.updateProgress(titleObj, pos, dur)
                onProgressUpdate(updated)
            }
            exoPlayer.removeListener(listener)
            exoPlayer.release()
        }
    }

    // 2-Minute Continue Watching Qualification Timer
    LaunchedEffect(exoPlayer, isPlaying) {
        while (true) {
            delay(1000)
            if (exoPlayer.isPlaying && exoPlayer.playbackState == Player.STATE_READY) {
                activeWatchedMs += 1000L
                currentPos = exoPlayer.currentPosition.coerceAtLeast(0L)
                duration = exoPlayer.duration.coerceAtLeast(0L)

                if (!hasQualifiedForRecent && activeWatchedMs >= 120_000L) {
                    hasQualifiedForRecent = true
                    val updated = store.updateProgress(titleObj, currentPos, duration)
                    onProgressUpdate(updated)
                } else if (hasQualifiedForRecent) {
                    val updated = store.updateProgress(titleObj, currentPos, duration)
                    onProgressUpdate(updated)
                }
            }
        }
    }

    LaunchedEffect(showControls) {
        if (showControls) {
            runCatching { playPauseFocus.requestFocus() }
        }
    }

    BackHandler {
        val now = System.currentTimeMillis()
        if (now - lastBackPress < 2000L) {
            onBack()
        } else {
            lastBackPress = now
            Toast.makeText(ctx, "Press Back again to exit player", Toast.LENGTH_SHORT).show()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .onKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown && event.nativeKeyEvent.keyCode == KeyEvent.KEYCODE_DPAD_CENTER) {
                    if (!showControls) {
                        showControls = true
                        true
                    } else false
                } else false
            }
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null
            ) { showControls = !showControls }
    ) {
        AndroidView(
            factory = { context ->
                PlayerView(context).apply {
                    player = exoPlayer
                    useController = false
                    focusable = android.view.View.NOT_FOCUSABLE
                    layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                }
            },
            modifier = Modifier.fillMaxSize()
        )

        if (resolutionState == "searching" || resolutionState == "failed") {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.9f)),
                contentAlignment = Alignment.Center
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    if (resolutionState == "searching") {
                        Text("Resolving cached debrid stream...", color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                        Text("Checking Comet & TorBox for instant playbackÃÂÃÂ¢ÃÂÃÂÃÂÃÂ¦", color = Color.White.copy(alpha = 0.6f), fontSize = 16.sp)
                    } else {
                        Text("Playback Failed / No Cached Source", color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                        Text("Could not resolve a playable cached video stream for this title.", color = Color.White.copy(alpha = 0.6f), fontSize = 16.sp)
                        Spacer(Modifier.height(10.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                            GlassButton("Retry", primary = true, modifier = Modifier.focusRequester(playPauseFocus)) {
                                resolutionState = "searching"
                                CoroutineScope(Dispatchers.IO).launch {
                                    val streams = DebridStreamResolver.resolveStreams(titleObj, titleExtra, season, episode, torboxKey)
                                    withContext(Dispatchers.Main) {
                                        discoveredStreams = streams
                                        if (streams.isNotEmpty()) {
                                            streamCandidateIndex = 0
                                            activeStreamUrl = streams[0]
                                            resolutionState = "ready"
                                        } else {
                                            resolutionState = "failed"
                                        }
                                    }
                                }
                            }
                            GlassButton("Back", modifier = Modifier.focusRequester(rewindFocus), onClick = onBack)
                        }
                    }
                }
            }
        }

        AnimatedVisibility(
            visible = showControls && resolutionState == "ready",
            enter = fadeIn(tween(150)),
            exit = fadeOut(tween(150))
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            listOf(Color.Black.copy(alpha = 0.7f), Color.Transparent, Color.Black.copy(alpha = 0.85f))
                        )
                    )
                    .padding(48.dp)
            ) {
                Text(
                    title,
                    color = Color.White,
                    fontSize = 22.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.align(Alignment.TopStart)
                )

                Row(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .focusProperties { exit = { FocusRequester.Default } },
                    horizontalArrangement = Arrangement.spacedBy(20.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    GlassButton("ÃÂÃÂÃÂÃÂ« 10s", modifier = Modifier.focusRequester(rewindFocus)) {
                        val pos = exoPlayer.currentPosition
                        val target = (pos - 10000L).coerceAtLeast(0L)
                        exoPlayer.seekTo(target)
                        currentPos = target
                    }

                    GlassButton(
                        if (isPlaying) "ÃÂÃÂ¢ÃÂÃÂÃÂÃÂ¸ Pause" else "ÃÂÃÂ¢ÃÂÃÂÃÂÃÂ¶ Play",
                        primary = true,
                        modifier = Modifier.focusRequester(playPauseFocus)
                    ) {
                        if (isPlaying) exoPlayer.pause() else exoPlayer.play()
                    }

                    GlassButton("10s ÃÂÃÂÃÂÃÂ»", modifier = Modifier.focusRequester(forwardFocus)) {
                        val pos = exoPlayer.currentPosition
                        val dur = exoPlayer.duration.coerceAtLeast(0L)
                        val maxDur = if (dur > 0L) dur else pos + 10000L
                        val target = (pos + 10000L).coerceAtMost(maxDur)
                        exoPlayer.seekTo(target)
                        currentPos = target
                    }
                }

                Column(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .padding(bottom = 12.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(formatTime(currentPos), color = Color.White.copy(alpha = 0.7f), fontSize = 15.sp)
                        Text(formatTime(duration), color = Color.White.copy(alpha = 0.7f), fontSize = 15.sp)
                    }
                    Spacer(Modifier.height(6.dp))
                    Slider(
                        value = if (duration > 0) currentPos.toFloat() / duration.toFloat() else 0f,
                        onValueChange = { percent ->
                            val target = (percent * duration).toLong()
                            exoPlayer.seekTo(target)
                            currentPos = target
                        },
                        colors = SliderDefaults.colors(
                            thumbColor = Color.White,
                            activeTrackColor = Color.White,
                            inactiveTrackColor = Color.White.copy(alpha = 0.25f)
                        )
                    )
                }
            }
        }
    }
}

fun formatTime(ms: Long): String {
    val totalSec = ms / 1000
    val min = totalSec / 60
    val sec = totalSec % 60
    return String.format(Locale.US, "%02d:%02d", min, sec)
}

// ======================= Root App Container =======================

@Composable
fun CinestreamApp() {
    val ctx = LocalContext.current
    val store = remember { Store(ctx) }

    var tab by remember { mutableStateOf(Tab.Home) }
    // TMDB key is injected at build time from the GitHub Actions secret.
    val tmdbKey = BuildConfig.TMDB_API_KEY.trim()
    var torboxKey by remember { mutableStateOf(store.get("torbox")) }
    var status by remember { mutableStateOf(if (tmdbKey.isBlank()) "needkey" else "loading") }
    var rows by remember { mutableStateOf<List<RowData>>(emptyList()) }
    var movieRows by remember { mutableStateOf<List<RowData>>(emptyList()) }
    var tvRows by remember { mutableStateOf<List<RowData>>(emptyList()) }
    var recent by remember { mutableStateOf(store.recent()) }
    var saved by remember { mutableStateOf(store.saved()) }
    var detail by remember { mutableStateOf<Title?>(null) }
    var activePlayback by remember { mutableStateOf<Quadruple<String, Title, TitleExtra?, Int, Int>?>(null) }
    var lastBackPress by remember { mutableStateOf(0L) }
    
    val baseBackground = Brush.verticalGradient(
        listOf(Color(0xFF141414), Color(0xFF090A0F))
    )

    BackHandler {
        when {
            activePlayback != null -> activePlayback = null
            detail != null -> detail = null
            tab != Tab.Home -> tab = Tab.Home
            else -> {
                val now = System.currentTimeMillis()
                if (now - lastBackPress < 2000L) {
                    (ctx as? Activity)?.finish()
                } else {
                    lastBackPress = now
                    Toast.makeText(ctx, "Press back again to exit", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    LaunchedEffect(tmdbKey) {
        if (tmdbKey.isBlank()) {
            status = "needkey"
        } else {
            status = "loading"
            val loaded = Tmdb.loadRows(tmdbKey)
            val loadedMovies = Tmdb.loadMovieRows(tmdbKey)
            val loadedTv = Tmdb.loadTvRows(tmdbKey)
            if (loaded.isEmpty()) {
                status = "error"
            } else {
                rows = loaded
                movieRows = loadedMovies
                tvRows = loadedTv
                status = "ok"
            }
        }
    }

    val onOpen: (Title) -> Unit = remember { { selectedTitle -> detail = selectedTitle } }

    Box(
        Modifier
            .fillMaxSize()
            .background(baseBackground)
    ) {
        val playerItem = activePlayback
        val d = detail

        if (playerItem != null) {
            CinematicPlayerScreen(
                title = playerItem.first,
                titleObj = playerItem.second,
                titleExtra = playerItem.third,
                season = playerItem.fourth,
                episode = playerItem.fifth,
                torboxKey = torboxKey,
                store = store,
                onProgressUpdate = { updatedRecent -> recent = updatedRecent },
                onBack = { activePlayback = null }
            )
        } else if (d != null) {
            DetailScreen(
                t = d,
                tmdbKey = tmdbKey,
                torboxKey = torboxKey,
                saved = saved.any { it.key == d.key },
                recentList = recent,
                onPlay = { extraObj ->
                    activePlayback = Quadruple(d.name, d, extraObj, 1, 1)
                },
                onPlayEpisode = { titleObj, extraObj, sNum, eNum ->
                    activePlayback = Quadruple("${titleObj.name} S${sNum}E${eNum}", titleObj, extraObj, sNum, eNum)
                },
                onToggleSaved = { saved = store.toggleSaved(d) },
                onRemoveRecent = { recent = store.removeFromRecent(d) }
            )
        } else {
            Column(Modifier.fillMaxSize()) {
                TopNav(current = tab) { selectedTab -> tab = selectedTab }
                Box(Modifier.weight(1f)) {
                    when (tab) {
                        Tab.Home -> HomeScreen(recentList = recent, rows = rows, tvRows = tvRows, status = status, tmdbKey = tmdbKey, onOpen = onOpen)
                        Tab.Movies -> MoviesScreen(rows = movieRows, status = status, tmdbKey = tmdbKey, onOpen = onOpen)
                        Tab.TVShows -> TvShowsScreen(rows = tvRows, status = status, tmdbKey = tmdbKey, onOpen = onOpen)
                        Tab.Search -> SearchScreen(tmdbKey, rows.firstOrNull()?.list ?: emptyList(), onOpen)
                        Tab.Library -> LibraryScreen(saved, onOpen)
                        Tab.Settings -> SettingsScreen(store) {
                            torboxKey = store.get("torbox")
                        }
                    }
                }
            }
        }
    }
}

data class Quadruple<A, B, C, D, E>(val first: A, val second: B, val third: C, val fourth: D, val fifth: E)

// ======================= Frame TV Brand Mark =======================

@Composable
fun FrameLogo(modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val triangle = Path().apply {
            moveTo(w * 0.12f, h * 0.07f)
            lineTo(w * 0.91f, h * 0.50f)
            lineTo(w * 0.12f, h * 0.93f)
            close()
        }
        drawPath(triangle, Color(0xFFE50914))
        // The F is drawn inside the play triangle as part of one unified mark.
        drawRect(Color.White, androidx.compose.ui.geometry.Offset(w * 0.31f, h * 0.29f), androidx.compose.ui.geometry.Size(w * 0.10f, h * 0.43f))
        drawRect(Color.White, androidx.compose.ui.geometry.Offset(w * 0.31f, h * 0.29f), androidx.compose.ui.geometry.Size(w * 0.34f, h * 0.095f))
        drawRect(Color.White, androidx.compose.ui.geometry.Offset(w * 0.31f, h * 0.47f), androidx.compose.ui.geometry.Size(w * 0.27f, h * 0.085f))
    }
}

// ======================= Netflix Navigation Bar =======================

@Composable
fun TopNav(current: Tab, onSelect: (Tab) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = 64.dp, end = 64.dp, top = 24.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            FrameLogo(Modifier.size(34.dp))
        }
        Spacer(Modifier.weight(1f))
        Row(
            Modifier
                .appleGlass(RoundedCornerShape(50), false)
                .padding(4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            NavUtility("search", current == Tab.Search) { onSelect(Tab.Search) }
            NavTab("Home", current == Tab.Home) { onSelect(Tab.Home) }
            NavTab("Movies", current == Tab.Movies) { onSelect(Tab.Movies) }
            NavTab("TV Shows", current == Tab.TVShows) { onSelect(Tab.TVShows) }
            NavTab("Watchlist", current == Tab.Library) { onSelect(Tab.Library) }
        }
        Spacer(Modifier.width(18.dp))
        Row(
            Modifier
                .appleGlass(RoundedCornerShape(50), false)
                .padding(4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            NavUtility("cloud", false) { onSelect(Tab.Settings) }
            SettingsNavButton(current == Tab.Settings) { onSelect(Tab.Settings) }
        }
    }
}

@Composable
fun SettingsNavButton(selected: Boolean, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val active = focused || selected
    Box(
        Modifier
            .size(42.dp)
            .onFocusChanged { focused = it.isFocused }
            .clip(RoundedCornerShape(50))
            .background(if (active) Color.White.copy(alpha = 0.92f) else Color.White.copy(alpha = 0.08f))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick
            ),
        contentAlignment = Alignment.Center
    ) {
        Canvas(Modifier.size(22.dp)) {
            val c = if (active) Color(0xFF17171B) else Color.White
            val center = androidx.compose.ui.geometry.Offset(size.width / 2f, size.height / 2f)
            // Crisp eight-tooth gear mark, drawn locally to avoid an extra icon dependency.
            for (i in 0 until 8) {
                val angle = Math.toRadians(i * 45.0)
                val inner = 8f
                val outer = 10.5f
                drawLine(
                    color = c,
                    start = androidx.compose.ui.geometry.Offset(
                        center.x + kotlin.math.cos(angle).toFloat() * inner,
                        center.y + kotlin.math.sin(angle).toFloat() * inner
                    ),
                    end = androidx.compose.ui.geometry.Offset(
                        center.x + kotlin.math.cos(angle).toFloat() * outer,
                        center.y + kotlin.math.sin(angle).toFloat() * outer
                    ),
                    strokeWidth = 2.8f,
                    cap = androidx.compose.ui.graphics.StrokeCap.Round
                )
            }
            drawCircle(c, radius = 6.8f, center = center, style = androidx.compose.ui.graphics.drawscope.Stroke(width = 2.5f))
            drawCircle(c, radius = 2.1f, center = center)
        }
    }
}

@Composable
fun NavUtility(symbol: String, selected: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(50)
    var focused by remember { mutableStateOf(false) }
    val active = focused || selected
    Box(
        Modifier
            .size(38.dp)
            .onFocusChanged { focused = it.isFocused }
            .clip(shape)
            .background(if (active) Color.White.copy(alpha = 0.88f) else Color.White.copy(alpha = 0.08f))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick
            ),
        contentAlignment = Alignment.Center
    ) {
        Canvas(Modifier.size(20.dp)) {
            val c = if (active) Color(0xFF17171B) else Color.White
            val stroke = 2.0f
            when (symbol) {
                "search" -> {
                    val center = androidx.compose.ui.geometry.Offset(size.width * 0.42f, size.height * 0.42f)
                    drawCircle(c, radius = size.minDimension * 0.27f, center = center, style = androidx.compose.ui.graphics.drawscope.Stroke(width = stroke))
                    drawLine(c, androidx.compose.ui.geometry.Offset(size.width * 0.62f, size.height * 0.62f), androidx.compose.ui.geometry.Offset(size.width * 0.91f, size.height * 0.91f), strokeWidth = stroke, cap = androidx.compose.ui.graphics.StrokeCap.Round)
                }
                "cloud" -> {
                    val cloud = Path().apply {
                        moveTo(size.width * 0.22f, size.height * 0.72f)
                        cubicTo(size.width * 0.05f, size.height * 0.72f, size.width * 0.07f, size.height * 0.43f, size.width * 0.28f, size.height * 0.42f)
                        cubicTo(size.width * 0.32f, size.height * 0.13f, size.width * 0.72f, size.height * 0.13f, size.width * 0.77f, size.height * 0.43f)
                        cubicTo(size.width * 1.02f, size.height * 0.43f, size.width * 1.00f, size.height * 0.75f, size.width * 0.78f, size.height * 0.75f)
                        lineTo(size.width * 0.22f, size.height * 0.75f)
                    }
                    drawPath(cloud, c, style = androidx.compose.ui.graphics.drawscope.Stroke(width = stroke, cap = androidx.compose.ui.graphics.StrokeCap.Round, join = androidx.compose.ui.graphics.StrokeJoin.Round))
                }
                else -> drawCircle(c, radius = size.minDimension * 0.3f)
            }
        }
    }
}

@Composable
fun NavTab(label: String, selected: Boolean, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(50)
    val bg = when {
        focused -> Color.White.copy(alpha = 0.95f)
        selected -> Color.White.copy(alpha = 0.22f)
        else -> Color.Transparent
    }
    Box(
        Modifier
            .onFocusChanged { focusState -> focused = focusState.isFocused }
            .clip(shape)
            .background(bg)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick
            )
    ) {
        Text(
            label,
            color = if (focused) Color(0xFF0F111A) else Color.White.copy(alpha = if (selected) 1f else 0.7f),
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 7.dp)
        )
    }
}

// ======================= Home Screen =======================

@Composable
fun StatusMessage(status: String) {
    val msg = when (status) {
        "needkey" -> Pair("TMDB isn't configured", "This build has no TMDB key. Check the TMDB_API_KEY GitHub secret and rebuild.")
        "loading" -> Pair("Loading Frame TV Catalogs", "Fetching recommendationsâ¦")
        else -> Pair("Couldn't load titles", "Check the TMDB_API_KEY GitHub secret and your internet connection, then rebuild.")
    }
    Column(
        Modifier
            .fillMaxSize()
            .padding(start = 64.dp, end = 64.dp, top = 40.dp),
        verticalArrangement = Arrangement.Center
    ) {
        Text(msg.first, color = Color.White, fontSize = 40.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(10.dp))
        Text(msg.second, color = Color.White.copy(alpha = 0.65f), fontSize = 17.sp)
    }
}

@Composable
fun HomeScreen(
    recentList: List<Title>,
    rows: List<RowData>,
    tvRows: List<RowData>,
    status: String,
    tmdbKey: String,
    onOpen: (Title) -> Unit
) {
    val listState = rememberLazyListState()
    val sz = remember { DefaultSizes }

    if (status != "ok") {
        StatusMessage(status)
    } else {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(top = 12.dp, bottom = 90.dp),
            verticalArrangement = Arrangement.spacedBy(34.dp)
        ) {
            val homeHero = rows.firstOrNull()?.list?.firstOrNull()
            if (homeHero != null) {
                item(key = "home_hero_banner") {
                    HeroBanner(homeHero, tmdbKey, onOpen)
                }
            }
            val featured = rows.firstOrNull()
            if (featured != null && featured.list.isNotEmpty()) {
                item(key = "debrid_featured_movies") {
                    DebridFeaturedRow(
                        title = featured.title.ifBlank { "Trending Movies" },
                        titles = featured.list,
                        onOpen = onOpen
                    )
                }
            }
            if (tvRows.isNotEmpty() && tvRows.first().list.isNotEmpty()) {
                item(key = "debrid_latest_tv") {
                    DebridFeaturedRow(
                        title = "Latest TV Shows",
                        titles = tvRows.first().list,
                        onOpen = onOpen
                    )
                }
            }
            if (recentList.isNotEmpty()) {
                item(key = "continue_watching_shelf") {
                    ShelfRow("Continue Watching", recentList, sz, tmdbKey, onOpen, isWide = true)
                }
            }
            items(rows.drop(1), key = { rowItem -> "row-${rowItem.title}" }) { row ->
                ShelfRow(row.title, row.list, sz, tmdbKey, onOpen, isWide = false)
            }
            items(tvRows.drop(1), key = { rowItem -> "tv-row-${rowItem.title}" }) { row ->
                ShelfRow(row.title, row.list, sz, tmdbKey, onOpen, isWide = false)
            }
        }
    }
}

@Composable
fun DebridFeaturedRow(
    title: String,
    titles: List<Title>,
    onOpen: (Title) -> Unit
) {
    var selectedKey by remember(title, titles) { mutableStateOf(titles.firstOrNull()?.key) }
    val selected = titles.firstOrNull { it.key == selectedKey } ?: titles.firstOrNull()
    val rowState = rememberLazyListState()
    val scope = rememberCoroutineScope()

    Column(Modifier.fillMaxWidth()) {
        Text(
            title,
            color = Color.White.copy(alpha = 0.96f),
            fontSize = 21.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(start = 64.dp, end = 64.dp, bottom = 12.dp)
        )
        LazyRow(
            state = rowState,
            contentPadding = PaddingValues(horizontal = 64.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.Top
        ) {
            itemsIndexed(titles, key = { _, item -> "debrid-${title}-${item.key}" }) { index, item ->
                val isSelected = item.key == selectedKey
                val cardWidth = if (isSelected) 486.dp else 176.dp
                val shape = RoundedCornerShape(7.dp)
                Box(
                    Modifier
                        .width(cardWidth)
                        .height(280.dp)
                        .zIndex(if (isSelected) 2f else 1f)
                        .onFocusChanged { state ->
                            if (state.isFocused) {
                                selectedKey = item.key
                                scope.launch {
                                    val visible = rowState.layoutInfo.visibleItemsInfo
                                    val itemInfo = visible.firstOrNull { it.index == index }
                                    val start = rowState.layoutInfo.viewportStartOffset
                                    val end = rowState.layoutInfo.viewportEndOffset
                                    if (itemInfo == null || itemInfo.offset < start || itemInfo.offset + itemInfo.size > end) {
                                        rowState.animateScrollToItem(index.coerceAtMost(titles.lastIndex))
                                    }
                                }
                            }
                        }
                        .clip(shape)
                        .background(Color(0xFF17171B))
                        .border(
                            if (isSelected) 2.dp else 1.dp,
                            if (isSelected) Color.White.copy(alpha = 0.78f) else Color.White.copy(alpha = 0.10f),
                            shape
                        )
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = { selectedKey = item.key; onOpen(item) }
                        )
                ) {
                    RemoteImage(
                        img(if (isSelected) item.backdrop ?: item.poster else item.poster ?: item.backdrop, if (isSelected) "w780" else "w500"),
                        Modifier.fillMaxSize()
                    )
                    if (isSelected) {
                        Box(
                            Modifier.fillMaxSize().background(
                                Brush.verticalGradient(
                                    0.42f to Color.Transparent,
                                    1f to Color.Black.copy(alpha = 0.48f)
                                )
                            )
                        )
                        Text(
                            item.name,
                            color = Color.White,
                            fontSize = 20.sp,
                            fontWeight = FontWeight.ExtraBold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.align(Alignment.BottomStart).padding(14.dp)
                        )
                    }
                }
            }
        }
        if (selected != null) {
            Column(
                Modifier.padding(start = 68.dp, end = 68.dp, top = 7.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (selected.rating > 0.0) {
                        Text("ð ${selected.rating.toInt()}%", color = Color(0xFF25D366), fontSize = 14.sp, fontWeight = FontWeight.Bold)
                    }
                    if (selected.year.isNotBlank()) Text(selected.year, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    Text(if (selected.type == "tv") "TV Show" else "Movie", color = Color.White.copy(alpha = 0.85f), fontSize = 14.sp)
                }
                if (selected.overview.isNotBlank()) {
                    Text(
                        selected.overview,
                        color = Color.White.copy(alpha = 0.90f),
                        fontSize = 14.sp,
                        lineHeight = 18.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

// ======================= Movies Screen =======================

@Composable
fun MoviesScreen(
    rows: List<RowData>,
    status: String,
    tmdbKey: String,
    onOpen: (Title) -> Unit
) {
    val listState = rememberLazyListState()
    val sz = remember { DefaultSizes }
    val heroTitle = rows.firstOrNull()?.list?.firstOrNull()

    if (status != "ok") {
        StatusMessage(status)
    } else {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = 100.dp),
            verticalArrangement = Arrangement.spacedBy(32.dp)
        ) {
            if (heroTitle != null) {
                item(key = "movies_hero_banner") {
                    HeroBanner(heroTitle, tmdbKey, onOpen)
                }
            }
            items(rows, key = { rowItem -> "movie-row-${rowItem.title}" }) { row ->
                ShelfRow(row.title, row.list, sz, tmdbKey, onOpen, isWide = false)
            }
        }
    }
}

// ======================= TV Shows Screen =======================

@Composable
fun TvShowsScreen(
    rows: List<RowData>,
    status: String,
    tmdbKey: String,
    onOpen: (Title) -> Unit
) {
    val listState = rememberLazyListState()
    val sz = remember { DefaultSizes }
    val heroTitle = rows.firstOrNull()?.list?.firstOrNull()

    if (status != "ok") {
        StatusMessage(status)
    } else {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = 100.dp),
            verticalArrangement = Arrangement.spacedBy(32.dp)
        ) {
            if (heroTitle != null) {
                item(key = "tv_hero_banner") {
                    HeroBanner(heroTitle, tmdbKey, onOpen)
                }
            }
            items(rows, key = { rowItem -> "tv-row-${rowItem.title}" }) { row ->
                ShelfRow(row.title, row.list, sz, tmdbKey, onOpen, isWide = false)
            }
        }
    }
}

// ======================= Netflix Hero Banner =======================

@Composable
fun HeroBanner(t: Title, tmdbKey: String, onOpen: (Title) -> Unit) {
    var focused by remember { mutableStateOf(false) }
    var playFocused by remember { mutableStateOf(false) }
    var heroTrailerKey by remember(t.key) { mutableStateOf<String?>(null) }
    var showHeroTrailer by remember(t.key) { mutableStateOf(false) }
    val shape = RoundedCornerShape(18.dp)
    val playFocus = remember { FocusRequester() }

    // Start the hero trailer only after the banner has remained focused.
    LaunchedEffect(focused, t.key, tmdbKey) {
        if (focused) {
            delay(1200)
            if (focused) {
                val key = Tmdb.fetchTrailerKey(t, tmdbKey)
                if (focused && !key.isNullOrBlank()) {
                    heroTrailerKey = key
                    showHeroTrailer = true
                }
            }
        } else {
            showHeroTrailer = false
            heroTrailerKey = null
        }
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(420.dp)
            .padding(horizontal = 64.dp)
            // WebView's inline video surface cannot render correctly inside Compose clipping.
            .then(if (showHeroTrailer) Modifier else Modifier.clip(shape))
            .onFocusChanged { focused = it.hasFocus }
            .border(width = if (focused) 2.dp else 0.dp, color = if (focused) Color.White else Color.Transparent, shape = shape)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = { onOpen(t) }
            )
    ) {
        if (showHeroTrailer && !heroTrailerKey.isNullOrBlank()) {
            YouTubeTrailerPreview(
                videoKey = heroTrailerKey!!,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            RemoteImage(img(t.backdrop ?: t.poster, "original"), Modifier.fillMaxSize())
        }

        Box(
            Modifier
                .fillMaxSize()
                .background(
                    Brush.horizontalGradient(
                        0f to Color(0xFF141414).copy(alpha = 0.95f),
                        0.5f to Color(0xFF141414).copy(alpha = 0.5f),
                        1f to Color.Transparent
                    )
                )
        )

        Box(
            Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        0f to Color.Transparent,
                        0.7f to Color(0xFF141414).copy(alpha = 0.4f),
                        1f to Color(0xFF141414)
                    )
                )
        )

        if (!t.poster.isNullOrBlank()) {
            Box(
                Modifier
                    .align(Alignment.CenterEnd)
                    .padding(end = 58.dp, top = 22.dp, bottom = 22.dp)
                    .width(174.dp)
                    .fillMaxHeight(0.82f)
                    .shadow(22.dp, RoundedCornerShape(12.dp))
                    .clip(RoundedCornerShape(12.dp))
                    .border(1.dp, Color.White.copy(alpha = 0.42f), RoundedCornerShape(12.dp))
            ) {
                RemoteImage(img(t.poster, "w500"), Modifier.fillMaxSize())
                Box(
                    Modifier
                        .fillMaxSize()
                        .background(Brush.verticalGradient(0f to Color.Transparent, 0.72f to Color.Transparent, 1f to Color.Black.copy(alpha = 0.22f)))
                )
            }
        }

        Column(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(48.dp)
                .fillMaxWidth(0.55f),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                t.name,
                color = Color.White,
                fontSize = 42.sp,
                fontWeight = FontWeight.Black,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                if (t.year.isNotEmpty()) {
                    Text(t.year, color = Color.White.copy(alpha = 0.85f), fontSize = 14.sp, fontWeight = FontWeight.Bold)
                }
                if (t.rating > 0.0) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("Rating", color = Color.White.copy(alpha = 0.7f), fontSize = 12.sp)
                        Text(String.format(Locale.US, "%.1f", t.rating), color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }

            Text(
                t.overview.ifEmpty { "No overview available." },
                color = Color.White.copy(alpha = 0.75f),
                fontSize = 14.sp,
                lineHeight = 20.sp,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis
            )

            Spacer(Modifier.height(4.dp))

            val playButtonBg = if (playFocused) Color(0xFFE50914) else Color.White.copy(alpha = 0.9f)
            val playButtonContentColor = if (playFocused) Color.White else Color(0xFF141414)
            val playButtonBorderColor = if (playFocused) Color(0xFFFF4B4B) else Color.White.copy(alpha = 0.2f)

            Box(
                modifier = Modifier
                    .focusRequester(playFocus)
                    .onFocusChanged { playFocused = it.isFocused }
                    .clip(RoundedCornerShape(8.dp))
                    .background(playButtonBg)
                    .border(width = if (playFocused) 3.dp else 1.dp, color = playButtonBorderColor, shape = RoundedCornerShape(8.dp))
                    .shadow(elevation = if (playFocused) 16.dp else 0.dp, shape = RoundedCornerShape(8.dp), spotColor = Color(0xFFE50914), ambientColor = Color(0xFFE50914))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = { onOpen(t) }
                    )
                    .padding(horizontal = 28.dp, vertical = 12.dp),
                contentAlignment = Alignment.Center
            ) {
                Text("Play", color = playButtonContentColor, fontSize = 16.sp, fontWeight = FontWeight.Bold)
            }
        }
    }
}

// ======================= Horizontal Shelf Row =======================

@Composable
fun ShelfRow(
    title: String,
    list: List<Title>,
    sz: Sizes,
    tmdbKey: String,
    onOpen: (Title) -> Unit,
    isWide: Boolean
) {
    val rowState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val height = if (isWide) sz.cwH else sz.posterH
    val width = if (isWide) sz.cwW else sz.posterW

    Column(Modifier.fillMaxWidth()) {
        Box(Modifier.height(32.dp).padding(start = 64.dp), contentAlignment = Alignment.CenterStart) {
            Text(title, color = Color.White.copy(alpha = 0.92f), fontSize = 22.sp, fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.height(10.dp))
        LazyRow(
            state = rowState,
            contentPadding = PaddingValues(horizontal = 64.dp),
            horizontalArrangement = Arrangement.spacedBy(22.dp)
        ) {
            itemsIndexed(list, key = { _, titleItem -> "${title}-${titleItem.key}" }) { i, t ->
                NetflixCard(
                    t = t,
                    tmdbKey = tmdbKey,
                    height = height,
                    normalWidth = width,
                    isWide = isWide,
                    onFocused = {
                        scope.launch {
                            val visible = rowState.layoutInfo.visibleItemsInfo
                            val focusedItem = visible.firstOrNull { it.index == i }
                            val viewportStart = rowState.layoutInfo.viewportStartOffset
                            val viewportEnd = rowState.layoutInfo.viewportEndOffset
                            if (focusedItem == null || focusedItem.offset < viewportStart || focusedItem.offset + focusedItem.size > viewportEnd) {
                                rowState.animateScrollToItem(i)
                            }
                        }
                    },
                    onClick = { onOpen(t) }
                )
            }
        }
    }
}

// ======================= Embedded YouTube Trailer Preview =======================

@Composable
fun YouTubeTrailerPreview(videoKey: String, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val safeVideoKey = remember(videoKey) { videoKey.filter { it.isLetterOrDigit() || it == '_' || it == '-' } }
    val webView = remember(safeVideoKey) {
        WebView(context).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.loadsImagesAutomatically = true
            settings.javaScriptCanOpenWindowsAutomatically = true
            settings.setSupportZoom(false)
            settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
            // Use a hardware-backed WebView layer for Chromium's inline YouTube video.
            // The containing Compose card and hero no longer clip this view while active.
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            setBackgroundColor(android.graphics.Color.BLACK)
            webChromeClient = WebChromeClient()
            webViewClient = WebViewClient()

            val html = """
                <!doctype html>
                <html>
                <head>
                  <meta name="viewport" content="width=device-width, initial-scale=1, maximum-scale=1">
                  <meta name="referrer" content="origin">
                  <style>
                    html, body { margin:0; padding:0; width:100%; height:100%; overflow:hidden; background:#000; }
                    #player { position:absolute; left:0; top:0; width:100%; height:100%; background:#000; }
                    iframe { display:block; width:100%; height:100%; border:0; background:#000; }
                  </style>
                </head>
                <body>
                  <div id="player">
                  <iframe
                    src="https://www.youtube.com/embed/$safeVideoKey?autoplay=1&mute=0&controls=0&playsinline=1&rel=0&modestbranding=1&enablejsapi=1&origin=https%3A%2F%2Fcom.example.cinestreamtv"
                    title="Trailer"
                    referrerpolicy="strict-origin"
                    allow="autoplay; encrypted-media; picture-in-picture; fullscreen"
                    allowfullscreen>
                  </iframe>
                  </div>
                </body>
                </html>
            """.trimIndent()
            loadDataWithBaseURL("https://com.example.cinestreamtv/", html, "text/html", "UTF-8", null)
        }
    }

    DisposableEffect(webView) {
        onDispose {
            webView.stopLoading()
            webView.loadUrl("about:blank")
            webView.destroy()
        }
    }

    AndroidView(factory = { webView }, modifier = modifier)
}

// ======================= Netflix Card with Trailer Preview =======================

@Composable
fun NetflixCard(
    t: Title,
    tmdbKey: String,
    height: Dp,
    normalWidth: Dp,
    isWide: Boolean,
    onFocused: () -> Unit,
    onClick: () -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    var showPreview by remember { mutableStateOf(false) }
    var trailerKey by remember { mutableStateOf<String?>(null) }

    // Only resolve a trailer after the card has been selected for a moment.
    // This avoids making a TMDB request for every card passed by the remote.
    LaunchedEffect(focused, t.key, tmdbKey) {
        if (focused) {
            delay(1200)
            if (focused) {
                val key = Tmdb.fetchTrailerKey(t, tmdbKey)
                if (focused && !key.isNullOrBlank()) {
                    trailerKey = key
                    showPreview = true
                }
            }
        } else {
            showPreview = false
            trailerKey = null
        }
    }

    val landscapeW = height * 1.78f
    val targetWidth = if (isWide) landscapeW * 1.08f else landscapeW * 1.12f
    val animatedWidth = if (focused) targetWidth else normalWidth
    val shape = RoundedCornerShape(12.dp)
    val activeImageUrl = if (focused) img(t.backdrop ?: t.poster, "w780") else img(t.poster ?: t.backdrop, "w500")
    val ph = remember(t.id) { placeholder(t.id) }

    Box(
        Modifier
            .width(animatedWidth)
            .height(height)
            .shadow(if (focused) 18.dp else 2.dp, shape)
            .zIndex(if (focused) 5f else 1f)
            .onFocusChanged {
                focused = it.isFocused
                if (it.isFocused) onFocused()
            }
            // WebView must not be clipped while the inline trailer is rendering.
            .then(if (showPreview) Modifier else Modifier.clip(shape))
            .background(Brush.linearGradient(ph))
            .then(
                if (focused) Modifier.border(2.dp, Color.White.copy(alpha = 0.96f), shape)
                else Modifier.border(1.dp, Color.White.copy(alpha = 0.08f), shape)
            )
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick
            )
    ) {
        if (showPreview && !trailerKey.isNullOrBlank()) {
            YouTubeTrailerPreview(videoKey = trailerKey!!, modifier = Modifier.fillMaxSize())
        } else {
            RemoteImage(activeImageUrl, Modifier.fillMaxSize())
        }

        // The expanded card keeps its title and information visible whether or
        // not TMDB has a trailer for that particular title.
        if (focused) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            0f to Color.Black.copy(alpha = if (showPreview) 0.05f else 0.12f),
                            0.38f to Color.Transparent,
                            1f to Color.Black.copy(alpha = 0.92f)
                        )
                    )
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                contentAlignment = Alignment.BottomStart
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        t.name,
                        color = Color.White,
                        fontSize = if (isWide) 16.sp else 15.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(9.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (t.year.isNotBlank()) Text(t.year, color = Color.White.copy(alpha = 0.82f), fontSize = 11.sp)
                        if (t.rating > 0.0) Text("â ${String.format(Locale.US, "%.1f", t.rating)}", color = Color.White.copy(alpha = 0.9f), fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                        if (t.type == "tv") Text("TV SERIES", color = Color.White.copy(alpha = 0.72f), fontSize = 10.sp, fontWeight = FontWeight.Bold)
                    }
                    if (t.overview.isNotBlank()) {
                        Text(
                            t.overview,
                            color = Color.White.copy(alpha = 0.78f),
                            fontSize = 10.sp,
                            lineHeight = 13.sp,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        } else if (isWide && t.progress > 0f) {
            Box(
                Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .padding(8.dp)
                    .height(3.dp)
                    .clip(RoundedCornerShape(50))
                    .background(Color.Black.copy(alpha = 0.55f))
            ) {
                Box(
                    Modifier
                        .fillMaxWidth(t.progress)
                        .fillMaxHeight()
                        .background(Color(0xFFE50914))
                )
            }
        }
    }
}

// ======================= Netflix Detail Screen =======================

@Composable
fun DetailScreen(
    t: Title,
    tmdbKey: String,
    torboxKey: String,
    saved: Boolean,
    recentList: List<Title>,
    onPlay: (TitleExtra?) -> Unit,
    onPlayEpisode: (Title, TitleExtra?, Int, Int) -> Unit,
    onToggleSaved: () -> Unit,
    onRemoveRecent: () -> Unit
) {
    var extra by remember(t.key) { mutableStateOf<TitleExtra?>(null) }
    var season by remember(t.key) { mutableStateOf(1) }
    var eps by remember(t.key) { mutableStateOf<List<Episode>>(emptyList()) }
    var showEpisodeBrowser by remember(t.key) { mutableStateOf(false) }
    var showSeasonPicker by remember(t.key) { mutableStateOf(false) }

    val playFocus = remember { FocusRequester() }
    val isShow = t.type == "tv"
    val isInContinueWatching = recentList.any { it.key == t.key }

    LaunchedEffect(t.key) {
        val e = Tmdb.details(t, tmdbKey)
        extra = e
        season = e.seasons.firstOrNull()?.number ?: 1
    }

    LaunchedEffect(t.key, season) {
        if (isShow) eps = Tmdb.season(t.id, season, tmdbKey)
    }

    LaunchedEffect(Unit) { runCatching { playFocus.requestFocus() } }

    val playButtonText = when {
        t.progress > 0f -> "Resume"
        isShow -> "Play S${season}:E1"
        else -> "Play"
    }

    val currentSeasonObj = extra?.seasons?.firstOrNull { it.number == season }
    val currentSeasonName = currentSeasonObj?.name ?: "Season $season"

    BackHandler(enabled = showEpisodeBrowser) { showEpisodeBrowser = false }

    Box(
        Modifier
            .fillMaxSize()
            .background(
                if (showEpisodeBrowser) {
                    Brush.verticalGradient(
                        listOf(Color(0xFF0D1117), Color(0xFF04060A), Color(0xFF020305))
                    )
                } else {
                    Brush.verticalGradient(listOf(Color(0xFF141414), Color(0xFF141414)))
                }
            )
    ) {
        if (!showEpisodeBrowser) {
            RemoteImage(img(t.backdrop ?: t.poster, "original"), Modifier.fillMaxSize())
        }
        
        Box(
            Modifier
                .fillMaxHeight()
                .fillMaxWidth(0.65f)
                .background(
                    Brush.horizontalGradient(
                        0f to Color(0xFF0D1117).copy(alpha = 0.98f),
                        0.7f to Color(0xFF0D1117).copy(alpha = 0.8f),
                        1f to Color.Transparent
                    )
                )
        )

        Box(
            Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        0f to Color.Transparent,
                        0.65f to Color(0xFF0D1117).copy(alpha = 0.5f),
                        1f to Color(0xFF0D1117)
                    )
                )
        )

        if (!showEpisodeBrowser && !img(t.poster, "w500").isNullOrBlank()) {
            RemoteImage(
                img(t.poster, "w500"),
                Modifier
                    .align(Alignment.CenterEnd)
                    .padding(end = 104.dp)
                    .width(226.dp)
                    .height(338.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .border(1.dp, Color.White.copy(alpha = 0.22f), RoundedCornerShape(14.dp))
                    .shadow(18.dp, RoundedCornerShape(14.dp)),
                contentScale = ContentScale.Crop
            )
        }

        if (showEpisodeBrowser) {
            Column(
                Modifier
                    .fillMaxSize()
                    .padding(horizontal = 64.dp, vertical = 48.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("${t.name} ÃÂÃÂ¢ÃÂÃÂÃÂÃÂ Episodes", color = Color.White, fontSize = 26.sp, fontWeight = FontWeight.Bold)
                    if ((extra?.seasons?.size ?: 0) > 0) {
                        NetflixSeasonDropdownTrigger(currentSeasonName) { showSeasonPicker = true }
                    }
                }

                Spacer(Modifier.height(20.dp))

                if (eps.isEmpty()) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text("Loading episodes...", color = Color.White.copy(alpha = 0.5f), fontSize = 18.sp)
                    }
                } else {
                    val epListState = rememberLazyListState()
                    LazyColumn(
                        state = epListState,
                        modifier = Modifier.fillMaxSize(),
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                        contentPadding = PaddingValues(bottom = 60.dp)
                    ) {
                        itemsIndexed(eps, key = { _, ep -> "ep-${ep.number}" }) { _, e ->
                            val progress = if (t.progress > 0f) t.progress else 0f
                            VerticalEpisodeRow(e, progress) { onPlayEpisode(t, extra, season, e.number) }
                        }
                    }
                }
            }

            if (showSeasonPicker && extra?.seasons != null) {
                SeasonSelectionDialog(extra!!.seasons, season, { selectedSeason ->
                    season = selectedSeason
                    showSeasonPicker = false
                }, { showSeasonPicker = false })
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxHeight()
                    .fillMaxWidth(0.62f)
                    .padding(start = 72.dp, top = 36.dp, bottom = 36.dp),
                verticalArrangement = Arrangement.Center
            ) {
                val logoUrl = img(extra?.logoPath, "w500")
                if (logoUrl != null) {
                    RemoteImage(logoUrl, Modifier.height(85.dp).widthIn(max = 360.dp), contentScale = ContentScale.Fit)
                } else {
                    Text(t.name, color = Color.White, fontSize = 42.sp, fontWeight = FontWeight.Black, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }

                Spacer(Modifier.height(12.dp))

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    if (t.year.isNotEmpty()) {
                        Text(t.year, color = Color.White.copy(alpha = 0.85f), fontSize = 14.sp, fontWeight = FontWeight.Bold)
                        }
                    Text(if (isShow) "Series" else "Movie", color = Color.White.copy(alpha = 0.85f), fontSize = 14.sp, fontWeight = FontWeight.Bold)
                    if (extra?.runtime?.isNotEmpty() == true) {
                            Text(extra!!.runtime, color = Color.White.copy(alpha = 0.85f), fontSize = 14.sp, fontWeight = FontWeight.Bold)
                    }
                    if (t.rating > 0.0) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("Rating", color = Color.White.copy(alpha = 0.7f), fontSize = 12.sp)
                            Text(String.format(Locale.US, "%.1f", t.rating), color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }

                if (extra?.genres?.isNotEmpty() == true) {
                    Spacer(Modifier.height(4.dp))
                    Text(extra!!.genres, color = Color.White.copy(alpha = 0.65f), fontSize = 13.sp, fontWeight = FontWeight.Medium)
                }

                Spacer(Modifier.height(12.dp))

                Text(
                    t.overview.ifEmpty { "No overview available." },
                    color = Color.White.copy(alpha = 0.82f),
                    fontSize = 14.sp,
                    lineHeight = 21.sp,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis
                )

                Spacer(Modifier.height(20.dp))

                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    NetflixActionButton(playButtonText, "ÃÂÃÂ¢ÃÂÃÂÃÂÃÂ¶", primary = true, modifier = Modifier.focusRequester(playFocus)) {
                        onPlay(extra)
                    }
                    if (isShow) {
                        NetflixActionButton("Episodes", "ÃÂÃÂ¢ÃÂÃÂÃÂÃÂ°", primary = false) { showEpisodeBrowser = true }
                    }
                    NetflixActionButton(if (saved) "Remove from My List" else "Add to My List", if (saved) "ÃÂÃÂ¢ÃÂÃÂÃÂÃÂ" else "+", primary = false) {
                        onToggleSaved()
                    }
                    if (isInContinueWatching) {
                        NetflixActionButton("Remove from Continue Watching", "ÃÂÃÂ¢ÃÂÃÂÃÂÃÂ", primary = false) {
                            onRemoveRecent()
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun NetflixActionButton(text: String, icon: String, primary: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(8.dp)

    val background = when {
        focused -> Color.White
        primary -> Color.White.copy(alpha = 0.22f)
        else -> Color(0xFF21262D).copy(alpha = 0.85f)
    }

    val contentColor = if (focused) Color(0xFF141414) else Color.White
    val borderColor = if (focused) Color.White else Color.White.copy(alpha = if (primary) 0.35f else 0.12f)

    Box(
        modifier = modifier
            .width(340.dp)
            .onFocusChanged { focused = it.isFocused }
            .clip(shape)
            .background(background)
            .border(width = if (focused) 2.dp else 1.dp, color = borderColor, shape = shape)
            .shadow(elevation = if (focused) 14.dp else 0.dp, shape = shape, spotColor = Color.White.copy(alpha = 0.5f), ambientColor = Color.White.copy(alpha = 0.5f))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick
            )
            .padding(horizontal = 22.dp, vertical = 10.dp),
        contentAlignment = Alignment.CenterStart
    ) {
        Text(text, color = contentColor, fontSize = 15.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
fun VerticalEpisodeRow(e: Episode, progress: Float, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val stillUrl = img(e.still, "w500")

    val bg = if (focused) Color(0xFF161B22).copy(alpha = 0.95f) else Color(0xFF0D1117).copy(alpha = 0.6f)
    val borderModifier = if (focused) {
        Modifier
            .border(width = 2.dp, color = Color(0xFF58A6FF), shape = RoundedCornerShape(10.dp))
            .shadow(14.dp, RoundedCornerShape(10.dp), spotColor = Color(0xFF1F6FEB), ambientColor = Color(0xFF1F6FEB))
    } else {
        Modifier.border(width = 1.dp, color = Color.White.copy(alpha = 0.08f), shape = RoundedCornerShape(10.dp))
    }

    Row(
        modifier = Modifier
            .fillMaxWidth(0.92f)
            .clip(RoundedCornerShape(10.dp))
            .background(bg)
            .then(borderModifier)
            .onFocusChanged { focused = it.isFocused }
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick
            )
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(20.dp)
    ) {
        Box(
            Modifier
                .width(200.dp)
                .height(112.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(Brush.linearGradient(placeholder(e.number)))
        ) {
            RemoteImage(stillUrl, Modifier.fillMaxSize())
            if (progress > 0f) {
                Box(
                    Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .height(3.dp)
                        .background(Color.Black.copy(alpha = 0.6f))
                ) {
                    Box(Modifier.fillMaxWidth(progress).fillMaxHeight().background(Color(0xFF58A6FF)))
                }
            }
        }

        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("${e.number}.", color = Color.White.copy(alpha = 0.9f), fontSize = 16.sp, fontWeight = FontWeight.Bold)
                Text(e.name, color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                if (e.runtime > 0) {
                    Text("${e.runtime}m", color = Color.White.copy(alpha = 0.5f), fontSize = 13.sp, fontWeight = FontWeight.Medium)
                }
            }
            Text(e.overview.ifEmpty { "No episode description available." }, color = Color.White.copy(alpha = 0.65f), fontSize = 13.sp, lineHeight = 19.sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
fun NetflixSeasonDropdownTrigger(currentSeasonName: String, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(8.dp)

    Box(
        modifier = Modifier
            .clip(shape)
            .background(if (focused) Color(0xFF1F6FEB) else Color(0xFF21262D))
            .border(1.dp, if (focused) Color(0xFF58A6FF) else Color.White.copy(alpha = 0.2f), shape)
            .onFocusChanged { focused = it.isFocused }
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick
            )
            .padding(horizontal = 20.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(currentSeasonName, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Bold)
            Text("ÃÂÃÂ¢ÃÂÃÂÃÂÃÂ¾", color = Color.White.copy(alpha = 0.7f), fontSize = 12.sp)
        }
    }
}

@Composable
fun SeasonSelectionDialog(seasons: List<SeasonInfo>, currentSeason: Int, onSelect: (Int) -> Unit, onDismiss: () -> Unit) {
    Dialog(onDismissRequest = onDismiss) {
        BackHandler { onDismiss() }
        Box(
            modifier = Modifier
                .width(300.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(Color(0xFF161B22))
                .border(1.dp, Color.White.copy(alpha = 0.2f), RoundedCornerShape(12.dp))
                .padding(20.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Select Season", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(bottom = 6.dp))
                LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.heightIn(max = 280.dp)) {
                    items(seasons, key = { "season-${it.number}" }) { s ->
                        var focused by remember { mutableStateOf(false) }
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(6.dp))
                                .background(if (focused) Color(0xFF1F6FEB) else Color.Transparent)
                                .border(width = if (focused) 1.dp else 0.dp, color = if (focused) Color(0xFF58A6FF) else Color.Transparent, shape = RoundedCornerShape(6.dp))
                                .onFocusChanged { focused = it.isFocused }
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null,
                                    onClick = { onSelect(s.number) }
                                )
                                .padding(horizontal = 14.dp, vertical = 10.dp)
                        ) {
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                Text(s.name, color = if (s.number == currentSeason) Color.White else Color.White.copy(alpha = 0.7f), fontSize = 14.sp, fontWeight = FontWeight.Bold)
                                if (s.number == currentSeason) Text("ÃÂÃÂ¢ÃÂÃÂÃÂÃÂ", color = Color(0xFF58A6FF), fontSize = 14.sp)
                            }
                        }
                    }
                }
            }
        }
    }
}

// ======================= Search Screen =======================

@Composable
fun SearchScreen(tmdbKey: String, fallback: List<Title>, onOpen: (Title) -> Unit) {
    var query by remember { mutableStateOf("") }
    var focused by remember { mutableStateOf(false) }
    var results by remember { mutableStateOf<List<Title>>(emptyList()) }
    var searching by remember { mutableStateOf(false) }

    LaunchedEffect(query, tmdbKey) {
        if (query.trim().length < 2 || tmdbKey.isBlank()) {
            results = emptyList()
            searching = false
        } else {
            searching = true
            delay(250)
            results = Tmdb.search(query.trim(), tmdbKey)
            searching = false
        }
    }

    val isQuery = query.trim().length >= 2
    val showing = if (isQuery) results else fallback
    val label = if (isQuery) "Results" else "Trending"
    val sz = remember { DefaultSizes }

    Column(Modifier.fillMaxSize().padding(top = 16.dp)) {
        Box(
            Modifier
                .padding(horizontal = 64.dp)
                .fillMaxWidth()
                .appleGlass(RoundedCornerShape(22.dp), focused)
                .padding(horizontal = 22.dp, vertical = 16.dp)
        ) {
            if (query.isEmpty()) {
                Text("Search movies and shows", color = Color.White.copy(alpha = 0.45f), fontSize = 18.sp)
            }
            BasicTextField(
                value = query,
                onValueChange = { query = it },
                singleLine = true,
                textStyle = TextStyle(color = Color.White, fontSize = 18.sp),
                cursorBrush = SolidColor(Color.White),
                modifier = Modifier
                    .fillMaxWidth()
                    .onFocusChanged { focused = it.isFocused }
            )
        }
        Spacer(Modifier.height(16.dp))
        when {
            tmdbKey.isBlank() -> Text("TMDB is not configured in this build.", color = Color.White.copy(alpha = 0.6f), fontSize = 16.sp, modifier = Modifier.padding(start = 64.dp, top = 20.dp))
            isQuery && showing.isEmpty() -> Text(if (searching) "SearchingÃÂÃÂ¢ÃÂÃÂÃÂÃÂ¦" else "No results", color = Color.White.copy(alpha = 0.6f), fontSize = 16.sp, modifier = Modifier.padding(start = 64.dp, top = 20.dp))
            else -> ShelfRow(label, showing, sz, tmdbKey, onOpen, isWide = false)
        }
    }
}

// ======================= Library Screen =======================

@Composable
fun LibraryScreen(saved: List<Title>, onOpen: (Title) -> Unit) {
    val sz = remember { DefaultSizes }
    if (saved.isEmpty()) {
        Column(
            Modifier
                .fillMaxSize()
                .padding(start = 64.dp, end = 64.dp, top = 40.dp),
            verticalArrangement = Arrangement.Center
        ) {
            Text("Your List is Empty", color = Color.White, fontSize = 36.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(10.dp))
            Text("Add movies and TV shows to your list to find them here easily.", color = Color.White.copy(alpha = 0.65f), fontSize = 16.sp)
        }
    } else {
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(top = 24.dp, bottom = 80.dp),
            verticalArrangement = Arrangement.spacedBy(28.dp)
        ) {
            item(key = "saved_list") {
                ShelfRow("My List", saved, sz, "", onOpen, isWide = false)
            }
        }
    }
}

// ======================= Settings Screen =======================

@Composable
fun SettingsScreen(store: Store, onSaved: () -> Unit) {
    var section by remember { mutableStateOf(0) }

    Row(
        Modifier
            .fillMaxSize()
            .padding(start = 64.dp, end = 64.dp, top = 16.dp, bottom = 32.dp),
        horizontalArrangement = Arrangement.spacedBy(28.dp)
    ) {
        Column(
            Modifier
                .width(260.dp)
                .fillMaxHeight()
                .appleGlass(RoundedCornerShape(20.dp), false)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text("Settings", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(start = 10.dp, top = 6.dp, bottom = 12.dp))
            SettingsTab("Services", section == 0) { section = 0 }
            SettingsTab("About", section == 1) { section = 1 }
        }

        Box(
            Modifier
                .weight(1f)
                .fillMaxHeight()
                .appleGlass(RoundedCornerShape(20.dp), false)
        ) {
            when (section) {
                0 -> ServicesPanel(store, onSaved)
                else -> AboutPanel()
            }
        }
    }
}

@Composable
fun SettingsTab(label: String, selected: Boolean, onSelect: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val bg = when {
        focused -> Color.White.copy(alpha = 0.95f)
        selected -> Color.White.copy(alpha = 0.2f)
        else -> Color.Transparent
    }
    Box(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(bg)
            .onFocusChanged {
                focused = it.isFocused
                if (it.isFocused) onSelect()
            }
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onSelect
            )
            .padding(horizontal = 18.dp, vertical = 12.dp)
    ) {
        Text(label, color = if (focused) Color(0xFF0F111A) else Color.White.copy(alpha = if (selected) 1f else 0.7f), fontSize = 16.sp, fontWeight = FontWeight.Medium)
    }
}

@Composable
fun ServicesPanel(store: Store, onSaved: () -> Unit) {
    var torbox by remember { mutableStateOf(store.get("torbox")) }
    var rd by remember { mutableStateOf(store.get("realdebrid")) }
    var saved by remember { mutableStateOf(false) }

    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(36.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp)
    ) {
        item { Text("Services", color = Color.White, fontSize = 26.sp, fontWeight = FontWeight.Bold) }
        item { Text("TMDB metadata is built into this app. Add your debrid service keys below.", color = Color.White.copy(alpha = 0.65f), fontSize = 15.sp) }
        item { SecretField("TorBox API key", torbox) { torbox = it; saved = false } }
        item { SecretField("Real-Debrid API key", rd) { rd = it; saved = false } }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
                GlassButton("Save", primary = true) {
                    store.put("torbox", torbox.trim())
                    store.put("realdebrid", rd.trim())
                    saved = true
                    onSaved()
                }
                if (saved) Text("Saved", color = Color(0xFF7CE0A3), fontSize = 16.sp)
            }
        }
    }
}

@Composable
fun AboutPanel() {
    Column(
        Modifier.fillMaxSize().padding(36.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text("Frame TV", color = Color.White, fontSize = 26.sp, fontWeight = FontWeight.Bold)
        Text("Version 4.0", color = Color.White.copy(alpha = 0.65f), fontSize = 16.sp)
        Spacer(Modifier.height(6.dp))
        Text("Metadata and artwork provided by TMDB.", color = Color.White.copy(alpha = 0.6f), fontSize = 15.sp)
        Text("Automatic debrid streaming engine powered by Comet & Torrentio protocols.", color = Color.White.copy(alpha = 0.6f), fontSize = 15.sp)
    }
}

@Composable
fun SecretField(label: String, value: String, onChange: (String) -> Unit) {
    var editing by remember { mutableStateOf(false) }
    var focused by remember { mutableStateOf(false) }
    val focusReq = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val shape = RoundedCornerShape(16.dp)
    val active = focused || editing

    BackHandler(enabled = editing) { editing = false }

    LaunchedEffect(editing) {
        if (editing) {
            delay(100)
            runCatching { focusReq.requestFocus() }
            keyboard?.show()
        } else {
            keyboard?.hide()
        }
    }

    Column {
        Text(label, color = Color.White.copy(alpha = 0.7f), fontSize = 14.sp)
        Spacer(Modifier.height(6.dp))
        Box(
            Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(Color.White.copy(alpha = if (active) 0.18f else 0.05f))
                .border(width = if (active) 2.dp else 1.dp, color = Color.White.copy(alpha = if (active) 0.9f else 0.25f), shape = shape)
                .onFocusChanged { focused = it.isFocused }
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = { if (!editing) editing = true }
                )
                .padding(horizontal = 20.dp, vertical = 14.dp)
        ) {
            if (editing) {
                BasicTextField(
                    value = value,
                    onValueChange = onChange,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { editing = false }),
                    textStyle = TextStyle(color = Color.White, fontSize = 17.sp),
                    cursorBrush = SolidColor(Color.White),
                    modifier = Modifier.fillMaxWidth().focusRequester(focusReq)
                )
            } else {
                Text(
                    text = when {
                        value.isEmpty() -> "Select to add"
                        value.length <= 8 -> "â¢â¢â¢â¢â¢â¢â¢â¢"
                        else -> value.take(4) + "â¢â¢â¢â¢â¢â¢â¢â¢" + value.takeLast(4)
                    },
                    color = if (value.isEmpty()) Color.White.copy(alpha = 0.4f) else Color.White,
                    fontSize = 17.sp
                )
            }
        }
    }
}

