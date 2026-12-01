// Quest Play – fondo del modo cine: lo que se ve alrededor de la pantalla.
//
// Negro, tu sala (passthrough de las Quest 3) o un entorno 360° pintado aquí con Canvas sobre la
// swapchain equirectangular de cinema-xr.c (2:1: el ancho es la vuelta completa, el alto de suelo a techo;
// el centro de la imagen queda detrás de la pantalla). Los entornos fijos se pintan una vez; la «luz
// ambiente» se repinta unas 10 veces por segundo con el color de la imagen del juego (AmbientLight).
//
// Entornos 3D: paquetes .qpenv que cada usuario genera desde su archivo .obb de entornos con
// scripts/quest-environments.py y copia a Android/data/app.questplay/files/environments/ (no van en la APK).
// Los pinta cinema-scene.c; aquí solo se elige el archivo y se le pasa el color de la imagen del juego.
package com.metallic.chiaki.cinema

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import com.metallic.chiaki.session.AmbientLight
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import java.io.File
import kotlin.random.Random

class CinemaBackground(private val xr: Long, style: Int, private val sceneDir: File? = null)
{
	companion object
	{
		const val BLACK = 0
		const val ROOM = 1
		const val ROOM_DIM = 2
		const val THEATER = 3
		const val SPACE = 4
		const val SUNSET = 5
		const val NEON = 6
		const val AMBIENT = 7
		/** Primer entorno 3D; los siguientes van en el orden de [SCENE_FILES] */
		const val FIRST_SCENE = 8
		/** Paquetes .qpenv de los entornos 3D (sin la extensión) */
		val SCENE_FILES = arrayOf("Auditorium", "ComputerRoom", "DarkCinema", "FirstClass", "GamingRoom", "HomeCinema",
			"HomeTheater", "ModernApartmentDay", "ModernApartmentEvening", "ModernApartmentNight", "PersonalTheater",
			"Riverbed", "Terrace", "SpaceSky", "PurpleNebula")
		/** Mismo orden que quest_cinema_background_names en quest_arrays.xml */
		val NAMES = arrayOf("negro", "tu sala", "tu sala en penumbra", "sala de cine", "espacio", "atardecer", "neón tropical", "luz ambiente del juego",
			"auditorio", "sala de ordenadores", "cine oscuro", "primera clase", "sala gaming", "cine en casa", "sala de proyección",
			"apartamento de día", "apartamento al atardecer", "apartamento de noche", "cine privado", "río", "terraza",
			"cielo estrellado", "nebulosa púrpura")
		val COUNT = NAMES.size

		/**
		 * Carpeta de los paquetes .qpenv: Android/data/app.questplay/files/environments. La crea la app: si la crea
		 * adb, queda del usuario «shell» con permisos 770 y la app no puede leerla.
		 */
		fun sceneDir(context: Context) = File(context.getExternalFilesDir(null), "environments").apply { mkdirs() }
	}

	var style = style.coerceIn(0, COUNT - 1); private set
	/** Llamado cuando cambia si hace falta medir el color del juego (fondo «luz ambiente»). */
	var onAmbientChanged: ((Boolean) -> Unit)? = null
	private var ready = false
	private var support = 0
	private var drawnStyle = -1
	private var redrawAt = 0L

	private fun isScene(s: Int) = s >= FIRST_SCENE
	private fun sceneFile(s: Int) = sceneDir?.let { File(it, SCENE_FILES[s - FIRST_SCENE] + ".qpenv") }

	/** Entorno 3D cuyo paquete no está copiado en las gafas */
	fun isMissing(s: Int) = isScene(s) && sceneFile(s)?.isFile != true

	private fun supported(s: Int) = when
	{
		s == BLACK -> true
		s == ROOM || s == ROOM_DIM -> support and CinemaNative.SUPPORT_PASSTHROUGH != 0
		s == THEATER -> support and CinemaNative.SUPPORT_ROOM3D != 0
		isScene(s) -> support and CinemaNative.SUPPORT_SCENE != 0 && !isMissing(s)
		else -> support and CinemaNative.SUPPORT_ENVIRONMENT != 0
	}

	/** Se puede mostrar en estas gafas (antes de que la sesión esté lista se da todo por bueno, salvo los paquetes que faltan). */
	fun isSupported(s: Int) = if(!ready) !isMissing(s) else supported(s)

	/** Elige un fondo concreto y lo muestra ya. */
	fun select(s: Int)
	{
		val n = s.coerceIn(0, COUNT - 1)
		if(n == style) return
		style = n
		apply()
	}

