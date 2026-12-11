package com.ephora.sl

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * 7.85 punto 6 — Descarga de .anim por HTTP (módulo NUEVO).
 *
 * Un .anim se pide al ViewerAsset con `?animatn_id=<UUID>` (tipo de asset 20,
 * LLKeyframeMotion; ver AnimParser). Sigue la misma disciplina que TexFetch:
 * cliente OkHttp con los mismos timeouts, URL de la cap releída en cada
 * intento (las caps se refrescan y la URL puede cambiar tras un cambio de
 * región), 2 trabajadores, reintentos con espera, caché en disco por UUID.
 *
 * SIN fallback a GetTexture: GetTexture sirve texturas, no animaciones; si
 * ViewerAsset devuelve 403 para un .anim, el asset se marca prohibido en la
 * sesión y se registra ANIM-FETCH-403. Que GetTexture sirva .anim es una
 * hipótesis NO verificada — no se inventa un fallback.
 *
 * Tope de descarga: 256 KB por archivo (el límite de SUBIDA verificado de un
 * .anim es 250.000 B; el límite de descarga no está verificado, así que 256 KB
 * es un tope de cordura documentado). Caché en disco: 8 MB en total
 * (los .anim típicos miden 2-20 KB).
 *
 * Uso (lo hace el integrador, NO este módulo):
 *   AnimAssetFetcher.init(ctx)        // una vez, con el contexto de la app
 *   AnimAssetFetcher.request(uuid)    // encola la descarga (con dedup)
 *   AnimAssetFetcher.get(uuid)        // AnimData parseada si ya está, o null
 *   AnimAssetFetcher.status()         // línea para el reporte
 *   AnimAssetFetcher.failed(uuid)     // true si 403/404/agotado (no re-pedir)
 *
 * Nunca lanza excepciones desde sus funciones públicas.
 */
object AnimAssetFetcher {

