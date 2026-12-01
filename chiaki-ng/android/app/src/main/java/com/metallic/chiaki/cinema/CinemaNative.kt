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
	@JvmStatic external fun destroy(ptr: Long)
}
