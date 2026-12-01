// Quest Play – vibración del juego en el mando Bluetooth (DualSense, DualShock 4, Xbox).
// El chiaki-ng original vibraba el «teléfono», que en las Quest no existe. Aquí se usa el vibrador del
// propio mando conectado (API 31+). Los mandos Touch vibran aparte, por OpenXR (cinema-xr.c).
package com.metallic.chiaki.session

import android.os.Build
import android.os.CombinedVibration
import android.os.VibrationEffect
import android.view.InputDevice

object GamepadRumble
{
	private const val META_VENDOR = 0x2833

	/** @param left motor fuerte 0..255 · @param right motor suave 0..255 */
	fun set(left: Int, right: Int)
	{
		if(Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
		for(id in InputDevice.getDeviceIds())
		{
			val d = InputDevice.getDevice(id) ?: continue
			if(d.isVirtual || d.vendorId == META_VENDOR) continue
			if(d.sources and InputDevice.SOURCE_GAMEPAD != InputDevice.SOURCE_GAMEPAD) continue
			val vm = d.vibratorManager
			val ids = vm.vibratorIds
			if(ids.isEmpty()) continue
			try
			{
				if(left <= 0 && right <= 0) { vm.cancel(); continue }
				// 1 s y se renueva con cada cambio que mande la consola (que manda 0 al parar)
				fun effect(a: Int) = VibrationEffect.createOneShot(1000, a.coerceIn(1, 255))
				val v = if(ids.size >= 2)
				{
					val c = CombinedVibration.startParallel()
					if(left > 0) c.addVibrator(ids[0], effect(left))
					if(right > 0) c.addVibrator(ids[1], effect(right))
					c.combine()
				}
				else CombinedVibration.createParallel(effect(maxOf(left, right)))
				vm.vibrate(v)
				android.util.Log.i("QuestPlay", "vibración ${d.name}: $left/$right en ${ids.size} motores")
			}
			catch(e: Throwable) { android.util.Log.w("QuestPlay", "vibración del mando", e) }
		}
	}
}
