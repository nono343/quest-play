// Quest Play – modo cine inmersivo: la partida en una pantalla curva gigante, en VR y a 120 Hz.
// Reutiliza la sesión de chiaki y la fluidez/colores de la ventana 2D; solo cambia el destino del vídeo.
package com.metallic.chiaki.cinema

import kotlin.math.roundToInt
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.view.WindowManager
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.IntentCompat
import androidx.lifecycle.ViewModelProvider
import com.metallic.chiaki.common.Preferences
import com.metallic.chiaki.common.ext.viewModelFactory
import com.metallic.chiaki.lib.ConnectInfo
import com.metallic.chiaki.session.StreamStateConnected
import com.metallic.chiaki.session.StreamStateCreateError
import com.metallic.chiaki.session.StreamStateLoginPinRequest
import com.metallic.chiaki.session.StreamStateQuit
import com.metallic.chiaki.session.StreamStateUnreachable
import com.metallic.chiaki.session.StreamStateWaking
import com.metallic.chiaki.stream.StreamViewModel
import kotlin.math.abs

class CinemaActivity : AppCompatActivity()
{
	companion object
	{
		const val EXTRA_CONNECT_INFO = "connect_info"
		// Resolución nativa del vídeo: la pantalla de cine ocupa ~1900 px de la vista, así que escalar a 2880
		// y que las gafas lo reduzcan otra vez creaba un muaré en rejilla. 1:1 + CAS es lo más nítido.
		const val CINEMA_W = 1920
		const val CINEMA_H = 1080
		val CINEMA_RES_NAMES = arrayOf("1080p por ojo (1:1)", "1440p por ojo (FSR)", "4K por ojo (FSR)")
		private const val RP_IN_USE = 4   // CHIAKI_QUIT_REASON_SESSION_REQUEST_RP_IN_USE
		private const val USER_SELECT = "LOGIN_USER_SELECT"   // ctrl.c: la PS5 rechazó el inicio de sesión
	}

	private lateinit var viewModel: StreamViewModel
	private lateinit var prefs: Preferences
	private var xr = 0L
	private var background: CinemaBackground? = null
	private var menu: BackgroundMenu? = null
	private var attached = false
	private var hud: Surface? = null
	private var hudMode = 0   // 0 solo Hz · 1 estadísticas · 2 oculto
	private var message: String? = null
	private var messageUntil = 0L
	private var finishing = false
	private var retries = 0
	// tamaño por ojo de la pantalla de cine (1080p 1:1, o 1440p/4K con FSR, según Ajustes)
	private var cinemaW = CINEMA_W
	private var cinemaH = CINEMA_H
	// cambio de resolución en marcha: pedido a OpenXR y, cuando llega la superficie nueva, se pinta en ella
	private var resChanging = false
	private var resRetargeting = false
	private var resTarget = CINEMA_W to CINEMA_H
	private var userSelectRetries = 0
	private val handler = Handler(Looper.getMainLooper())

