// Quest Play – una partida de Xbox: señalización (XboxApi), WebRTC nativo (XboxNative), mando,
// y la misma salida de vídeo que la PS5 (FrameInterpolator: fluidez, color, sombras, nitidez).
// La usan tanto la ventana normal (XboxStreamActivity) como el modo cine (XboxCinemaActivity).
package com.metallic.chiaki.xbox

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import com.metallic.chiaki.common.Preferences
import com.metallic.chiaki.session.FrameInterpolator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

class XboxSession(
	context: Context,
	private val serverId: String,
	private val scope: CoroutineScope,
	private val onStatus: (String) -> Unit,
	private val onEnded: (String) -> Unit,
)
{
	companion object
	{
		const val VIDEO_W = 1920
		const val VIDEO_H = 1080
		private const val TAG = "XboxSession"
	}

	private val appContext = context.applicationContext
	private val prefs = Preferences(appContext)
	private val account = XboxAccount(appContext)
	private var api: XboxApi? = null
	@Volatile private var sessionId: String? = null
	private var native = XboxNative.create(VIDEO_W, VIDEO_H)
	private var job: Job? = null
	private var keepalive: Job? = null
	private val handler = Handler(Looper.getMainLooper())
	private var ended = false

	var interpolator: FrameInterpolator? = null
		private set
	private var output: Surface? = null

	// ---------------------------------------------------------------- arranque
	fun start()
	{
		job = scope.launch {
			try
			{
				onStatus("Conectando con la consola…")
				withContext(Dispatchers.IO) { provision() }
				onStatus("Negociando vídeo…")
				withContext(Dispatchers.IO) { negotiate() }
				onStatus("")
			}
			catch(e: Exception)
			{
				Log.e(TAG, "inicio fallido", e)
				val msg = (e as? ServiceError)?.let { XboxAccount.describeXboxError(it.body) } ?: e.message ?: e.toString()
				end(msg)
			}
		}
		handler.post(eventTick)
	}

	private suspend fun provision()
	{
		val access = account.streamingAccess()
		val a = XboxApi(access.host, access.gsToken).also { api = it }
		val id = a.play(serverId, Locale.getDefault().toLanguageTag())
		sessionId = id
		var connectSent = false
		val deadline = System.currentTimeMillis() + 120_000
		while(System.currentTimeMillis() < deadline)
		{
			val st = a.state(id)
			when(st.state)
			{
				"Provisioned" -> { startKeepalive(); return }
				"ReadyToConnect" -> if(!connectSent) { a.connect(id, account.transferToken()); connectSent = true }
				"Failed" -> throw IllegalStateException(st.error ?: "La consola rechazó la sesión")
				"WaitingForResources" -> withContext(Dispatchers.Main) { onStatus("La consola está ocupada, esperando…") }
			}
			delay(1000)
		}
		throw IllegalStateException("La consola tardó demasiado en responder")
	}

	private fun negotiate()
	{
		val a = api ?: throw IllegalStateException("sin sesión")
		val id = sessionId ?: throw IllegalStateException("sin sesión")
		val offer = JSONObject(XboxNative.createOffer(native))
		val answer = a.exchangeSdp(id, offer.getString("sdp"))
		if(!XboxNative.setAnswer(native, answer)) throw IllegalStateException("La consola respondió con un SDP no válido")
		val arr = offer.getJSONArray("candidates")
		val local = (0 until arr.length()).map {
			val o = arr.getJSONObject(it)
			IceCandidate(o.getString("candidate"), o.optString("sdpMid", "0"), o.optInt("sdpMLineIndex"))
		}
		var added = 0
		for(c in a.exchangeIce(id, local))
			if(XboxNative.addRemoteCandidate(native, c.candidate, c.sdpMid)) added++
		if(added == 0) throw IllegalStateException("La consola no envió candidatos de red utilizables")
		if(!XboxNative.waitConnected(native, 20_000)) throw IllegalStateException("No se pudo conectar con la consola (red o cortafuegos)")
	}

	private fun startKeepalive()
	{
		keepalive = scope.launch(Dispatchers.IO) {
			while(isActive)
			{
				delay(30_000)
				val a = api ?: break
				val id = sessionId ?: break
				try { a.keepalive(id) }
				catch(e: ServiceError) { if(e.status == 401) try { a.token = account.streamingAccess().gsToken; a.keepalive(id) } catch(_: Exception) { } }
				catch(_: Exception) { }
			}
		}
	}

	private val eventTick = object : Runnable
	{
		override fun run()
		{
			if(native == 0L) return
			while(true)
			{
				val e = XboxNative.pollEvent(native) ?: break
				when
				{
					e == "ready" -> { onStatus(""); XboxNative.requestKeyframe(native) }
					e.startsWith("ended:") -> end(e.removePrefix("ended:"))
					e.startsWith("vibrate:") -> e.removePrefix("vibrate:").split(",").mapNotNull { it.toIntOrNull() }
						.takeIf { it.size == 3 }?.let { rumble(it[0], it[1], it[2]) }
				}
			}
			handler.postDelayed(this, 30)
		}
	}

	private fun end(reason: String)
	{
		if(ended) return
		ended = true
		onEnded(reason)
	}

	fun stop()
	{
		handler.removeCallbacksAndMessages(null)
		job?.cancel(); keepalive?.cancel()
		detachOutput()
		val a = api
		val s = sessionId
		if(a != null && s != null) Thread { a.stop(s) }.start()
		if(native != 0L) { val p = native; native = 0L; Thread { XboxNative.destroy(p) }.start() }
	}

	// ---------------------------------------------------------------- vídeo
	/** Igual que en la PS5: con fluidez (o en modo cine) el vídeo pasa por la GPU antes de llegar a [out]. */
	fun attachOutput(out: Surface, width: Int, height: Int, flipY: Boolean = false, sbs: Boolean = false)
	{
		if(output === out) { interpolator?.resize(width, height); return }
		detachOutput()
		output = out
		var target = out
		if(prefs.frameGeneration || flipY)
		{
			interpolator = try { FrameInterpolator(out, width, height, VIDEO_W, VIDEO_H) } catch(e: Throwable) { Log.e(TAG, "sin GPU", e); null }
			interpolator?.let {
				it.flipY = flipY
				it.sbs = sbs
				it.stereoLevel = prefs.stereoLevel
				it.colorMode = prefs.colorMode
				it.shadowLevel = prefs.shadowLevel
				it.sharpLevel = prefs.sharpLevel
				it.debandLevel = prefs.debandLevel
				if(!prefs.frameGeneration) it.interpolate = false
				target = it.inputSurface
			}
		}
		if(native != 0L) XboxNative.setSurface(native, target)
		if(native != 0L) XboxNative.requestKeyframe(native)
	}

	fun detachOutput()
	{
		if(native != 0L) XboxNative.setSurface(native, null)
		interpolator?.release()
		interpolator = null
		output = null
	}

	// ---------------------------------------------------------------- contador
	private var lastAt = 0L
	private var lastBytes = 0.0
	private var lastUnits = 0.0
	private var lastUnique = 0L
	private var lastGenerated = 0L
	private var lastPresented = 0L

	fun overlayText(displayHz: Float): String
	{
		val st = if(native != 0L) XboxNative.stats(native) else doubleArrayOf(0.0, -1.0, 0.0)
		val now = SystemClock.elapsedRealtime()
		val dt = if(lastAt == 0L) 0.0 else (now - lastAt) / 1000.0
		lastAt = now
		val mbps = if(dt > 0) (st[0] - lastBytes) * 8 / dt / 1e6 else 0.0
		val fps = if(dt > 0) (st[2] - lastUnits) / dt else 0.0
		lastBytes = st[0]; lastUnits = st[2]
		val fi = interpolator
		val line1 = if(fi != null && fi.interpolate)
		{
			val u = fi.totalUnique; val g = fi.totalGenerated; val p = fi.totalPresented
			val s = "Juego %.0f fps → Pantalla %.0f fps  (%.0f generados)  · Fluidez ON".format(
				if(dt > 0) (u - lastUnique) / dt else 0.0, if(dt > 0) (p - lastPresented) / dt else 0.0, if(dt > 0) (g - lastGenerated) / dt else 0.0)
			lastUnique = u; lastGenerated = g; lastPresented = p
			s
		}
		else "Vídeo %.0f fps (sin generar)%s".format(fps, if(fi != null) " · Fluidez OFF" else "")
		val hz = if(displayHz > 0f) " · pantalla %.0f Hz".format(displayHz) else ""
		val rtt = if(st[1] >= 0) "%.0f ms".format(st[1]) else "–"
		return line1 + hz + "\n" +
			"Red: RTT $rtt · %.1f Mbps".format(mbps) + "\n" +
			(if(fi != null && fi.addedDelayMs > 0) "Fluidez +%.0f ms (GPU %.1f ms)\n".format(fi.addedDelayMs, fi.gpuMs) else "") +
			(if(fi != null) "Color: " + arrayOf("natural", "vivo", "muy vivo")[fi.colorMode.coerceIn(0, 2)] +
				" · sombras " + com.metallic.chiaki.session.FrameInterpolator.SHADOW_LABEL[fi.shadowLevel.coerceIn(0, 4)] + " · nitidez " + arrayOf("no", "media", "alta")[fi.sharpLevel.coerceIn(0, 2)] else "")
	}

	// ---------------------------------------------------------------- ajustes en caliente
	fun toggleInterpolation(): Boolean? = interpolator?.let { it.interpolate = !it.interpolate; it.interpolate }
	fun cycleColor(): Int { val m = (prefs.colorMode + 1) % 3; prefs.colorMode = m; interpolator?.colorMode = m; return m }
	fun cycleShadow(): Int { val l = (prefs.shadowLevel + 1) % com.metallic.chiaki.session.FrameInterpolator.SHADOW_LEVELS; prefs.shadowLevel = l; interpolator?.shadowLevel = l; return l }
	fun cycleDeband(): Int { val l = (prefs.debandLevel + 1) % 3; prefs.debandLevel = l; interpolator?.debandLevel = l; return l }
	fun cycleSharp(): Int { val l = (prefs.sharpLevel + 1) % 3; prefs.sharpLevel = l; interpolator?.sharpLevel = l; return l }

	// ---------------------------------------------------------------- mando (Bluetooth)
	private var buttons = 0
	private val axes = FloatArray(6)
	private var hatX = 0f
	private var hatY = 0f
	private var lastDevice: InputDevice? = null

	private fun isPad(source: Int) =
		source and InputDevice.SOURCE_GAMEPAD == InputDevice.SOURCE_GAMEPAD ||
			source and InputDevice.SOURCE_JOYSTICK == InputDevice.SOURCE_JOYSTICK

	private fun buttonFor(keyCode: Int) = when(keyCode)
	{
		KeyEvent.KEYCODE_BUTTON_A -> 16
		KeyEvent.KEYCODE_BUTTON_B -> 32
		KeyEvent.KEYCODE_BUTTON_X -> 64
		KeyEvent.KEYCODE_BUTTON_Y -> 128
		KeyEvent.KEYCODE_DPAD_UP -> 256
		KeyEvent.KEYCODE_DPAD_DOWN -> 512
		KeyEvent.KEYCODE_DPAD_LEFT -> 1024
		KeyEvent.KEYCODE_DPAD_RIGHT -> 2048
		KeyEvent.KEYCODE_BUTTON_L1 -> 4096
		KeyEvent.KEYCODE_BUTTON_R1 -> 8192
		KeyEvent.KEYCODE_BUTTON_THUMBL -> 16384
		KeyEvent.KEYCODE_BUTTON_THUMBR -> 32768
		KeyEvent.KEYCODE_BUTTON_START -> 4
		KeyEvent.KEYCODE_BUTTON_SELECT -> 8
		KeyEvent.KEYCODE_BUTTON_MODE -> 2
		else -> 0
	}

	/** Devuelve true si el evento era del mando y se ha enviado a la consola. */
	fun onKey(event: KeyEvent): Boolean
	{
		val bit = buttonFor(event.keyCode)
		if(bit == 0 || !(isPad(event.source) || event.source and InputDevice.SOURCE_DPAD == InputDevice.SOURCE_DPAD))
			return event.keyCode == KeyEvent.KEYCODE_BUTTON_L2 || event.keyCode == KeyEvent.KEYCODE_BUTTON_R2
		lastDevice = event.device
		when(event.action)
		{
			KeyEvent.ACTION_DOWN -> buttons = buttons or bit
			KeyEvent.ACTION_UP -> buttons = buttons and bit.inv()
		}
		// Vista + Menú + LB + RB: salir
		if(buttons and (4 or 8 or 4096 or 8192) == (4 or 8 or 4096 or 8192)) { end("salida con el mando"); return true }
		sendPad()
		return true
	}

	fun onMotion(event: MotionEvent): Boolean
	{
		if(!isPad(event.source) || event.action != MotionEvent.ACTION_MOVE) return false
		lastDevice = event.device
		fun ax(a: Int) = event.getAxisValue(a)
		fun dz(v: Float) = if(abs(v) < 0.06f) 0f else v
		axes[0] = dz(ax(MotionEvent.AXIS_X)); axes[1] = dz(ax(MotionEvent.AXIS_Y))
		axes[2] = dz(ax(MotionEvent.AXIS_Z)); axes[3] = dz(ax(MotionEvent.AXIS_RZ))
		axes[4] = maxOf(ax(MotionEvent.AXIS_LTRIGGER), ax(MotionEvent.AXIS_BRAKE))
		axes[5] = maxOf(ax(MotionEvent.AXIS_RTRIGGER), ax(MotionEvent.AXIS_GAS))
		val hx = ax(MotionEvent.AXIS_HAT_X)
		val hy = ax(MotionEvent.AXIS_HAT_Y)
		if(hx != hatX || hy != hatY)
		{
			hatX = hx; hatY = hy
			buttons = buttons and (256 or 512 or 1024 or 2048).inv()
			if(hy < -0.5f) buttons = buttons or 256
			if(hy > 0.5f) buttons = buttons or 512
			if(hx < -0.5f) buttons = buttons or 1024
			if(hx > 0.5f) buttons = buttons or 2048
		}
		sendPad()
		return true
	}

	private fun sendPad()
	{
		if(native == 0L) return
		fun s(v: Float) = (v * 32767f).roundToInt().coerceIn(-32767, 32767)
		fun t(v: Float) = (v * 65535f).roundToInt().coerceIn(0, 65535)
		// El informe usa «arriba positivo»; Android usa «abajo positivo»
		XboxNative.sendGamepad(native, buttons, s(axes[0]), -s(axes[1]), s(axes[2]), -s(axes[3]), t(axes[4]), t(axes[5]))
	}

	@Suppress("DEPRECATION")
	private fun rumble(left: Int, right: Int, durationMs: Int)
	{
		val dev = lastDevice ?: return
		val strength = (maxOf(left, right) * 255 / 100).coerceIn(0, 255)
		if(strength == 0 || durationMs <= 0) return
		val effect = VibrationEffect.createOneShot(durationMs.toLong().coerceAtMost(2000), maxOf(1, strength))
		try
		{
			if(Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) { val vm = dev.vibratorManager; if(vm.vibratorIds.isNotEmpty()) vm.defaultVibrator.vibrate(effect) }
			else { val v = dev.vibrator; if(v.hasVibrator()) v.vibrate(effect) }
		}
		catch(_: Exception) { }
	}
}
