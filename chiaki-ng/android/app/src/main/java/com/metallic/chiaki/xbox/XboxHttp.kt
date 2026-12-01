// Quest Play – Xbox home streaming (unofficial). Sign-in and session API ported from
// Greenlight / xal-node (MIT) as used by Veyra. Part of an AGPL-3.0 app (fork of chiaki-ng).
package com.metallic.chiaki.xbox

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

class HttpResult(val status: Int, val body: String)

class ServiceError(val status: Int, val body: String, message: String) : IOException(message)

object XboxHttp {
	fun request(
		method: String,
		url: String,
		body: String? = null,
		headers: Map<String, String> = emptyMap(),
		timeoutMs: Int = 15000,
	): HttpResult {
		val conn = URL(url).openConnection() as HttpURLConnection
		try {
			conn.requestMethod = method
			conn.connectTimeout = timeoutMs
			conn.readTimeout = timeoutMs
			conn.useCaches = false
			for ((k, v) in headers) conn.setRequestProperty(k, v)
			if (body != null) {
				conn.doOutput = true
				conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
			}
			val status = conn.responseCode
			val stream = if (status in 200..399) conn.inputStream else conn.errorStream
			val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
			return HttpResult(status, text)
		} finally {
			conn.disconnect()
		}
	}

	fun form(vararg fields: Pair<String, String>): String =
		fields.joinToString("&") { (k, v) -> "$k=" + URLEncoder.encode(v, "UTF-8") }

	fun formPost(url: String, body: String): HttpResult = request(
		"POST", url, body, mapOf(
			"Content-Type" to "application/x-www-form-urlencoded",
			"Cache-Control" to "no-store, must-revalidate, no-cache",
		)
	)

	fun xblPost(url: String, json: String): HttpResult = request(
		"POST", url, json, mapOf(
			"x-xbl-contract-version" to "1",
			"Cache-Control" to "no-cache",
			"Content-Type" to "application/json",
			"Accept" to "*/*",
			"Origin" to "https://www.xbox.com",
			"Referer" to "https://www.xbox.com/",
			"ms-cv" to "0",
		)
	)

	fun ok(r: HttpResult, what: String): HttpResult {
		if (r.status !in 200..299) throw ServiceError(r.status, r.body, "$what: HTTP ${r.status}")
		return r
	}
}