	override fun onCreate(savedInstanceState: Bundle?)
	{
		super.onCreate(savedInstanceState)
		val connectInfo = IntentCompat.getParcelableExtra(intent, EXTRA_CONNECT_INFO, ConnectInfo::class.java)
		if(connectInfo == null)
		{
			// Modo prueba (solo desde el PC con adb): arranca la sesión VR sin conectar a la consola
			if(intent.getBooleanExtra("xr_test", false))
			{
				xr = CinemaNative.create(this, CINEMA_W, CINEMA_H, false)
				// --ei bg N: probar un fondo (ver CinemaBackground); --ei bg_next_ms M: pasar al siguiente cada M ms
				if(intent.hasExtra("bg"))
				{
					val bg = CinemaBackground(xr, intent.getIntExtra("bg", 0), CinemaBackground.sceneDir(this), Preferences(this))
					CinemaNative.setScreen(xr, CinemaBackground.BASE_WIDTH, CinemaBackground.BASE_DISTANCE)
					background = bg
					val curve = intent.getIntExtra("curve", 0)
					CinemaNative.setCurve(xr, curve)
					menu = BackgroundMenu(bg, curve, { CinemaNative.setCurve(xr, it) }, ::onMenuClosed)
					val stepMs = intent.getIntExtra("bg_next_ms", 0)
					var nextAt = SystemClock.elapsedRealtime() + stepMs
					val poll = object : Runnable { override fun run() {
						if(CinemaNative.state(xr) == CinemaNative.READY)
						{
							bg.onReady(); bg.tick()
							checkRoomCapture()
							// el menú también se puede probar aquí: L3 o Select (mando) · X (Touch)
							if(hud == null) hud = CinemaNative.hudSurface(xr)
							val now = SystemClock.elapsedRealtime()
							if(now - lastHudDraw >= 500) { lastHudDraw = now; drawHud() }
							if(stepMs > 0 && SystemClock.elapsedRealtime() >= nextAt) { nextAt += stepMs; android.util.Log.i("QuestPlayXR", "fondo: " + bg.next()) }
						}
						handler.postDelayed(this, 50)
					} }
					handler.post(poll)
				}
				// Con «pattern», pintar la imagen de prueba en la pantalla de cine en cuanto exista
				if(intent.getBooleanExtra("pattern", false))
				{
					val poll = object : Runnable { override fun run() {
						val s = if(CinemaNative.state(xr) == CinemaNative.READY) CinemaNative.videoSurface(xr) else null
						if(s != null) FsrSelfTest.feed(s, intent.getIntExtra("seconds", 12) - 2) else handler.postDelayed(this, 100)
					} }
					handler.post(poll)
				}
				// --ez res_test true: cambiar la pantalla de vídeo en marcha a 1440p, 4K y vuelta a 1080p
				if(intent.getBooleanExtra("res_test", false))
				{
					val sizes = listOf(2560 to 1440, 3840 to 2160, 1920 to 1080)
					var step = 0
					var asked = false
					val poll = object : Runnable { override fun run() {
						if(step >= sizes.size) return
						if(CinemaNative.state(xr) == CinemaNative.READY)
						{
							val (w, h) = sizes[step]
							if(!asked) { CinemaNative.resizeVideo(xr, w, h); asked = true }
							else CinemaNative.pendingVideoSurface(xr)?.let { s ->
								FsrSelfTest.feed(s, 1)
								CinemaNative.commitVideo(xr)
								android.util.Log.i("QuestPlayXR", "res_test: pantalla cambiada a ${w}x$h")
								step++; asked = false
								handler.postDelayed(this, 2000); return
							}
						}
						handler.postDelayed(this, 50)
					} }
					handler.postDelayed(poll, 2000)
				}
				handler.postDelayed({ finish() }, intent.getIntExtra("seconds", 12) * 1000L)
				return
			}
			finish(); return
		}

		viewModel = ViewModelProvider(this, viewModelFactory {
			StreamViewModel(application, connectInfo)
		})[StreamViewModel::class.java]
		viewModel.input.observe(this)
		prefs = Preferences(this)
		hudMode = prefs.cinemaHudMode.coerceIn(0, 2)

		window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
		setContentView(View(this).apply { setBackgroundColor(Color.BLACK) })

		// Pantalla de cine a la resolución nativa del vídeo (1:1 en la vista), con nitidez CAS y el filtro de enfoque de Meta
		// Lado a lado: una mitad por ojo (con el 3D apagado, las dos mitades son iguales)
		val (eyeW, eyeH) = prefs.cinemaEyeSize
		cinemaW = eyeW; cinemaH = eyeH
		xr = CinemaNative.create(this, eyeW * 2, eyeH, true)
		background = CinemaBackground(xr, prefs.cinemaBackground, CinemaBackground.sceneDir(this), prefs).apply {
			onAmbientChanged = { on -> viewModel.session.ambientLight = on }
		}
		CinemaNative.setCurve(xr, prefs.cinemaCurve)
		menu = BackgroundMenu(background!!, prefs.cinemaCurve, { CinemaNative.setCurve(xr, it) }, ::onMenuClosed,
			resName = { CINEMA_RES_NAMES[prefs.cinemaRes] },
			onRes = { d -> setCinemaRes((prefs.cinemaRes + d + 3) % 3) })
		CinemaNative.setTouchGamepad(xr, prefs.touchGamepad)
		applyScreen()
		showMessage("Conectando con la PS5…")

		// Vibración del juego: en los mandos Touch (OpenXR) y en el mando Bluetooth si lo hay
		if(prefs.rumbleEnabled)
			viewModel.session.rumbleState.observe(this) {
				val l = it.left.toInt(); val r = it.right.toInt()
				if(xr != 0L) CinemaNative.setRumble(xr, l / 255f, r / 255f)
				com.metallic.chiaki.session.GamepadRumble.set(l, r)
			}

		viewModel.session.state.observe(this) { state ->
			when(state)
			{
				is StreamStateConnected -> showMessage("Conectado · ${"%.0f".format(CinemaNative.refreshRate(xr))} Hz")
				is StreamStateQuit ->
					if(state.reason.value == RP_IN_USE && retries < 6)
					{
						// La PS5 aún no ha liberado la sesión anterior: esperar y reintentar
						retries++
						showMessage("La PS5 está liberando la sesión anterior… reintento $retries")
						viewModel.session.shutdown()
						handler.postDelayed({ if(!finishing) viewModel.session.resume() }, 3000)
					}
					else if(state.reasonString == USER_SELECT && userSelectRetries < 36)
					{
						// La PS5 está en «¿Quién usa la PS5?» y no deja iniciar sesión: reintentar cada 5 s
						// mientras el usuario lo elige en la tele (hasta 3 min)
						userSelectRetries++
						showMessage("La PS5 está en «¿Quién usa la PS5?».\nElige tu usuario en la tele; reconecto solo (intento $userSelectRetries)")
						viewModel.session.shutdown()
						handler.postDelayed({ if(!finishing) viewModel.session.resume() }, 5000)
					}
					else if(state.reasonString == USER_SELECT)
						endWith("La PS5 sigue sin dejar iniciar sesión. Elige tu usuario en la tele y vuelve a entrar.", 12000)
					else endWith("Sesión terminada: ${state.reasonString ?: state.reason}")
				is StreamStateCreateError -> endWith("No se pudo conectar: ${state.error}")
				is StreamStateLoginPinRequest -> endWith(
					if(state.pinIncorrect) "El PIN de inicio de sesión guardado es incorrecto. Corrígelo en PlayStation 5 → Ajustes → PIN de inicio de sesión."
					else "La PS5 pide el PIN de inicio de sesión de tu usuario. Guárdalo en PlayStation 5 → Ajustes → PIN de inicio de sesión.", 12000)
				is StreamStateWaking -> showMessage(state.text)
				is StreamStateUnreachable -> endWith(state.text, 12000)
				else -> {}
			}
		}
		handler.post(tick)
	}

