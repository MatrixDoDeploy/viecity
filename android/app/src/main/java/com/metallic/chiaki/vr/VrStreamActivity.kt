// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki.vr

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.os.CombinedVibration
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.WindowManager
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import com.metallic.chiaki.common.LogManager
import com.metallic.chiaki.common.Preferences
import com.metallic.chiaki.lib.*
import kotlin.math.roundToInt

/** Bridge to the OpenXR layer in viecity-xr.cpp. */
object XrBridge
{
	init
	{
		System.loadLibrary("viecity-xr")
	}

	external fun nativeStart(activity: VrStreamActivity, environment: java.nio.ByteBuffer?, envWidth: Int, envHeight: Int,
		videoWidth: Int, videoHeight: Int, useGl: Boolean)
	external fun nativeStop()
	external fun nativeSetVideoOutput(width: Int, height: Int, useGl: Boolean)
	external fun nativeSetOverlay(pixels: java.nio.ByteBuffer, width: Int, height: Int, placement: Int, meters: Float)
	external fun nativeHideOverlay()
	external fun nativeHaptic(hand: Int, amplitude: Float, durationMs: Int)
	external fun nativeRecenter()
	external fun nativeSetScreen(radius: Float, angle: Float, height: Float, curve: Float)
	external fun nativeSetFollow(follow: Boolean, tau: Float)
	external fun nativeSetEnvironment(mode: Int, brightness: Float)
}

/**
 * Stream in VR: screen in the room, Touch controllers as DualSense, head as camera.
 * onXr* is called from the XR thread, everything else runs on the main thread.
 */
class VrStreamActivity : Activity()
{
	companion object
	{
		const val EXTRA_CONNECT_INFO = "connect_info"
		private const val TAG = "VieCityVR"
		/** Held by the adb shell, not grantable to normal apps. */
		private const val TUNE_PERMISSION = "android.permission.DUMP"
		private const val HELP_AT_START_MS = 9000L
		/** Waits before each new attempt after the connection dropped. */
		private val RECONNECT_DELAYS_MS = longArrayOf(1500, 3000, 5000, 8000, 12000)

		/** Quit reasons after which trying again can help: network trouble, the console still busy with the old session. */
		fun isRetriable(reason: QuitReason): Boolean = when(reason.value)
		{
			2, 3, 4, 5, 7, 8, 9, 10, 11 -> true
			else -> false   // stopped, version mismatch, console shut down, registration failed
		}

		const val QUIT_REMOTE_SHUTDOWN = 12
	}

	private val mainHandler = Handler(Looper.getMainLooper())
	private val mapper = VrInputMapper()
	/** DualSense or other Bluetooth gamepad paired with the Quest. */
	private val gamepad = VrGamepad()
	private val dualSenseUsb by lazy { VrDualSenseUsb(this, gamepad) }
	@Volatile private var gamepadDeviceId = -1
	private val showGamepadHelp = Runnable { helpHeld = true; refreshOverlay() }
	private lateinit var overlay: VrOverlay
	private lateinit var settings: VrSettings
	private val prefs by lazy { getSharedPreferences("viecity_vr", Context.MODE_PRIVATE) }
	private val text get() = VrText.of(settings.language)

	/** What MainActivity asked for. The VR quality setting is applied on top. */
	private lateinit var baseConnectInfo: ConnectInfo
	private lateinit var connectInfo: ConnectInfo

	@Volatile private var session: Session? = null
	/**
	 * The XR thread uses the session every frame. Holding this lock while it does, and while the
	 * session is unpublished, makes sure nothing touches a session that is being disposed.
	 */
	private val sessionLock = Any()
	@Volatile private var surface: Surface? = null
	private var xrStarted = false
	private var leaving = false
	private var reconnectAttempts = 0
	private var everConnected = false
	private var reconnectRunnable: Runnable? = null
	/** Video goes through our own GL path, which the game glow needs. */
	private var glPipeline = false

	/** The open panel, or null. The help is not a panel, it does not take the controllers. */
	private var panel: VrPanel? = null
	private var helpVisible = false
	private var helpHeld = false

