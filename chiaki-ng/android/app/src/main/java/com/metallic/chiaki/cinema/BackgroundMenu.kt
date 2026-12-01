// Quest Play – menú «Cine» dentro de la VR, sin salir del juego: fondo y forma de la pantalla.
// Se abre con Create + L3 (mando) o Menú + X (Touch). ↑↓ recorren la lista (el fondo cambia en directo);
// en la fila «Pantalla», ←→ eligen curva / suave / plana. ✕/A guarda, ○/B vuelve a como estaba.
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

class BackgroundMenu(
	private val bg: CinemaBackground,
	curve: Int,
	/** Aplicar una forma de pantalla (en directo, también al cancelar) */
	private val onCurve: (Int) -> Unit,
	private val onClose: (saved: Boolean) -> Unit)
{
	companion object
	{
		private val SCREEN_ROW = CinemaBackground.COUNT
		/** Filas de fondos que caben en el panel de 1024x512 */
		private const val VISIBLE_ROWS = 9
	}

	var open = false; private set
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
		val rows = CinemaBackground.COUNT + 1
		var s = sel
		for(i in 0 until rows)
		{
			s = (s + d + rows) % rows
			if(s == SCREEN_ROW || bg.isSupported(s)) break
		}
		sel = s
		if(sel != SCREEN_ROW) bg.select(sel)
	}

	/** ←→: en la fila de la pantalla cambia la forma; en las demás, igual que ↑↓. */
	private fun side(d: Int)
	{
		if(sel != SCREEN_ROW) { move(d); return }
		curve = (curve + d + 3) % 3
		onCurve(curve)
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
		val rowH = 40f
		val w = 640f
		val top = 60f
		val visible = minOf(VISIBLE_ROWS, CinemaBackground.COUNT)
		// mover la ventana lo justo para que se vea la fila elegida
		if(sel != SCREEN_ROW)
		{
			if(sel < first) first = sel
			if(sel >= first + visible) first = sel - visible + 1
		}
		first = first.coerceIn(0, CinemaBackground.COUNT - visible)
		val h = top + visible * rowH + 10f + rowH + 46f
		c.drawRoundRect(RectF(0f, 0f, w, h), 26f, 26f, boxPaint)
		c.drawText("Cine · fondo", 30f, 44f, titlePaint)
		if(first > 0) c.drawText("▲", w - 56f, 44f, hintPaint)
		var y = top
		for(i in first until first + visible)
		{
			val name = CinemaBackground.NAMES[i].replaceFirstChar { it.uppercase() }
			val ok = bg.isSupported(i)
			if(i == sel) c.drawRoundRect(RectF(16f, y + 2f, w - 16f, y + rowH - 2f), 12f, 12f, selPaint)
			val label = when { ok -> name; bg.isMissing(i) -> "$name (sin instalar)"; else -> "$name (no disponible)" }
			c.drawText(label, 34f, y + 29f, if(ok) itemPaint else offPaint)
			y += rowH
		}
		if(first + visible < CinemaBackground.COUNT) c.drawText("▼", w - 56f, y - 8f, hintPaint)
		c.drawLine(24f, y + 5f, w - 24f, y + 5f, linePaint)
		y += 10f
		if(sel == SCREEN_ROW) c.drawRoundRect(RectF(16f, y + 2f, w - 16f, y + rowH - 2f), 12f, 12f, selPaint)
		c.drawText("Pantalla:  ◀  " + CinemaNative.CURVE_NAMES[curve] + "  ▶", 34f, y + 29f, itemPaint)
		y += rowH
		c.drawText("↑↓ elegir · ←→ forma · ✕/A guardar · ○/B cancelar", 30f, y + 32f, hintPaint)
	}
}
