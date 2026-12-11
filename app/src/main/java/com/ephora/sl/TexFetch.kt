package com.ephora.sl

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.PriorityBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Production texture transport for Second Life.
 *
 * HTTP is the primary path (ViewerAsset, then GetTexture). UDP RequestImage is
 * managed separately by AgentLoop with a hard two-transfer limit, matching
 * the reference/Lumiya transfer model.
 *
 * No diagnostic URL probing or synthetic protocol traffic belongs here.
 */
object TexFetch {
  // 7.84 D2: trabajadores según GfxSettings (default 8; el cambio aplica
  // al reiniciar: el pool se crea una vez en el init).
  private val maxWorkers: Int = try { GfxSettings.textureWorkers.coerceIn(2, 8) } catch (_: Throwable) { 8 }
  private const val MAX_QUEUE = 1536
  // 8.01: la cola se llenaba (queued=736, added=0) mientras los 8
  // workers reintentaban 403 con backoff largo; con condena rápida en
  // el primer 403 la cola respira y cabe el doble de visibles nuevas.
  private const val MAX_RETRIES = 4
  private const val MAX_BYTES = 16 * 1024 * 1024

  private data class Request(
    val uuid: String,
    val priority: Int,
    val enqueuedAt: Long,
    var attempt: Int = 0,
    // 7.85 P8: vía de fondo (texturas no dibujadas): prioridad baja y
    // sin expulsión; los Request prioritarios siempre van antes.
    val bg: Boolean = false
  ) : Comparable<Request> {
    override fun compareTo(other: Request): Int {
      val p = other.priority.compareTo(priority)
      return if (p != 0) p else enqueuedAt.compareTo(other.enqueuedAt)
    }
  }

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val queue = PriorityBlockingQueue<Request>()
  private val queued = ConcurrentHashMap.newKeySet<String>()
  private val inFlight = ConcurrentHashMap.newKeySet<String>()
  private val retryAt = ConcurrentHashMap<String, Long>()
  private val notFound = ConcurrentHashMap.newKeySet<String>()
  // 7.94: condenadas con CADUCIDAD (15 min), no para siempre. El reporte
  // 7.93 mostró forb=60 con VA:600/GT:600 tras una sola sesión: un 403
  // transitorio (caché de bake del sim, CDN) condenaba la textura de por
  // vida y las baked del avatar nunca volvían. El reintento es como mucho
  // 1 vez cada 15 min por textura y solo si sigue necesitándose.
  private const val FORBID_TTL_MS = 15 * 60 * 1000L
  private val forbiddenAt = ConcurrentHashMap<String, Long>()
  // 7.84 A6: el sim dijo ImageNotInDatabase (Low 86) para estos ids
  // (prefijo de 8 hex, como imgNoDb de AgentLoop): no re-pedirlos por UDP.
  private val notInDb = ConcurrentHashMap.newKeySet<String>()
  // 7.85 P8: texturas que agotaron los reintentos HTTP sin 403 ni
  // no-existe (error transitorio): no se pierden para siempre; la vía
  // de fondo las vuelve a ofrecer tras 5 min de enfriamiento.
  private val exhaustedAt = ConcurrentHashMap<String, Long>()
  fun markNotInDb(id8: String) { try { if (id8.length >= 8) notInDb.add(id8.lowercase().take(8)) } catch (_: Throwable) {} }
  fun isNotInDb(uuid: String): Boolean = try { notInDb.contains(uuid.lowercase().take(8)) } catch (_: Throwable) { false }
  private val workers = ArrayList<Job>()

  @Volatile private var httpOk = 0L
  @Volatile private var httpFail = 0L
  @Volatile private var http404 = 0L
  @Volatile private var decodeAccepted = 0L
  // 7.84 A2: 403 y éxitos por base (deciden si ViewerAsset o GetTexture
  // es el que deniega).
  @Volatile private var http403ViewerAsset = 0L
  @Volatile private var http403GetTexture = 0L
  @Volatile private var httpOkViewerAsset = 0L
  @Volatile private var httpOkGetTexture = 0L
  // 7.85 P8: texturas alimentadas por la vía de fondo (acumulado).
  @Volatile private var bgAddedTotal = 0L
  @Volatile private var lastError = "-"
  @Volatile var done = false
    private set

