// Quest Play – emparejar la PS5/PS4 con la cuenta PSN, sin Account ID ni PIN.
//
// 1. Inicio de sesión en la web de Sony (WebView). Los datos los escribe el usuario; la app solo recoge
//    el «code» de la redirección final.
// 2. Lista las consolas de la cuenta y, si hay varias, deja elegir.
// 3. Registro por PSN (psn-remote.c) y se guarda como cualquier consola registrada con PIN.
package com.metallic.chiaki.psn

import android.annotation.SuppressLint
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.metallic.chiaki.common.QpStyle
import com.metallic.chiaki.common.RegisteredHost
import com.metallic.chiaki.common.getDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class PsnPairActivity : AppCompatActivity()
{
	companion object
	{
		/** Solo iniciar sesión y devolver el Account ID (registro clásico con PIN), sin emparejar. */
		const val EXTRA_ACCOUNT_ID_ONLY = "account_id_only"
		const val RESULT_ACCOUNT_ID = "account_id"
	}

	private val accountIdOnly get() = intent.getBooleanExtra(EXTRA_ACCOUNT_ID_ONLY, false)
	private lateinit var auth: PsnAuth
	private lateinit var root: FrameLayout
	private lateinit var panel: LinearLayout
	private lateinit var status: TextView
	private lateinit var buttons: LinearLayout
	private var web: WebView? = null
	private var busy = false

	override fun onCreate(savedInstanceState: Bundle?)
	{
		super.onCreate(savedInstanceState)
		auth = PsnAuth(this)
		root = FrameLayout(this).apply { background = QpStyle.ps5Background(this@PsnPairActivity) }
		panel = LinearLayout(this).apply {
			orientation = LinearLayout.VERTICAL
			gravity = Gravity.CENTER_HORIZONTAL
			setPadding(dp(48), dp(40), dp(48), dp(40))
		}
		panel.addView(TextView(this).apply {
			text = if(accountIdOnly) "Obtener tu Account ID" else "Emparejar con tu cuenta PSN"
			textSize = 30f; setTextColor(Color.WHITE)
		})
		status = TextView(this).apply {
			textSize = 19f; setTextColor(Color.argb(220, 255, 255, 255)); gravity = Gravity.CENTER
			setPadding(0, dp(20), 0, dp(24))
		}
		panel.addView(status, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
		buttons = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
		panel.addView(buttons)
		root.addView(panel, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.CENTER))
		setContentView(root)

		if(auth.signedIn) afterSignIn() else showIntro()
	}

	override fun onDestroy()
	{
		if(busy) PsnNative.cancel()
		web?.destroy()
		super.onDestroy()
	}

	@Deprecated("Deprecated in Java")
	override fun onBackPressed()
	{
		if(web != null) { closeWeb(); showIntro() } else @Suppress("DEPRECATION") super.onBackPressed()
	}

	private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

	private fun setButtons(vararg items: Pair<String, () -> Unit>)
	{
		buttons.removeAllViews()
		items.forEachIndexed { i, (label, action) ->
			val b = TextView(this).apply {
				text = label; textSize = 20f; gravity = Gravity.CENTER
				setTextColor(if(i == 0) Color.BLACK else Color.WHITE)
				setPadding(dp(32), dp(14), dp(32), dp(14))
				background = if(i == 0) QpStyle.button(this@PsnPairActivity, 28, Color.WHITE, Color.argb(230, 255, 255, 255))
					else QpStyle.button(this@PsnPairActivity, 28, Color.argb(40, 255, 255, 255), Color.argb(90, 255, 255, 255))
				isFocusable = true; isClickable = true
				setOnClickListener { action() }
			}
			QpStyle.pointable(b)
			buttons.addView(b, LinearLayout.LayoutParams(dp(460), WRAP_CONTENT).apply { topMargin = dp(12) })
		}
	}

	private fun afterSignIn()
	{
		if(!accountIdOnly) { listConsoles(); return }
		val id = auth.accountIdBase64
		if(id == null) { showIntro(); return }
		getSharedPreferences("veyra_import", MODE_PRIVATE).edit().putString("psn_account_id", id).apply()
		setResult(RESULT_OK, android.content.Intent().putExtra(RESULT_ACCOUNT_ID, id))
		finish()
	}

	private fun showIntro()
	{
		if(accountIdOnly)
		{
			status.text = "Inicia sesión con la cuenta PSN que usas en la consola.\n" +
					"La app sacará tu Account ID y lo escribirá en el registro."
			setButtons("Iniciar sesión en PSN" to ::openLogin, "Cancelar" to ::finish)
			return
		}
		status.text = "Inicia sesión con la misma cuenta PSN que usas en la consola.\n" +
				"La consola se empareja sola: sin Account ID y sin PIN.\n\n" +
				"Antes, en la PS5: Ajustes → Sistema → Uso a distancia → Activar."
		setButtons("Iniciar sesión en PSN" to ::openLogin, "Cancelar" to ::finish)
	}

	@SuppressLint("SetJavaScriptEnabled")
	private fun openLogin()
	{
		// Sesión limpia: que siempre pida la cuenta (prompt=always) y no reutilice otra
		CookieManager.getInstance().removeAllCookies(null)
		val w = WebView(this)
		w.settings.javaScriptEnabled = true
		w.settings.domStorageEnabled = true
		w.webViewClient = object : WebViewClient()
		{
			override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
				handleRedirect(request.url)

			@Deprecated("Deprecated in Java")
			override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean = handleRedirect(Uri.parse(url))
		}
		web = w
		panel.visibility = View.GONE
		root.addView(w, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
		w.loadUrl(auth.loginUrl)
	}

	private fun closeWeb()
	{
		web?.let { root.removeView(it); it.destroy() }
		web = null
		panel.visibility = View.VISIBLE
	}

	private fun handleRedirect(uri: Uri): Boolean
	{
		if(!uri.toString().startsWith(PsnAuth.REDIRECT)) return false
		val code = uri.getQueryParameter("code")
		closeWeb()
		if(code.isNullOrEmpty())
		{
			status.text = "PSN no devolvió el código de acceso (${uri.getQueryParameter("error") ?: "sin detalle"})."
			setButtons("Reintentar" to ::openLogin, "Cancelar" to ::finish)
			return true
		}
		status.text = "Iniciando sesión…"
		setButtons()
		lifecycleScope.launch {
			val error = withContext(Dispatchers.IO) { runCatching { auth.signIn(code) }.exceptionOrNull() }
			if(error != null)
			{
				status.text = "No se pudo iniciar sesión: ${error.message}"
				setButtons("Reintentar" to ::openLogin, "Cancelar" to ::finish)
			}
			else afterSignIn()
		}
		return true
	}

	private fun listConsoles()
	{
		status.text = "Buscando tus consolas en PSN…"
		setButtons()
		lifecycleScope.launch {
			val result = withContext(Dispatchers.IO) {
				runCatching {
					val token = auth.validToken()
					val ps5 = PsnNative.listDevices(token, true)?.mapNotNull(PsnDevice::parse)
						?: throw java.io.IOException("PSN no devolvió la lista de consolas")
					val ps4 = PsnNative.listDevices(token, false)?.mapNotNull(PsnDevice::parse) ?: emptyList()
					ps5.map { it to true } + ps4.map { it to false }
				}
			}
			result.onFailure {
				status.text = "No se pudo consultar PSN: ${it.message}"
				setButtons("Reintentar" to ::listConsoles, "Cambiar de cuenta" to { auth.signOut(); openLogin() }, "Cancelar" to ::finish)
			}
			result.onSuccess { list ->
				when
				{
					list.isEmpty() -> {
						status.text = "Esta cuenta no tiene ninguna PS5 ni PS4 con uso a distancia.\n" +
								"Comprueba que la consola usa esta misma cuenta y tiene activado el uso a distancia."
						setButtons("Reintentar" to ::listConsoles, "Cambiar de cuenta" to { auth.signOut(); openLogin() }, "Cancelar" to ::finish)
					}
					list.size == 1 -> pair(list[0].first, list[0].second)
					else -> {
						status.text = "¿Qué consola quieres emparejar?"
						setButtons(*list.map { (d, ps5) -> "${d.name} (${if(ps5) "PS5" else "PS4"})" to { pair(d, ps5) } }.toTypedArray(),
							"Cancelar" to ::finish)
					}
				}
			}
		}
	}

	private fun pair(device: PsnDevice, ps5: Boolean)
	{
		status.text = "Emparejando «${device.name}»…\nLa consola tiene que estar encendida o en reposo con conexión a internet."
		setButtons()
		busy = true
		lifecycleScope.launch {
			val host = withContext(Dispatchers.IO) {
				runCatching {
					val token = auth.validToken()
					val id = auth.accountId ?: throw java.io.IOException("sin Account ID")
					PsnNative.regist(token, device.duid, ps5, id)
				}.getOrNull()
			}
			busy = false
			if(host == null)
			{
				status.text = "No se pudo emparejar «${device.name}».\n" +
						"Comprueba que está encendida o en reposo (con «Mantener conexión a internet»), con el uso a distancia activado."
				setButtons("Reintentar" to { pair(device, ps5) }, "Cancelar" to ::finish)
				return@launch
			}
			withContext(Dispatchers.IO) {
				val dao = getDatabase(this@PsnPairActivity).registeredHostDao()
				val rh = RegisteredHost(host)
				dao.deleteByMac(rh.serverMac)
				dao.insert(rh)
			}
			// El Account ID también sirve al registro clásico con PIN
			getSharedPreferences("veyra_import", MODE_PRIVATE).edit().putString("psn_account_id", auth.accountIdBase64).apply()
			status.text = "¡Listo! «${host.serverNickname}» ya está emparejada.\nVuelve a la lista y pulsa la consola para jugar."
			setButtons("Hecho" to ::finish)
		}
	}
}
