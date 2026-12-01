// Quest Play – Xbox en la ventana normal: WebRTC nativo y el mismo procesado de vídeo que la PS5.
package com.metallic.chiaki.xbox

import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.metallic.chiaki.common.CreateCombos
import com.metallic.chiaki.common.Preferences

open class XboxStreamActivity : AppCompatActivity()
{
	companion object
	{
		const val EXTRA_SERVER_ID = "serverId"
		const val EXTRA_NAME = "name"
	}

	protected lateinit var session: XboxSession
	protected val hasSession get() = ::session.isInitialized
	protected lateinit var prefs: Preferences
	protected val handler = Handler(Looper.getMainLooper())
	private lateinit var statusView: TextView
	private lateinit var statsView: TextView
	private lateinit var combos: CreateCombos

	override fun onCreate(savedInstanceState: Bundle?)
	{
		super.onCreate(savedInstanceState)
		val serverId = intent.getStringExtra(EXTRA_SERVER_ID)
		if(serverId == null) { finish(); return }
		prefs = Preferences(this)
		window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
		session = XboxSession(this, serverId, lifecycleScope, ::showStatus) { reason -> onSessionEnded(reason) }
		combos = CreateCombos(
			forwardKey = { e -> session.onKey(e) },
			forwardMotion = { e -> session.onMotion(e) },
			actions = mapOf(
				KeyEvent.KEYCODE_DPAD_UP to { notify(when(session.toggleInterpolation()) { true -> "Fluidez 60 fps: ACTIVADA"; false -> "Fluidez 60 fps: desactivada"; null -> "Activa «Fluidez 60 fps» en Ajustes" }) },
				KeyEvent.KEYCODE_DPAD_DOWN to { toggleStats() },
				KeyEvent.KEYCODE_DPAD_RIGHT to { notify("Color: " + arrayOf("natural", "vivo", "muy vivo")[session.cycleColor()]) },
				KeyEvent.KEYCODE_DPAD_LEFT to { notify("Sombras: " + com.metallic.chiaki.session.FrameInterpolator.SHADOW_LABEL[session.cycleShadow()]) },
				KeyEvent.KEYCODE_BUTTON_Y to { notify("Nitidez: " + arrayOf("no", "media", "alta")[session.cycleSharp()]) },
				KeyEvent.KEYCODE_BUTTON_A to { notify("Limpieza de compresión: " + arrayOf("no", "suave", "fuerte")[session.cycleDeband()]) },
				KeyEvent.KEYCODE_BUTTON_START to { onSessionEnded("salida con el mando") },
			) + extraCombos(),
		)
		setupOutput()
		session.start()
	}

	/** Atajos adicionales de las subclases (p. ej. tamaño de pantalla en el modo cine). */
	protected open fun extraCombos(): Map<Int, () -> Unit> = emptyMap()

	/** Ventana normal: SurfaceView a pantalla completa con estado y contador encima. */
	protected open fun setupOutput()
	{
		WindowCompat.setDecorFitsSystemWindows(window, false)
		WindowInsetsControllerCompat(window, window.decorView).apply {
			hide(WindowInsetsCompat.Type.systemBars())
			systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
		}
		val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
		val surfaceView = SurfaceView(this)
		root.addView(surfaceView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
		val dp = resources.displayMetrics.density
		statusView = TextView(this).apply {
			setTextColor(Color.rgb(190, 235, 190)); textSize = 22f; gravity = Gravity.CENTER
			setBackgroundColor(Color.argb(170, 0, 0, 0)); setPadding((24 * dp).toInt(), (16 * dp).toInt(), (24 * dp).toInt(), (16 * dp).toInt())
		}
		root.addView(statusView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
		statsView = TextView(this).apply {
			setTextColor(Color.rgb(160, 255, 160)); textSize = 13f; typeface = Typeface.MONOSPACE
			setBackgroundColor(Color.argb(150, 0, 0, 0)); setPadding((10 * dp).toInt(), (6 * dp).toInt(), (10 * dp).toInt(), (6 * dp).toInt())
			visibility = if(prefs.statsOverlay) View.VISIBLE else View.GONE
		}
		root.addView(statsView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START)
			.apply { setMargins((12 * dp).toInt(), (12 * dp).toInt(), 0, 0) })
		setContentView(root)
		surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
			override fun surfaceCreated(holder: SurfaceHolder) {}
			override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = session.attachOutput(holder.surface, width, height)
			override fun surfaceDestroyed(holder: SurfaceHolder) = session.detachOutput()
		})
		handler.post(statsTick)
	}

	private val statsTick = object : Runnable
	{
		override fun run()
		{
			if(::statsView.isInitialized && statsView.visibility == View.VISIBLE)
				statsView.text = session.overlayText(display?.refreshRate ?: 0f)
			handler.postDelayed(this, 500)
		}
	}

	protected open fun showStatus(text: String)
	{
		if(!::statusView.isInitialized) return
		statusView.text = text
		statusView.visibility = if(text.isEmpty()) View.GONE else View.VISIBLE
	}

	protected open fun notify(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()

	protected open fun toggleStats()
	{
		val show = statsView.visibility != View.VISIBLE
		statsView.visibility = if(show) View.VISIBLE else View.GONE
		prefs.statsOverlay = show
	}

	private var ended = false
	protected open fun onSessionEnded(reason: String)
	{
		if(ended) return
		ended = true
		Toast.makeText(this, "Sesión terminada: $reason", Toast.LENGTH_LONG).show()
		finish()
	}

	override fun onDestroy()
	{
		handler.removeCallbacksAndMessages(null)
		if(::session.isInitialized) session.stop()
		super.onDestroy()
	}

	override fun dispatchKeyEvent(event: KeyEvent): Boolean
	{
		if(!::combos.isInitialized) return super.dispatchKeyEvent(event)
		return combos.dispatchKey(event) || super.dispatchKeyEvent(event)
	}

	override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean
	{
		if(!::combos.isInitialized) return super.dispatchGenericMotionEvent(event)
		return combos.dispatchMotion(event) || super.dispatchGenericMotionEvent(event)
	}
}
