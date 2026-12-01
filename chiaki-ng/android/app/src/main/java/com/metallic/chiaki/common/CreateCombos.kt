// Quest Play – atajos con Create (Share en DualShock, Vista en el mando de Xbox) como modificador.
// Mientras se mantiene Create, las teclas de [actions] ejecutan su acción y NO llegan al juego.
// Create pulsado solo se envía al juego al soltarlo (pulsación normal).
package com.metallic.chiaki.common

import android.view.KeyEvent
import android.view.MotionEvent
import kotlin.math.abs

class CreateCombos(
	private val forwardKey: (KeyEvent) -> Boolean,
	private val forwardMotion: (MotionEvent) -> Boolean,
	private val actions: Map<Int, () -> Unit>,
)
{
	private var createHeld = false
	private var comboUsed = false
	private var createDown: KeyEvent? = null
	private var hatActive = false

	/** true si el evento se ha consumido (enviado al juego o usado como atajo). */
	fun dispatchKey(event: KeyEvent): Boolean
	{
		if(event.keyCode == KeyEvent.KEYCODE_BUTTON_SELECT)
		{
			if(event.action == KeyEvent.ACTION_DOWN)
			{
				if(event.repeatCount == 0) { createHeld = true; comboUsed = false; createDown = KeyEvent(event) }
				return true
			}
			if(event.action == KeyEvent.ACTION_UP)
			{
				createHeld = false
				val down = createDown
				createDown = null
				if(!comboUsed && down != null) { forwardKey(down); forwardKey(event) }
				return true
			}
		}
		if(createHeld)
		{
			actions[event.keyCode]?.let { action ->
				if(event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) { comboUsed = true; action() }
				return true
			}
		}
		return forwardKey(event)
	}

	/** La cruceta suele llegar como eje (HAT): se traduce a las teclas DPAD de [actions]. */
	fun dispatchMotion(event: MotionEvent): Boolean
	{
		val hatY = event.getAxisValue(MotionEvent.AXIS_HAT_Y)
		val hatX = event.getAxisValue(MotionEvent.AXIS_HAT_X)
		if(createHeld && !hatActive && (abs(hatY) > 0.5f || abs(hatX) > 0.5f))
		{
			hatActive = true
			val key = when
			{
				hatY < -0.5f -> KeyEvent.KEYCODE_DPAD_UP
				hatY > 0.5f -> KeyEvent.KEYCODE_DPAD_DOWN
				hatX < -0.5f -> KeyEvent.KEYCODE_DPAD_LEFT
				else -> KeyEvent.KEYCODE_DPAD_RIGHT
			}
			actions[key]?.let { comboUsed = true; it() }
			return true
		}
		if(hatActive)
		{
			if(abs(hatY) < 0.5f && abs(hatX) < 0.5f) hatActive = false
			return true   // esa cruceta no llega al juego
		}
		return forwardMotion(event)
	}
}
