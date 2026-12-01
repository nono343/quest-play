// Quest Play – fondo del modo cine: lo que se ve alrededor de la pantalla, y el tamaño y la distancia de esta.
//
// Negro, tu sala (passthrough de las Quest 3) o un entorno 3D: paquetes .qpenv que cada usuario genera desde su
// archivo .obb de entornos con scripts/quest-environments.py y copia a Android/data/app.questplay/files/environments/
// (no van en la APK). Los pinta cinema-scene.c; aquí solo se elige el archivo y se le pasa el color de la imagen
// del juego, con el que la pantalla ilumina la sala.
//
// Cada fondo recuerda su tamaño y distancia de pantalla (factores sobre la colocación propia del entorno: encima
// de su pantalla de cine o en el sitio de su monitor). Los fondos sin entorno comparten uno.
package com.metallic.chiaki.cinema

import android.content.Context
import android.graphics.Color
import android.os.SystemClock
import com.metallic.chiaki.common.Preferences
import com.metallic.chiaki.session.AmbientLight
import java.io.File
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.roundToInt

class CinemaBackground(private val xr: Long, style: Int, private val sceneDir: File? = null, private val prefs: Preferences? = null)
{
	companion object
	{
		const val BLACK = 0
		const val ROOM = 1
		const val ROOM_DIM = 2
		/** Primer entorno 3D; los siguientes van en el orden de [SCENE_FILES] */
		const val FIRST_SCENE = 3
		/** Paquetes .qpenv de los entornos 3D (sin la extensión) */
		val SCENE_FILES = arrayOf("Auditorium", "ComputerRoom", "DarkCinema", "FirstClass", "GamingRoom", "HomeCinema",
			"HomeTheater", "ModernApartmentDay", "ModernApartmentEvening", "ModernApartmentNight", "PersonalTheater",
			"Riverbed", "Terrace", "SpaceSky", "PurpleNebula")
		/** Lo que se guarda en las preferencias (mismo orden que quest_cinema_background_values en quest_arrays.xml) */
		val KEYS = arrayOf("black", "room", "room_dim") + SCENE_FILES
		/** Mismo orden que quest_cinema_background_names en quest_arrays.xml */
		val NAMES = arrayOf("negro", "tu sala", "tu sala en penumbra",
			"auditorio", "sala de ordenadores", "cine oscuro", "primera clase", "sala gaming", "cine en casa", "sala de proyección",
			"apartamento de día", "apartamento al atardecer", "apartamento de noche", "cine privado", "río", "terraza",
			"cielo estrellado", "nebulosa púrpura")
		val COUNT = NAMES.size

		/** Fondo guardado → índice. Admite los números de versiones anteriores (había 8 fondos generados delante). */
		fun indexOfKey(key: String?): Int
		{
			val k = KEYS.indexOf(key)
			if(k >= 0) return k
			return when(val n = key?.toIntOrNull())
			{
				0, 1, 2 -> n
				3 -> FIRST_SCENE + SCENE_FILES.indexOf("HomeCinema")      // la antigua «sala de cine»
				4 -> FIRST_SCENE + SCENE_FILES.indexOf("SpaceSky")        // el antiguo «espacio»
				in 8..22 -> FIRST_SCENE + (n!! - 8)
				else -> BLACK
			}
		}

		/** Carpeta de los paquetes .qpenv: Android/data/app.questplay/files/environments. La crea la app: si la crea
		 *  adb, queda del usuario «shell» con permisos 770 y la app no puede leerla. */
		fun sceneDir(context: Context) = File(context.getExternalFilesDir(null), "environments").apply { mkdirs() }

		/** Pantalla sin entorno: 4,6 m de ancho a 3,4 m (77°, 1:1, la más nítida). Tamaño y distancia, sobre eso. */
		const val BASE_WIDTH = 4.6f
		const val BASE_DISTANCE = 3.4f
		/** Cada paso de tamaño o distancia, un 10 % */
		private const val STEP = 1.1f
		val SCALE_RANGE = 0.4f..3f
		val PUSH_RANGE = 0.3f..3f
	}

	var style = style.coerceIn(0, COUNT - 1); private set
	/** Llamado cuando cambia si hace falta medir el color del juego (entornos 3D). */
	var onAmbientChanged: ((Boolean) -> Unit)? = null
	private var ready = false
	private var support = 0

	private fun isScene(s: Int) = s >= FIRST_SCENE
	private fun sceneFile(s: Int) = sceneDir?.let { File(it, SCENE_FILES[s - FIRST_SCENE] + ".qpenv") }

	/** Entorno 3D cuyo paquete no está copiado en las gafas */
	fun isMissing(s: Int) = isScene(s) && sceneFile(s)?.isFile != true

