// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki.common

import android.content.Context
import android.content.SharedPreferences
import androidx.annotation.StringRes
import androidx.preference.PreferenceManager
import com.metallic.chiaki.R
import com.metallic.chiaki.cinema.CinemaBackground
import com.metallic.chiaki.lib.Codec
import com.metallic.chiaki.lib.ConnectVideoProfile
import com.metallic.chiaki.lib.VideoFPSPreset
import com.metallic.chiaki.lib.VideoResolutionPreset
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.max
import kotlin.math.min

class Preferences(context: Context)
{
	enum class Resolution(val value: String, @StringRes val title: Int, val preset: VideoResolutionPreset)
	{
		RES_360P("360p", R.string.preferences_resolution_title_360p, VideoResolutionPreset.RES_360P),
		RES_540P("540p", R.string.preferences_resolution_title_540p, VideoResolutionPreset.RES_540P),
		RES_720P("720p", R.string.preferences_resolution_title_720p, VideoResolutionPreset.RES_720P),
		RES_1080P("1080p", R.string.preferences_resolution_title_1080p, VideoResolutionPreset.RES_1080P),
	}

	enum class FPS(val value: String, @StringRes val title: Int, val preset: VideoFPSPreset)
	{
		FPS_30("30", R.string.preferences_fps_title_30, VideoFPSPreset.FPS_30),
		FPS_60("60", R.string.preferences_fps_title_60, VideoFPSPreset.FPS_60)
	}

	enum class Codec(val value: String, @StringRes val title: Int, val codec: com.metallic.chiaki.lib.Codec)
	{
		CODEC_H264("h264", R.string.preferences_codec_title_h264, com.metallic.chiaki.lib.Codec.CODEC_H264),
		CODEC_H265("h265", R.string.preferences_codec_title_h265, com.metallic.chiaki.lib.Codec.CODEC_H265),
		CODEC_H265_HDR("h265_hdr", R.string.preferences_codec_title_h265_hdr, com.metallic.chiaki.lib.Codec.CODEC_H265_HDR)
	}

	companion object
	{
		val resolutionDefault = Resolution.RES_1080P   // Quest Play: 1080p por defecto
		val resolutionAll = Resolution.values()
		val fpsDefault = FPS.FPS_60
		val fpsAll = FPS.values()
		val codecDefault = Codec.CODEC_H265
		val codecAll = Codec.values()
		const val BITRATE_MIN = 2000
		const val BITRATE_MAX = 50000   // kbps; Quest Play: valor por defecto a 1080p (el preset de chiaki da 15000)
	}

