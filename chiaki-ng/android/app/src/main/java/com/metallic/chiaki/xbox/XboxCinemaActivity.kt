// Quest Play – Xbox en el modo cine inmersivo (pantalla curva OpenXR), igual que la PS5.
package com.metallic.chiaki.xbox

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.view.KeyEvent
import android.view.Surface
import android.view.View
import com.metallic.chiaki.cinema.CinemaNative

class XboxCinemaActivity : XboxStreamActivity()
{
	private var xr = 0L
	private var background: com.metallic.chiaki.cinema.CinemaBackground? = null
	private var ambient = false
	private var menu: com.metallic.chiaki.cinema.BackgroundMenu? = null
	private var attached = false
	private var hud: Surface? = null
	private var hudMode = 0          // 0 solo Hz · 1 estadísticas · 2 oculto
	private var message: String? = null
	private var messageUntil = 0L
	private var lastHudDraw = 0L

	override fun setupOutput()
	{
		setContentView(View(this).apply { setBackgroundColor(Color.BLACK) })
		hudMode = prefs.cinemaHudMode.coerceIn(0, 2)
		xr = CinemaNative.create(this, com.metallic.chiaki.cinema.CinemaActivity.CINEMA_W * 2, com.metallic.chiaki.cinema.CinemaActivity.CINEMA_H, true)
		background = com.metallic.chiaki.cinema.CinemaBackground(xr, prefs.cinemaBackground,
			com.metallic.chiaki.cinema.CinemaBackground.sceneDir(this), prefs).apply {
			onAmbientChanged = { on -> ambient = on; if(hasSession) session.interpolator?.ambientEnabled = on }
		}
		CinemaNative.setCurve(xr, prefs.cinemaCurve)
		menu = com.metallic.chiaki.cinema.BackgroundMenu(background!!, prefs.cinemaCurve, { CinemaNative.setCurve(xr, it) }, onClose = { saved ->
			val bg = background!!
			val curve = menu?.curve ?: 0
			if(saved) { prefs.cinemaBackground = bg.style; prefs.cinemaCurve = curve }
			notify(if(saved) "Fondo: ${com.metallic.chiaki.cinema.CinemaBackground.NAMES[bg.style]} · pantalla ${CinemaNative.CURVE_NAMES[curve]}" else "Sin cambios")
		})
		applyScreen()
		handler.post(tick)
	}

	override fun extraCombos(): Map<Int, () -> Unit> = mapOf(
		KeyEvent.KEYCODE_BUTTON_L1 to { resize(-1) },
		KeyEvent.KEYCODE_BUTTON_R1 to { resize(+1) },
		KeyEvent.KEYCODE_BUTTON_L2 to { moveScreen(-1) },
		KeyEvent.KEYCODE_BUTTON_R2 to { moveScreen(+1) },
		KeyEvent.KEYCODE_BUTTON_THUMBR to { background?.resetAdjust(); announceScreen() },
		KeyEvent.KEYCODE_BUTTON_THUMBL to { nextBackground() },
	)

	private fun nextBackground()
	{
		val m = menu ?: return
		if(!m.open) { m.show(); lastHudDraw = 0 }
	}

	// Menú de fondos abierto: se queda con los botones (menos Vista, que sigue en los atajos para no quedarse «pulsado»)
	override fun dispatchKeyEvent(event: KeyEvent): Boolean
	{
		val m = menu
		if(m != null && m.open && event.keyCode != KeyEvent.KEYCODE_BUTTON_SELECT) { m.handleKey(event); lastHudDraw = 0; return true }
		return super.dispatchKeyEvent(event)
	}

	override fun dispatchGenericMotionEvent(event: android.view.MotionEvent): Boolean
	{
		val m = menu
		if(m != null && m.open) { m.handleMotion(event); lastHudDraw = 0; return true }
		return super.dispatchGenericMotionEvent(event)
	}

	/** Pantalla sin entorno; el tamaño y la distancia elegidos (y los entornos) se aplican sobre ella. */
	private fun applyScreen() = CinemaNative.setScreen(xr, com.metallic.chiaki.cinema.CinemaBackground.BASE_WIDTH,
		com.metallic.chiaki.cinema.CinemaBackground.BASE_DISTANCE)

	private fun resize(delta: Int) { background?.resize(delta); announceScreen() }
	private fun moveScreen(delta: Int) { background?.move(delta); announceScreen() }

