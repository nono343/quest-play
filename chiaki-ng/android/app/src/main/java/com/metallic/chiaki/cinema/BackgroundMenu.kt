// Quest Play – menú «Cine» dentro de la VR, sin salir del juego: fondo, forma, tamaño, distancia y resolución de la pantalla.
// Se abre con Create + L3 (mando) o Menú + X (Touch). ↑↓ recorren la lista (el fondo cambia en directo);
// en las filas de abajo, ←→ eligen la forma (curva / suave / plana), agrandan o achican y acercan o alejan.
// ✕/A guarda, ○/B vuelve al fondo y la forma de antes (el tamaño y la distancia se guardan al momento).
// Mientras está abierto, los botones no llegan al juego.
package com.metallic.chiaki.cinema

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.view.KeyEvent
import android.view.MotionEvent
import kotlin.math.abs
import kotlin.math.roundToInt

class BackgroundMenu(
	private val bg: CinemaBackground,
	curve: Int,
	/** Aplicar una forma de pantalla (en directo, también al cancelar) */
	private val onCurve: (Int) -> Unit,
	private val onClose: (saved: Boolean) -> Unit,
	/** Resolución de la pantalla de cine: nombre actual y paso ←→ (se aplica al momento) */
	private val resName: () -> String = { "" },
	private val onRes: (Int) -> Unit = {})
{
	companion object
	{
		private val SHAPE_ROW = CinemaBackground.COUNT
		private val SIZE_ROW = CinemaBackground.COUNT + 1
		private val DIST_ROW = CinemaBackground.COUNT + 2
		private val RES_ROW = CinemaBackground.COUNT + 3
		private val ROWS = CinemaBackground.COUNT + 4
		/** Filas de fondos que caben en el panel de 1024x512 (con las cuatro de la pantalla debajo) */
		private const val VISIBLE_ROWS = 6
	}

	var open = false; private set
	/** La fila de resolución solo sale donde se puede cambiar (PlayStation; en Xbox no) */
	private val hasRes get() = resName().isNotEmpty()
	/** Forma de la pantalla elegida (0 curva, 1 suave, 2 plana) */
	var curve = curve.coerceIn(0, 2); private set
	private var sel = 0
	private var originalBg = 0
	private var originalCurve = 0

	fun show()
	{
		originalBg = bg.style
		originalCurve = curve
		sel = bg.style
		open = true
		touchPrimed = false
		hatX = 0; hatY = 0; stickY = 0; stickX = 0
	}

	/** ↑↓: siguiente fila disponible (los fondos se aplican al pasar por ellos). */
	private fun move(d: Int)
	{
		var s = sel
		for(i in 0 until ROWS)
		{
			s = (s + d + ROWS) % ROWS
			if(s == RES_ROW && !hasRes) continue
			if(s >= SHAPE_ROW || bg.isSupported(s)) break
		}
		sel = s
		if(sel < SHAPE_ROW) bg.select(sel)
	}

	/** ←→: en las filas de la pantalla cambian forma, tamaño o distancia; en las de fondos, igual que ↑↓. */
	private fun side(d: Int)
	{
		when(sel)
		{
			SHAPE_ROW -> { curve = (curve + d + 3) % 3; onCurve(curve) }
			SIZE_ROW -> bg.resize(d)
			DIST_ROW -> bg.move(d)
			RES_ROW -> onRes(d)
			else -> move(d)
		}
	}

	private fun confirm() { open = false; onClose(true) }

	private fun cancel()
	{
		bg.select(originalBg)
		if(curve != originalCurve) { curve = originalCurve; onCurve(curve) }
		open = false
		onClose(false)
	}

	/** Mando: con el menú abierto se queda con todas las pulsaciones. */
	fun handleKey(event: KeyEvent): Boolean
	{
		if(event.action != KeyEvent.ACTION_DOWN) return true
		when(event.keyCode)
		{
			KeyEvent.KEYCODE_DPAD_UP -> move(-1)
			KeyEvent.KEYCODE_DPAD_DOWN -> move(+1)
			KeyEvent.KEYCODE_DPAD_LEFT -> side(-1)
			KeyEvent.KEYCODE_DPAD_RIGHT -> side(+1)
			KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_BUTTON_THUMBL ->
				if(event.repeatCount == 0) confirm()
			KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_BACK -> if(event.repeatCount == 0) cancel()
		}
		return true
	}

	private var hatX = 0
	private var hatY = 0
	private var stickY = 0
	private var stickX = 0

	/** Cruceta como eje (hat) y stick izquierdo, con detección de flanco. */
	fun handleMotion(event: MotionEvent): Boolean
	{
		fun dir(v: Float, th: Float) = if(v > th) 1 else if(v < -th) -1 else 0
		val hy = dir(event.getAxisValue(MotionEvent.AXIS_HAT_Y), 0.5f)
		val hx = dir(event.getAxisValue(MotionEvent.AXIS_HAT_X), 0.5f)
		val sy = dir(event.getAxisValue(MotionEvent.AXIS_Y), 0.6f)
		val sx = dir(event.getAxisValue(MotionEvent.AXIS_X), 0.6f)
		when
		{
			hy != 0 && hy != hatY -> move(hy)
			hx != 0 && hx != hatX -> side(hx)
			sy != 0 && sy != stickY -> move(sy)
			sx != 0 && sx != stickX -> side(sx)
		}
		hatY = hy; hatX = hx; stickY = sy; stickX = sx
		return true
	}

	private var touchPrimed = false
	private var prevTouch = 0
	private var prevTouchY = 0
	private var prevTouchX = 0

	/** Mandos Touch (hilo principal): stick ↑↓ elige, ←→ cambia la forma, A acepta, B cancela. */
	fun handleTouch(buttons: Int, lx: Float, ly: Float, rx: Float, ry: Float)
	{
		val y = if(abs(ly) > abs(ry)) ly else ry
		val x = if(abs(lx) > abs(rx)) lx else rx
		val dy = if(y > 0.6f) -1 else if(y < -0.6f) 1 else 0   // OpenXR: + es arriba
		val dx = if(x > 0.6f) 1 else if(x < -0.6f) -1 else 0
		if(!touchPrimed) { touchPrimed = true; prevTouch = buttons; prevTouchY = dy; prevTouchX = dx; return }
		fun pressed(bit: Int) = buttons and (1 shl bit) != 0 && prevTouch and (1 shl bit) == 0
		if(dy != 0 && dy != prevTouchY) move(dy)
		else if(dx != 0 && dx != prevTouchX) side(dx)
		prevTouch = buttons; prevTouchY = dy; prevTouchX = dx
		if(pressed(0)) confirm() else if(pressed(1)) cancel()
	}

	// ---------------------------------------------------------------- dibujo (en el panel de 1024x512)
	private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(215, 8, 8, 14) }
	private val selPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(255, 255, 79, 139) }
	private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(90, 255, 255, 255); strokeWidth = 2f }
	private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 38f; typeface = Typeface.DEFAULT_BOLD }
	private val itemPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 31f }
	private val offPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(255, 110, 110, 120); textSize = 31f }
	private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(255, 190, 190, 200); textSize = 24f }

	/** Primera fila de fondos a la vista (la lista no cabe entera en el panel) */
	private var first = 0

	/** Dibuja el menú arriba a la izquierda (el lienzo ya viene invertido para OpenXR). */
	fun draw(c: Canvas)
	{
		val rowH = 38f
		val w = 640f
		val top = 58f
		val visible = minOf(VISIBLE_ROWS, CinemaBackground.COUNT)
		// mover la ventana lo justo para que se vea la fila elegida
		if(sel < SHAPE_ROW)
		{
			if(sel < first) first = sel
			if(sel >= first + visible) first = sel - visible + 1
		}
		first = first.coerceIn(0, CinemaBackground.COUNT - visible)
		val h = top + visible * rowH + 10f + (if(hasRes) 4 else 3) * rowH + 44f
		c.drawRoundRect(RectF(0f, 0f, w, h), 26f, 26f, boxPaint)
		c.drawText("Cine", 30f, 42f, titlePaint)
		if(first > 0) c.drawText("▲", w - 56f, 42f, hintPaint)
		var y = top
		fun row(i: Int, text: String, paint: Paint = itemPaint)
		{
			if(i == sel) c.drawRoundRect(RectF(16f, y + 2f, w - 16f, y + rowH - 2f), 12f, 12f, selPaint)
			c.drawText(text, 34f, y + 28f, paint)
			y += rowH
		}
		for(i in first until first + visible)
		{
			val name = CinemaBackground.NAMES[i].replaceFirstChar { it.uppercase() }
			val ok = bg.isSupported(i)
			row(i, when { ok -> name; bg.isMissing(i) -> "$name (sin instalar)"; else -> "$name (no disponible)" }, if(ok) itemPaint else offPaint)
		}
		if(first + visible < CinemaBackground.COUNT) c.drawText("▼", w - 56f, y - 8f, hintPaint)
		c.drawLine(24f, y + 5f, w - 24f, y + 5f, linePaint)
		y += 10f
		val g = bg.geometry()
		row(SHAPE_ROW, "Forma:  ◀  " + CinemaNative.CURVE_NAMES[curve] + "  ▶")
		row(SIZE_ROW, "Tamaño:  ◀  %.1f m de ancho (%d %%)  ▶".format(g[0], (bg.scale * 100f).roundToInt()))
		row(DIST_ROW, "Distancia:  ◀  %.1f m (%d %%)  ▶".format(g[1], (bg.push * 100f).roundToInt()))
		if(hasRes) row(RES_ROW, "Resolución:  ◀  " + resName() + "  ▶")
		c.drawText("↑↓ elegir · ←→ cambiar · ✕/A guardar · ○/B cancelar", 30f, y + 30f, hintPaint)
	}
}
