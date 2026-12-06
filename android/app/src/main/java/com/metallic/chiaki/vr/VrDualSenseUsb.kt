// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki.vr

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.KeyEvent
import androidx.core.content.ContextCompat
import kotlin.concurrent.thread

/** One input report of a DualSense over USB, decoded. Pure data, so it can be tested. */
data class DualSenseInput(
	val lx: Float, val ly: Float, val rx: Float, val ry: Float,
	val l2: Float, val r2: Float,
	val hatX: Float, val hatY: Float,
	/** Android key codes of the buttons that are down. */
	val keys: Set<Int>,
	val touchpad: Boolean,
	val fingers: List<TouchpadFinger> = emptyList()
)
{
	companion object
	{
		/**
		 * USB input report 0x01 (64 bytes), the layout Linux' hid-playstation reads:
		 * 1-4 sticks, 5-6 triggers, 8 d-pad + face buttons, 9 shoulder and menu buttons, 10 PS / touchpad.
		 */
		fun parse(r: ByteArray, length: Int): DualSenseInput?
		{
			if(length < 11 || r[0].toInt() != 0x01)
				return null
			fun u(i: Int) = r[i].toInt() and 0xff
			fun axis(i: Int) = ((u(i) - 128) / 127.5f).coerceIn(-1f, 1f)
			val b0 = u(8)
			val b1 = u(9)
			val b2 = u(10)
			// Hat: 0 = up, clockwise in eighths, 8 = released
			val (hx, hy) = when(b0 and 0x0f)
			{
				0 -> 0f to -1f; 1 -> 1f to -1f; 2 -> 1f to 0f; 3 -> 1f to 1f
				4 -> 0f to 1f; 5 -> -1f to 1f; 6 -> -1f to 0f; 7 -> -1f to -1f
				else -> 0f to 0f
			}
			val keys = mutableSetOf<Int>()
			if(b0 and 0x10 != 0) keys.add(KeyEvent.KEYCODE_BUTTON_X)       // Square
			if(b0 and 0x20 != 0) keys.add(KeyEvent.KEYCODE_BUTTON_A)       // Cross
			if(b0 and 0x40 != 0) keys.add(KeyEvent.KEYCODE_BUTTON_B)       // Circle
			if(b0 and 0x80 != 0) keys.add(KeyEvent.KEYCODE_BUTTON_Y)       // Triangle
			if(b1 and 0x01 != 0) keys.add(KeyEvent.KEYCODE_BUTTON_L1)
			if(b1 and 0x02 != 0) keys.add(KeyEvent.KEYCODE_BUTTON_R1)
			if(b1 and 0x10 != 0) keys.add(KeyEvent.KEYCODE_BUTTON_SELECT)  // Create
			if(b1 and 0x20 != 0) keys.add(KeyEvent.KEYCODE_BUTTON_START)   // Options
			if(b1 and 0x40 != 0) keys.add(KeyEvent.KEYCODE_BUTTON_THUMBL)
			if(b1 and 0x80 != 0) keys.add(KeyEvent.KEYCODE_BUTTON_THUMBR)
			if(b2 and 0x01 != 0) keys.add(KeyEvent.KEYCODE_BUTTON_MODE)    // PS
			// Two fingers of 4 bytes from byte 33: bit 7 of the first byte set = not touching,
			// then 12-bit x and 12-bit y.
			val fingers = mutableListOf<TouchpadFinger>()
			if(length >= 41)
				for(base in intArrayOf(33, 37))
				{
					val idByte = u(base)
					if(idByte and 0x80 != 0)
						continue
					val x = u(base + 1) or ((u(base + 2) and 0x0f) shl 8)
					val y = (u(base + 2) shr 4) or (u(base + 3) shl 4)
					fingers.add(TouchpadFinger(idByte and 0x7f, x, y))
				}
			return DualSenseInput(axis(1), axis(2), axis(3), axis(4), u(5) / 255f, u(6) / 255f, hx, hy, keys, b2 and 0x02 != 0, fingers)
		}
	}
}

/**
 * Builds USB output report 0x02 (48 bytes): rumble motors, adaptive triggers and light bar.
 * Same layout as SDL's DS5EffectsState_t, which chiaki-ng uses on desktop, one byte further
 * because of the report id.
 */
