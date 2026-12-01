// Quest Play – prueba de la cadena de vídeo sin consola (solo desde el PC con adb):
// imagen de prueba → fluidez → FSR (EASU + RCAS) → píxeles de salida en el registro (etiqueta FsrTest).
package com.metallic.chiaki.cinema

import android.graphics.Color
import android.graphics.Paint
import com.metallic.chiaki.cinema.CinemaActivity.Companion.CINEMA_H
import com.metallic.chiaki.cinema.CinemaActivity.Companion.CINEMA_W

object FsrSelfTest
{
	/** Ancho de salida para dumpPan (1920 nativo, 2880 = ×1,5, 3840 = ×2). */
	var testOutW = 1920
	/** Pinta una imagen de prueba animada durante [seconds] en [output] (p. ej. la pantalla de cine). */
	fun feed(output: android.view.Surface, seconds: Int)
	{
		Thread {
			val fi = try { com.metallic.chiaki.session.FrameInterpolator(output, CINEMA_W, CINEMA_H, 1920, 1080) }
			catch(e: Throwable) { android.util.Log.e("FsrTest", "el interpolador no arranca", e); return@Thread }
			fi.flipY = true
			try
			{
				val p = Paint().apply { color = Color.rgb(230, 180, 40); textSize = 120f }
				for(i in 0 until seconds * 30)
				{
					val c = fi.inputSurface.lockHardwareCanvas()
					c.drawColor(Color.rgb(30, 60, 90))
					c.drawRect(200f + (i % 60) * 20f, 300f, 700f + (i % 60) * 20f, 800f, p)
					c.drawText("Quest Play · prueba", 300f, 200f, p)
					fi.inputSurface.unlockCanvasAndPost(c)
					Thread.sleep(33)
				}
			}
			catch(e: Throwable) { android.util.Log.e("FsrTest", "fallo", e) }
			finally { fi.release() }
		}.start()
	}

	/** HDR: parches con códigos PQ (como los manda la PS5 en HDR10) → mapeo de tonos → valores en el registro. */
	fun dumpHdr(context: android.content.Context)
	{
		Thread {
			val tag = "FsrTest"
			val reader = android.media.ImageReader.newInstance(CINEMA_W, CINEMA_H, android.graphics.PixelFormat.RGBA_8888, 3)
			reader.setOnImageAvailableListener({ r -> r.acquireLatestImage()?.close() }, android.os.Handler(android.os.Looper.getMainLooper()))
			val fi = try { com.metallic.chiaki.session.FrameInterpolator(reader.surface, CINEMA_W, CINEMA_H, 1920, 1080) }
			catch(e: Throwable) { android.util.Log.e(tag, "el interpolador no arranca", e); return@Thread }
			fi.interpolate = false; fi.forceHdr = 1
			fi.shadowLevel = 0; fi.colorMode = 0; fi.sharpLevel = 0; fi.debandLevel = 0
			val dir = java.io.File(context.filesDir, "hdr_test").apply { deleteRecursively(); mkdirs() }
			// código PQ de unos nits (curva ST 2084 inversa)
			fun pq(nits: Double): Int
			{
				val y = Math.pow(nits / 10000.0, 0.1593017578125)
				return (Math.pow((0.8359375 + 18.8515625 * y) / (1 + 18.6875 * y), 78.84375) * 255).toInt()
			}
			val patches = listOf(0.0, 5.0, 50.0, 100.0, 203.0, 400.0, 1000.0, 4000.0)
			try
			{
				for(i in 0 until 20)
				{
					val c = fi.inputSurface.lockHardwareCanvas()
					c.drawColor(Color.BLACK)
					patches.forEachIndexed { k, n ->
						val v = pq(n)
						c.drawRect(k * 240f, 0f, k * 240f + 240f, 540f, Paint().apply { color = Color.rgb(v, v, v) })
					}
					// rojo saturado a 1000 nits para ver que conserva el tono
					c.drawRect(0f, 540f, 960f, 1080f, Paint().apply { color = Color.rgb(pq(1000.0), pq(20.0), pq(20.0)) })
					fi.inputSurface.unlockCanvasAndPost(c)
					if(i == 12) { fi.captureDir = dir; fi.captureRemaining = 1 }
					Thread.sleep(33)
				}
				Thread.sleep(800)
				val out = dir.listFiles()?.firstOrNull { it.name.endsWith("salida.png") }
				val bmp = out?.let { android.graphics.BitmapFactory.decodeFile(it.path) }
				if(bmp == null) android.util.Log.e(tag, "hdr_test: sin captura")
				else
				{
					// la captura sale en orden de OpenGL: la fila de arriba de la imagen está abajo
					val yTop = bmp.height - 270
					patches.forEachIndexed { k, n ->
						val p = bmp.getPixel(k * 240 + 120, yTop)
						android.util.Log.i(tag, "hdr_test %6.0f nits (PQ %3d) → %3d".format(n, pq(n), Color.red(p)))
					}
					val r = bmp.getPixel(480, bmp.height - 810)
					android.util.Log.i(tag, "hdr_test rojo 1000 nits → %d,%d,%d".format(Color.red(r), Color.green(r), Color.blue(r)))
				}
			}
			catch(e: Throwable) { android.util.Log.e(tag, "fallo", e) }
			finally { fi.release() }
		}.start()
	}

