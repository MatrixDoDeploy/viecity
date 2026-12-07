// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki.vr

import com.metallic.chiaki.lib.ControllerState
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.PI
import kotlin.math.sign

/**
 * One frame of input from the Quest. The layout of the array must match viecity-xr.cpp.
 */
class XrFrame(private val f: FloatArray)
{
	companion object
	{
		const val BTN_A = 1
		const val BTN_B = 2
		const val BTN_X = 4
		const val BTN_Y = 8
		const val BTN_LSTICK = 16
		const val BTN_RSTICK = 32
		const val BTN_MENU = 64

		const val VALID_HEAD = 1
		const val VALID_RIGHT = 2
		const val VALID_LEFT = 4
	}

	val leftX get() = f[21]
	val leftY get() = f[22]
	val rightX get() = f[23]
	val rightY get() = f[24]
	val leftTrigger get() = f[25]
	val rightTrigger get() = f[26]
	val leftGrip get() = f[27]
	val rightGrip get() = f[28]
	val buttons get() = f[29].toInt()
	val valid get() = f[30].toInt()

	fun pressed(button: Int) = buttons and button != 0

	/** Yaw and pitch in radians, from the view direction q * (0, 0, -1). */
	private fun yawPitch(offset: Int): Pair<Float, Float>
	{
		val x = f[offset]; val y = f[offset + 1]; val z = f[offset + 2]; val w = f[offset + 3]
		val fx = -(2f * (x * z + w * y))
		val fy = -(2f * (y * z - w * x))
		val fz = -(1f - 2f * (x * x + y * y))
		// Yaw increases when turning right.
		return Pair(atan2(fx, -fz), asin(fy.coerceIn(-1f, 1f)))
	}

	val head get() = yawPitch(0)
	val rightHand get() = yawPitch(7)
}

/**
 * FOLLOW: Every head turn turns the camera, the screen moves along. For looking around on foot.
 * PEEK:   The screen stays fixed. Small head movements only look around the picture,
 *         only a clear look to the side holds the camera there. For driving.
 * OFF:    The screen stays fixed, the head controls nothing.
 */
enum class HeadMode(val label: String) { FOLLOW("Head camera: follow"), PEEK("Head camera: peek"), OFF("Head camera: off") }

/** Tuning values for the head camera and aiming with the hand. */
data class VrTuning(
	/** How the head controls the camera. */
	var headMode: HeadMode = HeadMode.FOLLOW,
	/** Peek mode: head rotation in degrees that has no effect yet, and rotation for full deflection. */
	var peekDeadDeg: Float = 12f,
	var peekFullDeg: Float = 38f,
	/** While aiming (left trigger) the right hand steers instead of the head. */
	var handAim: Boolean = true,
	/** Turn speed in degrees per second that corresponds to full stick deflection. */
	var fullStickDegPerSec: Float = 110f,
	/** Smallest turn in degrees per second that has any effect. Keeps the camera still when the head is still. */
	var deadDegPerSec: Float = 2.5f,
	/** Minimum deflection so that the game's dead zone is skipped. */
	var minStick: Float = 0.30f,
	/** Smoothing of the turn speed, 0 = none, close to 1 = sluggish. */
	var smoothing: Float = 0.25f
)

/**
 * Translates Touch controllers and head into a DualSense.
 *
 * Mapping:
 *  left/right stick         -> left/right stick, stick click -> L3/R3
 *  A B X Y                  -> Cross, Circle, Square, Triangle
 *  Trigger                  -> L2/R2, grip buttons -> L1/R1
 *  Menu short press        -> Options
 *  Menu held + l. stick   -> D-pad
 *  Menu held + r. click   -> Touchpad
 *  Menu held + r. stick   -> screen smaller/larger (up/down)
 *  Menu held + A          -> first person button sequence
 *  Menu held + B          -> PS button
 *  Menu held + r. trigger -> recenter screen
 *  Menu held + r. grip    -> switch head camera: follow, peek, off
 *  Menu held + l. grip    -> Share (Create)
 *  Menu held + l. trigger -> leave stream, back to the list and settings
 *  Menu held + Y          -> VR settings menu
 *
 * While a panel (menu, PIN, message) is open the game gets a neutral controller
 * and the sticks, A and B navigate the panel instead.
 *
 * The menu button sits under the left thumb, so all
 * combinations are on the right hand or on the fingers of the left.
 */
