// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki.stream

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.app.AlertDialog
import android.graphics.Matrix
import android.os.*
import android.view.*
import android.widget.EditText
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.IntentCompat
import androidx.lifecycle.lifecycleScope
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isGone
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.*
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.metallic.chiaki.R
import com.metallic.chiaki.common.Preferences
import com.metallic.chiaki.common.ext.viewModelFactory
import com.metallic.chiaki.databinding.ActivityStreamBinding
import com.metallic.chiaki.lib.ConnectInfo
import com.metallic.chiaki.lib.ConnectVideoProfile
import com.metallic.chiaki.session.*
import android.widget.Toast
import com.metallic.chiaki.touchcontrols.DefaultTouchControlsFragment
import com.metallic.chiaki.touchcontrols.TouchControlsFragment
import com.metallic.chiaki.touchcontrols.TouchpadOnlyFragment
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlin.math.min

private sealed class DialogContents
private object StreamQuitDialog: DialogContents()
private object CreateErrorDialog: DialogContents()
private object PinRequestDialog: DialogContents()

class StreamActivity : AppCompatActivity()
{
	companion object
	{
		const val EXTRA_CONNECT_INFO = "connect_info"
		private const val HIDE_UI_TIMEOUT_MS = 2000L
	}

	private lateinit var viewModel: StreamViewModel
	private lateinit var binding: ActivityStreamBinding
	private lateinit var insetsController: WindowInsetsControllerCompat

	private val uiVisibilityHandler = Handler(Looper.getMainLooper())