class DualSenseOutput
{
	var rumbleLeft = 0
	var rumbleRight = 0
	var triggerLeft = byteArrayOf(0x05, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0)   // 0x05: no effect
	var triggerRight = byteArrayOf(0x05, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0)
	var light = Triple(0xEA, 0xAB, 0xAC)

	fun report(): ByteArray
	{
		val r = ByteArray(48)
		r[0] = 0x02
		r[1] = (0x01 or 0x02 or 0x04 or 0x08).toByte()   // rumble, haptics select, right and left trigger
		r[2] = (0x04 or 0x10).toByte()                    // light bar, player lights
		r[3] = rumbleRight.coerceIn(0, 255).toByte()
		r[4] = rumbleLeft.coerceIn(0, 255).toByte()
		System.arraycopy(triggerRight, 0, r, 11, 11)
		System.arraycopy(triggerLeft, 0, r, 22, 11)
		r[39] = 0x04                                       // improved rumble emulation (firmware 2.24+)
		r[44] = 0x04                                       // player light: middle
		r[45] = light.first.toByte()
		r[46] = light.second.toByte()
		r[47] = light.third.toByte()
		return r
	}
}

/**
 * A DualSense plugged into the Quest with a USB cable. Talking to it directly is the only way to
 * reach its adaptive triggers on the Quest; Bluetooth gives apps no access to them.
 * While it is claimed, Android no longer sees it as a gamepad, so its input is read here too.
 */
class VrDualSenseUsb(private val context: Context, private val gamepad: VrGamepad)
{
	companion object
	{
		private const val TAG = "VieCityVR"
		private const val SONY = 0x054C
		private val PRODUCTS = setOf(0x0CE6, 0x0DF2)   // DualSense, DualSense Edge
		private const val ACTION_PERMISSION = "com.talentsache.viecity.USB_PERMISSION"
		private const val POLL_MS = 2000L
	}

	/** Called on the main thread when a controller is ready or gone. */
	var onConnectedChanged: ((Boolean) -> Unit)? = null

	private val usb = context.getSystemService(Context.USB_SERVICE) as UsbManager
	private val handler = Handler(Looper.getMainLooper())
	private val output = DualSenseOutput()
	private val writeLock = Any()

	@Volatile private var connection: UsbDeviceConnection? = null
	private var claimed: UsbInterface? = null
	private var outEndpoint: UsbEndpoint? = null
	@Volatile private var running = false
	private var asked = mutableSetOf<String>()
	private var started = false

	val connected get() = connection != null

	private val receiver = object: BroadcastReceiver() {
		override fun onReceive(context: Context, intent: Intent)
		{
			when(intent.action)
			{
				ACTION_PERMISSION -> handler.post { poll() }
				UsbManager.ACTION_USB_DEVICE_DETACHED -> handler.post { if(!stillAttached()) close() }
			}
		}
	}

	private val pollTask = object: Runnable {
		override fun run()
		{
			poll()
			if(started)
				handler.postDelayed(this, POLL_MS)
		}
	}

	fun start()
	{
		if(started)
			return
		started = true
		val filter = IntentFilter().apply {
			addAction(ACTION_PERMISSION)
			addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
		}
		ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
		handler.post(pollTask)
	}

	fun stop()
	{
		if(!started)
			return
		started = false
		handler.removeCallbacks(pollTask)
		try { context.unregisterReceiver(receiver) } catch(e: IllegalArgumentException) {}
		close()
	}

	private fun findDevice(): UsbDevice? =
		usb.deviceList.values.firstOrNull { it.vendorId == SONY && it.productId in PRODUCTS }

	private fun stillAttached() = connection != null && findDevice() != null

