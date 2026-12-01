// Quest Play – puente con la sesión WebRTC nativa de Xbox (cpp/xbox-rtc.cpp).
package com.metallic.chiaki.xbox

import android.view.Surface

object XboxNative
{
	init { System.loadLibrary("chiaki-jni") }

	@JvmStatic external fun create(width: Int, height: Int): Long
	@JvmStatic external fun setSurface(ptr: Long, surface: Surface?)
	/** Bloquea hasta reunir los candidatos (≤5 s): llamar fuera del hilo principal. JSON {sdp, candidates[]}. */
	@JvmStatic external fun createOffer(ptr: Long): String
	@JvmStatic external fun setAnswer(ptr: Long, sdp: String): Boolean
	@JvmStatic external fun addRemoteCandidate(ptr: Long, candidate: String, mid: String): Boolean
	@JvmStatic external fun waitConnected(ptr: Long, timeoutMs: Int): Boolean
	@JvmStatic external fun sendGamepad(ptr: Long, buttons: Int, lx: Int, ly: Int, rx: Int, ry: Int, lt: Int, rt: Int)
	@JvmStatic external fun requestKeyframe(ptr: Long)
	/** "ready", "ended:motivo", "vibrate:izq,der,ms" o null. */
	@JvmStatic external fun pollEvent(ptr: Long): String?
	/** [bytes de vídeo, RTT ms (-1 si no hay), unidades de vídeo] */
	@JvmStatic external fun stats(ptr: Long): DoubleArray
	@JvmStatic external fun destroy(ptr: Long)
}
