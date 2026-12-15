/*
 *     The KSL provides a discrete-event simulation library for the Kotlin programming language.
 *     Copyright (C) 2024  Manuel D. Rossetti, rossetti@uark.edu
 *
 *     This program is free software: you can redistribute it and/or modify
 *     it under the terms of the GNU General Public License as published by
 *     the Free Software Foundation, either version 3 of the License, or
 *     (at your option) any later version.
 *
 *     This program is distributed in the hope that it will be useful,
 *     but WITHOUT ANY WARRANTY; without even the implied warranty of
 *     MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *     GNU General Public License for more details.
 *
 *     You should have received a copy of the GNU General Public License
 *     along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package ksl.animation.web

import ksl.app.swing.animation.playback.PlaybackController
import kotlinx.browser.document
import org.w3c.dom.HTMLButtonElement
import org.w3c.dom.HTMLDivElement
import org.w3c.dom.HTMLElement
import org.w3c.dom.HTMLInputElement
import org.w3c.dom.HTMLSelectElement

/**
 * The play / pause / scrub strip beneath an animation.
 *
 * Built from plain DOM elements rather than drawn on the canvas, so it is focusable, keyboard-operable and
 * styleable by the page that embeds it — and so a reader of a book page gets native controls rather than
 * an approximation of them.
 *
 * Scrubbing pauses first. Dragging a scrubber while the clock is still advancing fights the user for
 * control of the same value, and pausing makes the gesture do what it looks like it does.
 */
internal class TransportBar(private val container: HTMLElement) {

    private val root = document.createElement("div") as HTMLDivElement
    private val playButton = document.createElement("button") as HTMLButtonElement
    private val stopButton = document.createElement("button") as HTMLButtonElement
    private val loopBox = document.createElement("input") as HTMLInputElement
    private val loopLabel = document.createElement("label") as HTMLElement
    private val scrubber = document.createElement("input") as HTMLInputElement
    private val speedSelect = document.createElement("select") as HTMLSelectElement
    private val zoomOutButton = document.createElement("button") as HTMLButtonElement
    private val zoomInButton = document.createElement("button") as HTMLButtonElement
    private val fitButton = document.createElement("button") as HTMLButtonElement
    private val viewSelect = document.createElement("select") as HTMLSelectElement
    private val isometricBox = document.createElement("input") as HTMLInputElement
    private val isometricLabel = document.createElement("label") as HTMLElement
    private val turnLeftButton = document.createElement("button") as HTMLButtonElement
    private val turnRightButton = document.createElement("button") as HTMLButtonElement
    private val timeLabel = document.createElement("span") as HTMLElement
    private val statusLabel = document.createElement("span") as HTMLElement
    private val progressFill = document.createElement("div") as HTMLDivElement

    private var controller: PlaybackController? = null

    /** What the view controls do. Held as callbacks so the bar needs to know nothing about the player. */
    private class ViewActions(val zoomIn: () -> Unit, val zoomOut: () -> Unit, val fit: () -> Unit)

    private var view: ViewActions? = null

    /** What choosing a view and turning the box do, again as callbacks. */
    private class ViewChoices(val choose: (Int) -> Unit, val isometric: (Boolean) -> Unit, val turn: (Boolean) -> Unit)

    private var viewChoices: ViewChoices? = null

    /** The bar's own element, so the player can watch its size. */
    val element: HTMLElement get() = root

    /**
     * The vertical space the bar occupies, so the canvas can be sized to what is left: one row, or more where a
     * narrow page makes the controls wrap.
     */
    val heightPx: Double get() = root.offsetHeight.toDouble().takeIf { it > 0.0 } ?: HEIGHT

