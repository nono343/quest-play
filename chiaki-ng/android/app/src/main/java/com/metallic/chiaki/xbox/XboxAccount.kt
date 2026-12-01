// Quest Play – Xbox sign-in (device code). The user signs in on Microsoft's own page
// (microsoft.com/link) from a phone or PC; this app never sees the password.
// Flow from xal-node / Greenlight (MIT), as in Veyra's Account.cpp.
// Unofficial: it borrows the xbox.com web client id like every open-source client; Microsoft
// can change or block this at any time.
package com.metallic.chiaki.xbox

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

data class DeviceCode(
	val userCode: String,
	val deviceCode: String,
	val verificationUri: String,
	val expiresIn: Int,
	val interval: Int,
)

enum class SignInPoll { PENDING, SLOW_DOWN, DONE, EXPIRED, DECLINED, FAILED }

data class StreamingAccess(val host: String, val gsToken: String, val region: String, val expiresAt: Long)

class XboxAccount(context: Context) {
	companion object {
		const val CLIENT_ID = "1f907974-e22b-4810-a9de-d9647380c97e"
		const val SCOPE = "xboxlive.signin openid profile offline_access"
		private const val MS = "https://login.microsoftonline.com/consumers/oauth2/v2.0"

		fun describeXboxError(body: String): String? = try {
			when (JSONObject(body).optLong("XErr")) {
				2148916233L -> "Esta cuenta de Microsoft aún no tiene perfil de Xbox. Entra una vez en xbox.com para crearlo."
				2148916235L -> "Xbox Live no está disponible en el país o región de esta cuenta."
				2148916236L, 2148916237L -> "Esta cuenta necesita verificación de adulto en xbox.com."
				2148916238L -> "Es una cuenta infantil: un adulto del grupo familiar debe permitirlo."
				else -> null
			}
		} catch (e: Exception) { null }
	}

	private val prefs = context.getSharedPreferences("xbox_account", Context.MODE_PRIVATE)
	private var refreshToken: String? = prefs.getString("refresh", null)
	private var accessToken: String? = prefs.getString("access", null)
	private var accessExpiresAt: Long = prefs.getLong("accessExpires", 0)
	private var userToken: String? = null
	private var userTokenExpiresAt = 0L
	private var streaming: StreamingAccess? = null

	private fun now() = System.currentTimeMillis() / 1000

	val signedIn get() = refreshToken != null

	@Synchronized
	fun signOut() {
		refreshToken = null; accessToken = null; userToken = null; streaming = null
		prefs.edit().clear().apply()
	}

	private fun store() {
		prefs.edit()
			.putString("refresh", refreshToken)
			.putString("access", accessToken)
			.putLong("accessExpires", accessExpiresAt)
			.apply()
	}

	fun beginSignIn(): DeviceCode {
		val r = XboxHttp.ok(
			XboxHttp.formPost("$MS/devicecode", XboxHttp.form("client_id" to CLIENT_ID, "scope" to SCOPE)),
			"Solicitud de código"
		)
		val j = JSONObject(r.body)
		return DeviceCode(
			j.getString("user_code"), j.getString("device_code"),
			j.optString("verification_uri", "https://www.microsoft.com/link"),
			j.optInt("expires_in", 900), maxOf(1, j.optInt("interval", 5)),
		)
	}

	@Synchronized
	fun pollSignIn(code: DeviceCode): SignInPoll {
		val r = XboxHttp.formPost(
			"$MS/token", XboxHttp.form(
				"grant_type" to "urn:ietf:params:oauth:grant-type:device_code",
				"client_id" to CLIENT_ID, "device_code" to code.deviceCode,
			)
		)
		val j = try { JSONObject(r.body) } catch (e: Exception) { return SignInPoll.FAILED }
		if (r.status in 200..299) {
			refreshToken = j.optString("refresh_token").ifEmpty { return SignInPoll.FAILED }
			accessToken = j.optString("access_token").ifEmpty { return SignInPoll.FAILED }
			accessExpiresAt = now() + j.optLong("expires_in", 3600)
			userToken = null; streaming = null
			store()
			return SignInPoll.DONE
		}
		return when (j.optString("error")) {
			"authorization_pending" -> SignInPoll.PENDING
			"slow_down" -> SignInPoll.SLOW_DOWN
			"expired_token", "code_expired" -> SignInPoll.EXPIRED
			"authorization_declined", "access_denied" -> SignInPoll.DECLINED
			else -> SignInPoll.FAILED
		}
	}

