// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki.vr

import android.view.KeyEvent
import com.metallic.chiaki.lib.ControllerState
import kotlin.math.abs

/**
 * A Bluetooth gamepad paired with the Quest, usually a DualSense. Its buttons go to the console
 * together with the head camera from the headset, so the PS5 still sees one single controller
 * and does not ask for a second account.
 *
 * The PS button doubles as the VR modifier, like the left menu button on the Touch controllers:
 *  PS tap                -> PS button on the console
 *  PS held               -> help panel
 *  PS + Triangle         -> VR settings
 *  PS + Cross            -> first person button sequence
 *  PS + Circle           -> recenter the screen
 *  PS + Square           -> head camera mode
 *  PS + Create           -> touchpad button
 *  PS + R1 / L1          -> screen larger / smaller
 *
 * While a panel is open the console gets a neutral controller and the gamepad navigates the panel:
 * D-pad or left stick moves, Cross confirms, Circle, Triangle, Options or PS go back.
 *
 * Key and motion events arrive on the main thread, state() is read on the XR thread.
 */
class VrGamepad(var swapCrossMoon: Boolean = false)
{
	companion object
	{
		private const val PS_TAP_NS = 450_000_000L
		private const val PS_PULSE_NS = 150_000_000L
		private const val TOUCHPAD_PULSE_NS = 120_000_000L
		private const val NAV_THRESHOLD = 0.6f
	}

	var onNav: ((Nav) -> Unit)? = null
	var onOpenMenu: (() -> Unit)? = null
	var onFirstPerson: (() -> Unit)? = null
	var onRecenter: (() -> Unit)? = null
	var onHeadMode: (() -> Unit)? = null
	/** +1 larger, -1 smaller */
	var onZoom: ((Int) -> Unit)? = null
	/** Called on PS down and up, so the caller can show the help after a short hold. */
	var onPsHeld: ((Boolean) -> Unit)? = null

	/** True while a panel is open. */
	@Volatile var modal = false
		set(value)
		{
			if(field && !value)
				suppressUntilRelease = true
			field = value
		}

	/** Set once the gamepad sent anything. Until then it is left out entirely. */
	@Volatile var active = false
		private set

	private val keys = ControllerState()
	private val motion = ControllerState()
	private var psHeld = false
	private var psUsedAsModifier = false
	private var psDownNs = 0L
	private var psPulseUntilNs = 0L
	private var touchpadPulseUntilNs = 0L
	private var suppressUntilRelease = false
	private var stickNav: Nav? = null
	private var hatNav: Nav? = null

	/** Returns true when the key belonged to the gamepad. */
	@Synchronized
	fun key(keyCode: Int, down: Boolean, nowNs: Long): Boolean
	{
		val button = buttonFor(keyCode)
		val isTrigger = keyCode == KeyEvent.KEYCODE_BUTTON_L2 || keyCode == KeyEvent.KEYCODE_BUTTON_R2
		if(button == null && !isTrigger)
			return false
		active = true

		if(button == ControllerState.BUTTON_PS)
		{
			handlePs(down, nowNs)
			return true
		}

		if(modal)
		{
			if(down)
				when(button)
				{
					ControllerState.BUTTON_CROSS -> onNav?.invoke(Nav.SELECT)
					ControllerState.BUTTON_MOON, ControllerState.BUTTON_PYRAMID, ControllerState.BUTTON_OPTIONS -> onNav?.invoke(Nav.BACK)
					else -> {}
				}
			track(keyCode, button, down)
			return true
		}

		if(psHeld && down && button != null && combo(button, nowNs))
		{
			psUsedAsModifier = true
			// The combo button itself does not reach the console.
			return true
		}

		track(keyCode, button, down)
		return true
	}

	/** Axes of a joystick motion event. Returns true when it was used. */
	@Synchronized
	fun motion(lx: Float, ly: Float, rx: Float, ry: Float, lt: Float, rt: Float, hatX: Float, hatY: Float): Boolean
	{
		active = true
		fun Float.signed() = (coerceIn(-1f, 1f) * Short.MAX_VALUE).toInt().toShort()
		fun Float.unsigned() = (coerceIn(0f, 1f) * 255f).toInt().toUByte()
		motion.leftX = lx.signed()
		motion.leftY = ly.signed()
		motion.rightX = rx.signed()
		motion.rightY = ry.signed()
		motion.l2State = lt.unsigned()
		motion.r2State = rt.unsigned()
		motion.buttons =
			(if(hatX > 0.5f) ControllerState.BUTTON_DPAD_RIGHT else 0U) or
			(if(hatX < -0.5f) ControllerState.BUTTON_DPAD_LEFT else 0U) or
			(if(hatY > 0.5f) ControllerState.BUTTON_DPAD_DOWN else 0U) or
			(if(hatY < -0.5f) ControllerState.BUTTON_DPAD_UP else 0U)

		if(modal)
		{
			// One step per push; Android y points down.
			hatNav = edge(hatNav, direction(hatX, hatY, 0.5f))
			stickNav = edge(stickNav, direction(lx, ly, NAV_THRESHOLD))
		}
		return true
	}

