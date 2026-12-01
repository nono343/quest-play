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
	/** Cambiar el tamaño de la pantalla de cine en marcha: pedir → esperar [pendingVideoSurface] → pintar ahí → [commitVideo]. */
	@JvmStatic external fun resizeVideo(ptr: Long, width: Int, height: Int)
	@JvmStatic external fun pendingVideoSurface(ptr: Long): Surface?
	@JvmStatic external fun commitVideo(ptr: Long)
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
	/** Entorno 3D de un paquete .qpenv (ver [setScene]) */
	const val BG_SCENE = 4
	const val SUPPORT_PASSTHROUGH = 1
	const val SUPPORT_SCENE = 8
	/** Tamaño y distancia de la pantalla, como factores sobre la colocación de cada fondo (1 = como viene). */
	@JvmStatic external fun setScreenAdjust(ptr: Long, scale: Float, push: Float)
	/** La pantalla tal como se pinta: ancho y distancia al centro, en metros. */
	@JvmStatic external fun screenGeometry(ptr: Long): FloatArray?
	/** Color de la imagen (sRGB 0..1; izquierda, centro, derecha: 9 valores) que ilumina el entorno 3D. */
	@JvmStatic external fun setScreenLight(ptr: Long, rgb: FloatArray)
	/** Depuración: guardar lo que ve el ojo izquierdo en el entorno 3D (RGBA crudo con cabecera «ancho alto\n»). */
	@JvmStatic external fun captureRoom(ptr: Long, path: String)
	/** Bits SUPPORT_*; válido cuando el estado es READY. */
	@JvmStatic external fun backgroundSupport(ptr: Long): Int
	/** Paquete .qpenv (scripts/quest-environments.py) que se muestra con el fondo BG_SCENE; null = ninguno. */
	@JvmStatic external fun setScene(ptr: Long, path: String?)
	/** @param opacity solo para el passthrough: 1 = la sala tal cual, menos = más oscura */
	@JvmStatic external fun setBackground(ptr: Long, kind: Int, opacity: Float)
	@JvmStatic external fun destroy(ptr: Long)
}