	/**
	 * Tuning values from outside, for adjusting over the cable without a rebuild:
	 * adb shell am broadcast -a com.talentsache.viecity.TUNE --es macro "U:120,_:900,O:70"
	 * More fields: speed, dead, min, smooth (head camera), radius, angle, height (screen),
	 * mode follow/peek/off, peekdead, peekfull, tau, ambient 0 to 1, environment dark/skyline/room.
	 * Changed values are kept, like the ones from the VR menu.
	 */
	private val tuneReceiver = object: BroadcastReceiver() {
		override fun onReceive(context: Context, intent: Intent)
		{
			intent.getStringExtra("macro")?.let {
				val steps = ButtonMacro.parse(it)
				Log.i(TAG, "Button sequence from outside: ${steps.size} steps")
				mapper.macro.start(steps, System.nanoTime())
			}
			val s = settings
			intent.getStringExtra("speed")?.toFloatOrNull()?.let { s.headSpeed = it }
			intent.getStringExtra("dead")?.toFloatOrNull()?.let { s.headDead = it }
			intent.getStringExtra("min")?.toFloatOrNull()?.let { s.minStick = it }
			intent.getStringExtra("smooth")?.toFloatOrNull()?.let { s.smoothing = it }
			intent.getStringExtra("radius")?.toFloatOrNull()?.let { s.screenRadius = it }
			intent.getStringExtra("angle")?.toFloatOrNull()?.let { s.screenAngle = it }
			intent.getStringExtra("height")?.toFloatOrNull()?.let { s.screenHeight = it }
			intent.getStringExtra("curve")?.toFloatOrNull()?.let { s.screenCurve = it }
			intent.getStringExtra("tau")?.toFloatOrNull()?.let { s.followTau = it }
			intent.getStringExtra("mode")?.let { name -> HeadMode.values().firstOrNull { it.name.equals(name, true) }?.let { s.headMode = it } }
			intent.getStringExtra("peekdead")?.toFloatOrNull()?.let { s.peekDead = it }
			intent.getStringExtra("peekfull")?.toFloatOrNull()?.let { s.peekFull = it }
			intent.getStringExtra("ambient")?.toFloatOrNull()?.let {
				s.environmentBrightness = it
				if(it > 0f && s.environment == VrEnvironment.DARK)
					s.environment = VrEnvironment.SKYLINE
			}
			intent.getStringExtra("environment")?.let { name -> VrEnvironment.values().firstOrNull { it.name.equals(name, true) }?.let { s.environment = it } }
			applySettings(recenter = intent.hasExtra("mode") || intent.hasExtra("tau"))
			ensurePipeline()
			Log.i(TAG, "Setting: $s")
		}
	}

