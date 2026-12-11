package com.ephora.sl

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import java.io.File

/**
 * 7.94 — Caché de texturas en DISCO (persiste entre sesiones).
 *
 * Qué guarda: los bytes crudos J2C tal como los sirve la cap (ViewerAsset /
 * GetTexture). En la próxima sesión, TexFetch.requestDisk los reinyecta a
 * ImageAssets sin tocar la red: el arranque en frío deja de re-descargar
 * cientos de texturas.
 *
 * Dónde guarda (lo elige el usuario en Configuración):
 * - "" (defecto) = carpeta interna cacheDir/textures (sin permisos).
 * - URI de árbol SAF = carpeta elegida con el selector del sistema
 *   (fotos, SD, descargas...). Sin dependencias nuevas: ContentResolver +
 *   DocumentsContract del framework.
 *
 * Disciplina: LRU por bytes con tope GfxSettings.textureDiskCacheMB (0 =
 * off). El total se lleva en SharedPreferences y se recalcula al iniciar.
 * Nunca lanza: todo fallo devuelve null / se registra en lastError.
 */
object TexDiskCache {
  private const val PREFS = "ephora_texdisk"
  private const val MAX_FILE_BYTES = 16 * 1024 * 1024
  private const val DOC_REFRESH_MS = 60_000L

  @Volatile private var appCtx: Context? = null
  @Volatile private var diskHits = 0L
  @Volatile private var diskPuts = 0L
  @Volatile private var lastError = "-"

  private data class DocEnt(val docId: String, val size: Long, val modified: Long)
  private val docIds = HashMap<String, DocEnt>()
  private var docIdsAt = 0L

  fun enabled(): Boolean {
    return try { GfxSettings.textureDiskCacheMB > 0 } catch (_: Throwable) { false }
  }

  fun limitBytes(): Long {
    return try { GfxSettings.textureDiskCacheMB.toLong() * 1048576L } catch (_: Throwable) { 0L }
  }

  /** Llamar al arrancar y cada vez que cambie la carpeta o el tope. */
  fun refresh(ctx: Context?) {
    try {
      if (ctx != null) appCtx = ctx.applicationContext
    } catch (_: Throwable) {}
    try {
      if (!enabled()) return
    } catch (_: Throwable) { return }
    try {
      if (useSaf()) refreshDocMap(true) else primeFileTotal()
    } catch (_: Throwable) {}
  }

  private fun prefs(): android.content.SharedPreferences? {
    return try { appCtx?.getSharedPreferences(PREFS, Context.MODE_PRIVATE) } catch (_: Throwable) { null }
  }

  private fun treeUri(): Uri? {
    return try {
      val s = GfxSettings.textureCacheFolderUri
      if (s.isBlank()) return null
      Uri.parse(s)
    } catch (_: Throwable) { null }
  }

  private fun useSaf(): Boolean {
    return try {
      val tree = treeUri() ?: return false
      val ctx = appCtx ?: return false
      ctx.contentResolver.persistedUriPermissions.any { it.uri == tree && it.isReadPermission }
    } catch (_: Throwable) { false }
  }

  private fun internalDir(): File? {
    return try {
      val ctx = appCtx ?: return null
      val dir = File(ctx.cacheDir, "textures")
      try { dir.mkdirs() } catch (_: Throwable) {}
      dir
    } catch (_: Throwable) { null }
  }

  /**
   * 8.03 — Directorio de texturas en disco (solo modo interno).
   *
   * Devuelve null si la caché usa carpeta SAF elegida por el usuario o
   * si aún no hay contexto: [MeshDiskCache] usa esto para ponerse en
   * una subcarpeta `meshes` junto al directorio activo (sin pedir
   * permisos extra); en esos casos usa `cacheDir/meshes` como respaldo.
   */
  fun activeFileDir(): File? {
    return try {
      if (useSaf()) null else internalDir()
    } catch (_: Throwable) { null }
  }

  private fun safeKey(uuid: String): String? {
    return try {
      val key = uuid.lowercase().replace(Regex("[^0-9a-f-]"), "")
      if (key.length < 8) null else key
    } catch (_: Throwable) { null }
  }

