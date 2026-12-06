// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki.vr

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VrDualSenseTest
{
	private fun report(): ByteArray = ByteArray(64).also {
		it[0] = 0x01
		it[1] = 128.toByte(); it[2] = 128.toByte(); it[3] = 128.toByte(); it[4] = 128.toByte()
		it[8] = 0x08   // hat released
	}

	@Test
	fun idleReportHasNothingPressed()
	{
		val input = DualSenseInput.parse(report(), 64)!!
		assertTrue(input.keys.isEmpty())
		assertEquals(0f, input.hatX, 0f)
		assertEquals(0f, input.hatY, 0f)
		assertEquals(0f, input.lx, 0.01f)
		assertEquals(false, input.touchpad)
	}

	@Test
	fun buttonsAndHat()
	{
		val r = report()
		r[8] = (0x20 or 0x80 or 2).toByte()   // Cross, Triangle, hat right
		r[9] = (0x02 or 0x10).toByte()        // R1, Create
		r[10] = 0x03                          // PS, touchpad
		r[6] = 255.toByte()
		val input = DualSenseInput.parse(r, 64)!!
		assertEquals(setOf(KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_BUTTON_Y, KeyEvent.KEYCODE_BUTTON_R1,
			KeyEvent.KEYCODE_BUTTON_SELECT, KeyEvent.KEYCODE_BUTTON_MODE), input.keys)
		assertEquals(1f, input.hatX, 0f)
		assertEquals(1f, input.r2, 0f)
		assertTrue(input.touchpad)
	}

	@Test
	fun otherReportsAreIgnored()
	{
		val r = report()
		r[0] = 0x31
		assertNull(DualSenseInput.parse(r, 64))
		assertNull(DualSenseInput.parse(report(), 5))
	}

	@Test
	fun outputReportLayout()
	{
		val out = DualSenseOutput()
		out.rumbleLeft = 200
		out.rumbleRight = 100
		out.triggerRight = byteArrayOf(0x21, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10)
		val r = out.report()
		assertEquals(48, r.size)
		assertEquals(0x02, r[0].toInt())
		assertEquals(0x0f, r[1].toInt())
		assertEquals(100, r[3].toInt() and 0xff)
		assertEquals(200, r[4].toInt() and 0xff)
		assertEquals(0x21, r[11].toInt())
		assertEquals(10, r[21].toInt())
		assertEquals(0x05, r[22].toInt())
	}

	@Test
	fun touchpadFingers()
	{
		val r = report()
		for(i in 33..40) r[i] = 0
		r[33] = 0x05                          // finger 5 touching
		r[34] = 0x80.toByte()                 // x = 0x780 = 1920 - 128
		r[35] = 0x47                          // x high nibble 7, y low nibble 4
		r[36] = 0x21                          // y = 0x214 = 532
		r[37] = 0x86.toByte()                 // second finger lifted
		val input = DualSenseInput.parse(r, 64)!!
		assertEquals(listOf(TouchpadFinger(5, 0x780, 0x214)), input.fingers)
	}
}
