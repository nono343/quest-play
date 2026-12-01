// Quest Play – Xbox: inicio de sesión con código y lista de consolas (rediseño «B+», estilo Xbox).
package com.metallic.chiaki.xbox

import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.metallic.chiaki.R
import com.metallic.chiaki.common.Preferences
import com.metallic.chiaki.common.QpStyle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class XboxActivity : AppCompatActivity() {
	private lateinit var account: XboxAccount
	private lateinit var fonts: QpStyle.Fonts
	private lateinit var subtitle: TextView
	private lateinit var headerActions: LinearLayout
	private lateinit var content: LinearLayout
	private var job: Job? = null

	private val muted = Color.argb(170, 255, 255, 255)
	private val green = QpStyle.XB_GREEN

	override fun onCreate(savedInstanceState: Bundle?) {
		super.onCreate(savedInstanceState)
		account = XboxAccount(applicationContext)
		fonts = QpStyle.xb(this)
		title = "Xbox"
		setContentView(buildFrame())
	}

	override fun onResume() {
		super.onResume()
		if (account.signedIn) showConsoles() else showSignIn()
	}

	override fun onPause() {
		super.onPause()
		job?.cancel()
	}

	private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

	// ---------- Marco común ----------

	private fun buildFrame(): View {
		val root = FrameLayout(this).apply {
			background = QpStyle.screenBackground(this@XboxActivity, QpStyle.XB_TOP, QpStyle.XB_BOTTOM, QpStyle.XB_GLOW, 0.78f, 0.45f)
		}
		val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
		root.addView(column, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

		val header = LinearLayout(this).apply {
			orientation = LinearLayout.HORIZONTAL
			gravity = Gravity.CENTER_VERTICAL
			setPadding(dp(48), dp(32), dp(48), dp(8))
		}
		val titles = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
		titles.addView(label("XBOX", 46f, Color.WHITE, fonts.strong).apply { letterSpacing = -0.02f; includeFontPadding = false })
		subtitle = label("", 15f, muted, fonts.regular).apply { letterSpacing = 0.08f; isAllCaps = true; setPadding(0, dp(6), 0, 0) }
		titles.addView(subtitle)
		header.addView(titles, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
		headerActions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
		header.addView(headerActions)
		column.addView(header)

		content = LinearLayout(this).apply {
			orientation = LinearLayout.VERTICAL
			setPadding(dp(48), dp(20), dp(48), dp(40))
		}
		column.addView(ScrollView(this).apply { isFillViewport = true; addView(content) }, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
		return root
	}

	private fun label(s: String, size: Float, color: Int, face: android.graphics.Typeface) = TextView(this).apply {
		text = s
		textSize = size
		setTextColor(color)
		typeface = face
	}

	/** Botón Xbox: recto, verde (principal) o translúcido; borde blanco al apuntarlo o enfocarlo. */
	private fun button(text: String, primary: Boolean = true, onClick: () -> Unit) = TextView(this).apply {
		this.text = text
		isAllCaps = true
		letterSpacing = 0.05f
		textSize = 18f
		typeface = fonts.regular
		gravity = Gravity.CENTER
		setTextColor(if (primary) Color.rgb(3, 16, 3) else Color.WHITE)
		setPadding(dp(30), dp(14), dp(30), dp(14))
		background = if (primary) QpStyle.button(this@XboxActivity, 4, green, Color.rgb(120, 235, 122))
			else QpStyle.button(this@XboxActivity, 4, Color.argb(36, 255, 255, 255), Color.argb(90, 255, 255, 255))
		QpStyle.pointable(this)
		setOnClickListener { onClick() }
	}

	private fun headerButtons(vararg buttons: Pair<String, () -> Unit>) {
		headerActions.removeAllViews()
		buttons.forEach { (t, a) ->
			headerActions.addView(button(t, primary = false, onClick = a),
				LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { leftMargin = dp(12) })
		}
	}

	private fun reset(sub: String) {
		content.removeAllViews()
		subtitle.text = sub
	}

	/** Disposición de dos columnas: texto a la izquierda y la foto de la Xbox a la derecha. */
	private fun heroLayout(build: LinearLayout.() -> Unit) {
		val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
		val left = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; build() }
		row.addView(left, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1.15f))
		row.addView(ImageView(this).apply {
			setImageResource(R.drawable.home_xbox)
			adjustViewBounds = true
			scaleType = ImageView.ScaleType.FIT_CENTER
			importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
		}, LinearLayout.LayoutParams(0, dp(470), 1f).apply { leftMargin = dp(24) })
		content.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
	}

	private fun LinearLayout.gap(h: Int) = addView(View(context), LinearLayout.LayoutParams(1, dp(h)))

	private fun note(s: String) = label(s, 15f, Color.argb(140, 255, 255, 255), fonts.light).apply { setLineSpacing(0f, 1.15f) }

	private fun showError(e: Throwable) {
		reset("Algo ha fallado")
		headerButtons()
		heroLayout {
			addView(label("No se pudo conectar con Xbox", 34f, Color.WHITE, fonts.strong))
			gap(12)
			addView(label(e.message ?: "Error desconocido", 18f, Color.rgb(255, 150, 140), fonts.regular))
			gap(28)
			addView(LinearLayout(context).apply {
				orientation = LinearLayout.HORIZONTAL
				addView(button("Reintentar") { onResume() })
				addView(button("Cerrar sesión", primary = false) { account.signOut(); showSignIn() },
					LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { leftMargin = dp(14) })
			})
		}
	}

	// ---------- Inicio de sesión ----------

	private fun showSignIn() {
		reset("Series X|S / One · juego remoto")
		headerButtons()
		heroLayout {
			addView(label("Inicia sesión con tu cuenta de Microsoft", 38f, Color.WHITE, fonts.strong).apply { setLineSpacing(0f, 0.95f) })
			gap(14)
			addView(label("Te daremos un código para escribirlo en el móvil o el PC. Esta app nunca ve tu contraseña.", 19f, muted, fonts.regular))
			gap(30)
			addView(button("Obtener código") { startSignIn() }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
			gap(36)
			addView(note("Conexión no oficial: usa el mismo método que Greenlight y Veyra. Microsoft podría cambiarlo o bloquearlo."))
		}
	}

	private fun codeBoxes(code: String) = LinearLayout(this).apply {
		orientation = LinearLayout.HORIZONTAL
		code.forEach { ch ->
			addView(label(ch.toString(), 44f, Color.WHITE, fonts.strong).apply {
				gravity = Gravity.CENTER
				background = GradientDrawable().apply {
					cornerRadius = dp(4).toFloat()
					setColor(Color.argb(40, 59, 210, 61))
					setStroke(dp(2), green)
				}
			}, LinearLayout.LayoutParams(dp(58), dp(76)).apply { rightMargin = dp(8) })
		}
	}

	private fun startSignIn() {
		job?.cancel()
		job = lifecycleScope.launch {
			try {
				val code = withContext(Dispatchers.IO) { account.beginSignIn() }
				reset("Iniciar sesión")
				headerButtons("Cancelar" to { job?.cancel(); showSignIn() })
				heroLayout {
					addView(label("1 · EN EL MÓVIL O EL PC, ABRE", 15f, muted, fonts.regular).apply { letterSpacing = 0.08f })
					gap(6)
					addView(label(code.verificationUri.removePrefix("https://"), 36f, Color.WHITE, fonts.strong))
					gap(28)
					addView(label("2 · ESCRIBE ESTE CÓDIGO", 15f, muted, fonts.regular).apply { letterSpacing = 0.08f })
					gap(10)
					addView(codeBoxes(code.userCode))
					gap(28)
					addView(LinearLayout(context).apply {
						orientation = LinearLayout.HORIZONTAL
						gravity = Gravity.CENTER_VERTICAL
						addView(android.widget.ProgressBar(context).apply {
							isIndeterminate = true
							indeterminateTintList = android.content.res.ColorStateList.valueOf(green)
						}, LinearLayout.LayoutParams(dp(26), dp(26)))
						addView(label("Esperando a que inicies sesión…", 17f, muted, fonts.regular),
							LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { leftMargin = dp(12) })
					})
				}
				var interval = code.interval
				val deadline = System.currentTimeMillis() + code.expiresIn * 1000L
				while (System.currentTimeMillis() < deadline) {
					delay(interval * 1000L)
					when (withContext(Dispatchers.IO) { account.pollSignIn(code) }) {
						SignInPoll.DONE -> { showConsoles(); return@launch }
						SignInPoll.SLOW_DOWN -> interval += 5
						SignInPoll.PENDING -> {}
						SignInPoll.DECLINED -> { codeProblem("Has rechazado el inicio de sesión", "Volver a intentar"); return@launch }
						else -> { codeProblem("El código ha caducado", "Pedir otro código"); return@launch }
					}
				}
				codeProblem("El código ha caducado", "Pedir otro código")
			} catch (e: Exception) {
				showError(e)
			}
		}
	}

	private fun codeProblem(msg: String, action: String) {
		reset("Iniciar sesión")
		headerButtons()
		heroLayout {
			addView(label(msg, 36f, Color.WHITE, fonts.strong))
			gap(26)
			addView(button(action) { startSignIn() }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
		}
	}

	// ---------- Consolas ----------

	private fun prettyType(t: String) = when {
		t.contains("SeriesX", true) || t.contains("Anaconda", true) -> "Xbox Series X"
		t.contains("SeriesS", true) || t.contains("Lockhart", true) -> "Xbox Series S"
		t.contains("OneX", true) || t.contains("Scorpio", true) -> "Xbox One X"
		t.contains("OneS", true) || t.contains("Edmonton", true) -> "Xbox One S"
		t.contains("One", true) || t.contains("Durango", true) -> "Xbox One"
		else -> t
	}

	private fun statusPill(text: String, color: Int) = label(text, 14f, color, fonts.regular).apply {
		isAllCaps = true
		letterSpacing = 0.06f
		setPadding(dp(12), dp(4), dp(12), dp(4))
		background = GradientDrawable().apply {
			cornerRadius = dp(3).toFloat()
			setColor(Color.argb(40, Color.red(color), Color.green(color), Color.blue(color)))
			setStroke(dp(1), color)
		}
	}

	private fun consoleCard(c: XboxConsole): View {
		val (state, color) = when (c.powerState) {
			"On" -> "Encendida" to green
			"ConnectedStandby" -> "En suspensión" to Color.rgb(255, 196, 92)
			"Off" -> "Apagada" to Color.rgb(170, 176, 170)
			else -> c.powerState to Color.rgb(170, 176, 170)
		}
		val card = LinearLayout(this).apply {
			orientation = LinearLayout.HORIZONTAL
			gravity = Gravity.CENTER_VERTICAL
			setPadding(dp(24), dp(22), dp(28), dp(22))
			background = QpStyle.selectable(this@XboxActivity, 6, Color.argb(26, 255, 255, 255), Color.argb(64, 255, 255, 255))
			setOnClickListener { play(c) }
		}
		QpStyle.pointable(card)
		card.addView(ImageView(this).apply {
			setImageResource(R.drawable.home_xbox)
			adjustViewBounds = true
			scaleType = ImageView.ScaleType.FIT_CENTER
			importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
		}, LinearLayout.LayoutParams(dp(190), dp(170)))
		val info = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
		info.addView(statusPill(state, color), LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
		info.addView(label(c.name, 34f, Color.WHITE, fonts.strong).apply { maxLines = 2; setPadding(0, dp(10), 0, 0) })
		info.addView(label(prettyType(c.consoleType), 17f, muted, fonts.regular))
		info.addView(label("Pulsa para jugar", 15f, green, fonts.regular).apply { isAllCaps = true; letterSpacing = 0.06f; setPadding(0, dp(14), 0, 0) })
		card.addView(info, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { leftMargin = dp(20) })
		return card
	}

	private fun play(c: XboxConsole) {
		// Modo cine inmersivo (VR, 120 Hz) o ventana normal, igual que con la PS5
		val cinema = Preferences(this).cinemaMode
		startActivity(Intent(this, if (cinema) XboxCinemaActivity::class.java else XboxStreamActivity::class.java)
			.putExtra(XboxStreamActivity.EXTRA_SERVER_ID, c.serverId)
			.putExtra(XboxStreamActivity.EXTRA_NAME, c.name))
	}

	private fun showConsoles() {
		reset("Tus consolas")
		headerButtons("Actualizar" to { showConsoles() }, "Cerrar sesión" to { account.signOut(); showSignIn() })
		content.addView(LinearLayout(this).apply {
			orientation = LinearLayout.HORIZONTAL
			gravity = Gravity.CENTER_VERTICAL
			addView(android.widget.ProgressBar(context).apply {
				isIndeterminate = true
				indeterminateTintList = android.content.res.ColorStateList.valueOf(green)
			}, LinearLayout.LayoutParams(dp(26), dp(26)))
			addView(label("Buscando consolas…", 18f, muted, fonts.regular),
				LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { leftMargin = dp(12) })
		})
		job?.cancel()
		job = lifecycleScope.launch {
			try {
				val consoles = withContext(Dispatchers.IO) {
					val access = account.streamingAccess()
					XboxApi(access.host, access.gsToken).consoles()
				}
				content.removeAllViews()
				if (consoles.isEmpty()) {
					heroLayout {
						addView(label("No hay consolas con juego remoto", 34f, Color.WHITE, fonts.strong))
						gap(14)
						addView(label("En la Xbox: Configuración → Dispositivos y conexiones → Funciones remotas → " +
							"«Habilitar funciones remotas», con el modo de energía en «Inicio instantáneo / En suspensión».", 18f, muted, fonts.regular))
						gap(26)
						addView(button("Buscar otra vez") { showConsoles() }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
					}
				} else {
					// Dos tarjetas por fila
					consoles.chunked(2).forEach { pair ->
						val row = LinearLayout(this@XboxActivity).apply { orientation = LinearLayout.HORIZONTAL }
						pair.forEachIndexed { i, c ->
							row.addView(consoleCard(c), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { if (i > 0) leftMargin = dp(20) })
						}
						if (pair.size == 1) row.addView(View(this@XboxActivity), LinearLayout.LayoutParams(0, 1, 1f).apply { leftMargin = dp(20) })
						content.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(20) })
					}
					content.getChildAt(0)?.let { (it as? LinearLayout)?.getChildAt(0)?.requestFocus() }
				}
				content.addView(note("Empareja un mando Xbox o DualSense por Bluetooth en los ajustes de las Quest. " +
					"Para salir del juego: Vista + Menú a la vez, o el botón de volver del mando de las Quest.").apply { setPadding(0, dp(16), 0, 0) })
			} catch (e: Exception) {
				showError(e)
			}
		}
	}
}