	override fun onCreate(savedInstanceState: Bundle?)
	{
		super.onCreate(savedInstanceState)
		window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

		val info = IntentCompat.getParcelableExtra(intent, EXTRA_CONNECT_INFO, ConnectInfo::class.java)
		if(info == null)
		{
			finish()
			return
		}
		baseConnectInfo = info
		settings = VrSettingsStore.load(prefs)
		overlay = VrOverlay(this)
		connectInfo = withQuality(baseConnectInfo)

		mapper.onLeave = { mainHandler.post { leave() } }
		mapper.onRecenter = {
			XrBridge.nativeRecenter()
			mapper.resetPeekReference()
		}
		mapper.onZoom = { delta ->
			// Screen size as an arc, between a small TV and almost all around the head.
			mainHandler.post {
				settings.screenAngle = (settings.screenAngle * (1f + delta * 0.6f)).coerceIn(VrSettings.ANGLE_MIN, VrSettings.ANGLE_MAX)
				XrBridge.nativeSetScreen(settings.screenRadius, settings.screenAngle, settings.screenHeight, settings.screenCurve)
			}
		}
		mapper.onNotice = { text ->
			Log.i(TAG, text)
			XrBridge.nativeHaptic(0, 0.4f, 60)
			mainHandler.post {
				// Menu + right grip cycles the head camera. Keep it, and let the screen follow only in follow mode.
				// Other notices (first person) leave the screen where it is.
				val mode = mapper.tuning.headMode
				if(settings.headMode != mode)
				{
					settings.headMode = mode
					XrBridge.nativeSetFollow(mode == HeadMode.FOLLOW, settings.followTau)
				}
			}
		}
		mapper.onHelp = { visible -> mainHandler.post { helpHeld = visible; refreshOverlay() } }
		mapper.onOpenMenu = { mainHandler.post { openMenu() } }
		mapper.onNav = { nav -> mainHandler.post { navigate(nav) } }

		// Gamepad callbacks already run on the main thread.
		gamepad.swapCrossMoon = Preferences(this).swapCrossMoon
		gamepad.onNav = { nav -> navigate(nav) }
		gamepad.onOpenMenu = { openMenu() }
		gamepad.onFirstPerson = {
			mapper.macro.start(ButtonMacro.egoView(), System.nanoTime())
			gamepadRumble(0.4f, 60)
		}
		gamepad.onRecenter = { mapper.onRecenter?.invoke() }
		gamepad.onHeadMode = {
			settings.headMode = HeadMode.values()[(settings.headMode.ordinal + 1) % HeadMode.values().size]
			applySettings(recenter = true)
			gamepadRumble(0.4f, 60)
		}
		gamepad.onZoom = { dir ->
			settings.screenAngle = (settings.screenAngle + 0.15f * dir).coerceIn(VrSettings.ANGLE_MIN, VrSettings.ANGLE_MAX)
			applySettings()
		}
		gamepad.onPsHeld = { held ->
			mainHandler.removeCallbacks(showGamepadHelp)
			if(held)
				mainHandler.postDelayed(showGamepadHelp, 400)
			else if(helpHeld)
			{
				helpHeld = false
				refreshOverlay()
			}
		}

		val environment = loadEnvironment()
		glPipeline = settings.environment == VrEnvironment.GLOW
		XrBridge.nativeStart(this, environment?.first, environment?.second ?: 0, environment?.third ?: 0,
			connectInfo.videoProfile.width, connectInfo.videoProfile.height, glPipeline)
		xrStarted = true
		applySettings(recenter = true)

		// The help shows briefly at start and returns while the menu button is held.
		helpVisible = true
		refreshOverlay()
		mainHandler.postDelayed({ helpVisible = false; refreshOverlay() }, HELP_AT_START_MS)

		// Only adb (the shell user holds DUMP) may send tuning values. Without the permission
		// any other app on the headset could press buttons on the console during the stream.
		ContextCompat.registerReceiver(this, tuneReceiver, IntentFilter("com.talentsache.viecity.TUNE"),
			TUNE_PERMISSION, null, ContextCompat.RECEIVER_EXPORTED)

		// Present a DualSense to the console: it then sends haptics and adaptive trigger effects.
		DualSenseMode.setEnabled(true)
		dualSenseUsb.onConnectedChanged = { connected ->
			// A short buzz in the controller says the cable mode took over.
			if(connected)
				gamepadRumble(0.5f, 150)
			refreshOverlay()
		}
		dualSenseUsb.start()

		startSession()
	}

	override fun onDestroy()
	{
		leaving = true
		mainHandler.removeCallbacksAndMessages(null)
		dualSenseUsb.stop()
		DualSenseMode.setEnabled(false)
		// Detach the decoder from the screen first, then tear down the screen.
		stopSession()
		if(xrStarted)
		{
			xrStarted = false
			unregisterReceiver(tuneReceiver)
			XrBridge.nativeStop()
		}
		if(::settings.isInitialized)
			VrSettingsStore.save(prefs, settings)
		super.onDestroy()
	}

	private fun leave()
	{
		if(leaving)
			return
		leaving = true
		finish()
	}

	// --- Settings ---

	private fun withQuality(info: ConnectInfo): ConnectInfo
	{
		val profile = settings.quality.apply(info.videoProfile)
		return if(profile == info.videoProfile) info else info.copy(videoProfile = profile)
	}

	/** Sends the current settings to the XR layer and the input mapper. */
	private fun applySettings(recenter: Boolean = false)
	{
		settings.clamp()
		settings.applyTo(mapper.tuning)
		XrBridge.nativeSetScreen(settings.screenRadius, settings.screenAngle, settings.screenHeight, settings.screenCurve)
		XrBridge.nativeSetEnvironment(settings.environment.native, settings.environmentBrightness)
		if(recenter)
		{
			// Also places the screen in front of the head once.
			XrBridge.nativeSetFollow(settings.headMode == HeadMode.FOLLOW, settings.followTau)
			mapper.resetPeekReference()
		}
	}

