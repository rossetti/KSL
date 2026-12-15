package ksl.animation.web

import kotlinx.browser.document
import kotlinx.browser.window
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import ksl.app.animation.layout.AnimationLayout
import ksl.animation.AnimationTraceHeader
import ksl.app.animation.layout.LayoutPoint
import ksl.app.animation.layout.ResourceLayoutElement
import ksl.app.animation.layout.LayoutPresentation
import ksl.app.animation.layout.LayoutView
import ksl.app.animation.layout.TimeWindow
import ksl.app.animation.layout.ViewCorner
import ksl.app.animation.layout.ViewProjection
import org.w3c.dom.HTMLDivElement
import org.w3c.dom.HTMLElement
import org.w3c.dom.HTMLInputElement
import org.w3c.dom.HTMLSelectElement
import org.w3c.dom.events.Event
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A reader of a page can choose which of the layout's views to watch and see it from above one corner, as the
 * desktop's Replay tab allows. Without these a page showed only the view it opened on, so a layout's isometric
 * view was out of reach unless the page's author had named it.
 */
class PlayerViewsTest {

    private val layout = AnimationLayout(
        width = 400.0, height = 200.0,
        resources = listOf(ResourceLayoutElement("Desk", LayoutPoint(200.0, 100.0), size = 20.0)),
    )

    private val presentation = LayoutPresentation(
        views = listOf(
            LayoutView("Plan"),
            LayoutView("Corner", projection = ViewProjection.ISOMETRIC),
            LayoutView("Early", timeWindow = TimeWindow(0.0, 4.0)),
        ),
    )

    /** The layout file's JSON: the layout with the presentation's tables beside it. */
    private fun layoutJson(): String {
        val base = AnimationLayout.format.encodeToJsonElement(AnimationLayout.serializer(), layout).jsonObject
        val tables = LayoutPresentation.json.encodeToJsonElement(LayoutPresentation.serializer(), presentation).jsonObject
        return AnimationLayout.format.encodeToString(JsonObject.serializer(), JsonObject(base + tables))
    }

    private fun trace(description: String? = null) = listOf(
        AnimationTraceHeader(description = description).encodeToLine(),
        """{"event":"ResourceStateChanged","simTime":0.0,"resourceName":"Desk","state":"Busy","busyUnits":1,"capacity":1}""",
        """{"event":"ResourceStateChanged","simTime":10.0,"resourceName":"Desk","state":"Idle","busyUnits":0,"capacity":1}""",
    ).joinToString("\n")

    /** Calls [block] once the player has adopted its animation: the picker is filled then. */
    private fun whenLoaded(container: HTMLElement, tries: Int = 200, block: () -> Unit) {
        val picker = container.querySelector("select[aria-label='View to show']") as? HTMLSelectElement
        if ((picker?.options?.length ?: 0) > 0 || tries == 0) block()
        else window.setTimeout({ whenLoaded(container, tries - 1, block) }, 10)
    }

    /** Loads the animation into a box of [width] by [height] and runs [check] once it is up, then cleans up. */
    private fun withPlayer(
        width: Int = 600,
        height: Int = 400,
        description: String? = null,
        check: (KslAnimationPlayer, HTMLElement) -> Unit,
    ) = kotlin.js.Promise<Unit> { resolve, reject ->
        val container = document.createElement("div") as HTMLDivElement
        container.style.width = "${width}px"
        container.style.height = "${height}px"
        document.body?.appendChild(container)
        val player = KslAnimationPlayer(container)
        player.loadInline(trace(description), layoutJson())
        whenLoaded(container) {
            // Two frames, so the size observer has delivered whatever the load changed.
            window.requestAnimationFrame {
                window.requestAnimationFrame {
                    try {
                        check(player, container)
                        resolve(Unit)
                    } catch (e: Throwable) {
                        reject(e)
                    } finally {
                        player.stopForTest()
                        (container.parentElement as? HTMLElement)?.removeChild(container)
                    }
                }
            }
        }
    }