	/** 3D: escena sintética (cielo, montañas, suelo, objeto cercano) → salida lado a lado → PNG en files/stereo_test */
	fun dumpStereo(context: android.content.Context, level: Int, eyeW: Int = CINEMA_W, eyeH: Int = CINEMA_H, retarget: Boolean = false)
	{
		Thread {
			val tag = "FsrTest"
			val reader = android.media.ImageReader.newInstance(eyeW * 2, eyeH, android.graphics.PixelFormat.RGBA_8888, 3)
			reader.setOnImageAvailableListener({ r -> r.acquireLatestImage()?.close() }, android.os.Handler(android.os.Looper.getMainLooper()))
			// con «retarget» empieza pintando a 1080p en otra superficie y cambia a la de [eyeW] en marcha
			val first = if(retarget) android.media.ImageReader.newInstance(CINEMA_W * 2, CINEMA_H, android.graphics.PixelFormat.RGBA_8888, 3).apply {
				setOnImageAvailableListener({ r -> r.acquireLatestImage()?.close() }, android.os.Handler(android.os.Looper.getMainLooper())) } else null
			val fi = try {
				if(first != null) com.metallic.chiaki.session.FrameInterpolator(first.surface, CINEMA_W * 2, CINEMA_H, 1920, 1080)
				else com.metallic.chiaki.session.FrameInterpolator(reader.surface, eyeW * 2, eyeH, 1920, 1080) }
			catch(e: Throwable) { android.util.Log.e(tag, "el interpolador no arranca", e); return@Thread }
			if(first != null) android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
				fi.retarget(reader.surface, eyeW * 2, eyeH) { ok -> android.util.Log.i(tag, "stereo_test: retarget a ${eyeW}x$eyeH " + if(ok) "bien" else "FALLO") }
			}, 300)
			fi.measureGpu = true
			fi.flipY = true; fi.sbs = true; fi.stereoLevel = level; fi.interpolate = false; fi.screenWidthM = 4.6f
			val dir = java.io.File(context.filesDir, "stereo_test").apply { deleteRecursively(); mkdirs() }
			try
			{
				for(i in 0 until 40)
				{
					val c = fi.inputSurface.lockHardwareCanvas()
					val w = 1920f; val h = 1080f
					// cielo degradado, montañas lejanas, suelo con rejilla, poste cercano con texto
					c.drawPaint(Paint().apply { shader = android.graphics.LinearGradient(0f, 0f, 0f, h * 0.55f,
						Color.rgb(90, 150, 230), Color.rgb(200, 220, 240), android.graphics.Shader.TileMode.CLAMP) })
					val hills = android.graphics.Path().apply { moveTo(0f, h * 0.55f); lineTo(300f, h * 0.35f); lineTo(700f, h * 0.5f)
						lineTo(1100f, h * 0.3f); lineTo(1500f, h * 0.48f); lineTo(w, h * 0.38f); lineTo(w, h * 0.6f); lineTo(0f, h * 0.6f); close() }
					c.drawPath(hills, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(110, 130, 150) })
					c.drawRect(0f, h * 0.58f, w, h, Paint().apply { color = Color.rgb(70, 120, 50) })
					val grid = Paint().apply { color = Color.rgb(40, 80, 30); strokeWidth = 3f }
					for(k in 0..20) c.drawLine(w / 2 + (k - 10) * 30f, h * 0.58f, w / 2 + (k - 10) * 260f, h, grid)
					c.drawRect(820f, 380f, 1100f, 1000f, Paint().apply { color = Color.rgb(220, 60, 40) })
					c.drawText("CERCA", 840f, 560f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 70f })
					fi.inputSurface.unlockCanvasAndPost(c)
					if(i == 30) { fi.captureDir = dir; fi.captureRemaining = 1 }
					Thread.sleep(33)
				}
				Thread.sleep(800)
				android.util.Log.i(tag, "stereo_test ${eyeW}x$eyeH por ojo, 3D $level: %.2f ms de GPU por fotograma".format(fi.avgPresentMs))
				android.util.Log.i(tag, "stereo_test listo en $dir")
			}
			catch(e: Throwable) { android.util.Log.e(tag, "fallo", e) }
			finally { fi.release() }
		}.start()
	}

	/** Imagen de detalle (degradados, líneas finas, texto) → procesado completo → PNG de entrada y salida en files/. */
	fun dump(context: android.content.Context, sharp: Int, deband: Int, shadow: Int, pan: Int = 0, deblock: Boolean = true)
	{
		if(pan > 0) { dumpPan(context, sharp, deband, shadow, pan); return }
		Thread {
			val tag = "FsrTest"
			val reader = android.media.ImageReader.newInstance(CINEMA_W, CINEMA_H, android.graphics.PixelFormat.RGBA_8888, 3)
			val fi = try { com.metallic.chiaki.session.FrameInterpolator(reader.surface, CINEMA_W, CINEMA_H, 1920, 1080) }
			catch(e: Throwable) { android.util.Log.e(tag, "el interpolador no arranca", e); return@Thread }
			fi.flipY = false
			fi.interpolate = false
			fi.sharpLevel = sharp; fi.debandLevel = deband; fi.shadowLevel = shadow; fi.deblockEnabled = deblock
			val src = android.graphics.Bitmap.createBitmap(1920, 1080, android.graphics.Bitmap.Config.ARGB_8888)
			run {
				val c = android.graphics.Canvas(src)
				val p = Paint()
				p.shader = android.graphics.LinearGradient(0f, 0f, 1920f, 0f, Color.rgb(20, 30, 50), Color.rgb(200, 170, 120), android.graphics.Shader.TileMode.CLAMP)
				c.drawRect(0f, 0f, 1920f, 1080f, p); p.shader = null
				p.isAntiAlias = true; p.color = Color.WHITE; p.strokeWidth = 1.5f
				for(k in 0 until 40) c.drawLine(100f + k * 22f, 500f, 400f + k * 22f, 1000f, p)
				p.color = Color.rgb(240, 200, 60); p.textSize = 48f
				c.drawText("Quest Play nitidez 1234567890 ABCDEFG", 1000f, 600f, p)
				p.textSize = 22f; c.drawText("texto pequeño para comprobar el detalle fino", 1000f, 680f, p)
				p.style = Paint.Style.STROKE; p.strokeWidth = 3f
				c.drawCircle(1500f, 300f, 180f, p)
			}
			// Simular compresión fuerte (bloques, franjas, ruido alrededor de los bordes)
			val jpg = java.io.ByteArrayOutputStream().also { src.compress(android.graphics.Bitmap.CompressFormat.JPEG, 12, it) }.toByteArray()
			val comp = android.graphics.BitmapFactory.decodeByteArray(jpg, 0, jpg.size)
			android.graphics.Canvas(src).drawBitmap(comp, 0f, 0f, null)
			try
			{
				for(i in 0 until 20)
				{
					val c = fi.inputSurface.lockHardwareCanvas()
					c.drawBitmap(src, 0f, 0f, null)
					fi.inputSurface.unlockCanvasAndPost(c)
					Thread.sleep(33)
				}
				Thread.sleep(300)
				val img = reader.acquireLatestImage()
				if(img == null) { android.util.Log.e(tag, "no ha salido ninguna imagen"); return@Thread }
				val plane = img.planes[0]
				val out = android.graphics.Bitmap.createBitmap(plane.rowStride / plane.pixelStride, img.height, android.graphics.Bitmap.Config.ARGB_8888)
				out.copyPixelsFromBuffer(plane.buffer)
				img.close()
				val name = "dump_s${sharp}_d${deband}_h$shadow" + if(deblock) "" else "_sinbloques"
				java.io.File(context.filesDir, "$name.png").outputStream().use { android.graphics.Bitmap.createBitmap(out, 0, 0, CINEMA_W, CINEMA_H).compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
				java.io.File(context.filesDir, "dump_in.png").outputStream().use { src.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
				android.util.Log.i(tag, "guardado $name.png")
			}
			catch(e: Throwable) { android.util.Log.e(tag, "fallo", e) }
			finally { fi.release() }
		}.start()
	}

	/** Textura detallada desplazándose [pan] px por fotograma a 30 fps con fluidez: guarda 6 salidas seguidas. */
	private fun dumpPan(context: android.content.Context, sharp: Int, deband: Int, shadow: Int, pan: Int)
	{
		Thread {
			val tag = "FsrTest"
			val ow = testOutW; val oh = ow * 9 / 16
			val reader = android.media.ImageReader.newInstance(ow, oh, android.graphics.PixelFormat.RGBA_8888, 8)
			val fi = try { com.metallic.chiaki.session.FrameInterpolator(reader.surface, ow, oh, 1920, 1080) }
			catch(e: Throwable) { android.util.Log.e(tag, "el interpolador no arranca", e); return@Thread }
			fi.flipY = false
			fi.interpolate = true; fi.debugFlow = true
			fi.sharpLevel = sharp; fi.debandLevel = deband; fi.shadowLevel = shadow
			// textura tipo «juego» SIN repeticiones (para no engañar a la búsqueda de movimiento):
			// ruido fino + cientos de rectángulos y círculos de tamaños, posiciones y colores aleatorios.
			// Ancha de sobra para desplazamientos de hasta ~250 px por fotograma.
			val texW = 1920 + 24 * pan + 64
			val tex = android.graphics.Bitmap.createBitmap(texW, 1080, android.graphics.Bitmap.Config.ARGB_8888)
			run {
				val rnd = java.util.Random(7)
				val px = IntArray(texW * 1080)
				for(i in px.indices) { val v = 90 + rnd.nextInt(30); px[i] = Color.rgb(v, (v * 0.85).toInt(), (v * 0.7).toInt()) }
				tex.setPixels(px, 0, texW, 0, 0, texW, 1080)
				val c = android.graphics.Canvas(tex); val p = Paint().apply { isAntiAlias = true }
				repeat(texW / 4) {
					p.color = Color.rgb(rnd.nextInt(256), rnd.nextInt(256), rnd.nextInt(256))
					val x = rnd.nextFloat() * texW; val y = rnd.nextFloat() * 1080f
					val s = 6f + rnd.nextFloat() * 90f
					if(rnd.nextBoolean()) c.drawRect(x, y, x + s * (0.3f + rnd.nextFloat() * 2f), y + s, p) else c.drawCircle(x, y, s / 2, p)
				}
			}
			val imgs = ArrayList<android.media.Image>()
			reader.setOnImageAvailableListener({ r -> r.acquireNextImage()?.let { synchronized(imgs) { imgs.add(it); while(imgs.size > 3) imgs.removeAt(0).close() } } },
				android.os.Handler(android.os.HandlerThread("dump").apply { start() }.looper))
			try
			{
				val snap = ArrayList<android.media.Image>()
				for(i in 0 until 24)
				{
					val c = fi.inputSurface.lockHardwareCanvas()
					c.drawBitmap(tex, -(i * pan).toFloat(), 0f, null)
					fi.inputSurface.unlockCanvasAndPost(c)
					Thread.sleep(33)
					// Capturar EN pleno movimiento: las 4 últimas salidas (reales y generadas)
					if(i == 18) synchronized(imgs) { snap.addAll(imgs); imgs.clear() }
				}
				Thread.sleep(300)
				synchronized(imgs) {
					android.util.Log.i(tag, "salidas capturadas en movimiento: ${snap.size}")
					snap.forEachIndexed { k, img ->
						val plane = img.planes[0]
						val out = android.graphics.Bitmap.createBitmap(plane.rowStride / plane.pixelStride, img.height, android.graphics.Bitmap.Config.ARGB_8888)
						out.copyPixelsFromBuffer(plane.buffer)
						java.io.File(context.filesDir, "pan_$k.png").outputStream().use {
							android.graphics.Bitmap.createBitmap(out, 0, 0, ow, oh).compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
					}
					imgs.forEach { it.close() }; snap.forEach { it.close() }
				}
				android.util.Log.i(tag, "guardado pan (fluidez: ${fi.totalGenerated} generados, ${fi.totalRejected} descartados, de ${fi.totalPresented})")
			}
			catch(e: Throwable) { android.util.Log.e(tag, "fallo", e) }
			finally { fi.release() }
		}.start()
	}

	fun run(interpolate: Boolean)
	{
		Thread {
			val tag = "FsrTest"
			val reader = android.media.ImageReader.newInstance(CINEMA_W, CINEMA_H, android.graphics.PixelFormat.RGBA_8888, 3)
			val fi = try { com.metallic.chiaki.session.FrameInterpolator(reader.surface, CINEMA_W, CINEMA_H, 1920, 1080) }
			catch(e: Throwable) { android.util.Log.e(tag, "el interpolador no arranca", e); return@Thread }
			fi.flipY = true
			fi.interpolate = interpolate
			try
			{
				for(i in 0 until 40)
				{
					val c = fi.inputSurface.lockHardwareCanvas()
					c.drawColor(Color.rgb(30, 60, 90))
					val p = Paint().apply { color = Color.rgb(230, 180, 40) }
					c.drawRect(200f + i * 20f, 300f, 700f + i * 20f, 800f, p)
					fi.inputSurface.unlockCanvasAndPost(c)
					Thread.sleep(33)
				}
				Thread.sleep(300)
				val img = reader.acquireLatestImage()
				if(img == null) android.util.Log.e(tag, "no ha salido ninguna imagen")
				else
				{
					val plane = img.planes[0]
					val buf = plane.buffer
					fun px(x: Int, y: Int): String
					{
						val o = y * plane.rowStride + x * plane.pixelStride
						return "(%d,%d,%d)".format(buf.get(o).toInt() and 255, buf.get(o + 1).toInt() and 255, buf.get(o + 2).toInt() and 255)
					}
					android.util.Log.i(tag, "salida ${img.width}x${img.height} interpolar=$interpolate centro=${px(img.width / 2, img.height / 2)} " +
						"esquina=${px(20, 20)} rect=${px((500 * 1.5).toInt(), (img.height - 550 * 1.5).toInt())}")
					img.close()
				}
			}
			catch(e: Throwable) { android.util.Log.e(tag, "fallo", e) }
			finally { fi.release() }
		}.start()
	}

}
