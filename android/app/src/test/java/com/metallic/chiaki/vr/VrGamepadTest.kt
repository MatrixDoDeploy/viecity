// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki.vr

import android.view.KeyEvent
import com.metallic.chiaki.lib.ControllerState
import org.junit.Assert.*
import org.junit.Test

class VrGamepadTest
{
	private val ms = 1_000_000L

	@Test
	fun inactiveGamepad_sendsNothing()
	{
		val pad = VrGamepad()
		assertFalse(pad.active)
		assertEquals(ControllerState(), pad.state(0))
	}

	@Test
	fun buttonsAndSticks_reachTheConsole()
	{
		val pad = VrGamepad()
		pad.key(KeyEvent.KEYCODE_BUTTON_A, true, 1 * ms)
		pad.motion(1f, 0f, 0f, -1f, 0f, 0.5f, 0f, -1f)
		val s = pad.state(2 * ms)
		assertEquals(ControllerState.BUTTON_CROSS or ControllerState.BUTTON_DPAD_UP, s.buttons)
		assertEquals(Short.MAX_VALUE, s.leftX)
		assertEquals((-Short.MAX_VALUE).toShort(), s.rightY)
		assertEquals(127, s.r2State.toInt())
		pad.key(KeyEvent.KEYCODE_BUTTON_A, false, 3 * ms)
		pad.motion(0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f)
		assertEquals(0U, pad.state(4 * ms).buttons)
	}

	@Test
	fun psTap_sendsPsButtonBriefly()
	{
		val pad = VrGamepad()
		pad.key(KeyEvent.KEYCODE_BUTTON_MODE, true, 1000 * ms)
		assertEquals(0U, pad.state(1050 * ms).buttons)
		pad.key(KeyEvent.KEYCODE_BUTTON_MODE, false, 1100 * ms)
		assertEquals(ControllerState.BUTTON_PS, pad.state(1150 * ms).buttons)
		assertEquals(0U, pad.state(1300 * ms).buttons)
	}

	@Test
	fun psPlusTriangle_opensMenuWithoutPressingAnything()
	{
		val pad = VrGamepad()
		var menus = 0
		pad.onOpenMenu = { menus++ }
		pad.key(KeyEvent.KEYCODE_BUTTON_MODE, true, 1000 * ms)
		pad.key(KeyEvent.KEYCODE_BUTTON_Y, true, 1050 * ms)
		assertEquals(1, menus)
		assertEquals(0U, pad.state(1060 * ms).buttons)
		pad.key(KeyEvent.KEYCODE_BUTTON_Y, false, 1100 * ms)
		pad.key(KeyEvent.KEYCODE_BUTTON_MODE, false, 1150 * ms)
		assertEquals(0U, pad.state(1200 * ms).buttons)
	}

	@Test
	fun longPsHold_isNotAPsPress()
	{
		val pad = VrGamepad()
		pad.key(KeyEvent.KEYCODE_BUTTON_MODE, true, 1000 * ms)
		pad.key(KeyEvent.KEYCODE_BUTTON_MODE, false, 2000 * ms)
		assertEquals(0U, pad.state(2050 * ms).buttons)
	}

	@Test
	fun psPlusCreate_pressesTouchpad()
	{
		val pad = VrGamepad()
		pad.key(KeyEvent.KEYCODE_BUTTON_MODE, true, 1000 * ms)
		pad.key(KeyEvent.KEYCODE_BUTTON_SELECT, true, 1050 * ms)
		assertEquals(ControllerState.BUTTON_TOUCHPAD, pad.state(1100 * ms).buttons)
	}

	@Test
	fun modal_navigatesAndKeepsConsoleNeutral()
	{
		val pad = VrGamepad()
		val navs = mutableListOf<Nav>()
		pad.onNav = { navs.add(it) }
		pad.modal = true
		pad.key(KeyEvent.KEYCODE_BUTTON_A, true, 1 * ms)
		pad.motion(0f, -1f, 0f, 0f, 0f, 0f, 0f, 0f)   // stick up
		pad.motion(0f, -1f, 0f, 0f, 0f, 0f, 0f, 0f)   // still up: no repeat
		pad.motion(0f, 0f, 0f, 0f, 0f, 0f, 1f, 0f)    // d-pad right
		pad.key(KeyEvent.KEYCODE_BUTTON_B, true, 2 * ms)
		assertEquals(listOf(Nav.SELECT, Nav.UP, Nav.RIGHT, Nav.BACK), navs)
		assertEquals(ControllerState(), pad.state(3 * ms))
	}

	@Test
	fun afterModal_heldButtonDoesNotReachConsole()
	{
		val pad = VrGamepad()
		pad.modal = true
		pad.key(KeyEvent.KEYCODE_BUTTON_A, true, 1 * ms)
		pad.modal = false
		assertEquals(0U, pad.state(2 * ms).buttons)
		pad.key(KeyEvent.KEYCODE_BUTTON_A, false, 3 * ms)
		assertEquals(0U, pad.state(4 * ms).buttons)
		pad.key(KeyEvent.KEYCODE_BUTTON_A, true, 5 * ms)
		assertEquals(ControllerState.BUTTON_CROSS, pad.state(6 * ms).buttons)
	}

	@Test
	fun swapCrossMoon_isHonoured()
	{
		val pad = VrGamepad(swapCrossMoon = true)
		pad.key(KeyEvent.KEYCODE_BUTTON_A, true, 1 * ms)
		assertEquals(ControllerState.BUTTON_MOON, pad.state(2 * ms).buttons)
	}

	@Test
	fun unknownKey_isLeftAlone()
	{
		val pad = VrGamepad()
		assertFalse(pad.key(KeyEvent.KEYCODE_VOLUME_UP, true, 1 * ms))
		assertFalse(pad.active)
	}
}
