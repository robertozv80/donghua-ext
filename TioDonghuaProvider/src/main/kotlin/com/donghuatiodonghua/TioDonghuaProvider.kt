package com.donghuatiodonghua

import android.util.Log
import com.lagradost.cloudstream3.*
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.M3u8Helper.Companion.generateM3u8
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.getAndUnpack
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import com.donghuaext.common.CommonExtractors as CE

private const val TAG = "TioDonghua"

/** UA de navegador (necesario para varios hosts). */
const val TD_USER_AGENT =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36"

/**
 * API del sitio nuevo (backend Laravel del player). Quedó como RESPALDO: desde
 * la app el reto de Cloudflare la bloquea y por eso las secciones que la usaban
 * salían vacías. Todo lo principal se lee del HTML SSR de tiodonghua.lat.
 */
private const val TD_API = "https://tioplayer.cloudlatino.com/api/v1"

/**
 * Lectores de JSON sin librería: el módulo solo depende de cloudstream3,
 * NiceHttp y jsoup. `tdJsonVal` devuelve el valor crudo de la PRIMERA clave que
 * coincide; en las respuestas del API los campos propios de un objeto siempre
 * van antes de los objetos anidados, así que el primer match es el del nivel
 * que se está leyendo.
 */
private fun tdJsonVal(json: String, key: String): String? {
    val m = Regex("\"${Regex.escape(key)}\"\\s*:\\s*").find(json) ?: return null
    var i = m.range.last + 1
    while (i < json.length && json[i].isWhitespace()) i++
    if (i >= json.length) return null
    return when (val c = json[i]) {
        // Cadena: se barre hasta la comilla de cierre sin escapar. No se puede
        // reutilizar el balanceo de llaves de abajo porque allí la rama '"'
        // (entrar en cadena) sombrearía el cierre cuando c=='"', y depth nunca
        // avanzaría -> devolvería null para TODO valor de texto (p.ej. embed_url).
        '"' -> {
            var j = i + 1
            var esc = false
            while (j < json.length) {
                val ch = json[j]
                when {
                    esc -> esc = false
                    ch == '\\' -> esc = true
                    ch == '"' -> return json.substring(i, j + 1)
                }
                j++
            }
            null
        }
        '{', '[' -> {
            val close = if (c == '{') '}' else ']'
            var depth = 0
            var j = i
            var inStr = false
            var esc = false
            while (j < json.length) {
                val ch = json[j]
                if (inStr) {
                    when {
                        esc -> esc = false
                        ch == '\\' -> esc = true
                        ch == '"' -> inStr = false
                    }
                } else when (ch) {
                    '"' -> inStr = true
                    c -> depth++
                    close -> {
                        depth--
                        if (depth == 0) return json.substring(i, j + 1)
                    }
                }
                j++
            }
            null
        }
        else -> {
            var j = i
            while (j < json.length && json[j] != ',' && json[j] != '}' && json[j] != ']') j++
            json.substring(i, j).trim()
        }
    }
}

/** Cadena JSON des-escapada (\\uXXXX, \\/, \\n) o null si la clave no existe. */
private fun tdJsonStr(json: String, key: String): String? =
    tdJsonVal(json, key)?.let { CE.unescJson(it.removePrefix("\"").removeSuffix("\"")).trim() }

private fun tdJsonInt(json: String, key: String): Int? = tdJsonVal(json, key)?.toDoubleOrNull()?.toInt()

private fun tdJsonDbl(json: String, key: String): Double? = tdJsonVal(json, key)?.toDoubleOrNull()

/**
 * Objetos JSON de un valor `"key":[{...},{...}]` (o de un solo objeto
 * `"key":{...}`): se balancean llaves respetando las cadenas para no romperse
 * con títulos que contengan llaves.
 */
private fun tdJsonObjs(json: String, key: String): List<String> {
    val body = tdJsonVal(json, key) ?: return emptyList()
    val out = ArrayList<String>()
    var depth = 0
    var start = -1
    var inStr = false
    var esc = false
    for (i in body.indices) {
        val ch = body[i]
        if (inStr) {
            when {
                esc -> esc = false
                ch == '\\' -> esc = true
                ch == '"' -> inStr = false
            }
        } else when (ch) {
            '"' -> inStr = true
            '{' -> if (depth++ == 0) start = i
            '}' -> if (--depth == 0 && start >= 0) { out.add(body.substring(start, i + 1)); start = -1 }
        }
    }
    return out
}

private fun tdGenres(obj: String): List<String> =
    tdJsonObjs(obj, "genres").mapNotNull { tdJsonStr(it, "name") }.filter { it.isNotBlank() }

/**
 * Vuelo de Next.js: concatena los `self.__next_f.push([1,"…"])` y des-escapa las
 * comillas para poder aplicar los lectores de JSON de arriba. La página del
 * reproductor trae ahí el episodio completo (serie, temporada, sources,
 * downloads) que el SSR no pinta en el DOM.
 */
private fun tdFlight(html: String): String {
    if (!html.contains("__next_f")) return ""
    // Escáner manual en vez de `Regex("(?:[^\"\\\\]|\\\\.)*")`: esa alternancia
    // repetida recursiona por cada carácter y revienta la pila de la JVM
    // (StackOverflowError) con vuelos largos, dejando el episodio sin sources.
    val open = "self.__next_f.push([1,\""
    val close = "\"])"
    val sb = StringBuilder()
    var idx = 0
    while (true) {
        val s = html.indexOf(open, idx)
        if (s < 0) break
        val start = s + open.length
        var j = start
        var esc = false
        while (j < html.length) {
            val ch = html[j]
            if (esc) esc = false
            else if (ch == '\\') esc = true
            else if (ch == '"' && html.startsWith(close, j)) break
            j++
        }
        sb.append(html, start, minOf(j, html.length)).append('\n')
        idx = j + close.length
    }
    return sb.toString()
        .replace("\\\"", "\"")
        .replace("\\/", "/")
        .replace("\\n", "\n")
        .replace("\\u0026", "&")
}

/** Objeto JSON-LD `TVSeries` de la ficha (name, description, image, genre, aggregateRating). */
private fun tdLdJson(doc: Document): String {
    val block = doc.select("script[type=application/ld+json]").mapNotNull { it.data().trim().ifBlank { null } }
        .firstOrNull { it.contains("TVSeries") || it.contains("aggregateRating") } ?: return ""
    // v17: el sitio ahora publica UN solo bloque con un ARRAY
    // [BreadcrumbList, TVSeries]. El primer "name" del array es la miga de pan
    // "Inicio", y tdJsonStr lo tomaba como titulo de la ficha (hero y detalle
    // decian "Inicio"). Se devuelve unicamente el objeto TVSeries/Movie.
    return try {
        val arr = org.json.JSONArray(block)
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            when (o.optString("@type")) {
                "TVSeries", "Movie", "VideoObject" -> return o.toString()
            }
        }
        block
    } catch (_: Exception) {
        // Objeto suelto (formato anterior): se usa tal cual.
        block
    }
}

/**
 * Extractor de Ok.Ru (odnoklassniki). La página del embed trae el
 * hlsManifestUrl y las urls progresivas en el atributo data-options.
 */