	override fun onCreate(savedInstanceState: Bundle?)
	{
		super.onCreate(savedInstanceState)

		val connectInfo = IntentCompat.getParcelableExtra(intent, EXTRA_CONNECT_INFO, ConnectInfo::class.java)
		if(connectInfo == null)
		{
			finish()
			return
		}

		viewModel = ViewModelProvider(this, viewModelFactory {
			StreamViewModel(application, connectInfo)
		})[StreamViewModel::class.java]

		viewModel.input.observe(this)

		binding = ActivityStreamBinding.inflate(layoutInflater)
		setContentView(binding.root)

		WindowCompat.setDecorFitsSystemWindows(window, false)
		insetsController = WindowCompat.getInsetsController(window, window.decorView)
		insetsController.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE

		ViewCompat.setOnApplyWindowInsetsListener(window.decorView) { _, insets ->
			val systemBars = insets.isVisible(WindowInsetsCompat.Type.systemBars())
			if(systemBars)
				showOverlay()
			else
				hideOverlay()
			insets
		}

		viewModel.onScreenControlsEnabled.observe(this, Observer {
			if(binding.onScreenControlsSwitch.isChecked != it)
				binding.onScreenControlsSwitch.isChecked = it
			if(binding.onScreenControlsSwitch.isChecked)
				binding.touchpadOnlySwitch.isChecked = false
		})
		binding.onScreenControlsSwitch.setOnCheckedChangeListener { _, isChecked ->
			viewModel.setOnScreenControlsEnabled(isChecked)
			showOverlay()
		}

		viewModel.touchpadOnlyEnabled.observe(this, Observer {
			if(binding.touchpadOnlySwitch.isChecked != it)
				binding.touchpadOnlySwitch.isChecked = it
			if(binding.touchpadOnlySwitch.isChecked)
				binding.onScreenControlsSwitch.isChecked = false
		})
		binding.touchpadOnlySwitch.setOnCheckedChangeListener { _, isChecked ->
			viewModel.setTouchpadOnlyEnabled(isChecked)
			showOverlay()
		}

		binding.displayModeToggle.addOnButtonCheckedListener { _, _, _ ->
			adjustStreamViewAspect()
			showOverlay()
		}

		//viewModel.session.attachToTextureView(textureView)
		viewModel.session.attachToSurfaceView(binding.surfaceView)
		viewModel.session.state.observe(this, Observer { this.stateChanged(it) })
		adjustStreamViewAspect()
		setupStatsOverlay()

		if(Preferences(this).rumbleEnabled)
		{
			val vibrator = getSystemService(VIBRATOR_SERVICE) as Vibrator
			viewModel.session.rumbleState.observe(this, Observer {
				// Quest Play: las Quest no tienen vibrador propio; vibra el mando Bluetooth
				com.metallic.chiaki.session.GamepadRumble.set(it.left.toInt(), it.right.toInt())
				val amplitude = min(255, (it.left.toInt() + it.right.toInt()) / 2)
				vibrator.cancel()
				if(amplitude == 0)
					return@Observer
				if(Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
					vibrator.vibrate(VibrationEffect.createOneShot(1000, amplitude))
				else
					vibrator.vibrate(1000)
			})
		}
	}

	private var controlsJob: Job? = null

	override fun onAttachFragment(fragment: Fragment)
	{
		super.onAttachFragment(fragment)
		if(fragment is TouchControlsFragment)
		{
			controlsJob?.cancel()
			controlsJob = fragment.controllerState
				.onEach { viewModel.input.touchControllerState = it }
				.launchIn(lifecycleScope)
			fragment.onScreenControlsEnabled = viewModel.onScreenControlsEnabled
			if(fragment is TouchpadOnlyFragment)
				fragment.touchpadOnlyEnabled = viewModel.touchpadOnlyEnabled
		}
	}

	override fun onResume()
	{
		super.onResume()
		hideSystemUI()
		viewModel.session.resume()
	}

	override fun onPause()
	{
		super.onPause()
		viewModel.session.pause()
	}

	override fun onDestroy()
	{
		super.onDestroy()
		controlsJob?.cancel()
		statsHandler.removeCallbacks(statsTick)
	}

	private fun reconnect()
	{
		viewModel.session.shutdown()
		viewModel.session.resume()
	}

	private val hideSystemUIRunnable = Runnable { hideSystemUI() }

	private fun showOverlay()
	{
		binding.overlay.isVisible = true
		binding.overlay.animate()
			.alpha(1.0f)
			.setListener(object: AnimatorListenerAdapter()
			{
				override fun onAnimationEnd(animation: Animator)
				{
					binding.overlay.alpha = 1.0f
				}
			})
		uiVisibilityHandler.removeCallbacks(hideSystemUIRunnable)
		uiVisibilityHandler.postDelayed(hideSystemUIRunnable, HIDE_UI_TIMEOUT_MS)
	}

	private fun hideOverlay()
	{
		binding.overlay.animate()
			.alpha(0.0f)
			.setListener(object: AnimatorListenerAdapter()
			{
				override fun onAnimationEnd(animation: Animator)
				{
					binding.overlay.isGone = true
				}
			})
	}

	override fun onWindowFocusChanged(hasFocus: Boolean)
	{
		super.onWindowFocusChanged(hasFocus)
		if(hasFocus)
			hideSystemUI()
	}

	private fun hideSystemUI()
	{
		insetsController.hide(WindowInsetsCompat.Type.systemBars())
	}

	private var dialogContents: DialogContents? = null
	private var dialog: AlertDialog? = null
		set(value)
		{
			field = value
			if(value == null)
				dialogContents = null
		}

	private fun stateChanged(state: StreamState)
	{
		binding.progressBar.visibility = if(state == StreamStateConnecting || state is StreamStateWaking) View.VISIBLE else View.GONE

		when(state)
		{
			is StreamStateQuit ->
			{
				if(dialogContents != StreamQuitDialog)
				{
					if(state.reason.isError)
					{
						dialog?.dismiss()
						val reasonStr = if(state.reasonString == "LOGIN_USER_SELECT")
							"La PS5 está en «¿Quién usa la PS5?». Elige tu usuario en la tele y pulsa Reconectar."
						else state.reasonString
						val dialog = MaterialAlertDialogBuilder(this)
							.setMessage(getString(R.string.alert_message_session_quit, state.reason.toString())
									+ (if(reasonStr != null) "\n$reasonStr" else ""))
							.setPositiveButton(R.string.action_reconnect) { _, _ ->
								dialog = null
								reconnect()
							}
							.setOnCancelListener {
								dialog = null
								finish()
							}
							.setNegativeButton(R.string.action_quit_session) { _, _ ->
								dialog = null
								finish()
							}
							.create()
						dialogContents = StreamQuitDialog
						dialog.show()
					}
					else
						finish()
				}
			}

			is StreamStateCreateError ->
			{
				if(dialogContents != CreateErrorDialog)
				{
					dialog?.dismiss()
					val dialog = MaterialAlertDialogBuilder(this)
						.setMessage(getString(R.string.alert_message_session_create_error, state.error.errorCode.toString()))
						.setOnDismissListener {
							dialog = null
							finish()
						}
						.setNegativeButton(R.string.action_quit_session) { _, _ -> }
						.create()
					dialogContents = CreateErrorDialog
					dialog.show()
				}
			}

			// Quest Play: comprobando / despertando la consola
			is StreamStateWaking ->
			{
				if(state.text != lastWakingText && !state.text.contains(Regex("[0-9]+s$")))
					Toast.makeText(this, state.text, Toast.LENGTH_SHORT).show()
				lastWakingText = state.text
			}

			is StreamStateUnreachable ->
			{
				dialog?.dismiss()
				MaterialAlertDialogBuilder(this)
					.setMessage(state.text)
					.setPositiveButton(android.R.string.ok) { _, _ -> finish() }
					.setOnCancelListener { finish() }
					.show()
			}

			is StreamStateLoginPinRequest ->
			{
				if(dialogContents != PinRequestDialog)
				{
					dialog?.dismiss()

					val view = layoutInflater.inflate(R.layout.dialog_login_pin, null)
					val pinEditText = view.findViewById<EditText>(R.id.pinEditText)

					val dialog = MaterialAlertDialogBuilder(this)
						.setMessage(
							if(state.pinIncorrect)
								R.string.alert_message_login_pin_request_incorrect
							else
								R.string.alert_message_login_pin_request)
						.setView(view)
						.setPositiveButton(R.string.action_login_pin_connect) { _, _ ->
							dialog = null
							viewModel.session.setLoginPin(pinEditText.text.toString())
						}
						.setOnCancelListener {
							dialog = null
							finish()
						}
						.setNegativeButton(R.string.action_quit_session) { _, _ ->
							dialog = null
							finish()
						}
						.create()
					dialogContents = PinRequestDialog
					dialog.show()
				}
			}
			else ->{}
		}
	}

	private fun adjustTextureViewAspect(textureView: TextureView)
	{
		val trans = TextureViewTransform(viewModel.session.connectInfo.videoProfile, textureView)
		val resolution = trans.resolutionFor(TransformMode.fromButton(binding.displayModeToggle.checkedButtonId))
		Matrix().also {
			textureView.getTransform(it)
			it.setScale(resolution.width / trans.viewWidth, resolution.height / trans.viewHeight)
			it.postTranslate((trans.viewWidth - resolution.width) * 0.5f, (trans.viewHeight - resolution.height) * 0.5f)
			textureView.setTransform(it)
		}
	}

	private fun adjustSurfaceViewAspect()
	{
		val videoProfile = viewModel.session.connectInfo.videoProfile
		binding.aspectRatioLayout.aspectRatio = videoProfile.width.toFloat() / videoProfile.height.toFloat()
		binding.aspectRatioLayout.mode = TransformMode.fromButton(binding.displayModeToggle.checkedButtonId)
	}

	private fun adjustStreamViewAspect() = adjustSurfaceViewAspect()

	// Quest Play: contador de fotogramas y latencia (Create/Share + R3, o en Ajustes)
	private var statsView: android.widget.TextView? = null
	private val statsHandler = android.os.Handler(android.os.Looper.getMainLooper())
	private val statsTick = object : Runnable {
		override fun run()
		{
			try { viewModel.session.displayHz = display?.refreshRate ?: 0f } catch(e: Throwable) { }
			statsView?.let { v -> if(v.visibility == View.VISIBLE) viewModel.session.overlayText()?.let { v.text = it } }
			statsHandler.postDelayed(this, 500)
		}
	}

	private fun setupStatsOverlay()
	{
		val dp = resources.displayMetrics.density
		val v = android.widget.TextView(this).apply {
			setTextColor(android.graphics.Color.rgb(160, 255, 160))
			textSize = 13f
			typeface = android.graphics.Typeface.MONOSPACE
			setBackgroundColor(android.graphics.Color.argb(150, 0, 0, 0))
			setPadding((10 * dp).toInt(), (6 * dp).toInt(), (10 * dp).toInt(), (6 * dp).toInt())
			text = "Midiendo…"
			visibility = if(Preferences(this@StreamActivity).statsOverlay) View.VISIBLE else View.GONE
		}
		val lp = android.widget.FrameLayout.LayoutParams(
			android.widget.FrameLayout.LayoutParams.WRAP_CONTENT, android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
			android.view.Gravity.TOP or android.view.Gravity.START).apply { setMargins((12 * dp).toInt(), (12 * dp).toInt(), 0, 0) }
		(binding.root as android.widget.FrameLayout).addView(v, lp)
		statsView = v
		statsHandler.post(statsTick)
	}

	private fun toggleStatsOverlay()
	{
		val v = statsView ?: return
		val show = v.visibility != View.VISIBLE
		v.visibility = if(show) View.VISIBLE else View.GONE
		Preferences(this).statsOverlay = show
	}

	// Quest Play: atajos con Create (Share / Vista) como modificador, sin que lleguen al juego:
	//   Create + ↑  fluidez 60 fps    ·    Create + ↓  contador
	// Create pulsado solo se envía a la PS5 al soltarlo (pulsación normal).
	private var lastWakingText = ""
	private var createHeld = false
	private var comboUsed = false
	private var createDownEvent: KeyEvent? = null
	private var hatComboActive = false

	private fun comboUp()
	{
		comboUsed = true
		viewModel.session.toggleInterpolation()?.let {
			android.widget.Toast.makeText(this,
				if(it) "Fluidez 60 fps: ACTIVADA" else "Fluidez 60 fps: desactivada",
				android.widget.Toast.LENGTH_SHORT).show()
		} ?: android.widget.Toast.makeText(this, "Activa «Fluidez 60 fps» en Ajustes", android.widget.Toast.LENGTH_SHORT).show()
	}

	private fun comboRight()
	{
		comboUsed = true
		val mode = (viewModel.session.colorMode + 1) % 3
		viewModel.session.colorMode = mode
		Preferences(this).colorMode = mode
		android.widget.Toast.makeText(this, "Color: " + arrayOf("natural", "vivo", "muy vivo")[mode], android.widget.Toast.LENGTH_SHORT).show()
	}

	private fun comboLeft()
	{
		comboUsed = true
		val level = (viewModel.session.shadowLevel + 1) % com.metallic.chiaki.session.FrameInterpolator.SHADOW_LEVELS
		viewModel.session.shadowLevel = level
		Preferences(this).shadowLevel = level
		android.widget.Toast.makeText(this, "Sombras: " + com.metallic.chiaki.session.FrameInterpolator.SHADOW_LABEL[level], android.widget.Toast.LENGTH_SHORT).show()
	}

	private fun comboDeband()
	{
		comboUsed = true
		val level = (viewModel.session.debandLevel + 1) % 3
		viewModel.session.debandLevel = level
		Preferences(this).debandLevel = level
		android.widget.Toast.makeText(this, "Limpieza de compresión: " + arrayOf("no", "suave", "fuerte")[level], android.widget.Toast.LENGTH_SHORT).show()
	}

	private fun comboSharp()
	{
		comboUsed = true
		val level = (viewModel.session.sharpLevel + 1) % 3
		viewModel.session.sharpLevel = level
		Preferences(this).sharpLevel = level
		android.widget.Toast.makeText(this, "Nitidez: " + arrayOf("no", "media", "alta")[level], android.widget.Toast.LENGTH_SHORT).show()
	}

	private fun comboDown()
	{
		comboUsed = true
		toggleStatsOverlay()
	}

	override fun dispatchKeyEvent(event: KeyEvent): Boolean
	{
		if(event.keyCode == KeyEvent.KEYCODE_BUTTON_SELECT)
		{
			if(event.action == KeyEvent.ACTION_DOWN)
			{
				if(event.repeatCount == 0) { createHeld = true; comboUsed = false; createDownEvent = KeyEvent(event) }
				return true
			}
			if(event.action == KeyEvent.ACTION_UP)
			{
				createHeld = false
				val down = createDownEvent
				createDownEvent = null
				if(!comboUsed && down != null)
				{
					// pulsación normal de Create: se envía completa al juego
					viewModel.input.dispatchKeyEvent(down)
					viewModel.input.dispatchKeyEvent(event)
				}
				return true
			}
		}
		if(createHeld && event.keyCode == KeyEvent.KEYCODE_BUTTON_Y)
		{
			if(event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) comboSharp()
			return true
		}
		if(createHeld && event.keyCode == KeyEvent.KEYCODE_BUTTON_A)
		{
			if(event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) comboDeband()
			return true
		}
		if(createHeld && (event.keyCode == KeyEvent.KEYCODE_DPAD_UP || event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN || event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT || event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT))
		{
			if(event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0)
			{
				when(event.keyCode)
				{
					KeyEvent.KEYCODE_DPAD_UP -> comboUp()
					KeyEvent.KEYCODE_DPAD_DOWN -> comboDown()
					KeyEvent.KEYCODE_DPAD_LEFT -> comboLeft()
					else -> comboRight()
				}
			}
			return true
		}
		return viewModel.input.dispatchKeyEvent(event) || super.dispatchKeyEvent(event)
	}

	/** El click del panel táctil del DualSense llega como pulsación de ratón */
	override fun dispatchTouchEvent(event: MotionEvent): Boolean
	{
		if(viewModel.input.onPointerEvent(event))
			return true
		return super.dispatchTouchEvent(event)
	}

	override fun onGenericMotionEvent(event: MotionEvent): Boolean
	{
		// Muchos mandos envían la cruceta como eje (HAT)
		val hatY = event.getAxisValue(MotionEvent.AXIS_HAT_Y)
		val hatX = event.getAxisValue(MotionEvent.AXIS_HAT_X)
		if(createHeld && !hatComboActive && (Math.abs(hatY) > 0.5f || Math.abs(hatX) > 0.5f))
		{
			hatComboActive = true
			if(hatY < -0.5f) comboUp() else if(hatY > 0.5f) comboDown() else if(hatX < -0.5f) comboLeft() else comboRight()
			return true
		}
		if(hatComboActive)
		{
			if(Math.abs(hatY) < 0.5f && Math.abs(hatX) < 0.5f) hatComboActive = false
			return true   // no mandar esa cruceta al juego
		}
		return viewModel.input.onGenericMotionEvent(event) || super.onGenericMotionEvent(event)
	}
}

enum class TransformMode
{
	FIT,
	STRETCH,
	ZOOM;

