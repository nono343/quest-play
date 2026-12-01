// Quest Play – puente con el modo cine OpenXR (cpp/cinema-xr.c).
package com.metallic.chiaki.cinema

import android.app.Activity
import android.view.Surface

object CinemaNative
{
	const val STARTING = 0
	const val READY = 1
	const val ENDED = 2
	const val ERROR = -1

	init { System.loadLibrary("chiaki-jni") }

	/** @param sbs la imagen llega lado a lado (izquierda | derecha), una mitad por ojo: necesario para el 3D */
	@JvmStatic external fun create(activity: Activity, videoWidth: Int, videoHeight: Int, sbs: Boolean): Long
	/** Mandos Touch como mando de consola: el estado llega a `onXrGamepad(botones, lx, ly, rx, ry, l2, r2)` de la actividad. */
	@JvmStatic external fun setTouchGamepad(ptr: Long, enabled: Boolean)
	/** Vibración de los mandos Touch, 0..1 (izquierdo = motor fuerte, derecho = suave). */
	@JvmStatic external fun setRumble(ptr: Long, left: Float, right: Float)
	@JvmStatic external fun state(ptr: Long): Int
	@JvmStatic external fun videoSurface(ptr: Long): Surface?
	@JvmStatic external fun hudSurface(ptr: Long): Surface?
	@JvmStatic external fun refreshRate(ptr: Long): Float
	@JvmStatic external fun setScreen(ptr: Long, widthMeters: Float, radiusMeters: Float)
	@JvmStatic external fun setHudVisible(ptr: Long, visible: Boolean)
	/** Forma de la pantalla: 0 curva, 1 suave, 2 plana (ocupan el mismo ángulo de visión). */
	@JvmStatic external fun setCurve(ptr: Long, curve: Int)
	val CURVE_NAMES = arrayOf("curva", "curva suave", "plana")
	/** Lo que hay detrás de la pantalla (lo gestiona [CinemaBackground]). */
	const val BG_BLACK = 0
	const val BG_PASSTHROUGH = 1
	const val BG_ENVIRONMENT = 2
	const val BG_ROOM3D = 3
	/** Entorno 3D de un paquete .qpenv (ver [setScene]) */
	const val BG_SCENE = 4
	const val SUPPORT_PASSTHROUGH = 1
	const val SUPPORT_ENVIRONMENT = 2
	const val SUPPORT_ROOM3D = 4
	const val SUPPORT_SCENE = 8
	/** Color de la imagen (sRGB 0..1; izquierda, centro, derecha: 9 valores) que ilumina la sala 3D. */
	@JvmStatic external fun setScreenLight(ptr: Long, rgb: FloatArray)
	/** Depuración: guardar lo que ve el ojo izquierdo en la sala 3D (RGBA crudo con cabecera «ancho alto\n»). */
	@JvmStatic external fun captureRoom(ptr: Long, path: String)
	/** Superficie del fondo 360° (equirectangular 2:1); null si las gafas no lo admiten. */
	@JvmStatic external fun environmentSurface(ptr: Long): Surface?
	/** Bits SUPPORT_*; válido cuando el estado es READY. */
	@JvmStatic external fun backgroundSupport(ptr: Long): Int
	/** Paquete .qpenv (scripts/quest-environments.py) que se muestra con el fondo BG_SCENE; null = ninguno. */
	@JvmStatic external fun setScene(ptr: Long, path: String?)
	/** @param opacity solo para el passthrough: 1 = la sala tal cual, menos = más oscura */
	@JvmStatic external fun setBackground(ptr: Long, kind: Int, opacity: Float)
	@JvmStatic external fun destroy(ptr: Long)
}