	override fun onResume()
	{
		super.onResume()
		if(::viewModel.isInitialized) viewModel.session.resume()
	}

	override fun onPause()
	{
		super.onPause()
		if(::viewModel.isInitialized) viewModel.session.pause()
	}

	override fun onDestroy()
	{
		handler.removeCallbacksAndMessages(null)
		if(::viewModel.isInitialized) viewModel.session.detachOutput()
		handler.removeCallbacksAndMessages(null)
		com.metallic.chiaki.session.GamepadRumble.set(0, 0)
		if(xr != 0L) { CinemaNative.destroy(xr); xr = 0L }
		super.onDestroy()
	}

	private fun endWith(text: String, delayMs: Long = 3000)
	{
		if(finishing) return
		finishing = true
		showMessage(text, delayMs)
		handler.postDelayed({ finish() }, delayMs)
	}

	// ---------------------------------------------------------------- bucle de la interfaz
	private var lastHudDraw = 0L

	private val tick = object : Runnable
	{
		override fun run()
		{
			when(CinemaNative.state(xr))
			{
				CinemaNative.ERROR -> { endWith("El modo cine no está disponible en este dispositivo"); return }
				CinemaNative.ENDED -> { if(!finishing) { finishing = true; finish() }; return }
				CinemaNative.READY -> if(resChanging) pollResChange()
				else if(!attached)
				{
					CinemaNative.videoSurface(xr)?.let { s ->
						viewModel.session.attachOutput(s, cinemaW * 2, cinemaH, flipY = true, sbs = true)
						attached = true
					}
					hud = CinemaNative.hudSurface(xr)
					background?.let { it.onReady(); if(it.unavailable) showMessage(if(it.isMissing(it.style)) "Entorno «${CinemaBackground.NAMES[it.style]}» sin instalar: falta su .qpenv" else "Fondo «${CinemaBackground.NAMES[it.style]}» no disponible en estas gafas", 4000) }
				}
			}
			background?.tick()
			checkRoomCapture()
			// el ancho real de la pantalla (cambia con el fondo y el tamaño) para el 3D simulado
			background?.geometry()?.get(0)?.takeIf { it > 0f }?.let { if(::viewModel.isInitialized) viewModel.session.screenWidthM = it }
			val now = SystemClock.elapsedRealtime()
			if(::viewModel.isInitialized) viewModel.session.displayHz = CinemaNative.refreshRate(xr)
			if(now - lastHudDraw >= 500) { lastHudDraw = now; drawHud() }
			// Capturas de diagnóstico desde el PC, sin que el jugador pulse nada:
			//   files/capture_now  → una captura ya
			//   files/auto_capture → una captura cada 15 s mientras exista el fichero
			if(now - lastCaptureCheck >= 500)
			{
				lastCaptureCheck = now
				val flag = java.io.File(filesDir, "capture_now")
				if(flag.exists()) { flag.delete(); capture(false) }
				// files/rumble_now → prueba de vibración de 1,5 s en los Touch y el mando
				val rumbleFlag = java.io.File(filesDir, "rumble_now")
				if(rumbleFlag.exists())
				{
					rumbleFlag.delete()
					CinemaNative.setRumble(xr, 0.8f, 0.5f); com.metallic.chiaki.session.GamepadRumble.set(200, 120)
					handler.postDelayed({ if(xr != 0L) CinemaNative.setRumble(xr, 0f, 0f); com.metallic.chiaki.session.GamepadRumble.set(0, 0) }, 1500)
				}
				else if(java.io.File(filesDir, "auto_capture").exists() && now - lastAutoCapture >= 15000)
				{
					lastAutoCapture = now
					capture(false)
				}
			}
			handler.postDelayed(this, 50)
		}
	}