    @Test
    fun choosingTheIsometricViewDrawsItFromTheCornerAndTheBoxTurnsItBack() = withPlayer { player, container ->
        val picker = container.querySelector("select[aria-label='View to show']") as HTMLSelectElement
        val box = container.querySelector("input[aria-label='Draw the view from above one corner']") as HTMLInputElement
        assertEquals(ViewProjection.PLAN, player.projectionForTest(), "it opens on the home view, the plan")
        assertEquals(1, picker.selectedIndex, "and the picker says so")
        assertTrue(!box.checked)

        picker.selectedIndex = 2
        picker.dispatchEvent(Event("change"))
        assertEquals(ViewProjection.ISOMETRIC, player.projectionForTest(), "the Corner view is drawn isometric")
        assertTrue(box.checked, "and the box shows it")

        box.checked = false
        box.dispatchEvent(Event("change"))
        assertEquals(ViewProjection.PLAN, player.projectionForTest(), "unticking draws the same view in plan")
        assertEquals(2, picker.selectedIndex, "without leaving the view")
    }

    @Test
    fun theTurnButtonsSeeTheIsometricViewFromTheNextCorner() = withPlayer { player, container ->
        val picker = container.querySelector("select[aria-label='View to show']") as HTMLSelectElement
        val right = container.querySelector("button[aria-label='Turn the view a quarter turn to the right']") as org.w3c.dom.HTMLButtonElement
        val left = container.querySelector("button[aria-label='Turn the view a quarter turn to the left']") as org.w3c.dom.HTMLButtonElement
        assertTrue(right.disabled && left.disabled, "a plan has no corner to turn to")

        picker.selectedIndex = 2
        picker.dispatchEvent(Event("change"))
        assertTrue(!right.disabled && !left.disabled, "an isometric view can be turned")
        right.click()
        assertEquals(ViewCorner.NORTH_EAST, player.cornerForTest(), "a turn right sees it from the next corner")
        assertEquals(ViewProjection.ISOMETRIC, player.projectionForTest(), "still isometric")
        left.click(); left.click()
        assertEquals(ViewCorner.SOUTH_WEST, player.cornerForTest(), "two turns left go one corner past where it began")
    }

    @Test
    fun aViewChosenAfterItsPartOfTheRunPlaysItFromTheStart() = withPlayer { player, container ->
        val picker = container.querySelector("select[aria-label='View to show']") as HTMLSelectElement
        player.seekForTest(10.0)
        picker.selectedIndex = 3
        picker.dispatchEvent(Event("change"))
        assertEquals(0.0, player.timeForTest(), "the Early view starts at its beginning, not at its last frame")
    }

    @Test
    fun aBarThatWrapsAfterTheCanvasWasSizedStillLeavesItRoom() = kotlin.js.Promise<Unit> { resolve, reject ->
        // The box keeps its size; only the bar grows, as when a longer status pushes a control onto a second row.
        // Nothing about the box changes, so a player watching only the box left the canvas at its old height.
        val container = document.createElement("div") as HTMLDivElement
        container.style.width = "1400px"
        container.style.height = "400px"
        document.body?.appendChild(container)
        val player = KslAnimationPlayer(container)
        player.loadInline(trace(), layoutJson())
        val canvas = container.querySelector("canvas") as HTMLElement
        val bar = container.lastElementChild as HTMLElement
        fun afterLayout(block: () -> Unit) = window.requestAnimationFrame { window.requestAnimationFrame { block() } }
        fun finish(error: Throwable?) {
            player.stopForTest()
            (container.parentElement as? HTMLElement)?.removeChild(container)
            if (error == null) resolve(Unit) else reject(error)
        }
        whenLoaded(container) {
            afterLayout {
                try {
                    assertTrue(bar.offsetHeight <= 40, "precondition: the bar is one row in a wide box (${bar.offsetHeight}px)")
                    val status = bar.lastElementChild?.previousElementSibling as HTMLElement
                    status.textContent = "a status long enough to need a row of its own ".repeat(12)
                } catch (e: Throwable) {
                    finish(e)
                    return@afterLayout
                }
                afterLayout {
                    finish(
                        runCatching {
                            assertTrue(bar.offsetHeight > 40, "precondition: the longer status wrapped the bar")
                            assertTrue(
                                canvas.offsetHeight + bar.offsetHeight <= 400,
                                "the canvas (${canvas.offsetHeight}px) and the bar (${bar.offsetHeight}px) overflow the 400px box",
                            )
                        }.exceptionOrNull()
                    )
                }
            }
        }
    }
}