  private fun fileTotal(): Long {
    return try { prefs()?.getLong("totalBytes", 0L) ?: 0L } catch (_: Throwable) { 0L }
  }

  private fun setFileTotal(v: Long) {
    try { prefs()?.edit()?.putLong("totalBytes", v.coerceAtLeast(0L))?.apply() } catch (_: Throwable) {}
  }

  private fun primeFileTotal() {
    try {
      val dir = internalDir() ?: return
      var total = 0L
      try {
        for (f in dir.listFiles() ?: emptyArray()) total += f.length()
      } catch (_: Throwable) {}
      setFileTotal(total)
    } catch (_: Throwable) {}
  }

  fun get(uuid: String): ByteArray? {
    val key = safeKey(uuid) ?: return null
    if (!enabled()) return null
    return try { if (useSaf()) getSaf(key) else getFile(key) } catch (_: Throwable) { null }
  }

  private fun getFile(key: String): ByteArray? {
    return try {
      val dir = internalDir() ?: return null
      val f = File(dir, key + ".j2c")
      if (!f.exists()) return null
      if (f.length() <= 0L || f.length() > MAX_FILE_BYTES) return null
      try { f.setLastModified(System.currentTimeMillis()) } catch (_: Throwable) {}
      val bytes = f.readBytes()
      diskHits++
      bytes
    } catch (_: Throwable) { null }
  }

  private fun getSaf(key: String): ByteArray? {
    return try {
      val ctx = appCtx ?: return null
      val tree = treeUri() ?: return null
      val ent = docEnt(key)
      if (ent == null) return null
      val doc = DocumentsContract.buildDocumentUriUsingTree(tree, ent.docId)
      val bytes = ctx.contentResolver.openInputStream(doc)?.use { it.readBytes() }
      if (bytes == null) return null
      if (bytes.isEmpty() || bytes.size > MAX_FILE_BYTES) return null
      diskHits++
      bytes
    } catch (_: Throwable) { null }
  }

  fun put(uuid: String, data: ByteArray) {
    val key = safeKey(uuid) ?: return
    if (!enabled()) return
    if (data.isEmpty() || data.size > MAX_FILE_BYTES) return
    try { if (useSaf()) putSaf(key, data) else putFile(key, data) } catch (_: Throwable) {}
  }

  private fun putFile(key: String, data: ByteArray) {
    try {
      val dir = internalDir() ?: return
      val f = File(dir, key + ".j2c")
      val old = try { if (f.exists()) f.length() else 0L } catch (_: Throwable) { 0L }
      f.writeBytes(data)
      try { f.setLastModified(System.currentTimeMillis()) } catch (_: Throwable) {}
      setFileTotal(fileTotal() - old + data.size.toLong())
      diskPuts++
      pruneFile(dir)
    } catch (e: Throwable) {
      lastError = e.javaClass.simpleName
    }
  }

  private fun pruneFile(dir: File) {
    try {
      val limit = limitBytes()
      if (limit <= 0L) return
      var total = fileTotal()
      if (total <= limit) return
      val files = try { dir.listFiles()?.sortedBy { it.lastModified() } } catch (_: Throwable) { null } ?: return
      for (f in files) {
        if (total <= limit) break
        val len = try { f.length() } catch (_: Throwable) { 0L }
        try { if (f.delete()) total -= len } catch (_: Throwable) {}
      }
      setFileTotal(total)
    } catch (_: Throwable) {}
  }

  private fun docEnt(key: String): DocEnt? {
    try {
      val now = System.currentTimeMillis()
      if (now - docIdsAt > DOC_REFRESH_MS) refreshDocMap(false)
      return docIds[key]
    } catch (_: Throwable) { return null }
  }

