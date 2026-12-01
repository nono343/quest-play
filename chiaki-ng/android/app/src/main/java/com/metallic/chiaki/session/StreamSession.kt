// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki.session

import android.graphics.SurfaceTexture
import android.util.Log
import android.view.*
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import com.metallic.chiaki.common.LogManager
import com.metallic.chiaki.lib.*

sealed class StreamState
object StreamStateIdle: StreamState()
object StreamStateConnecting: StreamState()
object StreamStateConnected: StreamState()
data class StreamStateCreateError(val error: CreateError): StreamState()
data class StreamStateQuit(val reason: QuitReason, val reasonString: String?): StreamState()
data class StreamStateLoginPinRequest(val pinIncorrect: Boolean): StreamState()
// Quest Play: comprobando / despertando la consola antes de conectar
data class StreamStateWaking(val text: String): StreamState()
data class StreamStateUnreachable(val text: String): StreamState()

class StreamSession(val connectInfo: ConnectInfo, val logManager: LogManager, val logVerbose: Boolean, val input: StreamInput)
{
	var session: Session? = null
		private set

	private val _state = MutableLiveData<StreamState>(StreamStateIdle)
	val state: LiveData<StreamState> get() = _state
	private val _rumbleState = MutableLiveData<RumbleEvent>(RumbleEvent(0U, 0U))
	val rumbleState: LiveData<RumbleEvent> get() = _rumbleState

	private var surfaceTexture: SurfaceTexture? = null
	private var surface: Surface? = null

	/** Quest Play: PIN de inicio de sesión guardado en Ajustes (se envía solo si la PS5 lo pide). */
	var savedLoginPin: String? = null
	private var loginPinSent = false

	/** Quest Play: modo de color 0 natural, 1 vivo, 2 muy vivo. */
	var colorMode = 0
		set(value) { field = value; interpolator?.colorMode = value }

	/** Quest Play: frecuencia actual de la pantalla (la rellena la actividad). */
	var displayHz = 0f

	/** Quest Play: limpieza de compresión 0..2. */
	var debandLevel = 1
		set(value) { field = value; interpolator?.debandLevel = value }

	/** Quest Play: 3D simulado en modo cine 0..2. */
	var stereoLevel = 0
		set(value) { field = value; interpolator?.stereoLevel = value }

	/** Quest Play: ancho de la pantalla de cine en metros (limita la separación del 3D). */
	var screenWidthM = 4.6f
		set(value) { field = value; interpolator?.screenWidthM = value }

	/** Quest Play: nitidez 0..2. */
	var sharpLevel = 1
		set(value) { field = value; interpolator?.sharpLevel = value }

	/** Quest Play: aclarado de sombras 0..3. */
	var shadowLevel = 1
		set(value) { field = value; interpolator?.shadowLevel = value }

	/** Quest Play: medir el color de la imagen para el fondo «luz ambiente» del modo cine. */
	var ambientLight = false
		set(value) { field = value; interpolator?.ambientEnabled = value }

	/** Quest Play: «Fluidez 60 fps (experimental)». Se fija antes de adjuntar la vista. */
	var frameGeneration = false
	private var interpolator: FrameInterpolator? = null

	/** Diagnóstico: guarda los próximos [frames] fotogramas (entrada y salida) en [dir]. false si no hay vídeo. */
	fun requestCapture(dir: java.io.File, frames: Int): Boolean
	{
		val fi = interpolator ?: return false
		fi.captureDir = dir
		fi.captureRemaining = frames
		return true
	}

	// ---- Quest Play: contador de fotogramas y latencia ----
	private var lastStatsAt = 0L
	private var lastDecoded = 0.0
	private var lastUnique = 0L
	private var lastGenerated = 0L
	private var lastPresented = 0L