    init {
        root.setAttribute(
            "style",
            "display:flex;flex-wrap:wrap;align-items:center;gap:4px 8px;min-height:${HEIGHT}px;" +
                "font:13px system-ui,-apple-system,sans-serif;color:#333;position:relative;"
        )

        playButton.textContent = "Play"
        playButton.setAttribute("aria-label", "Play or pause the animation")
        playButton.setAttribute(
            "style",
            "min-width:64px;padding:3px 10px;border:1px solid #ccc;border-radius:4px;background:#fff;cursor:pointer;font:inherit;"
        )
        playButton.addEventListener("click", {
            controller?.let { c ->
                c.togglePlay()
                syncPlayLabel(c)
            }
        })

        // Stop, not just Pause: it returns to the beginning, which is the only way back to the start of a
        // run without dragging the scrubber to exactly zero. PlaybackController.stop() is the same call the
        // desktop's Stop makes, so the two transports cannot drift apart on what the word means.
        stopButton.textContent = "Stop"
        stopButton.setAttribute("aria-label", "Stop and return to the start of the run")
        stopButton.setAttribute(
            "style",
            "padding:3px 10px;border:1px solid #ccc;border-radius:4px;background:#fff;cursor:pointer;font:inherit;"
        )
        stopButton.addEventListener("click", {
            controller?.let { c ->
                c.stop()
                syncPlayLabel(c)
            }
        })

        // Looping was previously on, permanently and invisibly: an exported page restarted for ever with
        // nothing to say so and no way to stop it short of closing the tab.
        loopBox.type = "checkbox"
        loopBox.setAttribute("aria-label", "Repeat the run when it reaches the end")
        loopBox.addEventListener("change", { controller?.loop = loopBox.checked })
        loopLabel.setAttribute("style", "display:flex;align-items:center;gap:3px;color:#555;cursor:pointer;")
        loopLabel.appendChild(loopBox)
        loopLabel.appendChild(document.createTextNode("Loop"))

        scrubber.type = "range"
        scrubber.min = "0"
        scrubber.max = SCRUB_STEPS.toString()
        scrubber.value = "0"
        scrubber.setAttribute("aria-label", "Position in the run")
        scrubber.setAttribute("style", "flex:1;min-width:80px;")
        scrubber.addEventListener("input", {
            controller?.let { c ->
                c.pause()
                syncPlayLabel(c)
                c.seekFraction(scrubber.valueAsNumber / SCRUB_STEPS)
            }
        })

        speedSelect.setAttribute("aria-label", "Playback speed")
        speedSelect.setAttribute("style", "padding:2px 4px;border:1px solid #ccc;border-radius:4px;background:#fff;font:inherit;")
        // The speeds are ABSOLUTE — simulated time units per real second — and are the same list the
        // desktop viewer offers, so "5x" means one thing wherever an animation is being watched. They used
        // to be multipliers of whatever speed had been chosen to fit the run into twenty seconds, which
        // made the label mean different rates for different models and put the slowest setting well above
        // the desktop's: on a 480-unit run the browser could not go below six units a second where the
        // desktop reached a quarter of one.
        speedSelect.addEventListener("change", {
            speedSelect.value.toDoubleOrNull()?.let { controller?.speed = it }
        })

        // Visible view controls, mirroring the desktop viewer's Zoom −, Zoom + and Fit.
        //
        // These are the answer to a reader who has zoomed somewhere unhelpful and cannot get back. Before
        // them the only reset was a double-click, which nobody guesses at, and on a touchscreen the wheel
        // does not exist at all — so the view could be lost with no route out but reloading the page.
        for ((button, label, hint) in listOf(
            Triple(zoomOutButton, "−", "Zoom out"),
            Triple(zoomInButton, "+", "Zoom in"),
            Triple(fitButton, "Fit", "Fit the whole animation back into view")
        )) {
            button.textContent = label
            button.title = hint
            button.setAttribute("aria-label", hint)
            button.setAttribute(
                "style",
                "min-width:30px;padding:3px 8px;border:1px solid #ccc;border-radius:4px;" +
                    "background:#fff;cursor:pointer;font:inherit;"
            )
        }
        zoomOutButton.addEventListener("click", { view?.zoomOut?.invoke() })
        zoomInButton.addEventListener("click", { view?.zoomIn?.invoke() })
        fitButton.addEventListener("click", { view?.fit?.invoke() })

        // The layout's views and the Isometric box, the desktop Replay tab's View picker and checkbox. Hidden until
        // an animation is loaded, and the picker stays hidden for a layout with no views of its own.
        viewSelect.setAttribute("aria-label", "View to show")
        viewSelect.title = "Show one of the layout's views: what it frames, the layers it hides and its part of the run"
        viewSelect.setAttribute("style", "padding:2px 4px;border:1px solid #ccc;border-radius:4px;background:#fff;font:inherit;max-width:140px;")
        viewSelect.style.display = "none"
        viewSelect.addEventListener("change", { viewChoices?.choose?.invoke(viewSelect.selectedIndex) })
        isometricBox.type = "checkbox"
        isometricBox.setAttribute("aria-label", "Draw the view from above one corner")
        isometricBox.addEventListener("change", { viewChoices?.isometric?.invoke(isometricBox.checked) })
        isometricLabel.title = "Draw the shown view from above one corner, with things standing up, instead of from straight above"
        isometricLabel.setAttribute("style", "display:none;align-items:center;gap:3px;color:#555;cursor:pointer;")
        isometricLabel.appendChild(isometricBox)
        isometricLabel.appendChild(document.createTextNode("Isometric"))
        // A quarter turn to the left or right: the isometric view seen from the next corner.
        for ((button, label, hint, clockwise) in listOf(
            TurnButton(turnLeftButton, "↺", "Turn the view a quarter turn to the left", false),
            TurnButton(turnRightButton, "↻", "Turn the view a quarter turn to the right", true),
        )) {
            button.textContent = label
            button.title = hint
            button.setAttribute("aria-label", hint)
            button.setAttribute(
                "style",
                "min-width:30px;padding:3px 8px;border:1px solid #ccc;border-radius:4px;" +
                    "background:#fff;cursor:pointer;font:inherit;display:none;"
            )
            button.addEventListener("click", { viewChoices?.turn?.invoke(clockwise) })
        }

        timeLabel.setAttribute("style", "font-variant-numeric:tabular-nums;color:#555;min-width:96px;text-align:right;")
        statusLabel.setAttribute("style", "color:#777;white-space:nowrap;overflow:hidden;text-overflow:ellipsis;max-width:45%;")

        // A thin progress line across the top of the bar, used only while a trace is being decoded.
        progressFill.setAttribute(
            "style",
            "position:absolute;left:0;top:0;height:2px;width:0;background:#3366cc;transition:width .1s linear;"
        )

        root.appendChild(playButton)
        root.appendChild(stopButton)
        root.appendChild(scrubber)
        root.appendChild(loopLabel)
        root.appendChild(zoomOutButton)
        root.appendChild(zoomInButton)
        root.appendChild(fitButton)
        root.appendChild(viewSelect)
        root.appendChild(isometricLabel)
        root.appendChild(turnLeftButton)
        root.appendChild(turnRightButton)
        root.appendChild(timeLabel)
        root.appendChild(speedSelect)
        root.appendChild(statusLabel)
        root.appendChild(progressFill)
    }