  /** 7.84 D5: trabajadores HTTP en uso (para el panel). */
  fun workerCount(): Int = try { workers.size } catch (_: Throwable) { 0 }
  fun workerLimit(): Int = maxWorkers

  private val client: okhttp3.OkHttpClient by lazy {
    okhttp3.OkHttpClient.Builder()
      .dispatcher(okhttp3.Dispatcher().apply {
        maxRequests = maxWorkers
        maxRequestsPerHost = maxWorkers
      })
      .connectTimeout(15, TimeUnit.SECONDS)
      .readTimeout(45, TimeUnit.SECONDS)
      .writeTimeout(15, TimeUnit.SECONDS)
      .retryOnConnectionFailure(true)
      .followRedirects(true)
      .followSslRedirects(true)
      .protocols(listOf(okhttp3.Protocol.HTTP_2, okhttp3.Protocol.HTTP_1_1))
      .build()
  }

  init {
    repeat(maxWorkers) {
      workers += scope.launch { workerLoop() }
    }
  }

  fun reset() {
    done = false
    notFound.clear()
    forbiddenAt.clear()
    notInDb.clear()
    exhaustedAt.clear()
    bgAddedTotal = 0L
    retryAt.clear()
    queued.clear()
    queue.clear()
    inFlight.clear()
    lastError = "-"
    httpOk = 0L
    httpFail = 0L
    http404 = 0L
    decodeAccepted = 0L
  }

  /** True si la textura está esperando o siendo descargada por HTTP. */
  fun isQueuedOrInFlight(uuid: String): Boolean {
    val u = uuid.lowercase()
    return queued.contains(u) || inFlight.contains(u)
  }

  /** 7.82 C13 + 7.94: true si la textura agotó los intentos HTTP por 403
   * hace menos de 15 min. Caducado = se vuelve a intentar (una vez). */
  fun isForbidden(uuid: String): Boolean {
    val key = uuid.lowercase()
    val t = try { forbiddenAt[key] } catch (_: Throwable) { null } ?: return false
    if (System.currentTimeMillis() - t < FORBID_TTL_MS) return true
    try { forbiddenAt.remove(key) } catch (_: Throwable) {}
    return false
  }

  /** 7.94: muestra de condenadas (para cazar baked condenadas en el reporte). */
  fun forbiddenSample(): String {
    return try {
      val ids = forbiddenAt.keys.map { it.take(8) }.sorted().take(8)
      if (ids.isEmpty()) "" else ids.joinToString(",")
    } catch (_: Throwable) { "" }
  }

  /** 7.82 C14: una textura que dio 403 con caps viejas no debe quedar
   * condenada cuando las caps se refrescan (o se entra a región nueva). */
  fun clearForbidden() {
    forbiddenAt.clear()
  }

  /**
   * Queue the nearest visible textures first. PrimDecoder already returns
   * texture UUIDs in distance order, so this queue preserves spatial priority.
   */
  fun requestVisible(ids: List<String>, max: Int = 24): Int {
    if (max <= 0 || ids.isEmpty()) return 0
    if (textureBaseUrls().isEmpty()) return 0
    var added = 0
    val now = System.currentTimeMillis()

    for ((idx, raw) in ids.distinct().withIndex()) {
      if (added >= max) break
      val uuid = raw.lowercase()
      try { UUID.fromString(uuid) } catch (_: Throwable) { continue }
      // 7.98 P3: un parcial de fondo no es final: se vuelve a pedir.
      if (ImageAssets.hasFinal(uuid) || inFlight.contains(uuid) || queued.contains(uuid) || notFound.contains(uuid) || isForbidden(uuid)) continue
      if ((retryAt[uuid] ?: 0L) > now) continue
      // Prioridad por distancia: idx es la posición en la lista, que ya
      // viene ordenada de cerca a lejos. Una textura cercana nueva debe
      // adelantar a una lejana encolada; si la cola está llena, se expulsa
      // la de menor prioridad en vez de descartar la nueva.
      val prio = 1000 - idx
      if (queue.size >= MAX_QUEUE) {
        val worst = queue.minByOrNull { it.priority } ?: continue
        if (worst.priority >= prio) continue
        if (queue.remove(worst)) queued.remove(worst.uuid)
      }
      if (queued.add(uuid)) {
        queue.offer(Request(uuid, prio, now))
        added++
      }
    }
    return added
  }

