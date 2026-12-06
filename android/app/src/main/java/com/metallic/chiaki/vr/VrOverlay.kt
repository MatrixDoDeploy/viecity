// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki.vr

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import com.metallic.chiaki.R
import java.nio.ByteBuffer

/** A drawn panel, ready for XrBridge.nativeSetOverlay. */
class OverlayImage(val pixels: ByteBuffer, val width: Int, val height: Int, val placement: Int, val meters: Float)
{
	companion object
	{
		const val PLACEMENT_BELOW = 0
		const val PLACEMENT_CENTER = 1
	}
}

/**
 * Draws everything that appears on top of the game: the help below the screen,
 * the settings menu, the PIN entry and messages in front of it.
 */
class VrOverlay(private val context: Context)
{
	private val pink = 0xFFEAABAC.toInt()
	private val white = 0xFFFFFFFF.toInt()
	private val soft = 0xFFD9C8E8.toInt()
	private val dim = 0xFF9C8AB0.toInt()
	private val logo: Bitmap? by lazy { BitmapFactory.decodeResource(context.resources, R.drawable.viecity_logo) }

	private fun paint(color: Int, size: Float, bold: Boolean = false) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
		this.color = color
		textSize = size
		typeface = if(bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
	}

	private fun panel(width: Int, height: Int, draw: (Canvas) -> Unit, placement: Int, meters: Float): OverlayImage
	{
		val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
		val canvas = Canvas(bitmap)
		val background = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xE6120628.toInt() }
		canvas.drawRoundRect(RectF(0f, 0f, width.toFloat(), height.toFloat()), 44f, 44f, background)
		val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = pink; style = Paint.Style.STROKE; strokeWidth = 4f; alpha = 150 }
		canvas.drawRoundRect(RectF(2f, 2f, width - 2f, height - 2f), 42f, 42f, edge)
		draw(canvas)
		val buffer = ByteBuffer.allocateDirect(width * height * 4)
		bitmap.copyPixelsToBuffer(buffer)
		bitmap.recycle()
		return OverlayImage(buffer, width, height, placement, meters)
	}

	private fun drawLogo(canvas: Canvas, x: Int, centerY: Int, h: Int)
	{
		val logo = logo ?: return
		val w = logo.width * h / logo.height
		canvas.drawBitmap(logo, null, Rect(x, centerY - h / 2, x + w, centerY + h / 2), Paint(Paint.FILTER_BITMAP_FLAG))
	}

	/** Combos of the left menu button, below the screen. */
	fun help(text: VrText, gamepad: Boolean = false): OverlayImage
	{
		val width = 1600
		val height = if(gamepad) 540 else 470
		return panel(width, height, { canvas ->
			drawLogo(canvas, 50, height / 2, 250)
			val left = 370f
			canvas.drawText(text.helpTitle, left, 70f, paint(pink, 40f, true))
			val key = paint(white, 30f, true)
			val value = paint(soft, 30f)
			val columns = 3
			val columnWidth = (width - left - 40f) / columns
			text.helpEntries.forEachIndexed { index, (k, v) ->
				val x = left + (index % columns) * columnWidth
				val y = 140f + (index / columns) * 84f
				canvas.drawText(k, x, y, key)
				canvas.drawText(v, x, y + 36f, value)
			}
			if(gamepad)
				canvas.drawText(text.helpGamepad, left, height - 34f, paint(pink, 28f, true))
		}, OverlayImage.PLACEMENT_BELOW, 1.15f)
	}

	fun menu(menu: VrMenu, text: VrText): OverlayImage
	{
		val width = 1300
		val rowHeight = 58
		val top = 130
		val height = top + menu.items.size * rowHeight + 90
		return panel(width, height, { canvas ->
			drawLogo(canvas, 40, 66, 96)
			canvas.drawText(text.menuTitle, 170f, 84f, paint(pink, 48f, true))
			val label = paint(white, 32f)
			val selectedLabel = paint(white, 32f, true)
			val value = paint(soft, 32f).apply { textAlign = Paint.Align.RIGHT }
			val selectedValue = paint(pink, 32f, true).apply { textAlign = Paint.Align.RIGHT }
			val highlight = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x553A1A66 }
			menu.items.forEachIndexed { i, item ->
				val y = top + i * rowHeight
				val selected = i == menu.index
				if(selected)
					canvas.drawRoundRect(RectF(24f, y.toFloat(), width - 24f, (y + rowHeight - 6).toFloat()), 18f, 18f, highlight)
				val baseline = y + rowHeight * 0.66f
				canvas.drawText((if(selected) "▸ " else "   ") + item.label(), 44f, baseline, if(selected) selectedLabel else label)
				val v = item.value()
				if(v.isNotEmpty())
				{
					val shown = if(selected && item.change != null) "◂  $v  ▸" else v
					canvas.drawText(shown, width - 48f, baseline, if(selected) selectedValue else value)
				}
			}
			canvas.drawText(text.menuHint, 44f, height - 36f, paint(dim, 26f))
		}, OverlayImage.PLACEMENT_CENTER, 1.0f)
	}

	fun pin(entry: VrPinEntry, text: VrText): OverlayImage
	{
		val width = 1000
		val height = 520
		return panel(width, height, { canvas ->
			val center = paint(pink, 46f, true).apply { textAlign = Paint.Align.CENTER }
			canvas.drawText(text.pinTitle, width / 2f, 90f, center)
			if(entry.wrong)
				canvas.drawText(text.pinWrong, width / 2f, 145f, paint(0xFFFF8A80.toInt(), 30f).apply { textAlign = Paint.Align.CENTER })
			val box = 120f
			val gap = 36f
			val total = entry.length * box + (entry.length - 1) * gap
			val startX = (width - total) / 2f
			val digit = paint(white, 80f, true).apply { textAlign = Paint.Align.CENTER }
			for(i in 0 until entry.length)
			{
				val x = startX + i * (box + gap)
				val frame = Paint(Paint.ANTI_ALIAS_FLAG).apply {
					style = Paint.Style.STROKE
					strokeWidth = if(i == entry.position) 6f else 3f
					color = if(i == entry.position) pink else dim
				}
				canvas.drawRoundRect(RectF(x, 190f, x + box, 190f + box * 1.3f), 20f, 20f, frame)
				canvas.drawText(entry.digits[i].toString(), x + box / 2f, 190f + box * 0.95f, digit)
			}
			canvas.drawText(text.pinHint, width / 2f, height - 50f, paint(dim, 26f).apply { textAlign = Paint.Align.CENTER })
		}, OverlayImage.PLACEMENT_CENTER, 0.8f)
	}

	fun message(message: VrMessage): OverlayImage
	{
		val width = 1300
		val height = 200 + message.body.size * 54 + 40
		return panel(width, height, { canvas ->
			drawLogo(canvas, 40, 90, 120)
			canvas.drawText(message.title, 200f, 110f, paint(pink, 50f, true))
			val body = paint(white, 34f)
			message.body.forEachIndexed { i, line ->
				canvas.drawText(line, 60f, 210f + i * 54f, if(i == message.body.size - 1) paint(soft, 30f) else body)
			}
		}, OverlayImage.PLACEMENT_CENTER, 1.0f)
	}
}