private suspend fun extractTdOkRu(embedUrl: String, referer: String, name: String, callback: (ExtractorLink) -> Unit): Boolean {
    // v27: primero el extractor COMÚN (hls validado #EXTM3U + progresivos).
    if (CE.extractOkRu(embedUrl, referer, name, TD_USER_AGENT, callback)) return true
    return try {
        // v24.2: el embed puede llegar protocol-relative (//ok.ru/...) dentro del
        // HTML dtshcode; sin esquema la petición falla.
        val url = if (embedUrl.startsWith("//")) "https:$embedUrl" else embedUrl
        val html = app.get(url, referer = referer,
            headers = mapOf("User-Agent" to TD_USER_AGENT), timeout = 20L).text
        // v24.2: decodificar TODOS los escapes del data-options: &quot;, / y
        // \uXXXX (\u0026 = '&'). Sin esto la URL del manifiesto llega con
        // '\u0026' literal, el player la descarta y el episodio queda sin
        // enlaces (verificado en logcat 16:49:45, "M3u8 Playlist is not a
        // Master Playlist").
        val decodeUnicode = { s: String ->
            Regex("""\\u([0-9a-fA-F]{4})""").replace(s) { m ->
                m.groupValues[1].toInt(16).toChar().toString()
            }
        }
        val options = Regex("data-options=\"([^\"]+)\"").find(html)
            ?.groupValues?.get(1)
            ?.let { it.replace("&quot;", "\"").replace("\\/", "/").let(decodeUnicode) }
            ?: return false
        var found = false
        // hlsManifestUrl (mejor opción: adaptable). El campo puede vivir en el
        // JSON top-level O dentro de flashvars.metadata (embeds nuevos del
        // agregador). VALIDAR el manifiesto antes de entregarlo: generateM3u8 no
        // lanza excepción con contenido inválido y M3u8Helper filtra el link en
        // reproducción => "Enlaces no encontrados". La clave varía por versión
        // del player: "hlsManifestUrl" (clásico) u "ondemandHls". El primer
        // match que valide como #EXTM3U gana.
        val hlsUrl = Regex("\"(?:[a-zA-Z]*ManifestUrl|ondemandHls)\":\"([^\"]+)\"")
            .findAll(options).map { it.groupValues[1] }.firstOrNull { candidate ->
                try {
                    app.get(candidate, referer = url,
                        headers = mapOf("User-Agent" to TD_USER_AGENT), timeout = 20L)
                        .text.trimStart().startsWith("#EXTM3U")
                } catch (_: Exception) { false }
            }
        if (hlsUrl != null) {
            try {
                generateM3u8(name, hlsUrl, url).forEach(callback)
                found = true
            } catch (_: Exception) {}
        }
        // Fallback: videos[] con urls progresivas por calidad. Puede estar en el
        // top-level del JSON o anidado en flashvars.metadata (los embeds nuevos
        // anidan TODO el metadata del player dentro de flashvars).
        Regex("\"name\":\"(mobile|lowest|low|sd|hd|full|super)\",\"url\":\"([^\"]+)\"")
            .findAll(options).forEach { m ->
                val progressive = decodeUnicode(m.groupValues[2])
                if (progressive.startsWith("http")) {
                    val full = if (progressive.startsWith("//")) "https:$progressive" else progressive
                    callback(newExtractorLink(source = name, name = name, url = full) {
                        this.referer = url
                        this.quality = when (m.groupValues[1]) {
                            "full", "super" -> Qualities.P1080.value
                            "hd" -> Qualities.P720.value
                            "sd" -> Qualities.P480.value
                            else -> Qualities.P360.value
                        }
                    })
                    found = true
                }
            }
        found
    } catch (_: Exception) {
        false
    }
}

/**
 * v24: extractor de Rumble.
 * v29: primero el extractor COMÚN (API embedJS + visita previa al embed para el
 * reto de Cloudflare). Si no hay suerte se lee el HTML del embed: los videos
 * antiguos aún traen el data JSON con "hls-vod" o el mapa de calidades mp4 en
 * hugh.cdn.rumble.cloud (verificado en vivo: 206 video/mp4, Range OK).
 */
private suspend fun extractTdRumble(embedUrl: String, referer: String, name: String, callback: (ExtractorLink) -> Unit): Boolean {
    if (CE.extractRumble(embedUrl, referer, name, TD_USER_AGENT, callback)) return true
    return try {
        val html = app.get(embedUrl, referer = referer,
            headers = mapOf("User-Agent" to TD_USER_AGENT), timeout = 20L).text
        // Las URLs vienen con / escapado dentro del JSON del embed
        val fixed = html.replace("\\/", "/")
        // El embed nuevo (vip) trae el bloque m.f["VID"]={...} con rendiciones +
        // "hls":{"url":"https://rumble.com/hls-vod/.../playlist.m3u8"}. El HLS es
        // VOD válido: master con variantes 1080/720/480/360 y segmentos TS.
        Regex("\"hls\":\\{\"url\":\"(https://rumble\\.com/hls-vod/[^\"]+)\"")
            .find(fixed)?.groupValues?.get(1)?.let { hlsUrl ->
                try {
                    generateM3u8(name, hlsUrl, embedUrl).forEach(callback)
                    return true
                } catch (_: Exception) {}
            }
        // El JSON del embed trae un mapa de calidades con dimensiones:
        // "360":{"url":"...mp4","meta":{...,"w":638,"h":360}}. Emitir cada una.
        val qualities = Regex("\"(\\d{3,4})\":\\{\"url\":\"(https://[a-z0-9.-]*rumble\\.cloud/video/[A-Za-z0-9/._-]+\\.mp4)\"")
            .findAll(fixed).toList()
        if (qualities.isNotEmpty()) {
            qualities.distinctBy { it.groupValues[2] }.forEach { m ->
                val h = m.groupValues[1].toIntOrNull()
                callback(newExtractorLink(source = name, name = name, url = m.groupValues[2]) {
                    this.referer = embedUrl
                    this.quality = when {
                        h == null -> Qualities.Unknown.value
                        h >= 1080 -> Qualities.P1080.value
                        h >= 720 -> Qualities.P720.value
                        h >= 480 -> Qualities.P480.value
                        else -> Qualities.P360.value
                    }
                })
            }
            return true
        }
        // Fallback: primer mp4 directo (embeds sin mapa de calidades)
        val url = Regex("https://[a-z0-9.-]*rumble\\.cloud/video/[A-Za-z0-9/._-]+\\.mp4")
            .find(fixed)?.value ?: return false
        callback(newExtractorLink(source = name, name = name, url = url) {
            this.referer = embedUrl
            this.quality = Qualities.Unknown.value
        })
        true
    } catch (_: Exception) {
        false
    }
}

/**
 * v24: extractor de StreamTape. El HTML del player trae el enlace directo
 * `//<host>.streamtape.<tld>/get_video?id=...&expires=...&ip=...&token=...`
 * (revelado solo tras el click; nos basta con extraerlo del HTML).
 */
private suspend fun extractTdStreamTape(embedUrl: String, referer: String, name: String, callback: (ExtractorLink) -> Unit): Boolean {
    return try {
        val html = app.get(embedUrl, referer = referer,
            headers = mapOf("User-Agent" to TD_USER_AGENT), timeout = 20L).text
        val direct = Regex("(?:https?:)?//[a-z0-9-]+\\.streamtape[a-z.]*/get_video\\?[^\"'\\s<>]+", RegexOption.IGNORE_CASE)
            .find(html)?.value ?: return false
        val fixedUrl = if (direct.startsWith("//")) "https:$direct" else direct
        callback(newExtractorLink(source = name, name = name, url = fixedUrl) {
            this.referer = embedUrl
            this.quality = Qualities.Unknown.value
        })
        true
    } catch (_: Exception) {
        false
    }
}

/**
 * TioDonghua (https://tiodonghua.lat/) — v30: HTML-first.
 *
 * El sitio dejó WordPress/Dooplay: ahora es Next.js App Router con Tailwind y un
 * backend Laravel en [TD_API]. En la app el host del API
 * (tioplayer.cloudlatino.com) rechaza OkHttp por el reto de Cloudflare, así que
 * TODO se lee del HTML que el propio sitio renderiza en servidor; el API queda
 * solo como respaldo. Síntomas que corregía esto: tres de las cuatro secciones
 * del home vacías, búsqueda sin resultados y cada episodio abriendo una "serie"
 * sintetizada de un capítulo en vez de su ficha real.
 *
 * Fuentes verificadas en vivo (2026-11):
 * - /                    home: cards `a[href^=/ver/]` de últimos episodios.
 * - /explorar?sort=&status=&q=  cards `a[href^=/donghua/]` con nota, estado,
 *   año, póster y género. El catálogo completo (23 títulos) entra en una sola
 *   página: el SSR no genera paginación.
 * - /donghua/{slug}      ficha: JSON-LD TVSeries (name, description, image,
 *   genre[], aggregateRating.ratingValue) + temporadas/episodios como
 *   `a[href^=/ver/]` agrupados bajo un span "Temporada N".
 * - /ver/{episodeId}     reproductor: el vuelo de Next (`self.__next_f.push`)
 *   trae `"episode":{... "serie":{"slug":...}, "sources":[{"server":{"name":...},
 *   "embed_url":...}], "downloads":[...]}`.
 *
 * LIMITACIÓN del sitio (no del plugin): cada ficha solo publica los episodios
 * que el backend tiene cargados (Swallowed Star entrega 241-248 de 248;
 * `numberOfEpisodes` del JSON-LD coincide con los que se listan). Se probaron
 * per_page/limit/page/all=1 y las rutas /donghuas/{slug}/episodes y
 * /episodes?serie_slug=; el tope está del lado del servidor.
 */
