// Quest Play – importa una PS5 ya registrada en Veyra (PC) para no repetir el registro con PIN.
// El PC deja files/veyra_import.json dentro de la app (adb run-as); se importa una vez y se borra.
package com.metallic.chiaki.common

import android.content.Context
import android.util.Log
import com.metallic.chiaki.lib.Target
import kotlinx.coroutines.flow.first
import org.json.JSONObject
import java.io.File

object VeyraImport {
	private const val TAG = "VeyraImport"

	private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

	/** Devuelve el nombre de la consola importada, o null si no había nada que importar. */
	suspend fun run(context: Context): String? {
		val file = File(context.filesDir, "veyra_import.json")
		if (!file.exists()) return null
		try {
			val j = JSONObject(file.readText())
			val db = getDatabase(context)
			val mac = MacAddress(j.getString("mac"))
			val registKey = hex(j.getString("registKey"))
			val rpKey = hex(j.getString("rpKey"))
			require(registKey.size == 16 && rpKey.size == 16) { "claves con tamaño incorrecto" }
			val name = j.optString("name", "PS5 (Veyra)")

			db.registeredHostDao().deleteByMac(mac)
			val id = db.registeredHostDao().insert(
				RegisteredHost(
					target = Target.PS5_1,
					apSsid = null, apBssid = null, apKey = null, apName = null,
					serverMac = mac,
					serverNickname = name,
					rpRegistKey = registKey,
					rpKeyType = 0,
					rpKey = rpKey,
				)
			)
			val host = j.getString("host")
			val existing = db.manualHostDao().getAll().first().firstOrNull { it.host == host }
			if (existing != null) db.manualHostDao().assignRegisteredHost(existing.id, id)
			else db.manualHostDao().insert(ManualHost(host = host, registeredHost = id))

			// Account ID (base64) para rellenar el formulario si alguna vez hay que volver a registrar
			j.optString("accountId").takeIf { it.isNotEmpty() }?.let {
				context.getSharedPreferences("veyra_import", Context.MODE_PRIVATE).edit().putString("psn_account_id", it).apply()
			}
			Log.i(TAG, "PS5 importada desde Veyra")
			return name
		} catch (e: Exception) {
			Log.e(TAG, "No se pudo importar el perfil de Veyra", e)
			return null
		} finally {
			file.delete()
		}
	}
}
