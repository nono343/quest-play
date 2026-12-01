// Quest Play – color de la imagen del juego para el fondo «luz ambiente» del modo cine.
// Lo publica FrameInterpolator (hilo de GL) y lo lee CinemaBackground (hilo principal).
package com.metallic.chiaki.session

import android.os.SystemClock

object AmbientLight
{
	/** Color medio (ARGB) del tercio izquierdo, el centro y el tercio derecho de la imagen. */
	@Volatile var left = 0xFF000000.toInt(); private set
	@Volatile var center = 0xFF000000.toInt(); private set
	@Volatile var right = 0xFF000000.toInt(); private set
	/** Momento de la última medida (0 = nunca). */
	@Volatile var updatedAt = 0L; private set

	fun publish(left: Int, center: Int, right: Int)
	{
		this.left = left; this.center = center; this.right = right
		updatedAt = SystemClock.elapsedRealtime()
	}

	fun reset() { left = 0xFF000000.toInt(); center = left; right = left; updatedAt = 0L }
}