	// Caller holds the lock.
	private fun userAccessToken(): String {
		val refresh = refreshToken ?: throw IllegalStateException("Sin sesión iniciada")
		accessToken?.let { if (accessExpiresAt - 60 > now()) return it }
		val r = XboxHttp.formPost(
			"$MS/token", XboxHttp.form(
				"client_id" to CLIENT_ID, "grant_type" to "refresh_token",
				"refresh_token" to refresh, "scope" to SCOPE,
			)
		)
		if (r.status == 400 || r.status == 401) {
			signOut()
			throw ServiceError(r.status, r.body, "La sesión de Microsoft ha caducado. Vuelve a iniciar sesión.")
		}
		val j = JSONObject(XboxHttp.ok(r, "Renovar sesión").body)
		accessToken = j.getString("access_token")
		accessExpiresAt = now() + j.optLong("expires_in", 3600)
		j.optString("refresh_token").takeIf { it.isNotEmpty() }?.let { refreshToken = it }
		store()
		return accessToken!!
	}

	private fun parseTime(text: String): Long = try {
		val f = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US)
		f.timeZone = TimeZone.getTimeZone("UTC")
		f.parse(text.take(19))!!.time / 1000
	} catch (e: Exception) { 0 }

	private fun xstsUserToken(): String {
		userToken?.let { if (userTokenExpiresAt - 60 > now()) return it }
		val body = JSONObject()
			.put("Properties", JSONObject()
				.put("AuthMethod", "RPS")
				.put("RpsTicket", "d=" + userAccessToken())
				.put("SiteName", "user.auth.xboxlive.com"))
			.put("RelyingParty", "http://auth.xboxlive.com")
			.put("TokenType", "JWT")
		val r = XboxHttp.xblPost("https://user.auth.xboxlive.com/user/authenticate", body.toString())
		val j = JSONObject(XboxHttp.ok(r, "Autenticación de Xbox Live").body)
		userToken = j.getString("Token")
		userTokenExpiresAt = parseTime(j.optString("NotAfter")).takeIf { it > 0 } ?: (now() + 3600)
		return userToken!!
	}

	@Synchronized
	fun streamingAccess(): StreamingAccess {
		streaming?.let { if (it.expiresAt - 120 > now()) return it }
		val auth = JSONObject()
			.put("Properties", JSONObject().put("SandboxId", "RETAIL").put("UserTokens", JSONArray().put(xstsUserToken())))
			.put("RelyingParty", "http://gssv.xboxlive.com/")
			.put("TokenType", "JWT")
		val xr = XboxHttp.xblPost("https://xsts.auth.xboxlive.com/xsts/authorize", auth.toString())
		if (xr.status == 401) throw ServiceError(401, xr.body, describeXboxError(xr.body) ?: "Xbox Live rechazó la autorización")
		val gssv = JSONObject(XboxHttp.ok(xr, "Autorización de Xbox Live").body).getString("Token")

		val r = XboxHttp.request(
			"POST", "https://xhome.gssv-play-prod.xboxlive.com/v2/login/user",
			JSONObject().put("token", gssv).put("offeringId", "xhome").toString(),
			mapOf(
				"Content-Type" to "application/json",
				"Cache-Control" to "no-store, must-revalidate, no-cache",
				"x-gssv-client" to "XboxComBrowser",
			)
		)
		val j = JSONObject(XboxHttp.ok(r, "Inicio de streaming").body)
		var host = ""
		var region = ""
		val regions = j.optJSONObject("offeringSettings")?.optJSONArray("regions") ?: JSONArray()
		for (i in 0 until regions.length()) {
			val reg = regions.getJSONObject(i)
			val isDefault = reg.optBoolean("isDefault")
			if (!isDefault && host.isNotEmpty()) continue
			host = reg.optString("baseUri").removePrefix("https://").trimEnd('/')
			region = reg.optString("name")
			if (isDefault) break
		}
		val token = j.optString("gsToken")
		if (host.isEmpty() || token.isEmpty()) throw IllegalStateException("El servicio no devolvió región ni token")
		return StreamingAccess(host, token, region, now() + j.optLong("durationInSeconds", 3600)).also { streaming = it }
	}

	/** Token que pide el paso /connect de la sesión ("console transfer token"). */
	@Synchronized
	fun transferToken(): String {
		userAccessToken()
		val r = XboxHttp.formPost(
			"https://login.live.com/oauth20_token.srf", XboxHttp.form(
				"client_id" to CLIENT_ID,
				"scope" to "service::http://Passport.NET/purpose::PURPOSE_XBOX_CLOUD_CONSOLE_TRANSFER_TOKEN",
				"grant_type" to "refresh_token",
				"refresh_token" to refreshToken!!,
			)
		)
		return JSONObject(XboxHttp.ok(r, "Token de consola").body).getString("access_token")
	}
}
