// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki.vr

import android.view.KeyEvent
import com.metallic.chiaki.lib.ControllerState
import org.junit.Assert.*
import org.junit.Assert.assertTrue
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
	fun createTap_sendsCreate()
	{
		val pad = VrGamepad()
		pad.key(KeyEvent.KEYCODE_BUTTON_SELECT, true, 1000 * ms)
		assertEquals(0U, pad.state(1050 * ms).buttons)
		pad.key(KeyEvent.KEYCODE_BUTTON_SELECT, false, 1100 * ms)
		assertEquals(ControllerState.BUTTON_SHARE, pad.state(1150 * ms).buttons)
	}

	@Test
	fun createHeld_isTheVrModifier()
	{
		val pad = VrGamepad()
		var menus = 0
		var firstPerson = 0
		pad.onOpenMenu = { menus++ }
		pad.onFirstPerson = { firstPerson++ }
		pad.key(KeyEvent.KEYCODE_BUTTON_SELECT, true, 1000 * ms)
		pad.key(KeyEvent.KEYCODE_BUTTON_Y, true, 1050 * ms)
		pad.key(KeyEvent.KEYCODE_BUTTON_Y, false, 1080 * ms)
		pad.key(KeyEvent.KEYCODE_BUTTON_A, true, 1100 * ms)
		pad.key(KeyEvent.KEYCODE_BUTTON_START, true, 1120 * ms)
		assertEquals(1, menus)
		assertEquals(1, firstPerson)
		assertEquals(ControllerState.BUTTON_TOUCHPAD, pad.state(1130 * ms).buttons)
		pad.key(KeyEvent.KEYCODE_BUTTON_SELECT, false, 1200 * ms)
		assertEquals(0U, pad.state(1400 * ms).buttons and ControllerState.BUTTON_SHARE)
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
	fun touchpadClick_reachesConsole()
	{
		val pad = VrGamepad()
		pad.touchpad(true)
		assertEquals(ControllerState.BUTTON_TOUCHPAD, pad.state(1 * ms).buttons)
		pad.touchpad(false)
		assertEquals(0U, pad.state(2 * ms).buttons)
	}

	@Test
	fun touchpadClick_comesWithAFinger()
	{
		val pad = VrGamepad()
		pad.touchpad(true)
		val clicked = pad.state(1 * ms).touches
		assertTrue(clicked[0].id >= 0)
		assertEquals(960, clicked[0].x.toInt())
		pad.touchpad(false)
		assertTrue(pad.state(2 * ms).touches.all { it.id < 0 })

		pad.touchpadFingers(listOf(TouchpadFinger(7, 100, 200)))
		pad.touchpad(true)
		val real = pad.state(3 * ms).touches
		assertEquals(7, real[0].id.toInt())
		assertEquals(100, real[0].x.toInt())
		assertEquals(-1, real[1].id.toInt())
	}

	@Test
	fun unknownKey_isLeftAlone()
	{
		val pad = VrGamepad()
		assertFalse(pad.key(KeyEvent.KEYCODE_VOLUME_UP, true, 1 * ms))
		assertFalse(pad.active)
	}
}
