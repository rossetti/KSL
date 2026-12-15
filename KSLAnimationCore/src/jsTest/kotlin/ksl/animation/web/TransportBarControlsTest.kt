package ksl.animation.web

import kotlinx.browser.document
import ksl.app.swing.animation.playback.PlaybackController
import org.w3c.dom.HTMLButtonElement
import org.w3c.dom.HTMLDivElement
import org.w3c.dom.HTMLElement
import org.w3c.dom.HTMLInputElement
import org.w3c.dom.HTMLSelectElement
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The browser transport must offer what the desktop one does for *watching* a run: Play, Stop and Loop.
 *
 * The gap that prompted these was Loop. The player looped unconditionally, the exporter said nothing about
 * it, and no control existed — so a page sent to somebody restarted for ever and the only way to stop it
 * was to close the tab. Stop went with it: without a way back to the beginning, a reader who wanted to
 * watch the opening again had to drag the scrubber to exactly zero.
 *
 * These run in a real browser under Karma, so the DOM here is the DOM a reader gets.
 */
class TransportBarControlsTest {

    private class Fixture(loop: Boolean = false) {
        val container = document.createElement("div") as HTMLDivElement
        val bar = TransportBar(container)
        val controller = PlaybackController(0.0..100.0).also { it.loop = loop }

        init {
            document.body?.appendChild(container)
            bar.attachAfter(container)
            bar.bind(controller) // binding is where the control learns the page's setting
        }

        fun button(label: String): HTMLButtonElement {
            val nodes = container.querySelectorAll("button")
            for (i in 0 until nodes.length) {
                val b = nodes.item(i) as HTMLButtonElement
                if (b.textContent?.trim() == label) return b
            }
            error("no \"$label\" button in the transport bar")
        }

        fun checkbox(): HTMLInputElement {
            val nodes = container.querySelectorAll("input[type=checkbox]")
            assertTrue(nodes.length > 0, "the transport bar has no checkbox")
            return nodes.item(0) as HTMLInputElement
        }

        fun labeled(label: String): HTMLElement =
            container.querySelector("[aria-label='$label']") as? HTMLElement ?: error("nothing labeled \"$label\" in the bar")

        fun viewPicker(): HTMLSelectElement = labeled(VIEW_PICKER) as HTMLSelectElement

        fun isometricBox(): HTMLInputElement = labeled(ISOMETRIC_BOX) as HTMLInputElement

        fun dispose() {
            (container.parentElement as? HTMLElement)?.removeChild(container)
        }
    }

    private fun <T> withBar(loop: Boolean = false, block: (Fixture) -> T): T {
        val f = Fixture(loop)
        try {
            return block(f)
        } finally {
            f.dispose()
        }
    }

    @Test
    fun stopReturnsToTheStartAndLeavesTheRunPaused() = withBar { f ->
        f.controller.play()
        f.controller.seek(60.0)
        assertTrue(f.controller.isPlaying, "precondition: the run is going")

        f.button("Stop").click()

        assertEquals(0.0, f.controller.currentTime, "Stop means back to the beginning, not merely pause")
        assertFalse(f.controller.isPlaying, "and it stops")
    }

    @Test
    fun theLoopBoxShowsWhatThePageAskedFor() {
        // The page author's data-ksl-loop reaches the controller before the bar is bound, so the box has to
        // report the controller rather than assume anything. Both directions, because a box that happened
        // to agree with a default would pass while showing nothing.
        withBar(loop = true) { f -> assertTrue(f.checkbox().checked, "a looping page must show a ticked box") }
        withBar(loop = false) { f -> assertFalse(f.checkbox().checked, "and a non-looping one an empty box") }
    }

    @Test
    fun tickingTheLoopBoxChangesWhetherTheRunRepeats() = withBar { f ->
        val box = f.checkbox()
        box.checked = false
        box.dispatchEvent(org.w3c.dom.events.Event("change"))
        assertFalse(f.controller.loop, "unticking must actually stop it repeating")

        box.checked = true
        box.dispatchEvent(org.w3c.dom.events.Event("change"))
        assertTrue(f.controller.loop, "and ticking must put it back")
    }