	private fun buildMenu(): VrMenu
	{
		val s = settings
		fun step(value: Float, delta: Float, dir: Int, min: Float, max: Float) = (value + delta * dir).coerceIn(min, max)
		fun <T> cycle(values: Array<T>, current: T, dir: Int): T = values[(values.indexOf(current) + dir + values.size) % values.size]
		var presetIndex = -1
		val items = listOf(
			VrMenuItem({ text.style }, { if(presetIndex < 0) text.styleChoose else text.preset(VrPreset.values()[presetIndex]) }, change = { dir ->
				presetIndex = if(presetIndex < 0) (if(dir > 0) 0 else VrPreset.values().size - 1)
					else (presetIndex + dir + VrPreset.values().size) % VrPreset.values().size
				s.applyPreset(VrPreset.values()[presetIndex])
				applySettings(recenter = true)
			}),
			VrMenuItem({ text.screenSize }, { "${s.screenDegrees}°" }, change = { dir ->
				s.screenAngle = step(s.screenAngle, 0.1f, dir, VrSettings.ANGLE_MIN, VrSettings.ANGLE_MAX); applySettings()
			}),
			VrMenuItem({ text.screenCurve }, { text.curve(s.curvePercent) }, change = { dir ->
				s.screenCurve = step(s.screenCurve, 0.1f, dir, 0f, 1f); applySettings()
			}),
			VrMenuItem({ text.screenDistance }, { String.format("%.1f m", s.screenRadius) }, change = { dir ->
				s.screenRadius = step(s.screenRadius, 0.1f, dir, VrSettings.RADIUS_MIN, VrSettings.RADIUS_MAX); applySettings()
			}),
			VrMenuItem({ text.screenHeight }, { String.format("%+.2f m", s.screenHeight) }, change = { dir ->
				s.screenHeight = step(s.screenHeight, 0.05f, dir, VrSettings.HEIGHT_MIN, VrSettings.HEIGHT_MAX); applySettings()
			}),
			VrMenuItem({ text.headCamera }, { text.headMode(s.headMode) }, change = { dir ->
				s.headMode = cycle(HeadMode.values(), s.headMode, dir); applySettings(recenter = true)
			}),
			VrMenuItem({ text.headSensitivity }, { "${s.sensitivityLevel} / 10" }, change = { dir ->
				s.headSpeed = VrSettings.speedForLevel(s.sensitivityLevel + dir); applySettings()
			}),
			VrMenuItem({ text.screenSmoothness }, { "${(s.followTau * 100).roundToInt()}" }, change = { dir ->
				s.followTau = step(s.followTau, 0.02f, dir, 0f, 0.6f); applySettings(recenter = true)
			}),
			VrMenuItem({ text.handAim }, { if(s.handAim) text.yes else text.no }, change = {
				s.handAim = !s.handAim; applySettings()
			}),
			VrMenuItem({ text.environment }, { text.environment(s.environment) }, change = { dir ->
				s.environment = cycle(VrEnvironment.values(), s.environment, dir); applySettings()
			}),
			VrMenuItem({ text.environmentBrightness }, { "${(s.environmentBrightness * 100).roundToInt()}%" }, change = { dir ->
				s.environmentBrightness = step(s.environmentBrightness, 0.1f, dir, 0f, 1f); applySettings()
			}),
			VrMenuItem({ text.rumble }, { if(s.rumble <= 0.01f) text.off else "${(s.rumble * 100).roundToInt()}%" }, change = { dir ->
				s.rumble = step(s.rumble, 0.25f, dir, 0f, VrSettings.RUMBLE_MAX)
				XrBridge.nativeHaptic(0, (0.6f * s.rumble).coerceAtMost(1f), 120)
				XrBridge.nativeHaptic(1, (0.6f * s.rumble).coerceAtMost(1f), 120)
			}),
			VrMenuItem({ text.quality }, { text.quality(s.quality) }, change = { dir ->
				s.quality = cycle(VrQuality.values(), s.quality, dir)
			}),
			VrMenuItem({ text.language }, { text.language(s.language) }, change = { dir ->
				s.language = cycle(VrLanguage.values(), s.language, dir)
			}),
			VrMenuItem({ text.recenter }, select = { mapper.onRecenter?.invoke() }),
			VrMenuItem({ text.back }, select = {}, closes = true),
			VrMenuItem({ text.leave }, select = { leave() }, closes = true)
		)
		return VrMenu(items)
	}

	private var qualityWhenMenuOpened: VrQuality? = null

