// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki.vr

import com.metallic.chiaki.lib.ControllerState
import org.junit.Assert.*
import org.junit.Test

class VrInputMapperTest
{
	private val ms = 1_000_000L

	/** Builds the float array the XR layer sends, see viecity-xr.cpp. */
	private fun frame(
		buttons: Int = 0,
		lx: Float = 0f, ly: Float = 0f, rx: Float = 0f, ry: Float = 0f,
		lt: Float = 0f, rt: Float = 0f, lg: Float = 0f, rg: Float = 0f
	): XrFrame
	{
		val f = FloatArray(31)
		// Head and hands looking straight ahead
		f[3] = 1f; f[10] = 1f; f[17] = 1f
		f[21] = lx; f[22] = ly; f[23] = rx; f[24] = ry
		f[25] = lt; f[26] = rt; f[27] = lg; f[28] = rg
		f[29] = buttons.toFloat()
		f[30] = 7f
		return XrFrame(f)
	}

	@Test
	fun faceButtons_mapToDualSense()
	{
		val mapper = VrInputMapper()
		val state = mapper.map(frame(buttons = XrFrame.BTN_A or XrFrame.BTN_Y), 1 * ms)
		assertEquals(ControllerState.BUTTON_CROSS or ControllerState.BUTTON_PYRAMID, state.buttons)
	}

	@Test
	fun shortMenuPress_sendsOptions()
	{
		val mapper = VrInputMapper()
		mapper.map(frame(buttons = XrFrame.BTN_MENU), 1000 * ms)
		val state = mapper.map(frame(), 1100 * ms)
		assertTrue(state.buttons and ControllerState.BUTTON_OPTIONS != 0U)
	}

	@Test
	fun longMenuHoldForHelp_doesNotSendOptions()
	{
		val mapper = VrInputMapper()
		var helpShown = false
		mapper.onHelp = { helpShown = it || helpShown }
		mapper.map(frame(buttons = XrFrame.BTN_MENU), 1000 * ms)
		mapper.map(frame(buttons = XrFrame.BTN_MENU), 1500 * ms)
		assertTrue(helpShown)
		val state = mapper.map(frame(), 1600 * ms)
		assertEquals(0U, state.buttons and ControllerState.BUTTON_OPTIONS)
	}

	@Test
	fun menuPlusY_opensSettingsWithoutOptions()
	{
		val mapper = VrInputMapper()
		var opened = 0
		mapper.onOpenMenu = { opened++ }
		mapper.map(frame(buttons = XrFrame.BTN_MENU), 1000 * ms)
		val state = mapper.map(frame(buttons = XrFrame.BTN_MENU or XrFrame.BTN_Y), 1050 * ms)
		assertEquals(1, opened)
		assertEquals(0U, state.buttons and ControllerState.BUTTON_PYRAMID)
		val after = mapper.map(frame(), 1100 * ms)
		assertEquals(0U, after.buttons and ControllerState.BUTTON_OPTIONS)
	}

	@Test
	fun modal_sendsNeutralStateAndNavigates()
	{
		val mapper = VrInputMapper()
		val navs = mutableListOf<Nav>()
		mapper.onNav = { navs.add(it) }
		mapper.modal = true
		val state = mapper.map(frame(buttons = XrFrame.BTN_A, ly = 1f, rt = 1f), 1000 * ms)
		assertEquals(ControllerState(), state)
		assertEquals(listOf(Nav.SELECT, Nav.UP), navs)
	}

	@Test
	fun modal_stickRepeatsWhileHeld()
	{
		val mapper = VrInputMapper()
		val navs = mutableListOf<Nav>()
		mapper.onNav = { navs.add(it) }
		mapper.modal = true
		mapper.map(frame(lx = 1f), 1000 * ms)
		mapper.map(frame(lx = 1f), 1200 * ms)   // before the first repeat
		mapper.map(frame(lx = 1f), 1430 * ms)   // first repeat
		mapper.map(frame(lx = 1f), 1570 * ms)   // next repeat
		assertEquals(listOf(Nav.RIGHT, Nav.RIGHT, Nav.RIGHT), navs)
	}

	@Test
	fun afterModal_buttonStillHeldDoesNotReachGame()
	{
		val mapper = VrInputMapper()
		mapper.modal = true
		mapper.map(frame(buttons = XrFrame.BTN_A), 1000 * ms)
		mapper.modal = false
		val held = mapper.map(frame(buttons = XrFrame.BTN_A), 1020 * ms)
		assertEquals(0U, held.buttons)
		mapper.map(frame(), 1040 * ms)
		val pressedAgain = mapper.map(frame(buttons = XrFrame.BTN_A), 1060 * ms)
		assertEquals(ControllerState.BUTTON_CROSS, pressedAgain.buttons)
	}

	@Test
	fun settings_copyIntoTuning()
	{
		val settings = VrSettings(headMode = HeadMode.PEEK, headSpeed = 90f, handAim = false)
		val tuning = VrTuning()
		settings.applyTo(tuning)
		assertEquals(HeadMode.PEEK, tuning.headMode)
		assertEquals(90f, tuning.fullStickDegPerSec, 0.001f)
		assertFalse(tuning.handAim)
	}
}