  private fun refreshDocMap(force: Boolean) {
    try {
      val ctx = appCtx ?: return
      val tree = treeUri() ?: return
      val now = System.currentTimeMillis()
      if (!force && now - docIdsAt <= DOC_REFRESH_MS) return
      docIdsAt = now
      val parentId = DocumentsContract.getTreeDocumentId(tree)
      val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId)
      val projection = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED)
      var total = 0L
      val fresh = HashMap<String, DocEnt>()
      try {
        ctx.contentResolver.query(children, projection, null, null, null)?.use { c ->
          val iId = c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
          val iName = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
          val iSize = c.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
          val iMod = c.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
          while (c.moveToNext()) {
            val docId = try { if (iId >= 0) c.getString(iId) else null } catch (_: Throwable) { null } ?: continue
            val name = try { if (iName >= 0) c.getString(iName) else null } catch (_: Throwable) { null } ?: continue
            if (!name.endsWith(".j2c")) continue
            val key = name.removeSuffix(".j2c")
            if (safeKey(key) == null) continue
            val size = try { if (iSize >= 0) c.getLong(iSize) else 0L } catch (_: Throwable) { 0L }
            val mod = try { if (iMod >= 0) c.getLong(iMod) else 0L } catch (_: Throwable) { 0L }
            fresh[key] = DocEnt(docId, size, mod)
            total += size
          }
        }
      } catch (e: Throwable) {
        lastError = e.javaClass.simpleName
        return
      }
      docIds.clear()
      docIds.putAll(fresh)
      setFileTotal(total)
    } catch (_: Throwable) {}
  }

  private fun putSaf(key: String, data: ByteArray) {
    try {
      val ctx = appCtx ?: return
      val tree = treeUri() ?: return
      val parentId = DocumentsContract.getTreeDocumentId(tree)
      val parent = DocumentsContract.buildDocumentUriUsingTree(tree, parentId)
      try {
        val old = docEnt(key)
        if (old != null) {
          val oldDoc = DocumentsContract.buildDocumentUriUsingTree(tree, old.docId)
          try { DocumentsContract.deleteDocument(ctx.contentResolver, oldDoc) } catch (_: Throwable) {}
          setFileTotal(fileTotal() - old.size)
        }
      } catch (_: Throwable) {}
      val created = DocumentsContract.createDocument(ctx.contentResolver, parent, "image/x-j2c", key + ".j2c")
      if (created == null) return
      ctx.contentResolver.openOutputStream(created)?.use { it.write(data) }
      setFileTotal(fileTotal() + data.size.toLong())
      refreshDocMap(true)
      diskPuts++
      pruneSaf(ctx, tree)
    } catch (e: Throwable) {
      lastError = e.javaClass.simpleName
    }
  }

  private fun pruneSaf(ctx: Context, tree: Uri) {
    try {
      val limit = limitBytes()
      if (limit <= 0L) return
      var total = fileTotal()
      if (total <= limit) return
      val ordered = docIds.entries.sortedBy { it.value.modified }
      val gone = ArrayList<String>()
      for (e in ordered) {
        if (total <= limit) break
        val doc = DocumentsContract.buildDocumentUriUsingTree(tree, e.value.docId)
        try { if (DocumentsContract.deleteDocument(ctx.contentResolver, doc)) total -= e.value.size } catch (_: Throwable) {}
        gone.add(e.key)
      }
      for (k in gone) docIds.remove(k)
      setFileTotal(total)
      refreshDocMap(true)
    } catch (_: Throwable) {}
  }

  fun statusLine(): String {
    return try {
      if (!enabled()) return "TEX-DISK off"
      val mb = fileTotal().toDouble() / 1048576.0
      val mode = if (useSaf()) "carpeta" else "interna"
      val dir = if (useSaf()) {
        try { treeUri()?.lastPathSegment?.takeLast(24) ?: "?" } catch (_: Throwable) { "?" }
      } else "cacheDir/textures"
      "TEX-DISK modo=" + mode + " usadasMB=" + "%.1f".format(mb) + " topeMB=" + GfxSettings.textureDiskCacheMB + " hits=" + diskHits + " puestos=" + diskPuts + " dir=" + dir + " err=" + lastError
    } catch (_: Throwable) { "TEX-DISK error" }
  }
}
