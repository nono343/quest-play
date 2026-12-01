// Quest Play – estilo común del rediseño «B+»: fuentes de cada marca, fondos y marcado de lo que apunta el mando.
package com.metallic.chiaki.common

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Build
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View

object QpStyle {
	// Colores PlayStation
	val PS_TOP = Color.rgb(10, 61, 143)
	val PS_BOTTOM = Color.rgb(2, 20, 56)
	val PS_GLOW = Color.argb(115, 90, 160, 255)
	val PS_LIGHT = Color.rgb(90, 160, 255)
	val PS_INK = Color.rgb(2, 26, 69)

	// Colores Xbox
	val XB_TOP = Color.rgb(15, 42, 16)
	val XB_BOTTOM = Color.rgb(5, 6, 5)
	val XB_GLOW = Color.argb(97, 59, 210, 61)
	val XB_GREEN = Color.rgb(59, 210, 61)

	class Fonts(val light: Typeface, val regular: Typeface, val strong: Typeface)

	private var psFonts: Fonts? = null
	private var xbFonts: Fonts? = null

	private fun font(c: Context, path: String, weight: Int? = null): Typeface = try {
		if (weight != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
			Typeface.Builder(c.assets, path).setFontVariationSettings("'wght' $weight").build()
		else Typeface.createFromAsset(c.assets, path)
	} catch (e: Exception) { Typeface.DEFAULT }

	/** Letra tipo PlayStation: Source Sans 3 (fina, normal, seminegrita). */
	fun ps(c: Context) = psFonts ?: Fonts(
		font(c, "fonts/SourceSans3-VF.ttf", 300), font(c, "fonts/SourceSans3-VF.ttf", 400), font(c, "fonts/SourceSans3-VF.ttf", 600)
	).also { psFonts = it }

	/** Letra tipo Xbox: Selawik (Segoe libre). */
	fun xb(c: Context) = xbFonts ?: Fonts(
		font(c, "fonts/Selawik-Regular.ttf"), font(c, "fonts/Selawik-Semibold.ttf"), font(c, "fonts/Selawik-Bold.ttf")
	).also { xbFonts = it }

	fun dp(c: Context, v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), c.resources.displayMetrics)

	/** Fondo de pantalla: degradado diagonal más un brillo radial. */
	fun screenBackground(c: Context, top: Int, bottom: Int, glow: Int, cx: Float = 0.74f, cy: Float = 0.42f): Drawable {
		val base = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(top, bottom))
		val light = GradientDrawable().apply {
			gradientType = GradientDrawable.RADIAL_GRADIENT
			colors = intArrayOf(glow, Color.TRANSPARENT)
			gradientRadius = dp(c, 520)
			setGradientCenter(cx, cy)
		}
		return LayerDrawable(arrayOf(base, light))
	}

	fun ps5Background(c: Context) = screenBackground(c, PS_TOP, PS_BOTTOM, PS_GLOW)

	private fun shape(c: Context, radiusDp: Int, fill: Int, strokeDp: Int = 0, stroke: Int = Color.WHITE) = GradientDrawable().apply {
		cornerRadius = dp(c, radiusDp)
		setColor(fill)
		if (strokeDp > 0) setStroke(dp(c, strokeDp).toInt(), stroke)
	}

	/**
	 * Fondo que marca con borde blanco lo que tiene el foco (cruceta) o lo que señala el puntero de los mandos (hover),
	 * y se aclara al pulsar.
	 */
	fun selectable(c: Context, radiusDp: Int, fill: Int, active: Int = Color.argb(64, 255, 255, 255)): Drawable =
		StateListDrawable().apply {
			addState(intArrayOf(android.R.attr.state_pressed), shape(c, radiusDp, Color.argb(96, 255, 255, 255), 3))
			addState(intArrayOf(android.R.attr.state_hovered), shape(c, radiusDp, active, 3))
			addState(intArrayOf(android.R.attr.state_focused), shape(c, radiusDp, active, 3))
			addState(intArrayOf(), shape(c, radiusDp, fill))
		}

	/** Botón de acción: relleno propio y borde blanco grueso al apuntarlo o enfocarlo. */
	fun button(c: Context, radiusDp: Int, fill: Int, pressedFill: Int): Drawable =
		StateListDrawable().apply {
			addState(intArrayOf(android.R.attr.state_pressed), shape(c, radiusDp, pressedFill, 3))
			addState(intArrayOf(android.R.attr.state_hovered), shape(c, radiusDp, fill, 4))
			addState(intArrayOf(android.R.attr.state_focused), shape(c, radiusDp, fill, 4))
			addState(intArrayOf(), shape(c, radiusDp, fill))
		}

	/**
	 * Hace que una vista reaccione al puntero y a la cruceta. No cambia de tamaño ni se mueve
	 * (eso la sacaba de su contenedor y se cortaba): el marcado es el borde blanco y el fondo más claro
	 * de [selectable] / [button]. [onPointed] se llama cuando el puntero entra o la vista gana el foco.
	 */
	@Suppress("UNUSED_PARAMETER")
	fun pointable(v: View, lift: Boolean = false, scale: Float = 1f, onPointed: (() -> Unit)? = null) {
		v.isClickable = true
		v.isFocusable = true
		v.setOnHoverListener { view, e ->
			when (e.actionMasked) {
				MotionEvent.ACTION_HOVER_ENTER -> { view.isHovered = true; onPointed?.invoke() }
				MotionEvent.ACTION_HOVER_EXIT -> view.isHovered = false
			}
			false
		}
		val previous = v.onFocusChangeListener
		v.setOnFocusChangeListener { view, has ->
			previous?.onFocusChange(view, has)
			if (has) onPointed?.invoke()
		}
	}
}
