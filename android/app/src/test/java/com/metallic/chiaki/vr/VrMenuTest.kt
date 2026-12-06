// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki.vr

import com.metallic.chiaki.lib.Codec
import com.metallic.chiaki.lib.ConnectVideoProfile
import com.metallic.chiaki.lib.ControllerState
import org.junit.Assert.*
import org.junit.Test

class VrMenuTest
{
	@Test
	fun menu_wrapsAroundAndChangesValues()
	{
		var value = 0
		var actions = 0
		val menu = VrMenu(listOf(
			VrMenuItem({ "value" }, { "$value" }, change = { value += it }),
			VrMenuItem({ "action" }, select = { actions++ }),
			VrMenuItem({ "close" }, select = {}, closes = true)
		))
		assertTrue(menu.nav(Nav.UP))
		assertEquals(2, menu.index)
		assertTrue(menu.nav(Nav.DOWN))
		assertEquals(0, menu.index)
		menu.nav(Nav.RIGHT); menu.nav(Nav.RIGHT); menu.nav(Nav.LEFT)
		assertEquals(1, value)
		menu.nav(Nav.SELECT)
		assertEquals(2, value)
		menu.nav(Nav.DOWN)
		assertTrue(menu.nav(Nav.SELECT))
		assertEquals(1, actions)
		menu.nav(Nav.DOWN)
		assertFalse(menu.nav(Nav.SELECT))
	}

	@Test
	fun menu_backCloses()
	{
		var backs = 0
		val menu = VrMenu(listOf(VrMenuItem({ "x" })), onBack = { backs++ })
		assertFalse(menu.nav(Nav.BACK))
		assertEquals(1, backs)
	}

	@Test
	fun pin_digitsWrapAndConfirm()
	{
		var entered: String? = null
		val pin = VrPinEntry(onDone = { entered = it }, onCancel = {})
		pin.nav(Nav.DOWN)                   // 9
		pin.nav(Nav.RIGHT); pin.nav(Nav.UP) // 1
		pin.nav(Nav.RIGHT); pin.nav(Nav.RIGHT); pin.nav(Nav.RIGHT) // stays at the last digit
		pin.nav(Nav.UP); pin.nav(Nav.UP)    // 2
		assertFalse(pin.nav(Nav.SELECT))
		assertEquals("9102", entered)
	}

	@Test
	fun message_withoutActionStaysOpen()
	{
		val message = VrMessage("t", listOf("b"))
		assertTrue(message.nav(Nav.SELECT))
		assertTrue(message.nav(Nav.BACK))
		var left = false
		val leaving = VrMessage("t", listOf("b"), onBack = { left = true })
		assertFalse(leaving.nav(Nav.BACK))
		assertTrue(left)
	}

	@Test
	fun quality1440_usesH265()
	{
		val base = ConnectVideoProfile(1920, 1080, 60, 30000, Codec.CODEC_H264)
		val q = VrQuality.Q1440.apply(base)
		assertEquals(2560, q.width)
		assertEquals(1440, q.height)
		assertEquals(Codec.CODEC_H265, q.codec)
		assertSame(base, VrQuality.AUTO.apply(base))
	}

	@Test
	fun presets_andSensitivityLevels()
	{
		val s = VrSettings()
		s.applyPreset(VrPreset.DRIVING)
		assertEquals(HeadMode.PEEK, s.headMode)
		s.applyPreset(VrPreset.ROOM)
		assertEquals(VrEnvironment.ROOM, s.environment)
		for(level in 1..10)
		{
			s.headSpeed = VrSettings.speedForLevel(level)
			assertEquals(level, s.sensitivityLevel)
		}
		s.screenAngle = 99f
		s.clamp()
		assertEquals(VrSettings.ANGLE_MAX, s.screenAngle, 0.001f)
	}

	@Test
	fun firstPersonMacro_pressesCameraAfterCircle()
	{
		val steps = ButtonMacro.egoView()
		val circle = steps.indexOfFirst { it.buttons == ControllerState.BUTTON_MOON }
		val camera = steps.indexOfFirst { it.buttons == ControllerState.BUTTON_TOUCHPAD }
		assertTrue(circle in 0 until camera)
		// Measured on the game: the camera press starts 150 ms after the circle press starts.
		val gap = steps.subList(circle, camera).sumOf { it.durationMs }
		assertEquals(150, gap)
	}

	@Test
	fun macroParse_combinesLetters()
	{
		val steps = ButtonMacro.parse("OT:60,_:20,bad,U:5")
		assertEquals(3, steps.size)
		assertEquals(ControllerState.BUTTON_MOON or ControllerState.BUTTON_TOUCHPAD, steps[0].buttons)
		assertEquals(0U, steps[1].buttons)
		assertEquals(5, steps[2].durationMs)
	}
}