    /** Supplies what −, + and Fit should do. Until this is called they are inert. */
    fun bindView(zoomIn: () -> Unit, zoomOut: () -> Unit, fit: () -> Unit) {
        view = ViewActions(zoomIn, zoomOut, fit)
    }

    /**
     * Offers the layout's views, the Isometric box and the turn buttons. The picker lists the whole layout first,
     * then [names], with the entry at [shown] selected; [onView] gets the index chosen, [onIsometric] the box's new
     * state, and [onTurn] true for a quarter turn to the right and false for one to the left.
     */
    fun bindViews(
        names: List<String>,
        shown: Int,
        isometric: Boolean,
        onView: (Int) -> Unit,
        onIsometric: (Boolean) -> Unit,
        onTurn: (Boolean) -> Unit = {},
    ) {
        viewChoices = ViewChoices(onView, onIsometric, onTurn)
        while (viewSelect.firstChild != null) viewSelect.removeChild(viewSelect.firstChild!!)
        for (name in listOf(WHOLE_LAYOUT) + names) {
            val option = document.createElement("option") as org.w3c.dom.HTMLOptionElement
            option.textContent = name
            viewSelect.appendChild(option)
        }
        viewSelect.selectedIndex = shown.coerceIn(0, names.size)
        viewSelect.style.display = if (names.isEmpty()) "none" else ""
        isometricLabel.style.display = "flex"
        turnLeftButton.style.display = ""
        turnRightButton.style.display = ""
        showIsometric(isometric)
    }