	/** Texto del contador en pantalla (llamar ~2 veces por segundo). */
	fun overlayText(): String?
	{
		val s = session ?: return null
		val st = try { s.getStats() } catch(e: Throwable) { return null }
		val now = android.os.SystemClock.elapsedRealtime()
		val dt = if(lastStatsAt == 0L) 0.0 else (now - lastStatsAt) / 1000.0
		lastStatsAt = now
		val rtt = st[0]; val mbps = st[1]; val recv = st[2]; val lost = st[3]; val decoded = st[4]; val decodeMs = st[5]
		val decFps = if(dt > 0) (decoded - lastDecoded) / dt else 0.0
		lastDecoded = decoded

		val fi = interpolator
		val fpsLine: String
		var fgDelay = 0.0
		var gpu = 0.0
		if(fi != null && fi.interpolate)
		{
			val u = fi.totalUnique; val g = fi.totalGenerated; val p = fi.totalPresented
			val uFps = if(dt > 0) (u - lastUnique) / dt else 0.0
			val gFps = if(dt > 0) (g - lastGenerated) / dt else 0.0
			val pFps = if(dt > 0) (p - lastPresented) / dt else 0.0
			lastUnique = u; lastGenerated = g; lastPresented = p
			fgDelay = fi.addedDelayMs; gpu = fi.gpuMs
			fpsLine = "Juego %.0f fps → Pantalla %.0f fps  (%.0f generados)  · Fluidez ON".format(uFps, pFps, gFps)
		}
		else
			fpsLine = "Pantalla %.0f fps (sin generar)%s".format(decFps, if(fi != null) " · Fluidez OFF" else "")

		val loss = if(recv + lost > 0) lost * 100.0 / (recv + lost) else 0.0
		val total = rtt / 2 + decodeMs + fgDelay + gpu
		val hz = if(displayHz > 0f) " · pantalla %.0f Hz%s".format(displayHz, if(Math.round(displayHz) % 60 != 0) " (mejor 120 Hz)" else "") else ""
		return fpsLine + hz + "\n" +
			"Red: RTT %.0f ms · %.1f Mbps%s · pérdidas %.1f %%".format(rtt, mbps,
				st.getOrNull(6)?.takeIf { it > 0 }?.let { " (PS5 apunta a %.0f)".format(it) } ?: "", loss) + "\n" +
			"Decodificación %.1f ms%s".format(decodeMs, if(fgDelay > 0) " · Fluidez +%.0f ms (GPU %.1f ms)".format(fgDelay, gpu) else "") + "\n" +
			"Latencia de transmisión ≈ %.0f ms  (sin contar el juego ni la pantalla)".format(total) +
			(if(fi != null) "\nColor: " + arrayOf("natural", "vivo", "muy vivo")[fi.colorMode.coerceIn(0, 2)] +
				" · sombras " + com.metallic.chiaki.session.FrameInterpolator.SHADOW_LABEL[fi.shadowLevel.coerceIn(0, 4)] + " · nitidez " + arrayOf("no", "media", "alta")[fi.sharpLevel.coerceIn(0, 2)] +
				" · limpieza " + arrayOf("no", "suave", "fuerte")[fi.debandLevel.coerceIn(0, 2)] +
				(if(fi.rangeExpanded) " · rango corregido" else "") else "")
	}

	/** Activa/desactiva la interpolación en caliente; devuelve el nuevo estado (null si no hay interpolador). */
	fun toggleInterpolation(): Boolean?
	{
		val fi = interpolator ?: return null
		fi.interpolate = !fi.interpolate
		return fi.interpolate
	}

	init
	{
		input.controllerStateChangedCallback = {
			session?.setControllerState(it)
		}
	}

	// Quest Play: la consola se comprueba (y se despierta si está en reposo) una vez por sesión
	private var consoleChecked = false
	@Volatile private var wakeGeneration = 0

	private fun checkConsoleThenResume()
	{
		val generation = ++wakeGeneration
		_state.value = StreamStateWaking("Comprobando la consola…")
		Thread {
			val result = ConsoleWaker.ensureAwake(connectInfo,
				onStatus = { text -> if(generation == wakeGeneration) _state.postValue(StreamStateWaking(text)) },
				cancelled = { generation != wakeGeneration })
			android.os.Handler(android.os.Looper.getMainLooper()).post {
				if(generation != wakeGeneration) return@post
				when(result)
				{
					is ConsoleWaker.Result.Ready -> { consoleChecked = true; resume() }
					is ConsoleWaker.Result.Unreachable -> _state.value = StreamStateUnreachable(result.message)
				}
			}
		}.start()
	}

	fun shutdown()
	{
		wakeGeneration++
		session?.stop()
		session?.dispose()
		session = null
		_state.value = StreamStateIdle
		//surfaceTexture?.release()
	}

	fun pause()
	{
		shutdown()
	}

	fun resume()
	{
		if(session != null)
			return
		if(!consoleChecked)
		{
			checkConsoleThenResume()
			return
		}
		try
		{
			val session = Session(connectInfo, logManager.createNewFile().file.absolutePath, logVerbose)
			_state.value = StreamStateConnecting
			session.eventCallback = this::eventCallback
			session.start()
			val surface = surface
			if(surface != null)
				session.setSurface(surface)
			this.session = session
		}
		catch(e: CreateError)
		{
			_state.value = StreamStateCreateError(e)
		}
	}