	/** La sesión OpenXR ya está lista: aplicar el fondo guardado. */
	fun onReady()
	{
		if(ready) return
		ready = true
		support = CinemaNative.backgroundSupport(xr)
		apply()
	}

	/** Pasa al siguiente fondo disponible en estas gafas; devuelve su nombre. */
	fun next(): String
	{
		var s = style
		for(i in 0 until COUNT)
		{
			s = (s + 1) % COUNT
			if(isSupported(s)) break
		}
		style = s
		apply()
		return NAMES[style]
	}

	/** true si el fondo elegido no se puede mostrar en estas gafas (y se ve negro). */
	val unavailable get() = ready && !supported(style)

	private fun apply()
	{
		onAmbientChanged?.invoke(style == AMBIENT || style == THEATER || isScene(style))
		if(!ready) return
		if(!supported(style)) { CinemaNative.setBackground(xr, CinemaNative.BG_BLACK, 1f); return }
		if(isScene(style))
		{
			ambAt = 0L
			CinemaNative.setScene(xr, sceneFile(style)!!.path)
			CinemaNative.setBackground(xr, CinemaNative.BG_SCENE, 1f)
			return
		}
		when(style)
		{
			BLACK -> CinemaNative.setBackground(xr, CinemaNative.BG_BLACK, 1f)
			THEATER -> { ambAt = 0L; CinemaNative.setBackground(xr, CinemaNative.BG_ROOM3D, 1f) }
			ROOM -> CinemaNative.setBackground(xr, CinemaNative.BG_PASSTHROUGH, 0.9f)
			ROOM_DIM -> CinemaNative.setBackground(xr, CinemaNative.BG_PASSTHROUGH, 0.35f)
			else ->
			{
				// El entorno se muestra en cuanto está pintado (antes se vería el anterior o nada)
				drawnStyle = -1
				if(draw()) CinemaNative.setBackground(xr, CinemaNative.BG_ENVIRONMENT, 1f)
			}
		}
	}

	/** Llamar a menudo (~20 veces/s) desde el hilo principal. */
	fun tick()
	{
		if(!ready || style < THEATER || !supported(style)) return
		val now = SystemClock.elapsedRealtime()
		// Sala 3D y entornos 3D: los pinta el código nativo; aquí solo se le pasa el color de la imagen (~20 veces/s)
		if(style == THEATER || isScene(style))
		{
			updateAmbient(0.25f)
			CinemaNative.setScreenLight(xr, amb)
			return
		}
		if(drawnStyle != style) { if(draw()) CinemaNative.setBackground(xr, CinemaNative.BG_ENVIRONMENT, 1f); return }
		// Los fijos se vuelven a pintar una vez al cabo de 1 s por si el compositor no se quedó con el primero
		if(now >= redrawAt && (style == AMBIENT || redrawAt != Long.MAX_VALUE)) draw()
	}

	// ---------------------------------------------------------------- pintado
	private val W = 2048f
	private val H = 1024f
	/** Grados de giro (0 = delante, + = derecha) a coordenada x. */
	private fun x(yaw: Float) = W / 2f + yaw / 360f * W
	/** Grados de altura (0 = horizonte, + = arriba) a coordenada y. */
	private fun y(pitch: Float) = H / 2f - pitch / 180f * H
	private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

	private fun draw(): Boolean
	{
		val s = CinemaNative.environmentSurface(xr) ?: return false
		val canvas: Canvas = try { s.lockHardwareCanvas() } catch(e: Throwable) { return false }
		try
		{
			// La superficie de OpenXR cuenta las filas al revés (como el panel de avisos)
			canvas.scale(1f, -1f, W / 2f, H / 2f)
			canvas.scale(canvas.width / W, canvas.height / H)
			paint.reset(); paint.isAntiAlias = true
			when(style)
			{
				SPACE -> space(canvas)
				SUNSET -> sunset(canvas)
				NEON -> neon(canvas)
				AMBIENT -> ambient(canvas)
			}
		}
		finally { s.unlockCanvasAndPost(canvas) }
		val first = drawnStyle != style
		drawnStyle = style
		val now = SystemClock.elapsedRealtime()
		redrawAt = when { style == AMBIENT -> now + 100; first -> now + 1000; else -> Long.MAX_VALUE }
		return true
	}

	private fun vertical(c: Canvas, top: Float, bottom: Float, colors: IntArray, stops: FloatArray? = null)
	{
		paint.shader = LinearGradient(0f, top, 0f, bottom, colors, stops, Shader.TileMode.CLAMP)
		c.drawRect(0f, top, W, bottom, paint)
		paint.shader = null
	}

