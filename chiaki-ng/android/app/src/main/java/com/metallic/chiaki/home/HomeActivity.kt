// Quest Play – pantalla de inicio (diseño «B+ · Consola por marca»).
// Una consola destacada arriba y una fila de accesos abajo que se recorre con la cruceta.
// El fondo, la letra, los botones y la foto cambian según la consola que tenga el foco.
package com.metallic.chiaki.home

import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.InputDevice
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.metallic.chiaki.R
import com.metallic.chiaki.common.Preferences
import com.metallic.chiaki.common.QpStyle
import com.metallic.chiaki.common.VeyraImport
import com.metallic.chiaki.common.getDatabase
import com.metallic.chiaki.main.MainActivity
import com.metallic.chiaki.regist.RegistActivity
import com.metallic.chiaki.settings.SettingsActivity
import com.metallic.chiaki.xbox.XboxAccount
import com.metallic.chiaki.xbox.XboxActivity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class HomeActivity : AppCompatActivity() {

	private enum class Console { PS, XB }

	/** Identidad visual de cada consola. */
	private class Brand(
		val bgTop: Int, val bgBottom: Int, val glow: Int,
		val title: Typeface, val body: Typeface, val strong: Typeface,
		val upperTitle: Boolean, val chipBg: Int, val chipFg: Int, val chipRadiusDp: Int,
		val ctaBg: Int, val ctaFg: Int, val ctaRadiusDp: Int)

	private lateinit var prefs: Preferences
	private lateinit var xbox: XboxAccount
	private lateinit var ps: Brand
	private lateinit var xb: Brand

	private lateinit var bgPs: View
	private lateinit var bgXb: View
	private lateinit var imgPs: ImageView
	private lateinit var imgXb: ImageView
	private lateinit var eyebrow: TextView
	private lateinit var title: TextView
	private lateinit var chips: LinearLayout
	private lateinit var playButton: TextView
	private lateinit var optionsButton: TextView
	private lateinit var logo: TextView
	private lateinit var barInfo: TextView
	private val tiles = mutableListOf<Pair<LinearLayout, Console?>>()

	private var current = Console.PS
	private var psHostName: String? = null

	private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()
	private fun dpf(v: Int) = dp(v).toFloat()

	override fun onCreate(savedInstanceState: Bundle?) {
		super.onCreate(savedInstanceState)
		prefs = Preferences(this)
		com.metallic.chiaki.cinema.CinemaBackground.sceneDir(this)   // crea la carpeta de los entornos 3D (debe ser de la app)
		xbox = XboxAccount(applicationContext)
		loadBrands()
		setContentView(buildUi())

		current = if (getPreferences(MODE_PRIVATE).getString(LAST_CONSOLE, "ps") == "xb") Console.XB else Console.PS
		showConsole(current, animate = false)
		tiles.firstOrNull { it.second == current }?.first?.requestFocus()

		if(intent.getBooleanExtra("fsr_test", false))
			com.metallic.chiaki.cinema.FsrSelfTest.run(intent.getBooleanExtra("interpolate", false))
		com.metallic.chiaki.cinema.FsrSelfTest.testOutW = intent.getIntExtra("outw", 1920)
		if(intent.getBooleanExtra("rumble_test", false))
		{
			com.metallic.chiaki.session.GamepadRumble.set(220, 120)
			window.decorView.postDelayed({ com.metallic.chiaki.session.GamepadRumble.set(0, 0) }, 1000)
		}
		if(intent.getBooleanExtra("hdr_test", false))
			com.metallic.chiaki.cinema.FsrSelfTest.dumpHdr(applicationContext)
		if(intent.hasExtra("stereo_test"))
			com.metallic.chiaki.cinema.FsrSelfTest.dumpStereo(applicationContext, intent.getIntExtra("stereo_test", 2),
				intent.getIntExtra("eye_w", 1920), intent.getIntExtra("eye_h", 1080), intent.getBooleanExtra("retarget", false))
		// Prueba desde el PC (adb): conectar sin tocar nada a la PS5 registrada.
		//   --es auto_play cinema|window --es host <IP> [--es codec h264|h265|h265_hdr] [--ei stereo 0..2]
		intent.getStringExtra("auto_play")?.let { mode ->
			val ip = intent.getStringExtra("host") ?: return@let
			lifecycleScope.launch {
				val all = com.metallic.chiaki.common.getDatabase(applicationContext).registeredHostDao().getAll()
				val rh = all.first().firstOrNull { it.target.isPS5 } ?: run { android.util.Log.e("QuestPlay", "auto_play: no hay PS5 registrada"); return@launch }
				val prefs = com.metallic.chiaki.common.Preferences(this@HomeActivity)
				intent.getStringExtra("codec")?.let { c -> com.metallic.chiaki.common.Preferences.Codec.values().firstOrNull { it.value == c }?.let { prefs.codec = it } }
				if(intent.hasExtra("stereo")) prefs.stereoLevel = intent.getIntExtra("stereo", 0)
				val info = com.metallic.chiaki.lib.ConnectInfo(true, ip, rh.rpRegistKey, rh.rpKey, prefs.videoProfile)
				android.util.Log.i("QuestPlay", "auto_play $mode → $ip · ${prefs.videoProfile}")
				startActivity(Intent(this@HomeActivity,
					if(mode == "cinema") com.metallic.chiaki.cinema.CinemaActivity::class.java else com.metallic.chiaki.stream.StreamActivity::class.java)
					.putExtra(com.metallic.chiaki.stream.StreamActivity.EXTRA_CONNECT_INFO, info))
			}
		}
		if(intent.getBooleanExtra("fsr_dump", false))
			com.metallic.chiaki.cinema.FsrSelfTest.dump(applicationContext, intent.getIntExtra("sharp", 1),
				intent.getIntExtra("deband", 1), intent.getIntExtra("shadow", 0), intent.getIntExtra("pan", 0),
				intent.getBooleanExtra("deblock", true))

		lifecycleScope.launch {
			VeyraImport.run(applicationContext)?.let {
				Toast.makeText(this@HomeActivity, "Importada desde Veyra: $it (lista para jugar)", Toast.LENGTH_LONG).show()
			}
			psHostName = try {
				getDatabase(applicationContext).registeredHostDao().getAll().first().firstOrNull()?.serverNickname
			} catch (e: Exception) { null }
			showConsole(current, animate = false)
		}
	}

	override fun onResume() {
		super.onResume()
		// Los ajustes o la sesión de Xbox pueden haber cambiado.
		if (::title.isInitialized) showConsole(current, animate = false)
		barInfo.text = controllerName()?.let { "Mando: $it" } ?: "Sin mando · en modo cine sirven los mandos Touch"
	}

	// ---------- Tipografías ----------

	private fun font(path: String, weight: Int? = null): Typeface = try {
		if (weight != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
			Typeface.Builder(assets, path).setFontVariationSettings("'wght' $weight").build()
		else Typeface.createFromAsset(assets, path)
	} catch (e: Exception) { Typeface.DEFAULT }

	private fun loadBrands() {
		val sans = "fonts/SourceSans3-VF.ttf"
		ps = Brand(
			bgTop = Color.rgb(10, 61, 143), bgBottom = Color.rgb(2, 20, 56), glow = Color.argb(115, 90, 160, 255),
			title = font(sans, 300), body = font(sans, 400), strong = font(sans, 600),
			upperTitle = false, chipBg = Color.argb(34, 255, 255, 255), chipFg = Color.WHITE, chipRadiusDp = 99,
			ctaBg = Color.WHITE, ctaFg = Color.rgb(2, 26, 69), ctaRadiusDp = 99)
		xb = Brand(
			bgTop = Color.rgb(15, 42, 16), bgBottom = Color.rgb(5, 6, 5), glow = Color.argb(97, 59, 210, 61),
			title = font("fonts/Selawik-Bold.ttf"), body = font("fonts/Selawik-Regular.ttf"), strong = font("fonts/Selawik-Semibold.ttf"),
			upperTitle = true, chipBg = Color.argb(46, 59, 210, 61), chipFg = Color.rgb(201, 245, 201), chipRadiusDp = 4,
			ctaBg = Color.rgb(59, 210, 61), ctaFg = Color.rgb(3, 16, 3), ctaRadiusDp = 4)
	}

	private fun brand(c: Console) = if (c == Console.PS) ps else xb

	// ---------- Construcción de la interfaz ----------

	private fun background(b: Brand) = View(this).apply {
		val base = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(b.bgTop, b.bgBottom))
		val glow = GradientDrawable().apply {
			gradientType = GradientDrawable.RADIAL_GRADIENT
			colors = intArrayOf(b.glow, Color.TRANSPARENT)
			gradientRadius = dpf(520)
			setGradientCenter(0.74f, 0.42f)
		}
		background = LayerDrawable(arrayOf(base, glow))
		layoutParams = FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)
	}

	private fun buildUi(): View {
		val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
		bgPs = background(ps).also { root.addView(it) }
		bgXb = background(xb).also { it.alpha = 0f; root.addView(it) }

		val column = LinearLayout(this).apply {
			orientation = LinearLayout.VERTICAL
			layoutParams = FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)
		}
		root.addView(column)

		// Barra superior
		val bar = LinearLayout(this).apply {
			orientation = LinearLayout.HORIZONTAL
			gravity = Gravity.CENTER_VERTICAL
			setPadding(dp(48), dp(28), dp(48), dp(8))
		}
		logo = TextView(this).apply { text = "Quest Play"; textSize = 22f; setTextColor(Color.WHITE) }
		bar.addView(logo)
		bar.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
		barInfo = TextView(this).apply { textSize = 15f; setTextColor(Color.argb(190, 255, 255, 255)) }
		bar.addView(barInfo)
		column.addView(bar)

		// Escenario: información a la izquierda, foto de la consola a la derecha
		val stage = LinearLayout(this).apply {
			orientation = LinearLayout.HORIZONTAL
			gravity = Gravity.CENTER_VERTICAL
			setPadding(dp(48), 0, dp(32), 0)
		}
		column.addView(stage, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

		val info = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
		eyebrow = TextView(this).apply { textSize = 15f; letterSpacing = 0.12f; setTextColor(Color.argb(200, 255, 255, 255)) }
		title = TextView(this).apply { textSize = 68f; setTextColor(Color.WHITE); includeFontPadding = false; setPadding(0, dp(10), 0, dp(14)) }
		chips = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
		val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(24), 0, 0) }
		playButton = actionButton().apply { setOnClickListener { play(current) } }
		// Segundo botón según la consola: añadir una PS5 o cambiar de cuenta de Microsoft.
		optionsButton = actionButton().apply { setOnClickListener { secondaryAction() } }
		actions.addView(playButton)
		actions.addView(optionsButton, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { leftMargin = dp(14) })
		info.addView(eyebrow); info.addView(title); info.addView(chips); info.addView(actions)
		stage.addView(info, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))

		val art = FrameLayout(this)
		imgPs = consoleImage(R.drawable.home_ps5).also { art.addView(it) }
		imgXb = consoleImage(R.drawable.home_xbox).also { it.alpha = 0f; art.addView(it) }
		stage.addView(art, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f).apply { topMargin = dp(8); bottomMargin = dp(8) })

		// Fila de accesos
		val shelf = LinearLayout(this).apply {
			orientation = LinearLayout.HORIZONTAL
			setPadding(dp(48), dp(12), dp(48), dp(36))
		}
		addTile(shelf, "PS4 / PS5", "PlayStation 5", Console.PS) { play(Console.PS) }
		addTile(shelf, "Series X|S / One", "XBOX", Console.XB) { play(Console.XB) }
		addTile(shelf, "PIN, modo cine, fluidez", "Ajustes", null) { openSettings() }
		column.addView(shelf, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
		return root
	}

	private fun consoleImage(res: Int) = ImageView(this).apply {
		setImageResource(res)
		scaleType = ImageView.ScaleType.FIT_CENTER
		adjustViewBounds = true
		layoutParams = FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT, Gravity.CENTER)
	}

	private fun actionButton() = TextView(this).apply {
		textSize = 19f
		gravity = Gravity.CENTER
		isFocusable = true
		isClickable = true
		setPadding(dp(30), dp(14), dp(30), dp(14))
		QpStyle.pointable(this, lift = false, scale = 1.07f)
	}

	private fun addTile(parent: LinearLayout, sub: String, name: String, console: Console?, onClick: () -> Unit) {
		val tile = LinearLayout(this).apply {
			orientation = LinearLayout.VERTICAL
			isFocusable = true
			isClickable = true
			setPadding(dp(20), dp(16), dp(20), dp(16))
			setOnClickListener { onClick() }
		}
		// Cruceta o puntero de los mandos Touch: la baldosa se marca y, si es una consola, cambia el escenario.
		QpStyle.pointable(tile, scale = 1.05f) {
			if (console != null && console != current) showConsole(console, animate = true)
		}
		tile.addView(TextView(this).apply { text = sub; textSize = 14f; setTextColor(Color.argb(185, 255, 255, 255)) })
		tile.addView(View(this), LinearLayout.LayoutParams(1, 0, 1f))
		tile.addView(TextView(this).apply { text = name; textSize = 22f; setTextColor(Color.WHITE) })
		parent.addView(tile, LinearLayout.LayoutParams(0, dp(108), 1f).apply {
			if (parent.childCount > 0) leftMargin = dp(16)
		})
		tiles += tile to console
	}

	// ---------- Estado ----------

	private fun showConsole(c: Console, animate: Boolean) {
		current = c
		getPreferences(MODE_PRIVATE).edit().putString(LAST_CONSOLE, if (c == Console.PS) "ps" else "xb").apply()
		val b = brand(c)
		val dur = if (animate) 420L else 0L
		bgXb.animate().alpha(if (c == Console.XB) 1f else 0f).setDuration(dur).start()
		val shift = dpf(40)
		imgPs.animate().alpha(if (c == Console.PS) 1f else 0f).translationX(if (c == Console.PS) 0f else -shift).setDuration(dur).start()
		imgXb.animate().alpha(if (c == Console.XB) 1f else 0f).translationX(if (c == Console.XB) 0f else shift).setDuration(dur).start()

		val cine = if (prefs.cinemaMode) "Modo cine 120 Hz" else "Ventana 2D"
		if (c == Console.PS) {
			eyebrow.text = (psHostName?.let { "$it · " } ?: "") + "PS4 / PS5 · se despierta al entrar"
			title.text = "PlayStation 5"
			playButton.text = "Jugar"
			optionsButton.text = "Añadir PS5"
			optionsButton.visibility = View.VISIBLE
			setChips(b, listOf(prefs.resolution.value, "${prefs.fps.value} fps", if (prefs.codec == Preferences.Codec.CODEC_H265) "H.265" else "H.264", cine)
				+ if (prefs.frameGeneration) listOf("Fluidez 60 fps") else emptyList())
		} else {
			eyebrow.text = if (xbox.signedIn) "Series X|S / One · sesión iniciada" else "Series X|S / One · sin iniciar sesión"
			title.text = "XBOX"
			playButton.text = if (xbox.signedIn) "Jugar" else "Iniciar sesión"
			// En Xbox las consolas salen solas de la cuenta: no hay nada que añadir a mano.
			optionsButton.text = "Cambiar de cuenta"
			optionsButton.visibility = if (xbox.signedIn) View.VISIBLE else View.GONE
			setChips(b, listOf("xHome", "1080p", cine))
		}
		eyebrow.text = eyebrow.text.toString().uppercase()

		title.typeface = b.title
		title.letterSpacing = if (b.upperTitle) -0.02f else -0.01f
		eyebrow.typeface = b.strong
		logo.typeface = b.strong
		barInfo.typeface = b.body
		styleCta(playButton, b, primary = true)
		styleCta(optionsButton, b, primary = false)
		styleTiles()
	}

	private fun setChips(b: Brand, items: List<String>) {
		chips.removeAllViews()
		items.forEach { s ->
			chips.addView(TextView(this).apply {
				text = s
				textSize = 15f
				typeface = b.body
				setTextColor(b.chipFg)
				setPadding(dp(14), dp(6), dp(14), dp(6))
				background = GradientDrawable().apply { cornerRadius = dpf(b.chipRadiusDp); setColor(b.chipBg) }
			}, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { if (chips.childCount > 0) leftMargin = dp(10) })
		}
	}

	private fun styleCta(v: TextView, b: Brand, primary: Boolean) {
		v.typeface = b.strong
		v.setAllCaps(b.upperTitle)
		v.letterSpacing = if (b.upperTitle) 0.04f else 0f
		v.setTextColor(if (primary) b.ctaFg else Color.WHITE)
		v.background = if (primary) QpStyle.button(this, b.ctaRadiusDp, b.ctaBg, Color.argb(230, 255, 255, 255))
			else QpStyle.button(this, b.ctaRadiusDp, Color.argb(40, 255, 255, 255), Color.argb(90, 255, 255, 255))
	}

	private fun styleTiles() {
		val active = current // dentro de GradientDrawable.apply, «current» sería Drawable.getCurrent()
		tiles.forEach { (tile, console) ->
			val selected = console == active
			val b = brand(console ?: active)
			tile.background = QpStyle.selectable(this, if (active == Console.XB) 6 else 16,
				if (selected) Color.argb(40, 255, 255, 255) else Color.argb(20, 255, 255, 255))
			(tile.getChildAt(0) as TextView).typeface = b.body
			(tile.getChildAt(2) as TextView).typeface = if (console == Console.PS) ps.body else b.strong
		}
	}

	// ---------- Acciones ----------

	private fun play(c: Console) {
		showConsole(c, animate = true)
		startActivity(Intent(this, if (c == Console.PS) MainActivity::class.java else XboxActivity::class.java))
	}

	private fun openSettings() = startActivity(Intent(this, SettingsActivity::class.java))

	private fun secondaryAction() {
		if (current == Console.PS) {
			startActivity(Intent(this, RegistActivity::class.java))
		} else {
			xbox.signOut()
			startActivity(Intent(this, XboxActivity::class.java))
		}
	}

	/** Nombre del mando de consola conectado. Ignora los mandos Touch de las Quest (vendor Meta 0x2833, «Device 0x…»). */
	private fun controllerName(): String? = InputDevice.getDeviceIds().asSequence()
		.mapNotNull { InputDevice.getDevice(it) }
		.filter { d -> !d.isVirtual && (d.sources and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD }
		.filter { d -> d.vendorId != 0x2833 && !d.name.startsWith("Device 0x", true) }
		.mapNotNull { d ->
			val n = d.name
			when {
				n.contains("DualSense", true) -> "DualSense"
				n.contains("Xbox", true) || d.vendorId == 0x045e -> "Mando Xbox"
				n.contains("DualShock", true) || (d.vendorId == 0x054c && n.contains("Wireless Controller", true)) -> "DualShock 4"
				else -> n
			}
		}
		.firstOrNull()

	private fun updateControllerInfo() {
		barInfo.text = controllerName()?.let { "Mando: $it" } ?: "Sin mando · en modo cine sirven los mandos Touch"
	}

	private val inputListener = object : android.hardware.input.InputManager.InputDeviceListener {
		override fun onInputDeviceAdded(deviceId: Int) = updateControllerInfo()
		override fun onInputDeviceRemoved(deviceId: Int) = updateControllerInfo()
		override fun onInputDeviceChanged(deviceId: Int) = updateControllerInfo()
	}

	override fun onStart() {
		super.onStart()
		(getSystemService(INPUT_SERVICE) as android.hardware.input.InputManager).registerInputDeviceListener(inputListener, null)
	}

	override fun onStop() {
		super.onStop()
		(getSystemService(INPUT_SERVICE) as android.hardware.input.InputManager).unregisterInputDeviceListener(inputListener)
	}

	companion object {
		private const val LAST_CONSOLE = "home_last_console"
	}
}
