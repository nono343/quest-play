// Quest Play – xHome session API (Greenlight xcloudapi.ts / streammanager.ts, MIT; as in Veyra's StreamApi).
// Signalling goes through Microsoft's servers even on the same network; media then flows over WebRTC.
package com.metallic.chiaki.xbox

import org.json.JSONArray
import org.json.JSONObject
import java.net.InetAddress

data class XboxConsole(
	val serverId: String,
	val name: String,
	val powerState: String,
	val consoleType: String,
)

data class IceCandidate(val candidate: String, val sdpMid: String, val sdpMLineIndex: Int)

class XboxApi(private val host: String, @Volatile var token: String) {
	companion object {
		private const val DEVICE_INFO = """{"appInfo":{"env":{"clientAppId":"Microsoft.GamingApp","clientAppType":"native","clientAppVersion":"2203.1001.4.0","clientSdkVersion":"8.5.2","httpEnvironment":"prod","sdkInstallId":""}},"dev":{"hw":{"make":"Microsoft","model":"Surface Pro","sdktype":"native"},"os":{"name":"Windows 11","ver":"22631.2715","platform":"desktop"},"displayInfo":{"dimensions":{"widthInPixels":1920,"heightInPixels":1080},"pixelDensity":{"dpiX":1,"dpiY":1}}}}"""

		/** Una dirección Teredo (2001:0:...) esconde la IPv4 y el puerto públicos del cliente. */
		fun teredoIpv4(ipv6: String): Pair<String, Int>? {
			if (!ipv6.startsWith("2001")) return null
			val b = try { InetAddress.getByName(ipv6).address } catch (e: Exception) { return null }
			if (b.size != 16 || b[0] != 0x20.toByte() || b[1] != 0x01.toByte() || b[2] != 0.toByte() || b[3] != 0.toByte()) return null
			val u = { i: Int -> b[i].toInt() and 0xFF }
			val port = ((u(10) shl 8) or u(11)) xor 0xFFFF
			val ip = "${u(12) xor 0xFF}.${u(13) xor 0xFF}.${u(14) xor 0xFF}.${u(15) xor 0xFF}"
			return ip to port
		}

		fun parseIce(exchange: String): List<IceCandidate> {
			val out = mutableListOf<IceCandidate>()
			val list = JSONArray(exchange)
			for (i in 0 until list.length()) {
				val c = list.getJSONObject(i)
				val cand = c.optString("candidate")
				if (cand.isEmpty() || cand == "a=end-of-candidates") continue
				val mid = c.opt("sdpMid")?.toString()?.takeIf { it.isNotEmpty() && it != "null" } ?: "0"
				val idx = c.opt("sdpMLineIndex")?.toString()?.toIntOrNull() ?: 0
				// Greenlight: un candidato Teredo también llega a la consola por la IPv4 que esconde y por su puerto 9002.
				val parts = cand.split(" ").filter { it.isNotEmpty() }
				if (parts.size > 4) teredoIpv4(parts[4])?.let { (ip, port) ->
					out += IceCandidate("a=candidate:10 1 UDP 1 $ip 9002 typ host ", mid, idx)
					out += IceCandidate("a=candidate:11 1 UDP 1 $ip $port typ host ", mid, idx)
				}
				out += IceCandidate(cand, mid, idx)
			}
			return out
		}

		private fun serviceError(j: JSONObject): String? {
			val e = j.optJSONObject("errorDetails") ?: return null
			val code = e.opt("code")?.takeIf { it != JSONObject.NULL && it.toString() != "0" }?.toString().orEmpty()
			val msg = e.optString("message").takeIf { it != "null" }.orEmpty()
			return listOf(code, msg).filter { it.isNotEmpty() }.joinToString(" / ").ifEmpty { null }
		}
	}

	private fun call(method: String, path: String, body: String? = null, extra: Map<String, String> = emptyMap()): HttpResult {
		val headers = mutableMapOf("Content-Type" to "application/json", "Authorization" to "Bearer $token")
		headers.putAll(extra)
		val r = XboxHttp.request(
			method, "https://$host$path",
			if (method == "POST") (body ?: "{}") else null,
			headers, if (method == "DELETE") 3500 else 15000,
		)
		return XboxHttp.ok(r, "$method $path")
	}

