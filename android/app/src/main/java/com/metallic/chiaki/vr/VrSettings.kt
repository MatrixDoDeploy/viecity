// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki.vr

import android.content.SharedPreferences
import com.metallic.chiaki.lib.Codec
import com.metallic.chiaki.lib.ConnectVideoProfile
import kotlin.math.roundToInt

/** What is around the screen. The number is what viecity-xr.cpp expects. */
enum class VrEnvironment(val native: Int)
{
	DARK(0), IMMERSIVE(4), GLOW(3), SKYLINE(1), ROOM(2);

	/** Drawn through our own shaders, which the decoder output has to go through first. */
	val usesGl get() = this == GLOW || this == IMMERSIVE
}

/** Stream resolution chosen inside the headset. AUTO keeps what the app settings say. */
enum class VrQuality(val width: Int, val height: Int, val bitrate: Int)
{
	AUTO(0, 0, 0),
	Q720(1280, 720, 15000),
	Q1080(1920, 1080, 30000),
	Q1440(2560, 1440, 40000);

	/** The video profile for this quality, starting from what the app would send. */
	fun apply(profile: ConnectVideoProfile): ConnectVideoProfile = when(this)
	{
		AUTO -> profile
		// 1440p needs H.265, the PS5 only streams it that way.
		Q1440 -> profile.copy(width = width, height = height, bitrate = bitrate, codec = Codec.CODEC_H265)
		else -> profile.copy(width = width, height = height, bitrate = bitrate)
	}
}

enum class VrLanguage { AUTO, PORTUGUESE, ENGLISH }

/** Ready-made combinations, so nobody has to tune ten values to feel inside the game. */
enum class VrPreset { IMMERSIVE, FULL, CINEMA, DRIVING, ROOM }

/**
 * Everything the player can change inside the headset. Kept between sessions.
 * The defaults are the "full immersion" style: a wide screen close to the eyes that follows the head.
 */
data class VrSettings(
	var headMode: HeadMode = HeadMode.FOLLOW,
	/** Head turn in degrees per second that gives full stick. Smaller = more sensitive. */
	var headSpeed: Float = 110f,
	var headDead: Float = 2.5f,
	var minStick: Float = 0.30f,
	var smoothing: Float = 0.25f,
	var peekDead: Float = 12f,
	var peekFull: Float = 38f,
	var handAim: Boolean = true,
	/** How long the screen takes to catch up with the head, in seconds. */
	var followTau: Float = 0.14f,
	/** How wide the screen looks, in radians. 95 degrees fills the view without hiding the HUD. */
	var screenAngle: Float = 1.26f,
	/** Distance from the eyes to the middle of the screen, metres. */
	var screenRadius: Float = 2.0f,
	var screenHeight: Float = 0f,
	/** 0 flat, 1 bent all around the head. A gentle curve keeps the edges from bending away. */
	var screenCurve: Float = 1.0f,
	/** The game's own colours, enlarged and dimmed around the screen, instead of black. */
	var environment: VrEnvironment = VrEnvironment.IMMERSIVE,
	/** Brightness of the glow or the sunset, or how much of the real room shows, 0 to 1. */
	var environmentBrightness: Float = 0.3f,
	/** Rumble strength, 0 = off, 1 = as the console sends it. */
	var rumble: Float = 1.2f,
	var quality: VrQuality = VrQuality.AUTO,
	var language: VrLanguage = VrLanguage.AUTO
)
{
	companion object
	{
		const val ANGLE_MIN = 1.0f
		const val ANGLE_MAX = 2.6f
		const val RADIUS_MIN = 1.2f
		const val RADIUS_MAX = 4.0f
		const val HEIGHT_MIN = -0.6f
		const val HEIGHT_MAX = 0.6f
		const val RUMBLE_MAX = 2.0f
		/** Sensitivity levels 1..10 shown in the menu. */
		fun speedForLevel(level: Int) = 260f - 20f * level.coerceIn(1, 10)
	}

	val sensitivityLevel get() = ((260f - headSpeed) / 20f).roundToInt().coerceIn(1, 10)
	val screenDegrees get() = (screenAngle * 180f / Math.PI.toFloat()).roundToInt()
	val curvePercent get() = (screenCurve * 100f).roundToInt()

	fun applyPreset(preset: VrPreset)
	{
		when(preset)
		{
			VrPreset.IMMERSIVE ->
			{
				screenAngle = 1.26f; screenRadius = 2.0f; screenHeight = 0f; screenCurve = 1.0f
				headMode = HeadMode.FOLLOW; followTau = 0.14f
				environment = VrEnvironment.IMMERSIVE; environmentBrightness = 0.3f
				rumble = 1.2f
			}
			VrPreset.FULL ->
			{
				screenAngle = 1.6f; screenRadius = 1.9f; screenHeight = 0f; screenCurve = 1.0f
				headMode = HeadMode.FOLLOW; followTau = 0.14f
				environment = VrEnvironment.IMMERSIVE; environmentBrightness = 0.3f
				rumble = 1.2f
			}
			VrPreset.CINEMA ->
			{
				screenAngle = 1.31f; screenRadius = 2.6f; screenHeight = 0f; screenCurve = 0.3f
				headMode = HeadMode.OFF; followTau = 0.18f
				environment = VrEnvironment.SKYLINE; environmentBrightness = 0.25f
				rumble = 1.0f
			}
			VrPreset.DRIVING ->
			{
				screenAngle = 1.26f; screenRadius = 2.0f; screenHeight = 0f; screenCurve = 1.0f
				headMode = HeadMode.PEEK; followTau = 0.18f
				environment = VrEnvironment.GLOW; environmentBrightness = 0.3f
				rumble = 1.2f
			}
			VrPreset.ROOM ->
			{
				screenAngle = 1.22f; screenRadius = 2.5f; screenHeight = 0f; screenCurve = 0.2f
				headMode = HeadMode.OFF; followTau = 0.18f
				environment = VrEnvironment.ROOM; environmentBrightness = 0.6f
				rumble = 1.0f
			}
		}
	}

	/** Copies the camera values into the input mapper. */
	fun applyTo(tuning: VrTuning)
	{
		tuning.headMode = headMode
		tuning.fullStickDegPerSec = headSpeed
		tuning.deadDegPerSec = headDead
		tuning.minStick = minStick
		tuning.smoothing = smoothing
		tuning.peekDeadDeg = peekDead
		tuning.peekFullDeg = peekFull
		tuning.handAim = handAim
	}

	fun clamp()
	{
		screenAngle = screenAngle.coerceIn(ANGLE_MIN, ANGLE_MAX)
		screenRadius = screenRadius.coerceIn(RADIUS_MIN, RADIUS_MAX)
		screenHeight = screenHeight.coerceIn(HEIGHT_MIN, HEIGHT_MAX)
		screenCurve = screenCurve.coerceIn(0f, 1f)
		environmentBrightness = environmentBrightness.coerceIn(0f, 1f)
		rumble = rumble.coerceIn(0f, RUMBLE_MAX)
		followTau = followTau.coerceIn(0f, 0.6f)
		headSpeed = headSpeed.coerceIn(20f, 400f)
		peekFull = peekFull.coerceAtLeast(peekDead + 1f)
	}
}