	/** Depuración desde el PC: files/room_capture → guarda la vista de la sala 3D en files/room.rgba */
	private var lastRoomCheck = 0L
	private fun checkRoomCapture()
	{
		val now = SystemClock.elapsedRealtime()
		if(now - lastRoomCheck < 500) return
		lastRoomCheck = now
		val flag = java.io.File(filesDir, "room_capture")
		if(flag.exists()) { flag.delete(); CinemaNative.captureRoom(xr, java.io.File(filesDir, "room.rgba").path) }
	}

	private fun showMessage(text: String, durationMs: Long = 2500)
	{
		message = text
		messageUntil = SystemClock.elapsedRealtime() + durationMs
		lastHudDraw = 0
	}

	private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
		color = Color.rgb(170, 255, 170); textSize = 30f; typeface = Typeface.MONOSPACE
	}
	private val msgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
		color = Color.WHITE; textSize = 38f; typeface = Typeface.DEFAULT_BOLD
	}
	private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(185, 0, 0, 0) }

	private val hzPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
		color = Color.rgb(170, 255, 170); textSize = 64f; typeface = Typeface.DEFAULT_BOLD
	}

	private fun drawHud()
	{
		val s = hud ?: return
		val now = SystemClock.elapsedRealtime()
		val msg = if(now < messageUntil) message else null
		// Modos del panel: 0 solo Hz · 1 estadísticas completas · 2 oculto
		val mode = hudMode
		val m = menu
		if(m != null && m.open)
		{
			CinemaNative.setHudVisible(xr, true)
			val canvas: Canvas = try { s.lockHardwareCanvas() } catch(e: Throwable) { return }
			try
			{
				canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
				canvas.scale(1f, -1f, canvas.width / 2f, canvas.height / 2f)
				m.draw(canvas)
			}
			finally { s.unlockCanvasAndPost(canvas) }
			return
		}
		val stats = if(mode == 1 && ::viewModel.isInitialized) viewModel.session.overlayText() else null
		val showHz = mode == 0
		val visible = msg != null || stats != null || showHz
		CinemaNative.setHudVisible(xr, visible)
		if(!visible) return
		val canvas: Canvas = try { s.lockHardwareCanvas() } catch(e: Throwable) { return }
		try
		{
			canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
			// La superficie de OpenXR cuenta las filas al revés: dibujar invertido en vertical
			canvas.scale(1f, -1f, canvas.width / 2f, canvas.height / 2f)
			val hzText = "%.0f Hz".format(CinemaNative.refreshRate(xr))
			if(stats == null && msg == null)
			{
				// Panel pequeño solo con los Hz
				val w = hzPaint.measureText(hzText) + 48f
				canvas.drawRoundRect(RectF(0f, 0f, w, 96f), 24f, 24f, bgPaint)
				canvas.drawText(hzText, 24f, 70f, hzPaint)
				return
			}
			var y = 52f
			val lines = mutableListOf<String>()
			stats?.let {
				val l = it.split("\n").map { line -> line.replace(Regex(" · pantalla .*Hz.*"), "") }
				lines += (l.firstOrNull() ?: "") + " · " + hzText
				lines += l.drop(1)
			}
			// Los avisos largos (p. ej. «la PS5 no responde…») se reparten en varias líneas
			val msgLines = msg?.let { wrap(it, msgPaint, canvas.width - 56f) } ?: emptyList()
			val textW = maxOf(msgLines.maxOfOrNull { msgPaint.measureText(it) } ?: 0f, lines.maxOfOrNull { textPaint.measureText(it) } ?: 0f,
				if(showHz) hzPaint.measureText(hzText) else 0f)
			val h = 20f + msgLines.size * 48f + (if(showHz) 76f else 0f) + lines.size * 38f
			canvas.drawRoundRect(RectF(0f, 0f, minOf(canvas.width.toFloat(), textW + 56f), minOf(canvas.height.toFloat(), h)), 24f, 24f, bgPaint)
			for(line in msgLines) { canvas.drawText(line, 28f, y, msgPaint); y += 48f }
			if(showHz) { canvas.drawText(hzText, 28f, y + 18f, hzPaint); y += 76f }
			for(line in lines)
			{
				if(y > canvas.height - 10) break
				canvas.drawText(line, 28f, y, textPaint); y += 38f
			}
		}
		finally { s.unlockCanvasAndPost(canvas) }
	}

	private fun wrap(text: String, paint: Paint, maxWidth: Float): List<String>
	{
		val out = mutableListOf<String>()
		var line = ""
		for(word in text.split(" "))
		{
			val candidate = if(line.isEmpty()) word else "$line $word"
			if(paint.measureText(candidate) > maxWidth && line.isNotEmpty()) { out += line; line = word }
			else line = candidate
		}
		if(line.isNotEmpty()) out += line
		return out.take(5)
	}

	/** Pantalla sin entorno; el tamaño y la distancia elegidos (y los entornos) se aplican sobre ella. */
	private fun applyScreen() = CinemaNative.setScreen(xr, CinemaBackground.BASE_WIDTH, CinemaBackground.BASE_DISTANCE)

	// ---------------------------------------------------------------- mandos Touch como DualSense
	//   gatillos → L2/R2 · agarres → L1/R1 · A B X Y → ✕ ○ □ △ · sticks y sus clics → sticks, L3/R3
	//   Menú pulsado solo → OPTIONS. Manteniendo Menú: stick izq. = cruceta, A = panel táctil,
	//   B = Create, Y = PS, X = fondo, gatillo der. = 3D, gatillo izq. = panel de estadísticas, agarres = distancia.
	private object Tb { const val A = 0; const val B = 1; const val X = 2; const val Y = 3; const val MENU = 4
		const val LSTICK = 5; const val RSTICK = 6; const val LGRIP = 7; const val RGRIP = 8 }
	private var fnUsed = false
	private var prevTouchButtons = 0
	private var prevFnL2 = false
	private var prevFnR2 = false

	/** Llamado desde cinema-xr.c (hilo de OpenXR) cuando cambia el estado de los mandos Touch. */
	@Suppress("unused")
	fun onXrGamepad(buttons: Int, lx: Float, ly: Float, rx: Float, ry: Float, l2: Float, r2: Float)
	{
		if(finishing) return
		// Menú de fondos abierto: los Touch lo manejan a él y el juego recibe el mando en reposo
		if(menu?.open == true)
		{
			handler.post { menu?.let { if(it.open) { it.handleTouch(buttons, lx, ly, rx, ry); lastHudDraw = 0 } } }
			if(::viewModel.isInitialized && prevTouchButtons != -1) viewModel.input.touchControllerState = com.metallic.chiaki.lib.ControllerState()
			prevTouchButtons = -1   // al cerrar, nada cuenta como «recién pulsado» por error
			return
		}
		if(prevTouchButtons == -1) prevTouchButtons = buttons
		if(!::viewModel.isInitialized)
		{
			// modo prueba: X abre el menú
			if(buttons and (1 shl Tb.X) != 0 && prevTouchButtons and (1 shl Tb.X) == 0) handler.post { openMenu() }
			prevTouchButtons = buttons
			return
		}
		fun on(bit: Int) = buttons and (1 shl bit) != 0
		fun was(bit: Int) = prevTouchButtons and (1 shl bit) != 0
		fun axis(v: Float) = (v.coerceIn(-1f, 1f) * Short.MAX_VALUE).toInt().toShort()
		fun trig(v: Float) = (v.coerceIn(0f, 1f) * 255f).toInt().toUByte()
		val st = com.metallic.chiaki.lib.ControllerState()
		var b = 0U
		val menu = on(Tb.MENU)
		if(menu && !was(Tb.MENU)) fnUsed = false
		if(menu)
		{
			// Capa «Menú»: cruceta y botones que no tienen los Touch
			if(ly > 0.5f) b = b or com.metallic.chiaki.lib.ControllerState.BUTTON_DPAD_UP
			if(ly < -0.5f) b = b or com.metallic.chiaki.lib.ControllerState.BUTTON_DPAD_DOWN
			if(lx < -0.5f) b = b or com.metallic.chiaki.lib.ControllerState.BUTTON_DPAD_LEFT
			if(lx > 0.5f) b = b or com.metallic.chiaki.lib.ControllerState.BUTTON_DPAD_RIGHT
			if(on(Tb.A)) b = b or com.metallic.chiaki.lib.ControllerState.BUTTON_TOUCHPAD
			if(on(Tb.B)) b = b or com.metallic.chiaki.lib.ControllerState.BUTTON_SHARE
			if(on(Tb.Y)) b = b or com.metallic.chiaki.lib.ControllerState.BUTTON_PS
			val fnL2 = l2 > 0.6f; val fnR2 = r2 > 0.6f
			if(fnR2 && !prevFnR2) handler.post { nextStereo() }
			if(fnL2 && !prevFnL2) handler.post { toggleStats() }
			// agarre izq. = acercar la pantalla, agarre der. = alejarla
			val gripL = on(Tb.LGRIP) && !was(Tb.LGRIP); val gripR = on(Tb.RGRIP) && !was(Tb.RGRIP)
			if(gripL) handler.post { moveScreen(-1) }
			if(gripR) handler.post { moveScreen(+1) }
			// X = siguiente fondo
			if(on(Tb.X) && !was(Tb.X)) handler.post { openMenu() }
			prevFnL2 = fnL2; prevFnR2 = fnR2
			if(b != 0U || fnL2 || fnR2 || on(Tb.LGRIP) || on(Tb.RGRIP) || on(Tb.X)) fnUsed = true
			st.rightX = axis(rx); st.rightY = axis(-ry)
		}
		else
		{
			prevFnL2 = false; prevFnR2 = false
			if(on(Tb.A)) b = b or com.metallic.chiaki.lib.ControllerState.BUTTON_CROSS
			if(on(Tb.B)) b = b or com.metallic.chiaki.lib.ControllerState.BUTTON_MOON
			if(on(Tb.X)) b = b or com.metallic.chiaki.lib.ControllerState.BUTTON_BOX
			if(on(Tb.Y)) b = b or com.metallic.chiaki.lib.ControllerState.BUTTON_PYRAMID
			if(on(Tb.LGRIP)) b = b or com.metallic.chiaki.lib.ControllerState.BUTTON_L1
			if(on(Tb.RGRIP)) b = b or com.metallic.chiaki.lib.ControllerState.BUTTON_R1
			if(on(Tb.LSTICK)) b = b or com.metallic.chiaki.lib.ControllerState.BUTTON_L3
			if(on(Tb.RSTICK)) b = b or com.metallic.chiaki.lib.ControllerState.BUTTON_R3
			// OpenXR cuenta la Y hacia arriba; el mando de PlayStation, hacia abajo
			st.leftX = axis(lx); st.leftY = axis(-ly)
			st.rightX = axis(rx); st.rightY = axis(-ry)
			st.l2State = trig(l2); st.r2State = trig(r2)
		}
		// Menú pulsado y soltado sin usar la capa → OPTIONS durante un instante
		val optionsTap = !menu && was(Tb.MENU) && !fnUsed
		if(optionsTap) b = b or com.metallic.chiaki.lib.ControllerState.BUTTON_OPTIONS
		st.buttons = b
		prevTouchButtons = buttons
		viewModel.input.touchControllerState = st
		if(optionsTap)
		{
			val release = st.copy(buttons = b and com.metallic.chiaki.lib.ControllerState.BUTTON_OPTIONS.inv())
			handler.postDelayed({ if(prevTouchButtons and (1 shl Tb.MENU) == 0) viewModel.input.touchControllerState = release }, 120)
		}
	}

	// ---------------------------------------------------------------- mando: atajos con Create
	//   ↑ fluidez · ↓ contador · → color · ← sombras · △ nitidez · ✕ limpieza · L1/R1 tamaño · L2/R2 distancia · L3 menú «Cine»
	//   R3 tamaño y distancia como vienen en el fondo
	private var createHeld = false
	private var comboUsed = false
	private var createDownEvent: KeyEvent? = null
	private var hatComboActive = false

	private fun combo(action: () -> Unit) { comboUsed = true; action() }

	private fun toggleFluidity() = combo {
		val on = viewModel.session.toggleInterpolation()
		showMessage(when(on) { true -> "Fluidez 60 fps: ACTIVADA"; false -> "Fluidez 60 fps: desactivada"; null -> "Activa «Fluidez 60 fps» en Ajustes" })
	}
	private fun toggleStats() = combo {
		hudMode = (hudMode + 1) % 3; prefs.cinemaHudMode = hudMode
		showMessage("Panel: " + arrayOf("solo Hz", "estadísticas completas", "oculto")[hudMode])
	}
	private fun nextColor() = combo {
		val m = (viewModel.session.colorMode + 1) % 3
		viewModel.session.colorMode = m; prefs.colorMode = m
		showMessage("Color: " + arrayOf("natural", "vivo", "muy vivo")[m])
	}
	private fun nextShadow() = combo {
		val l = (viewModel.session.shadowLevel + 1) % com.metallic.chiaki.session.FrameInterpolator.SHADOW_LEVELS
		viewModel.session.shadowLevel = l; prefs.shadowLevel = l
		showMessage("Sombras: " + com.metallic.chiaki.session.FrameInterpolator.SHADOW_LABEL[l])
	}
	private var lastCaptureCheck = 0L
	private var lastAutoCapture = 0L
	private fun captureCombo() = combo { capture(true) }
	/** Guarda 4 fotogramas seguidos (entrada de la PS5 y salida procesada) en captures/<hora>/;
	 *  se conservan los 15 grupos más recientes. */
	private fun capture(announce: Boolean)
	{
		if(!::viewModel.isInitialized) return
		val root = java.io.File(filesDir, "captures")
		root.listFiles()?.filter { it.isDirectory }?.sortedBy { it.name }?.dropLast(14)?.forEach { it.deleteRecursively() }
		val dir = java.io.File(root, java.text.SimpleDateFormat("HHmmss", java.util.Locale.ROOT).format(java.util.Date()))
		val ok = viewModel.session.requestCapture(dir, 4)
		if(announce) showMessage(if(ok) "Captura guardada (4 fotogramas)" else "Captura: aún no hay vídeo")
	}
	private fun nextStereo()
	{
		comboUsed = true
		val l = (viewModel.session.stereoLevel + 1) % 3
		viewModel.session.stereoLevel = l; prefs.stereoLevel = l
		showMessage("3D: " + arrayOf("desactivado", "suave", "intenso")[l])
	}
	private fun nextCinemaRes() = combo { setCinemaRes((prefs.cinemaRes + 1) % 3) }

	/** Resolución por ojo de la pantalla de cine (0 = 1080p 1:1, 1 = 1440p, 2 = 4K), sin salir del juego. */
	private fun setCinemaRes(r: Int)
	{
		if(!::viewModel.isInitialized) return
		if(resChanging) { showMessage("Cambiando la resolución…"); return }
		prefs.cinemaRes = r
		val size = prefs.cinemaEyeSize
		if(size.first == cinemaW && size.second == cinemaH) { showMessage("Pantalla de cine: " + CINEMA_RES_NAMES[prefs.cinemaRes]); return }
		resChanging = true
		resTarget = size
		CinemaNative.resizeVideo(xr, size.first * 2, size.second)
		showMessage("Pantalla de cine: " + CINEMA_RES_NAMES[prefs.cinemaRes] + "…")
	}

	/** Llamado en cada vuelta del bucle mientras cambia la resolución. */
	private fun pollResChange()
	{
		if(resRetargeting) return
		val s = CinemaNative.pendingVideoSurface(xr) ?: return
		val (w, h) = resTarget
		fun finish(ok: Boolean)
		{
			CinemaNative.commitVideo(xr)
			cinemaW = w; cinemaH = h
			resChanging = false; resRetargeting = false
			showMessage(if(ok) "Pantalla de cine: " + CINEMA_RES_NAMES[prefs.cinemaRes] else "No se pudo cambiar la resolución")
		}
		resRetargeting = true
		// Sin vídeo todavía (conectando): basta con cambiar de pantalla; se enganchará a la nueva
		if(!attached || !viewModel.session.retargetOutput(s, w * 2, h) { ok -> handler.post { finish(ok) } })
			finish(true)
	}

	private fun openMenu() = combo {
		val m = menu ?: return@combo
		if(m.open) return@combo
		m.show()
		lastHudDraw = 0
	}
	private fun onMenuClosed(saved: Boolean)
	{
		val bg = background ?: return
		val curve = menu?.curve ?: 0
		if(saved && ::prefs.isInitialized) { prefs.cinemaBackground = bg.style; prefs.cinemaCurve = curve }
		showMessage(if(saved) "Fondo: ${CinemaBackground.NAMES[bg.style]} · pantalla ${CinemaNative.CURVE_NAMES[curve]}" else "Sin cambios")
	}
	private fun nextDeband() = combo {
		val l = (viewModel.session.debandLevel + 1) % 3
		viewModel.session.debandLevel = l; prefs.debandLevel = l
		showMessage("Limpieza de compresión: " + arrayOf("no", "suave", "fuerte")[l])
	}
	private fun nextSharp() = combo {
		val l = (viewModel.session.sharpLevel + 1) % 3
		viewModel.session.sharpLevel = l; prefs.sharpLevel = l
		showMessage("Nitidez: " + arrayOf("no", "media", "alta")[l])
	}
	private fun resize(delta: Int) = combo { background?.resize(delta); announceScreen() }
	private fun moveScreen(delta: Int) = combo { background?.move(delta); announceScreen() }
	private fun resetScreen() = combo { background?.resetAdjust(); announceScreen() }
	/** El ancho y la distancia reales los calcula el hilo de OpenXR en el siguiente fotograma */
	private fun announceScreen() = handler.postDelayed({
		val bg = background ?: return@postDelayed
		val g = bg.geometry()
		showMessage("Pantalla: %.1f m de ancho a %.1f m (tamaño %d %% · distancia %d %%)".format(g[0], g[1],
			(bg.scale * 100f).roundToInt(), (bg.push * 100f).roundToInt()))
	}, 60)

	override fun dispatchKeyEvent(event: KeyEvent): Boolean
	{
		// Menú de fondos abierto: se queda con todo salvo Create (para no dejarlo «pulsado»)
		menu?.let { m ->
			if(m.open && event.keyCode != KeyEvent.KEYCODE_BUTTON_SELECT) { m.handleKey(event); lastHudDraw = 0; return true }
		}
		if(!::viewModel.isInitialized)
		{
			// modo prueba: L3 o Select abren el menú
			if(event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 &&
				(event.keyCode == KeyEvent.KEYCODE_BUTTON_THUMBL || event.keyCode == KeyEvent.KEYCODE_BUTTON_SELECT)) { openMenu(); return true }
			return super.dispatchKeyEvent(event)
		}
		if(event.keyCode == KeyEvent.KEYCODE_BACK && event.source and InputDevice.SOURCE_GAMEPAD != InputDevice.SOURCE_GAMEPAD)
			return super.dispatchKeyEvent(event)
		if(event.keyCode == KeyEvent.KEYCODE_BUTTON_SELECT)
		{
			if(event.action == KeyEvent.ACTION_DOWN)
			{
				if(event.repeatCount == 0) { createHeld = true; comboUsed = false; createDownEvent = KeyEvent(event) }
				return true
			}
			if(event.action == KeyEvent.ACTION_UP)
			{
				createHeld = false
				val down = createDownEvent
				createDownEvent = null
				if(!comboUsed && down != null) { viewModel.input.dispatchKeyEvent(down); viewModel.input.dispatchKeyEvent(event) }
				return true
			}
		}
		if(createHeld)
		{
			val action: (() -> Unit)? = when(event.keyCode)
			{
				KeyEvent.KEYCODE_DPAD_UP -> ::toggleFluidity
				KeyEvent.KEYCODE_DPAD_DOWN -> ::toggleStats
				KeyEvent.KEYCODE_DPAD_RIGHT -> ::nextColor
				KeyEvent.KEYCODE_DPAD_LEFT -> ::nextShadow
				KeyEvent.KEYCODE_BUTTON_Y -> ::nextSharp
				KeyEvent.KEYCODE_BUTTON_A -> ::nextDeband
				KeyEvent.KEYCODE_BUTTON_X -> ::captureCombo
				KeyEvent.KEYCODE_BUTTON_B -> ::nextStereo
				KeyEvent.KEYCODE_BUTTON_L1 -> { { resize(-1) } }
				KeyEvent.KEYCODE_BUTTON_R1 -> { { resize(+1) } }
				KeyEvent.KEYCODE_BUTTON_L2 -> { { moveScreen(-1) } }
				KeyEvent.KEYCODE_BUTTON_R2 -> { { moveScreen(+1) } }
				KeyEvent.KEYCODE_BUTTON_THUMBL -> ::openMenu
				KeyEvent.KEYCODE_BUTTON_THUMBR -> ::resetScreen
				KeyEvent.KEYCODE_BUTTON_START -> ::nextCinemaRes
				else -> null
			}
			if(action != null)
			{
				if(event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) action()
				return true
			}
		}
		return viewModel.input.dispatchKeyEvent(event) || super.dispatchKeyEvent(event)
	}

	/** El click del panel táctil del DualSense llega como pulsación de ratón */
	override fun dispatchTouchEvent(event: MotionEvent): Boolean
	{
		if(::viewModel.isInitialized && menu?.open != true && viewModel.input.onPointerEvent(event))
			return true
		return super.dispatchTouchEvent(event)
	}

	override fun onGenericMotionEvent(event: MotionEvent): Boolean
	{
		menu?.let { m -> if(m.open) { m.handleMotion(event); lastHudDraw = 0; return true } }
		if(!::viewModel.isInitialized) return super.onGenericMotionEvent(event)
		val hatY = event.getAxisValue(MotionEvent.AXIS_HAT_Y)
		val hatX = event.getAxisValue(MotionEvent.AXIS_HAT_X)
		if(createHeld && !hatComboActive && (abs(hatY) > 0.5f || abs(hatX) > 0.5f))
		{
			hatComboActive = true
			when
			{
				hatY < -0.5f -> toggleFluidity()
				hatY > 0.5f -> toggleStats()
				hatX < -0.5f -> nextShadow()
				else -> nextColor()
			}
			return true
		}
		if(hatComboActive)
		{
			if(abs(hatY) < 0.5f && abs(hatX) < 0.5f) hatComboActive = false
			return true
		}
		return viewModel.input.onGenericMotionEvent(event) || super.onGenericMotionEvent(event)
	}
}