	private fun supported(s: Int) = when
	{
		s == BLACK -> true
		s == ROOM || s == ROOM_DIM -> support and CinemaNative.SUPPORT_PASSTHROUGH != 0
		else -> support and CinemaNative.SUPPORT_SCENE != 0 && !isMissing(s)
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
		loadAdjust()
		onAmbientChanged?.invoke(isScene(style))
		if(!ready) return
		if(!supported(style)) { CinemaNative.setBackground(xr, CinemaNative.BG_BLACK, 1f); return }
		when(style)
		{
			BLACK -> CinemaNative.setBackground(xr, CinemaNative.BG_BLACK, 1f)
			ROOM -> CinemaNative.setBackground(xr, CinemaNative.BG_PASSTHROUGH, 0.9f)
			ROOM_DIM -> CinemaNative.setBackground(xr, CinemaNative.BG_PASSTHROUGH, 0.35f)
			else ->
			{
				ambAt = 0L
				CinemaNative.setScene(xr, sceneFile(style)!!.path)
				CinemaNative.setBackground(xr, CinemaNative.BG_SCENE, 1f)
			}
		}
	}

	/** Llamar a menudo (~20 veces/s) desde el hilo principal: pasa el color de la imagen al entorno. */
	fun tick()
	{
		if(!ready || !isScene(style) || !supported(style)) return
		updateAmbient(0.25f)
		CinemaNative.setScreenLight(xr, amb)
	}

	// ---------------------------------------------------------------- tamaño y distancia de la pantalla
	/** Tamaño (1 = como viene en este fondo) */
	var scale = 1f; private set
	/** Distancia (1 = como viene en este fondo) */
	var push = 1f; private set

	/** Los fondos sin entorno comparten tamaño y distancia; cada entorno tiene los suyos. */
	private fun adjustKey() = if(isScene(style)) SCENE_FILES[style - FIRST_SCENE] else "free"

	private fun loadAdjust()
	{
		val a = prefs?.cinemaAdjust(adjustKey()) ?: floatArrayOf(1f, 1f)
		scale = a[0].coerceIn(SCALE_RANGE); push = a[1].coerceIn(PUSH_RANGE)
		CinemaNative.setScreenAdjust(xr, scale, push)
	}

	private fun saveAdjust()
	{
		CinemaNative.setScreenAdjust(xr, scale, push)
		prefs?.setCinemaAdjust(adjustKey(), scale, push)
	}

	private fun step(v: Float, steps: Int, range: ClosedFloatingPointRange<Float>) =
		((v * STEP.pow(steps)).coerceIn(range) * 100f).roundToInt() / 100f

	/** Agranda (+) o achica (−) la pantalla, un 10 % por paso. Se guarda para este fondo. */
	fun resize(steps: Int) { scale = step(scale, steps, SCALE_RANGE); saveAdjust() }

	/** Aleja (+) o acerca (−) la pantalla, un 10 % por paso. Se guarda para este fondo. */
	fun move(steps: Int) { push = step(push, steps, PUSH_RANGE); saveAdjust() }

	/** Vuelve al tamaño y la distancia que trae este fondo. */
	fun resetAdjust() { scale = 1f; push = 1f; saveAdjust() }

	/** Ancho y distancia de la pantalla en metros, tal como se pinta ahora. */
	fun geometry(): FloatArray = CinemaNative.screenGeometry(xr) ?: floatArrayOf(0f, 0f)

	// ---------------------------------------------------------------- color de la imagen del juego
	private val amb = FloatArray(9)          // r, g, b de izquierda, centro y derecha (0..1, suavizado)
	private var ambAt = 0L

	/** Suaviza el color de la imagen del juego hacia [amb]. Sin partida, una luz cálida neutra. */
	private fun updateAmbient(tau: Float)
	{
		val now = SystemClock.elapsedRealtime()
		val dt = if(ambAt == 0L) 1f else ((now - ambAt) / 1000f).coerceIn(0f, 1f)
		ambAt = now
		val k = 1f - exp(-dt / tau)
		val fresh = AmbientLight.updatedAt != 0L && now - AmbientLight.updatedAt < 2000
		val idle = 0xFF8C8073.toInt()
		val src = if(fresh) intArrayOf(AmbientLight.left, AmbientLight.center, AmbientLight.right) else intArrayOf(idle, idle, idle)
		for(i in 0..2)
		{
			amb[i * 3] += (Color.red(src[i]) / 255f - amb[i * 3]) * k
			amb[i * 3 + 1] += (Color.green(src[i]) / 255f - amb[i * 3 + 1]) * k
			amb[i * 3 + 2] += (Color.blue(src[i]) / 255f - amb[i * 3 + 2]) * k
		}
	}
}