  private const val TAG = "EphoraAnimFetch"
  private const val MAX_BYTES = 256 * 1024
  private const val MAX_RETRIES = 2
  private const val MAX_MEM = 32
  private const val MAX_DISK_BYTES = 8L * 1024L * 1024L
  private const val WORKERS = 2

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val queue = ArrayDeque<String>()
  private val queueLock = Any()
  private val queued = ConcurrentHashMap.newKeySet<String>()
  private val inFlight = ConcurrentHashMap.newKeySet<String>()
  private val forbidden = ConcurrentHashMap.newKeySet<String>()
  private val notFound = ConcurrentHashMap.newKeySet<String>()
  private val failed = ConcurrentHashMap.newKeySet<String>()
  private val mem = object : LinkedHashMap<String, AnimParser.AnimData>(MAX_MEM, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, AnimParser.AnimData>?): Boolean {
      return size > MAX_MEM
    }
  }
  private val memLock = Any()

  @Volatile private var cacheDir: File? = null
  @Volatile private var workersStarted = false
  @Volatile private var nOk = 0L
  @Volatile private var nFail = 0L
  @Volatile private var n403 = 0L
  @Volatile private var n404 = 0L
  @Volatile private var nDiskHit = 0L
  @Volatile private var nMemHit = 0L
  @Volatile private var lastError = "-"

  private val client: okhttp3.OkHttpClient by lazy {
    okhttp3.OkHttpClient.Builder()
      .connectTimeout(15, TimeUnit.SECONDS)
      .readTimeout(45, TimeUnit.SECONDS)
      .writeTimeout(15, TimeUnit.SECONDS)
      .retryOnConnectionFailure(true)
      .followRedirects(true)
      .followSslRedirects(true)
      .protocols(listOf(okhttp3.Protocol.HTTP_2, okhttp3.Protocol.HTTP_1_1))
      .build()
  }

  /** Debe llamarse una vez antes de request()/get(). Idempotente. */
  fun init(context: Context) {
    try {
      if (cacheDir == null) {
        val dir = File(context.cacheDir, "anims")
        try { dir.mkdirs() } catch (_: Throwable) {}
        cacheDir = dir
      }
      startWorkers()
    } catch (_: Throwable) {}
  }

  private fun startWorkers() {
    if (workersStarted) return
    workersStarted = true
    repeat(WORKERS) {
      scope.launch { workerLoop() }
    }
  }

  private fun animFile(uuid: String): File? {
    val dir = cacheDir ?: return null
    val safe = uuid.lowercase().replace(Regex("[^0-9a-f-]"), "")
    if (safe.length < 8) return null
    return File(dir, safe + ".anim")
  }

  /** AnimData parseada si está en memoria o en disco (sin red). Null si no. */
  fun get(uuid: String): AnimParser.AnimData? {
    val key = uuid.lowercase()
    if (key.length < 8) return null
    synchronized(memLock) { mem[key]?.let { nMemHit++; return it } }
    val file = try { animFile(key) } catch (_: Throwable) { null } ?: return null
    return try {
      if (!file.exists() || file.length() <= 0L || file.length() > MAX_BYTES) return null
      val bytes = file.readBytes()
      val data = AnimParser.parse(bytes, key) ?: return null
      synchronized(memLock) { mem[key] = data }
      nDiskHit++
      data
    } catch (_: Throwable) { null }
  }

  /** true si el UUID está agotado (403/404/sin reintentos): no volver a pedirlo. */
  fun failed(uuid: String): Boolean {
    val key = uuid.lowercase()
    return forbidden.contains(key) || notFound.contains(key) || failed.contains(key)
  }

  /** Encola la descarga (con dedup). No hace red si ya está en caché. */
  fun request(uuid: String) {
    val key = uuid.lowercase()
    if (key.length < 8) return
    if (failed(key)) return
    if (get(key) != null) return
    if (!queued.add(key)) return
    synchronized(queueLock) { queue.addLast(key) }
  }

  /** 7.94: diagnóstico del .anim que no parsea (línea nueva, solo en fallo). */
  // 7.95: el motivo viaja también en el estado (la línea puntual se
  // evapora del anillo; el estado queda siempre en el reporte).
  @Volatile var lastParseFailShort = "-"
    private set
  @Volatile private var lastParseFailLine = ""
  private fun onParseFail(uuid: String, bytes: ByteArray, ct: String) {
    val magic = try { bytes.take(8).joinToString("") { "%02x".format(it.toInt() and 0xff) } } catch (_: Throwable) { "?" }
    val motivo = try { AnimParser.lastFail() } catch (_: Throwable) { "?" }
    lastError = "parse-fallo len=" + bytes.size + " ct=" + ct.take(48) + " " + motivo.take(64)
    lastParseFailShort = uuid.take(8) + " len=" + bytes.size + " " + motivo.take(64)
    lastParseFailLine = "ANIM-PARSEFAIL id8=" + uuid.take(8) + " len=" + bytes.size + " ct=" + ct.take(64) + " magic=" + magic + " " + motivo.take(64)
  }

  /** 7.94: devuelve y limpia el último fallo de parseo (el tick lo emite). */
  fun parseFailLine(): String {
    val s = lastParseFailLine
    lastParseFailLine = ""
    return s
  }

  fun queuedCount(): Int = try { queued.size } catch (_: Throwable) { 0 }
  fun inFlightCount(): Int = try { inFlight.size } catch (_: Throwable) { 0 }

  private suspend fun workerLoop() {
    while (true) {
      val uuid: String? = synchronized(queueLock) {
        if (queue.isEmpty()) null else queue.removeFirst()
      }
      if (uuid == null) {
        delay(100L)
        continue
      }
      queued.remove(uuid)
      if (failed(uuid)) continue
      if (get(uuid) != null) continue
      inFlight.add(uuid)
      try {
        fetchOnce(uuid)
      } catch (_: Throwable) {
        nFail++
      } finally {
        inFlight.remove(uuid)
      }
    }
  }

  private suspend fun fetchOnce(uuid: String) {
    var attempt = 0
    while (attempt <= MAX_RETRIES) {
      attempt++
      val base = try { CapsManager.caps["ViewerAsset"] } catch (_: Throwable) { null }
      if (base.isNullOrBlank()) {
        lastError = "sin-cap-ViewerAsset"
        delay(1000L)
        continue
      }
      val url = base.trimEnd('/') + "/?animatn_id=" + uuid
      var code = -1
      var body: ByteArray? = null
      var ctResp = ""
      try {
        val req = okhttp3.Request.Builder().url(url).get().build()
        client.newCall(req).execute().use { resp ->
          code = resp.code
          try { ctResp = resp.header("Content-Type") ?: "" } catch (_: Throwable) {}
          val len = resp.body?.contentLength() ?: -1L
          if (code == 200 && len > MAX_BYTES) {
            nFail++
            lastError = "demasiado-grande"
            failed.add(uuid)
            return
          }
          body = if (code == 200) resp.body?.bytes() else null
        }
      } catch (e: Throwable) {
        lastError = e.javaClass.simpleName
        if (attempt <= MAX_RETRIES) { delay(1000L); continue } else { nFail++; failed.add(uuid); return }
      }
      when (code) {
        200 -> {
          val bytes = body
          if (bytes == null || bytes.isEmpty() || bytes.size > MAX_BYTES) {
            nFail++
            lastError = "cuerpo-vacio-o-grande"
            failed.add(uuid)
            return
          }
          val data = AnimParser.parse(bytes, uuid)
          if (data == null) {
            nFail++
            lastError = "parse-fallo"
            // 7.94: el parse-fallo era ciego (18 en la 7.93 sin saber qué
            // vino). Se registra qué trajo el 200: longitud, content-type
            // y magia de los primeros bytes (un LLSD o un error HTML con
            // 200 también explica el fallo sin tocar el parser).
            try { onParseFail(uuid, bytes, ctResp) } catch (_: Throwable) {}
            failed.add(uuid)
            return
          }
          try {
            animFile(uuid)?.let { f ->
              f.writeBytes(bytes)
              pruneDisk()
            }
          } catch (_: Throwable) {}
          synchronized(memLock) { mem[uuid] = data }
          nOk++
          return
        }
        403 -> {
          n403++
          lastError = "HTTP403"
          forbidden.add(uuid)
          return
        }
        404 -> {
          n404++
          lastError = "HTTP404"
          notFound.add(uuid)
          return
        }
        else -> {
          lastError = "HTTP$code"
          if (attempt <= MAX_RETRIES) { delay(1000L); continue } else { nFail++; failed.add(uuid); return }
        }
      }
    }
    nFail++
    failed.add(uuid)
  }

  /** LRU de disco: borra los .anim más viejos hasta quedar bajo el tope. */
  private fun pruneDisk() {
    try {
      val dir = cacheDir ?: return
      val files = dir.listFiles()?.filter { it.name.endsWith(".anim") }?.sortedBy { it.lastModified() } ?: return
      var total = files.sumOf { it.length() }
      for (f in files) {
        if (total <= MAX_DISK_BYTES) break
        val len = f.length()
        if (f.delete()) total -= len
      }
    } catch (_: Throwable) {}
  }

  fun reset() {
    synchronized(queueLock) { queue.clear() }
    queued.clear()
    inFlight.clear()
    forbidden.clear()
    notFound.clear()
    failed.clear()
    synchronized(memLock) { mem.clear() }
    nOk = 0L; nFail = 0L; n403 = 0L; n404 = 0L; nDiskHit = 0L; nMemHit = 0L
    lastError = "-"
  }

  fun status(): String {
    return "ANIM-FETCH queued=" + queuedCount() + " inflight=" + inFlightCount() +
      " ok=" + nOk + " fail=" + nFail + " 403=" + n403 + " 404=" + n404 +
      " diskHit=" + nDiskHit + " mem=" + (try { synchronized(memLock) { mem.size } } catch (_: Throwable) { 0 }) +
      " err=" + lastError + " parseFail=" + (try { lastParseFailShort } catch (_: Throwable) { "-" })
  }
}