	/** El ancho y la distancia reales los calcula el hilo de OpenXR en el siguiente fotograma */
	private fun announceScreen() = handler.postDelayed({
		val bg = background ?: return@postDelayed
		val g = bg.geometry()
		notify("Pantalla: %.1f m de ancho a %.1f m (tamaño %d %% · distancia %d %%)".format(g[0], g[1],
			Math.round(bg.scale * 100f), Math.round(bg.push * 100f)))
	}, 60)

	private val tick = object : Runnable
	{
		override fun run()
		{
			when(CinemaNative.state(xr))
			{
				CinemaNative.ERROR -> { onSessionEnded("El modo cine no está disponible"); return }
				CinemaNative.ENDED -> { finish(); return }
				CinemaNative.READY -> if(!attached)
				{
					CinemaNative.videoSurface(xr)?.let { s ->
						session.attachOutput(s, com.metallic.chiaki.cinema.CinemaActivity.CINEMA_W * 2, com.metallic.chiaki.cinema.CinemaActivity.CINEMA_H, flipY = true, sbs = true)
						attached = true
					}
					hud = CinemaNative.hudSurface(xr)
					background?.onReady()
				}
			}
			background?.tick()
			// el interpolador se crea al adjuntar la salida: mantener el ajuste de luz ambiente
			session.interpolator?.let { if(it.ambientEnabled != ambient) it.ambientEnabled = ambient }
			val now = SystemClock.elapsedRealtime()
			if(now - lastHudDraw >= 500) { lastHudDraw = now; drawHud() }
			handler.postDelayed(this, 50)
		}
	}

	override fun showStatus(text: String) { if(text.isNotEmpty()) notify(text) }

	override fun notify(text: String)
	{
		message = text
		messageUntil = SystemClock.elapsedRealtime() + 2500
		lastHudDraw = 0
	}

	override fun toggleStats()
	{
		hudMode = (hudMode + 1) % 3
		prefs.cinemaHudMode = hudMode
		notify("Panel: " + arrayOf("solo Hz", "estadísticas completas", "oculto")[hudMode])
	}

	private var ending = false
	override fun onSessionEnded(reason: String)
	{
		if(ending) return
		ending = true
		notify("Sesión terminada: $reason")
		handler.postDelayed({ finish() }, 3000)
	}

	override fun onDestroy()
	{
		handler.removeCallbacksAndMessages(null)
		if(hasSession) session.detachOutput()
		if(xr != 0L) { CinemaNative.destroy(xr); xr = 0L }
		super.onDestroy()
	}

	// ---------------------------------------------------------------- panel (Hz, estadísticas, avisos)
	private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(170, 255, 170); textSize = 30f; typeface = Typeface.MONOSPACE }
	private val msgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 44f; typeface = Typeface.DEFAULT_BOLD }
	private val hzPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(170, 255, 170); textSize = 64f; typeface = Typeface.DEFAULT_BOLD }
	private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(185, 0, 0, 0) }

	private fun drawHud()
	{
		val s = hud ?: return
		val now = SystemClock.elapsedRealtime()
		val msg = if(now < messageUntil) message else null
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
		val hzValue = CinemaNative.refreshRate(xr)
		val stats = if(hudMode == 1) session.overlayText(hzValue) else null
		val showHz = hudMode == 0
		val visible = msg != null || stats != null || showHz
		CinemaNative.setHudVisible(xr, visible)
		if(!visible) return
		val canvas: Canvas = try { s.lockHardwareCanvas() } catch(e: Throwable) { return }
		try
		{
			canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
			canvas.scale(1f, -1f, canvas.width / 2f, canvas.height / 2f)   // la superficie OpenXR va al revés
			val hzText = "%.0f Hz".format(hzValue)
			val lines = stats?.split("\n") ?: emptyList()
			val textW = maxOf(msg?.let { msgPaint.measureText(it) } ?: 0f, lines.maxOfOrNull { textPaint.measureText(it) } ?: 0f,
				if(showHz) hzPaint.measureText(hzText) else 0f)
			val h = 24f + (if(msg != null) 52f else 0f) + (if(showHz) 76f else 0f) + lines.size * 38f
			canvas.drawRoundRect(RectF(0f, 0f, minOf(canvas.width.toFloat(), textW + 56f), minOf(canvas.height.toFloat(), h)), 24f, 24f, bgPaint)
			var y = 52f
			if(msg != null) { canvas.drawText(msg, 28f, y, msgPaint); y += 52f }
			if(showHz) { canvas.drawText(hzText, 28f, y + 18f, hzPaint); y += 76f }
			for(line in lines) { if(y > canvas.height - 10) break; canvas.drawText(line, 28f, y, textPaint); y += 38f }
		}
		finally { s.unlockCanvasAndPost(canvas) }
	}
}