	private fun openMenu()
	{
		if(panel != null || leaving)
			return
		qualityWhenMenuOpened = settings.quality
		showPanel(buildMenu())
	}

	/** Runs when the settings menu closes, however it was closed. */
	private fun menuClosed()
	{
		VrSettingsStore.save(prefs, settings)
		val before = qualityWhenMenuOpened
		qualityWhenMenuOpened = null
		if(before != null && before != settings.quality && !leaving)
			changeQuality()
		else
			ensurePipeline()
	}

	/** The glow needs the GL path. Switching rebuilds the video surface, so the stream reconnects. */
	private fun ensurePipeline()
	{
		if(leaving || settings.environment != VrEnvironment.GLOW || glPipeline)
			return
		glPipeline = true
		changeQuality()
	}

	// --- Panels and overlay ---

	private fun showPanel(p: VrPanel)
	{
		val wasMenu = panel is VrMenu
		panel = p
		mapper.modal = true
		gamepad.modal = true
		if(wasMenu && p !is VrMenu)
			menuClosed()
		refreshOverlay()
	}

	private fun closePanel()
	{
		val wasMenu = panel is VrMenu
		panel = null
		mapper.modal = false
		gamepad.modal = false
		if(wasMenu)
			menuClosed()
		refreshOverlay()
	}

	private fun navigate(nav: Nav)
	{
		val p = panel ?: return
		val keepOpen = p.nav(nav)
		// The action may already have replaced the panel, e.g. a PIN after a message.
		if(panel !== p)
			return
		if(keepOpen)
			refreshOverlay()
		else
			closePanel()
	}

	/** Draws whatever should be on top of the game now. Main thread only. */
	private fun refreshOverlay()
	{
		if(!xrStarted)
			return
		val t = text
		val image = when(val p = panel)
		{
			is VrMenu -> overlay.menu(p, t)
			is VrPinEntry -> overlay.pin(p, t)
			is VrMessage -> overlay.message(p)
			null -> if(helpVisible || helpHeld) overlay.help(t, gamepad.active) else null
		}
		if(image == null)
			XrBridge.nativeHideOverlay()
		else
			XrBridge.nativeSetOverlay(image.pixels, image.width, image.height, image.placement, image.meters)
	}

	private fun showMessage(title: String, body: List<String>, onSelect: (() -> Unit)? = null, onBack: (() -> Unit)? = { leave() })
	{
		showPanel(VrMessage(title, body, onSelect, onBack))
	}

	// --- Session ---

	private fun startSession()
	{
		if(leaving || session != null)
			return
		try
		{
			val created = Session(connectInfo, LogManager(this).createNewFile().file.absolutePath, Preferences(this).logVerbose)
			created.eventCallback = { event -> sessionEvent(created, event) }
			created.start()
			synchronized(sessionLock) {
				session = created
				surface?.let { created.setSurface(it) }
			}
		}
		catch(e: CreateError)
		{
			session = null
			Log.e(TAG, "Could not create the session", e)
			showMessage(text.couldNotStart, listOf(text.reason(e.errorCode.toString()), text.retryOrLeave),
				onSelect = { reconnectAttempts = 0; startSession() })
		}
	}

	private fun stopSession()
	{
		reconnectRunnable?.let { mainHandler.removeCallbacks(it) }
		reconnectRunnable = null
		val closing = synchronized(sessionLock) {
			val current = session ?: return
			session = null
			current
		}
		closing.setSurface(null)
		closing.stop()
		closing.dispose()
	}