/** Reads and writes VrSettings in SharedPreferences. */
object VrSettingsStore
{
	/** 2: the screen got a curve setting and smaller defaults, older screen sizes are reset. */
	/** 4: the screen became smaller and rounder, so the HUD in the corners stays in view. */
	private const val VERSION = 6

	fun load(prefs: SharedPreferences): VrSettings
	{
		val s = VrSettings()
		val version = prefs.getInt("version", 0)
		if(version == 0)
		{
			// The first builds kept only a screen size, in the old meaning. Start fresh.
			s.clamp()
			return s
		}
		s.headMode = enumOr(prefs.getString("head_mode", null), s.headMode)
		s.headSpeed = prefs.getFloat("head_speed", s.headSpeed)
		s.headDead = prefs.getFloat("head_dead", s.headDead)
		s.minStick = prefs.getFloat("min_stick", s.minStick)
		s.smoothing = prefs.getFloat("smoothing", s.smoothing)
		s.peekDead = prefs.getFloat("peek_dead", s.peekDead)
		s.peekFull = prefs.getFloat("peek_full", s.peekFull)
		s.handAim = prefs.getBoolean("hand_aim", s.handAim)
		s.followTau = prefs.getFloat("follow_tau", s.followTau)
		s.screenAngle = prefs.getFloat("screen_angle", s.screenAngle)
		s.screenRadius = prefs.getFloat("screen_radius", s.screenRadius)
		s.screenHeight = prefs.getFloat("screen_height", s.screenHeight)
		s.screenCurve = prefs.getFloat("screen_curve", s.screenCurve)
		if(version < 3 && s.environment == VrEnvironment.DARK)
			s.environment = VrEnvironment.GLOW
		if(version < 5)
		{
			// Older versions drew the screen too wide, so the corners were out of view.
			val fresh = VrSettings()
			s.screenAngle = fresh.screenAngle
			s.screenRadius = fresh.screenRadius
			s.screenCurve = fresh.screenCurve
		}
		s.environment = enumOr(prefs.getString("environment", null), s.environment)
		s.environmentBrightness = prefs.getFloat("environment_brightness", s.environmentBrightness)
		// Version 6 brought full immersion; whoever had the glow moves up to it.
		if(version < 6 && s.environment == VrEnvironment.GLOW)
			s.environment = VrEnvironment.IMMERSIVE
		s.rumble = prefs.getFloat("rumble", s.rumble)
		s.quality = enumOr(prefs.getString("quality", null), s.quality)
		s.language = enumOr(prefs.getString("language", null), s.language)
		s.clamp()
		return s
	}

	fun save(prefs: SharedPreferences, s: VrSettings)
	{
		prefs.edit()
			.putInt("version", VERSION)
			.putString("head_mode", s.headMode.name)
			.putFloat("head_speed", s.headSpeed)
			.putFloat("head_dead", s.headDead)
			.putFloat("min_stick", s.minStick)
			.putFloat("smoothing", s.smoothing)
			.putFloat("peek_dead", s.peekDead)
			.putFloat("peek_full", s.peekFull)
			.putBoolean("hand_aim", s.handAim)
			.putFloat("follow_tau", s.followTau)
			.putFloat("screen_angle", s.screenAngle)
			.putFloat("screen_radius", s.screenRadius)
			.putFloat("screen_height", s.screenHeight)
			.putFloat("screen_curve", s.screenCurve)
			.putString("environment", s.environment.name)
			.putFloat("environment_brightness", s.environmentBrightness)
			.putFloat("rumble", s.rumble)
			.putString("quality", s.quality.name)
			.putString("language", s.language.name)
			.apply()
	}

	private inline fun <reified T: Enum<T>> enumOr(name: String?, default: T): T =
		enumValues<T>().firstOrNull { it.name == name } ?: default
}
