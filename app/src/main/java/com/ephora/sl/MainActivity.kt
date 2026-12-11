package com.ephora.sl
import android.content.ClipData
import android.content.ClipboardManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.opengl.GLSurfaceView
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.*
import android.content.res.Configuration
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.drawerlayout.widget.DrawerLayout
import com.ephora.sl.ui.JoystickView
import com.ephora.sl.ui.LoadingScreen
import com.ephora.sl.ui.MoreMenu
import com.ephora.sl.ui.PanelHost
import com.ephora.sl.ui.TopBar
import com.ephora.sl.ui.panels.AvatarPanel
import com.ephora.sl.ui.panels.ChatPanel
import com.ephora.sl.ui.panels.FriendsPanel
import com.ephora.sl.ui.panels.GroupsPanel
import com.ephora.sl.ui.panels.InventoryPanel
import com.ephora.sl.ui.panels.LandmarksPanel
import com.ephora.sl.ui.panels.MapPanel
import com.ephora.sl.ui.panels.ObjectPanel
import com.ephora.sl.ui.panels.OutfitsPanel
import com.ephora.sl.ui.panels.SearchPanel
import com.ephora.sl.ui.panels.SettingsPanel
import kotlinx.coroutines.*
import java.io.File
import java.text.SimpleDateFormat
import java.util.*
class MainActivity : ComponentActivity() {
  val scope = MainScope()
  var lastOut = "sin login aun"
  var lastUser = ""
  var lastGrid = ""
  var lastStart = ""
  var lastCaps = "sin probar"
  var lastUdp = "sin probar"
  var inWorld = false
  var sesionFlag = "?"
  var mundoT0 = 0L
  var advBeat = 0
  var gfxOpenLatch = "?"
  var gfxExitLatch = "?"
  var opening3d = false
  @Volatile var uiBeatMs = 0L
  var uiBeatH: android.os.Handler? = null
  var uiBeatR: Runnable? = null
  var bgTx0 = 0L
  var refreshUi: (() -> Unit)? = null
  // 7.80: carcasa UI (PanelHost, LoadingScreen, TopBar).
  var panelHost: PanelHost? = null
  var loadingScreen: LoadingScreen? = null
  var topBar: TopBar? = null
  // 7.94: selector de carpeta para la caché de texturas en disco (SAF).
  private var folderPicker: androidx.activity.result.ActivityResultLauncher<Uri?>? = null
  override fun onConfigurationChanged(nueva: Configuration) {
    super.onConfigurationChanged(nueva)
    // 7.80: al girar, el panel abierto se reancla (lateral <-> bottom sheet)
    // sin recrear la activity ni tocar el mundo o el circuito UDP.
    try { panelHost?.onOrientationChanged() } catch(_: Throwable) {}
    try { topBar?.applyOrientation(nueva.orientation == Configuration.ORIENTATION_PORTRAIT) } catch(_: Throwable) {}
  }
  override fun onPause() {
    super.onPause()
    try { AgentLoop.setJoystick(0f, 0f) } catch(_: Throwable) {}
    try { findViewById<GLSurfaceView>(R.id.surface3d)?.onPause() } catch(_: Throwable) {}
    try { if (inWorld) bgTx0 = AgentLoop.tx } catch(_: Throwable) {}
  }
  override fun onWindowFocusChanged(foco: Boolean) {
    super.onWindowFocusChanged(foco)
    try { if (foco) applyFullscreen() } catch(_: Throwable) {}
  }
  override fun onResume() {
    super.onResume()
    try { applyFullscreen() } catch(_:Throwable) {}
    try { findViewById<GLSurfaceView>(R.id.surface3d)?.let { it.onResume(); it.requestRender() } } catch(_: Throwable) {}
    try {
      if (inWorld) {
        val ahora = AgentLoop.tx
        val eqVivo = AgentLoop.running && EventQueue.EQLoop.running && EphoraService.running
        if (!EphoraService.running) inWorld = false
        lastUdp = (lastUdp + "\nBG-OK auTxAntes=" + bgTx0 + " auTxAhora=" + ahora + " eqVivo=" + (if (eqVivo) "si" else "no")).takeLast(4000)
        try { refreshUi?.invoke() } catch(_: Throwable) {}
      }
    } catch(_: Throwable) {}
  }
  fun vis(v: View): String {
    val s = when (v.visibility) { View.VISIBLE -> "VISIBLE"; View.GONE -> "GONE"; else -> "INVISIBLE" }
    return s + " h=" + v.height
  }
  // 7.95: pantalla completa de juego (la barra de notificaciones no debe
  // aparecer). Se aplica al crear, al volver y al recuperar el foco (el
  // gesto de borde la muestra un momento y el modo sticky la oculta solo).
  fun applyFullscreen() {
    try { window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN) } catch(_: Throwable) {}
    try { window.clearFlags(WindowManager.LayoutParams.FLAG_FORCE_NOT_FULLSCREEN) } catch(_: Throwable) {}
    try { actionBar?.hide() } catch(_: Throwable) {}
    try {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        try { window.setDecorFitsSystemWindows(false) } catch(_: Throwable) {}
        try { window.insetsController?.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars()) } catch(_: Throwable) {}
        try { window.insetsController?.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE } catch(_: Throwable) {}
      } else {
        try { window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN } catch(_: Throwable) {}
      }
    } catch(_: Throwable) {}
  }
  override fun onCreate(s: Bundle?) {
    super.onCreate(s)
    try { applyFullscreen() } catch(_: Throwable) {}
    setContentView(R.layout.activity_main)
    // 7.84 D2: cargar los ajustes gráficos guardados y aplicarlos a las
    // constantes ANTES de que el mundo arranque (los workers de texturas
    // y la caché se crean con estos valores).
    try { GfxSettings.load(this); WorldRenderConfig.applyGfxSettings() } catch(_: Throwable) {}
    // 7.96: el tamaño de UI guardado se aplica tras cablear la TopBar (ver abajo).
    // 7.94: iniciar la caché de texturas en disco (lee carpeta y tope).
    try { TexDiskCache.refresh(this@MainActivity) } catch(_: Throwable) {}
    // 8.02: iniciar la caché de mallas en disco (cacheDir/meshes junto a texturas; 8.03).
    try { MeshDiskCache.init(this@MainActivity) } catch(_: Throwable) {}
    try {
      val cf = java.io.File(filesDir, "crash-prev.txt")
      if (cf.exists()) {
        val txt = try { cf.readText() } catch(_: Throwable) { "" }
        try { cf.delete() } catch(_: Throwable) {}
        if (txt.isNotBlank()) lastOut = "CRASH-PREVIO\n" + txt.take(3000) + "\n" + lastOut
      }
    } catch(_: Throwable) {}
    try {
      val uf = java.io.File(filesDir, "ui-freeze.txt")
      if (uf.exists()) {
        val txt = try { uf.readText() } catch(_: Throwable) { "" }
        try { uf.delete() } catch(_: Throwable) {}
        if (txt.isNotBlank()) lastUdp = ("UI-FREEZE-PREVIO\n" + txt.take(3000) + "\n" + lastUdp).takeLast(12000)
      }
    } catch(_: Throwable) {}
    try {
      val prevH = Thread.getDefaultUncaughtExceptionHandler()
      Thread.setDefaultUncaughtExceptionHandler { t, e ->
        try {
          val sb = StringBuilder()
          sb.append(e::class.java.name + " msg=" + (e.message ?: "sin-mensaje") + " hilo=" + t.name + "\n")
          for (s in e.stackTrace.take(30)) sb.append("  at " + s.toString() + "\n")
          java.io.File(filesDir, "crash-prev.txt").writeText(sb.toString().take(4000))
        } catch(_: Throwable) {}
        try { prevH?.uncaughtException(t, e) } catch(_: Throwable) {}
      }
    } catch(_: Throwable) {}
    val drawer = findViewById<DrawerLayout>(R.id.drawer)
    // 7.80: carcasa UI — todos los paneles se inflan al arrancar (para que
    // los findViewById de chat/consola los encuentren) y se mantienen GONE
    // hasta que el PanelHost abre uno.
    val panelSlot = findViewById<FrameLayout>(R.id.panelSlot)
    val host = PanelHost(this@MainActivity, panelSlot)
    panelHost = host
    val mapPanel = MapPanel(this@MainActivity)
    val inventoryPanel = InventoryPanel(this@MainActivity)
    val searchPanel = SearchPanel(this@MainActivity)
    val outfitsPanel = OutfitsPanel(this@MainActivity)
    val landmarksPanel = LandmarksPanel(this@MainActivity)
    val chatPanel = ChatPanel(this@MainActivity)
    val groupsPanel = GroupsPanel(this@MainActivity)
    val friendsPanel = FriendsPanel(this@MainActivity)
    val settingsPanel = SettingsPanel(this@MainActivity)
    // 7.94: selector SAF de carpeta de caché (permiso persistente para que
    // sobreviva a reinicios; sin permiso persistido se usa la interna).
    try {
      folderPicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        try {
          if (uri != null) {
            val flags = android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            try { contentResolver.takePersistableUriPermission(uri, flags) } catch (_: Throwable) {}
            GfxSettings.textureCacheFolderUri = uri.toString()
            try { GfxSettings.save(this@MainActivity) } catch (_: Throwable) {}
            try { TexDiskCache.refresh(null) } catch (_: Throwable) {}
            try { settingsPanel.refresh() } catch (_: Throwable) {}
            try { Toast.makeText(this@MainActivity, "Carpeta de caché guardada", Toast.LENGTH_SHORT).show() } catch (_: Throwable) {}
          }
        } catch (_: Throwable) {}
      }
    } catch (_: Throwable) {}
    try { settingsPanel.onPickFolder = { try { folderPicker?.launch(null) } catch (_: Throwable) {} } } catch (_: Throwable) {}
    val objectPanel = ObjectPanel(this@MainActivity)
    val avatarPanel = AvatarPanel(this@MainActivity)
    for (p in listOf(mapPanel, inventoryPanel, searchPanel, outfitsPanel, landmarksPanel, chatPanel, groupsPanel, friendsPanel, settingsPanel, objectPanel, avatarPanel)) {
      try { p.bind(layoutInflater); host.addPanel(p) } catch(_: Throwable) {}
    }
    fun openPanelUi(id: String) {
      try {
        if (!inWorld && (id == "map" || id == "chat" || id == "friends" || id == "groups" || id == "object" || id == "avatar")) {
          Toast.makeText(this@MainActivity, "Entra al mundo primero", Toast.LENGTH_SHORT).show()
          return
        }
        host.openPanel(id)
      } catch(_: Throwable) {}
    }
    val loading = LoadingScreen(findViewById(R.id.loadingScreen))
    loadingScreen = loading
    // 7.96: la barra superior (TopBar icono-fila) se cablea tras homeDialog/
    // showMore (los callbacks los usan); ver bloque TopBar más abajo.
    val loginView = findViewById<View>(R.id.loginView)
    val userFull = findViewById<EditText>(R.id.userFull)
    val userLopt = findViewById<EditText>(R.id.userLopt)
    val pw = findViewById<EditText>(R.id.pw)
    val chkShow = findViewById<CheckBox>(R.id.chkShow)
    val chkRemember = findViewById<CheckBox>(R.id.chkRemember)
    val btnEnter = findViewById<Button>(R.id.btnEnter)
    val prog = findViewById<View>(R.id.prog)
    val phase = findViewById<TextView>(R.id.phase)
    val loginMenu = findViewById<Button>(R.id.loginMenu)
    val chatInput = findViewById<EditText>(R.id.chatInput)
    val btnSend = findViewById<Button>(R.id.btnSend)
    val btnRetry = findViewById<Button>(R.id.btnRetry)
    val view3d = findViewById<View>(R.id.view3d)
    val surface3d = findViewById<GLSurfaceView>(R.id.surface3d)
    val btnRun = findViewById<Button>(R.id.btnRun)
    val btnJump = findViewById<ImageButton>(R.id.btnJump)
    // Register the renderer while the GLSurfaceView is still hidden. If setRenderer()
    // runs only after revealing this SurfaceView, Android may deliver surfaceCreated
    // before GLSurfaceView has a GLThread to receive it; a later activity resume then
    // appears to "fix" the screen by creating a fresh surface.
    var renderer3d: SlWorldRenderer? = SlWorldRenderer(this@MainActivity)
    try { renderer3d?.prepare(surface3d) } catch(_: Throwable) {}
    val streamDevId = try { StreamBridge.devId(this@MainActivity) } catch(_: Throwable) { "nodev" }
    fun snap(): StreamBridge.Snap? {
      return try {
        if (!inWorld) return null
        val edad = ((if (mundoT0 > 0L) ((System.currentTimeMillis() - mundoT0) / 1000L).toString() else "?"))
        val txt = try { lastUdp.takeLast(12000) } catch(_: Throwable) { "" }
        val sum = try { txt.lines().take(3).joinToString("\n")} catch(_: Throwable) { "" }
        StreamBridge.Snap(BuildConfig.VERSION_NAME, try { phase.text.toString() } catch(_: Throwable) { "?" }, edad, txt, sum)
      } catch(_: Throwable) { null }
    }
    fun bootSnap(): StreamBridge.Snap? {
      return try {
        val txt = try { "EPHORA arranque app=" + BuildConfig.VERSION_NAME + " ndk=" + NdkCore.helloSafe() + " device=" + Build.MANUFACTURER + " " + Build.MODEL + " sdk=" + Build.VERSION.SDK_INT + " grid=" + lastGrid } catch(_: Throwable) { "EPHORA arranque" }
        StreamBridge.Snap(BuildConfig.VERSION_NAME, "arranque", "?", txt, txt)
      } catch(_: Throwable) { null }
    }
    fun snapOrBoot(): StreamBridge.Snap? {
      return try { snap() ?: bootSnap() } catch(_: Throwable) { null }
    }
    val chatListScroll = findViewById<ScrollView>(R.id.chatListScroll)
    val chatList = findViewById<LinearLayout>(R.id.chatList)
    val convBar = findViewById<View>(R.id.convBar)
    val btnBack = findViewById<Button>(R.id.btnBack)
    val convTitle = findViewById<TextView>(R.id.convTitle)
    val inputRow = findViewById<View>(R.id.inputRow)
    val chatScroll = findViewById<ScrollView>(R.id.chatScroll)
    val chatLog = findViewById<TextView>(R.id.chatLog)
    val btnEndReporte = findViewById<Button>(R.id.btnEndReporte)
    val streamDev = findViewById<TextView>(R.id.streamDev)
    val btnStream = findViewById<Button>(R.id.btnStream)
    val btnSubir = findViewById<Button>(R.id.btnSubir)
    var openConv: String? = null
    var uiListaAvisada = false
    var consolaSucia = false
    val console = findViewById<TextView>(R.id.console)
    val btnCopy = findViewById<Button>(R.id.btnCopy)
    val btnShare = findViewById<Button>(R.id.btnShare)
    val btnSave = findViewById<Button>(R.id.btnSave)
    val btnTech = findViewById<Button>(R.id.btnTech)
    val techBox = findViewById<View>(R.id.techBox)
    val techUser = findViewById<TextView>(R.id.techUser)
    val chkHash = findViewById<CheckBox>(R.id.chkHash)
    val start = findViewById<EditText>(R.id.start)
    val mfa = findViewById<EditText>(R.id.mfa)
    val variant = findViewById<Spinner>(R.id.variant)
    val chkOk = findViewById<CheckBox>(R.id.chkOk)
    val btn = findViewById<Button>(R.id.btnLoginReal)
    val btnGet = findViewById<Button>(R.id.btnGet)
    val btnCaps = findViewById<Button>(R.id.btnCaps)
    val btnUdp = findViewById<Button>(R.id.btnUdp)
    variant.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, listOf("XML-A (agree 0)", "XML-B (agree 1 + id0)"))
    variant.setSelection(1)
    chkShow.setOnCheckedChangeListener { _, on -> pw.inputType = if (on) 144 else 129 }
    // 7.88: el usuario se guarda al pulsar ENTRAR y se restaura al abrir
    // la app (tras cerrar sesion o cerrar la app). La password jamas se guarda.
    fun saveLogin() {
      try {
        val lp = getSharedPreferences("ephora_login", MODE_PRIVATE)
        if (chkRemember.isChecked) {
          lp.edit().putString("userFull", userFull.text.toString()).putString("userLopt", userLopt.text.toString()).putString("start", start.text.toString()).putBoolean("remember", true).apply()
        } else {
          lp.edit().clear().apply()
        }
      } catch(_: Throwable) {}
    }
    try { chkRemember.isChecked = getSharedPreferences("ephora_login", MODE_PRIVATE).getBoolean("remember", true) } catch(_: Throwable) {}
    try { userFull.setText(getSharedPreferences("ephora_login", MODE_PRIVATE).getString("userFull", "") ?: "") } catch(_: Throwable) {}
    try { userLopt.setText(getSharedPreferences("ephora_login", MODE_PRIVATE).getString("userLopt", "") ?: "") } catch(_: Throwable) {}
    try { start.setText(getSharedPreferences("ephora_login", MODE_PRIVATE).getString("start", "") ?: "") } catch(_: Throwable) {}
    fun hold(b: View, bit: Int) {
      b.setOnTouchListener { _, ev ->
        when (ev.action) {
          android.view.MotionEvent.ACTION_DOWN -> { AgentLoop.controlFlags = AgentLoop.controlFlags or bit; true }
          android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> { AgentLoop.controlFlags = AgentLoop.controlFlags and bit.inv(); true }
          else -> false
        }
      }
    }
    // 7.81: palanca FIJA (antes flotante) -> path analógico existente (setJoystick).
    // La base vive siempre en el mismo sitio (centro de su zona 160x160 dp,
    // abajo a la izquierda); ya no aparece/desaparece ni se corta en vertical.
    // Las 4 flechas fijas ya no existen.
    try {
      val joy = findViewById<JoystickView>(R.id.joystickView)
      joy.onMove = { x, y -> try { AgentLoop.setJoystick(x, y) } catch(_: Throwable) {} }
      // 8.19: la palanca vive por encima del GLSurfaceView (reporte 8.18:
      // mueve el avatar al arrastrar: setJoystick -> tick 50 Hz ->
      // lastMovementFlags/avatarYaw -> AgentUpdate 10 Hz continuo).
      try { joy.bringToFront() } catch(_: Throwable) {}
    } catch(_: Throwable) {}
    // 8.26 (punto 5): toggle real de vuelo (AGENT_CONTROL_FLY 0x2000 en
    // AgentUpdate). En vuelo: btnJump (0x10) = subir, joystick abajo a fondo = bajar.
    try {
      val fly = findViewById<ImageButton>(R.id.btnFly)
      fun paintFly() {
        try { fly.isSelected = AgentLoop.flyToggle } catch(_: Throwable) {}
        try { fly.alpha = if (AgentLoop.flyToggle) 1f else 0.6f } catch(_: Throwable) {}
      }
      paintFly()
      fly.setOnClickListener {
        AgentLoop.flyToggle = !AgentLoop.flyToggle
        paintFly()
        Toast.makeText(
          this@MainActivity,
          if (AgentLoop.flyToggle) "Vuelo activado: mantén SALTAR para subir, palanca abajo a fondo para bajar"
          else "Vuelo desactivado",
          Toast.LENGTH_SHORT
        ).show()
      }
    } catch(_: Throwable) {}
    // Saltar: mismo mecanismo hold() que la palanca, bit UP_POS (0x10)
    // mientras se mantiene pulsado; el sim hace el resto (sin animación
    // ni física de salto en el cliente).
    hold(btnJump, 0x10)
    // Correr: toggle que se ve hundido (fondo cian + texto oscuro)
    // cuando está encendido, con texto ON/OFF.
    btnRun.setOnClickListener {
      AgentLoop.runToggle = !AgentLoop.runToggle
      val on = AgentLoop.runToggle
      btnRun.text = if (on) "ON" else "OFF"
      btnRun.isSelected = on
      try { btnRun.setTextColor(if (on) 0xFF0B1020.toInt() else 0xFF22D3EE.toInt()) } catch(_: Throwable) {}
    }
    // 7.96: zoom explícito ELIMINADO (orden UI del usuario: sin
    // botones +/-; el pinch sigue disponible en el renderer).
    val chatRing = mutableListOf<String>()
    // Anillo propio de 20 líneas de movimiento: el flood de texturas
    // expulsaba AU-ENVIA/MOV/POS-RECON del anillo general (12k chars).
    val movRing = mutableListOf<String>()
    // 7.79: resumen fijo del handshake (handshake=si/no, mv=si/no). El
    // ---udp--- es un anillo de 12000 caracteres y el resumen del handshake
    // se perdía por el spam de ACK/FULL-PARENT; este latch no se borra.
    var udpHsLatch = "UDP-HS sin-handshake"
    fun noteHs(s: String) {
      try {
        if (s.contains("handshake=")) udpHsLatch = s.substringBefore(" hex=").take(300)
      } catch(_: Throwable) {}
    }
    val chatLines = mutableListOf<String>()
    fun convName(id: String): String {
      if (id == "local") return "LOCAL"
      try { ChatManager.buddyNames[id.lowercase()]?.let { return it } } catch(_: Throwable) {}
      try { if (ChatManager.imReplyUuid.equals(id, ignoreCase = true) && ChatManager.imReplyName.isNotBlank()) return ChatManager.imReplyName } catch(_: Throwable) {}
      return id.take(8)
    }
    fun addRow(box: LinearLayout, text: String, open: () -> Unit) {
      try {
        val b = Button(this@MainActivity)
        b.text = text
        b.textSize = 13f
        b.setTextColor(0xFFE8EDF7.toInt())
        try { b.background = getDrawable(R.drawable.btn_dark) } catch(_: Throwable) {}
        b.setOnClickListener { try { open() } catch(_: Throwable) {} }
        box.addView(b)
      } catch(_: Throwable) {}
    }
    fun renderChat() {
      try {
        val id = openConv ?: return
        var title = convName(id)
        if (id != "local") {
          try { if (ChatManager.imTyping.containsKey(id.lowercase())) title += " (escribe...)" } catch(_: Throwable) {}
        }
        convTitle.text = title
        chatLog.text = if (id == "local") {
          if (chatLines.isEmpty()) "(sin mensajes aun)" else chatLines.joinToString("\n")
        } else {
          val h = ChatManager.imThreadGet(id)
          if (h.isEmpty()) "(sin mensajes con " + convName(id) + ")" else h.joinToString("\n")
        }
        chatScroll.post { chatScroll.fullScroll(View.FOCUS_DOWN) }
      } catch(_: Throwable) {}
    }
    fun openConversation(id: String) {
      openConv = id
      if (id != "local") {
        ChatManager.imReplyUuid = id
        if (ChatManager.imReplyName.isBlank()) { try { ChatManager.imReplyName = convName(id) } catch(_: Throwable) {} }
        try { ChatManager.imUnreadClear(id) } catch(_: Throwable) {}
      }
      try {
        chatListScroll.visibility = View.GONE
        convBar.visibility = View.VISIBLE
        chatScroll.visibility = View.VISIBLE
        inputRow.visibility = View.VISIBLE
      } catch(_: Throwable) {}
      renderChat()
    }
    fun renderChatList() {
      try {
        if (openConv != null) return
        try { val want = 1 + (try { ChatManager.imThreads.keys.size } catch(_: Throwable) { 0 }); if (want > 0 && chatList.childCount == want) return } catch(_: Throwable) {}
        chatList.removeAllViews()
        val lastLocal = try { chatLines.lastOrNull() ?: "(chat de proximidad)" } catch(_: Throwable) { "" }
        addRow(chatList, "LOCAL\n" + lastLocal.take(80)) { openConversation("local") }
        val keys = try { ChatManager.imThreads.keys.toList() } catch(_: Throwable) { emptyList<String>() }
        for (k in keys) {
          val nm = convName(k)
          val last = try { ChatManager.imThreadGet(k).lastOrNull() ?: "" } catch(_: Throwable) { "" }
          val un = try { ChatManager.imUnread[k.lowercase()] ?: 0 } catch(_: Throwable) { 0 }
          var t = nm + (if (un > 0) " (" + un + ")" else "")
          try { if (ChatManager.imTyping.containsKey(k.lowercase())) t += " \u2014 escribe..." } catch(_: Throwable) {}
          t += "\n" + last.take(80)
          addRow(chatList, t) { openConversation(k) }
        }
      } catch(_: Throwable) {}
    }
    fun renderEndDrawer() {
      // 7.80: el drawer END ya no existe; los chats abiertos viven en el
      // panel de Chat y los amigos en el panel de Amigos. Solo refrescarlos.
      try { friendsPanel.refresh() } catch(_: Throwable) {}
      try { chatPanel.refresh() } catch(_: Throwable) {}
    }
    fun showList() {
      openConv = null
      try {
        chatListScroll.visibility = View.VISIBLE
        convBar.visibility = View.GONE
        chatScroll.visibility = View.GONE
        inputRow.visibility = View.GONE
      } catch(_: Throwable) {}
      renderChatList()
      try { renderEndDrawer() } catch(_: Throwable) {}
    }
    // 7.83: buildReport() partido en secciones con nombre (antes era una
    // sola línea gigante). Contenido idéntico salvo: sin la línea de
    // pruebas sintéticas (D1), CAPS-TEX cableado (D5), línea region=,
    // línea TEX-PLAN, y ImageAssets.status() una sola vez (la que vive
    // dentro de gfxLine(); la de PING-ESTADO era duplicada). La versión
    // hardcodeada antigua (D4) ya no existe en ningún Snap/SessionSnap:
    // todos usan BuildConfig.VERSION_NAME.
    fun buildReport(): String {
      val df = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US)
      val sb = StringBuilder()
      // Cabecera.
      sb.append("EPHORA DEBUG ").append(df.format(Date()))
      sb.append("\napp=").append(BuildConfig.VERSION_NAME)
      sb.append("\nndk=").append(NdkCore.helloSafe())
      sb.append("\ndevice=").append(Build.MANUFACTURER).append(" ").append(Build.MODEL)
      sb.append(" sdk=").append(Build.VERSION.SDK_INT)
      sb.append("\ngrid=").append(lastGrid)
      sb.append("\n").append(try { AgentLoop.regionLine() } catch(_: Throwable) { "region=? handle=?" })
      sb.append("\nuser=").append(lastUser.replace("\"", ""))
      sb.append("\nstart=").append(lastStart)
      sb.append("\nsesion=").append(sesionFlag)
      sb.append(" circuitoEdadS=").append(if (mundoT0 > 0L) ((System.currentTimeMillis() - mundoT0) / 1000L).toString() else "?")
      sb.append("\nfase=").append(phase.text)
      // Login y caps.
      sb.append("\n---login---\n").append(lastOut)
      sb.append("\n---caps---\n").append(lastCaps)
      sb.append("\n").append(try { CapsManager.textureCapsStatus() } catch(_: Throwable) { "CAPS-TEX error" })
      // UDP y chat.
      sb.append("\n---udp---\n").append(udpHsLatch).append("\n").append(lastUdp)
      sb.append("\nCHAT-RX-ESTADO n=").append(ChatManager.rxCount)
      sb.append("\nIM-RX-ESTADO n=").append(ChatManager.imRxCount)
      sb.append("\n---chat---\n").append(chatRing.joinToString("\n"))
      sb.append("\nACK-COUNT n=").append(ChatManager.ackTxTotal).append(" rxmsg=").append(ChatManager.ackTotal)
      sb.append("\n").append(AgentLoop.nearLine)
      sb.append("\n").append(AgentLoop.coarseRateLine())
      sb.append("\n").append(AgentLoop.destLine)
      sb.append("\nTHROTTLE-ESTADO ").append(AgentLoop.throttleLine())
      sb.append("\n").append(PrimDecoder.respLine())
      // Movimiento.
      sb.append("\n---movimiento---\n").append(movRing.joinToString("\n"))
      sb.append("\nCAM-INTERES ").append(AgentLoop.camReport())
      sb.append("\n").append(AgentLoop.ownAvatarLine())
      sb.append("\n").append(AvatarAppearanceState.bakedLine()).append(" | ").append(try { renderer3d?.sunState() ?: "sin-3d" } catch(_: Throwable) { "sin-3d" })
      sb.append("\nPING-ESTADO tx=").append(AgentLoop.pingTx).append(" ultimo=").append(AgentLoop.lastPingId)
      sb.append("\n").append(try { AgentLoop.bakeEstadoLine() } catch(_: Throwable) { "BAKE-ESTADO error" })
      sb.append("\\nLOGIN-UI tarjeta userFull=").append(vis(userFull)).append(" pw=").append(vis(pw)).append(" btnEnter=").append(vis(btnEnter)).append(" loginView=").append(vis(loginView)).append(" view3d=").append(vis(view3d)).append(" panel=").append(try { panelHost?.currentId() ?: "-" } catch(_: Throwable) { "?" })
      sb.append("\n").append(UdpCircuit.rxCountLine()).append("STREAM streamDev=").append(streamDevId).append(" ").append(StreamBridge.lastState)
      // GFX y escena.
      sb.append("\n---gfx---\n").append(try { renderer3d?.gfxLine() ?: (if (gfxExitLatch != "?") "3D-cerrado " + gfxExitLatch else if (gfxOpenLatch != "?") "3D-cerrado " + gfxOpenLatch else "3D-cerrado") } catch(_: Throwable) { "GFX-DIAG error" })
      sb.append("\n").append(try { renderer3d?.frameCpuLine() ?: "FRAME-CPU sin-3d" } catch(_: Throwable) { "FRAME-CPU error" })
      sb.append("\nTERRA nPk=").append(TerrainMesh.nPk).append(" patches=").append(TerrainMesh.patchesGot()).append("/256 ").append(TerrainMesh.coverageStatus()).append(" min=").append(TerrainMesh.minH).append(" max=").append(TerrainMesh.maxH)
      sb.append("\n").append(PrimDecoder.meshStatus())
      sb.append("\nPRIMS-DEC terse=").append(PrimDecoder.nTerse).append("/").append(PrimDecoder.nObjTerse).append("(q=").append(PrimDecoder.nTerseQ).append(" f=").append(PrimDecoder.nTerseF).append(") comp=").append(PrimDecoder.nComp).append("/").append(PrimDecoder.nObjComp).append(" full=").append(PrimDecoder.nFull).append("/").append(PrimDecoder.nObjFull).append(" cached=").append(PrimDecoder.nCached).append(" kill=").append(PrimDecoder.nKill)
      sb.append("\n").append(PrimDecoder.estadoFijo())
      sb.append("\n").append(AgentLoop.descTop())
      // 7.85 animación: estado RX/pose/descarga/esqueleto en el reporte.
      sb.append("\n").append(try { AvatarAnimationState.status() } catch(_: Throwable) { "ANIM-RX error" })
      sb.append("\n").append(try { AvatarAnimator.status() } catch(_: Throwable) { "ANIM-POSE error" })
      sb.append("\n").append(try { AvatarAnimator.selfFallbackLine() } catch(_: Throwable) { "SELF-ANIM error" })
      sb.append("\n").append(try { AnimAssetFetcher.status() } catch(_: Throwable) { "ANIM-FETCH error" })
      sb.append("\n").append(try { AvatarSkeleton.status() } catch(_: Throwable) { "SKEL error" })
      sb.append("\n").append(AgentLoop.imgPendiente())
      sb.append("\n").append(try { AgentLoop.lastTexPlanLine } catch(_: Throwable) { "TEX-PLAN error" })
      sb.append("\n").append(AgentLoop.terrenoPend())
      sb.append("\n").append(ImageAssets.pendingTop())
      sb.append("\n").append(PrimDecoder.pubLine())
      sb.append("\nADV-PUB ").append(PrimDecoder.pubDiffLatch)
      sb.append("\n").append(PrimDecoder.advSceneLine())
      sb.append("\n").append(PrimDecoder.shapeMuestra())
      sb.append("\n").append(PrimDecoder.fullTexLine())
      sb.append("\n").append(PrimDecoder.advReqLatch)
      sb.append("\n").append(try { renderer3d?.frameLine() ?: "ADV-FRAME sin-3d" } catch(_: Throwable) { "ADV-FRAME error" })
      sb.append("\n").append(PrimDecoder.censoLine())
      sb.append("\n").append(PrimDecoder.tiposLine())
      sb.append("\n---fin---")
      return sb.toString()
    }
    fun snapSession(): StreamBridge.SessionSnap? {
      return try {
        val s = LoginManager.Session
        if (s.agentId.isBlank()) return null
        val req = try { Regex("reqId=(\\S+)").findAll(lastOut).lastOrNull()?.groupValues?.getOrNull(1) ?: "?" } catch(_: Throwable) { "?" }
        val head = try { buildReport().lines().take(40).joinToString(" | ") } catch(_: Throwable) { "" }
        StreamBridge.SessionSnap(BuildConfig.VERSION_NAME, req, try { s.agentId.takeLast(4) } catch(_: Throwable) { "?" }, try { s.seedCap.takeLast(4) } catch(_: Throwable) { "?" }, try { CapsManager.capsCount } catch(_: Throwable) { -1 }, try { s.simPort } catch(_: Throwable) { -1 }, head)
      } catch(_: Throwable) { null }
    }

    fun refreshConsole() {
      try { console.text = buildReport().takeLast(12000) } catch(_: Throwable) {}
      try { if (!uiListaAvisada && openConv == null && inWorld && chatList.childCount == 0) { uiListaAvisada = true; lastUdp = (lastUdp + "\nUI-LISTA-VACIA").takeLast(12000) } } catch(_: Throwable) {}
      try {
        val id = openConv
        if (id != null) {
          var title = convName(id)
          if (id != "local" && ChatManager.imTyping.containsKey(id.lowercase())) title += " (escribe...)"
          convTitle.text = title
        }
      } catch(_: Throwable) {}
    }
    fun setPhase(t: String) { phase.text = t; try { loadingScreen?.setStatus(t) } catch(_: Throwable) {} }
    fun updHelp() {
      val p = LoginManager.parseUser(userFull.text.toString(), userLopt.text.toString())
      techUser.text = "efectivo: "+p.first+"."+p.second+" | pwLen="+pw.text.toString().replace("\r","").replace("\n","").length+" | mfa="+(if (mfa.text.toString().filter{it.isDigit()}.length==6) "6dig" else "vacio")+" | hash="+(if (chkHash.isChecked) "lumiya16" else "full")
    }
    fun tpReentry(ip: String, port: Int, seed: String) {
      scope.launch(Dispatchers.IO) {
        // 7.80: pantalla de carga compacta durante el TP (spec §6).
        try { runOnUiThread { try { loadingScreen?.showCompact("Teleportando…") } catch(_: Throwable) {} } } catch(_: Throwable) {}
        try { lastUdp = (lastUdp + "\nTP-REENTRY " + ip + ":" + port + " seedLen=" + seed.length).takeLast(12000) } catch(_: Throwable) {}
        try { AgentLoop.stop() } catch(_: Throwable) {}
        try { EventQueue.EQLoop.stop() } catch(_: Throwable) {}
        try { PrimDecoder.reset() } catch(_: Throwable) {}
        try { TerrainMesh.reset() } catch(_: Throwable) {}
        try { TerrainComposition.reset() } catch(_: Throwable) {}
        try { LoginManager.Session.simIp = ip } catch(_: Throwable) {}
        try { LoginManager.Session.simPort = port } catch(_: Throwable) {}
        try { if (seed.isNotBlank()) LoginManager.Session.seedCap = seed } catch(_: Throwable) {}
        try { lastCaps = CapsManager.fetchSeed(LoginManager.Session.seedCap) } catch(_: Throwable) {}
        try { lastUdp = UdpCircuit.handshakeOnce(); noteHs(lastUdp) } catch(_: Throwable) {}
        try {
          val ls = EphoraService.loopScope(scope)
          // 7.81 C5: el cuerpo arranca mirando hacia la cámara (sin giro de 180° tras el TP).
          try { AgentLoop.avatarYaw = AgentLoop.cameraYaw } catch(_: Throwable) {}
          // 7.81 C8: sin handshake el sim no aceptó el circuito; no arrancar el loop.
          if (lastUdp.contains("handshake=si")) {
            try { AgentLoop.start(ls) } catch(_: Throwable) {}
          } else {
            try { lastUdp = (lastUdp + "\nTP-REENTRY sin-handshake: loop no arrancado").takeLast(12000) } catch(_: Throwable) {}
          }
          try { lastUdp = (lastUdp + "\n" + EventQueue.EQLoop.start(CapsManager.lastEqUrl, ls)).takeLast(12000) } catch(_: Throwable) {}
        } catch(_: Throwable) {}
        try { lastUdp = (lastUdp + "\nTP-REENTRY-OK").takeLast(12000) } catch(_: Throwable) {}
        try { runOnUiThread { try { loadingScreen?.hide() } catch(_: Throwable) {} } } catch(_: Throwable) {}
      }
    }
    fun tpDialog() {
      try {
        val ctx = this@MainActivity
        val lay = android.widget.LinearLayout(ctx)
        lay.orientation = android.widget.LinearLayout.VERTICAL
        val ex = android.widget.EditText(ctx); ex.hint = "grid X (numero)"
        val ey = android.widget.EditText(ctx); ey.hint = "grid Y (numero)"
        val ep = android.widget.EditText(ctx); ep.hint = "pos x,y,z (def 128,128,25)"
        lay.addView(ex); lay.addView(ey); lay.addView(ep)
        val d = android.app.AlertDialog.Builder(ctx).setTitle("Teleport").setView(lay).setPositiveButton("IR", null).setNegativeButton("HOME", null).setNeutralButton("X", null).create()
        d.show()
        try {
          d.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            try {
              val gx = ex.text.toString().trim().toLong()
              val gy = ey.text.toString().trim().toLong()
              var lx = 128f; var ly = 128f; var lz = 25f
              try { val c = ep.text.toString().trim().split(","); if (c.size >= 3) { lx = c[0].trim().toFloat(); ly = c[1].trim().toFloat(); lz = c[2].trim().toFloat() } } catch(_: Throwable) {}
              scope.launch(Dispatchers.IO) { try { AgentLoop.sendTeleportHandle(gx, gy, lx, ly, lz) } catch(_: Throwable) {} }
              try { d.dismiss() } catch(_: Throwable) {}
            } catch(_: Throwable) { try { Toast.makeText(ctx, "X/Y numericos", Toast.LENGTH_SHORT).show() } catch(_: Throwable) {} }
          }
        } catch(_: Throwable) {}
        try {
          d.getButton(android.app.AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
            scope.launch(Dispatchers.IO) { try { AgentLoop.sendTeleportHome() } catch(_: Throwable) {} }
            try { d.dismiss() } catch(_: Throwable) {}
          }
        } catch(_: Throwable) {}
      } catch(_: Throwable) {}
    }
    fun udpLog(line: String) {
      lastUdp = (lastUdp + "\n" + line).takeLast(12000)
      try {
        if (line.startsWith("AU-ENVIA") || line.startsWith("MOV ") || line.startsWith("POS-RECON") || line.startsWith("POS-COARSE") || line.startsWith("CAM-INTERES") || line.startsWith("AVATAR-PROPIO")) {
          movRing.add(line.take(200))
          while (movRing.size > 20) movRing.removeAt(0)
        }
      } catch(_: Throwable) {}
      // Texture transport is scheduled centrally by AgentLoop/TexFetch.
      try {
        if (line.startsWith("TP-FINISH")) {
          val ip = line.substringAfter("ip=").substringBefore(" ")
          val port = line.substringAfter("port=").substringBefore(" ").toInt()
          val seed = line.substringAfter("seed=")
          if (ip.isNotBlank() && port > 0 && seed.startsWith("http")) scope.launch(Dispatchers.IO) { try { tpReentry(ip, port, seed) } catch(_: Throwable) {} }
        }
      } catch(_: Throwable) {}
      try {
        if (ChatManager.ringKeep(line)) {
          chatRing.add(line.take(160))
          while (chatRing.size > 600) chatRing.removeAt(0)
        }
      } catch(_: Throwable) {}
      try { consolaSucia = true } catch(_: Throwable) {}
    }
    fun chatLogAdd(line: String) {
      chatLines.add(line)
      while (chatLines.size > 50) chatLines.removeAt(0)
      try {
        if (openConv == "local") chatLog.text = chatLines.joinToString("\n")
        chatScroll.post { chatScroll.fullScroll(View.FOCUS_DOWN) }
      } catch(_: Throwable) {}
      // 7.80: la barra de chat colapsada muestra los últimos 2 mensajes.
      try { findViewById<TextView>(R.id.chatBarLast)?.text = chatLines.takeLast(2).joinToString("\n") } catch(_: Throwable) {}
      try { renderChatList() } catch(_: Throwable) {}
      try { renderEndDrawer() } catch(_: Throwable) {}
    }
    // 7.80: abre el mundo 3D (antes era el botón "3D" de la pantalla
    // intermedia "mundo", eliminada: ahora se abre solo tras el login).
    // Es el mismo arranque del renderer de 7.79, sin el escondite de
    // vistas ni el bloqueo del drawer (el drawer vive sobre el 3D).
    fun open3d() {
      try {
        if (renderer3d?.isAlive() == true) {
          try { view3d.visibility = View.VISIBLE } catch(_: Throwable) {}
          udpLog("3D-YA-ABIERTO loop-unico")
          return
        }
      } catch(_: Throwable) {}
      try {
        if (opening3d) {
          udpLog("3D-YA-ABRIENDO espera-layout")
          return
        }
      } catch(_: Throwable) {}
      try { opening3d = true } catch(_: Throwable) {}
      // Sin bringToFront(): el orden XML ya pone view3d sobre el login y
      // debajo de panelSlot y de la carga, que deben quedar siempre encima.
      try { view3d.visibility = View.VISIBLE } catch(_: Throwable) {}
      var supTries = 0
      var forceW = 0
      var forceH = 0
      fun tryOpen3d() {
        var r3d: SlWorldRenderer? = null
        try {
          val sw = try { surface3d.width } catch(_: Throwable) { 0 }
          val sh = try { surface3d.height } catch(_: Throwable) { 0 }
          if (sw <= 1 || sh <= 1) {
            supTries += 1
            if (supTries < 6) {
              try { surface3d.postDelayed({ tryOpen3d() }, 500L) } catch(_: Throwable) {}
              return
            }
            var mw = 1080
            try { mw = resources.displayMetrics.widthPixels } catch(_: Throwable) {}
            var mh2 = 2200
            try { mh2 = resources.displayMetrics.heightPixels } catch(_: Throwable) {}
            if (mw <= 1) mw = 1080
            if (mh2 <= 1) mh2 = 2200
            if (mw <= 1 || mh2 <= 1) {
              try { opening3d = false } catch(_: Throwable) {}
              try { view3d.visibility = View.GONE } catch(_: Throwable) {}
              udpLog("3D-ABORT-SIN-METRICAS surface=" + sw + "x" + sh)
              return
            }
            udpLog("3D-FALLBACK-METRICS " + mw + "x" + mh2 + " surface=" + sw + "x" + sh)
            try { forceW = mw } catch(_: Throwable) {}
            try { forceH = mh2 } catch(_: Throwable) {}
          }
          val r = renderer3d ?: SlWorldRenderer(this@MainActivity)
          r3d = r
          r.onStats = { line -> try { udpLog(line) } catch(_: Throwable) {} }
          view3d.visibility = View.VISIBLE
          if (forceW > 1 && forceH > 1) { try { r.applyMetrics(forceW, forceH) } catch(_: Throwable) {} }
          if (!r.start(surface3d, forceW, forceH)) throw RuntimeException("3d-init")
          renderer3d = r
          try { opening3d = false } catch(_: Throwable) {}
          try { gfxOpenLatch = r.gfxLine() } catch(_: Throwable) {}
          try { gfxExitLatch = "?" } catch(_: Throwable) {}
          udpLog("3D-ABIERTO")
          // 8.19: joystick + botones de acción por encima del GLSurfaceView
          // (reporte 8.18: movimiento sin respuesta). chatBar/topBar se
          // re-suben después para seguir arriba del todo (no tapan la
          // palanca: solo recuperan su orden frente al chat/input).
          try {
            findViewById<View>(R.id.joystickView)?.bringToFront()
            findViewById<View>(R.id.actionButtons)?.bringToFront()
            findViewById<View>(R.id.chatBar)?.bringToFront()
            findViewById<View>(R.id.topBar)?.bringToFront()
            view3d.requestLayout()
          } catch(_: Throwable) {}
          try { udpLog(r.sunState() + " surf=" + surface3d.width + "x" + surface3d.height) } catch(_: Throwable) {}
          try { udpLog("GFX-OPEN " + gfxOpenLatch) } catch(_: Throwable) {}
        } catch(e: Throwable) {
          try { opening3d = false } catch(_: Throwable) {}
          renderer3d = null
          try { view3d.visibility = View.GONE } catch(_: Throwable) {}
          Toast.makeText(this@MainActivity, "3D no disponible", Toast.LENGTH_SHORT).show()
          udpLog("3D-ERROR " + (r3d?.initError ?: ("exc=" + e::class.java.simpleName + " msg=" + (e.message ?: "sin-mensaje"))))
        }
      }
      tryOpen3d()
    }
    // 7.80: observa la carga real (parches de terreno + primer frame) y
    // desvanece la pantalla de carga. Máx. 20 s: si el terreno tarda, se
    // muestra el mundo igualmente (el terreno sigue llegando).
    fun watchLoadingAndReveal() {
      scope.launch(Dispatchers.IO) {
        try {
          var waited = 0L
          while (waited < 20000L) {
            delay(500L); waited += 500L
            val nPk = try { TerrainMesh.patchesGot() } catch(_: Throwable) { 0 }
            try { runOnUiThread { try { loadingScreen?.setTerrain(nPk, 256) } catch(_: Throwable) {} } } catch(_: Throwable) {}
            if (nPk >= 1) { try { runOnUiThread { try { loadingScreen?.setState(6) } catch(_: Throwable) {} } } catch(_: Throwable) {} }
            val fAge = try { renderer3d?.frameAgeMs() ?: -1L } catch(_: Throwable) { -1L }
            if (nPk >= 10 && fAge >= 0L && fAge < 5000L) break
          }
          try { runOnUiThread { try { loadingScreen?.setState(7) } catch(_: Throwable) {} } } catch(_: Throwable) {}
          delay(400L)
          try { runOnUiThread { try { loadingScreen?.hide() } catch(_: Throwable) {} } } catch(_: Throwable) {}
        } catch(_: Throwable) { try { runOnUiThread { try { loadingScreen?.hide() } catch(_: Throwable) {} } } catch(_: Throwable) {} }
      }
    }
    // 7.80: cerrar sesión (drawer -> Cerrar sesión, con confirmación):
    // para los bucles, el servicio y el renderer, y vuelve al login.
    fun logout() {
      try { panelHost?.closePanel() } catch(_: Throwable) {}
      try { drawer.closeDrawers() } catch(_: Throwable) {}
      try { AgentLoop.onTick = null; EventQueue.EQLoop.onTick = null } catch(_: Throwable) {}
      try { AgentLoop.stop() } catch(_: Throwable) {}
      try { EventQueue.EQLoop.stop() } catch(_: Throwable) {}
      try { EphoraService.stop(this@MainActivity) } catch(_: Throwable) {}
      try { renderer3d?.stop() } catch(_: Throwable) {}
      try { gfxExitLatch = renderer3d?.gfxLine() ?: "?" } catch(_: Throwable) {}
      try { view3d.visibility = View.GONE } catch(_: Throwable) {}
      try { loadingScreen?.hide() } catch(_: Throwable) {}
      try { inWorld = false } catch(_: Throwable) {}
      try { loginView.visibility = View.VISIBLE } catch(_: Throwable) {}
      try { btnEnter.text = "ENTRAR" } catch(_: Throwable) {}
      try { setPhase("") } catch(_: Throwable) {}
    }
    suspend fun enterFlow(): Boolean {
      ChatManager.rxCount = 0
      ChatManager.resetSession()
      chatRing.clear()
      UdpCircuit.resetRx()
      try { TexFetch.reset() } catch(_: Throwable) {}
      try { PrimDecoder.reset() } catch(_: Throwable) {}
      try { MeshAssets.resetSession() } catch(_: Throwable) {}
      try { TerrainComposition.reset() } catch(_: Throwable) {}
      try { gfxOpenLatch = "?" } catch(_: Throwable) {}
      try { gfxExitLatch = "?" } catch(_: Throwable) {}
      try { uiBeatMs = System.currentTimeMillis() } catch(_: Throwable) {}
      try { AgentLoop.imgReqSent.clear() } catch(_: Throwable) {}
      try { UdpCircuit.imgReset() } catch(_: Throwable) {}
      lastUser = userFull.text.toString().trim(); lastStart = start.text.toString()
      lastGrid = LoginManager.MAIN
      updHelp()
      setPhase("Conectando...")
      // 7.80: la pantalla de carga aparece con el login y sigue los estados reales.
      try { loadingScreen?.show(lastUser.ifBlank { "Ephora" }) } catch(_: Throwable) {}
      try {
        lastOut = LoginManager.loginOkHttp(userFull.text.toString(), userLopt.text.toString(), pw.text.toString(), lastGrid, lastStart, mfa.text.toString(), "B", "lumiya16")
        refreshConsole()
      } catch(e: Exception) { lastOut = "UI EXC "+e::class.java.simpleName; setPhase("Error de conexion. Pulsa ENTRAR para reintentar."); btnEnter.text = "REINTENTAR"; refreshConsole(); try { loadingScreen?.showError("Error de conexión.") } catch(_: Throwable) {}; return false }
      if (LoginManager.Session.agentId.isBlank() || LoginManager.Session.sessionId.isBlank()) { setPhase("Login rechazado. Revisa usuario y password. Pulsa ENTRAR para reintentar."); btnEnter.text = "REINTENTAR"; refreshConsole(); try { loadingScreen?.showError("Login rechazado. Revisa usuario y password.") } catch(_: Throwable) {}; return false }
      try { udpLog("BUDDY-N " + LoginManager.Session.buddies.size) } catch(_: Throwable) {}
      setPhase("Cargando mundo...")
      try { loadingScreen?.setState(2, LoginManager.Session.firstLast) } catch(_: Throwable) {}
      try { loadingScreen?.setState(3) } catch(_: Throwable) {}
      try {
        lastCaps = CapsManager.fetchSeed(LoginManager.Session.seedCap)
        refreshConsole()
      } catch(e: Exception) { lastCaps = "CAPS UI EXC "+e::class.java.simpleName; setPhase("Error cargando mundo. Pulsa ENTRAR para reintentar."); btnEnter.text = "REINTENTAR"; refreshConsole(); try { loadingScreen?.showError("Error cargando mundo.") } catch(_: Throwable) {}; return false }
      if (CapsManager.lastEqUrl.isBlank()) { setPhase("Mundo sin EventQueue. Pulsa ENTRAR para reintentar."); btnEnter.text = "REINTENTAR"; refreshConsole(); try { loadingScreen?.showError("Mundo sin EventQueue.") } catch(_: Throwable) {}; return false }
      try { loadingScreen?.setState(4) } catch(_: Throwable) {}
      try {
        lastUdp = UdpCircuit.handshakeOnce()
        noteHs(lastUdp)
        refreshConsole()
      } catch(e: Exception) { lastUdp = "UDP UI EXC "+e::class.java.simpleName; setPhase("Error de red UDP. Pulsa ENTRAR para reintentar."); btnEnter.text = "REINTENTAR"; refreshConsole(); try { loadingScreen?.showError("Error de red UDP.") } catch(_: Throwable) {}; return false }
      if (!lastUdp.contains("handshake=si")) { setPhase("Sin respuesta del sim. Pulsa ENTRAR para reintentar."); btnEnter.text = "REINTENTAR"; refreshConsole(); try { loadingScreen?.showError("Sin respuesta del sim.") } catch(_: Throwable) {}; return false }
      try { loadingScreen?.setState(5) } catch(_: Throwable) {}
      try {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
          try { requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 41) } catch(_: Throwable) {}
        }
      } catch(_: Throwable) {}
      EphoraService.start(this@MainActivity, lastUser)
      try { sesionFlag = "fresca" } catch(_: Throwable) {}
      try { mundoT0 = System.currentTimeMillis() } catch(_: Throwable) {}
      val ls = EphoraService.loopScope(scope)
      try { MeshAssets.start(ls, CapsManager.meshUrl) } catch(_: Throwable) {}
      AgentLoop.onTick = { line -> scope.launch { udpLog(line) } }
      EventQueue.EQLoop.onTick = { line -> scope.launch { udpLog(line) } }
      AgentLoop.start(ls)
      udpLog(EventQueue.EQLoop.start(CapsManager.lastEqUrl, ls))
      loginView.visibility = View.GONE
      inWorld = true
      // 7.80: directo al 3D en la última locación (sin pantalla intermedia);
      // la carga se desvanece cuando hay terreno y primer frame.
      try { open3d() } catch(_: Throwable) {}
      try { watchLoadingAndReveal() } catch(_: Throwable) {}
      try { showList() } catch(_: Throwable) {}
      setPhase("En el mundo")
      try { if (StreamBridge.streaming) scope.launch(Dispatchers.IO) { try { val ss = snapSession(); if (ss != null) StreamBridge.pushSession(streamDevId, ss) } catch(_: Throwable) {} } } catch(_: Throwable) {}
      try { AgentLoop.sendNameReq() } catch(_: Throwable) {}
      try { AgentLoop.sendRetrieve() } catch(_: Throwable) {}
      refreshConsole()
      scope.launch(Dispatchers.IO) {
        try {
          delay(2000L)
          try { if (!AgentLoop.sendNameReq()) udpLog("NAME-REQ-ERROR reintento-2s") } catch(_: Throwable) {}
          try { if (!AgentLoop.sendRetrieve()) udpLog("IM-OFF-DRAIN-ERROR reintento-2s") } catch(_: Throwable) {}
          delay(28000L)
          if (ChatManager.buddyNames.isEmpty() && LoginManager.Session.buddies.isNotEmpty()) {
            try { if (!AgentLoop.sendNameReq()) udpLog("NAME-REQ-ERROR reintento-28s") } catch(_: Throwable) {}
            try { udpLog("NAME-REQ-REINTENTO") } catch(_: Throwable) {}
          }
          if (LoginManager.Session.buddies.isNotEmpty() && ChatManager.imOffSeen == 0) {
            try { AgentLoop.sendRetrieve() } catch(_: Throwable) {}
            try { udpLog("IM-OFF-DRAIN-REINTENTO") } catch(_: Throwable) {}
          }
        } catch(_: Throwable) {}
      }
      return true
    }
    ChatManager.onChat = { line -> scope.launch { val tM = System.currentTimeMillis(); chatLogAdd(line); udpLog("CHAT-RX-UDP " + line.take(160) + " t=" + tM) } }
    ChatManager.onEqChat = { line -> scope.launch { val tM = System.currentTimeMillis(); chatLogAdd(line); udpLog("CHAT-RX-EQ " + line.take(160) + " t=" + tM) } }
    ChatManager.onEcho = { line -> scope.launch { udpLog(line) } }
    ChatManager.onChatOk = { line -> scope.launch { udpLog(line) } }
    ChatManager.onIm = { line -> scope.launch { try { if (openConv != null && openConv.equals(ChatManager.imReplyUuid, ignoreCase = true)) renderChat() } catch(_: Throwable) {}; try { renderChatList() } catch(_: Throwable) {}; try { renderEndDrawer() } catch(_: Throwable) {}; udpLog("IM-RX " + line.removePrefix("IM de ").take(160) + " t=" + System.currentTimeMillis()) } }
    ChatManager.onTyping = { _, _, _ -> scope.launch { try { if (openConv != null) renderChat() } catch(_: Throwable) {}; try { renderChatList() } catch(_: Throwable) {}; try { renderEndDrawer() } catch(_: Throwable) {}; try { consolaSucia = true } catch(_: Throwable) {} } }
    ChatManager.onDup = { line -> scope.launch { udpLog(line) } }
    ChatManager.onAckTx = { line -> scope.launch { udpLog(line) } }
    btnSend.setOnClickListener {
      val text = chatInput.text.toString().trim()
      if (text.isEmpty()) { udpLog("CHAT-TX-ERROR texto-vacio"); Toast.makeText(this@MainActivity, "texto vacio", Toast.LENGTH_SHORT).show(); return@setOnClickListener }
      val dest = openConv
      if (dest == null) { udpLog("CHAT-TX-ERROR sin-conversacion"); Toast.makeText(this@MainActivity, "abre una conversacion", Toast.LENGTH_SHORT).show(); return@setOnClickListener }
      if (dest != "local") {
        ChatManager.imReplyUuid = dest
        if (ChatManager.imReplyName.isBlank()) { try { ChatManager.imReplyName = convName(dest) } catch(_: Throwable) {} }
        udpLog("IM-DEST " + dest.take(8))
        chatInput.text.clear()
        try { ChatManager.imThreadPush(dest, "IM a " + ChatManager.imReplyName + ": " + text.take(500)) } catch(_: Throwable) {}
        renderChat()
        try { chatInput.post { try { chatInput.requestFocus(); val imm = getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager; imm.showSoftInput(chatInput, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT) } catch(_: Throwable) {} } } catch(_: Throwable) {}
        scope.launch(Dispatchers.IO) {
          try {
            try { AgentLoop.sendImTyping(false) } catch(_: Throwable) {}
            val ok = AgentLoop.sendIm(text)
            if (!ok) scope.launch { udpLog("IM-TX-ERROR no-confirmado texto=" + text.take(60)) }
          } catch(e: Exception) { scope.launch { udpLog("IM-TX-ERROR exc=" + e::class.java.simpleName) } }
        }
        return@setOnClickListener
      }
      chatInput.text.clear()
      chatLogAdd("tu: " + text)
      try { chatInput.post { try { chatInput.requestFocus(); val imm = getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager; imm.showSoftInput(chatInput, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT) } catch(_: Throwable) {} } } catch(_: Throwable) {}
      if (AgentLoop.loopSock == null) { udpLog("CHAT-TX-ERROR socket-nulo texto=" + text.take(60)); }
      else if (AgentLoop.loopAddr == null) { udpLog("CHAT-TX-ERROR sin-destino texto=" + text.take(60)); }
      scope.launch(Dispatchers.IO) {
        try {
          val tE = text.trim()
          val ok = if (tE == "A-HELLO" || tE == "B-HELLO" || tE == "C-HELLO") AgentLoop.sendExp(tE, tE.substring(0, 1)) else { ChatManager.txVariant = "B"; AgentLoop.sendChat(text) }
          if (!ok) scope.launch { udpLog("CHAT-TX-A-ERROR no-confirmado texto=" + text.take(60)); Toast.makeText(this@MainActivity, "chat no confirmado", Toast.LENGTH_SHORT).show() }
        } catch(e: Exception) { scope.launch { udpLog("CHAT-TX-A-ERROR exc=" + e::class.java.simpleName + " texto=" + text.take(60)); Toast.makeText(this@MainActivity, "chat no confirmado", Toast.LENGTH_SHORT).show() } }
      }
    }
    btnRetry.setOnClickListener {
      scope.launch(Dispatchers.IO) {
        try {
          val ok = if (openConv != null && openConv != "local") AgentLoop.resendIm() else AgentLoop.resendChat()
          if (!ok) scope.launch { Toast.makeText(this@MainActivity, "nada que reenviar", Toast.LENGTH_SHORT).show() }
        } catch(e: Exception) { scope.launch { Toast.makeText(this@MainActivity, "chat no confirmado", Toast.LENGTH_SHORT).show() } }
      }
    }
    btnBack.setOnClickListener { showList() }
    // 7.80: la barra de chat colapsada abre el panel de Chat.
    try {
      val openChatBar = { try { openPanelUi("chat") } catch(_: Throwable) {}; try { showList() } catch(_: Throwable) {} }
      findViewById<Button>(R.id.chatBarOpen)?.setOnClickListener { openChatBar() }
      findViewById<TextView>(R.id.chatBarLast)?.setOnClickListener { openChatBar() }
    } catch(_: Throwable) {}
    // 7.80: pestañas del panel de Chat. Local y Amigos comparten la lista
    // (LOCAL + hilos IM, que son amigos); Grupos muestra la nota honesta.
    try {
      findViewById<Button>(R.id.chatTabLocal)?.setOnClickListener { try { showList() } catch(_: Throwable) {}; try { findViewById<View>(R.id.chatGroupsNote)?.visibility = View.GONE; findViewById<View>(R.id.chatGroupsOpen)?.visibility = View.GONE } catch(_: Throwable) {} }
      findViewById<Button>(R.id.chatTabFriends)?.setOnClickListener { try { showList() } catch(_: Throwable) {}; try { findViewById<View>(R.id.chatGroupsNote)?.visibility = View.GONE; findViewById<View>(R.id.chatGroupsOpen)?.visibility = View.GONE } catch(_: Throwable) {} }
      findViewById<Button>(R.id.chatTabGroups)?.setOnClickListener { try { findViewById<View>(R.id.chatGroupsNote)?.visibility = View.VISIBLE; findViewById<View>(R.id.chatGroupsOpen)?.visibility = View.VISIBLE } catch(_: Throwable) {} }
      findViewById<Button>(R.id.chatGroupsOpen)?.setOnClickListener { openPanelUi("groups") }
    } catch(_: Throwable) {}
    try {
      chatInput.addTextChangedListener(object : android.text.TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {
          try { if (openConv != null && openConv != "local" && (s?.length ?: 0) > 0) scope.launch(Dispatchers.IO) { try { AgentLoop.sendImTyping(true) } catch(_: Throwable) {} } } catch(_: Throwable) {}
        }
        override fun afterTextChanged(s: android.text.Editable?) {}
      })
    } catch(_: Throwable) {}
    btnEndReporte.setOnClickListener { try { panelHost?.closePanel() } catch(_: Throwable) {}; try { val send = android.content.Intent(android.content.Intent.ACTION_SEND).apply { type = "text/plain"; putExtra(android.content.Intent.EXTRA_TEXT, buildReport()) }; startActivity(android.content.Intent.createChooser(send, "Compartir reporte")) } catch(_: Throwable) {} }
    try { streamDev.text = "dev " + streamDevId } catch(_: Throwable) {}
    try { btnStream.text = "STREAM: ON" } catch(_: Throwable) {}
    try { StreamBridge.start(scope, streamDevId) { snapOrBoot() } } catch(_: Throwable) {}
    btnStream.setOnClickListener {
      try {
        if (StreamBridge.streaming) { StreamBridge.stop(); btnStream.text = "STREAM: OFF"; try { Toast.makeText(this@MainActivity, "STREAM OFF", Toast.LENGTH_SHORT).show() } catch(_: Throwable) {} }
        else { StreamBridge.start(scope, streamDevId) { snapOrBoot() }; btnStream.text = "STREAM: ON"; try { Toast.makeText(this@MainActivity, "STREAM ON cada 15s", Toast.LENGTH_SHORT).show() } catch(_: Throwable) {} }
      } catch(_: Throwable) {}
    }
    btnSubir.setOnClickListener {
      try { Toast.makeText(this@MainActivity, "subiendo...", Toast.LENGTH_SHORT).show() } catch(_: Throwable) {}
      try { scope.launch(Dispatchers.IO) { try { val s = snap(); if (s != null) StreamBridge.pushNow(streamDevId, s); else StreamBridge.lastState = "STREAM-ESTADO error sin-sesion" } catch(_: Throwable) {}; try { val st = StreamBridge.lastState; runOnUiThread { try { Toast.makeText(this@MainActivity, st, Toast.LENGTH_LONG).show() } catch(_: Throwable) {}; try { streamDev.text = "dev " + streamDevId + " " + st } catch(_: Throwable) {} } } catch(_: Throwable) {} } } catch(_: Throwable) {}
    }
        fun sendTipoUnico(v: String) {
      var base = chatInput.text.toString().trim()
      if (base.isEmpty()) base = "hola"
      var t = base
      if (!t.matches(Regex(".*-T[0-3]$"))) t = base + "-" + v
      chatInput.text.clear()
      chatLogAdd("tu: " + t)
      scope.launch(Dispatchers.IO) {
        try {
          val ok = AgentLoop.sendChatAB(t, v)
          if (!ok) scope.launch { udpLog("CHAT-TX-" + v + "-ERROR no-confirmado texto=" + t.take(60)); Toast.makeText(this@MainActivity, "chat " + v + " no confirmado", Toast.LENGTH_SHORT).show() }
        } catch(e: Exception) { scope.launch { udpLog("CHAT-TX-" + v + "-ERROR exc=" + e::class.java.simpleName + " texto=" + t.take(60)); Toast.makeText(this@MainActivity, "chat " + v + " no confirmado", Toast.LENGTH_SHORT).show() } }
      }
    }
    btnEnter.setOnClickListener {
      btnEnter.isEnabled = false
      prog.visibility = View.VISIBLE
      updHelp()
      try { saveLogin() } catch(_: Throwable) {}
      scope.launch {
        try { enterFlow() } catch(e: Exception) { setPhase("Error inesperado. Pulsa ENTRAR para reintentar."); btnEnter.text = "REINTENTAR"; refreshConsole() }
        btnEnter.isEnabled = true
        prog.visibility = View.GONE
      }
    }
    fun openDrawer() {
      try { drawer.openDrawer(Gravity.START) } catch(_: Throwable) {}
    }
    loginMenu.setOnClickListener { openDrawer() }
    // 7.80: menú retráctil principal (drawer START, orden Lumiya).
    fun homeDialog() {
      try {
        android.app.AlertDialog.Builder(this@MainActivity)
          .setTitle("Ir a casa")
          .setMessage("Teleportar a tu casa (home). ¿Seguro?")
          .setPositiveButton("IR") { _, _ -> scope.launch(Dispatchers.IO) { try { AgentLoop.sendTeleportHome() } catch(_: Throwable) {} } }
          .setNegativeButton("Cancelar", null)
          .show()
      } catch(_: Throwable) {}
    }
    // Bloque 1 (8.23): teleport al punto tocado en el mapa (TeleportLocation
    // Low 63 con el handle de la región actual + x,y tocados + z propia).
    fun tpHereDialog(x: Double, y: Double) {
      try {
        val org = try { WorldMapManager.meterOriginOf(AgentLoop.regionHandle) } catch (_: Throwable) { Pair(-1L, -1L) }
        if (org.first < 0L || org.second < 0L) {
          try { Toast.makeText(this@MainActivity, getString(R.string.map_no_region), Toast.LENGTH_SHORT).show() } catch (_: Throwable) {}
          return
        }
        android.app.AlertDialog.Builder(this@MainActivity)
          .setTitle(getString(R.string.map_tp_here, x.toInt(), y.toInt()))
          .setMessage(getString(R.string.map_tp_confirm, x.toInt(), y.toInt()))
          .setPositiveButton("IR") { _, _ ->
            scope.launch(Dispatchers.IO) {
              try {
                val ok = AgentLoop.sendTeleportHandle(org.first, org.second, x.toFloat(), y.toFloat(), AgentLoop.pz.toFloat())
                try {
                  runOnUiThread {
                    try {
                      Toast.makeText(
                        this@MainActivity,
                        if (ok) getString(R.string.map_tp_sent, x.toInt(), y.toInt()) else getString(R.string.map_tp_fail),
                        Toast.LENGTH_SHORT
                      ).show()
                    } catch (_: Throwable) {}
                  }
                } catch (_: Throwable) {}
              } catch (_: Throwable) {}
            }
          }
          .setNegativeButton("Cancelar", null)
          .show()
      } catch(_: Throwable) {}
    }
    fun logoutDialog() {
      try {
        android.app.AlertDialog.Builder(this@MainActivity)
          .setTitle("Cerrar sesión")
          .setMessage("Se cerrará la conexión con Second Life y volverás al login. ¿Seguro?")
          .setPositiveButton("SALIR") { _, _ -> try { logout() } catch(_: Throwable) {} }
          .setNegativeButton("Cancelar", null)
          .show()
      } catch(_: Throwable) {}
    }
    fun wireMenu(id: Int, panel: String) {
      try { findViewById<Button>(id)?.setOnClickListener { try { drawer.closeDrawer(Gravity.START) } catch(_: Throwable) {}; openPanelUi(panel) } } catch(_: Throwable) {}
    }
    wireMenu(R.id.menuChat, "chat")
    wireMenu(R.id.menuMapa, "map")
    wireMenu(R.id.menuInventario, "inventory")
    wireMenu(R.id.menuBuscar, "search")
    wireMenu(R.id.menuVestuarios, "outfits")
    wireMenu(R.id.menuLandmarks, "landmarks")
    wireMenu(R.id.menuGrupos, "groups")
    wireMenu(R.id.menuAmigos, "friends")
    wireMenu(R.id.menuAvatar, "avatar")
    wireMenu(R.id.menuObjetos, "object")
    wireMenu(R.id.menuConfig, "settings")
    try { findViewById<Button>(R.id.menuMundo)?.setOnClickListener { try { drawer.closeDrawer(Gravity.START) } catch(_: Throwable) {}; try { panelHost?.closePanel() } catch(_: Throwable) {} } } catch(_: Throwable) {}
    try { findViewById<Button>(R.id.menuHome)?.setOnClickListener { try { drawer.closeDrawer(Gravity.START) } catch(_: Throwable) {}; homeDialog() } } catch(_: Throwable) {}
    try { findViewById<Button>(R.id.menuLogout)?.setOnClickListener { try { drawer.closeDrawer(Gravity.START) } catch(_: Throwable) {}; logoutDialog() } } catch(_: Throwable) {}
    // 7.96: desplegable Más (sustituye al drawer lateral, orden UI del
    // usuario) + tamaño de UI + TopBar como fila de iconos.
    fun scaleH(id: Int, dp: Float) {
      try {
        val v = findViewById<View>(id) ?: return
        val lp = v.layoutParams ?: return
        lp.height = (dp * resources.displayMetrics.density * GfxSettings.uiScale()).toInt()
        v.layoutParams = lp
      } catch (_: Throwable) {}
    }
    fun scaleSquare(id: Int, dp: Float) {
      try {
        val v = findViewById<View>(id) ?: return
        val lp = v.layoutParams ?: return
        val px = (dp * resources.displayMetrics.density * GfxSettings.uiScale()).toInt()
        lp.width = px
        lp.height = px
        v.layoutParams = lp
      } catch (_: Throwable) {}
    }
    fun applyUiScale() {
      try {
        scaleH(R.id.topBar, 56f)
      } catch (_: Throwable) {}
      try {
        scaleH(R.id.chatBar, 52f)
      } catch (_: Throwable) {}
      try {
        scaleSquare(R.id.btnFly, 56f)
      } catch (_: Throwable) {}
      try {
        scaleSquare(R.id.btnJump, 56f)
      } catch (_: Throwable) {}
      try {
        scaleSquare(R.id.btnRun, 44f)
      } catch (_: Throwable) {}
      try {
        val v = findViewById<View>(R.id.joystickView) ?: return
        val lp = v.layoutParams ?: return
        val px = (160f * resources.displayMetrics.density * GfxSettings.uiScale()).toInt()
        lp.width = px
        lp.height = px
        v.layoutParams = lp
      } catch (_: Throwable) {}
    }
    var morePopup: MoreMenu? = null
    fun setUiScale(label: String) {
      try {
        GfxSettings.uiScaleLabel = label
      } catch (_: Throwable) {}
      try {
        GfxSettings.save(this@MainActivity)
      } catch (_: Throwable) {}
      try {
        applyUiScale()
      } catch (_: Throwable) {}
    }
    // 7.97: resolución de render en % (visor SL: RenderResolution).
    // setFixedSize achica el búfer EGL y el compositor escala a la
    // vista; la UI (encima del SurfaceView) sigue a resolución nativa.
    // 100% restaura el tamaño del layout. En vivo, sin reiniciar.
    fun applyRenderScale() {
      try {
        val pct = GfxSettings.renderScalePct.coerceIn(40, 100)
        surface3d.post {
          try {
            if (pct >= 100) surface3d.holder.setSizeFromLayout()
            else {
              val w = surface3d.width
              val h = surface3d.height
              if (w > 1 && h > 1) surface3d.holder.setFixedSize((w * pct / 100f).toInt().coerceAtLeast(1), (h * pct / 100f).toInt().coerceAtLeast(1))
            }
          } catch (_: Throwable) {}
        }
      } catch (_: Throwable) {}
    }
    fun showMore() {
      try {
        try {
          morePopup?.dismiss()
        } catch (_: Throwable) {}
        val anchor = findViewById<View>(R.id.topMore) ?: return
        val portrait = resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
        val m = MoreMenu(this@MainActivity, portrait, object : MoreMenu.Callbacks {
          override fun onMoreAction(a: String) {
            try {
              when (a) {
                "mundo" -> try { panelHost?.closePanel() } catch (_: Throwable) {}
                "inv" -> openPanelUi("inventory")
                "obj" -> openPanelUi("object")
                "casa" -> homeDialog()
                "uichica" -> setUiScale("Chica")
                "uinormal" -> setUiScale("Normal")
                "uigrande" -> setUiScale("Grande")
                "config" -> openPanelUi("settings")
                "salir" -> logoutDialog()
                else -> {}
              }
            } catch (_: Throwable) {}
          }
        })
        morePopup = m
        try {
          m.show(anchor)
        } catch (_: Throwable) {}
      } catch (_: Throwable) {}
    }
    val top = TopBar(findViewById(R.id.topBar), object : TopBar.Callbacks {
      override fun onTopAction(a: String) {
        try {
          when (a) {
            "chat" -> openPanelUi("chat")
            "map" -> openPanelUi("map")
            "land" -> openPanelUi("landmarks")
            "avatar" -> openPanelUi("avatar")
            "vest" -> openPanelUi("outfits")
            "buscar" -> openPanelUi("search")
            "amigos" -> openPanelUi("friends")
            "grupos" -> openPanelUi("groups")
            "mundo" -> try { panelHost?.closePanel() } catch (_: Throwable) {}
            "inv" -> openPanelUi("inventory")
            "obj" -> openPanelUi("object")
            "casa" -> homeDialog()
            "more" -> showMore()
            else -> {}
          }
        } catch (_: Throwable) {}
      }
    })
    topBar = top
    try { top.applyOrientation(resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT) } catch(_: Throwable) {}
    // 7.96: el botón ☰ del login abría el drawer (eliminado, orden UI);
    // se oculta para no dejar un botón muerto.
    try { loginMenu.visibility = View.GONE } catch(_: Throwable) {}
    try { settingsPanel.onUiScale = { try { applyUiScale() } catch (_: Throwable) {} } } catch (_: Throwable) {}
    try { settingsPanel.onRenderScale = { try { applyRenderScale() } catch (_: Throwable) {} } } catch (_: Throwable) {}
    // 7.96: aplicar el tamaño de UI guardado al arrancar.
    try { applyUiScale() } catch(_: Throwable) {}
    // 7.97: aplicar la resolución de render guardada (70% por defecto).
    try { applyRenderScale() } catch(_: Throwable) {}
    // 7.80: callbacks de los paneles hacia MainActivity (acciones reales).
    try { mapPanel.onTeleportHome = { homeDialog() } } catch(_: Throwable) {}
    try { mapPanel.onOpenTpDialog = { try { tpDialog() } catch(_: Throwable) {} } } catch(_: Throwable) {}
    // Bloque 1 (8.23): teleport al punto tocado en el mapa (con confirmación).
    try { mapPanel.onTeleportHere = { x, y -> try { tpHereDialog(x, y) } catch(_: Throwable) {} } } catch(_: Throwable) {}
    try { inventoryPanel.onOpenLandmarks = { openPanelUi("landmarks") } } catch(_: Throwable) {}
    // Bloque 2 (8.24): landmarks reales (caché del inventario) para el panel Landmarks.
    try { WorldMapManager.landmarksProvider = { InventoryManager.cachedLandmarks() } } catch(_: Throwable) {}
    try { friendsPanel.onOpenChat = { uuid -> openPanelUi("chat"); try { openConversation(uuid) } catch(_: Throwable) {} } } catch(_: Throwable) {}
    try { settingsPanel.onLogout = { logoutDialog() } } catch(_: Throwable) {}
    btnTech.setOnClickListener {
      val open = techBox.visibility != View.VISIBLE
      techBox.visibility = if (open) View.VISIBLE else View.GONE
      btnTech.text = if (open) "▼ TÉCNICO (avanzado)" else "▶ TÉCNICO (avanzado)"
    }
    btn.setOnClickListener {
      lastUser = userFull.text.toString().trim(); lastStart = start.text.toString()
      try { saveLogin() } catch(_: Throwable) {}
      lastGrid = LoginManager.MAIN
      lastOut = "Conectando a "+lastGrid+"..."
      refreshConsole()
      updHelp()
      scope.launch {
        try {
          val v = if (variant.selectedItemPosition == 1) "B" else "A"
          val hm = if (chkHash.isChecked) "lumiya16" else "full"
          lastOut = if (chkOk.isChecked) LoginManager.loginOkHttp(userFull.text.toString(), userLopt.text.toString(), pw.text.toString(), lastGrid, lastStart, mfa.text.toString(), v, hm) else LoginManager.login(userFull.text.toString(), userLopt.text.toString(), pw.text.toString(), lastGrid, lastStart, mfa.text.toString(), v, hm); refreshConsole()
        }
        catch(e: Exception) { lastOut = "UI EXC "+e::class.java.simpleName+" msg="+(e.message ?: "sin-mensaje")+"\n"+android.util.Log.getStackTraceString(e).lines().take(30).joinToString("\n").take(2000); refreshConsole() }
      }
    }
    btnGet.setOnClickListener {
      lastGrid = LoginManager.MAIN
      lastOut = "GET a "+lastGrid+"..."
      refreshConsole()
      scope.launch {
        try { lastOut = LoginManager.controlGet(lastGrid); refreshConsole() }
        catch(e: Exception) { lastOut = "UI EXC "+e::class.java.simpleName; refreshConsole() }
      }
    }
    btnCaps.setOnClickListener {
      lastCaps = "Probando caps..."
      refreshConsole()
      scope.launch {
        try {
          val seed = LoginManager.Session.seedCap
          if (seed.isBlank()) { lastCaps = "CAPS no hay seed: haz LOGIN primero"; refreshConsole(); return@launch }
          val r1 = CapsManager.fetchSeed(seed)
          var r2 = "EQ pendiente (sin EventQueueGet)"
          if (CapsManager.lastEqUrl.isNotBlank()) r2 = EventQueue.pollOnce(CapsManager.lastEqUrl)
          lastCaps = r1 + "\n" + r2; refreshConsole()
        }
        catch(e: Exception) { lastCaps = "CAPS UI EXC "+e::class.java.simpleName; refreshConsole() }
      }
    }
    btnUdp.setOnClickListener {
      scope.launch {
        try {
          if (!AgentLoop.running && !EventQueue.EQLoop.running) {
            lastUdp = "Probando UDP..."
            ChatManager.resetSession()
            ChatManager.rxCount = 0
            refreshConsole()
            lastUdp = UdpCircuit.handshakeOnce(); noteHs(lastUdp); refreshConsole()
            AgentLoop.onTick = { line -> scope.launch { udpLog(line) } }
            EventQueue.EQLoop.onTick = { line -> scope.launch { udpLog(line) } }
            // 7.81 C8: sin handshake el sim no aceptó el circuito; no arrancar el loop.
            if (lastUdp.contains("handshake=si")) {
              AgentLoop.start(scope)
            } else {
              lastUdp = lastUdp + "\nUDP-BTN sin-handshake: loop no arrancado"
              refreshConsole()
            }
            var eqUrl = CapsManager.lastEqUrl
            if (eqUrl.isBlank() && LoginManager.Session.seedCap.isNotBlank()) {
              udpLog(CapsManager.fetchSeed(LoginManager.Session.seedCap))
              eqUrl = CapsManager.lastEqUrl
            }
            udpLog(EventQueue.EQLoop.start(eqUrl, scope))
            btnUdp.text = "DETENER UDP/AU/EQ"
            lastUdp = lastUdp + "\n" + AgentLoop.status() + "\n" + EventQueue.EQLoop.status()
            refreshConsole()
          } else {
            AgentLoop.onTick = null; EventQueue.EQLoop.onTick = null
            AgentLoop.stop(); EventQueue.EQLoop.stop()
            btnUdp.text = "PROBAR UDP (circuito+handshake)"
            lastUdp = lastUdp + "\nSTOP " + AgentLoop.status() + " | " + EventQueue.EQLoop.status()
            refreshConsole()
          }
        }
        catch(e: Exception) { lastUdp = "UDP UI EXC "+e::class.java.simpleName; refreshConsole() }
      }
    }
    try {
      findViewById<Button>(R.id.btnT0).setOnClickListener { sendTipoUnico("T0") }
      findViewById<Button>(R.id.btnT3).setOnClickListener { sendTipoUnico("T3") }
    } catch(_: Throwable) {}
    btnCopy.setOnClickListener {
      val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
      cm.setPrimaryClip(ClipData.newPlainText("ephora", buildReport()))
      Toast.makeText(this, "Reporte copiado", Toast.LENGTH_SHORT).show()
    }
    fun shareReport() {
      try {
        val send = android.content.Intent(android.content.Intent.ACTION_SEND).apply { type = "text/plain"; putExtra(android.content.Intent.EXTRA_TEXT, buildReport()) }
        startActivity(android.content.Intent.createChooser(send, "Compartir reporte"))
      } catch(_: Throwable) {}
    }
    btnShare.setOnClickListener { shareReport() }
    btnSave.setOnClickListener {
      try {
        val df = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
        val name = "ephora-reporte-"+df.format(Date())+".txt"
        val txt = buildReport()
        var path = ""
        if (android.os.Build.VERSION.SDK_INT >= 29) {
          val cv = android.content.ContentValues().apply { put(android.provider.MediaStore.Downloads.DISPLAY_NAME, name); put(android.provider.MediaStore.Downloads.MIME_TYPE, "text/plain") }
          val uri = contentResolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)
          if (uri != null) { contentResolver.openOutputStream(uri)?.use { it.write(txt.toByteArray()) }; path = "Downloads/"+name }
          else throw RuntimeException("MediaStore null")
        } else {
          val dir = android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS)
          dir.mkdirs()
          val f = File(dir, name); f.writeText(txt); path = f.absolutePath
        }
        lastOut = lastOut+"\n\nTXT guardado en:\n"+path
        refreshConsole()
        Toast.makeText(this, "TXT guardado", Toast.LENGTH_LONG).show()
      } catch(e: Exception) { Toast.makeText(this, "No se pudo guardar: "+e.message, Toast.LENGTH_LONG).show() }
    }
    onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
      override fun handleOnBackPressed() {
        try {
          if (drawer.isDrawerOpen(Gravity.START)) { drawer.closeDrawer(Gravity.START); return }
          if (panelHost?.isOpen() == true) { panelHost?.closePanel(); return }
          if (openConv != null) { showList(); return }
        } catch(_: Throwable) {}
        isEnabled = false
        onBackPressedDispatcher.onBackPressed()
      }
    })
    refreshConsole()
    refreshUi = { try { refreshConsole() } catch(_: Throwable) {} }
    try {
      uiBeatH = android.os.Handler(android.os.Looper.getMainLooper())
      uiBeatMs = System.currentTimeMillis()
      val rb = Runnable {
        try { uiBeatMs = System.currentTimeMillis() } catch(_: Throwable) {}
        try { if (consolaSucia) { consolaSucia = false; refreshConsole() } } catch(_: Throwable) {}
        // 7.80: barra superior (posición + gente cercana + no leídos) y
        // cabecera del drawer (avatar + posición), cada 2 s.
        try {
          if (inWorld) {
            topBar?.setRegionText("%.0f, %.0f".format(AgentLoop.px, AgentLoop.py) + (if (AgentLoop.nearN > 0) " · " + AgentLoop.nearN + " cerca" else ""))
            topBar?.setUnread(ChatManager.imUnread.values.sum())
            findViewById<TextView>(R.id.drawerAvatarName)?.text = LoginManager.Session.firstLast.ifBlank { "Sin sesión" }
            findViewById<TextView>(R.id.drawerRegion)?.text = "%.0f, %.0f".format(AgentLoop.px, AgentLoop.py)
          }
        } catch(_: Throwable) {}
        try { uiBeatH?.postDelayed(uiBeatR!!, 2000L) } catch(_: Throwable) {}
      }
      uiBeatR = rb
      uiBeatH?.postDelayed(rb, 2000L)
    } catch(_: Throwable) {}
    scope.launch(Dispatchers.IO) {
      while (isActive) {
        try { delay(10000L) } catch(_: Throwable) { break }
        try {
          val nowW = System.currentTimeMillis()
          val beatAge = nowW - uiBeatMs
          val r3 = try { renderer3d } catch(_: Throwable) { null }
          val touchAge = try { r3?.touchAgeMs() ?: -1L } catch(_: Throwable) { -1L }
          val frameAge = try { r3?.frameAgeMs() ?: -1L } catch(_: Throwable) { -1L }
          var vwVis = "?"
          try { vwVis = vis(view3d) } catch(_: Throwable) {}
          var drw = "?"
          try { drw = if (drawer.isDrawerOpen(Gravity.START)) "abierto" else "cerrado" } catch(_: Throwable) {}
          var eqRun = false
          try { eqRun = EventQueue.EQLoop.running } catch(_: Throwable) {}
          var agRun = false
          try { agRun = AgentLoop.running } catch(_: Throwable) {}
          var svRun = false
          try { svRun = EphoraService.running } catch(_: Throwable) {}
          val line = "UI-DIAG uiBeatEdadMs=" + beatAge + " view3d=" + vwVis + " drawer=" + drw + " renderer=" + (if (r3 == null) "null" else "vivo") + " service=" + (if (svRun) "si" else "no") + " eq=" + (if (eqRun) "si" else "no") + " agent=" + (if (agRun) "si" else "no") + " inWorld=" + (if (inWorld) "si" else "no") + " fase=" + phase.text + " touchEdadMs=" + touchAge + " frameEdadMs=" + frameAge
          scope.launch { try { udpLog(line) } catch(_: Throwable) {} }
          try { advBeat++ } catch(_: Throwable) {}
          try { if (advBeat % 6 == 0 && inWorld && view3d.visibility == View.VISIBLE) { val adv = "AUTO-ADV " + PrimDecoder.pubDiffLatch + "\n" + PrimDecoder.advSceneLine() + "\n" + PrimDecoder.advReqLatch + "\n" + (try { r3?.frameLine() ?: "ADV-FRAME sin-3d" } catch(_: Throwable) { "ADV-FRAME error" }); scope.launch { try { udpLog(adv) } catch(_: Throwable) {} } } } catch(_: Throwable) {}
          if (beatAge > 10000L) {
            try { lastUdp = (lastUdp + "\n" + line).takeLast(12000) } catch(_: Throwable) {}
            try { java.io.File(filesDir, "ui-freeze.txt").writeText(line.take(4000)) } catch(_: Throwable) {}
          }
        } catch(_: Throwable) {}
      }
    }
    if (EphoraService.running && LoginManager.Session.agentId.isNotBlank()) {
      inWorld = true
      try { sesionFlag = "reanudada" } catch(_: Throwable) {}
      try { if (mundoT0 == 0L) mundoT0 = System.currentTimeMillis() } catch(_: Throwable) {}
      lastUser = LoginManager.Session.firstLast
      lastGrid = LoginManager.MAIN
      AgentLoop.onTick = { line -> scope.launch { udpLog(line) } }
      EventQueue.EQLoop.onTick = { line -> scope.launch { udpLog(line) } }
      loginView.visibility = View.GONE
      // 7.80: sesión reanudada -> directo al 3D, con la carga encima
      // hasta que haya terreno y primer frame.
      try { loadingScreen?.show(lastUser.ifBlank { "Ephora" }) } catch(_: Throwable) {}
      try { loadingScreen?.setState(5) } catch(_: Throwable) {}
      try { open3d() } catch(_: Throwable) {}
      try { watchLoadingAndReveal() } catch(_: Throwable) {}
      setPhase("En el mundo")
      try { showList() } catch(_: Throwable) {}
      refreshConsole()
    }
    loginView.post {
      try { udpLog("LOGIN-UI-post userFull="+vis(userFull)+" pw="+vis(pw)+" btnEnter="+vis(btnEnter)+" loginView="+vis(loginView)+" view3d="+vis(view3d)) } catch(_: Throwable) {}
    }
  }
  override fun onDestroy() { try { uiBeatH?.removeCallbacks(uiBeatR!!) } catch(_: Throwable) {}; super.onDestroy(); scope.cancel() }
}
