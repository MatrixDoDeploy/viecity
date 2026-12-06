// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki.vr

/** Navigation from the Touch controllers while a panel is open. */
enum class Nav { UP, DOWN, LEFT, RIGHT, SELECT, BACK }

/** A panel that takes over the controllers: the settings menu, the PIN entry or a message. */
sealed interface VrPanel
{
	/** Returns false when the panel wants to be closed. */
	fun nav(nav: Nav): Boolean
}

/**
 * One line in the settings menu. Lines with [change] are values that left / right step through,
 * lines with only [select] are actions.
 */
class VrMenuItem(
	val label: () -> String,
	val value: () -> String = { "" },
	val change: ((Int) -> Unit)? = null,
	val select: (() -> Unit)? = null,
	/** Closes the menu after [select]. */
	val closes: Boolean = false
)

class VrMenu(val items: List<VrMenuItem>, private val onBack: () -> Unit = {}): VrPanel
{
	var index = 0
		private set

	override fun nav(nav: Nav): Boolean
	{
		if(items.isEmpty())
			return false
		val item = items[index]
		when(nav)
		{
			Nav.UP -> index = (index - 1 + items.size) % items.size
			Nav.DOWN -> index = (index + 1) % items.size
			Nav.LEFT -> item.change?.invoke(-1)
			Nav.RIGHT -> item.change?.invoke(1)
			Nav.SELECT ->
			{
				val select = item.select
				if(select != null)
				{
					select()
					if(item.closes)
						return false
				}
				else
					item.change?.invoke(1)
			}
			Nav.BACK ->
			{
				onBack()
				return false
			}
		}
		return true
	}
}

/** Entry of the PS5 login PIN with the sticks. */
class VrPinEntry(
	val length: Int = 4,
	val wrong: Boolean = false,
	private val onDone: (String) -> Unit,
	private val onCancel: () -> Unit
): VrPanel
{
	val digits = IntArray(length)
	var position = 0
		private set

	val pin get() = digits.joinToString("")

	override fun nav(nav: Nav): Boolean
	{
		when(nav)
		{
			Nav.UP -> digits[position] = (digits[position] + 1) % 10
			Nav.DOWN -> digits[position] = (digits[position] + 9) % 10
			Nav.LEFT -> position = (position - 1).coerceAtLeast(0)
			Nav.RIGHT -> position = (position + 1).coerceAtMost(length - 1)
			Nav.SELECT ->
			{
				onDone(pin)
				return false
			}
			Nav.BACK ->
			{
				onCancel()
				return false
			}
		}
		return true
	}
}

/**
 * A message in front of the screen, e.g. a lost connection.
 * A (SELECT) and B (BACK) run the given actions. Without an action the button does nothing.
 */
class VrMessage(
	val title: String,
	val body: List<String>,
	private val onSelect: (() -> Unit)? = null,
	private val onBack: (() -> Unit)? = null
): VrPanel
{
	override fun nav(nav: Nav): Boolean
	{
		when(nav)
		{
			Nav.SELECT -> onSelect?.let { it(); return false }
			Nav.BACK -> onBack?.let { it(); return false }
			else -> {}
		}
		return true
	}
}