    @Test
    fun theViewControlsAreThereAndDoWhatTheySay() = withBar { f ->
        // The reset that matters: a reader who has zoomed somewhere unhelpful needs a visible way back.
        // Double-click was the only route before, which nobody guesses at, and on a touchscreen there is
        // no wheel to undo with at all.
        var zoomedIn = 0
        var zoomedOut = 0
        var fitted = 0
        f.bar.bindView(zoomIn = { zoomedIn++ }, zoomOut = { zoomedOut++ }, fit = { fitted++ })

        f.button("+").click()
        f.button("\u2212").click()
        f.button("Fit").click()

        assertEquals(1, zoomedIn, "+ must zoom in")
        assertEquals(1, zoomedOut, "\u2212 must zoom out")
        assertEquals(1, fitted, "Fit must reset the view")
    }

    @Test
    fun theViewControlsAreLabeledForSomeoneWhoCannotSeeThem() = withBar { f ->
        for (label in listOf("+", "\u2212", "Fit")) {
            val b = f.button(label)
            assertTrue(
                (b.getAttribute("aria-label") ?: "").isNotBlank(),
                "\"$label\" is a glyph; without an aria-label it is unreadable to a screen reader"
            )
        }
    }

    @Test
    fun theBarStillOffersPlayAndASpeedControl() = withBar { f ->
        assertNotNull(f.button("Play"), "Play is the control everything else is arranged around")
        assertTrue(f.container.querySelectorAll("select").length > 0, "the speed control survives the additions")
    }

    @Test
    fun theViewPickerListsTheWholeLayoutThenEachViewAndChoosesOne() = withBar { f ->
        val chosen = ArrayList<Int>()
        f.bar.bindViews(listOf("Plan", "Isometric"), shown = 1, isometric = false, onView = { chosen.add(it) }, onIsometric = {})

        val picker = f.viewPicker()
        val names = (0 until picker.options.length).map { picker.options.item(it)?.textContent }
        assertEquals(listOf("Whole layout", "Plan", "Isometric"), names, "the same list the desktop's View picker shows")
        assertEquals(1, picker.selectedIndex, "it opens on the view being shown")

        picker.selectedIndex = 2
        picker.dispatchEvent(org.w3c.dom.events.Event("change"))
        assertEquals(listOf(2), chosen, "choosing a view must tell the player which")
    }

    @Test
    fun theIsometricBoxShowsAndChangesHowTheViewIsDrawn() = withBar { f ->
        val turned = ArrayList<Boolean>()
        f.bar.bindViews(emptyList(), shown = 0, isometric = true, onView = {}, onIsometric = { turned.add(it) })

        val box = f.isometricBox()
        assertTrue(box.checked, "a view drawn isometric must show a ticked box")
        box.checked = false
        box.dispatchEvent(org.w3c.dom.events.Event("change"))
        assertEquals(listOf(false), turned, "unticking must ask for the plan")

        f.bar.showIsometric(true)
        assertTrue(box.checked, "the box follows a view chosen in the picker")
    }

    @Test
    fun aLayoutWithNoViewsOffersTheBoxButNoPicker() = withBar { f ->
        f.bar.bindViews(emptyList(), shown = 0, isometric = false, onView = {}, onIsometric = {})
        assertEquals("none", f.viewPicker().style.display, "a picker with only the whole layout in it chooses nothing")
        assertTrue(f.isometricBox().parentElement?.let { (it as HTMLElement).style.display != "none" } ?: false,
            "the whole layout can still be seen from the corner")
    }

    @Test
    fun theViewControlsWaitForALoadedAnimation() = withBar { f ->
        // Before anything is loaded there is no view to choose or to turn.
        assertEquals("none", f.viewPicker().style.display)
        assertEquals("none", (f.isometricBox().parentElement as HTMLElement).style.display)
    }

    @Test
    fun onANarrowPageTheBarWrapsRatherThanRunningOffTheEdge() = withBar { f ->
        // A phone-width page: the bar's controls are wider than the page, and a bar that cannot wrap pushed the
        // time and the speed out of sight.
        f.container.style.width = "300px"
        f.bar.bindViews(listOf("Plan", "Isometric"), shown = 1, isometric = false, onView = {}, onIsometric = {})
        val root = f.container.lastElementChild as HTMLElement
        assertTrue(root.scrollWidth <= root.clientWidth, "the bar ran ${root.scrollWidth - root.clientWidth}px past the page")
        assertTrue(f.bar.heightPx > 34.0, "a wrapped bar is taller, and the canvas must be sized to what it really takes")
    }

    private companion object {
        const val VIEW_PICKER = "View to show"
        const val ISOMETRIC_BOX = "Draw the view from above one corner"
    }
}