class VrInputMapper(val tuning: VrTuning = VrTuning())
{
	companion object
	{
		/** Holding the menu button longer than this shows the help instead of pressing Options. */
		private const val HELP_HOLD_NS = 350_000_000L
		/** Stick deflection that counts as a direction in a panel, and the key repeat timing. */
		private const val NAV_THRESHOLD = 0.6f
		private const val NAV_FIRST_REPEAT_NS = 420_000_000L
		private const val NAV_REPEAT_NS = 130_000_000L
	}

	/** True while a panel is open. Set from the main thread, read on the XR thread. */
	@Volatile var modal = false
	/** Navigation in an open panel. Called on the XR thread. */
	var onNav: ((Nav) -> Unit)? = null
	/** Menu + Y: open the VR settings. Called on the XR thread. */
	var onOpenMenu: (() -> Unit)? = null

	private var navDirection: Nav? = null
	private var navNextNs = 0L
	/** After a panel closes, the game only gets input again once every button was let go. */
	private var suppressUntilRelease = false

	var onRecenter: (() -> Unit)? = null
	var onNotice: ((String) -> Unit)? = null
	/** Show the help panel while the menu button is held. */
	var onHelp: ((Boolean) -> Unit)? = null
	var helpHeld = false
		private set
	private var menuDownNs = 0L
	/** Leave the stream, back to the list and settings. */
	var onLeave: (() -> Unit)? = null
	/** Screen larger (positive) or smaller, fraction per second. */
	var onZoom: ((Float) -> Unit)? = null

	val macro = ButtonMacro()

	private var lastHead: Pair<Float, Float>? = null
	private var lastHand: Pair<Float, Float>? = null
	private var lastTimeNs = 0L
	private var rateX = 0f
	private var rateY = 0f

	private var menuWasDown = false
	private var menuUsedAsModifier = false
	private var optionsUntilNs = 0L
	private var lastButtons = 0
	private var leaveAsked = false
	private var comboTriggerWasDown = false
	private var comboGripWasDown = false