	/** Brillo difuso con forma de elipse (ancho en grados de giro, alto en grados de altura). Da la vuelta por los bordes. */
	private fun glow(c: Canvas, yaw: Float, pitch: Float, wDeg: Float, hDeg: Float, color: Int)
	{
		val cx = x(yaw); val cy = y(pitch)
		val rx = wDeg / 360f * W; val ry = hDeg / 180f * H
		if(rx < 0.5f || ry < 0.5f) return
		for(dx in floatArrayOf(-W, 0f, W))
		{
			val px = cx + dx
			if(px + rx < 0f || px - rx > W) continue
			val g = RadialGradient(px, cy, rx, intArrayOf(color, color and 0x00FFFFFF), null, Shader.TileMode.CLAMP)
			g.setLocalMatrix(Matrix().apply { setScale(1f, ry / rx, px, cy) })
			paint.shader = g
			c.drawOval(px - rx, cy - ry, px + rx, cy + ry, paint)
		}
		paint.shader = null
	}

	private fun argb(a: Int, rgb: Int) = (a shl 24) or (rgb and 0xFFFFFF)

	// ---- Espacio: estrellas, vía láctea, nebulosas y un planeta
	private fun space(c: Canvas)
	{
		vertical(c, 0f, H, intArrayOf(0xFF010208.toInt(), 0xFF050A1C.toInt(), 0xFF010208.toInt()))
		val rnd = Random(7)
		// vía láctea: banda inclinada (una sinusoide en la imagen equirectangular)
		for(i in 0 until 420)
		{
			val yaw = rnd.nextFloat() * 360f - 180f
			val pitch = 28f * sin(Math.toRadians((yaw + 40f).toDouble())).toFloat() + (rnd.nextFloat() - 0.5f) * 16f
			val tint = if(rnd.nextBoolean()) 0x8A7CFF else 0x5FA8FF
			glow(c, yaw, pitch, 10f + rnd.nextFloat() * 14f, 6f + rnd.nextFloat() * 8f, argb(10 + rnd.nextInt(12), tint))
		}
		glow(c, -120f, 22f, 70f, 40f, 0x30FF4FA0)
		glow(c, 135f, -12f, 80f, 45f, 0x2830E0D0)
		// estrellas repartidas por igual en la esfera
		for(i in 0 until 2600)
		{
			val yaw = rnd.nextFloat() * 360f - 180f
			val pitch = Math.toDegrees(asin((rnd.nextFloat() * 2f - 1f).toDouble())).toFloat()
			val big = rnd.nextFloat() < 0.04f
			val r = if(big) 1.6f + rnd.nextFloat() * 1.4f else 0.6f + rnd.nextFloat() * 0.9f
			val a = 90 + rnd.nextInt(165)
			paint.color = argb(a, when(rnd.nextInt(6)) { 0 -> 0xBFD4FF; 1 -> 0xFFE1B8; else -> 0xFFFFFF })
			val stretch = 1f / cos(Math.toRadians(pitch.toDouble())).toFloat().coerceAtLeast(0.15f)
			c.drawOval(x(yaw) - r * stretch, y(pitch) - r, x(yaw) + r * stretch, y(pitch) + r, paint)
			if(big) glow(c, yaw, pitch, 1.6f * stretch, 1.6f, argb(60, 0xCFE0FF))
		}
		// planeta a la izquierda, arriba
		val px = x(-72f); val py = y(24f); val pr = 70f
		paint.shader = RadialGradient(px + pr * 0.4f, py - pr * 0.4f, pr * 1.5f,
			intArrayOf(0xFFE7A86A.toInt(), 0xFF8A4A3A.toInt(), 0xFF1A0E14.toInt()), floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
		c.drawOval(px - pr * 1.1f, py - pr, px + pr * 1.1f, py + pr, paint)
		paint.shader = null
		glow(c, -72f, 24f, 34f, 30f, 0x30FFB070)
	}

	// ---- Atardecer junto al mar
	private fun sunset(c: Canvas)
	{
		val hz = y(0f)
		vertical(c, 0f, hz, intArrayOf(0xFF141E46.toInt(), 0xFF3C3A78.toInt(), 0xFF8A4F8C.toInt(), 0xFFE97F5C.toInt(), 0xFFFFC575.toInt()),
			floatArrayOf(0f, 0.45f, 0.7f, 0.9f, 1f))
		glow(c, -58f, 3f, 120f, 40f, 0x70FFB060)
		glow(c, -58f, 3f, 14f, 12f, 0xFFFFE7B0.toInt())
		// nubes alargadas
		val rnd = Random(3)
		for(i in 0 until 26)
		{
			val yaw = rnd.nextFloat() * 360f - 180f
			glow(c, yaw, 8f + rnd.nextFloat() * 26f, 30f + rnd.nextFloat() * 40f, 2.5f + rnd.nextFloat() * 3f,
				argb(60 + rnd.nextInt(60), if(rnd.nextBoolean()) 0xFF9A8A else 0xFFC890))
		}
		// colinas lejanas
		paint.color = 0xFF2A1F3E.toInt()
		val hills = Path().apply {
			moveTo(0f, hz)
			var yaw = -180f
			while(yaw <= 180f) { lineTo(x(yaw), y(1.5f + 3f * abs(sin(Math.toRadians(yaw * 3.0)).toFloat()) * (if(abs(yaw) > 100f) 1f else 0.3f))); yaw += 4f }
			lineTo(W, hz); close()
		}
		c.drawPath(hills, paint)
		// mar con el reflejo del sol
		vertical(c, hz, H, intArrayOf(0xFF3B3560.toInt(), 0xFF1A1A38.toInt(), 0xFF080A16.toInt()), floatArrayOf(0f, 0.25f, 1f))
		for(i in 0 until 40)
		{
			val pitch = -1f - i * 1.1f
			val w = 6f + rnd.nextFloat() * 10f
			glow(c, -58f + (rnd.nextFloat() - 0.5f) * 8f, pitch, w, 0.6f, argb(90 - i * 2, 0xFFB070))
		}
	}

	// ---- Neón tropical: cielo rosa y naranja, ciudad con luces de neón, palmeras y mar turquesa
	private fun neon(c: Canvas)
	{
		val hz = y(0f)
		vertical(c, 0f, hz, intArrayOf(0xFF12082E.toInt(), 0xFF4A1470.toInt(), 0xFFC22D7E.toInt(), 0xFFFF6A5A.toInt(), 0xFFFFB46A.toInt()),
			floatArrayOf(0f, 0.42f, 0.72f, 0.9f, 1f))
		// sol grande y bajo, a la derecha
		glow(c, 72f, 6f, 110f, 46f, 0x80FF5A8A.toInt())
		paint.shader = LinearGradient(0f, y(16f), 0f, y(0f), 0xFFFFE08A.toInt(), 0xFFFF4F8B.toInt(), Shader.TileMode.CLAMP)
		c.drawOval(x(62f), y(16f), x(82f), y(-4f), paint)
		paint.shader = null
		val rnd = Random(11)
		// ciudad en el horizonte
		var yaw = -180f
		val neonColors = intArrayOf(0xFF4FD8, 0x3FF3E0, 0xFFB84F, 0xB06BFF)
		while(yaw < 180f)
		{
			val w = 1.5f + rnd.nextFloat() * 3.5f
			val tall = if(abs(yaw) > 110f || abs(yaw - 30f) < 25f) 3f + rnd.nextFloat() * 9f else 1f + rnd.nextFloat() * 4f
			paint.color = 0xFF1A0A2C.toInt()
			c.drawRect(x(yaw), y(tall), x(yaw + w) - 1f, hz + 1f, paint)
			// ventanas y rótulos de neón
			for(k in 0 until (tall * 3).toInt())
			{
				if(rnd.nextFloat() < 0.55f) continue
				paint.color = argb(150 + rnd.nextInt(100), neonColors[rnd.nextInt(neonColors.size)])
				val wx = x(yaw) + 2f + rnd.nextFloat() * (x(yaw + w) - x(yaw) - 6f)
				val wy = y(tall) + 3f + rnd.nextFloat() * (hz - y(tall) - 6f)
				c.drawRect(wx, wy, wx + 2.5f, wy + 2.5f, paint)
			}
			if(tall > 6f && rnd.nextFloat() < 0.5f)
			{
				val col = neonColors[rnd.nextInt(neonColors.size)]
				glow(c, yaw + w / 2f, tall, w * 1.6f, 1.5f, argb(140, col))
				paint.color = argb(255, col); c.drawRect(x(yaw), y(tall) - 1f, x(yaw + w) - 1f, y(tall) + 2f, paint)
			}
			yaw += w
		}
		// mar turquesa con reflejos rosas
		vertical(c, hz, H, intArrayOf(0xFF167C8A.toInt(), 0xFF0B3C52.toInt(), 0xFF04121E.toInt()), floatArrayOf(0f, 0.3f, 1f))
		for(i in 0 until 60)
		{
			glow(c, rnd.nextFloat() * 360f - 180f, -1f - rnd.nextFloat() * 18f, 8f + rnd.nextFloat() * 16f, 0.5f,
				argb(70 + rnd.nextInt(60), if(rnd.nextBoolean()) 0xFF5FA0 else 0xFFB46A))
		}
		glow(c, 72f, -6f, 22f, 26f, 0x60FF8AA0)
		// palmeras a contraluz a los lados
		for((py, h) in listOf(-62f to 32f, -100f to 40f, -150f to 28f, 112f to 36f, 148f to 30f, 175f to 24f)) palm(c, py, h)
	}

	private fun palm(c: Canvas, yaw: Float, height: Float)
	{
		val base = y(-14f); val top = y(-14f + height)
		val bx = x(yaw); val lean = (if(yaw < 0) 1f else -1f) * height * 0.9f
		paint.style = Paint.Style.STROKE; paint.strokeCap = Paint.Cap.ROUND
		paint.color = 0xFF0E0418.toInt(); paint.strokeWidth = 7f
		val trunk = Path().apply { moveTo(bx, base); quadTo(bx - lean * 0.2f, (base + top) / 2f, bx + lean, top) }
		c.drawPath(trunk, paint)
		paint.strokeWidth = 5f
		val tx = bx + lean
		for(k in 0 until 9)
		{
			val ang = Math.toRadians(-160.0 + k * 40.0)
			val len = 38f + (k % 3) * 8f
			val ex = tx + (cos(ang) * len).toFloat(); val ey = top - (sin(ang) * len * 0.55f).toFloat() + len * 0.35f
			val frond = Path().apply { moveTo(tx, top); quadTo((tx + ex) / 2f, top - 18f, ex, ey) }
			c.drawPath(frond, paint)
		}
		paint.style = Paint.Style.FILL
	}

	// ---- Luz ambiente: sala a oscuras iluminada por la pantalla con el color del juego
	private val amb = FloatArray(9)          // r, g, b de izquierda, centro y derecha (0..1, suavizado)
	private var ambAt = 0L

	/** Suaviza el color de la imagen del juego hacia [amb]. Sin partida, una luz neutra (gris o cálida en la sala). */
	private fun updateAmbient(tau: Float)
	{
		val now = SystemClock.elapsedRealtime()
		val dt = if(ambAt == 0L) 1f else ((now - ambAt) / 1000f).coerceIn(0f, 1f)
		ambAt = now
		val k = 1f - exp(-dt / tau)
		val fresh = AmbientLight.updatedAt != 0L && now - AmbientLight.updatedAt < 2000
		val idle = if(style == THEATER || isScene(style)) 0xFF8C8073.toInt() else 0xFF303038.toInt()
		val src = if(fresh) intArrayOf(AmbientLight.left, AmbientLight.center, AmbientLight.right) else intArrayOf(idle, idle, idle)
		for(i in 0..2)
		{
			amb[i * 3] += (Color.red(src[i]) / 255f - amb[i * 3]) * k
			amb[i * 3 + 1] += (Color.green(src[i]) / 255f - amb[i * 3 + 1]) * k
			amb[i * 3 + 2] += (Color.blue(src[i]) / 255f - amb[i * 3 + 2]) * k
		}
	}

	private fun ambient(c: Canvas)
	{
		updateAmbient(0.35f)   // ~0,35 s: sigue los cambios de escena sin parpadear
		fun col(i: Int, alpha: Int, gain: Float): Int
		{
			// realzar algo el color (la luz reflejada se ve más saturada que la media de la imagen)
			val r = amb[i * 3]; val g = amb[i * 3 + 1]; val b = amb[i * 3 + 2]
			val l = (r + g + b) / 3f
			fun ch(v: Float) = ((l + (v - l) * 1.4f) * gain * 255f).toInt().coerceIn(0, 255)
			return Color.argb(alpha, ch(r), ch(g), ch(b))
		}
		c.drawColor(0xFF040405.toInt())
		vertical(c, 0f, H, intArrayOf(0xFF020203.toInt(), 0xFF09090B.toInt(), 0xFF020203.toInt()))
		// paredes laterales con el color de su lado de la imagen; techo y suelo con un reflejo más débil
		glow(c, -70f, 0f, 170f, 120f, col(0, 150, 0.9f))
		glow(c, 70f, 0f, 170f, 120f, col(2, 150, 0.9f))
		glow(c, 0f, 0f, 200f, 110f, col(1, 170, 1f))
		glow(c, 0f, 45f, 160f, 50f, col(1, 70, 0.7f))
		glow(c, 0f, -40f, 160f, 50f, col(1, 90, 0.7f))
		glow(c, 180f, 0f, 160f, 90f, col(1, 35, 0.6f))
	}
}
