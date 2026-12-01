// Quest Play – inicio de sesión en PSN (OAuth del PS Remote Play), igual que chiaki-ng escritorio
// (gui/include/psnaccountid.h, gui/src/psntoken.cpp). El usuario escribe sus datos en la web de Sony;
// la app solo recibe el «code» de la redirección y lo cambia por un token.
package com.metallic.chiaki.psn

import android.content.Context
import android.util.Base64
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

class PsnAuth(context: Context)
{
	companion object
	{
		private const val CLIENT_ID = "ba495a24-818c-472b-b12d-ff231c1b5745"
		private const val CLIENT_SECRET = "mvaiZkRsAsI1IBkY"
		const val REDIRECT = "https://remoteplay.dl.playstation.net/remoteplay/redirect"
		private const val TOKEN_URL = "https://auth.api.sonyentertainmentnetwork.com/2.0/oauth/token"
		private const val SCOPE = "psn:clientapp referenceDataService:countryConfig.read pushNotification:webSocket.desktop.connect sessionManager:remotePlaySession.system.update"
	}

	private val prefs = context.getSharedPreferences("psn", Context.MODE_PRIVATE)

	/** Identificador fijo de este dispositivo para PSN; el token queda ligado a él. */
	val duid: String get() = prefs.getString("duid", null) ?: (PsnNative.generateDuid() ?: "").also {
		prefs.edit().putString("duid", it).apply()
	}

	val loginUrl: String get() = "https://auth.api.sonyentertainmentnetwork.com/2.0/oauth/authorize?service_entity=urn:service-entity:psn" +
			"&response_type=code&client_id=$CLIENT_ID&redirect_uri=$REDIRECT&scope=${enc(SCOPE)}&request_locale=es_ES" +
			"&ui=pr&service_logo=ps&layout_type=popup&smcid=remoteplay&prompt=always&PlatformPrivacyWs1=minimal&duid=$duid&"

	val accountIdBase64: String? get() = prefs.getString("account_id", null)
	val accountId: ByteArray? get() = accountIdBase64?.let { Base64.decode(it, Base64.NO_WRAP) }
	val signedIn: Boolean get() = prefs.getString("refresh_token", null) != null && accountIdBase64 != null

	fun signOut() = prefs.edit().remove("access_token").remove("refresh_token").remove("expiry").remove("account_id").apply()

	/** Cambia el «code» de la redirección por los tokens y averigua el Account ID. Bloquea. */
	@Throws(IOException::class)
	fun signIn(code: String)
	{
		saveTokens(post("grant_type=authorization_code&code=${enc(code)}&scope=${enc(SCOPE)}&redirect_uri=${enc(REDIRECT)}&"))
		val token = prefs.getString("access_token", null) ?: throw IOException("sin token")
		val info = request("$TOKEN_URL/$token", null)
		val userId = info.getString("user_id").toULong()
		val id = ByteArray(8) { i -> (userId shr (8 * i)).toByte() }   // little endian, como chiaki-ng
		val b64 = Base64.encodeToString(id, Base64.NO_WRAP)
		prefs.edit().putString("account_id", b64).apply()
	}

	/** Token válido (lo renueva si caduca en menos de 5 min). Bloquea. */
	@Throws(IOException::class)
	fun validToken(): String
	{
		val token = prefs.getString("access_token", null)
		if(token != null && prefs.getLong("expiry", 0) - System.currentTimeMillis() > 5 * 60_000) return token
		val refresh = prefs.getString("refresh_token", null) ?: throw IOException("Inicia sesión en PSN")
		saveTokens(post("grant_type=refresh_token&refresh_token=${enc(refresh)}&scope=${enc(SCOPE)}&redirect_uri=${enc(REDIRECT)}&"))
		return prefs.getString("access_token", null) ?: throw IOException("sin token")
	}

	private fun saveTokens(o: JSONObject)
	{
		val e = prefs.edit()
			.putString("access_token", o.getString("access_token"))
			.putLong("expiry", System.currentTimeMillis() + o.optLong("expires_in", 3600) * 1000)
		o.optString("refresh_token").takeIf { it.isNotEmpty() }?.let { e.putString("refresh_token", it) }
		e.apply()
	}

	private fun post(body: String) = request(TOKEN_URL, body)

	private fun request(url: String, body: String?): JSONObject
	{
		val c = URL(url).openConnection() as HttpURLConnection
		try
		{
			c.connectTimeout = 15000; c.readTimeout = 15000
			val basic = Base64.encodeToString("$CLIENT_ID:$CLIENT_SECRET".toByteArray(), Base64.NO_WRAP)
			c.setRequestProperty("Authorization", "Basic $basic")
			if(body != null)
			{
				c.requestMethod = "POST"; c.doOutput = true
				c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
				c.outputStream.use { it.write(body.toByteArray()) }
			}
			val ok = c.responseCode in 200..299
			val text = (if(ok) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
			if(!ok) throw IOException("PSN respondió ${c.responseCode}: ${text.take(200)}")
			return JSONObject(text)
		}
		finally { c.disconnect() }
	}

	private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
}