	private fun eventCallback(event: Event)
	{
		when(event)
		{
			is ConnectedEvent -> _state.postValue(StreamStateConnected)
			is QuitEvent -> _state.postValue(
				StreamStateQuit(
					event.reason,
					event.reasonString
				)
			)
			is LoginPinRequestEvent ->
			{
				// Quest Play: enviar el PIN guardado una vez; si es incorrecto, pedirlo como siempre
				val pin = savedLoginPin
				if(!event.pinIncorrect && pin != null && !loginPinSent)
				{
					loginPinSent = true
					// No llamar a setLoginPin aquí: chiaki emite este evento con su candado interno cerrado
					// y setLoginPin intenta cerrarlo otra vez (bloqueo). Se envía desde el hilo principal.
					android.os.Handler(android.os.Looper.getMainLooper()).post { session?.setLoginPin(pin) }
				}
				else
					_state.postValue(StreamStateLoginPinRequest(event.pinIncorrect))
			}
			is RumbleEvent -> _rumbleState.postValue(event)
		}
	}

	fun attachToSurfaceView(surfaceView: SurfaceView)
	{
		surfaceView.holder.addCallback(object: SurfaceHolder.Callback {
			override fun surfaceCreated(holder: SurfaceHolder) { }

			override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int)
			{
				attachOutput(holder.surface, width, height)
				// Decir al sistema de las Quest que la imagen está en BT.709 (como el decodificador original)
				if(interpolator != null && android.os.Build.VERSION.SDK_INT >= 33) try
				{
					SurfaceControl.Transaction()
						.setDataSpace(surfaceView.surfaceControl, android.hardware.DataSpace.DATASPACE_BT709)
						.apply()
				}
				catch(e: Throwable) { Log.w("StreamSession", "setDataSpace", e) }
			}

			override fun surfaceDestroyed(holder: SurfaceHolder) = detachOutput()
		})
	}

	/**
	 * Quest Play: usa [output] como destino del vídeo (ventana 2D o pantalla del modo cine).
	 * Con la fluidez activada, el decodificador escribe en el interpolador y este pinta en [output].
	 */
	fun attachOutput(output: Surface, width: Int, height: Int, flipY: Boolean = false, sbs: Boolean = false)
	{
		var surface = output
		// En modo cine el vídeo pasa siempre por la GPU (hay que girarlo), aunque la fluidez esté desactivada
		// Con HDR también: el paso a SDR (mapeo de tonos) se hace en la GPU
		if(frameGeneration || flipY || connectInfo.videoProfile.codec == com.metallic.chiaki.lib.Codec.CODEC_H265_HDR)
		{
			val fi = interpolator
			if(fi != null && fi.output === output)
				fi.resize(width, height)
			else
			{
				fi?.release()
				interpolator = try
				{
					FrameInterpolator(output, width, height,
						connectInfo.videoProfile.width, connectInfo.videoProfile.height)
				}
				catch(e: Throwable)
				{
					Log.e("StreamSession", "Interpolación no disponible", e)
					null
				}
			}
			interpolator?.let {
				surface = it.inputSurface
				it.flipY = flipY
				it.sbs = sbs
				it.stereoLevel = stereoLevel
				it.screenWidthM = screenWidthM
				if(!frameGeneration) it.interpolate = false
				it.colorMode = colorMode
				it.shadowLevel = shadowLevel
				it.sharpLevel = sharpLevel
				it.debandLevel = debandLevel
				it.ambientEnabled = ambientLight
				// Pedir 60 fps exactos (en la ventana 2D el sistema puede ignorarlo)
				if(android.os.Build.VERSION.SDK_INT >= 30) try
				{
					output.setFrameRate(60f, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE)
				}
				catch(e: Throwable) { Log.w("StreamSession", "setFrameRate", e) }
			}
		}
		if(surface === this.surface)
			return
		this.surface = surface
		session?.setSurface(surface)
	}

	/**
	 * Quest Play: pasar a pintar en otra superficie sin parar el decodificador (cambio de resolución de la
	 * pantalla de cine en marcha). Devuelve false si no hay interpolador; [done] llega en el hilo de la GPU.
	 */
	fun retargetOutput(output: Surface, width: Int, height: Int, done: (Boolean) -> Unit): Boolean
	{
		val fi = interpolator ?: return false
		fi.retarget(output, width, height, done)
		return true
	}

	/** Quest Play: suelta el destino del vídeo (antes de destruir la superficie). */
	fun detachOutput()
	{
		surface = null
		session?.setSurface(null)
		interpolator?.release()
		interpolator = null
	}

	fun attachToTextureView(textureView: TextureView)
	{
		textureView.surfaceTextureListener = object: TextureView.SurfaceTextureListener {
			override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int)
			{
				if(surfaceTexture != null)
					return
				surfaceTexture = surface
				this@StreamSession.surface = Surface(surfaceTexture)
				session?.setSurface(Surface(surface))
			}

			override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean
			{
				// return false if we want to keep the surface texture
				return surfaceTexture == null
			}

			override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) { }
			override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
		}

		val surfaceTexture = surfaceTexture
		if(surfaceTexture != null)
			textureView.setSurfaceTexture(surfaceTexture)
	}

	fun setLoginPin(pin: String)
	{
		session?.setLoginPin(pin)
	}
}