	fun map(frame: XrFrame, nowNs: Long): ControllerState
	{
		val state = ControllerState()
		val dt = if(lastTimeNs == 0L) 0f else ((nowNs - lastTimeNs) / 1e9f).coerceIn(0.001f, 0.1f)
		lastTimeNs = nowNs

		val menu = frame.pressed(XrFrame.BTN_MENU)
		val justPressed = frame.buttons and lastButtons.inv()
		lastButtons = frame.buttons

		if(modal)
			return mapModal(frame, menu, justPressed, nowNs)
		if(suppressUntilRelease)
		{
			val anythingHeld = frame.buttons != 0 || frame.leftTrigger > 0.2f || frame.rightTrigger > 0.2f
				|| frame.leftGrip > 0.2f || frame.rightGrip > 0.2f
			if(anythingHeld)
			{
				menuWasDown = menu
				return ControllerState()
			}
			suppressUntilRelease = false
			lastHead = null
			lastHand = null
			peekReference = null
		}

		if(menu && !menuWasDown)
		{
			menuUsedAsModifier = false
			menuDownNs = nowNs
		}
		// A short press is Options, only holding brings up the help.
		// Once the button is used for a combination (D-pad on the map, phone...) the help stays away.
		val help = menu && !menuUsedAsModifier && nowNs - menuDownNs > HELP_HOLD_NS
		if(help != helpHeld)
		{
			helpHeld = help
			onHelp?.invoke(help)
		}
		// Only a short press is Options. Holding the button just to read the help
		// must not open the pause menu in the game when it is let go.
		if(!menu && menuWasDown && !menuUsedAsModifier && nowNs - menuDownNs <= HELP_HOLD_NS)
			optionsUntilNs = nowNs + 120_000_000L
		menuWasDown = menu
		if(nowNs < optionsUntilNs)
			state.buttons = state.buttons or ControllerState.BUTTON_OPTIONS

		var lx = frame.leftX
		var ly = -frame.leftY
		var buttons = 0U

		if(menu)
		{
			// Left stick becomes the D-pad.
			if(abs(frame.leftX) > 0.5f || abs(frame.leftY) > 0.5f)
			{
				menuUsedAsModifier = true
				if(abs(frame.leftX) > abs(frame.leftY))
					buttons = buttons or (if(frame.leftX > 0) ControllerState.BUTTON_DPAD_RIGHT else ControllerState.BUTTON_DPAD_LEFT)
				else
					buttons = buttons or (if(frame.leftY > 0) ControllerState.BUTTON_DPAD_UP else ControllerState.BUTTON_DPAD_DOWN)
			}
			lx = 0f
			ly = 0f
			if(frame.pressed(XrFrame.BTN_RSTICK)) { buttons = buttons or ControllerState.BUTTON_TOUCHPAD; menuUsedAsModifier = true }
			if(frame.pressed(XrFrame.BTN_B)) { buttons = buttons or ControllerState.BUTTON_PS; menuUsedAsModifier = true }
			if(abs(frame.rightY) > 0.4f)
			{
				// Stick up pushes the screen away (smaller), down pulls it closer.
				onZoom?.invoke(-frame.rightY * dt)
				menuUsedAsModifier = true
			}
			if(frame.leftTrigger > 0.8f && !leaveAsked)
			{
				leaveAsked = true
				menuUsedAsModifier = true
				onLeave?.invoke()
			}
			val rightTriggerDown = frame.rightTrigger > 0.6f
			val rightGripDown = frame.rightGrip > 0.6f
			if(rightTriggerDown && !comboTriggerWasDown) { onRecenter?.invoke(); menuUsedAsModifier = true }
			if(rightGripDown && !comboGripWasDown)
			{
				tuning.headMode = HeadMode.values()[(tuning.headMode.ordinal + 1) % HeadMode.values().size]
				peekReference = null
				onNotice?.invoke(tuning.headMode.label)
				menuUsedAsModifier = true
			}
			comboTriggerWasDown = rightTriggerDown
			comboGripWasDown = rightGripDown
			if(justPressed and XrFrame.BTN_A != 0)
			{
				macro.start(ButtonMacro.egoView(), nowNs)
				onNotice?.invoke("Trying first person")
				menuUsedAsModifier = true
			}
			if(justPressed and XrFrame.BTN_Y != 0)
			{
				menuUsedAsModifier = true
				onOpenMenu?.invoke()
			}
		}
		else
		{
			if(frame.pressed(XrFrame.BTN_A)) buttons = buttons or ControllerState.BUTTON_CROSS
			if(frame.pressed(XrFrame.BTN_B)) buttons = buttons or ControllerState.BUTTON_MOON
			if(frame.pressed(XrFrame.BTN_X)) buttons = buttons or ControllerState.BUTTON_BOX
			if(frame.pressed(XrFrame.BTN_Y)) buttons = buttons or ControllerState.BUTTON_PYRAMID
			if(frame.pressed(XrFrame.BTN_LSTICK)) buttons = buttons or ControllerState.BUTTON_L3
			if(frame.pressed(XrFrame.BTN_RSTICK)) buttons = buttons or ControllerState.BUTTON_R3
		}
		if(menu)
		{
			// While the menu button is held, grips and the right trigger are combinations, not game buttons.
			if(frame.leftGrip > 0.6f) { buttons = buttons or ControllerState.BUTTON_SHARE; menuUsedAsModifier = true }
		}
		else
		{
			comboTriggerWasDown = false
			comboGripWasDown = false
			if(frame.leftGrip > 0.6f) buttons = buttons or ControllerState.BUTTON_L1
			if(frame.rightGrip > 0.6f) buttons = buttons or ControllerState.BUTTON_R1
		}

		state.buttons = state.buttons or buttons or macro.buttons(nowNs)
		state.l2State = if(menu) 0U else (frame.leftTrigger.coerceIn(0f, 1f) * 255f).toInt().toUByte()
		state.r2State = if(menu) 0U else (frame.rightTrigger.coerceIn(0f, 1f) * 255f).toInt().toUByte()
		state.leftX = stick(lx)
		state.leftY = stick(ly)

		val (lookX, lookY) = look(frame, dt)
		state.rightX = stick((if(menu) 0f else frame.rightX) + lookX)
		state.rightY = stick((if(menu) 0f else -frame.rightY) + lookY)
		return state
	}