	private val sharedPreferences = PreferenceManager.getDefaultSharedPreferences(context)
	private val sharedPreferenceChangeListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
		when(key)
		{
			resolutionKey -> _bitrateAutoFlow.value = bitrateAuto
		}
	}.also { sharedPreferences.registerOnSharedPreferenceChangeListener(it) }

	private val resources = context.resources

	val discoveryEnabledKey get() = resources.getString(R.string.preferences_discovery_enabled_key)
	var discoveryEnabled
		get() = sharedPreferences.getBoolean(discoveryEnabledKey, true)
		set(value) { sharedPreferences.edit().putBoolean(discoveryEnabledKey, value).apply() }

	val onScreenControlsEnabledKey get() = resources.getString(R.string.preferences_on_screen_controls_enabled_key)
	var onScreenControlsEnabled
		get() = sharedPreferences.getBoolean(onScreenControlsEnabledKey, false)   // Quest Play: sin botones táctiles (se usa un mando)
		set(value) { sharedPreferences.edit().putBoolean(onScreenControlsEnabledKey, value).apply() }

	// Quest Play
	val loginPinKey get() = resources.getString(R.string.preferences_login_pin_key)
	/** PIN de inicio de sesión del usuario de la PS5 (4 dígitos) o null. */
	var loginPin: String?
		get() = sharedPreferences.getString(loginPinKey, null)?.takeIf { it.length == 4 && it.all(Char::isDigit) }
		set(value) { sharedPreferences.edit().putString(loginPinKey, value?.trim()?.takeIf { it.length == 4 && it.all(Char::isDigit) }).apply() }
	val cinemaModeKey get() = resources.getString(R.string.preferences_cinema_mode_key)
	var cinemaMode
		get() = sharedPreferences.getBoolean(cinemaModeKey, true)
		set(value) { sharedPreferences.edit().putBoolean(cinemaModeKey, value).apply() }
	var cinemaHudMode
		get() = sharedPreferences.getInt("quest_cinema_hud_mode", 0)
		set(value) { sharedPreferences.edit().putInt("quest_cinema_hud_mode", value).apply() }
	var cinemaSize
		get() = sharedPreferences.getInt("quest_cinema_size", 2)
		set(value) { sharedPreferences.edit().putInt("quest_cinema_size", value).apply() }
	/** Distancia de la pantalla de cine: 0 cerca (1:1) … 3 muy lejos. Se guarda como texto para la lista de Ajustes. */
	var cinemaDistance
		get() = sharedPreferences.getString("quest_cinema_distance", "0")?.toIntOrNull()?.coerceIn(0, 3) ?: 0
		set(value) { sharedPreferences.edit().putString("quest_cinema_distance", value.coerceIn(0, 3).toString()).apply() }
	/** Forma de la pantalla de cine: 0 curva, 1 suave, 2 plana. Texto para la lista de Ajustes. */
	var cinemaCurve
		get() = sharedPreferences.getString("quest_cinema_curve", "0")?.toIntOrNull()?.coerceIn(0, 2) ?: 0
		set(value) { sharedPreferences.edit().putString("quest_cinema_curve", value.coerceIn(0, 2).toString()).apply() }
	/** Fondo del modo cine (ver CinemaBackground.STYLES). Texto para la lista de Ajustes. */
	var cinemaBackground
		get() = sharedPreferences.getString("quest_cinema_background", "0")?.toIntOrNull()?.coerceIn(0, CinemaBackground.COUNT - 1) ?: 0
		set(value) { sharedPreferences.edit().putString("quest_cinema_background", value.coerceIn(0, CinemaBackground.COUNT - 1).toString()).apply() }
	var debandLevel
		get() = sharedPreferences.getInt("quest_deband_level", 1)
		set(value) { sharedPreferences.edit().putInt("quest_deband_level", value).apply() }
	var sharpLevel
		get() = sharedPreferences.getInt("quest_sharp_level", 1)
		set(value) { sharedPreferences.edit().putInt("quest_sharp_level", value).apply() }
	var shadowLevel
		get() = sharedPreferences.getInt("quest_shadow_level", 1)
		set(value) { sharedPreferences.edit().putInt("quest_shadow_level", value).apply() }
	/** 3D simulado en modo cine: 0 no, 1 suave, 2 intenso. */
	var stereoLevel
		get() = sharedPreferences.getString("quest_stereo_3d", "0")?.toIntOrNull()?.coerceIn(0, 2) ?: 0
		set(value) { sharedPreferences.edit().putString("quest_stereo_3d", value.coerceIn(0, 2).toString()).apply() }
	/** Usar los mandos Touch de las Quest como mando de PlayStation en modo cine. */
	var touchGamepad
		get() = sharedPreferences.getBoolean("quest_touch_gamepad", true)
		set(value) { sharedPreferences.edit().putBoolean("quest_touch_gamepad", value).apply() }
	var colorMode
		get() = sharedPreferences.getInt("quest_color_mode", 1)
		set(value) { sharedPreferences.edit().putInt("quest_color_mode", value).apply() }
	val statsOverlayKey get() = resources.getString(R.string.preferences_stats_overlay_key)
	var statsOverlay
		get() = sharedPreferences.getBoolean(statsOverlayKey, false)
		set(value) { sharedPreferences.edit().putBoolean(statsOverlayKey, value).apply() }
	val frameGenerationKey get() = resources.getString(R.string.preferences_frame_generation_key)
	var frameGeneration
		get() = sharedPreferences.getBoolean(frameGenerationKey, false)
		set(value) { sharedPreferences.edit().putBoolean(frameGenerationKey, value).apply() }

	val touchpadOnlyEnabledKey get() = resources.getString(R.string.preferences_touchpad_only_enabled_key)
	var touchpadOnlyEnabled
		get() = sharedPreferences.getBoolean(touchpadOnlyEnabledKey, false)
		set(value) { sharedPreferences.edit().putBoolean(touchpadOnlyEnabledKey, value).apply() }

	val rumbleEnabledKey get() = resources.getString(R.string.preferences_rumble_enabled_key)
	var rumbleEnabled
		get() = sharedPreferences.getBoolean(rumbleEnabledKey, true)
		set(value) { sharedPreferences.edit().putBoolean(rumbleEnabledKey, value).apply() }

	val motionEnabledKey get() = resources.getString(R.string.preferences_motion_enabled_key)
	var motionEnabled
		get() = sharedPreferences.getBoolean(motionEnabledKey, true)
		set(value) { sharedPreferences.edit().putBoolean(motionEnabledKey, value).apply() }

	val buttonHapticEnabledKey get() = resources.getString(R.string.preferences_button_haptic_enabled_key)
	var buttonHapticEnabled
		get() = sharedPreferences.getBoolean(buttonHapticEnabledKey, true)
		set(value) { sharedPreferences.edit().putBoolean(buttonHapticEnabledKey, value).apply() }

	val logVerboseKey get() = resources.getString(R.string.preferences_log_verbose_key)
	var logVerbose
		get() = sharedPreferences.getBoolean(logVerboseKey, false)
		set(value) { sharedPreferences.edit().putBoolean(logVerboseKey, value).apply() }

	val swapCrossMoonKey get() = resources.getString(R.string.preferences_swap_cross_moon_key)
	var swapCrossMoon
		get() = sharedPreferences.getBoolean(swapCrossMoonKey, false)
		set(value) { sharedPreferences.edit().putBoolean(swapCrossMoonKey, value).apply() }

	val resolutionKey get() = resources.getString(R.string.preferences_resolution_key)
	var resolution
		get() = sharedPreferences.getString(resolutionKey, resolutionDefault.value)?.let { value ->
			Resolution.values().firstOrNull { it.value == value }
		} ?: resolutionDefault
		set(value) { sharedPreferences.edit().putString(resolutionKey, value.value).apply() }

	val fpsKey get() = resources.getString(R.string.preferences_fps_key)
	var fps
		get() = sharedPreferences.getString(fpsKey, fpsDefault.value)?.let { value ->
			FPS.values().firstOrNull { it.value == value }
		}  ?: fpsDefault
		set(value) { sharedPreferences.edit().putString(fpsKey, value.value).apply() }

	fun validateBitrate(bitrate: Int) = max(BITRATE_MIN, min(BITRATE_MAX, bitrate))
	val bitrateKey get() = resources.getString(R.string.preferences_bitrate_key)
	var bitrate
		get() = sharedPreferences.getInt(bitrateKey, 0).let { if(it == 0) null else validateBitrate(it) }
		set(value) { sharedPreferences.edit().putInt(bitrateKey, if(value != null) validateBitrate(value) else 0).apply() }
	val bitrateAuto get() = videoProfileDefaultBitrate.bitrate
	private val _bitrateAutoFlow by lazy { MutableStateFlow(bitrateAuto) }
	val bitrateAutoFlow: StateFlow<Int> get() = _bitrateAutoFlow.asStateFlow()

	val codecKey get() = resources.getString(R.string.preferences_codec_key)
	var codec
		get() = sharedPreferences.getString(codecKey, codecDefault.value)?.let { value ->
			Codec.values().firstOrNull { it.value == value }
		}  ?: codecDefault
		set(value) { sharedPreferences.edit().putString(codecKey, value.value).apply() }

	// A 1080p el bitrate automático es el máximo que admite la app: los 15 Mbps del preset dejan bloques y ruido
	private val videoProfileDefaultBitrate get() = ConnectVideoProfile.preset(resolution.preset, fps.preset, codec.codec).let {
		if(resolution == Resolution.RES_1080P) it.copy(bitrate = BITRATE_MAX) else it
	}
	val videoProfile get() = videoProfileDefaultBitrate.let {
		val bitrate = bitrate
		if(bitrate == null)
			it
		else
			it.copy(bitrate = bitrate)
	}
}