	/** Runs on the session thread. Only rumble is handled here, the rest moves to the main thread. */
	private fun sessionEvent(source: Session, event: Event)
	{
		if(event is RumbleEvent)
		{
			if(session !== source)
				return
			val strength = settings.rumble
			if(rumbleLogBudget > 0)
			{
				rumbleLogBudget--
				Log.i(TAG, "Rumble from console: left=${event.left} right=${event.right} strength=$strength gamepad=${gamepad.active}")
			}
			val left = (event.left.toInt() * strength).toInt().coerceIn(0, 255)
			val right = (event.right.toInt() * strength).toInt().coerceIn(0, 255)
			if(dualSenseUsb.connected)
			{
				// Wired DualSense: its own motors, left and right, like on the console.
				dualSenseUsb.setRumble(left, right)
				return
			}
			XrBridge.nativeHaptic(0, left / 255f, 250)
			XrBridge.nativeHaptic(1, right / 255f, 250)
			if(gamepad.active)
				gamepadRumble(maxOf(left, right) / 255f, 250)
			return
		}
		if(event is TriggerEffectsEvent)
		{
			if(session !== source)
				return
			if(triggerLogBudget > 0)
			{
				triggerLogBudget--
				Log.i(TAG, "Trigger effects: left=0x${Integer.toHexString(event.typeLeft)} right=0x${Integer.toHexString(event.typeRight)} usb=${dualSenseUsb.connected}")
			}
			dualSenseUsb.setTriggers(event.typeLeft, event.left, event.typeRight, event.right)
			return
		}
		mainHandler.post {
			// Events of a session that was already replaced are old news.
			if(session === source && !leaving)
				handleEvent(event)
		}
	}

	private fun handleEvent(event: Event)
	{
		when(event)
		{
			is ConnectedEvent ->
			{
				Log.i(TAG, "Connected")
				reconnectAttempts = 0
				everConnected = true
				if(panel is VrMessage)
					closePanel()
			}
			is LoginPinRequestEvent -> showPanel(VrPinEntry(wrong = event.pinIncorrect,
				onDone = { pin -> session?.setLoginPin(pin) },
				onCancel = { leave() }))
			is QuitEvent ->
			{
				Log.i(TAG, "Stream ended: ${event.reason} ${event.reasonString ?: ""}")
				stopSession()
				connectionEnded(event)
			}
			else -> {}
		}
	}

	private fun connectionEnded(event: QuitEvent)
	{
		val t = text
		// 1440p is new and not every console takes it. If it never worked, step down by itself.
		if(!everConnected && settings.quality == VrQuality.Q1440)
		{
			settings.quality = VrQuality.Q1080
			VrSettingsStore.save(prefs, settings)
			showMessage(t.qualityChanging, listOf(t.qualityFallback, t.reconnectHint))
			changeQuality()
			return
		}
		if(isRetriable(event.reason) && reconnectAttempts < RECONNECT_DELAYS_MS.size)
		{
			val delay = RECONNECT_DELAYS_MS[reconnectAttempts]
			reconnectAttempts++
			showMessage(t.connectionLost, listOf(t.reconnecting(reconnectAttempts, RECONNECT_DELAYS_MS.size), t.reconnectHint))
			val retry = Runnable { reconnectRunnable = null; startSession() }
			reconnectRunnable = retry
			mainHandler.postDelayed(retry, delay)
			return
		}
		val detail = if(event.reason.value == QUIT_REMOTE_SHUTDOWN) t.consoleOff
			else t.reason(event.reasonString ?: event.reason.toString())
		showMessage(t.streamEnded, listOf(detail, t.retryOrLeave),
			onSelect = { reconnectAttempts = 0; startSession() })
	}

	/** New resolution: stop the stream, rebuild the video surface at the new size, connect again. */
	private fun changeQuality()
	{
		stopSession()
		val newInfo = withQuality(baseConnectInfo)
		connectInfo = newInfo
		everConnected = false
		reconnectAttempts = 0
		// The decoder is already detached. onXrSurface brings the new surface. Always rebuilt here,
		// because the switch to the GL path for the glow comes this way too.
		surface = null
		XrBridge.nativeSetVideoOutput(newInfo.videoProfile.width, newInfo.videoProfile.height, glPipeline)
		if(panel == null)
			showMessage(text.qualityChanging, listOf(text.connecting, text.reconnectHint))
		startSession()
	}

	/** Panorama of the surroundings as RGBA bytes. If missing, the sunset is not offered. */
	private fun loadEnvironment(): Triple<java.nio.ByteBuffer, Int, Int>? = try
	{
		val bitmap = assets.open("environment.jpg").use { android.graphics.BitmapFactory.decodeStream(it) }
		val buffer = java.nio.ByteBuffer.allocateDirect(bitmap.width * bitmap.height * 4)
		bitmap.copyPixelsToBuffer(buffer)
		val result = Triple(buffer, bitmap.width, bitmap.height)
		bitmap.recycle()
		result
	}
	catch(e: Exception)
	{
		Log.w(TAG, "Could not load surroundings", e)
		null
	}

	// --- Gamepad ---