	private fun poll()
	{
		if(connection != null || !started)
			return
		val device = findDevice() ?: return
		if(!usb.hasPermission(device))
		{
			if(asked.add(device.deviceName))
			{
				Log.i(TAG, "DualSense on USB: asking for permission")
				val flags = if(Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
				val intent = Intent(ACTION_PERMISSION).setPackage(context.packageName)
				usb.requestPermission(device, PendingIntent.getBroadcast(context, 0, intent, flags))
			}
			return
		}
		open(device)
	}

	private fun open(device: UsbDevice)
	{
		val hid = (0 until device.interfaceCount).map { device.getInterface(it) }
			.firstOrNull { it.interfaceClass == UsbConstants.USB_CLASS_HID } ?: return
		var inEp: UsbEndpoint? = null
		var outEp: UsbEndpoint? = null
		for(i in 0 until hid.endpointCount)
		{
			val ep = hid.getEndpoint(i)
			if(ep.type != UsbConstants.USB_ENDPOINT_XFER_INT)
				continue
			if(ep.direction == UsbConstants.USB_DIR_IN) inEp = ep else outEp = ep
		}
		if(inEp == null || outEp == null)
			return
		val conn = usb.openDevice(device) ?: return
		// force = true detaches the kernel driver: from now on this class reads the controller.
		if(!conn.claimInterface(hid, true))
		{
			conn.close()
			return
		}
		connection = conn
		claimed = hid
		outEndpoint = outEp
		running = true
		Log.i(TAG, "DualSense on USB connected: adaptive triggers and rumble active")
		write()
		val reader = inEp
		thread(name = "DualSenseUsb", isDaemon = true) { readLoop(conn, reader) }
		onConnectedChanged?.invoke(true)
	}

	private fun readLoop(conn: UsbDeviceConnection, ep: UsbEndpoint)
	{
		val buf = ByteArray(64)
		var failures = 0
		var lastKeys = emptySet<Int>()
		var lastTouchpad = false
		var lastFingers = emptyList<TouchpadFinger>()
		var lastAxes = FloatArray(0)
		while(running)
		{
			val n = conn.bulkTransfer(ep, buf, buf.size, 100)
			if(n < 0)
			{
				// Timeouts are normal when nothing changes; many failures in a row mean it is gone.
				if(++failures > 50)
					break
				continue
			}
			failures = 0
			val input = DualSenseInput.parse(buf, n) ?: continue
			val pressed = input.keys - lastKeys
			val released = lastKeys - input.keys
			val touchpadChanged = input.touchpad != lastTouchpad
			val axes = floatArrayOf(input.lx, input.ly, input.rx, input.ry, input.l2, input.r2, input.hatX, input.hatY)
			val axesChanged = !axes.contentEquals(lastAxes)
			val fingersChanged = input.fingers != lastFingers
			lastFingers = input.fingers
			lastKeys = input.keys
			lastTouchpad = input.touchpad
			lastAxes = axes
			if(fingersChanged)
				gamepad.touchpadFingers(input.fingers)
			if(pressed.isEmpty() && released.isEmpty() && !touchpadChanged && !axesChanged)
				continue
			// The gamepad's menu callbacks expect the main thread, like Android's own input events.
			handler.post {
				val now = System.nanoTime()
				for(k in pressed)
					gamepad.key(k, true, now)
				for(k in released)
					gamepad.key(k, false, now)
				if(touchpadChanged)
					gamepad.touchpad(input.touchpad)
				if(axesChanged)
					gamepad.motion(input.lx, input.ly, input.rx, input.ry, input.l2, input.r2, input.hatX, input.hatY)
			}
		}
		handler.post { close() }
	}

	private fun close()
	{
		val conn = connection ?: return
		running = false
		connection = null
		synchronized(writeLock) {
			claimed?.let { conn.releaseInterface(it) }
			conn.close()
		}
		claimed = null
		outEndpoint = null
		Log.i(TAG, "DualSense on USB disconnected")
		onConnectedChanged?.invoke(false)
	}

	private fun write()
	{
		val conn = connection ?: return
		val ep = outEndpoint ?: return
		synchronized(writeLock) {
			if(connection == null)
				return
			val report = output.report()
			if(conn.bulkTransfer(ep, report, report.size, 50) < 0)
				Log.w(TAG, "DualSense output report failed")
		}
	}

	/** Motor strength 0..255 each. */
	fun setRumble(left: Int, right: Int)
	{
		if(!connected || (output.rumbleLeft == left && output.rumbleRight == right))
			return
		output.rumbleLeft = left
		output.rumbleRight = right
		write()
	}

	/** Effects as the console sends them: type byte and 10 parameter bytes per trigger. */
	fun setTriggers(typeLeft: Int, left: ByteArray, typeRight: Int, right: ByteArray)
	{
		output.triggerLeft = byteArrayOf(typeLeft.toByte()) + left.copyOf(10)
		output.triggerRight = byteArrayOf(typeRight.toByte()) + right.copyOf(10)
		write()
	}
}