	companion object
	{
		fun fromButton(displayModeButtonId: Int)
			= when (displayModeButtonId)
			{
				R.id.display_mode_stretch_button -> STRETCH
				R.id.display_mode_zoom_button -> ZOOM
				else -> FIT
			}
	}
}

class TextureViewTransform(private val videoProfile: ConnectVideoProfile, private val textureView: TextureView)
{
	private val contentWidth : Float get() = videoProfile.width.toFloat()
	private val contentHeight : Float get() = videoProfile.height.toFloat()
	val viewWidth : Float get() = textureView.width.toFloat()
	val viewHeight : Float get() = textureView.height.toFloat()
	private val contentAspect : Float get() =  contentHeight / contentWidth

	fun resolutionFor(mode: TransformMode): Resolution
		= when(mode)
		{
			TransformMode.STRETCH -> strechedResolution
			TransformMode.ZOOM -> zoomedResolution
			TransformMode.FIT -> normalResolution
		}

	private val strechedResolution get() = Resolution(viewWidth, viewHeight)

	private val zoomedResolution get() =
		if(viewHeight > viewWidth * contentAspect)
		{
			val zoomFactor = viewHeight / contentHeight
			Resolution(contentWidth * zoomFactor, viewHeight)
		}
		else
		{
			val zoomFactor = viewWidth / contentWidth
			Resolution(viewWidth, contentHeight * zoomFactor)
		}

	private val normalResolution get() =
		if(viewHeight > viewWidth * contentAspect)
			Resolution(viewWidth, viewWidth * contentAspect)
		else
			Resolution(viewHeight / contentAspect, viewHeight)
}


data class Resolution(val width: Float, val height: Float)