class TioDonghuaProvider : MainAPI() {

    override var mainUrl = "https://tiodonghua.lat"
    override var name = "TioDonghua"
    override var lang = "es"
    override val hasMainPage = true
    override val hasChromecastSupport = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(
        TvType.Anime,
        TvType.OVA,
        TvType.AnimeMovie,
    )

    // Secciones pedidas (2026-11). Apuntan a las MISMAS rutas que usa el sitio en
    // el navegador y se leen del HTML SSR (el API lo bloquea Cloudflare en la app).
    override val mainPage = mainPageOf(
        "$mainUrl/##episodios" to "Últimos Episodios",
        "$mainUrl/explorar?sort=popular" to "Top Más Vistos",
        "$mainUrl/explorar?status=ongoing&sort=rating" to "En Emisión",
        "$mainUrl/explorar?sort=rating" to "Catálogo de Donghuas",
    )

    private val pageHeaders = mapOf(
        "User-Agent" to TD_USER_AGENT,
        "Accept-Language" to "es-ES,es;q=0.8,en;q=0.5",
    )

    private fun resolveUrl(url: String): String {
        return when {
            url.startsWith("http") -> url
            url.startsWith("/") -> "$mainUrl$url"
            else -> url
        }
    }

    /** Quita sufijo "Sub Español" y emojis iniciales de los títulos. */
    private fun tdCleanTitle(t: String): String = t
        .replace(Regex("\\s*Sub\\s*Espa[nñ]ol\\s*$", RegexOption.IGNORE_CASE), "")
        .replace(Regex("^[^\\p{L}\\p{N}]+"), "")
        .trim()

    /** HTML SSR de una página del sitio. Nunca lanza: devuelve null y lo registra. */
    private suspend fun tdHtml(url: String): Document? = try {
        val res = app.get(url, headers = pageHeaders, timeout = 30L)
        val doc = res.document
        Log.i(TAG, "tdHtml ${res.code} $url len=${doc.html().length}")
        doc
    } catch (e: Exception) {
        Log.w(TAG, "tdHtml FALLO $url: ${e.message}")
        null
    }

    private suspend fun apiGet(url: String): String? = try {
        app.get(url, headers = pageHeaders, timeout = 20L).text
    } catch (e: Exception) {
        // Esperado en la app: Cloudflare rechaza OkHttp en el host del API.
        Log.w(TAG, "apiGet FALLO $url: ${e.message}")
        null
    }

    /** Objetos del array `"data":[...]` de una respuesta del API. */
    private fun apiItems(json: String): List<String> = tdJsonObjs(json, "data")

    /**
     * Ficha del API -> SearchResponse. El campo `rating` (escala 10) se traduce
     * a `score` para que la card del home muestre la etiqueta de puntuación.
     */
    private fun apiCard(item: String): SearchResponse? {
        val slug = tdJsonStr(item, "slug") ?: return null
        val rawTitle = tdJsonStr(item, "title") ?: return null
        val title = tdCleanTitle(rawTitle)
        if (title.isBlank()) return null
        return newAnimeSearchResponse(title, "$mainUrl/donghua/$slug") {
            this.posterUrl = tdJsonStr(item, "poster_url") ?: ""
            tdJsonInt(item, "release_year")?.let { this.year = it }
            val r = tdJsonDbl(item, "rating")
            if (r != null && r > 0.0) {
                try { Score.from10(r.toString())?.let { this.score = it } } catch (_: Exception) {}
            }
        }
    }