	fun consoles(): List<XboxConsole> {
		val j = JSONObject(call("GET", "/v6/servers/home").body)
		val res = j.optJSONArray("results") ?: JSONArray()
		return (0 until res.length()).map { res.getJSONObject(it) }.mapNotNull {
			val id = it.optString("serverId")
			if (id.isEmpty()) null else XboxConsole(id, it.optString("deviceName"), it.optString("powerState"), it.optString("consoleType"))
		}
	}

	fun play(serverId: String, locale: String): String {
		val body = JSONObject()
			.put("titleId", "").put("systemUpdateGroup", "").put("clientSessionId", "")
			.put("settings", JSONObject()
				.put("nanoVersion", "V3;WebrtcTransport.dll")
				.put("enableTextToSpeech", false)
				.put("highContrast", 0)
				.put("locale", locale)
				.put("useIceConnection", false)
				.put("timezoneOffsetMinutes", java.util.TimeZone.getDefault().rawOffset / 60000)
				.put("sdkType", "web")
				.put("osName", "windows"))
			.put("serverId", serverId)
			.put("fallbackRegionNames", JSONArray())
		val j = JSONObject(call("POST", "/v5/sessions/home/play", body.toString(), mapOf("X-MS-Device-Info" to DEVICE_INFO)).body)
		val id = j.optString("sessionPath").substringAfterLast('/')
		if (id.isEmpty()) throw IllegalStateException("La consola no abrió sesión")
		return id
	}

	data class State(val state: String, val error: String?)

	fun state(sessionId: String): State {
		val j = JSONObject(call("GET", "/v5/sessions/home/$sessionId/state").body)
		return State(j.optString("state"), serviceError(j))
	}

	fun connect(sessionId: String, transferToken: String) {
		call("POST", "/v5/sessions/home/$sessionId/connect", JSONObject().put("userToken", transferToken).toString())
	}

	private fun getExchange(path: String): String {
		repeat(40) {
			val r = call("GET", path)
			if (r.status != 204 && r.body.isNotBlank()) {
				val j = JSONObject(r.body)
				serviceError(j)?.let { throw IllegalStateException("El servicio informó: $it") }
				val ex = j.opt("exchangeResponse")
				if (ex is String && ex.isNotEmpty()) return ex
			}
			Thread.sleep(750)
		}
		throw IllegalStateException("La consola no respondió")
	}

	fun exchangeSdp(sessionId: String, offerSdp: String): String {
		val ver = { min: Int, max: Int -> JSONObject().put("minVersion", min).put("maxVersion", max) }
		val body = JSONObject()
			.put("messageType", "offer")
			.put("sdp", offerSdp)
			.put("configuration", JSONObject()
				.put("chatConfiguration", JSONObject()
					.put("bytesPerSample", 2).put("expectedClipDurationMs", 20)
					.put("format", JSONObject().put("codec", "opus").put("container", "webm"))
					.put("numChannels", 1).put("sampleFrequencyHz", 24000))
				.put("chat", ver(1, 1))
				.put("control", ver(1, 3))
				.put("input", ver(1, 8))
				.put("message", ver(1, 1)))
		val path = "/v5/sessions/home/$sessionId/sdp"
		call("POST", path, body.toString())
		val answer = JSONObject(getExchange(path))
		val sdp = answer.optString("sdp")
		val err = serviceError(answer)
		if (sdp.isEmpty() || err != null) throw IllegalStateException("La consola no devolvió un SDP válido (${err ?: answer.optString("status")})")
		return sdp
	}

	fun exchangeIce(sessionId: String, local: List<IceCandidate>): List<IceCandidate> {
		val arr = JSONArray()
		for (c in local) arr.put(JSONObject().put("candidate", c.candidate).put("sdpMid", c.sdpMid).put("sdpMLineIndex", c.sdpMLineIndex))
		val path = "/v5/sessions/home/$sessionId/ice"
		call("POST", path, JSONObject().put("messageType", "iceCandidate").put("candidate", arr).toString())
		return parseIce(getExchange(path))
	}

	fun keepalive(sessionId: String) { call("POST", "/v5/sessions/home/$sessionId/keepalive", "{}") }

	fun stop(sessionId: String) { try { call("DELETE", "/v5/sessions/home/$sessionId") } catch (e: Exception) { } }
}