	private fun isGamepad(source: Int) =
		source and InputDevice.SOURCE_GAMEPAD == InputDevice.SOURCE_GAMEPAD ||
		source and InputDevice.SOURCE_JOYSTICK == InputDevice.SOURCE_JOYSTICK

	private var keyLogBudget = 200
	private var triggerLogBudget = 20

	override fun dispatchKeyEvent(event: KeyEvent): Boolean
	{
		if(keyLogBudget > 0 && event.repeatCount == 0)
		{
			keyLogBudget--
			Log.i(TAG, "Key ${KeyEvent.keyCodeToString(event.keyCode)} ${if(event.action == KeyEvent.ACTION_DOWN) "down" else "up"} source=0x${Integer.toHexString(event.source)} device=${event.device?.name}")
		}
		if(isGamepad(event.source) && (event.action == KeyEvent.ACTION_DOWN || event.action == KeyEvent.ACTION_UP))
		{
			if(event.action == KeyEvent.ACTION_DOWN && event.repeatCount > 0)
				return true
			if(gamepad.key(event.keyCode, event.action == KeyEvent.ACTION_DOWN, System.nanoTime()))
			{
				if(gamepadDeviceId != event.deviceId)
				{
					gamepadDeviceId = event.deviceId
					Log.i(TAG, "Gamepad: ${event.device?.name}")
					refreshOverlay()
				}
				return true
			}
		}
		return super.dispatchKeyEvent(event)
	}

	private var touchpadLogBudget = 20
	private var capturedLogBudget = 10
	@Volatile private var rumbleLogBudget = 15
	private var gamepadRumbleLogged = false

	override fun onWindowFocusChanged(hasFocus: Boolean)
	{
		super.onWindowFocusChanged(hasFocus)
		if(!hasFocus || Build.VERSION.SDK_INT < Build.VERSION_CODES.O)
			return
		// Without capture the Quest turns the DualSense touchpad into a system pointer and its
		// clicks never reach the app. Captured, they arrive here with their button state.
		// Captured events only go to the focused view, and this window has no focusable content,
		// so without these lines every touchpad event was dropped.
		val view = window.decorView
		view.isFocusable = true
		view.isFocusableInTouchMode = true
		view.requestFocus()
		view.setOnCapturedPointerListener { _, event ->
			if(capturedLogBudget > 0)
			{
				capturedLogBudget--
				Log.i(TAG, "Captured ${MotionEvent.actionToString(event.actionMasked)} device=${event.device?.name} source=0x${Integer.toHexString(event.source)}")
			}
			touchpadEvent(event)
		}
		view.requestPointerCapture()
		Log.i(TAG, "Pointer capture requested, focused=${view.isFocused}")
	}

	override fun onPointerCaptureChanged(hasCapture: Boolean)
	{
		super.onPointerCaptureChanged(hasCapture)
		Log.i(TAG, "Pointer capture: $hasCapture")
	}

	/** The DualSense touchpad arrives as its own pointer device: its click and the finger positions. */
	private fun touchpadEvent(event: MotionEvent): Boolean
	{
		val name = event.device?.name ?: return false
		if(!name.contains("Touchpad", ignoreCase = true))
			return false
		val pressed = when(event.actionMasked)
		{
			// Only the physical click counts, not a finger resting on the pad.
			MotionEvent.ACTION_BUTTON_PRESS -> true
			MotionEvent.ACTION_BUTTON_RELEASE, MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> false
			else -> event.buttonState and MotionEvent.BUTTON_PRIMARY != 0
		}
		if(touchpadLogBudget > 0)
		{
			touchpadLogBudget--
			Log.i(TAG, "Touchpad ${MotionEvent.actionToString(event.actionMasked)} buttons=${event.buttonState} " +
				"pointers=${event.pointerCount} x=${event.getX(0)} y=${event.getY(0)} source=0x${Integer.toHexString(event.source)} -> $pressed")
		}
		gamepad.touchpad(pressed)
		gamepad.touchpadFingers(touchpadFingers(event))
		return true
	}