	/** A panel is open: nothing reaches the game, the controllers navigate the panel. */
	private fun mapModal(frame: XrFrame, menu: Boolean, justPressed: Int, nowNs: Long): ControllerState
	{
		suppressUntilRelease = true
		// The menu button closes the panel on press. Its release must not count as Options later.
		if(menu && !menuWasDown)
			onNav?.invoke(Nav.BACK)
		menuWasDown = menu
		menuUsedAsModifier = true
		optionsUntilNs = 0L
		if(helpHeld)
		{
			helpHeld = false
			onHelp?.invoke(false)
		}
		if(justPressed and XrFrame.BTN_A != 0)
			onNav?.invoke(Nav.SELECT)
		if(justPressed and (XrFrame.BTN_B or XrFrame.BTN_Y) != 0)
			onNav?.invoke(Nav.BACK)

		// Either stick moves through the panel, with key repeat while held.
		val x = if(abs(frame.leftX) >= abs(frame.rightX)) frame.leftX else frame.rightX
		val y = if(abs(frame.leftY) >= abs(frame.rightY)) frame.leftY else frame.rightY
		val direction = when
		{
			abs(y) > NAV_THRESHOLD && abs(y) >= abs(x) -> if(y > 0) Nav.UP else Nav.DOWN
			abs(x) > NAV_THRESHOLD -> if(x > 0) Nav.RIGHT else Nav.LEFT
			else -> null
		}
		if(direction == null)
			navDirection = null
		else if(direction != navDirection)
		{
			navDirection = direction
			navNextNs = nowNs + NAV_FIRST_REPEAT_NS
			onNav?.invoke(direction)
		}
		else if(nowNs >= navNextNs)
		{
			navNextNs = nowNs + NAV_REPEAT_NS
			onNav?.invoke(direction)
		}

		// The head camera starts fresh when the panel closes, without a jump.
		lastHead = null
		lastHand = null
		rateX = 0f
		rateY = 0f
		peekReference = null
		return ControllerState()
	}

	/** Rotation of head or hand as deflection of the right stick. */
	private fun look(frame: XrFrame, dt: Float): Pair<Float, Float>
	{
		val head = if(frame.valid and XrFrame.VALID_HEAD != 0) frame.head else null
		val hand = if(frame.valid and XrFrame.VALID_RIGHT != 0) frame.rightHand else null
		val aiming = tuning.handAim && frame.leftTrigger > 0.3f && hand != null

		if(!aiming && tuning.headMode == HeadMode.PEEK && head != null)
		{
			lastHead = head
			lastHand = hand
			rateX = 0f
			rateY = 0f
			return peek(head)
		}

		val current = if(aiming) hand else head
		val previous = if(aiming) lastHand else lastHead
		lastHead = head
		lastHand = hand

		if(current == null || previous == null || dt <= 0f || (!aiming && tuning.headMode != HeadMode.FOLLOW))
		{
			rateX = 0f
			rateY = 0f
			return Pair(0f, 0f)
		}

		var dYaw = current.first - previous.first
		if(dYaw > PI) dYaw -= (2 * PI).toFloat()
		if(dYaw < -PI) dYaw += (2 * PI).toFloat()
		val dPitch = current.second - previous.second

		val toDeg = (180.0 / PI).toFloat()
		val k = tuning.smoothing.coerceIn(0f, 0.95f)
		rateX = rateX * k + (dYaw / dt * toDeg) * (1f - k)
		rateY = rateY * k + (dPitch / dt * toDeg) * (1f - k)

		// Head up = camera up = stick up = negative.
		return Pair(rateToStick(rateX), -rateToStick(rateY))
	}

	/** View direction at which the camera looks straight ahead. Reset when recentering. */
	private var peekReference: Pair<Float, Float>? = null

	fun resetPeekReference() { peekReference = null }

	/** Peek mode: the head is a joystick. Distance from the center holds the stick. */
	private fun peek(head: Pair<Float, Float>): Pair<Float, Float>
	{
		val reference = peekReference ?: head.also { peekReference = it }
		var yaw = head.first - reference.first
		if(yaw > PI) yaw -= (2 * PI).toFloat()
		if(yaw < -PI) yaw += (2 * PI).toFloat()
		val toDeg = (180.0 / PI).toFloat()
		fun curve(deg: Float, dead: Float, full: Float): Float
		{
			val a = abs(deg)
			if(a < dead)
				return 0f
			val share = ((a - dead) / (full - dead)).coerceIn(0f, 1f)
			// Ramp up gently so the transition out of the rest zone does not jerk.
			return sign(deg) * (tuning.minStick + (1f - tuning.minStick) * share * share)
		}
		val x = curve(yaw * toDeg, tuning.peekDeadDeg, tuning.peekFullDeg)
		val y = -curve((head.second - reference.second) * toDeg, tuning.peekDeadDeg * 0.8f, tuning.peekFullDeg * 0.7f)
		return Pair(x, y)
	}

