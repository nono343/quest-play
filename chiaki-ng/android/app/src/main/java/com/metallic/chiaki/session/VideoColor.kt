// Quest Play – espacio de color del vídeo decodificado (lo rellena video-decoder.c al cambiar el formato).
package com.metallic.chiaki.session

object VideoColor
{
	const val TRANSFER_PQ = 6    // SMPTE ST 2084 (HDR10)
	const val TRANSFER_HLG = 7

	init { System.loadLibrary("chiaki-jni") }

	@JvmStatic external fun transfer(): Int
	@JvmStatic external fun standard(): Int

	/** 0 SDR · 1 HDR10 (PQ) · 2 HLG */
	fun hdrMode(): Int = when(transfer()) { TRANSFER_PQ -> 1; TRANSFER_HLG -> 2; else -> 0 }
}
