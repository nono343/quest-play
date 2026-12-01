// Quest Play – puente con psn-remote.c (registro de la consola por la cuenta PSN, sin PIN).
package com.metallic.chiaki.psn

import com.metallic.chiaki.lib.RegistHost

object PsnNative
{
	init { System.loadLibrary("chiaki-jni") }

	/** Identificador de este dispositivo para PSN (se genera una vez y se guarda). */
	@JvmStatic external fun generateDuid(): String?

	/** Consolas de la cuenta: «nombre\tduid\t1|0». null si falla. Bloquea: llamar fuera del hilo principal. */
	@JvmStatic external fun listDevices(token: String, ps5: Boolean): Array<String>?

	/** Registro sin PIN. Bloquea hasta ~40 s. null si falla. */
	@JvmStatic external fun regist(token: String, duid: String, ps5: Boolean, accountId: ByteArray): RegistHost?

	@JvmStatic external fun cancel()
}

data class PsnDevice(val name: String, val duid: String, val remotePlayEnabled: Boolean)
{
	companion object
	{
		fun parse(line: String): PsnDevice?
		{
			val p = line.split('\t')
			return if(p.size == 3) PsnDevice(p[0], p[1], p[2] == "1") else null
		}
	}
}