	/** What the console should see from the gamepad right now. XR thread. */
	@Synchronized
	fun state(nowNs: Long): ControllerState
	{
		if(!active || modal)
			return ControllerState()
		val state = keys or motion
		// Some gamepads send the triggers only as keys, others as axes too: prefer the analog value.
		if(motion.l2State > 0U) state.l2State = motion.l2State
		if(motion.r2State > 0U) state.r2State = motion.r2State
		if(suppressUntilRelease)
		{
			val held = state.buttons != 0U || state.l2State > 20U || state.r2State > 20U
			if(held)
				return ControllerState()
			suppressUntilRelease = false
		}
		if(nowNs < psPulseUntilNs)
			state.buttons = state.buttons or ControllerState.BUTTON_PS
		if(nowNs < touchpadPulseUntilNs)
			state.buttons = state.buttons or ControllerState.BUTTON_TOUCHPAD
		return state
	}

	private fun handlePs(down: Boolean, nowNs: Long)
	{
		if(down)
		{
			if(psHeld)
				return  // key repeat
			psHeld = true
			psUsedAsModifier = false
			psDownNs = nowNs
			if(modal)
			{
				psUsedAsModifier = true
				onNav?.invoke(Nav.BACK)
			}
			onPsHeld?.invoke(true)
			return
		}
		psHeld = false
		onPsHeld?.invoke(false)
		// A short tap that was not part of a combo is the PS button for the console.
		if(!psUsedAsModifier && !modal && nowNs - psDownNs <= PS_TAP_NS)
			psPulseUntilNs = nowNs + PS_PULSE_NS
	}

	private fun combo(button: UInt, nowNs: Long): Boolean
	{
		when(button)
		{
			ControllerState.BUTTON_PYRAMID -> onOpenMenu?.invoke()
			ControllerState.BUTTON_CROSS -> onFirstPerson?.invoke()
			ControllerState.BUTTON_MOON -> onRecenter?.invoke()
			ControllerState.BUTTON_BOX -> onHeadMode?.invoke()
			ControllerState.BUTTON_SHARE -> touchpadPulseUntilNs = nowNs + TOUCHPAD_PULSE_NS
			ControllerState.BUTTON_R1 -> onZoom?.invoke(1)
			ControllerState.BUTTON_L1 -> onZoom?.invoke(-1)
			else -> return false
		}
		return true
	}

	private fun track(keyCode: Int, button: UInt?, down: Boolean)
	{
		when(keyCode)
		{
			KeyEvent.KEYCODE_BUTTON_L2 -> keys.l2State = if(down) 255U else 0U
			KeyEvent.KEYCODE_BUTTON_R2 -> keys.r2State = if(down) 255U else 0U
		}
		if(button != null)
			keys.buttons = if(down) keys.buttons or button else keys.buttons and button.inv()
	}

	private fun buttonFor(keyCode: Int): UInt? = when(keyCode)
	{
		KeyEvent.KEYCODE_BUTTON_A -> if(swapCrossMoon) ControllerState.BUTTON_MOON else ControllerState.BUTTON_CROSS
		KeyEvent.KEYCODE_BUTTON_B -> if(swapCrossMoon) ControllerState.BUTTON_CROSS else ControllerState.BUTTON_MOON
		KeyEvent.KEYCODE_BUTTON_X -> if(swapCrossMoon) ControllerState.BUTTON_PYRAMID else ControllerState.BUTTON_BOX
		KeyEvent.KEYCODE_BUTTON_Y -> if(swapCrossMoon) ControllerState.BUTTON_BOX else ControllerState.BUTTON_PYRAMID
		KeyEvent.KEYCODE_BUTTON_L1 -> ControllerState.BUTTON_L1
		KeyEvent.KEYCODE_BUTTON_R1 -> ControllerState.BUTTON_R1
		KeyEvent.KEYCODE_BUTTON_THUMBL -> ControllerState.BUTTON_L3
		KeyEvent.KEYCODE_BUTTON_THUMBR -> ControllerState.BUTTON_R3
		KeyEvent.KEYCODE_BUTTON_SELECT -> ControllerState.BUTTON_SHARE
		KeyEvent.KEYCODE_BUTTON_START -> ControllerState.BUTTON_OPTIONS
		KeyEvent.KEYCODE_BUTTON_MODE, KeyEvent.KEYCODE_BUTTON_C -> ControllerState.BUTTON_PS
		else -> null
	}

	private fun direction(x: Float, y: Float, threshold: Float): Nav? = when
	{
		abs(y) > threshold && abs(y) >= abs(x) -> if(y < 0) Nav.UP else Nav.DOWN
		abs(x) > threshold -> if(x > 0) Nav.RIGHT else Nav.LEFT
		else -> null
	}

	/** Fires onNav when a direction starts, not while it is held. */
	private fun edge(previous: Nav?, current: Nav?): Nav?
	{
		if(current != null && current != previous)
			onNav?.invoke(current)
		return current
	}
}