	private fun rateToStick(degPerSec: Float): Float
	{
		val a = abs(degPerSec)
		if(a < tuning.deadDegPerSec)
			return 0f
		val share = ((a - tuning.deadDegPerSec) / (tuning.fullStickDegPerSec - tuning.deadDegPerSec)).coerceIn(0f, 1f)
		return sign(degPerSec) * (tuning.minStick + (1f - tuning.minStick) * share)
	}

	private fun stick(v: Float): Short = (v.coerceIn(-1f, 1f) * Short.MAX_VALUE).toInt().toShort()
}

/**
 * Plays a fixed button sequence with exact timing.
 * Each step holds its buttons for the given duration.
 */
class ButtonMacro
{
	data class Step(val buttons: UInt, val durationMs: Int)

	private var steps: List<Step> = emptyList()
	private var startNs = 0L

	val running get() = steps.isNotEmpty()

	@Synchronized
	fun start(steps: List<Step>, nowNs: Long)
	{
		this.steps = steps
		startNs = nowNs
	}

	@Synchronized
	fun buttons(nowNs: Long): UInt
	{
		if(steps.isEmpty())
			return 0U
		var t = (nowNs - startNs) / 1_000_000L
		for(step in steps)
		{
			if(t < step.durationMs)
				return step.buttons
			t -= step.durationMs
		}
		steps = emptyList()
		return 0U
	}

	companion object
	{
		/**
		 * Reads a button sequence from text, for adjusting the timing without a rebuild.
		 * Form: "U:120,_:900,O:70,T:45,_:45". Letters can be combined ("OT:60").
		 * U D L R D-pad, X Cross, O Circle, S Square, Y Triangle, T Touchpad,
		 * P Options, 1 L1, 2 R1, _ nothing.
		 */
		fun parse(spec: String): List<Step> = spec.split(",").mapNotNull { part ->
			val pieces = part.trim().split(":")
			val ms = pieces.getOrNull(1)?.toIntOrNull() ?: return@mapNotNull null
			var buttons = 0U
			for(c in pieces[0])
				buttons = buttons or when(c)
				{
					'U' -> ControllerState.BUTTON_DPAD_UP
					'D' -> ControllerState.BUTTON_DPAD_DOWN
					'L' -> ControllerState.BUTTON_DPAD_LEFT
					'R' -> ControllerState.BUTTON_DPAD_RIGHT
					'X' -> ControllerState.BUTTON_CROSS
					'O' -> ControllerState.BUTTON_MOON
					'S' -> ControllerState.BUTTON_BOX
					'Y' -> ControllerState.BUTTON_PYRAMID
					'T' -> ControllerState.BUTTON_TOUCHPAD
					'P' -> ControllerState.BUTTON_OPTIONS
					'1' -> ControllerState.BUTTON_L1
					'2' -> ControllerState.BUTTON_R1
					else -> 0U
				}
			Step(buttons, ms)
		}

		/**
		 * First person in GTA 6, as of 24.11.2026: in the car, pull out the phone (D-pad up),
		 * put it away with Circle and press the camera button exactly once while putting it away.
		 * Requirement in the game: touchpad button changed from "Map" to "Camera".
		 *
		 * Measured in the game: the camera button must come 150 ms after the Circle press starts.
		 * Simultaneous with Circle is too early, holding the camera button continuously misses the window.
		 */
		fun egoView(phoneWaitMs: Int = 1800, circleMs: Int = 100, gapMs: Int = 50, cameraMs: Int = 80): List<Step> = listOf(
			Step(ControllerState.BUTTON_DPAD_UP, 150),
			Step(0U, phoneWaitMs),
			Step(ControllerState.BUTTON_MOON, circleMs),
			Step(0U, gapMs),
			Step(ControllerState.BUTTON_TOUCHPAD, cameraMs)
		)
	}
}