    /** Shows whether the view now on screen is drawn isometric; only then can it be turned. */
    fun showIsometric(on: Boolean) {
        isometricBox.checked = on
        turnLeftButton.disabled = !on
        turnRightButton.disabled = !on
    }

    fun attachAfter(sibling: HTMLElement) {
        container.appendChild(root)
    }

    fun bind(controller: PlaybackController) {
        this.controller = controller
        // The run's own auto-chosen speed joins the list when it is not already one of the presets, so the
        // control opens showing the rate actually in use rather than the nearest thing to it.
        val speeds = (PlaybackController.SPEEDS + controller.speed).distinct().sorted()
        val selected = speeds.indexOf(controller.speed)
        while (speedSelect.firstChild != null) speedSelect.removeChild(speedSelect.firstChild!!)
        for (speed in speeds) {
            val option = document.createElement("option") as org.w3c.dom.HTMLOptionElement
            option.value = speed.toString()
            option.textContent = label(speed)
            speedSelect.appendChild(option)
        }
        // By index, not value: Kotlin/JS prints an integral Double without its fractional part, so
        // `1.0.toString()` is "1" and assigning `value = "1.0"` matches no option and blanks the control.
        speedSelect.selectedIndex = if (selected >= 0) selected else speeds.indexOf(1.0).coerceAtLeast(0)
        // The checkbox reports the controller rather than setting it: the page author chose this through
        // data-ksl-loop, and the control's job is to show that choice and let a reader change it.
        loopBox.checked = controller.loop
        syncPlayLabel(controller)
        progressFill.style.width = "0"
    }

    fun showProgress(progress: LoadProgress) {
        progressFill.style.width = "${(progress.fraction * 100).coerceIn(0.0, 100.0)}%"
        statusLabel.textContent = progress.phase + "…"
    }

    fun showStatus(text: String) {
        statusLabel.textContent = text
        progressFill.style.width = "0"
    }

    fun showTime(t: Double, controller: PlaybackController) {
        val range = controller.effectiveRange
        timeLabel.textContent = "${fixed(t, 1)} / ${fixed(range.endInclusive, 1)}"
        scrubber.valueAsNumber = controller.fraction() * SCRUB_STEPS
        syncPlayLabel(controller)
    }

    private fun syncPlayLabel(controller: PlaybackController) {
        playButton.textContent = if (controller.isPlaying) "Pause" else "Play"
    }

    /** A speed multiplier as a label, e.g. "0.5x" or "2x". */
    private fun label(v: Double): String {
        val s = v.toString()
        return (if (s.endsWith(".0")) s.dropLast(2) else s) + "x"
    }

    /** Fixed-point formatting that does not depend on platform number formatting. */
    private fun fixed(value: Double, decimals: Int): String {
        if (value.isNaN() || value.isInfinite()) return "—"
        var factor = 1.0
        repeat(decimals) { factor *= 10.0 }
        val scaled = kotlin.math.round(value * factor)
        val negative = scaled < 0
        val digits = kotlin.math.abs(scaled).toLong().toString().padStart(decimals + 1, '0')
        val whole = digits.dropLast(decimals).ifEmpty { "0" }
        val frac = if (decimals > 0) "." + digits.takeLast(decimals) else ""
        return (if (negative) "-" else "") + whole + frac
    }

    /** A turn button, its glyph, what it does in words, and which way it turns. */
    private data class TurnButton(val button: HTMLButtonElement, val label: String, val hint: String, val clockwise: Boolean)

    private companion object {
        const val HEIGHT = 34.0
        const val SCRUB_STEPS = 1000.0
        /** The picker's first entry, as the desktop names it. */
        const val WHOLE_LAYOUT = "Whole layout"
        // The offered speeds live on PlaybackController, shared with the desktop viewer.
    }
}
