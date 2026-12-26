package com.donghuaworld

import android.content.Context
import android.util.Log
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.cloudstream3.utils.Qualities
import com.donghuaext.common.CommonExtractors as CE
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.json.JSONArray
import org.json.JSONObject

class DonghuaWorldProvider : MainAPI() {
    override var mainUrl = "https://donghuaworld.com"
    override var name = "DonghuaWorld"
    override var lang = "en"
    override val hasMainPage = true
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.Anime)

    companion object {
        private const val TAG = "DonghuaWorld"
        private const val PLAYER_BASE = "https://player.donghuaplanet.com"

        // v23: el sitio activo el challenge de Cloudflare ("Just a moment") y las
        // peticiones de OkHttp reciben 403. Se resuelve una vez en WebView y se
        // reutiliza la cookie cf_clearance; DEBE ser la misma UA que envian las
        // peticiones porque Cloudflare la vincula al emitir la cookie.
        private const val DWW_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/116.0.0.0 Safari/537.36"

        private const val DWW_PAGE_TTL_MS = 120_000L
        private const val DWW_IMAGE_TTL_MS = 10 * 60_000L
        private const val DWW_IMAGE_CACHE_MAX = 600

        /** Por debajo de esto el HTML es una pagina de error del WebView
         *  (net::ERR_NAME_NOT_RESOLVED devuelve ~50 chars), no contenido real. */
        private const val DWW_MIN_HTML = 200

        // v25: CS3 corta getMainPage a los 120s y el reto de Cloudflare tarda
        // ~2min en el WebView del emulador. Cache de paginas en disco (4h) para
        // que el home abra al instante en sesiones posteriores mientras un
        // prewarm en segundo plano la refresca.
        private const val DWW_DISK_TTL_MS = 4 * 60 * 60_000L
        private const val DWW_DISK_PAGE_MAX = 40
        private const val DWW_DISK_IMG_MAX_BYTES = 8_000_000L
        private const val DWW_DISK_IMG_SAVE_MIN_MS = 5_000L

        /** Regex to match episode numbers or ranges like "Episode 263" or "Episode 254-255" */
        private val EPISODE_NUM_REGEX = Regex("""Episode\s+(\d+(?:-\d+)?)""", RegexOption.IGNORE_CASE)

        /** Languages to include as subtitles (Spanish primary, English fallback) */
        private val SUBTITLE_LANGUAGES = setOf("Spanish", "English")

        /** Keywords that identify Spanish subtitle tracks (case-insensitive matching) */
        private val SPANISH_KEYWORDS = listOf("spanish", "español", "espanol", "espa\u00f1ol", "es-es", "es-419", "latino", "latam")

        /** Keywords that identify English subtitle tracks (case-insensitive matching) */
        private val ENGLISH_KEYWORDS = listOf("english", "eng", "en-us", "en-gb")

        /**
         * v11 (issue #29): sufijo de URL de episodio. Las cards del home apuntan
         * a `/xxx-episode-678-4k-multi-subtitles/`, y para casar con el widget
         * "Popular Series" (que lista fichas `/anime/<slug>/`) se recorta desde
         * `-episode-<N>` al final del slug.
         */
        private val EPISODE_SLUG_SUFFIX =
            Regex("""-episode-\d+(?:-\d+)?[^/]*$""", RegexOption.IGNORE_CASE)
    }

    // ==================== NOTAS DEL WIDGET "POPULAR SERIES" (v11) =================
    //
    // v11 (issue #29): el home y el listado /anime/?status=completed... traen el
    // widget `#wpop-items .serieslist.pop li` con 27 pares `a.series[href]` +
    // `div.numscore` (p.ej. https://donghuaworld.com/anime/renegade-immortal-xian-ni/
    // -> 9.5), verificado en vivo con curl y UA de escritorio. El documento ya
    // esta en memoria (dwwGet), asi que de ahi se saca la nota de las cards del
    // home SIN una sola peticion extra: cualquier request adicional podria
    // reabrir el reto de Cloudflare (WebView ~2 min) y reventar el home.

    /** URL de pagina -> mapa slug-nota indexado de su widget; emptyMap() = centinela. */
    private val dwwPopByPage = java.util.concurrent.ConcurrentHashMap<String, Map<String, Double>>()

    /** Acumulado de notas vistas: el widget solo publica las populares. */
    @Volatile
    private var dwwPopRatings: Map<String, Double> = emptyMap()

    /** Indexa UNA vez por documento el widget "Popular Series" y fusiona el mapa. */
    private fun rememberPopRatings(url: String, document: Document) {
        if (dwwPopByPage.containsKey(url)) return // ya parseado (centinela incluido)
        val map = HashMap<String, Double>()
        for (li in document.select("#wpop-items .serieslist.pop li, .serieslist.pop li")) {
            val href = li.selectFirst("a.series[href]")?.absUrl("href") ?: continue
            val score = li.selectFirst("div.numscore")?.text()?.trim()?.toDoubleOrNull()
                ?.takeIf { it > 0.0 } ?: continue
            val slug = dwwSeriesSlugOf(href)
            if (slug.isNotEmpty()) map[slug] = score
        }
        if (dwwPopByPage.size > 60) dwwPopByPage.clear()
        dwwPopByPage[url] = map
        if (map.isNotEmpty()) {
            dwwPopRatings = HashMap(dwwPopRatings).apply { putAll(map) }
        }
    }

    /** Slug de serie de una URL de ficha o de episodio (`-episode-N...` fuera). */
    private fun dwwSeriesSlugOf(url: String): String {
        val last = url.substringBefore('?').trimEnd('/').substringAfterLast('/')
        return EPISODE_SLUG_SUFFIX.replace(last, "")
    }

    /** Aplica la nota del widget a las cards; sin coincidencia quedan sin badge. */
    private fun withWidgetScores(items: List<SearchResponse>): List<SearchResponse> {
        val pop = dwwPopRatings
        if (pop.isEmpty()) return items
        for (sr in items) {
            val score = pop[dwwSeriesSlugOf(sr.url)]
            if (score != null) sr.score = Score.from10(score)
        }
        return items
    }

    // ==================== CLOUDFLARE (v23) + cache y puente de imagenes (v24) ====================

    /** Pagina ya resuelta: HTML sin challenge + (opcional) imagenes puenteadas. */
    private class DwwPage(val html: String)

    @Volatile
    private var dwwCookies: String? = null

    @Volatile
    private var dwwUaCache: String? = null

    @Volatile
    private var dwwLastImgSave: Long = 0L

    @Volatile
    private var dwwLastImgCollectAt: Long = 0L

    private val dwwScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + Dispatchers.IO
    )

    /** v16: la home y los posters vienen de la API JSON publica sin reto de
     *  Cloudflare; ya no hace falta prewarm ni puente de imagenes por WebView. */
    init {
        // Sin trabajo de arranque: getMainPage consulta /api/... directamente.
    }

    // FIX v24 (home lento): el home pide la MISMA url para 2 secciones (Latest
    // Release y Recommendation); sin cache se lanzaban 2 retos WebView completos
    // en paralelo y el home tardaba el doble. TTL corto + mutex para que la
    // segunda seccion reutilice el fetch de la primera.
    private val dwwPageCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, DwwPage>>()
    private val dwwPageMutex = kotlinx.coroutines.sync.Mutex()
    // v14: urls con un refresh en segundo plano en curso (stale-while-revalidate
    // del home). Evita lanzar un WebView por cada seccion que pide la misma url.
    private val dwwRefreshing = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    // FIX v24 (posters grises): Cloudflare tambien rechaza las peticiones de
    // imagen de la app (Coil/OkHttp, mismo fingerprint TLS que el resto). La
    // unica pila que pasa es el WebView, asi que en la misma sesion se descargan
    // las imagenes de las cards via fetch() del propio WebView (con
    // cf_clearance) y se guardan como data URI para los posters.
    private val dwwImageCache = java.util.LinkedHashMap<String, Pair<Long, String>>()

    private fun dwwCacheImages(images: Map<String, String>) {
        val now = System.currentTimeMillis()
        synchronized(dwwImageCache) {
            for ((k, v) in images) dwwImageCache[k] = now to v
            dwwImageCache.entries.removeAll { now - it.value.first > DWW_IMAGE_TTL_MS }
            while (dwwImageCache.size > DWW_IMAGE_CACHE_MAX) {
                val oldest = dwwImageCache.entries.minByOrNull { it.value.first } ?: break
                dwwImageCache.remove(oldest.key)
            }
        }
        // v25: persistir el puente para que los posters sobrevivan al reinicio.
        if (now - dwwLastImgSave > DWW_DISK_IMG_SAVE_MIN_MS) {
            dwwLastImgSave = now
            dwwScope.launch { dwwDiskSaveImages() }
        }
    }

    // ==================== CACHE EN DISCO (v25) ====================

    private fun dwwDiskDir(): java.io.File? = try {
        val d = java.io.File(dwwContext()?.filesDir, "dwwcache")
        if (!d.exists()) d.mkdirs()
        if (d.isDirectory) d else null
    } catch (_: Throwable) {
        null
    }

    private fun dwwPageFile(url: String): java.io.File? =
        dwwDiskDir()?.let { java.io.File(it, "p" + Integer.toHexString(url.hashCode()) + ".html") }

    private fun dwwDiskLoadPage(url: String, ttlMs: Long = DWW_DISK_TTL_MS): String? = try {
        val f = dwwPageFile(url) ?: return null
        if (!f.isFile) return null
        val raw = f.readText()
        val nl = raw.indexOf('\n')
        val ts = if (nl > 0) raw.substring(0, nl).toLongOrNull() ?: 0L else 0L
        if (System.currentTimeMillis() - ts >= ttlMs) return null
        // v32: un HTML vacio/de error guardado por un fallo anterior no es cache
        // valida; si se sirve, el episodio queda sin enlaces hasta que expire.
        val html = raw.substring(nl + 1)
        if (html.length <= DWW_MIN_HTML || isDwwChallenge(html)) null else html
    } catch (_: Throwable) {
        null
    }

    private fun dwwDiskSavePage(url: String, html: String) {
        dwwScope.launch {
            try {
                val f = dwwPageFile(url) ?: return@launch
                f.writeText(System.currentTimeMillis().toString() + "\n" + html)
                Log.i(TAG, "dwwDiskSavePage: ${f.name} bytes=${html.length}")
                val dir = dwwDiskDir() ?: return@launch
                val pages = dir.listFiles { n -> n.name.startsWith("p") && n.name.endsWith(".html") }
                if (pages != null && pages.size > DWW_DISK_PAGE_MAX) {
                    pages.sortedBy { it.lastModified() }
                        .take(pages.size - DWW_DISK_PAGE_MAX)
                        .forEach { it.delete() }
                }
            } catch (_: Throwable) {}
        }
    }

    private fun dwwDiskLoadImages() {
        try {
            val f = dwwDiskDir()?.let { java.io.File(it, "img.json") } ?: return
            if (!f.isFile) return
            val obj = org.json.JSONObject(f.readText())
            val m = LinkedHashMap<String, String>()
            for (k in obj.keys()) {
                val v = obj.optString(k)
                if (v.startsWith("data:image")) m[k] = v
            }
            if (m.isNotEmpty()) {
                dwwCacheImages(m)
                Log.i(TAG, "dwwDiskLoadImages: ${m.size} posters desde disco")
            }
        } catch (_: Throwable) {}
    }

    private suspend fun dwwDiskSaveImages() {
        try {
            val snapshot = synchronized(dwwImageCache) { LinkedHashMap(dwwImageCache) }
            val obj = org.json.JSONObject()
            var total = 0L
            for ((k, v) in snapshot.entries.sortedByDescending { it.value.first }) {
                val d = v.second
                if (d.isEmpty() || d.length > 300_000) continue
                if (total + d.length > DWW_DISK_IMG_MAX_BYTES) break
                obj.put(k, d)
                total += d.length
            }
            val f = dwwDiskDir()?.let { java.io.File(it, "img.json") } ?: return
            f.writeText(obj.toString())
            Log.i(TAG, "dwwDiskSaveImages: entries=${obj.length()} bytes=$total")
        } catch (_: Throwable) {}
    }

    /** URL de poster puenteada: data URI si la descargo el WebView, si no la original. */
    private fun dwwBridgeImg(url: String?): String {
        val u = url?.trim().orEmpty()
        if (u.isEmpty() || u.startsWith("data:")) return u
        return synchronized(dwwImageCache) { dwwImageCache[u]?.second } ?: u
    }

    /** UA real del WebView: si hardcodeamos otro Chrome, el fingerprint (sec-ch-ua)
     *  no coincide y Cloudflare manda el reto en bucle sin resolverlo nunca. */
    private fun dwwUserAgent(): String {
        val cached = dwwUaCache
        if (cached != null) return cached
        val ua = try {
            android.webkit.WebSettings.getDefaultUserAgent(dwwContext()!!)
        } catch (_: Throwable) {
            DWW_UA
        }
        dwwUaCache = ua
        return ua
    }

    private fun isDwwChallenge(text: String): Boolean =
        text.contains("Just a moment", ignoreCase = true) ||
            text.contains("Un momento…") ||
            text.contains("_cf_chl_opt")

    private fun dwwContext(): Context? = try {
        Class.forName("com.lagradost.api.ContextHelper_jvmKt")
            .declaredMethods.firstOrNull { it.name == "getContext" }?.invoke(null) as? Context
    } catch (_: Throwable) {
        try {
            val f = Class.forName("com.lagradost.cloudstream3.AcraApplication").getDeclaredField("context")
            f.isAccessible = true
            f.get(null) as? Context
        } catch (_: Throwable) {
            try {
                val m = Class.forName("android.app.ActivityThread").getDeclaredMethod("currentApplication")
                m.isAccessible = true
                m.invoke(null) as? Context
            } catch (_: Throwable) {
                null
            }
        }
    }

    /** JS que corre dentro del WebView: descarga las imagenes de las cards
     *  (mismo origen, cookies y fingerprint del navegador) y empuja cada una al
     *  puente __dwwSink (JavascriptInterface) apenas esta lista. El callback de
     *  evaluateJavascript se congela con WebViews sin adjuntar a la ventana
     *  (renderer suspendido), por eso los datos via por la interfaz JS->Java.
     *  Sin template literals ni arrow funcs para WebViews viejos. */
    private val DWW_IMAGE_JS = """
        (function() {
          var seen = {};
          var urls = [];
          var els = document.querySelectorAll('article img, .thumb img, .ts-post-image');
          for (var i = 0; i < els.length; i++) {
            var el = els[i];
            var s = el.getAttribute('data-src') || el.getAttribute('data-lazy-src') || el.currentSrc || el.src || '';
            if (s.indexOf('https://') === 0 && s.indexOf('/wp-content/uploads/') > 0 && !seen[s]) {
              seen[s] = 1; urls.push(s);
            }
          }
          urls = urls.slice(0, 90);
          var ka = 0;
          setInterval(function() { ka++; }, 1500);
          for (var j = 0; j < urls.length; j++) {
            (function(u) {
              fetch(u, { credentials: 'include' }).then(function(r) {
                if (!r.ok) return null;
                return r.blob();
              }).then(function(b) {
                if (!b || !b.size || b.size > 250000) return;
                return b.arrayBuffer().then(function(ab) {
                  var buf = new Uint8Array(ab);
                  var bin = '';
                  for (var i = 0; i < buf.length; i += 0x8000) {
                    bin += String.fromCharCode.apply(null, buf.subarray(i, i + 0x8000));
                  }
                  var d = 'data:' + (b.type || 'image/webp') + ';base64,' + btoa(bin);
                  try { window.__dwwSink.onImage(JSON.stringify({ u: u, d: d })); } catch (e2) {}
                });
              }).catch(function(e) {});
            })(urls[j]);
          }
        })()
    """.trimIndent()

    /** Carga url en un WebView (su Chromium pasa el fingerprint TLS/JS que Cloudflare
     *  le exige a OkHttp) y devuelve el HTML final ya sin challenge. Con
     *  collectImages ademas descarga en la MISMA sesion las imagenes de las cards
     *  y las deja en el cache-puente (Cloudflare rechaza las peticiones de
     *  imagen de la app). */
    private suspend fun dwwWebViewPage(url: String, collectImages: Boolean): DwwPage? =
        withContext(Dispatchers.Main) {
            val ctx = dwwContext()
            if (ctx == null) {
                Log.w(TAG, "dwwWebViewPage: sin Context, no se puede resolver el challenge")
                return@withContext null
            }
            suspendCancellableCoroutine { cont ->
                var webView: WebView? = null
                // v26: los postDelayed de un WebView sin adjuntar a ventana NUNCA
                // corren (View.postDelayed espera al attach) -> programar todo con
                // un Handler propio, que si funciona.
                val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
                var done = false
                var html: String? = null
                var imagesDone = false
                var imagesStartedAt = 0L
                var imgReceived = 0
                var lastImageAt = 0L
                val imgQueue = java.util.concurrent.ConcurrentLinkedQueue<String>()
                val imgSink = object : Any() {
                    @JavascriptInterface
                    fun onImage(json: String?) {
                        if (!json.isNullOrEmpty()) imgQueue.add(json)
                    }
                }
                val startedAt = android.os.SystemClock.elapsedRealtime()
                fun finish() {
                    if (done) return
                    done = true
                    mainHandler.removeCallbacksAndMessages(null)
                    try { webView?.stopLoading() } catch (_: Throwable) {}
                    try { webView?.destroy() } catch (_: Throwable) {}
                    val h = html
                    if (h != null) {
                        Log.i(TAG, "dwwWebViewPage: OK en ${android.os.SystemClock.elapsedRealtime() - startedAt}ms imgs=$imgReceived")
                        // v25: guardar aqui y no en dwwFetch -> si CS3 cancelo al
                        // llamador (tope de 120s del home) justo al resolver, el
                        // trabajo del WebView no se pierde y el prewarm lo reutiliza.
                        dwwPageCache[url] = System.currentTimeMillis() to DwwPage(h)
                        dwwDiskSavePage(url, h)
                    } else {
                        Log.w(TAG, "dwwWebViewPage: timeout/sin HTML limpio tras ${android.os.SystemClock.elapsedRealtime() - startedAt}ms")
                    }
                    if (cont.isActive) cont.resume(h?.let { DwwPage(it) }) {}
                }
                fun maybeFinish() {
                    if (html != null && (!collectImages || imagesDone)) finish()
                }
                fun unjson(s: String?): String? = try {
                    org.json.JSONTokener(s ?: "\"\"").nextValue() as? String
                } catch (_: Throwable) {
                    null
                }
                /** Watchdog del hilo principal: drena la cola del sink y termina la
                 *  fase de imagenes por quietud (8s sin llegar una nueva) o tope.
                 *  No depende de evaluateJavascript, cuyos callbacks se congelan. */
                fun imgWatchdog() {
                    if (done) return
                    val now = android.os.SystemClock.elapsedRealtime()
                    var fresh = 0
                    var s = imgQueue.poll()
                    while (s != null) {
                        try {
                            val obj = org.json.JSONTokener(s).nextValue() as? org.json.JSONObject
                            if (obj != null) {
                                val u = obj.optString("u")
                                val d = obj.optString("d")
                                if (u.isNotEmpty() && d.startsWith("data:image")) {
                                    dwwCacheImages(mapOf(u to d))
                                    fresh++
                                }
                            }
                        } catch (_: Throwable) {}
                        s = imgQueue.poll()
                    }
                    if (fresh > 0) {
                        imgReceived += fresh
                        lastImageAt = now
                    }
                    val inPhase = now - imagesStartedAt
                    val finished = (imgReceived > 0 && now - lastImageAt > 8000L) ||
                        (imgReceived == 0 && inPhase > 45_000L) || inPhase > 120_000L
                    if (finished) {
                        Log.i(TAG, "dwwWebViewPage: imagenes=$imgReceived en ${now - startedAt}ms")
                        if (imgReceived > 0) dwwLastImgCollectAt = System.currentTimeMillis()
                        imagesDone = true
                        maybeFinish()
                    } else {
                        mainHandler.postDelayed({ imgWatchdog() }, 2000L)
                    }
                }
                try {
                    CookieManager.getInstance().setAcceptCookie(true)
                    val wv = WebView(ctx)
                    webView = wv
                    wv.settings.javaScriptEnabled = true
                    wv.settings.domStorageEnabled = true
                    wv.settings.setSupportMultipleWindows(false)
                    wv.settings.javaScriptCanOpenWindowsAutomatically = false
                    try { wv.addJavascriptInterface(imgSink, "__dwwSink") } catch (_: Throwable) {}
                    var attempts = 0
                    var imagesStarted = false
                    fun checkPage(view: WebView) {
                        view.evaluateJavascript("document.documentElement.outerHTML") { htmlJson ->
                            val h = unjson(htmlJson)
                            if (!h.isNullOrBlank() && h.length > DWW_MIN_HTML && !isDwwChallenge(h)) {
                                val ck = CookieManager.getInstance().getCookie(mainUrl) ?: ""
                                if (ck.isNotBlank()) dwwCookies = ck
                                html = h
                                if (collectImages) {
                                    // Un solo arranque: onPageFinished puede dispararse
                                    // varias veces y un reinicio perderia lo recibido.
                                    if (!imagesStarted) {
                                        imagesStarted = true
                                        imagesStartedAt = android.os.SystemClock.elapsedRealtime()
                                        lastImageAt = imagesStartedAt
                                        view.evaluateJavascript(DWW_IMAGE_JS, null)
                                        mainHandler.postDelayed({ imgWatchdog() }, 2000L)
                                    }
                                } else {
                                    maybeFinish()
                                }
                            } else if (++attempts <= 30) {
                                // El reto (Just a moment / Un momento…) puede tardar ~70s en
                                // resolver solo; sondear el HTML en vez de fiarse del titulo
                                // (viene localizado).
                                mainHandler.postDelayed({ checkPage(view) }, 4000L)
                            } else {
                                finish()
                            }
                        }
                    }
                    wv.webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView, vurl: String) {
                            checkPage(view)
                        }
                    }
                    wv.loadUrl(url)
                    mainHandler.postDelayed({ finish() }, 150_000L)
                } catch (t: Throwable) {
                    Log.w(TAG, "dwwWebViewPage: ${t.message}")
                    finish()
                }
                cont.invokeOnCancellation { finish() }
            }
        }

    /** HTML (+ imagenes si se piden) de una pagina: cache TTL -> OkHttp rapido
     *  y, si el sitio exige el reto de Cloudflare (403 / "Just a moment"),
     *  WebView. El mutex evita que dos secciones del home lancen el mismo reto
     *  en paralelo. */
    private suspend fun dwwFetch(
        url: String,
        referer: String? = null,
        collectImages: Boolean = false,
        bypassCache: Boolean = false,
        allowStale: Boolean = false
    ): DwwPage {
        val now = System.currentTimeMillis()
        if (!bypassCache) {
            dwwPageCache[url]?.let { (ts, p) -> if (now - ts < DWW_PAGE_TTL_MS) return p }
            // v26: cache de disco FUERA del mutex -> si un load() de arranque
            // esta resolviendo el reto (~2min), el home igual abre al instante
            // desde disco sin esperar el mutex.
            dwwDiskLoadPage(url)?.let { html ->
                Log.i(TAG, "dwwFetch: cache disco para $url")
                val p = DwwPage(html)
                dwwPageCache[url] = System.currentTimeMillis() to p
                return p
            }
            // v14 (home lento): stale-while-revalidate. Si la cache de disco ya
            // expiro pero existe, el home la sirve AL INSTANTE y refresca en
            // segundo plano; nunca espera el reto de Cloudflare (~1-2min). Solo
            // se usa para el catalogo/home, no para load/loadLinks de episodios.
            if (allowStale) {
                dwwDiskLoadPage(url, ttlMs = Long.MAX_VALUE)?.let { html ->
                    Log.i(TAG, "dwwFetch: cache disco EXPIRADA servida al instante para $url (refresh en 2o plano)")
                    val p = DwwPage(html)
                    dwwPageCache[url] = System.currentTimeMillis() to p
                    if (dwwRefreshing.putIfAbsent(url, true) == null) {
                        dwwScope.launch {
                            try {
                                dwwFetch(url, referer, collectImages, bypassCache = true)
                            } catch (_: Throwable) {
                            } finally {
                                dwwRefreshing.remove(url)
                            }
                        }
                    }
                    return p
                }
            }
        }
        return dwwPageMutex.withLock {
            val t2 = System.currentTimeMillis()
            if (!bypassCache) {
                dwwPageCache[url]?.let { (ts, p) -> if (t2 - ts < DWW_PAGE_TTL_MS) return p }
                dwwDiskLoadPage(url)?.let { html ->
                    val p = DwwPage(html)
                    dwwPageCache[url] = System.currentTimeMillis() to p
                    return p
                }
            }
            fun headers(): Map<String, String> {
                val h = mutableMapOf("User-Agent" to dwwUserAgent())
                dwwCookies?.let { h["Cookie"] = it }
                return h
            }
            var page: DwwPage? = null
            var webViewWorthIt = true
            try {
                val resp = app.get(url, headers = headers(), referer = referer, timeout = 25L)
                if (resp.code != 403 && !isDwwChallenge(resp.text)) {
                    page = DwwPage(resp.text)
                }
            } catch (t: Throwable) {
                // Un host que no resuelve (Dark Server caido) nunca lo arregla el
                // WebView: sin este corte se quemaban ~2min por enlace pedido.
                val dns = t is java.net.UnknownHostException ||
                    (t.message ?: "").contains("Unable to resolve host", ignoreCase = true)
                if (dns) {
                    webViewWorthIt = false
                    Log.w(TAG, "dwwFetch: host sin resolver para $url (${t.message})")
                }
            }
            if (page == null && webViewWorthIt) {
                Log.i(TAG, "dwwFetch: challenge Cloudflare en $url -> WebView")
                page = dwwWebViewPage(url, collectImages)
            }
            // Nunca se cachea una pagina vacia: un fallo del WebView quedaba en
            // disco y durante todo el TTL el episodio volvia "enlaces no
            // encontrados" sin reintentar la red.
            page?.takeIf { it.html.length > DWW_MIN_HTML }?.let {
                dwwPageCache[url] = System.currentTimeMillis() to it
                dwwDiskSavePage(url, it.html)
            }
            page ?: DwwPage("")
        }
    }

    /** Document con baseUri=url para que abs:href resuelva bien. */
    private suspend fun dwwGet(
        url: String,
        referer: String? = null,
        collectImages: Boolean = false,
        allowStale: Boolean = false
    ): Document = Jsoup.parse(dwwFetch(url, referer, collectImages, allowStale = allowStale).html, url)

    // ==================== MAIN PAGE ====================
    // FIX 2026-08-11: Refactorizado para usar selectores CSS basados en clases en lugar
    // de matching por texto de heading. Mas robusto y menos propenso a romperse si el
    // sitio cambia el texto del heading (ej: "Series Update" → "Hot Series Update").
    //
    // Ademas, agrega la nueva seccion "Completed" que viene de la URL
    // /anime/?status=completed&sub=&order=latest (con paginacion via ?page=N).
    //
    // Estructura HTML del homepage (verificada con BS4):
    //   <div class="releases hothome"><h3>...Series Update...</h3></div>
    //   <div class="listupd popularslider">...<article>...</article>...</div>   ← Hot Series Update (5 articles)
    //   <div class="releases latesthome"><h3>Latest Release</h3></div>
    //   <div class="listupd normal">...<article>...</article>...</div>           ← Latest Release (~30 articles)
    //   <div class="releases"><h3>Recommendation</h3></div>
    //   <div class="series-gen">...<article>...</article>...</div>              ← Recommendation (25 articles)
    //
    // Para "Completed" (separada): GET /anime/?status=completed&sub=&order=latest
    //   <div class="listupd">...<article>...</article>...</div>                  ← 20 series articles
    //   Paginacion: ?page=N&status=completed&sub=&order=latest
    //
    // v22: se ELIMINA la seccion "Hot Series Update" (solicitado por el usuario);
    // permanecen Latest Release, Recommendation y Completed.

    // ==================== MAIN PAGE (v16: API JSON de la SPA) ====================
    //
    // v16 (2026-12): donghuaworld.com dejo de servir HTML SSR de WordPress; ahora
    // es una SPA (Vite) que consume una API JSON publica en el mismo origen
    // (/api/...), SIN reto de Cloudflare (verificado con curl con UA navegador y
    // UA okhttp). Las portadas /uploads/... tambien responden 200 a Coil/Dalvik.
    //
    // Rutas de la API usadas:
    //  - /api/series/latest-updates?page=N&type=3D|AI&limit=24 -> {data:[...], pagination}
    //  - /api/series/recommendations?count=6&per_genre=6        -> {genres:[{series:[...]}]}
    //  - /api/series?page=N&sort=latest&status=completed        -> {data:[...], pagination}
    //  - /api/search?q=...                                     -> [serie, ...]
    //  - /api/series/{slug}                                    -> ficha
    //  - /api/series/{slug}/episodes?sort=asc                   -> TODOS los episodios
    //  - /api/series/{slug}/episode/{num|slug}                  -> {series, episode, servers}

    override val mainPage = mainPageOf(
        "$mainUrl/##latest3d" to "Latest Updates 3DSeries",
        "$mainUrl/##latestai" to "Latest Updates AI Series",
        "$mainUrl/##recommendations" to "Recommendations",
        "$mainUrl/##completed" to "Completed"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        return try {
            when (request.data.substringAfter("##")) {
                "latest3d", "latestai" -> {
                    val type = if (request.data.endsWith("##latestai")) "AI" else "3D"
                    val root = dwwObj(dwwApi("/api/series/latest-updates?page=$page&type=$type&limit=24"))
                    val arr = root?.optJSONArray("data")
                    val items = mutableListOf<SearchResponse>()
                    val seen = HashSet<String>()
                    for (i in 0 until (arr?.length() ?: 0)) {
                        val o = arr?.optJSONObject(i) ?: continue
                        val card = dwwLatestCard(o) ?: continue
                        if (seen.add(card.url)) items.add(card)
                    }
                    val pag = root?.optJSONObject("pagination")
                    val hasNext = pag?.optBoolean("hasNext", false)
                        ?: (items.isNotEmpty() && items.size >= 24)
                    Log.i(TAG, "getMainPage ${request.name} p=$page -> ${items.size} cards hasNext=$hasNext")
                    newHomePageResponse(listOf(HomePageList(request.name, items)), hasNext = hasNext)
                }
                "recommendations" -> {
                    val items = if (page > 1) emptyList() else {
                        val root = dwwObj(dwwApi("/api/series/recommendations?count=6&per_genre=6"))
                        val genres = root?.optJSONArray("genres")
                        val out = mutableListOf<SearchResponse>()
                        val seen = HashSet<String>()
                        for (g in 0 until (genres?.length() ?: 0)) {
                            val series = genres?.optJSONObject(g)?.optJSONArray("series") ?: continue
                            for (i in 0 until series.length()) {
                                val card = dwwSeriesCard(series.optJSONObject(i) ?: continue) ?: continue
                                if (seen.add(card.url)) out.add(card)
                            }
                        }
                        out
                    }
                    Log.i(TAG, "getMainPage ${request.name} p=$page -> ${items.size} cards hasNext=false")
                    newHomePageResponse(listOf(HomePageList(request.name, items)), hasNext = false)
                }
                else -> {
                    // Completed (con paginacion del endpoint /api/series)
                    val root = dwwObj(dwwApi("/api/series?page=$page&sort=latest&status=completed"))
                    val arr = root?.optJSONArray("data")
                    val items = mutableListOf<SearchResponse>()
                    for (i in 0 until (arr?.length() ?: 0)) {
                        dwwSeriesCard(arr?.optJSONObject(i) ?: continue)?.let { items.add(it) }
                    }
                    val hasNext = root?.optJSONObject("pagination")?.optBoolean("hasNext", false)
                        ?: false
                    Log.i(TAG, "getMainPage Completed p=$page -> ${items.size} cards hasNext=$hasNext")
                    newHomePageResponse(listOf(HomePageList(request.name, items)), hasNext = hasNext)
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "getMainPage ${request.name} p=$page error: ${t.message}")
            newHomePageResponse(emptyList(), hasNext = false)
        }
    }

    private fun dwwEnc(s: String): String = java.net.URLEncoder.encode(s, "UTF-8")
    private fun dwwDec(s: String): String = try { java.net.URLDecoder.decode(s, "UTF-8") } catch (_: Exception) { s }

    private fun dwwAbsUrl(path: String?): String {
        val p = path?.trim().orEmpty()
        if (p.isEmpty()) return ""
        if (p.startsWith("http")) return p
        return "https://donghuaworld.com" + (if (p.startsWith("/")) p else "/$p")
    }

    /** GET JSON de la API publica. Devuelve null si no hay red o el status no es 2xx. */
    private suspend fun dwwApi(path: String): String? {
        return try {
            val url = if (path.startsWith("http")) path else "https://donghuaworld.com$path"
            val res = app.get(
                url,
                headers = mapOf("User-Agent" to DWW_UA, "Accept" to "application/json"),
                referer = "https://donghuaworld.com/",
                timeout = 30L
            )
            if (res.code in 200..299) res.text else {
                Log.w(TAG, "dwwApi $path -> HTTP ${res.code}")
                null
            }
        } catch (t: Throwable) {
            Log.w(TAG, "dwwApi $path fallo: ${t.message}")
            null
        }
    }

    private fun dwwObj(text: String?): JSONObject? =
        text?.takeIf { it.trimStart().startsWith("{") }?.let { runCatching { JSONObject(it) }.getOrNull() }

    private fun dwwArr(text: String?): JSONArray? =
        text?.takeIf { it.trimStart().startsWith("[") }?.let { runCatching { JSONArray(it) }.getOrNull() }

    /** Card de SERIE (Completed, Recommendations, busqueda, relacionadas): puntaje compacto. */
    private fun dwwSeriesCard(o: JSONObject): SearchResponse? {
        val slug = o.optString("slug").trim()
        val title = o.optString("title").trim()
        if (slug.isEmpty() || title.isEmpty()) return null
        val poster = dwwAbsUrl(o.optString("poster_url").ifBlank { o.optString("cover_url") })
        val rating = if (o.has("rating") && !o.isNull("rating")) o.optDouble("rating", 0.0) else 0.0
        val year = o.optInt("release_year", 0).takeIf { it > 0 }
        return newAnimeSearchResponse(title, "https://donghuaworld.com/series/${dwwEnc(slug)}") {
            this.posterUrl = poster
            year?.let { this.year = it }
            if (rating > 0.0) Score.from10(rating)?.let { this.score = it }
        }
    }

    /**
     * Card de LATEST UPDATES: etiqueta de episodio ("Subtitulado Ep. N") y URL de
     * SERIE (/series/<slug>) -> al tocarla abre la ficha/home de la serie, no un
     * reproductor suelto. Sin score para que el layout de episodio no pinte la
     * barra gigante de rating.
     */
    private fun dwwLatestCard(o: JSONObject): SearchResponse? {
        val slug = o.optString("series_slug").trim()
        val title = o.optString("series_title").trim()
        if (slug.isEmpty() || title.isEmpty()) return null
        val poster = dwwAbsUrl(o.optString("series_poster").ifBlank { o.optString("episode_thumbnail") })
        val epNum = o.optInt("episode_number", 0).takeIf { it > 0 }
        return newAnimeSearchResponse(title, "https://donghuaworld.com/series/${dwwEnc(slug)}") {
            this.posterUrl = poster
            addDubStatus(DubStatus.Subbed, epNum)
        }
    }

    /**
     * Parse a single article card into a SearchResponse.
     * FIX 2026-07-29: La home de donghuaworld.com lista URLs de EPISODIOS
     * (https://donghuaworld.com/martial-master-episode-678-...), no URLs de series.
     * Pasamos la URL de episodio tal cual a load(); load() la resuelve via
     * resolveSeriesUrlFromEpisode() leyendo el breadcrumb de la pagina de episodio.
     * Esto es 1 HTTP request extra pero es 100% confiable: el slug del episodio
     * a veces NO coincide con el slug de la serie (ej: "swallowed-star-warrior-of-the-galaxy"
     * → serie real "/anime/swallowed-the-universe-warrior-of-galaxy/").
     * La heuristica anterior (convertEpisodeUrlToSeriesUrl) producia 404 en esos casos.
     */
    private fun parseArticleCard(article: org.jsoup.nodes.Element): SearchResponse? {
        val linkEl = article.selectFirst("a[href]") ?: return null
        val episodeUrl = linkEl.attr("abs:href")
        if (episodeUrl.isEmpty()) return null

        val title = linkEl.attr("title").takeIf { it.isNotEmpty() }
            ?: linkEl.selectFirst(".eggtitle")?.text()?.trim()
            ?: linkEl.selectFirst("h2")?.text()?.trim()
            ?: return null

        val img = linkEl.selectFirst("img")?.let { imgEl ->
            imgEl.attr("data-src").takeIf { it.isNotEmpty() && !it.startsWith("data:") }
                ?: imgEl.attr("data-lazy-src").takeIf { it.isNotEmpty() && !it.startsWith("data:") }
                ?: imgEl.attr("src").takeIf { it.isNotEmpty() && !it.startsWith("data:") }
        } ?: ""

        // FIX: Extraer número de episodio del título o del badge
        val epNum = EPISODE_NUM_REGEX.find(title)?.groupValues?.get(1)?.let { numStr ->
            numStr.substringBefore("-").toIntOrNull()
        } ?: article.selectFirst(".epx")?.text()?.let { epText ->
            Regex("""Ep\s+(\d+)""", RegexOption.IGNORE_CASE).find(epText)?.destructured?.component1()?.toIntOrNull()
        }

        // Extraer nombre de serie limpio (sin "Episode X" ni indicadores de calidad)
        val cleanTitle = title.replace(Regex("""\s*Episode\s+\d+(?:-\d+)?[^|]*$""", RegexOption.IGNORE_CASE), "").trim()

        // Pasamos la URL de episodio; load() la resuelve via breadcrumb (ver resolveSeriesUrlFromEpisode)
        return newAnimeSearchResponse(cleanTitle, episodeUrl) {
            // v24: si el WebView puentéo la imagen (Cloudflare la bloquea para Coil),
            // servimos el data URI; si no, la URL original.
            this.posterUrl = dwwBridgeImg(img)
            addDubStatus(DubStatus.Subbed, epNum)
        }
    }

    /**
     * FIX 2026-07-28: Convierte una URL de episodio a su URL de serie.
     * Ej: /martial-master-episode-678-4k-multi-subtitles/ → /anime/martial-master/
     * Si la URL no contiene "-episode-" se devuelve tal cual (ya es URL de serie).
     */
    private fun convertEpisodeUrlToSeriesUrl(episodeUrl: String): String {
        return try {
            val uri = java.net.URI(episodeUrl)
            val path = uri.path ?: return episodeUrl
            // Extraer el slug: tomar el último segmento del path
            val segments = path.split("/").filter { it.isNotEmpty() }
            val slug = segments.lastOrNull() ?: return episodeUrl
            // Si no parece URL de episodio, devolver tal cual
            val lowerSlug = slug.lowercase()
            val epIdx = lowerSlug.indexOf("-episode-")
            if (epIdx < 0) return episodeUrl
            // Tomar todo antes de "-episode-" (case-insensitive, preservando el case original)
            val seriesSlug = slug.substring(0, epIdx)
            if (seriesSlug.isEmpty()) return episodeUrl
            // Construir URL canónica /anime/<seriesSlug>/
            val scheme = uri.scheme ?: "https"
            val host = uri.host ?: return episodeUrl
            "$scheme://$host/anime/$seriesSlug/"
        } catch (_: Exception) {
            episodeUrl
        }
    }

    // ==================== SEARCH ====================

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val arr = dwwArr(dwwApi("/api/search?q=${dwwEnc(q)}"))
        val items = mutableListOf<SearchResponse>()
        val seen = HashSet<String>()
        for (i in 0 until (arr?.length() ?: 0)) {
            val card = dwwSeriesCard(arr?.optJSONObject(i) ?: continue) ?: continue
            if (seen.add(card.url)) items.add(card)
        }
        Log.i(TAG, "search '$q' -> ${items.size} resultados")
        return items
    }

    // ==================== DETAIL ====================

    override suspend fun load(url: String): LoadResponse {
        // URLs nuestras: https://donghuaworld.com/series/<slugEnc> (ficha)
        // y https://donghuaworld.com/series/<slugEnc>/<epSlugEnc> (episodio).
        // Tambien toleramos las rutas publicas /series/<slug>/episode-<N> o /watch/<slug>.
        val segs = try {
            java.net.URI(url).path.split("/").filter { it.isNotBlank() }
        } catch (_: Exception) { emptyList() }
        val sIdx = segs.indexOf("series")
        val wIdx = segs.indexOf("watch")
        val slugRaw: String
        var epKey: String? = null
        when {
            sIdx >= 0 && segs.size > sIdx + 1 -> {
                slugRaw = segs[sIdx + 1]
                if (segs.size > sIdx + 2) epKey = segs[sIdx + 2].removePrefix("episode-")
            }
            wIdx >= 0 && segs.size > wIdx + 1 -> {
                // /watch/<seriesSlug>-episode-<num o slug>
                val ws = segs[wIdx + 1]
                val idx = ws.indexOf("-episode-")
                slugRaw = if (idx > 0) ws.substring(0, idx) else ws
                if (idx > 0) epKey = ws.substring(idx + "-episode-".length)
            }
            segs.size == 2 -> slugRaw = segs[1]
            else -> throw ErrorLoadingException("URL de serie no reconocida: $url")
        }
        val slug = dwwDec(slugRaw)
        if (epKey != null) epKey = dwwDec(epKey!!)

        var detail = dwwObj(dwwApi("/api/series/${dwwEnc(slug)}"))
        if (detail == null && epKey != null) {
            detail = dwwObj(dwwApi("/api/series/${dwwEnc(slug)}/episode/${dwwEnc(epKey)}"))
                ?.optJSONObject("series")
        }
        val info = detail ?: throw ErrorLoadingException("Serie no encontrada: $slug")
        val realSlug = info.optString("slug").ifBlank { slug }
        val title = info.optString("title").ifBlank { realSlug }

        val rawSyn = info.optString("synopsis").trim()
        val plot = if (rawSyn.lines().size > 1 && rawSyn.substringBefore('\n').trim() == title) {
            rawSyn.substringAfter('\n').trim()
        } else rawSyn

        val genresArr = info.optJSONArray("genres")
        val genres = (0 until (genresArr?.length() ?: 0)).mapNotNull {
            genresArr?.optJSONObject(it)?.optString("name")?.trim()?.ifBlank { null }
        }
        val showStatus = when (info.optString("release_status")) {
            "Ongoing" -> ShowStatus.Ongoing
            "Completed" -> ShowStatus.Completed
            else -> null
        }
        val year = info.optInt("release_year", 0).takeIf { it > 0 }
        val rating = if (info.has("rating") && !info.isNull("rating")) info.optDouble("rating", 0.0) else 0.0
        val durationMin = parseDwwDuration(info.optString("duration"))

        // Episodios: ?sort=asc sin rango devuelve la lista COMPLETA (con rango
        // rangeStart/rangeEnd el API filtra por numero de episodio y series que
        // empiezan en 113 devolvian 0).
        val epRoot = dwwObj(dwwApi("/api/series/${dwwEnc(realSlug)}/episodes?sort=asc"))
        val epArr = epRoot?.optJSONArray("episodes")
        val episodes = ArrayList<Episode>()
        val seenUrls = HashSet<String>()
        for (i in 0 until (epArr?.length() ?: 0)) {
            val e = epArr?.optJSONObject(i) ?: continue
            val epNum = e.optInt("episode_number", 0)
            val epSlug = e.optString("slug").trim()
            if (epSlug.isEmpty()) continue
            val epUrl = "https://donghuaworld.com/series/${dwwEnc(realSlug)}/${dwwEnc(epSlug)}"
            if (!seenUrls.add(epUrl)) continue
            val rawTitle = e.optString("title").trim()
            val range = Regex("""(?i)\bEpisode\s*(\d+)\s*-\s*(\d+)""").find(rawTitle)
            episodes.add(newEpisode(epUrl) {
                this.episode = epNum.takeIf { it > 0 }
                // Compilados ("Episode 1-50 Multi-Subtitles"): mostramos el rango
                // "Episodio 1-50" en vez de solo "Episodio 1", como en la web.
                if (range != null) {
                    this.name = "Episodio ${range.groupValues[1]}-${range.groupValues[2]}"
                }
            })
        }
        episodes.sortBy { it.episode ?: 0 }

        val recArr = info.optJSONArray("relatedSeries")
        val recs = ArrayList<SearchResponse>()
        for (i in 0 until (recArr?.length() ?: 0)) {
            dwwSeriesCard(recArr?.optJSONObject(i) ?: continue)?.let { recs.add(it) }
        }

        Log.i(TAG, "load $url -> serie '$title' ($realSlug), ${episodes.size} episodios")
        return newAnimeLoadResponse(title, "https://donghuaworld.com/series/${dwwEnc(realSlug)}", TvType.Anime) {
            this.posterUrl = dwwAbsUrl(info.optString("poster_url").ifBlank { info.optString("cover_url") })
            this.plot = plot
            this.tags = genres
            this.showStatus = showStatus
            this.year = year
            if (rating > 0.0) Score.from10(rating)?.let { this.score = it }
            if (durationMin != null && durationMin > 0) this.duration = durationMin
            addEpisodes(DubStatus.Subbed, episodes)
            if (recs.isNotEmpty()) this.recommendations = recs
        }
    }

    /**
     * v22: convierte "7 min. per. ep", "24 Min. Per Ep." a minutos.
     * Devuelve null si no es parseable (ej: texto vacío).
     */
    private fun parseDwwDuration(text: String): Int? {
        val t = text.trim()
        Regex("""(\d+)\s*(?:h|hr|hour)""", RegexOption.IGNORE_CASE).find(t)?.destructured?.component1()?.toIntOrNull()
            ?.let { hours ->
                val mins = Regex("""(\d+)\s*min""", RegexOption.IGNORE_CASE).find(t)?.destructured?.component1()?.toIntOrNull() ?: 0
                return hours * 60 + mins
            }
        return Regex("""(\d+)\s*min""", RegexOption.IGNORE_CASE).find(t)?.destructured?.component1()?.toIntOrNull()
    }

    /** v22.2: normaliza un slug/título para comparar bases. */
    private fun dwwNormalize(t: String): String = java.text.Normalizer.normalize(t.lowercase(), java.text.Normalizer.Form.NFD)
        .replace(Regex("\\p{Mn}+"), "")
        .replace(Regex("[^a-z0-9]+"), " ").trim()

    /**
     * v22.2: recomendaciones con la NOTA del usuario:
     * 1) Otras temporadas del mismo nombre (misma base de slug, p.ej.
     *    "jade-dynasty-season-4" -> base "jade-dynasty") usando el buscador ?s=;
     * 2) El resto: "Recommended Series" de la ficha + resultados del buscador,
     *    en orden aleatorio. Máximo 10 resultados.
     */
    private suspend fun extractDwwRecommendations(
        document: org.jsoup.nodes.Document,
        seriesUrl: String,
        seriesTitle: String
    ): List<SearchResponse> {
        val all = ArrayList<SearchResponse>()
        val seen = HashSet<String>()
        seen.add(seriesUrl)

        // Base del slug: /anime/jade-dynasty-season-4/ -> "jade-dynasty"
        val selfSlug = seriesUrl.trimEnd('/').substringAfterLast("/")
        val baseSlug = selfSlug
            .replace(Regex("-season-\\d+$"), "")
            .replace(Regex("-\\d+$"), "")
        val norm = dwwNormalize(seriesTitle)
        val baseNorm = Regex("\\s+(?:season\\s+)?\\d+$").replace(norm, "").trim()

        // 1) Temporadas del mismo nombre vía buscador
        val candidatePool = ArrayList<SearchResponse>()
        if (baseSlug.isNotBlank() && baseSlug != selfSlug) {
            try {
                val q = java.net.URLEncoder.encode(baseSlug.replace("-", " "), "UTF-8")
                val searchDoc = dwwGet("$mainUrl/?s=$q")
                data class SeasonCandidate(val url: String, val response: SearchResponse, val seasonNum: Int)
                val seasons = ArrayList<SeasonCandidate>()
                searchDoc.select("article").forEach { art ->
                    val parsed = parseArticleCard(art) ?: return@forEach
                    val slug = parsed.url.trimEnd('/').substringAfterLast("/")
                    if (slug in seen || !slug.startsWith(baseSlug)) return@forEach
                    seen.add(slug)
                    val num = Regex("(?:-season)?-(\\d+)$").find(slug)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                    seasons.add(SeasonCandidate(slug, parsed, num))
                }
                seasons.sortedBy { it.seasonNum }.forEach { all.add(it.response) }
            } catch (_: Exception) {}
        }

        // 2) "Recommended Series" de la ficha (fuente de similares)
        val recommendedAnchor = document.select("h2, h3, .releases h3").firstOrNull {
            it.text().contains("Recommended", ignoreCase = true)
        }
        if (recommendedAnchor != null) {
            var container: org.jsoup.nodes.Element? = recommendedAnchor.parent()
            while (container != null && container.select("article").isEmpty()) {
                container = container.nextElementSibling()
            }
            container?.select("article")?.forEach { art ->
                val parsed = parseArticleCard(art) ?: return@forEach
                val key = parsed.url.trimEnd('/').substringAfterLast("/")
                if (key in seen) return@forEach
                seen.add(key)
                candidatePool.add(parsed)
            }
        }

        // 3) Si faltan, completar con resultados del buscador que no sean temporadas
        if (candidatePool.size < 16 && baseSlug.isNotBlank()) {
            try {
                val q = java.net.URLEncoder.encode(
                    (baseNorm.ifBlank { baseSlug.replace("-", " ") }).take(60), "UTF-8"
                )
                val searchDoc = dwwGet("$mainUrl/?s=$q")
                searchDoc.select("article").forEach { art ->
                    if (candidatePool.size >= 60) return@forEach
                    val parsed = parseArticleCard(art) ?: return@forEach
                    val slug = parsed.url.trimEnd('/').substringAfterLast("/")
                    if (slug in seen) return@forEach
                    seen.add(slug)
                    candidatePool.add(parsed)
                }
            } catch (_: Exception) {}
        }
        // v22.6: "Recommended Series" + buscador suelen dar < 16 => rellenar con una
        // página ALEATORIA del catálogo paginado /anime/page/N/ (misma mecánica que
        // DonghuaLife usa con /donghuas?page=N). Así las recomendaciones varían cada vez.
        if (candidatePool.size < 16) {
            try {
                val catDoc = dwwGet("$mainUrl/anime/")
                val lastPage = catDoc.select("a[href*=/anime/page/]")
                    .mapNotNull {
                        Regex("""/anime/page/(\d+)/""").find(it.attr("href"))
                            ?.groupValues?.get(1)?.toIntOrNull()
                    }
                    .maxOrNull() ?: 0
                val top = if (lastPage >= 2) minOf(lastPage, 80) else 30
                val rnd = java.util.Random()
                for (attempt in 1..3) {
                    if (candidatePool.size >= 16) break
                    val p = 2 + rnd.nextInt(maxOf(1, top - 1))
                    val pageDoc = dwwGet("$mainUrl/anime/page/$p/")
                    pageDoc.select("article").forEach { art ->
                        if (candidatePool.size >= 16) return@forEach
                        val parsed = parseArticleCard(art) ?: return@forEach
                        val slug = parsed.url.trimEnd('/').substringAfterLast("/")
                        if (slug in seen) return@forEach
                        seen.add(slug)
                        candidatePool.add(parsed)
                    }
                }
            } catch (_: Exception) {}
        }
        candidatePool.shuffle()
        all.addAll(candidatePool)
        return all.take(16)
    }

    /**
     * Given an episode page URL, load it and extract the series URL from the breadcrumb.
     * FIX 2026-07-28: Excluir URLs de filtro como /anime/?status=ongoing que aparecen
     * antes que la URL de la serie en el HTML. Solo aceptar URLs /anime/<slug>/.
     */
    private suspend fun resolveSeriesUrlFromEpisode(episodeUrl: String): String {
        return try {
            val epDoc = dwwGet(episodeUrl)
            // Buscar specifically /anime/<slug>/ (con path, no query string)
            epDoc.select("a[href*=/anime/]").firstOrNull { el ->
                val href = el.attr("abs:href")
                // Debe ser /anime/<slug>/, NO /anime/?status=... ni /anime/#...
                href.contains(Regex("""/anime/[a-z0-9][a-z0-9-]*/""", RegexOption.IGNORE_CASE))
            }?.attr("abs:href")?.takeIf { it.isNotEmpty() }
                ?: epDoc.select(".ts-breadcrumb a, .breadcrumb a, .breadcrumbs a").firstOrNull {
                    it.attr("abs:href").contains(Regex("""/anime/[a-z0-9][a-z0-9-]*/""", RegexOption.IGNORE_CASE))
                }?.attr("abs:href")
                ?: episodeUrl
        } catch (_: Exception) {
            episodeUrl
        }
    }

    /**
     * Extract episode number from text like "Episode 263" or "Episode 254-255".
     * FIX 2026-07-29: Para textos como "678 (4K)" o "2 (4K)" (sin "Episode"),
     * el fallback de digitos ahora toma el PRIMER match (no el ultimo).
     * Antes: "2 (4K)" → lastOrNull = "4" → epNum=4 (todos los episodios quedaban
     * con numero 4, CloudStream los deduplicaba y solo mostraba 1).
     * Ahora: "2 (4K)" → firstOrNull = "2" → epNum=2.
     *
     * FIX 2026-08-11: Soporte para "Part X" en movies.
     * Series como "Perfect World Movie - Ninefold The Burning Sky" tienen episodios
     * con .epl-num="Movie (4K)" y .epl-title="Perfect World Movie - ... Part 2 Movie (4K)".
     * El regex de "Episode" no hace match, y el fallback de digitos tomaría "4" (de "4K").
     * Ahora: priorizamos "Part X" antes del fallback de digitos, y eliminamos "4K"/"8K"
     * del texto antes de buscar digitos para evitar falsos positivos.
     */
    private fun extractEpisodeNumber(text: String): Int? {
        // 1. "Episode X" o "Episode X-Y"
        EPISODE_NUM_REGEX.find(text)?.groupValues?.get(1)?.let { numStr ->
            return numStr.substringBefore("-").toIntOrNull()
        }
        // 2. "Part X" (para movies divididos en partes)
        Regex("""Part\s+(\d+)""", RegexOption.IGNORE_CASE).find(text)?.groupValues?.get(1)?.let { partStr ->
            return partStr.toIntOrNull()
        }
        // 3. Fallback: primer digito, PERO primero eliminamos "4K"/"8K"/"2K" para evitar
        //    falsos positivos en textos como "Movie (4K)" → sin este paso, devolvería 4.
        val cleanedText = text.replace(Regex("""\d+[Kk]"""), "")
        return Regex("""(\d+)""").findAll(cleanedText).firstOrNull()?.groupValues?.get(1)?.toIntOrNull()
    }

    /**
     * Get image src, handling lazy loading (data-src attribute).
     * FIX: Priorizar data-src sobre src (que puede ser placeholder base64)
     */
    private fun getImgSrc(imgEl: org.jsoup.nodes.Element): String {
        val dataSrc = imgEl.attr("data-src").trim()
        if (dataSrc.isNotEmpty() && !dataSrc.startsWith("data:")) return dataSrc
        return imgEl.attr("src").trim()
    }

    // ==================== VIDEO EXTRACTION ====================

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        var links = 0
        val cb: (ExtractorLink) -> Unit = { links++; callback(it) }
        dwEmittedDmVids.clear()
        dwEmittedDmSubs.clear()

        val segs = try {
            java.net.URI(data).path.split("/").filter { it.isNotBlank() }
        } catch (_: Exception) { emptyList() }
        val sIdx = segs.indexOf("series")
        var seriesSlug = ""
        var epKey = ""
        if (sIdx >= 0 && segs.size > sIdx + 1) {
            seriesSlug = dwwDec(segs[sIdx + 1])
            if (segs.size > sIdx + 2) epKey = dwwDec(segs[sIdx + 2].removePrefix("episode-"))
        } else {
            // Respaldo: URL publica tipo /<serie>-episode-<N> o /watch/...
            val wIdx = segs.indexOf("watch")
            if (wIdx >= 0 && segs.size > wIdx + 1) {
                val ws = segs[wIdx + 1]
                val idx = ws.indexOf("-episode-")
                if (idx > 0) { seriesSlug = ws.substring(0, idx); epKey = ws.substring(idx + 9) }
            }
        }
        if (seriesSlug.isEmpty() || epKey.isEmpty()) {
            Log.w(TAG, "loadLinks: URL sin serie/episodio reconocible: $data")
            return false
        }

        var servers = dwwObj(dwwApi("/api/series/${dwwEnc(seriesSlug)}/episode/${dwwEnc(epKey)}"))?.optJSONArray("servers")
        if (servers == null || servers.length() == 0) {
            val stripped = epKey.removePrefix("episode-")
            if (stripped != epKey) {
                servers = dwwObj(dwwApi("/api/series/${dwwEnc(seriesSlug)}/episode/${dwwEnc(stripped)}"))?.optJSONArray("servers")
            }
        }
        Log.i(TAG, "loadLinks $data -> serie=$seriesSlug ep=$epKey servers=${servers?.length() ?: 0}")

        val seenDark = HashSet<String>()
        for (i in 0 until (servers?.length() ?: 0)) {
            val s = servers?.optJSONObject(i) ?: continue
            val serverName = s.optString("server_name").trim()
            val embed = s.optString("embed_url").trim()
            val m = Regex("""src=["']([^"']+)["']""", RegexOption.IGNORE_CASE).find(embed)
            val src = (m?.groupValues?.get(1) ?: embed.takeIf { it.startsWith("http") }).orEmpty().trim()
            if (src.isEmpty()) continue
            Log.d(TAG, "loadLinks server '$serverName' -> $src")

            when {
                src.contains("dailymotion", ignoreCase = true) -> {
                    extractDailymotion(src, subtitleCallback, cb)
                }
                src.contains("playi.donghuaworld", ignoreCase = true) ||
                    src.contains("playing.donghuaworld", ignoreCase = true) ||
                    src.contains("donghuaplanet.com", ignoreCase = true) ||
                    serverName.contains("Dark", ignoreCase = true) -> {
                    if (seenDark.add(src)) extractDarkServer(src, subtitleCallback, cb)
                }
                src.contains("donghuaplanet.cloud", ignoreCase = true) ||
                    src.contains("abyssplayer", ignoreCase = true) -> {
                    // Light Server es un wrapper de Abyss: su worker de streams
                    // directos (/api/play/<id>) responde "no_streams_found" en los
                    // videos probados y el embed Abyss cifra los segmentos con su
                    // propio player. No se emiten URLs rotas; DM y Dark cubren.
                    Log.i(TAG, "loadLinks: Light Server (Abyss) omitido sin streams directos: $src")
                }
                else -> {
                    // Servidor desconocido: intentar Dailymotion/Rumble si encaja.
                    Log.i(TAG, "loadLinks: servidor no soportado '$serverName' ($src)")
                }
            }
        }

        Log.i(TAG, "loadLinks $data -> $links enlaces emitidos")
        return links > 0
    }

    /**
     * Extract video and subtitles from the Dark Server.
     *
     * v13: el Dark Server actual es `playi.donghuaworld.com/<id>` y su HTML es un
     * shell de JW Player SIN `sources`/`tracks` inline: los pide en runtime a un
     * relay JSON. Antes solo se parseaba el formato viejo (player.donghuaplanet.com),
     * asi que el episodio emitia 0 enlaces de Dark Server y en la app unicamente
     * aparecia "Eng-Sub Player" (DM) con 480p/288p aunque la web tuviera 1080p.
     */
    private suspend fun extractDarkServer(
        playerUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            var local = 0
            val lcb: (ExtractorLink) -> Unit = { local++; callback(it) }
            // v13: el shell del player es pequeno y barato; NUNCA se sirve desde
            // la cache de disco (bypassCache=true solo en lectura, y dwwFetch
            // consulta primero por HTTP directo antes de pensar en WebView).
            val playerHtml = dwwFetch(playerUrl, referer = "$mainUrl/", bypassCache = true).html
            Log.d(TAG, "extractDarkServer: got ${playerHtml.length} chars de $playerUrl")

            val referer = (Regex("""^https?://[^/]+""").find(playerUrl)?.value ?: PLAYER_BASE) + "/"

            // === Ruta principal: relay JSON (Auto + 360/480/720/1080 + subs) ===
            val relayLinks = extractRelaySources(playerUrl, playerHtml, referer, subtitleCallback, lcb)
            if (relayLinks > 0) {
                Log.i(TAG, "extractDarkServer: relay JSON -> $relayLinks enlaces")
                return
            }

            // === Ruta legacy: sources/tracks inline en el HTML del player ===
            extractAndParseTracks(playerHtml, subtitleCallback)
            extractAndParseSources(playerHtml, referer, lcb)
            if (local > 0) return

            // === Respaldo final: Rumble directo por ID del shell (los shells .in
            // declaran un relay playin.donghuaworld.in que ya no resuelve DNS) ===
            val rumbleId = Regex("""\bID\s*=\s*"([^"]+)"""").find(playerHtml)?.groupValues?.get(1)?.trim().orEmpty()
            if (rumbleId.isNotEmpty()) {
                val ok = CE.extractRumble("https://rumble.com/embed/$rumbleId/", referer, "Dark Server", null, lcb)
                Log.i(TAG, "extractDarkServer: fallback Rumble $rumbleId -> ok=$ok, links=$local")
            }

        } catch (e: Exception) {
            Log.w(TAG, "extractDarkServer failed for $playerUrl: ${e.message}")
        }
    }

    /**
     * v13: fuentes del Dark Server nuevo via relay JSON.
     *
     * El shell del player declara en su propio HTML:
     *   var RELAY = "https:\/\/playing.donghuaworld.com\/";
     *   var ID = "v7gag2e";
     * y hace `fetch(RELAY + "?json=1&id=" + ID)`. La respuesta trae:
     *   data.ua.hls.auto  -> master HLS (Auto)
     *   data.ua.tar.<h>   -> HLS por calidad (.tar?r_file=chunklist.m3u8)
     *   data.ua.mp4.<h>   -> mp4 progresivos (si el video los tiene)
     *   data.cc.<lang>    -> VTT de subtitulos (incluye es/en)
     * `data.u` es el respaldo con una sola fuente por grupo.
     *
     * IMPORTANTE: el relay responde 403 "forbidden" sin el header `Origin` del
     * player (verificado con curl: con Origin 200, sin el 403; el Referer solo
     * NO basta). `timeline` (tira de preview 180p) y `audio` (AAC) se ignoran:
     * no son video reproducible.
     *
     * Devuelve el numero de enlaces emitidos (0 = usar la ruta legacy).
     */
    private suspend fun extractRelaySources(
        playerUrl: String,
        html: String,
        referer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Int {
        val relay = Regex("""RELAY\s*=\s*"([^"]+)"""").find(html)?.groupValues?.get(1)
            ?.replace("\\/", "/")?.trim().orEmpty()
        val id = Regex("""\bID\s*=\s*"([^"]+)"""").find(html)?.groupValues?.get(1)
            ?.replace("\\/", "/")?.trim().orEmpty()
        if (relay.isEmpty() || id.isEmpty()) {
            Log.w(TAG, "extractRelaySources: sin RELAY/ID en el shell (relay='${relay.take(40)}' id='$id')")
            return 0
        }
        val origin = Regex("""^https?://[^/]+""").find(playerUrl)?.value ?: return 0
        // El shell .in apunta a playin.donghuaworld.in (sin DNS); el relay .com
        // sirve los IDs de ambos dominios (verificado con curl: 200 ok=true).
        val bases = linkedSetOf(relay, "https://playing.donghuaworld.com/")
        var root: JSONObject? = null
        for (base in bases) {
            val api = base + (if (base.contains('?')) "&" else "?") +
                "json=1&id=" + java.net.URLEncoder.encode(id, "UTF-8")
            val text = try {
                app.get(
                    api,
                    referer = playerUrl,
                    headers = mapOf(
                        "User-Agent" to dwwUserAgent(),
                        "Origin" to origin,
                        "Accept" to "*/*"
                    ),
                    timeout = 20L
                ).text
            } catch (t: Throwable) {
                Log.w(TAG, "extractRelaySources: fallo $api (${t.message})")
                continue
            }
            val parsed = try { JSONObject(text) } catch (_: Exception) { null }
            if (parsed != null && parsed.optBoolean("ok", false) && parsed.optJSONObject("data") != null) {
                root = parsed
                break
            }
            Log.w(TAG, "extractRelaySources: respuesta no valida de $base (${text.take(80)})")
        }
        val okRoot = root ?: return 0
        val data = okRoot.optJSONObject("data") ?: return 0
        val ua = data.optJSONObject("ua") ?: data.optJSONObject("u")
        if (ua == null) {
            Log.w(TAG, "extractRelaySources: data sin ua/u (keys=${data.keys().asSequence().toList()})")
            return 0
        }

        var emitted = 0
        val seenUrls = HashSet<String>()
        // Mismo orden que el player de la web: hls (Auto), mp4, tar.
        for (group in listOf("hls", "mp4", "tar")) {
            val node = ua.opt(group) ?: continue
            if (node !is JSONObject) continue
            // {url:...} (forma `u`) o {"auto":{...}} / {"360":{...},...} (forma `ua`)
            val entries: List<Pair<String, JSONObject>> =
                if (node.has("url")) listOf("" to node)
                else node.keys().asSequence().mapNotNull { k ->
                    (node.opt(k) as? JSONObject)?.let { k to it }
                }.toList()

            for ((key, obj) in entries) {
                val url = obj.optString("url").replace("\\/", "/").trim()
                if (url.isEmpty() || !seenUrls.add(url)) continue
                val h = obj.optJSONObject("meta")?.optInt("h", 0) ?: 0
                val isAuto = h <= 0 && (key.equals("auto", ignoreCase = true) || group == "hls")
                val label = when {
                    h > 0 -> "${h}p"
                    isAuto -> "Auto"
                    key.isNotBlank() -> key
                    else -> "MP4"
                }
                // Los .tar?r_file=chunklist.m3u8 NO son mp4: son HLS. Marcarlos
                // VIDEO daba "parsing_container_unsupported(3003)".
                val isHls = group == "hls" || group == "tar" ||
                    url.contains("r_file=") || url.contains("chunklist.m3u8") ||
                    url.substringBefore('?').endsWith(".m3u8", ignoreCase = true)
                val quality = when {
                    h > 0 -> parseQualityFromLabel("${h}p")
                    isAuto -> Qualities.Unknown.value
                    else -> parseQualityFromLabel(label)
                }
                Log.d(TAG, "extractRelaySources: $group/$label -> $url")
                callback(
                    newExtractorLink(
                        source = "Dark Server",
                        name = "Dark Server ($label)",
                        url = url,
                        type = if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                    ) {
                        this.referer = referer
                        this.quality = quality
                    }
                )
                emitted++
            }
        }

        // === Subtitulos del relay (data.cc) ===
        val cc = data.optJSONObject("cc")
        if (cc != null) {
            val seenSubs = HashSet<String>()
            for (k in cc.keys()) {
                val v = cc.optJSONObject(k) ?: continue
                // El JS del player reescribe este host al CDN real de Rumble.
                val path = v.optString("path").replace("\\/", "/")
                    .replace("1a-1791.com", "hugh.cdn.rumble.cloud").trim()
                if (path.isEmpty() || !seenSubs.add(path)) continue
                val lang = normalizeSubtitleLanguage(v.optString("language").ifBlank { k }) ?: continue
                Log.d(TAG, "extractRelaySources: sub $lang -> $path")
                subtitleCallback(SubtitleFile(lang = lang, url = path))
            }
        }
        return emitted
    }

    /**
     * Extract and parse subtitle tracks from the player HTML.
     * FIX 2026-08-22: Rewritten for robustness.
     *   - Multiple regex patterns to find the tracks array (not just const/var/let tracks =)
     *   - Flexible track object parsing (any property order, extra properties allowed)
     *   - Expanded language matching ("Español", "es", "Spanish", "English", etc.)
     *   - Extensive logging for debugging
     */
    private fun extractAndParseTracks(html: String, subtitleCallback: (SubtitleFile) -> Unit) {
        var emittedCount = 0

        // --- Step 1: Find the tracks array using multiple patterns ---
        val tracksStr = findTracksArray(html)
        if (tracksStr == null) {
            Log.w(TAG, "extractAndParseTracks: NO tracks array found, trying fallback methods")
            // Fallback: look for <track> HTML5 tags
            emittedCount += extractHtml5Tracks(html, subtitleCallback)
            // Fallback: look for .vtt URLs directly
            emittedCount += extractVttUrls(html, subtitleCallback)
            if (emittedCount == 0) {
                // Log context around 'tracks' keyword for debugging
                val idx = html.indexOf("tracks")
                if (idx != -1) {
                    Log.d(TAG, "extractAndParseTracks: 'tracks' keyword found at pos $idx: " +
                        html.substring(maxOf(0, idx - 60), minOf(html.length, idx + 200)).replace("\n", " "))
                } else {
                    Log.d(TAG, "extractAndParseTracks: 'tracks' keyword NOT found in HTML at all")
                }
            }
            return
        }

        Log.d(TAG, "extractAndParseTracks: found tracks array, length=${tracksStr.length}")

        // --- Step 2: Parse individual track objects (flexible) ---
        // Match each {...} object in the array
        val trackObjRegex = Regex("""\{[^{}]*\}""")
        for (objMatch in trackObjRegex.findAll(tracksStr)) {
            val obj = objMatch.value

            // Extract file/src/url property
            val fileMatch = Regex(""""(?:file|src|url)"\s*:\s*"([^"]+)""").find(obj)
            // Extract label/language/lang property
            val labelMatch = Regex(""""(?:label|language|lang|name)"\s*:\s*"([^"]+)""").find(obj)

            if (fileMatch == null || labelMatch == null) {
                Log.d(TAG, "extractAndParseTracks: track object missing file or label: ${obj.take(100)}")
                continue
            }

            val file = fileMatch.groupValues[1]
                .replace("\\/", "/")
                .replace("\\u0026", "&")
            val label = labelMatch.groupValues[1]

            Log.d(TAG, "extractAndParseTracks: found track label=\"$label\" url=\"$file\"")

            // --- Step 3: Check if label matches Spanish or English ---
            val normalizedLang = normalizeSubtitleLanguage(label)
            if (normalizedLang != null) {
                Log.d(TAG, "extractAndParseTracks: EMITTING subtitle lang=$normalizedLang url=$file")
                subtitleCallback.invoke(
                    SubtitleFile(
                        lang = normalizedLang,
                        url = file
                    )
                )
                emittedCount++
            } else {
                Log.d(TAG, "extractAndParseTracks: skipping track label=\"$label\" (not Spanish/English)")
            }
        }

        Log.d(TAG, "extractAndParseTracks: total subtitles emitted: $emittedCount")
    }

    /**
     * Try multiple patterns to find the tracks array in player HTML.
     */
    private fun findTracksArray(html: String): String? {
        // Pattern 1: const/var/let tracks = [...];  (original JavaScript format)
        Regex("""(?:const|var|let)\s+tracks\s*=\s*(\[[\s\S]*?\])\s*;""").find(html)?.let {
            Log.d(TAG, "findTracksArray: matched Pattern 1 (const/var/let tracks = [...])")
            return it.groupValues[1]
        }

        // Pattern 2: tracks = [...];  (without const/var/let keyword)
        Regex("""(?:^|[;\n\s])tracks\s*=\s*(\[[\s\S]*?\])\s*;""").find(html)?.let {
            Log.d(TAG, "findTracksArray: matched Pattern 2 (tracks = [...])")
            return it.groupValues[1]
        }

        // Pattern 3: "tracks": [...]  (JSON property format)
        Regex(""""tracks"\s*:\s*(\[[\s\S]*?\])""").find(html)?.let {
            Log.d(TAG, "findTracksArray: matched Pattern 3 (\"tracks\": [...])")
            return it.groupValues[1]
        }

        // Pattern 4: subtitleTracks / captions / textTracks (alternative variable names)
        for (varName in listOf("subtitleTracks", "captions", "textTracks", "subtitles")) {
            Regex("""(?:const|var|let)\s+${varName}\s*=\s*(\[[\s\S]*?\])\s*;""").find(html)?.let {
                Log.d(TAG, "findTracksArray: matched Pattern 4 ($varName = [...])")
                return it.groupValues[1]
            }
        }

        return null
    }

    /**
     * Fallback: extract subtitles from HTML5 <track> tags.
     */
    private fun extractHtml5Tracks(html: String, subtitleCallback: (SubtitleFile) -> Unit): Int {
        var count = 0
        val trackTagRegex = Regex(
            """<track[^>]+src=["']([^"']+)["'][^>]*>""",
            RegexOption.IGNORE_CASE
        )
        // Also try reversed attribute order: label before src
        val trackTagRegex2 = Regex(
            """<track[^>]+label=["']([^"']+)["'][^>]+src=["']([^"']+)["'][^>]*>""",
            RegexOption.IGNORE_CASE
        )

        // Try label-then-src order
        for (match in trackTagRegex2.findAll(html)) {
            val label = match.groupValues[1]
            val src = match.groupValues[2].replace("&amp;", "&")
            val lang = normalizeSubtitleLanguage(label)
            if (lang != null) {
                Log.d(TAG, "extractHtml5Tracks: EMITTING from <track> tag lang=$lang url=$src")
                subtitleCallback.invoke(SubtitleFile(lang = lang, url = src))
                count++
            }
        }

        // Try src-then-label order (only if no tracks found with the other pattern)
        if (count == 0) {
            for (match in trackTagRegex.findAll(html)) {
                val src = match.groupValues[1].replace("&amp;", "&")
                // Extract label from the same tag
                val labelMatch = Regex("""label=["']([^"']+)['"]""", RegexOption.IGNORE_CASE).find(match.value)
                val label = labelMatch?.groupValues?.get(1) ?: continue
                val lang = normalizeSubtitleLanguage(label)
                if (lang != null) {
                    Log.d(TAG, "extractHtml5Tracks: EMITTING from <track> tag (src-first) lang=$lang url=$src")
                    subtitleCallback.invoke(SubtitleFile(lang = lang, url = src))
                    count++
                }
            }
        }

        if (count > 0) Log.d(TAG, "extractHtml5Tracks: found $count subtitle tracks from <track> tags")
        return count
    }

    /**
     * Fallback: find .vtt subtitle URLs directly in the HTML.
     */
    private fun extractVttUrls(html: String, subtitleCallback: (SubtitleFile) -> Unit): Int {
        var count = 0
        val vttRegex = Regex("""["'](https?://[^"']*\.(?:vtt|srt)[^"']*)["']""")
        for (match in vttRegex.findAll(html)) {
            val url = match.groupValues[1].replace("\\/", "/").replace("\\u0026", "&")
            // Try to guess language from URL path (e.g., /es/ or /spanish/ or ?lang=es)
            val lang = guessLanguageFromUrl(url)
            Log.d(TAG, "extractVttUrls: found VTT/SRT url=$url guessedLang=$lang")
            if (lang != null) {
                subtitleCallback.invoke(SubtitleFile(lang = lang, url = url))
                count++
            } else {
                // If we can't guess the language, include it as Spanish (primary)
                // since this is a Spanish-subtitle focused extension
                Log.d(TAG, "extractVttUrls: including unknown-language VTT as Spanish: $url")
                subtitleCallback.invoke(SubtitleFile(lang = "Spanish", url = url))
                count++
            }
        }
        if (count > 0) Log.d(TAG, "extractVttUrls: found $count VTT/SRT subtitle URLs")
        return count
    }

    /**
     * Normalize a subtitle label to a standard language name.
     * Returns null if the label doesn't match Spanish or English.
     */
    private fun normalizeSubtitleLanguage(label: String): String? {
        val lower = label.lowercase().trim()

        // Check Spanish
        if (lower in SPANISH_KEYWORDS ||
            SPANISH_KEYWORDS.any { lower.contains(it) } ||
            lower == "es" || lower.startsWith("es-")
        ) {
            return "Spanish"
        }

        // Check English
        if (lower in ENGLISH_KEYWORDS ||
            ENGLISH_KEYWORDS.any { lower.contains(it) } ||
            lower == "en" || lower.startsWith("en-")
        ) {
            return "English"
        }

        // Exact match with original set (backward compat)
        if (label in SUBTITLE_LANGUAGES) return label

        return null
    }

    /**
     * Try to guess the language from a subtitle URL path/query.
     */
    private fun guessLanguageFromUrl(url: String): String? {
        val lower = url.lowercase()
        // Check path segments
        val spanishPath = listOf("/es/", "/esp/", "/spanish/", "/espanol/", "/espa\u00f1ol/", "/latino/", "/latam/")
        val englishPath = listOf("/en/", "/eng/", "/english/")

        for (seg in spanishPath) { if (seg in lower) return "Spanish" }
        for (seg in englishPath) { if (seg in lower) return "English" }

        // Check query parameters
        val langMatch = Regex("""[?&](?:lang|language|l)\s*=\s*([^&\s]+)""").find(url)
        if (langMatch != null) {
            val langVal = langMatch.groupValues[1].lowercase()
            if (langVal.startsWith("es") || langVal.contains("spanish")) return "Spanish"
            if (langVal.startsWith("en") || langVal.contains("english")) return "English"
        }

        return null
    }

    /**
     * Extract and parse video sources from the player HTML.
     * FIX 2026-07-28: Marcar como M3U8/HLS los archivos .tar?r_file=chunklist.m3u8.
     * FIX 2026-08-21: El player ahora usa JavaScript (const sources = [...]) en vez de
     * formato JSON (sources: [...]). Ademas, tracks se declara ANTES que sources.
     * Nuevo regex acepta tanto : como = y no depende del orden con tracks.
     */
    private suspend fun extractAndParseSources(
        html: String,
        referer: String = "$PLAYER_BASE/",
        callback: (ExtractorLink) -> Unit
    ) {
        // FIX: El player usa "const sources = [...]" (JavaScript) no "sources: [...]" (JSON).
        // Ademas, tracks puede declararse antes o despues de sources.
        val sourcesMatch = Regex("""sources\s*[:=]\s*(\[[\s\S]*?\])\s*[;,]""").find(html)
        if (sourcesMatch != null) {
            Log.d(TAG, "extractAndParseSources: found sources block")
        } else {
            Log.w(TAG, "extractAndParseSources: NO sources block found")
            return
        }

        val sourcesStr = sourcesMatch.groupValues[1]

        val sourcePattern = Regex(
            """\{\s*"file"\s*:\s*"([^"]+)"\s*,\s*"type"\s*:\s*"([^"]+)"\s*,\s*"label"\s*:\s*"([^"]+)"\s*\}"""
        )

        var hasHlsMaster = false

        sourcePattern.findAll(sourcesStr).forEach { match ->
            val file = match.groupValues[1]
                .replace("\\/", "/")
                .replace("\\u0026", "&")
            val type = match.groupValues[2]
                .replace("\\/", "/")
            val label = match.groupValues[3]

            when {
                // HLS master playlist (type=application/x-mpegURL)
                type.contains("mpegURL", ignoreCase = true) -> {
                    hasHlsMaster = true
                    callback.invoke(
                        newExtractorLink(
                            source = "Dark Server",
                            name = "Dark Server (Auto)",
                            url = file,
                            type = ExtractorLinkType.M3U8
                        ) {
                            this.referer = referer
                            this.quality = Qualities.Unknown.value
                        }
                    )
                }
                // FIX: Rumble CDN quality-specific HLS streams (.tar?r_file=chunklist.m3u8)
                // NO son MP4 reales: son contenedores TAR con un chunklist HLS dentro.
                // Marcarlos como M3U8 evita el error "parsing_container_unsupported(3003)".
                file.contains("r_file=") || file.contains("chunklist.m3u8") -> {
                    val quality = parseQualityFromLabel(label)
                    callback.invoke(
                        newExtractorLink(
                            source = "Dark Server",
                            name = "Dark Server ($label)",
                            url = file,
                            type = ExtractorLinkType.M3U8
                        ) {
                            this.referer = referer
                            this.quality = quality
                        }
                    )
                }
                // Regular MP4 direct links
                type.contains("mp4", ignoreCase = true) -> {
                    val quality = parseQualityFromLabel(label)
                    callback.invoke(
                        newExtractorLink(
                            source = "Dark Server",
                            name = "Dark Server ($label)",
                            url = file,
                            type = ExtractorLinkType.VIDEO
                        ) {
                            this.referer = referer
                            this.quality = quality
                        }
                    )
                }
            }
        }

        // Fallback: if no sources parsed, try to find HLS URL directly
        if (!hasHlsMaster) {
            val hlsMatch = Regex("""["'](https://rumble\.com/hls-vod/[^"']+\.m3u8[^"']*)["']""").find(html)
                ?: Regex("""["'](https://[^"']*\.m3u8[^"']*)["']""").find(html)

            if (hlsMatch != null) {
                val hlsUrl = hlsMatch.groupValues[1]
                    .replace("\\/", "/")
                    .replace("\\u0026", "&")

                callback.invoke(
                    newExtractorLink(
                        source = "Dark Server",
                        name = "Dark Server",
                        url = hlsUrl,
                        type = ExtractorLinkType.M3U8
                    ) {
                        this.referer = referer
                        this.quality = Qualities.Unknown.value
                    }
                )
            }
        }
    }

    /**
     * Parse quality label string to quality integer value.
     */
    private fun parseQualityFromLabel(label: String): Int {
        return when {
            label.contains("4K", ignoreCase = true) ||
                label.contains("2160", ignoreCase = true) -> Qualities.P2160.value
            label.contains("1440", ignoreCase = true) -> Qualities.P1440.value
            label.contains("1080", ignoreCase = true) -> Qualities.P1080.value
            label.contains("720", ignoreCase = true) -> Qualities.P720.value
            label.contains("480", ignoreCase = true) -> Qualities.P480.value
            label.contains("360", ignoreCase = true) -> Qualities.P360.value
            else -> Qualities.Unknown.value
        }
    }

    /**
     * Extract video from Dailymotion embed URL (Eng-Sub Player).
     */
    /**
     * Extract video from Dailymotion embed URL (Eng-Sub Player).
     *
     * v27: delega en el extractor COMÚN (fixes de audio + dedupe + subs).
     */
    private suspend fun extractDailymotion(
        embedUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            // CE.dmVideoId soporta tanto geo.dailymotion.com/player/<k>.html?video=
            // como dailymotion.com/embed/video/<id>. Incluye UA navegador en los
            // headers (fix TV 2004) y subs via subtitleCallback.
            CE.extractDailymotion(
                embedUrl,
                "$mainUrl/",
                "DM Player",
                null,
                dwEmittedDmSubs,
                dwEmittedDmVids,
                subtitleCallback,
                callback
            )
        } catch (_: Exception) {
            // Dailymotion extraction failed
        }
    }

    /** Dedupe de videos/subs de DM entre todos los embeds del episodio. */
    private val dwEmittedDmSubs = mutableSetOf<String>()
    private val dwEmittedDmVids = mutableSetOf<String>()
}