  /**
   * 7.85 P8: vía de fondo para las texturas asignadas que la prioridad
   * por dibujado (C16) nunca pide: la lista completa por distancia
   * (PrimDecoder.texList con ventana grande). Prioridad baja (<=100,
   * siempre por debajo de la prioritaria, >=700), sin expulsión y con
   * hueco reservado en la cola para la vía prioritaria, así nunca la
   * satura ni la retrasa: los trabajadores toman siempre primero lo
   * prioritario y la cola de prioridad puede expulsar lo de fondo.
   * Las texturas que agotaron reintentos por error transitorio se
   * vuelven a ofrecer tras 5 min de enfriamiento. El fix 403 de la
   * 7.84 no se toca: forbidden y notFound se siguen saltando siempre.
   */
  fun requestBackground(ids: List<String>, max: Int = 48): Int {
    if (max <= 0 || ids.isEmpty()) return 0
    if (textureBaseUrls().isEmpty()) return 0
    var added = 0
    val now = System.currentTimeMillis()

    for ((idx, raw) in ids.distinct().withIndex()) {
      if (added >= max) break
      // Hueco para la vía prioritaria: el fondo nunca llena la cola.
      if (queue.size >= MAX_QUEUE - 128) break
      val uuid = raw.lowercase()
      try { UUID.fromString(uuid) } catch (_: Throwable) { continue }
      if (ImageAssets.has(uuid) || inFlight.contains(uuid) || queued.contains(uuid) || notFound.contains(uuid) || isForbidden(uuid)) continue
      if ((retryAt[uuid] ?: 0L) > now) continue
      val ex = exhaustedAt[uuid]
      if (ex != null) {
        if (now - ex < 300_000L) continue
        exhaustedAt.remove(uuid)
      }
      // Prioridad de fondo: 100-idx, siempre por debajo de la
      // prioritaria (1000-idx). Dentro del fondo, cerca antes que lejos.
      val prio = 100 - idx
      if (queued.add(uuid)) {
        queue.offer(Request(uuid, prio, now, 0, true))
        added++
        bgAddedTotal++
      }
    }
    return added
  }

  /** 7.85 P8: peticiones de fondo esperando en cola (para TEX-PLAN). */
  fun bgQueued(): Int = try { queue.count { it.bg } } catch (_: Throwable) { -1 }

  /**
   * 7.94: reinyecta texturas desde el DISCO (caché persistente) a la
   * memoria, sin red. El tick de 1 s lo llama antes de requestVisible con
   * la misma lista: lo que ya está en disco entra directo a ImageAssets
   * y nunca llega a la cola HTTP. Máx 4 por llamada para no atascar el
   * hilo del loop decodificando J2C seguidos.
   */
  fun requestDisk(ids: List<String>, max: Int = 4): Int {
    if (max <= 0 || ids.isEmpty()) return 0
    if (!TexDiskCache.enabled()) return 0
    var hits = 0
    for (raw in ids.distinct()) {
      if (hits >= max) break
      val uuid = raw.lowercase()
      try { UUID.fromString(uuid) } catch (_: Throwable) { continue }
      // 7.98 P3: el disco trae bytes completos: también refina parciales.
      if (ImageAssets.hasFinal(uuid)) continue
      if (inFlight.contains(uuid)) continue
      if (queued.contains(uuid)) continue
      if (notFound.contains(uuid)) continue
      if (isForbidden(uuid)) continue
      val bytes = try { TexDiskCache.get(uuid) } catch (_: Throwable) { null } ?: continue
      val ok = try { ImageAssets.acceptHttpTexture(uuid, "application/octet-stream", bytes) } catch (_: Throwable) { false }
      if (ok) hits++
    }
    return hits
  }