	/** Finger positions of a touchpad event, scaled to the DualSense's 1920 x 1080. */
	private fun touchpadFingers(event: MotionEvent): List<TouchpadFinger>
	{
		val action = event.actionMasked
		if(action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL ||
			action == MotionEvent.ACTION_HOVER_EXIT)
			return emptyList()
		val rangeX = event.device?.getMotionRange(MotionEvent.AXIS_X, event.source)
		val rangeY = event.device?.getMotionRange(MotionEvent.AXIS_Y, event.source)
		val lifted = if(action == MotionEvent.ACTION_POINTER_UP) event.actionIndex else -1
		val list = mutableListOf<TouchpadFinger>()
		for(i in 0 until minOf(event.pointerCount, 2))
		{
			if(i == lifted)
				continue
			fun scale(v: Float, range: InputDevice.MotionRange?, size: Int) =
				if(range == null || range.range <= 0f) v.toInt()
				else ((v - range.min) / range.range * (size - 1)).toInt()
			list.add(TouchpadFinger(event.getPointerId(i), scale(event.getX(i), rangeX, 1920), scale(event.getY(i), rangeY, 1080)))
		}
		return list
	}

	override fun dispatchTouchEvent(event: MotionEvent): Boolean
	{
		if(touchpadEvent(event))
			return true
		return super.dispatchTouchEvent(event)
	}

	override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean
	{
		if(touchpadEvent(event))
			return true
		if(event.source and InputDevice.SOURCE_CLASS_JOYSTICK == InputDevice.SOURCE_CLASS_JOYSTICK && event.action == MotionEvent.ACTION_MOVE)
		{
			gamepadDeviceId = event.deviceId
			gamepad.motion(
				event.getAxisValue(MotionEvent.AXIS_X), event.getAxisValue(MotionEvent.AXIS_Y),
				event.getAxisValue(MotionEvent.AXIS_Z), event.getAxisValue(MotionEvent.AXIS_RZ),
				event.getAxisValue(MotionEvent.AXIS_LTRIGGER), event.getAxisValue(MotionEvent.AXIS_RTRIGGER),
				event.getAxisValue(MotionEvent.AXIS_HAT_X), event.getAxisValue(MotionEvent.AXIS_HAT_Y))
			return true
		}
		return super.dispatchGenericMotionEvent(event)
	}

	/** Rumble in the gamepad itself, where Android lets us (Android 12 and newer). */
	private fun gamepadRumble(amplitude: Float, durationMs: Long)
	{
		if(dualSenseUsb.connected)
		{
			val level = (amplitude.coerceIn(0f, 1f) * 255).toInt()
			dualSenseUsb.setRumble(level, level)
			mainHandler.postDelayed({ dualSenseUsb.setRumble(0, 0) }, durationMs)
			return
		}
		if(Build.VERSION.SDK_INT < Build.VERSION_CODES.S)
			return
		try
		{
			val device = InputDevice.getDevice(gamepadDeviceId)
			val manager = device?.vibratorManager
			if(amplitude <= 0.02f)
			{
				// The console says stop: end the last pulse instead of letting it run out.
				manager?.cancel()
				return
			}
			if(!gamepadRumbleLogged)
			{
				gamepadRumbleLogged = true
				Log.i(TAG, "Gamepad rumble: device=${device?.name} vibrators=${manager?.vibratorIds?.size} " +
					"amplitudeControl=${manager?.vibratorIds?.firstOrNull()?.let { manager.getVibrator(it).hasAmplitudeControl() }}")
			}
			if(manager == null || manager.vibratorIds.isEmpty())
				return
			val level = (amplitude.coerceIn(0f, 1f) * 255).toInt().coerceIn(1, 255)
			manager.vibrate(CombinedVibration.createParallel(VibrationEffect.createOneShot(durationMs, level)))
		}
		catch(e: Exception)
		{
			Log.w(TAG, "Gamepad rumble failed", e)
		}
	}

	// --- Calls from the XR thread ---

	@Suppress("unused")
	fun onXrSurface(surface: Surface)
	{
		synchronized(sessionLock) {
			this.surface = surface
			session?.setSurface(surface)
		}
	}

	@Suppress("unused")
	fun onXrFrame(values: FloatArray)
	{
		val now = System.nanoTime()
		val touch = mapper.map(XrFrame(values), now)
		// Touch controllers, head camera and gamepad together are one controller for the console.
		val state = if(gamepad.active) touch or gamepad.state(now) else touch
		synchronized(sessionLock) { session?.setControllerState(state) }
	}

	@Suppress("unused")
	fun onXrExit()
	{
		mainHandler.post { if(!isFinishing) leave() }
	}
}