    // ========== getMainPage ==========
    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        // El SSR de /explorar ya entrega el catálogo completo (23 títulos) y no
        // genera paginación, así que page > 1 siempre vuelve vacío.
        if (page > 1) {
            return newHomePageResponse(HomePageList(request.name, emptyList()), hasNext = false)
        }
        val items = if (request.data.endsWith("##episodios")) lastEpisodesFromHome()
        else exploreCards(request.data)
        Log.i(TAG, "getMainPage '${request.name}' (${request.data}) -> ${items.size} items")
        return newHomePageResponse(HomePageList(request.name, items.distinctBy { it.url }), hasNext = false)
    }

    /**
     * Cards de /explorar (y de la búsqueda): `a[href^=/donghua/]` con `<h3>`
     * título, `<img>` póster, un `<span>` con la nota y otro con el año.
     */
    private suspend fun exploreCards(url: String): List<SearchResponse> {
        val cards = (tdHtml(url)?.select("a[href^=/donghua/]") ?: emptyList()).mapNotNull { tdCard(it) }
        if (cards.isEmpty()) {
            Log.w(TAG, "exploreCards: 0 cards en $url -> respaldo con el API")
            return apiFallbackCards(url)
        }
        return cards
    }

    /**
     * Respaldo del explorador: los parámetros de /explorar (sort, status, q) son
     * los mismos que acepta el API, así que se reutiliza la query tal cual.
     */
    private suspend fun apiFallbackCards(siteUrl: String): List<SearchResponse> {
        val query = siteUrl.substringAfter('?', "").substringBefore("##")
        val json = apiGet("$TD_API/donghuas${if (query.isBlank()) "" else "?$query"}") ?: return emptyList()
        return apiItems(json).mapNotNull { apiCard(it) }
    }

    /** Nota (escala 10) de una card: primer span con forma "8.5" / "8,5". */
    private fun tdCardRating(a: Element): Double? =
        a.select("span").mapNotNull { s ->
            Regex("""^\d{1,2}[.,]\d$""").find(s.text().trim())?.value?.replace(',', '.')?.toDoubleOrNull()
        }.firstOrNull()

    private fun tdCard(a: Element): SearchResponse? {
        val slug = a.attr("href").substringAfter("/donghua/").substringBefore('?').trim('/')
        if (slug.isBlank()) return null
        val title = tdCleanTitle(
            a.selectFirst("h3")?.text()?.trim()?.ifBlank { null }
                ?: a.selectFirst("img")?.attr("alt")?.trim().orEmpty()
        )
        if (title.isBlank()) return null
        val rating = tdCardRating(a)
        val year = Regex("""\b(?:19|20)\d\d\b""").find(a.text())?.value?.toIntOrNull()
        return newAnimeSearchResponse(title, "$mainUrl/donghua/$slug") {
            this.posterUrl = a.selectFirst("img")?.attr("src") ?: ""
            year?.let { this.year = it }
            if (rating != null && rating > 0.0) {
                try { Score.from10(rating.toString())?.let { this.score = it } } catch (_: Exception) {}
            }
        }
    }

    /**
     * Cards de "⚡ÚLTIMOS EPISODIOS" del home nuevo:
     * `<a href="/ver/{id}">` con `<img>`, el badge "Capítulo N" y un `<h4>` con
     * el nombre de la serie (el span de al lado trae el título largo con sufijos
     * tipo "X 10 Episodio 45 Sub Español", por eso se prefiere el h4).
     */
    private suspend fun lastEpisodesFromHome(): List<SearchResponse> {
        val doc = tdHtml("$mainUrl/") ?: return emptyList()
        // Ruta 1: la portada clasica trae cards <a href="/ver/ID"> con "Capitulo N".
        val domCards = doc.select("a[href^=/ver/]").mapNotNull { a ->
            val epId = Regex("/ver/(\\d+)").find(a.attr("href"))?.groupValues?.get(1) ?: return@mapNotNull null
            val img = a.selectFirst("img")
            val alt = img?.attr("alt")?.trim() ?: ""
            val serie = a.selectFirst("h4")?.text()?.trim().orEmpty()
            val title = tdCleanTitle(serie.ifBlank { alt.substringBeforeLast(" - Ep") })
            if (title.isBlank()) return@mapNotNull null
            val text = a.text()
            val epNum = Regex("""(?i)Cap[íi]tulo\s*(\d+)""").find(text)?.groupValues?.get(1)?.toIntOrNull()
                ?: Regex("""(?i)Episodio\s*(\d+)""").find(text)?.groupValues?.get(1)?.toIntOrNull()
            newAnimeSearchResponse(title, "$mainUrl/ver/$epId") {
                this.posterUrl = img?.attr("src") ?: ""
                addDubStatus(DubStatus.Subbed, epNum)
            }
        }.distinctBy { it.url }
        if (domCards.isNotEmpty()) return domCards

        // Ruta 2 (v19.1): desde 2026-12-25 la portada ya no lista /ver/ y muestra
        // solo series VIP. Reconstruimos los capitulos mas recientes desde el
        // sitemap (ordenado por lastmod) + seasons[].episodes del flight de cada
        // ficha, que conservan id (/ver/<id> sigue vivo) y published_at.
        data class EpHit(val pub: String, val card: SearchResponse)

        val xml = try {
            app.get("$mainUrl/sitemap.xml", headers = pageHeaders, timeout = 20L).text
        } catch (_: Exception) { "" }
        val sitemapSlugs = Regex("""<loc>https://tiodonghua\.lat/donghua/([^<]+)</loc>\s*<lastmod>([^<]+)</lastmod>""")
            .findAll(xml)
            .map { Pair(it.groupValues[1].trim(), it.groupValues[2].trim()) }
            .sortedByDescending { it.second }
            .map { it.first }
            .distinct()
            .take(14)
            .toList()
        val slugs = if (sitemapSlugs.isNotEmpty()) sitemapSlugs else doc.select("a[href^=/donghua/]")
            .mapNotNull { it.attr("href").substringAfter("/donghua/").substringBefore('?').trim('/').ifBlank { null } }
            .distinct().take(14)

        val hits = kotlinx.coroutines.coroutineScope {
            slugs.map { slug ->
                async {
                    try {
                        val sdoc = tdHtml("$mainUrl/donghua/$slug") ?: return@async null
                        val fl = tdFlight(sdoc.html())
                        var bestPub = ""
                        var bestId: Int? = null
                        var bestEp: Int? = null
                        for (season in tdJsonObjs(fl, "seasons")) {
                            for (ep in tdJsonObjs(season, "episodes")) {
                                val id = tdJsonInt(ep, "id") ?: continue
                                val num = tdJsonInt(ep, "episode_number")
                                val pub = tdJsonStr(ep, "published_at").orEmpty()
                                if (bestId == null || pub > bestPub) {
                                    bestPub = pub
                                    bestId = id
                                    bestEp = num
                                }
                            }
                        }
                        val epId = bestId ?: return@async null
                        val ld = tdLdJson(sdoc)
                        val title = tdCleanTitle(
                            tdJsonStr(ld, "name") ?: sdoc.selectFirst("h1")?.text()?.trim().orEmpty()
                        ).ifBlank { slug.replace("-", " ").trim() }
                        val poster = tdJsonStr(ld, "image")
                            ?: sdoc.select("meta[property=og:image]").map { it.attr("content") }
                                .lastOrNull { it.isNotBlank() }.orEmpty()
                        EpHit(bestPub, newAnimeSearchResponse(title, "$mainUrl/ver/$epId") {
                            this.posterUrl = poster
                            // Sin `score`: solo la pastilla "Subtitulado Ep. N",
                            // sin la barra gigante de rating a lo ancho.
                            addDubStatus(DubStatus.Subbed, bestEp)
                        })
                    } catch (_: Exception) { null }
                }
            }.awaitAll()
        }
        val out = hits.filterNotNull().sortedByDescending { it.pub }.map { it.card }
            .distinctBy { it.url }
        Log.i(TAG, "Últimos Episodios (respaldo sitemap+flight) -> ${out.size} items")
        return out
    }

    // ========== search ==========
    override suspend fun search(query: String): List<SearchResponse> {
        val q = java.net.URLEncoder.encode(query.trim(), "UTF-8")
        val results = exploreCards("$mainUrl/explorar?q=$q").distinctBy { it.url }.take(30)
        Log.i(TAG, "search '$query' -> ${results.size} resultados")
        return results
    }

    // ========== load ==========
    override suspend fun load(url: String): LoadResponse {
        val epId = Regex("/ver/(\\d+)").find(url)?.groupValues?.get(1)
        if (epId == null) {
            val slug = url.trimEnd('/').substringAfter("/donghua/").substringBefore('/').trim()
            return loadSerie(slug.ifBlank { url.trimEnd('/').substringAfterLast('/') })
        }
        // Las cards del home apuntan al reproductor (/ver/{id}), no a la ficha: hay
        // que resolver a qué serie pertenece el episodio y abrir SU ficha. Antes se
        // sintetizaba una serie de un solo capítulo y por eso entrar a cualquier
        // episodio "no llevaba a la serie correspondiente".
        val epUrl = "$mainUrl/ver/$epId"
        val doc = tdHtml(epUrl)
        val ep = tdJsonVal(tdFlight(doc?.html().orEmpty()), "episode").orEmpty()
        val serieSlug = tdJsonStr(tdJsonVal(ep, "serie").orEmpty(), "slug")?.takeIf { it.isNotBlank() }
            ?: doc?.select("a[href^=/donghua/]")?.mapNotNull {
                it.attr("href").substringAfter("/donghua/").substringBefore('?').trim('/').ifBlank { null }
            }?.firstOrNull()
        Log.i(TAG, "load $epUrl -> serie='$serieSlug'")
        if (!serieSlug.isNullOrBlank()) return loadSerie(serieSlug)
        return singleEpisodeResponse(epUrl, epId, ep)
    }

    /** Último recurso: el episodio suelto cuando no se pudo resolver su serie. */
    private suspend fun singleEpisodeResponse(url: String, epId: String, ep: String): LoadResponse {
        val serie = tdJsonVal(ep, "serie").orEmpty()
        val serieTitle = tdCleanTitle(tdJsonStr(serie, "title") ?: tdJsonStr(ep, "title") ?: "Episodio $epId")
        val poster = tdJsonStr(serie, "poster_url") ?: tdJsonStr(ep, "thumbnail_url") ?: ""
        val seasonNum = tdJsonInt(tdJsonVal(ep, "season").orEmpty(), "season_number")
        return newAnimeLoadResponse(serieTitle.ifBlank { "Episodio $epId" }, url, TvType.Anime) {
            posterUrl = poster
            addEpisodes(DubStatus.Subbed, listOf(newEpisode(url) {
                this.episode = tdJsonInt(ep, "episode_number")
                this.season = seasonNum
            }))
        }
    }

    /**
     * Temporada de una card de episodio: los capítulos viven en un grid hermano
     * del encabezado `<span>Temporada N</span>`, así que se sube hasta el
     * contenedor que tiene exactamente un encabezado de temporada.
     */
    private fun tdSeasonOf(a: Element): Int? {
        var p: Element? = a.parent()
        var hops = 0
        while (p != null && hops++ < 5) {
            val headers = p.select("span, div, h3, h4").mapNotNull { el ->
                Regex("""(?i)^Temporada\s*(\d+)$""").find(el.ownText().trim())?.groupValues?.get(1)?.toIntOrNull()
            }.distinct()
            if (headers.size == 1) return headers[0]
            if (headers.size > 1) return null   // subimos de más: varias temporadas
            p = p.parent()
        }
        return null
    }

    /** Ficha completa desde el HTML SSR: JSON-LD TVSeries + episodios del DOM. */
    private suspend fun loadSerie(slug: String): LoadResponse {
        val seriesUrl = "$mainUrl/donghua/$slug"
        val doc = tdHtml(seriesUrl) ?: return loadSerieFromApi(slug)
        val ld = tdLdJson(doc)

        val title = tdCleanTitle(
            tdJsonStr(ld, "name") ?: doc.selectFirst("h1")?.text()?.trim().orEmpty()
        ).ifBlank { slug.replace("-", " ").trim() }
        val poster = tdJsonStr(ld, "image")
            ?: doc.select("meta[property=og:image]").map { it.attr("content") }
                .lastOrNull { it.isNotBlank() }.orEmpty()
        val synopsis = (tdJsonStr(ld, "description") ?: "").replace("\r\n", "\n").trim()
        val genres = doc.select("a[href^=/explorar?genre=]").map { it.text().trim() }
            .filter { it.isNotBlank() }.distinct()
        val rating = tdJsonStr(ld, "ratingValue")?.toDoubleOrNull() ?: tdJsonDbl(ld, "ratingValue")
        val score = rating?.takeIf { it > 0.0 }?.let {
            try { Score.from10(it.toString()) } catch (_: Exception) { null }
        }

        // El año va en un <span> junto al icono de calendario del hero; el del
        // pie (© 2026) queda fuera del tramo h1.."Sinopsis" que se usa de respaldo.
        val h1 = doc.selectFirst("h1")
        val releaseYear = doc.select("svg.lucide-calendar").mapNotNull { svg ->
            Regex("""\b(?:19|20)\d\d\b""").find(svg.parent()?.text().orEmpty())?.value?.toIntOrNull()
        }.firstOrNull() ?: run {
            val html = doc.html()
            val from = html.indexOf("<h1")
            val to = html.indexOf("Sinopsis", if (from >= 0) from else 0)
            val segment = if (from >= 0 && to > from) html.substring(from, to) else ""
            Regex("""\b(?:19|20)\d\d\b""").find(segment)?.value?.toIntOrNull()
        }
        // Badges del hero (hermano anterior del h1): "★ TOP 3", "En Emisión", "donghua".
        val badges = h1?.previousElementSibling()?.text().orEmpty()
        val showStatus = when {
            badges.contains("emisi", true) -> ShowStatus.Ongoing
            badges.contains("finaliz", true) || badges.contains("complet", true) -> ShowStatus.Completed
            else -> null
        }
        val originalTitle = Regex("""[\u4E00-\u9FFF]{2,}""").find(h1?.parent()?.text().orEmpty())?.value

        val episodes = ArrayList<Episode>()
        val seen = HashSet<String>()
        // v17: la temporada activa vive en un <button> del tab ("Temporada 4
        // (10)"), no en un encabezado del grid; tdSeasonOf no lo veia y todos
        // los capitulos caian en la temporada por defecto, distinto de la web.
        val tabSeason = (doc.selectFirst("button.bg-brand-500") ?: doc.selectFirst("button"))
            ?.text()?.let { Regex("""(?i)Temporada\s*(\d+)""").find(it)?.groupValues?.get(1)?.toIntOrNull() }
        for (a in doc.select("a[href^=/ver/]")) {
            val epId = Regex("/ver/(\\d+)").find(a.attr("href"))?.groupValues?.get(1) ?: continue
            // Sin "Capítulo N" es el botón "Empezar a Ver (Ep 1)" del hero, que
            // duplica la URL del primer capítulo disponible.
            val epNum = Regex("""(?i)Cap[íi]tulo\s*(\d+)""").find(a.text())?.groupValues?.get(1)?.toIntOrNull()
                ?: continue
            if (!seen.add(epId)) continue
            // name se deja null: la etiqueta del sitio ("Renegade Immortal
            // Episodio 166 Sub Español") repite la serie y el sufijo; con
            // season+episode CloudStream renderiza "Episodio N" y agrupa.
            val seasonNum = tdSeasonOf(a) ?: tabSeason
            episodes.add(newEpisode("$mainUrl/ver/$epId") {
                this.episode = epNum
                this.season = seasonNum
            })
        }
        // v17: el SSR solo pinta la temporada activa; se unen los capitulos del
        // API (que lista seasons/episodes completos) para no perder ninguno.
        val apiJson = apiGet("$TD_API/donghuas/$slug").orEmpty()
        val apiData = tdJsonVal(apiJson, "data") ?: apiJson
        for (season in tdJsonObjs(apiData, "seasons")) {
            val sn = tdJsonInt(season, "season_number")
            for (ep in tdJsonObjs(season, "episodes")) {
                val epId = tdJsonStr(ep, "id") ?: continue
                if (!seen.add(epId)) continue
                episodes.add(newEpisode("$mainUrl/ver/$epId") {
                    this.episode = tdJsonInt(ep, "episode_number")
                    this.season = sn
                })
            }
        }
        // v19.1: desde que la ficha pinta #temporadas-drive, seasons/episodes
        // tambien viajan completos en el flight de Next; sirven de respaldo
        // directo si el API esta bloqueado.
        val fl = tdFlight(doc.html())
        for (season in tdJsonObjs(fl, "seasons")) {
            val sn = tdJsonInt(season, "season_number")
            for (ep in tdJsonObjs(season, "episodes")) {
                val id = tdJsonInt(ep, "id") ?: continue
                val epId = id.toString()
                if (!seen.add(epId)) continue
                episodes.add(newEpisode("$mainUrl/ver/$epId") {
                    this.episode = tdJsonInt(ep, "episode_number")
                    this.season = sn
                })
            }
        }
        episodes.sortWith(compareBy({ it.season ?: 1 }, { it.episode ?: 0 }))
        Log.i(TAG, "loadSerie $slug: ${episodes.size} episodios, rating=$rating, generos=${genres.size}")

        val recs = exploreCards("$mainUrl/explorar?sort=popular")
            .filter { it.url != seriesUrl }.take(12)

        return newAnimeLoadResponse(title, seriesUrl, TvType.Anime) {
            posterUrl = poster
            if (synopsis.isNotBlank()) plot = synopsis
            if (genres.isNotEmpty()) tags = genres
            releaseYear?.let { this.year = it }
            score?.let { this.score = it }
            showStatus?.let { this.showStatus = it }
            originalTitle?.let { this.synonyms = listOf(it) }
            if (episodes.isEmpty()) addEpisodes(DubStatus.Subbed, listOf(newEpisode(seriesUrl)))
            else addEpisodes(DubStatus.Subbed, episodes)
            if (recs.isNotEmpty()) this.recommendations = recs
        }
    }

    /** Respaldo de la ficha si el HTML del sitio no responde (host distinto al API). */
    private suspend fun loadSerieFromApi(slug: String): LoadResponse {
        val json = apiGet("$TD_API/donghuas/$slug") ?: ""
        val data = tdJsonVal(json, "data") ?: json
        val title = tdCleanTitle(tdJsonStr(data, "title") ?: slug.replace("-", " ").trim())
        val seriesUrl = "$mainUrl/donghua/$slug"
        val episodes = ArrayList<Episode>()
        val seen = HashSet<String>()
        for (season in tdJsonObjs(data, "seasons")) {
            val seasonNum = tdJsonInt(season, "season_number")
            for (ep in tdJsonObjs(season, "episodes")) {
                val epId = tdJsonStr(ep, "id") ?: continue
                if (!seen.add(epId)) continue
                episodes.add(newEpisode("$mainUrl/ver/$epId") {
                    this.episode = tdJsonInt(ep, "episode_number")
                    this.season = seasonNum
                })
            }
        }
        episodes.sortWith(compareBy({ it.season ?: 1 }, { it.episode ?: 0 }))
        val synopsis = tdJsonStr(data, "synopsis") ?: ""
        val genres = tdGenres(data)
        val releaseYear = tdJsonInt(data, "release_year")
        val score = tdJsonDbl(data, "rating")?.takeIf { it > 0.0 }?.let {
            try { Score.from10(it.toString()) } catch (_: Exception) { null }
        }
        val showStatus = when (tdJsonStr(data, "broadcast_status")?.lowercase()) {
            "completed" -> ShowStatus.Completed
            "ongoing" -> ShowStatus.Ongoing
            else -> null
        }
        val originalTitle = tdJsonStr(data, "original_title")?.takeIf { it.isNotBlank() }
        Log.i(TAG, "loadSerieFromApi $slug: ${episodes.size} episodios")

        return newAnimeLoadResponse(title, seriesUrl, TvType.Anime) {
            posterUrl = tdJsonStr(data, "poster_url") ?: ""
            if (synopsis.isNotBlank()) plot = synopsis
            if (genres.isNotEmpty()) tags = genres
            releaseYear?.let { this.year = it }
            score?.let { this.score = it }
            showStatus?.let { this.showStatus = it }
            originalTitle?.let { this.synonyms = listOf(it) }
            if (episodes.isEmpty()) addEpisodes(DubStatus.Subbed, listOf(newEpisode(seriesUrl)))
            else addEpisodes(DubStatus.Subbed, episodes)
        }
    }

    // ========== loadLinks ==========
    override suspend fun loadLinks(
        data: String, isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit
    ): Boolean {
        var links = 0
        val cb: (ExtractorLink) -> Unit = { links++; callback(it) }
        // v8: dedupe DM por episodio (los sets son de instancia).
        tdEmittedDmVids.clear()
        tdEmittedDmSubs.clear()

        val epId = Regex("/ver/(\\d+)").find(data)?.groupValues?.get(1)
        val epUrl = if (epId != null) "$mainUrl/ver/$epId" else data
        // Los servidores NO están en el DOM: viajan en el vuelo de Next de la
        // página del reproductor. El API queda solo de respaldo.
        val doc = tdHtml(epUrl)
        val ep = tdJsonVal(tdFlight(doc?.html().orEmpty()), "episode").orEmpty()
        val json = ep.ifBlank { if (epId != null) apiGet("$TD_API/episodes/$epId").orEmpty() else "" }

        val servers = ArrayList<Pair<String, String>>()
        for (src in tdJsonObjs(json, "sources")) {
            val embed = tdNormalizeEmbed(tdJsonStr(src, "embed_url") ?: "") ?: continue
            val label = tdJsonStr(tdJsonVal(src, "server") ?: "", "name")?.takeIf { it.isNotBlank() }
                ?: serverLabelFromUrl(embed)
            servers.add(embed to label)
        }
        Log.i(TAG, "loadLinks $epUrl: vuelo=${ep.length} sources=${servers.size} " +
            "[${servers.joinToString(",") { it.second }}]")
        // v24.13: los servidores vivos primero para que la reproducción por
        // defecto caiga en uno que responde (auditoría en tdServerPriority).
        for ((embed, label) in servers.sortedByDescending { tdServerPriority(it.first) }.distinctBy { it.first }) {
            processTdEmbed(embed, data, label, subtitleCallback, cb)
        }

        // Fallback 1: la lista "downloads" del mismo episodio (urls cortas).
        if (links == 0) {
            for (dl in tdJsonObjs(json, "downloads")) {
                val url = tdNormalizeEmbed(tdJsonStr(dl, "url") ?: "") ?: continue
                if (url.contains("/drive/folders/") || url.contains("playerp2p")) continue
                val label = tdJsonStr(dl, "name")?.takeIf { it.isNotBlank() } ?: serverLabelFromUrl(url)
                processTdEmbed(url, data, label, subtitleCallback, cb)
            }
        }

        // Fallback 2: iframes / m3u8 servidos en la propia página del episodio.
        if (links == 0) {
            doc?.select("iframe")?.forEach { iframe ->
                val raw = listOf("src", "data-src").map { iframe.attr(it).trim() }.firstOrNull { it.isNotBlank() }
                    ?: return@forEach
                val src = resolveUrl(tdNormalizeEmbed(raw) ?: raw)
                if (src.startsWith("http")) processTdEmbed(src, data, serverLabelFromUrl(src), subtitleCallback, cb)
            }
            if (links == 0) {
                for (m in Regex("""(https?://[^"'\s<>]+\.m3u8[^"'\s<>]*)""").findAll(doc?.html().orEmpty())) {
                    try { generateM3u8("Server", m.value, data).forEach(cb) } catch (_: Exception) {}
                    if (links > 0) break
                }
            }
        }
        Log.i(TAG, "loadLinks $epUrl -> $links enlaces emitidos")
        return links > 0
    }

    /**
     * v29: normaliza las URLs de servidor. El API mezcla dos formatos por host:
     * el canónico del player (`dailymotion.com/embed/video/ID`,
     * `rumble.com/embed/vID/?pub=...`) y el corto de las descargas
     * (`dailymotion.com/d/video/ID`, `rumble.com/d/vID`). Los extractores solo
     * entienden el canónico, así que se reescribe aquí.
     */
    private fun tdNormalizeEmbed(raw: String): String? {
        val t = raw.replace("\\\"", "\"").replace("\\/", "/").trim()
        if (!t.startsWith("http")) return null
        val end = t.indexOfFirst { it == '"' || it == ' ' }
        val url = (if (end == -1) t else t.substring(0, end)).trim()
        if (url.isBlank()) return null
        return when {
            url.contains("dailymotion.com/d/video/") -> url.replace("/d/video/", "/embed/video/")
            Regex("rumble\\.com/d/v[a-zA-Z0-9]+").containsMatchIn(url) -> url.replaceFirst("/d/", "/embed/")
            else -> url
        }
    }

    /** Nombre de servidor legible a partir del host. */
    private fun serverLabelFromUrl(url: String): String {
        return try {
            val host = java.net.URI(url).host ?: return "Server"
            host.removePrefix("www.").substringBefore(".").replaceFirstChar { it.uppercase() }
        } catch (_: Exception) {
            "Server"
        }
    }

    /**
     * Prioridad del servidor por host para ordenar la emisión de enlaces.
     * v29 auditoría (18 episodios del API nuevo): Byse 15/18, VidHide 15,
     * Streamp2p 14, Rumble 13, Dailymotion 13, OkRu 10, VIDARA 5, VOE 5.
     * Byse (byselapuix.com) es una SPA Vite de 1.6 KB sin fuente estática y sin
     * API pública; Streamp2p es WebRTC con tokens (ExoPlayer no lo reproduce);
     * VOE redirige a un host aleatorio y sirve las fuentes en un blob cifrado
     * por su bundle JS. Esos tres se saltan sin gastar peticiones.
     */
    private fun tdServerPriority(embedUrl: String): Int {
        val u = embedUrl.lowercase()
        return when {
            u.contains("rumble.com") -> 9
            u.contains("dailymotion.com") || u.contains("dai.ly") -> 8
            u.contains("ok.ru") || u.contains("odnoklassniki") -> 7
            u.contains("morencius") || u.contains("vidhide") -> 6
            u.contains("vidara") -> 5
            u.contains("streamtape") || u.contains("strcloud") -> 4
            u.contains("drive.google.com") -> 3
            else -> 0
        }
    }

    /**
     * v24.3: Google Drive (servidor "Drive Vip"): drive.google.com/file/d/ID/
     * preview -> drive.usercontent.google.com/download?id=ID&export=download
     * &confirm=t, que sirve el MP4 DIRECTO (verificado en vivo con 3 archivos:
     * 200 video/mp4, 325-586 MB, sin cookies ni JS). Transformación pura de URL.
     */
    private suspend fun extractTdGoogleDrive(
        embedUrl: String, serverName: String, callback: (ExtractorLink) -> Unit
    ): Boolean {
        val id = Regex("drive\\.google\\.com/(?:file/d/|open\\?id=)([a-zA-Z0-9_-]{10,})")
            .find(embedUrl)?.groupValues?.get(1) ?: return false
        callback(
            newExtractorLink(source = "Drive", name = "Drive", url =
                "https://drive.usercontent.google.com/download?id=$id&export=download&confirm=t") {
                this.referer = "https://drive.google.com/"
                this.quality = Qualities.Unknown.value
            }
        )
        return true
    }

    /**
     * v29: Vidara (servidor "VIDARA"). El embed es un reproductor JWPlayer cuya
     * fuente resuelve una API POST sin auth en el MISMO host del embed:
     *   POST <host>/api/stream {"filecode":"<id de /e/ID>","device":"web"}
     *   -> {"streaming_url":"https://.../master.m3u8?token=...","subtitles":...}
     * Validado en vivo: master #EXTM3U con variante
     * CODECS="avc1.640028,mp4a.40.2" (h264 con audio muxed, sin VMAP). El host
     * real puede ser vidara.to o un espejo (as9u7bgh9.com), así que se usa el
     * host de la propia URL del embed.
     */
    private suspend fun extractTdVidara(
        embedUrl: String, serverName: String,
        subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit
    ): Boolean {
        return try {
            val code = embedUrl.trimEnd('/').substringAfterLast('/')
            if (code.isBlank() || code.contains('.')) return false
            val host = Regex("(https?://[^/]+)").find(embedUrl)?.groupValues?.get(1) ?: return false
            val resp = app.post(
                "$host/api/stream",
                referer = embedUrl,
                headers = mapOf("User-Agent" to TD_USER_AGENT),
                json = mapOf("filecode" to code, "device" to "web"),
                timeout = 20L
            ).text
            val stream = tdJsonStr(resp, "streaming_url") ?: return false
            if (!stream.startsWith("http")) return false
            var found = false
            if (stream.contains(".m3u8")) {
                try { generateM3u8(serverName, stream, embedUrl).forEach(callback); found = true } catch (_: Exception) {}
            }
            if (!found) {
                callback(newExtractorLink(source = serverName, name = serverName, url = stream) {
                    this.referer = embedUrl
                    this.quality = Qualities.Unknown.value
                })
                found = true
            }
            for (sub in tdJsonObjs(resp, "subtitles")) {
                val file = tdJsonStr(sub, "file") ?: continue
                if (!file.startsWith("http")) continue
                val label = tdJsonStr(sub, "label")?.takeIf { it.isNotBlank() } ?: "Subtítulos"
                try { subtitleCallback(SubtitleFile(label, file)) } catch (_: Exception) {}
            }
            found
        } catch (_: Exception) {
            false
        }
    }

    /**
     * v24.3: la página "MultiPlayer" (player.tiodonghua.com/embed/XX+NN) era un
     * agregador: lista <li onclick="go_to_player('URL')"> con varios servidores y
     * la etiqueta visible junto a cada botón. Extraer cada embed y procesarlo con
     * su nombre real de servidor.
     */
    private suspend fun extractTdMultiPlayer(
        embedUrl: String, referer: String, name: String,
        subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit
    ): Boolean {
        return try {
            val html = app.get(embedUrl, referer = referer,
                headers = mapOf("User-Agent" to TD_USER_AGENT), timeout = 20L).text
            // v24.3 FIX: el raw string con \\( tenia backslash literal + '(' ->
            // 0 matches en Android (la doble barra no es escape en raw strings).
            // Un solo backslash en raw string = escape regex real.
            val embeds = (Regex("""go_to_player\('([^']+)'\)""").findAll(html).map { it.groupValues[1].trim() }
                    + html.split("go_to_player").drop(1).mapNotNull { seg ->
                        // v24.3 fallback tolerante: host + ruta hasta la comilla,
                        // para onclick con formato distinto (comillas dobles, etc.)
                        Regex("""[\(]\s*['\"]?([a-z0-9.-]+\.[a-z]{2,}[^'\"]\s*)['\"]?[\)]""", RegexOption.IGNORE_CASE)
                            .find(seg)?.groupValues?.get(1)?.trim()
                    })
                .filter { it.startsWith("http") }.distinct().toList()
            var any = false
            for (child in embeds) {
                val processed = try {
                    processTdEmbed(child, embedUrl, serverLabelFromUrl(child), subtitleCallback, callback)
                } catch (_: Exception) { false }
                if (processed) any = true
            }
            // v24.3: el agregador VIP usa botones is-vip-server SIN
            // go_to_player: hosts absolutos en atributos data-*.
            if (!any) {
                for (m in Regex("""(https?://[a-zA-Z0-9.-]+/[a-zA-Z0-9/._+?=&-]+)""").findAll(html)) {
                    val cand = m.groupValues[1]
                    if (cand.contains("tiodonghua") || cand.contains("googletagmanager") ||
                        cand.contains("google-analytics") || cand.contains("gstatic") ||
                        cand.contains("fontawesome") || cand.contains("cloudflare") ||
                        cand.contains("yandex") || cand.contains("jquery")) continue
                    val processed = try {
                        processTdEmbed(cand, embedUrl, serverLabelFromUrl(cand), subtitleCallback, callback)
                    } catch (_: Exception) { false }
                    if (processed) any = true
                }
            }
            any
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Enruta cada embed al extractor apropiado. Cuenta ENLACES EMITIDOS, no
     * excepciones (los hosts muertos devuelven 200 con página de error).
     */
    private suspend fun processTdEmbed(
        embedUrl: String, referer: String, serverName: String,
        subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit
    ): Boolean {
        var links = 0
        val cb: (ExtractorLink) -> Unit = { links++; callback(it) }
        val u = embedUrl.trim()
        when {
            // v24.3: streaming P2P/WebRTC (API JSON con token, peers y MSE);
            // ExoPlayer no puede reproducirlo: no gastar peticiones.
            u.contains("playerp2p") -> {}
            // v29: Byse (byselapuix.com): SPA Vite sin fuente estática ni API
            // pública anónima (verificado en vivo: 1.6 KB de HTML y el bundle no
            // expone ruta de sources). Saltar ahorra 1 request muerta.
            u.contains("byse") -> {}
            // v24.13: Terabox (servidor "TB"): SPA sin dlink anónimo. No
            // extraible: saltar (ahorra 2 requests muertas por episodio).
            u.contains("terabox") -> {}
            // v29: VOE sirve las fuentes en un blob cifrado por su bundle JS y
            // el host real cambia en cada visita (window.location.href hacia un
            // dominio aleatorio). No extraible sin ejecutar JS: saltar.
            u.contains("voe.sx") || u.contains("voe.sh") -> {}
            u.contains("dailymotion.com") ->
                extractTdDailymotion(u, referer, serverName, subtitleCallback, cb)
            // v24: Ok.Ru (servidor "OK" muy común en tiodonghua)
            u.contains("ok.ru") || u.contains("odnoklassniki") ->
                extractTdOkRu(u, referer, serverName, cb)
            // v24: Rumble (servidor "DM" en fichas nuevas)
            u.contains("rumble.com") ->
                extractTdRumble(u, referer, serverName, cb)
            // v29: Vidara y sus espejos: API POST /api/stream.
            u.contains("vidara") -> extractTdVidara(u, serverName, subtitleCallback, cb)
            // v24.2: agregador "MultiPlayer" (player.tiodonghua.com/embed/XX+NN).
            u.contains("player.tiodonghua.com") ->
                extractTdMultiPlayer(u, referer, serverName, subtitleCallback, cb)
            // v24: StreamTape (servidor "ST")
            u.contains("streamtape") || u.contains("strcloud") ->
                extractTdStreamTape(u, referer, serverName, cb)
            // modagamers: 302 a publicidad que planta cookie sid, luego challenge
            // con JS redirect; seguir la cadena con reintentos.
            u.contains("modagamers") ->
                extractTdPackedFromChallenge(u, referer, serverName, cb)
            // Familia streamwish/filelions/vidguard + VidHide (morencius.com):
            // players con JS empaquetado Dean-Edwards cuya fuente m3u8 aparece al
            // des-empaquetar. Validado en vivo con morencius: el unpack revela
            // links={"hls2":"https://...acek-cdn.com/hls2/.../master.m3u8?..."}.
            u.contains("wish") || u.contains("sblona") || u.contains("ahvsh") ||
                u.contains("filelions") || u.contains("luluvdo") ||
                u.contains("vgembed") || u.contains("vgfplay") || u.contains("vidguard") ||
                u.contains("asnwish") || u.contains("morencius") || u.contains("vidhide") ||
                u.contains("pixibay") || u.contains("earnvids") ->
                extractTdPacked(u, referer, serverName, cb)
            // v24.3: Google Drive (servidor "Drive Vip"): transform pura de URL.
            u.contains("drive.google.com") ->
                extractTdGoogleDrive(u, serverName, cb)
            else -> {
                try { loadExtractor(u, referer, subtitleCallback, cb) } catch (_: Exception) {}
                // v24.2: hosts del agregador sin rama propia (iplayerhls.com,
                // tioplayer.com, filemoon.sx, dhtpre.com) son players con JS
                // empaquetado: mismo tratamiento que la familia streamwish.
                if (links == 0) extractTdPacked(u, referer, serverName, cb)
                if (links == 0) extractTdFromPage(u, referer, serverName, cb)
            }
        }
        return links > 0
    }

    /**
     * v23.1: GET con manejo del challenge tipo modagamers. Patrón observado en
     * vivo: la primera visita a una URL devuelve 302 hacia un click de publicidad
     * y planta la cookie sid; repitiendo la MISMA URL con esa cookie el servidor
     * responde 200 (o una página con window.location.replace hacia el siguiente
     * paso). HTTP 429 = rate limit: esperar y reintentar.
     */
    private suspend fun tdGetWithChallenge(startUrl: String, referer: String?, maxSteps: Int = 5): String? {
        var current = startUrl
        repeat(maxSteps) {
            val resp = try {
                app.get(
                    current, referer = referer,
                    headers = mapOf("User-Agent" to USER_AGENT),
                    timeout = 20L, allowRedirects = false
                )
            } catch (_: Exception) {
                return null
            }
            when {
                resp.code in 300..399 -> {
                    // Redirect de publicidad: la cookie sid ya quedó en la sesión
                    // de NiceHttp; reintentar la MISMA URL.
                }
                resp.code == 429 -> kotlinx.coroutines.delay(2500)
                else -> {
                    val text = resp.text
                    val jsRedirect = Regex("window\\.location\\.replace\\('([^']+)'")
                        .find(text)?.groupValues?.get(1)
                    if (jsRedirect != null) {
                        current = jsRedirect
                    } else if (text.length > 1500) {
                        return text
                    }
                }
            }
        }
        return null
    }

    /** modagamers: resolver challenge y buscar m3u8/mp4 en el player final. */
    private suspend fun extractTdPackedFromChallenge(
        embedUrl: String, referer: String, serverName: String, callback: (ExtractorLink) -> Unit
    ): Boolean {
        val html = tdGetWithChallenge(embedUrl, referer) ?: return false
        return tdEmitFromPlayerScript(
            try { getAndUnpack(html) } catch (_: Exception) { html }, referer, serverName, callback
        )
    }

    /**
     * Fuentes de un script de player ya des-empaquetado. En VidHide el orden es
     * `links={"hls2":"https://.../master.m3u8"}` seguido de
     * `sources:[{file:links.hls2}]`: el `file:` NO es una cadena, así que la
     * fuente se toma del m3u8 directo.
     */
    private suspend fun tdEmitFromPlayerScript(
        unpacked: String, referer: String, serverName: String, callback: (ExtractorLink) -> Unit
    ): Boolean {
        var found = false
        Regex("""["']?hls["']?\s*:\s*\{[^}]*?["']?(?:url|file)["']?\s*:\s*["']([^"']+)["']""")
            .find(unpacked)?.let { m ->
                try { generateM3u8(serverName, m.groupValues[1], referer).forEach(callback); found = true } catch (_: Exception) {}
            }
        if (!found) {
            Regex("""["']file["']\s*:\s*["']([^"']+\.m3u8[^"']*)["']""").findAll(unpacked).forEach { m ->
                try { generateM3u8(serverName, m.groupValues[1], referer).forEach(callback); found = true } catch (_: Exception) {}
            }
        }
        if (!found) {
            Regex("""(https?://[^"'\s<>]+\.m3u8[^"'\s<>]*)""").findAll(unpacked).map { it.value }.distinct().forEach { cand ->
                try { generateM3u8(serverName, cand, referer).forEach(callback); found = true } catch (_: Exception) {}
            }
        }
        if (!found) {
            Regex("""["']?file["']?\s*:\s*["']([^"']+\.mp4[^"']*)["']""").findAll(unpacked).forEach { m ->
                if (CE.isJunkVideoUrl(m.groupValues[1])) return@forEach
                callback(newExtractorLink(source = serverName, name = serverName, url = m.groupValues[1]) {
                    this.referer = referer; this.quality = Qualities.Unknown.value
                })
                found = true
            }
        }
        return found
    }

    /** Dedupe de subs/videos de DM entre servers del episodio. */
    private val tdEmittedDmSubs = mutableSetOf<String>()
    private val tdEmittedDmVids = mutableSetOf<String>()

    private suspend fun extractTdDailymotion(
        embedUrl: String, referer: String, serverName: String,
        subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit
    ): Boolean {
        // v24.3: tambien geo.dailymotion.com/player.html?video=ID (variante
        // servida en algunos embeds del agregador, ya cubierta en SeriesDonghua)
        val videoId = Regex("dailymotion\\.com/(?:embed/)?video/([a-zA-Z0-9]+)|geo\\.dailymotion\\.com/player\\.html\\?video=([a-zA-Z0-9]+)")
            .find(embedUrl)?.let { it.groupValues[1].ifBlank { it.groupValues[2] } } ?: return false
        try { app.get(embedUrl, referer = referer, timeout = 15L) } catch (_: Exception) {}
        // v27: primero el extractor COMÚN (master completo con audio + dedupe).
        if (CE.extractDailymotion(
                "https://www.dailymotion.com/embed/video/$videoId",
                referer, serverName, TD_USER_AGENT, tdEmittedDmSubs, tdEmittedDmVids,
                subtitleCallback, callback
            )
        ) return true
        // v28: el unico respaldo que queda es el master HLS del metadata. Las
        // ramas de generateM3u8 (partia el master y perdía el audio) y de mp4
        // (solo casaban decoys) se eliminaron.
        return CE.extractDailymotionMaster(videoId, embedUrl, serverName, TD_USER_AGENT, callback)
    }

    /**
     * Extractor para players con JS ofuscado tipo packer
     * (streamwish/sblona/ahvsh/filelions/vgembed/vidhide): getAndUnpack y buscar
     * hls/file/m3u8/mp4.
     */
    private suspend fun extractTdPacked(
        embedUrl: String, referer: String, serverName: String, callback: (ExtractorLink) -> Unit
    ): Boolean {
        return try {
            val html = app.get(embedUrl, referer = referer,
                headers = mapOf("User-Agent" to USER_AGENT), timeout = 20L).text
            val unpacked = try { getAndUnpack(html) } catch (_: Exception) { html }
            tdEmitFromPlayerScript(unpacked, referer, serverName, callback)
        } catch (_: Exception) {
            false
        }
    }

    /** Último recurso: buscar m3u8/mp4 en la página del embed. */
    private suspend fun extractTdFromPage(
        playerUrl: String, referer: String, serverName: String, callback: (ExtractorLink) -> Unit
    ): Boolean {
        return try {
            val text = app.get(playerUrl, referer = referer,
                headers = mapOf("User-Agent" to USER_AGENT), timeout = 15L).text
            for (m in Regex("""(https?://[^"'\s<>]+\.m3u8[^"'\s<>]*)""").findAll(text)) {
                try { generateM3u8(serverName, m.value, playerUrl).forEach(callback); return true } catch (_: Exception) {}
            }
            for (m in Regex("""(https?://[^"'\s<>]+\.mp4[^"'\s<>]*)""").findAll(text)) {
                if (CE.isJunkVideoUrl(m.value)) continue
                callback(newExtractorLink(source = serverName, name = serverName, url = m.value) {
                    this.referer = playerUrl; this.quality = Qualities.Unknown.value
                })
                return true
            }
            false
        } catch (_: Exception) {
            false
        }
    }
}