  // 7.98 P4: disco + decodificación J2C fuera del hilo de AgentLoop (el
  // hilo del tick sigue procesando UDP mientras 2 workers leen disco y
  // decodifican). Devuelve los programados; diskFlight no duplica.
  private val diskScope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(2))
  private val diskFlight = ConcurrentHashMap.newKeySet<String>()
  fun requestDiskAsync(ids: List<String>, max: Int = 4): Int {
    if (max <= 0 || ids.isEmpty()) return 0
    if (!TexDiskCache.enabled()) return 0
    var n = 0
    for (raw in ids.distinct()) {
      if (n >= max) break
      val uuid = raw.lowercase()
      try { UUID.fromString(uuid) } catch (_: Throwable) { continue }
      if (ImageAssets.hasFinal(uuid)) continue
      if (inFlight.contains(uuid)) continue
      if (queued.contains(uuid)) continue
      if (notFound.contains(uuid)) continue
      if (isForbidden(uuid)) continue
      if (!diskFlight.add(uuid)) continue
      n++
      diskScope.launch {
        try {
          if (!ImageAssets.hasFinal(uuid)) {
            val bytes = try { TexDiskCache.get(uuid) } catch (_: Throwable) { null }
            if (bytes != null) {
              try { ImageAssets.acceptHttpTexture(uuid, "application/octet-stream", bytes) } catch (_: Throwable) {}
            }
          }
        } catch (_: Throwable) {}
        finally {
          try { diskFlight.remove(uuid) } catch (_: Throwable) {}
        }
      }
    }
    return n
  }

  // 7.99: ViewerAsset es la vía primaria. Si la cap existe, se usa
  // SOLO ella: pedir también GetTexture duplicaba los 403 (el reporte
  // muestra baseOk=VA:437/GT:0, GetTexture no aporta nada) y saturaba
  // la cola con fallos. GetTexture queda como fallback cuando la
  // región no publica ViewerAsset.
  private fun textureBaseUrls(): List<Pair<String, String>> {
    try { CapsManager.caps["ViewerAsset"]?.takeIf { it.isNotBlank() }?.let { return listOf("ViewerAsset" to it) } } catch (_: Throwable) {}
    try { CapsManager.caps["GetTexture"]?.takeIf { it.isNotBlank() }?.let { return listOf("GetTexture" to it) } } catch (_: Throwable) {}
    return emptyList()
  }

  private suspend fun workerLoop() {
    while (currentCoroutineContext().isActive) {
      val request = try { queue.take() } catch (_: InterruptedException) { continue }
      queued.remove(request.uuid)
      if (ImageAssets.has(request.uuid) || notFound.contains(request.uuid) || isForbidden(request.uuid)) continue
      inFlight.add(request.uuid)
      var requeued = false
      try {
        val ok = fetch(request)
        if (!ok && !notFound.contains(request.uuid) && !isForbidden(request.uuid) && request.attempt < MAX_RETRIES) {
          request.attempt++
          val backoff = 1500L * (1L shl (request.attempt - 1))
          retryAt[request.uuid] = System.currentTimeMillis() + backoff
          delay(backoff)
          retryAt.remove(request.uuid)
          if (!ImageAssets.has(request.uuid) && queued.add(request.uuid)) { queue.offer(request); requeued = true }
        }
      } catch (e: Throwable) {
        httpFail++
        lastError = e::class.java.simpleName + ":" + (e.message ?: "").take(120)
        if (!notFound.contains(request.uuid) && !isForbidden(request.uuid) && request.attempt < MAX_RETRIES) {
          request.attempt++
          delay(1500L * (1L shl (request.attempt - 1)))
          if (!ImageAssets.has(request.uuid) && queued.add(request.uuid)) { queue.offer(request); requeued = true }
        }
      } finally {
        inFlight.remove(request.uuid)
      }
      // 7.85 P8: intentos agotados sin 403 ni no-existe: marcar la hora
      // para que la vía de fondo los vuelva a ofrecer tras 5 min. Sin
      // esto, un error transitorio condenaba la textura para siempre.
      if (!requeued && request.attempt >= MAX_RETRIES && !ImageAssets.has(request.uuid) && !notFound.contains(request.uuid) && !isForbidden(request.uuid)) {
        try { exhaustedAt[request.uuid] = System.currentTimeMillis() } catch (_: Throwable) {}
      }
    }
  }

  private suspend fun fetch(request: Request): Boolean {
    if (textureBaseUrls().isEmpty()) return false

    // Asset URLs are region-scoped. A 403 on a previously valid URL can mean
    // the ViewerAsset/CDN capability became stale after a region transition.
    // Reacquire caps once (bounded by CapsManager) and retry against fresh URLs.
    var refreshed = false
    var saw403 = false
    // 7.98 P3: el fondo pide solo los primeros 32 KB (capas base J2C);
    // si el parcial no decodifica, la misma pasada reintenta completo.
    var rangeAttempt = request.bg
    while (true) {
      val bases = textureBaseUrls()
      if (bases.isEmpty()) return false
      var retryWithFreshCaps = false

      for ((index, named) in bases.withIndex()) {
      val baseName = named.first
      val base = named.second
      val url = base.trimEnd('/') + "/?texture_id=" + request.uuid
      try {
        val reqBuilder = okhttp3.Request.Builder()
          .url(url)
          .header("Accept", "image/x-j2c, image/jp2, image/jpeg, image/png, image/webp, image/*")
          .header("Accept-Encoding", "identity")
          .header("User-Agent", "EPHORASL/" + BuildConfig.VERSION_NAME)
        if (rangeAttempt) reqBuilder.header("Range", "bytes=0-32767")
        val http = reqBuilder.build()

        client.newCall(http).execute().use { response ->
          when {
            response.code == 404 -> {
              http404++
              httpFail++
              lastError = "HTTP404"
              if (index == bases.lastIndex) notFound.add(request.uuid)
            }

            !response.isSuccessful -> {
              httpFail++
              lastError = "HTTP" + response.code
              // 7.84 A2: 403 por base (el nombre viene de la cap, no del
              // índice: si una cap falta, el índice 0 no es ViewerAsset).
              if (response.code == 403) {
                saw403 = true
                if (baseName == "ViewerAsset") http403ViewerAsset++ else http403GetTexture++
              }
              if (response.code == 403 && !refreshed) {
                retryWithFreshCaps = true
              }
            }

            else -> {
              val body = response.body?.bytes() ?: ByteArray(0)
              if (body.isEmpty() || body.size > MAX_BYTES) {
                httpFail++
                lastError = "bad-body=" + body.size
              } else {
                httpOk++
                if (baseName == "ViewerAsset") httpOkViewerAsset++ else httpOkGetTexture++
                val contentType = response.header("Content-Type") ?: "application/octet-stream"
                // 7.98 P3: 206 = parcial de fondo (no va al disco ni se
                // retiene: solo adelanta el placeholder; el 200 completo
                // es el que refina y persiste).
                val isPartial = response.code == 206
                if (ImageAssets.acceptHttpTexture(request.uuid, contentType, body, if (request.bg) WorldRenderConfig.TEXTURE_BG_DECODE_MAX else -1, !isPartial)) {
                  decodeAccepted++
                  done = true
                  if (isPartial) {
                    try { ImageAssets.markPartial(request.uuid) } catch (_: Throwable) {}
                  } else {
                    // 7.94: guardar los bytes crudos en el disco (la próxima
                    // sesión los reutiliza sin red). Va después de aceptar:
                    // si el bitmap no decodifica, al disco no va basura.
                    try { TexDiskCache.put(request.uuid, body) } catch (_: Throwable) {}
                  }
                  try {
                    AgentLoop.onTick?.invoke(
                      "TEX-HTTP-OK id8=" + request.uuid.take(8) +
                        " bytes=" + body.size +
                        " code=" + response.code +
                        " ct=" + contentType +
                        " base=" + baseName
                    )
                  } catch (_: Throwable) {}
                  return true
                }
                httpFail++
                lastError = "decode-rejected"
              }
            }
          }
        }
      } catch (e: Throwable) {
        httpFail++
        lastError = e::class.java.simpleName + ":" + (e.message ?: "").take(120)
      }
      // 7.84 A1: NO hacer break aquí: un 403 en ViewerAsset no impide
      // probar GetTexture en esta misma pasada. El refresco de caps va
      // DESPUÉS de recorrer todas las bases, no en medio.
    }

    if (retryWithFreshCaps && !refreshed) {
      refreshed = true
      try { CapsManager.refreshTextureCaps("HTTP403") } catch (_: Throwable) {}
      // 7.84 A1: tras el refresco (éxito o fallo por limitación de 15 s)
      // se prueban las bases una vez más: otro fetch concurrente puede
      // haber refrescado las caps mientras tanto.
      continue
    }
    // 7.98 P3: el parcial que no decodificó se reintenta completo en la
    // misma pasada (sin Range). La vía de fondo nunca se atasca en un
    // truncado que OpenJPEG no tolera.
    if (rangeAttempt) {
      rangeAttempt = false
      continue
    }
    // 8.01: condena RÁPIDA en 403. El 403 es definitivo por URL (tras
    // el refresco de caps de arriba ya se reintentó una vez con URLs
    // frescas): reintentar 4 veces con backoff exponencial mantenía los
    // 8 workers ocupados (inflight=8) sin descargar nada mientras la
    // cola se llenaba (queued=736, added=0). Al primer 403 confirmado
    // se condena (TTL 15 min de 7.94; la vía de fondo la re-ofrece) y
    // el worker queda libre para las texturas con 200 OK. Los errores
    // transitorios (sin 403) siguen con backoff en workerLoop.
    if (saw403) {
      val first = try { forbiddenAt.putIfAbsent(request.uuid, System.currentTimeMillis()) == null } catch (_: Throwable) { true }
      if (first) {
        try { AgentLoop.onTick?.invoke("TEX-HTTP-403-PERMA id8=" + request.uuid.take(8)) } catch(_: Throwable) {}
      }
    }
    return false
    }
  }

  fun status(): String {
    return "TEX-HTTP ok=" + httpOk +
      " fail=" + httpFail +
      " 404=" + http404 +
      " accepted=" + decodeAccepted +
      " queued=" + queue.size +
      " inflight=" + inFlight.size +
      // 7.82 C15: sin este contador el reporte no distingue "en camino"
      // de "abandonada por 403".
      " forb=" + forbiddenAt.size +
      // 7.84 A2/A6: 403 y éxitos por base + denegadas por el sim (Low 86).
      " base403=VA:" + http403ViewerAsset + "/GT:" + http403GetTexture +
      " baseOk=VA:" + httpOkViewerAsset + "/GT:" + httpOkGetTexture +
      " nodb=" + notInDb.size +
      " cache=" + ImageAssets.bitmapCount() +
      // 7.85 P8: la vía de fondo debe verse avanzar (en cola ahora,
      // alimentadas en total, agotadas en enfriamiento).
      " bg=" + bgQueued() +
      " bgTot=" + bgAddedTotal +
      " exh=" + exhaustedAt.size +
      " last=" + lastError
  }
}
