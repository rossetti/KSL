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

package ksl.app.swing.animation.app

import ksl.app.animation.layout.LayoutDocuments
import ksl.app.document.Decoded
import ksl.app.swing.common.validation.openFailureMessage
import ksl.app.animation.layout.AnimationLayout
import ksl.app.animation.layout.ViewProjection
import ksl.app.animation.layout.LayoutDocument
import ksl.app.animation.layout.LayoutPresentation
import ksl.app.animation.layout.LayoutView
import ksl.app.animation.web.SelfContainedHtmlExporter
import ksl.animation.AnimationTraceHeader
import ksl.animation.AnimationEvent
import ksl.animation.TraceFileReader
import ksl.app.animation.io.AnimationSource
import ksl.app.swing.animation.playback.PlaybackController
import ksl.app.swing.animation.playback.PlaybackPanel
import ksl.app.animation.replay.ReplayModel
import ksl.app.animation.replay.autoLayout
import ksl.app.animation.replay.layoutTraceCompatibility
import ksl.app.swing.animation.view.SimulationCanvas
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.nio.file.Path
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JCheckBoxMenuItem
import javax.swing.JPopupMenu
import javax.swing.JComponent
import javax.swing.JComboBox
import javax.swing.JFileChooser
import javax.swing.JLabel
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JToggleButton
import javax.swing.filechooser.FileNameExtensionFilter

/**
 * The **Replay** tab: pairs a chosen trace (`.atf`) with a chosen layout and plays it. Replay is
 * explicitly *trace × layout* — a layout binds to elements by name, so one trace can be viewed through
 * many layouts and the layout can be swapped without reloading the trace. The toolbar offers a **trace**
 * picker (the model's `traces/`, plus Browse), a **layout** picker (the **active** editing layout, an
 * **Auto layout** derived from the model + trace via the same generator the Layout tab uses, the saved
 * `layouts/`, plus Browse), and a compatibility read-out of how the pairing lines up. A [PlaybackPanel]
 * drives time over the [SimulationCanvas].
 */
class ReplayPanel(private val app: AnimationAppController) : JPanel(BorderLayout()) {

    private val canvas = SimulationCanvas()
    private val playbackController = PlaybackController()
    private val playback = PlaybackPanel(playbackController)

    private val traceCombo = JComboBox<TraceItem>()
    private val layoutCombo = JComboBox<LayoutChoice>()
    private val loadButton = JButton("Load")
    private val exportHtmlButton = JButton("Export to HTML…")
    private val loadedLabel = JLabel(" ")
    private val compatLabel = JLabel(" ")
    private val gridToggle = JCheckBox("Show grid")
    private val flowFieldToggle = JCheckBox("Show flow field", true)
    private val pathsToggle = JCheckBox("Show paths", true)
    private val vectorsToggle = JCheckBox("Show vectors", true)
    private val pulsesToggle = JCheckBox("Show pulses", true)
    private val stationItemsToggle = JCheckBox("Show station items") // off by default; the per-station glyphs are noisy
    private val panToggle = JToggleButton("Pan", true)
    private val viewCombo = JComboBox<String>()
    private val layersButton = JButton("Layers ▾")
    private val isometricToggle = JCheckBox("Isometric")
    private val turnLeftButton = JButton("↺")
    private val turnRightButton = JButton("↻")
    private val areasButton = JButton("Areas ▾")
    private val coordLabel = JLabel(" ")

    private var cachedHeader: AnimationTraceHeader? = null
    private var cachedEvents: List<AnimationEvent> = emptyList()
    private var currentTraceFile: Path? = null
    private var updating = false

    init {
        playbackController.addTimeListener { canvas.currentTime = it }
        add(buildToolbar(), BorderLayout.NORTH)
        add(canvas, BorderLayout.CENTER)
        add(playback, BorderLayout.SOUTH)
        refreshTraceChoices()
        refreshLayoutChoices()
        // Selecting in a combo only *chooses*; nothing loads until Load is pressed (explicit + predictable).
        traceCombo.addActionListener { if (!updating) syncLoadEnabled() }
        loadButton.addActionListener { onLoad() }
        syncLoadEnabled()
        updateEmptyState()
    }

    // ── Toolbar (trace × layout pickers + Load + status) ───────────────────────────

    private fun buildToolbar(): JPanel = JPanel(BorderLayout()).apply {
        // WrapLayout (not plain FlowLayout) so the controls wrap to a second visible row when the window
        // narrows, instead of the Load/Rescan buttons being clipped out of the NORTH band.
        add(JPanel(WrapLayout(FlowLayout.LEFT)).apply {
            add(JLabel("Trace:")); add(traceCombo)
            add(JButton("Browse…").apply { addActionListener { browseTrace() } })
            add(JLabel("   Layout:")); add(layoutCombo)
            add(JButton("Browse…").apply { addActionListener { browseLayout() } })
            loadButton.toolTipText = "Load the selected trace and layout into the viewer"
            add(loadButton)
            add(JButton("Rescan folders").apply {
                toolTipText = "Re-read the model's traces/ and layouts/ folders for new files"
                addActionListener { rescan() }
            })
            add(exportHtmlButton.apply {
                toolTipText = if (SelfContainedHtmlExporter.isAvailable())
                    "Save what is loaded here as a single self-contained web page"
                else
                    "Unavailable in this build - the animation web player was not built"
                isEnabled = SelfContainedHtmlExporter.isAvailable()
                addActionListener { exportHtml() }
            })
        }, BorderLayout.NORTH)
        add(buildViewBar(), BorderLayout.CENTER) // grid + zoom/pan parity with the Layout canvas
        add(JPanel(BorderLayout()).apply {
            loadedLabel.border = BorderFactory.createEmptyBorder(2, 8, 0, 8)
            compatLabel.border = BorderFactory.createEmptyBorder(0, 8, 2, 8)
            add(loadedLabel, BorderLayout.NORTH)
            add(compatLabel, BorderLayout.SOUTH)
        }, BorderLayout.SOUTH)
    }

    /**
     * View options for the replay canvas: grid toggle, zoom, fit, pan, and a live coordinate read-out.
     *
     * `WrapLayout`, not `FlowLayout`, for the same reason the toolbar above uses it. A plain `FlowLayout`
     * does wrap its children into rows when the width is squeezed, but it reports a *single row* as its
     * preferred size; inside a `BorderLayout` region the parent then allots one row's height and the
     * wrapped rows are drawn outside it. The trailing controls do not move down — they disappear. Here
     * that meant **Zoom +, Zoom − and Fit**, the three that get a lost view back, silently vanishing on a
     * narrow window.
     */
    private fun buildViewBar(): JComponent = JPanel(BorderLayout()).apply {
        canvas.panEnabled = panToggle.isSelected // pan-by-drag on by default (no element editing in replay)
        // Two rows, because they answer two different questions: "what is drawn" and "where am I looking".
        // Mixed on one line they read as one undifferentiated strip of controls, and the navigation buttons
        // — the ones that recover a view you have lost — are the hardest to pick out of it.
        //
        // BorderLayout NORTH/SOUTH rather than a Box: each row is handed the full width, which is what
        // WrapLayout measures against, and keeps its own preferred height so a row that wraps does not
        // pad the one that did not.
        add(buildOverlayRow(), BorderLayout.NORTH)
        add(buildNavigationRow(), BorderLayout.SOUTH)
        canvas.addMouseMotionListener(object : java.awt.event.MouseAdapter() {
            override fun mouseMoved(e: java.awt.event.MouseEvent) {
                val (x, y) = canvas.floorAt(e.x.toDouble(), e.y.toDouble())
                coordLabel.text = "x = ${fmt(x)}, y = ${fmt(y)}"
            }
        })
    }

    /** What is drawn on top of the animation — every one of these is about the picture's *content*. */
    private fun buildOverlayRow(): JComponent = JPanel(WrapLayout(FlowLayout.LEFT)).apply {
        add(gridToggle.apply { addActionListener { canvas.showGrid = isSelected; canvas.repaint() } })
        // Labels and tooltips for these four come from syncOverlayToggles, which owns them because it
        // rewrites both once a trace is loaded to say what that trace actually contains.
        add(flowFieldToggle.apply { addActionListener { canvas.showFlowField = isSelected } })
        add(pathsToggle.apply { addActionListener { canvas.showPlannedPaths = isSelected } })
        add(vectorsToggle.apply { addActionListener { canvas.showVectors = isSelected } })
        add(pulsesToggle.apply { addActionListener { canvas.showMarkerPulses = isSelected } })
        syncOverlayToggles() // nothing loaded yet: inert, but described normally
        add(JCheckBox("Show assignments", false).apply {
            toolTipText = "Draw a faint line from each assigned fleet vehicle to its next stop: the pickup, then the drop-off"
            addActionListener { canvas.showAssignments = isSelected }
        })
        add(stationItemsToggle.apply {
            toolTipText = "Show the items currently at each network station (off by default — the per-station glyphs are noisy)"
            addActionListener { canvas.showStationContents = isSelected }
        })
    }

    /** Where the view is pointed — zoom, fit, pan, and the coordinate read-out that tells you where. */
    private fun buildNavigationRow(): JComponent = JPanel(WrapLayout(FlowLayout.LEFT)).apply {
        add(JButton("Zoom +").apply { addActionListener { canvas.zoomIn() } })
        add(JButton("Zoom −").apply { addActionListener { canvas.zoomOut() } })
        add(JButton("Fit").apply { toolTipText = "Reset zoom & pan to fit"; addActionListener { canvas.resetView() } })
        add(panToggle.apply {
            toolTipText = "Drag to pan the view"
            addActionListener { canvas.panEnabled = isSelected }
        })
        add(JLabel("   View:"))
        add(viewCombo.apply {
            toolTipText = "Show one of the layout's views: what it frames, the layers it hides, the areas it collapses and its part of the run"
            addActionListener { if (!updating) showView(selectedIndex) }
        })
        add(isometricToggle.apply {
            toolTipText = "Draw the shown view from above one corner, with things standing up, instead of from straight above"
            addActionListener {
                if (!updating) canvas.layoutView = canvas.shownView.copy(projection = if (isSelected) ViewProjection.ISOMETRIC else ViewProjection.PLAN)
                syncTurnButtons()
            }
        })
        add(turnLeftButton.apply {
            toolTipText = "Turn the isometric view a quarter turn to the left: see it from the next corner"
            addActionListener { turnView(clockwise = false) }
        })
        add(turnRightButton.apply {
            toolTipText = "Turn the isometric view a quarter turn to the right: see it from the next corner"
            addActionListener { turnView(clockwise = true) }
        })
        add(layersButton.apply {
            toolTipText = "Show or hide each of the layout's layers"
            addActionListener { layersMenu().show(this, 0, height) }
        })
        add(areasButton.apply {
            toolTipText = "Collapse an area to a block with its count of entities, or expand it"
            addActionListener { areasMenu().show(this, 0, height) }
        })
        syncViewControls()
        add(coordLabel)
    }

    // ── Views, layers and areas ─────────────────────────────────────────────────

    /** The view with nothing framed but the whole layout, and only the layers set invisible hidden. */
    private fun wholeLayout(): LayoutView =
        LayoutView("", hiddenLayers = canvas.presentation.layers.filter { !it.visible }.map { it.name })

    /** Turns the shown view a quarter turn, clockwise on the screen when [clockwise], so it is seen from the next corner. */
    private fun turnView(clockwise: Boolean) {
        val shown = canvas.shownView
        canvas.layoutView = shown.withCorner(shown.seenFrom.turned(clockwise))
    }

    /** The turn buttons work only while the view is drawn isometric; a plan has no corner to turn to. */
    private fun syncTurnButtons() {
        turnLeftButton.isEnabled = canvas.isometric
        turnRightButton.isEnabled = canvas.isometric
    }

    /** Shows the view at [index] of the picker: the whole layout first, then the layout's views. */
    private fun showView(index: Int) {
        val views = canvas.presentation.views
        canvas.layoutView = if (index <= 0) wholeLayout() else views.getOrNull(index - 1) ?: return
        withUpdating { isometricToggle.isSelected = canvas.shownView.projection == ViewProjection.ISOMETRIC }
        syncTurnButtons()
        applyViewTime()
    }

    /** Plays the shown view's part of the run. */
    private fun applyViewTime() {
        val range = canvas.viewTimeRange() ?: return
        // Asked before the range is set, which pulls the time inside it: a time outside the view's part of the
        // run starts that part from its beginning rather than at the nearer end.
        val outside = playbackController.currentTime !in range
        playbackController.timeRange = range
        if (outside) playbackController.seek(range.start)
    }

    /** Fills the picker from the presentation, selecting the shown view, and enables what the layout has. */
    private fun syncViewControls() = withUpdating {
        val p = canvas.presentation
        viewCombo.removeAllItems()
        viewCombo.addItem(WHOLE_LAYOUT)
        p.views.forEach { viewCombo.addItem(it.name) }
        val shown = canvas.shownView.name
        viewCombo.selectedIndex = (p.views.indexOfFirst { it.name == shown } + 1).coerceAtLeast(0)
        viewCombo.isEnabled = p.views.isNotEmpty()
        isometricToggle.isSelected = canvas.shownView.projection == ViewProjection.ISOMETRIC
        syncTurnButtons()
        layersButton.isEnabled = p.layers.isNotEmpty()
        areasButton.isEnabled = p.areas.isNotEmpty()
    }

    private fun layersMenu(): JPopupMenu = JPopupMenu().apply {
        val shown = canvas.shownView
        for (layer in canvas.presentation.layers) {
            add(JCheckBoxMenuItem(layer.name, layer.name !in shown.hiddenLayers).apply {
                addActionListener {
                    val v = canvas.shownView
                    canvas.layoutView = v.copy(hiddenLayers = if (isSelected) v.hiddenLayers - layer.name else v.hiddenLayers + layer.name)
                }
            })
        }
    }

    private fun areasMenu(): JPopupMenu = JPopupMenu().apply {
        val shown = canvas.shownView
        for (area in canvas.presentation.areas) {
            val label = if (area.parent != null) "${area.name} (in ${area.parent})" else area.name
            add(JCheckBoxMenuItem("Collapse $label", area.name in shown.collapsedAreas).apply {
                addActionListener {
                    val v = canvas.shownView
                    canvas.layoutView = v.copy(collapsedAreas = if (isSelected) v.collapsedAreas + area.name else v.collapsedAreas - area.name)
                }
            })
        }
    }

    /** Compact coordinate formatter (drops trailing ".0"). */
    private fun fmt(v: Double): String = if (v == v.toLong().toDouble()) v.toLong().toString() else "%.1f".format(v)

    /** Re-reads the model's folders for new traces/layouts (used by the toolbar and on tab focus). When a trace is
     *  already loaded, also re-applies the current layout so the replay reflects edits made since it was loaded
     *  (e.g. a location dragged on the Layout tab) — otherwise the replay keeps playing the pre-edit model. */
    fun rescan() {
        refreshTraceChoices(); refreshLayoutChoices(); syncLoadEnabled()
        if (currentTraceFile != null && cachedEvents.isNotEmpty()) applyLayout() else if (currentTraceFile == null) updateEmptyState()
    }

    private fun syncLoadEnabled() { loadButton.isEnabled = traceCombo.selectedItem is TraceItem }

    private fun updateEmptyState() {
        loadedLabel.text = "Nothing loaded yet."
        compatLabel.text = if (traceCombo.itemCount == 0)
            "No traces yet — run a simulation on the Run tab, or Browse to a .atf, then press Load."
        else "Select a trace and a layout, then press Load."
    }

    /** Loads the currently-selected trace × layout. Re-reads the trace only when it changed. */
    private fun onLoad() {
        val item = traceCombo.selectedItem as? TraceItem ?: return
        if (item.path == currentTraceFile && cachedEvents.isNotEmpty()) applyLayout() // same trace, maybe new layout
        else loadTrace(item.path)
    }

    private fun refreshTraceChoices() = withUpdating {
        val selected = currentTraceFile
        traceCombo.removeAllItems()
        app.listTraces().forEach { traceCombo.addItem(TraceItem(it)) }
        selected?.let { sel -> selectComboItem(traceCombo) { it.path == sel } }
    }

    private fun refreshLayoutChoices() = withUpdating {
        val previous = layoutCombo.selectedItem as? LayoutChoice
        layoutCombo.removeAllItems()
        // Default to the active editing layout (so Replay shows exactly what the Layout tab shows); fall back
        // to the unified Auto layout — the SAME generator the Layout tab uses — when nothing is authored yet.
        if (app.layout.value != null) layoutCombo.addItem(LayoutChoice.Active)
        layoutCombo.addItem(LayoutChoice.AutoLayout)
        app.listLayouts().forEach { layoutCombo.addItem(LayoutChoice.Saved(it)) }
        // Keep the prior selection when it still exists; else the combo defaults to its first item (the active
        // layout when one exists, otherwise the auto layout).
        if (previous != null) selectComboItem(layoutCombo) { it == previous }
    }

    // ── Loading / pairing ─────────────────────────────────────────────────────────

    /** Reads [path] into the event cache and renders it through the currently chosen layout. */
    fun loadTrace(path: Path) {
        runCatching { TraceFileReader.readAll(path) }
            .onSuccess { (header, events) ->
                cachedHeader = header; cachedEvents = events; currentTraceFile = path
                applyLayout()
            }
            .onFailure { showError("Failed to open trace: ${it.message}") }
    }

    /**
     * After a run, refresh the choices, prefer the active authored layout (else the Auto layout), and load the
     * just-produced [path] — so Simulate → watch flows without manual picking.
     */
    fun showProducedTrace(path: Path) {
        withUpdating {
            refreshTraceChoices()
            refreshLayoutChoices()
            if (traceCombo.itemCount == 0 || (0 until traceCombo.itemCount).none { traceCombo.getItemAt(it).path == path }) {
                traceCombo.addItem(TraceItem(path))
            }
            selectComboItem(traceCombo) { it.path == path }
            selectComboItem(layoutCombo) { it == if (app.layout.value != null) LayoutChoice.Active else LayoutChoice.AutoLayout }
        }
        loadTrace(path)
    }

    /** Rebuilds the replay from the cached trace events and the currently chosen layout (no re-read). */
    private fun applyLayout() {
        val header = cachedHeader ?: return
        if (cachedEvents.isEmpty()) return
        val choice = layoutCombo.selectedItem as? LayoutChoice ?: LayoutChoice.AutoLayout
        val document: LayoutDocument? = when (choice) {
            // The unified generator — trace positions + model geometry, the SAME path the Layout tab uses.
            // null (e.g. no model / probe failure) → loadSource's trace-only safety net still renders elements.
            LayoutChoice.AutoLayout -> app.buildAutoDocument()
            // may be null → behaves like the auto fallback
            LayoutChoice.Active -> app.layout.value?.let { LayoutDocument(it, app.presentation.value) }
            is LayoutChoice.Saved -> when (val read = LayoutDocuments.read(choice.path)) {
                is Decoded.Invalid -> { showError(openFailureMessage(choice.path, read.validation)); return }
                is Decoded.Document -> read.value
            }
        }
        val layout = document?.layout
        appliedChoice = choice
        appliedSavedStamp = (choice as? LayoutChoice.Saved)?.let { fileStamp(it.path) }
        appliedPresentation = document?.presentation ?: LayoutPresentation()
        canvas.presentation = appliedPresentation
        canvas.layoutView = null
        loadSource(AnimationSource(layout, header, cachedEvents, currentTraceFile?.toAbsolutePath()?.parent?.toString(), appliedPresentation))
        updateCompatibility(layout)
        updateLoadedLabel(choice)
    }

    /** The layout the replay is drawn with, which the picker may no longer show until Load is pressed. */
    private var appliedChoice: LayoutChoice? = null

    /** The saved layout file's stamp when the replay last read it, to notice it changing on disk. */
    private var appliedSavedStamp: Pair<Long, Long>? = null

    /**
     * The presentation an exported page carries: the replay's, with the view shown first as it is set now. The
     * whole layout is named for the page; an empty presentation stays empty unless the view on screen is turned
     * to another corner, which only a view can say.
     */
    private fun exportedPresentation(): LayoutPresentation {
        val p = canvas.presentation
        if (p.isEmpty && canvas.shownView.corner == null) return p
        val taken = p.views.map { it.name }.toSet()
        val wholeName = generateSequence(1) { it + 1 }.map { if (it == 1) WHOLE_LAYOUT else "$WHOLE_LAYOUT ($it)" }.first { it !in taken }
        val shown = canvas.shownView.let { if (it.name.isEmpty()) it.copy(name = wholeName) else it }
        return p.copy(views = listOf(shown) + p.views.filter { it.name != shown.name })
    }

    /** The layers, areas and views of the layout the replay is drawn with. */
    private var appliedPresentation: LayoutPresentation = LayoutPresentation()

    /**
     * Redraws the replay with its layout as it is now, when that layout changed while it was shown: the active
     * layout when [activeReloaded], or a saved layout file that was rewritten on disk. The time, the playback and
     * the view stay as they are, so watching the replay while the layout is edited shows each edit in place.
     */
    fun refreshChangedLayout(activeReloaded: Boolean) {
        val header = cachedHeader ?: return
        if (cachedEvents.isEmpty()) return
        val document: LayoutDocument = when (val choice = appliedChoice) {
            LayoutChoice.Active ->
                if (activeReloaded) LayoutDocument(app.layout.value ?: return, app.presentation.value) else return
            is LayoutChoice.Saved -> {
                val now = fileStamp(choice.path) ?: return
                if (now == appliedSavedStamp) return
                appliedSavedStamp = now
                // A file that does not read keeps the replay as it was; the next change is tried again.
                LayoutDocuments.read(choice.path).valueOrNull() ?: return
            }
            else -> return
        }
        val layout = document.layout
        val before = appliedPresentation
        appliedPresentation = document.presentation
        // The view shown stays as it is set (its layers shown or hidden, its areas collapsed or not) while the file
        // leaves it alone; a view the file changed is shown as the file now has it, and one it removed gives way to
        // the layout's first view.
        val shown = canvas.layoutView
        canvas.presentation = appliedPresentation
        if (shown != null && shown.name.isNotEmpty()) {
            val now = appliedPresentation.view(shown.name)
            if (now != before.view(shown.name)) canvas.layoutView = now
        }
        syncViewControls()
        canvas.replaceReplay(ReplayModel.build(AnimationSource(layout, header, cachedEvents, currentTraceFile?.toAbsolutePath()?.parent?.toString(), appliedPresentation)))
        updateCompatibility(layout)
        applyViewTime()
    }

    private fun updateLoadedLabel(choice: LayoutChoice) {
        val trace = currentTraceFile?.fileName?.toString() ?: "—"
        val range = canvas.replay?.timeRange
        val t = range?.let { " — ${cachedEvents.size} events, t = ${"%.1f".format(it.start)}…${"%.1f".format(it.endInclusive)}" } ?: ""
        loadedLabel.text = "Loaded: $trace  ×  $choice$t"
    }

    private fun updateCompatibility(resolvedLayout: AnimationLayout?) {
        val model = canvas.replay
        compatLabel.text = when {
            resolvedLayout == null -> "Auto layout derived from the trace."
            model == null -> " "
            else -> layoutTraceCompatibility(resolvedLayout, model).summary()
        }
    }

    /** Builds the replay model from [source] (auto-layout fallback when null), shows it, and sets the speed. */
    private fun loadSource(source: AnimationSource) {
        var model: ReplayModel = ReplayModel.build(source)
        if (source.layout == null) {
            val fallback = model.autoLayout(source.events, source.header.description)
            model = ReplayModel.build(AnimationSource(fallback, source.header, source.events, source.assetBase))
        }
        canvas.replay = model
        syncOverlayToggles()
        syncViewControls()
        playbackController.pause()
        val range = canvas.viewTimeRange() ?: model.timeRange
        playbackController.timeRange = range
        playbackController.seek(range.start)
        playback.applyAutoSpeed(range.endInclusive - range.start)
    }

    // ── Browse ──────────────────────────────────────────────────────────────────

    /**
     * One "Show …" toggle, paired with the trace content it draws and the capture switch that records it.
     *
     * @property present whether the loaded trace carries anything for this overlay
     * @property captureBox the checkbox on the run bar that has to be ticked *before* the run for it to
     *   carry any — the missing half of the story when the view looks empty
     */
    private class OverlayToggle(
        val box: JCheckBox,
        val label: String,
        val tip: String,
        val captureBox: String,
        val present: (ReplayModel) -> Boolean
    )

    // Computed rather than stored: the first sync happens while the view bar is being built, during
    // construction, and a stored (or lazily-delegated) property declared below that point is not yet
    // initialized when it runs. Four items built on demand costs nothing and cannot be broken by moving
    // this declaration around later.
    private val overlayToggles: List<OverlayToggle>
        get() = listOf(
            OverlayToggle(
                flowFieldToggle, "Show flow field",
                "Show the flow-field gradient heatmap, when the trace carries one",
                "Capture flow field"
            ) { it.flowFieldOverlays.isNotEmpty() },
            OverlayToggle(
                pathsToggle, "Show paths",
                "Show agents' planned routes, when the trace carries them",
                "Capture paths"
            ) { it.agentsWithPaths.isNotEmpty() },
            OverlayToggle(
                vectorsToggle, "Show vectors",
                "Show agents' velocity (blue) and force (orange) arrows, when the trace carries them",
                "Capture velocity\" or \"Capture force"
            ) { it.agentsWithVectors.isNotEmpty() },
            OverlayToggle(
                pulsesToggle, "Show pulses",
                "Show transient event highlights (e.g. completed deliveries), when the trace carries them",
                "Capture pulses"
            ) { it.hasMarkerPulses }
        )

    /**
     * Makes each overlay toggle say what the loaded trace actually contains.
     *
     * These toggles only decide whether to *draw* something; whether it was ever *recorded* is a separate
     * choice made before the run, on the run bar, and every one of those is off by default so an ordinary
     * run pays no capture cost. The two halves were never connected in the interface, so a trace captured
     * without routes met a ticked "Show paths" and drew nothing — indistinguishable from a broken renderer,
     * and it cost a reader of this app an afternoon deciding which it was.
     *
     * The checked state is deliberately left alone. It is the user's standing preference for when a trace
     * *does* carry the overlay, and a trace that lacks one should not silently rewrite it; the label and the
     * disabled control are what carry the news.
     */
    private fun syncOverlayToggles() {
        val replay = canvas.replay
        for (t in overlayToggles) {
            val present = replay != null && t.present(replay)
            t.box.isEnabled = present
            t.box.text = if (replay == null || present) t.label else "${t.label} (not captured)"
            // Before anything is loaded there is no trace to make a claim about, so the toggle keeps its
            // ordinary description and is merely inert. "(not captured)" is reserved for the case that
            // actually misleads: a loaded trace that carries nothing for this overlay.
            t.box.toolTipText = if (replay == null || present) t.tip else
                "This trace carries none. Tick \"${t.captureBox}\" on the run bar before simulating."
        }
    }

    /** A directory created if missing, so the chooser opens *there* (not the user home). */
    private fun ensuredDir(p: Path): java.io.File {
        java.nio.file.Files.createDirectories(p)
        return p.toFile()
    }

    private fun browseTrace() {
        val chooser = JFileChooser(ensuredDir(app.tracesDir)).apply {
            dialogTitle = "Open animation trace (.atf)"
            fileFilter = FileNameExtensionFilter("Animation trace (*.atf)", "atf")
        }
        if (chooser.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) return
        val path = chooser.selectedFile.toPath()
        withUpdating {
            if ((0 until traceCombo.itemCount).none { traceCombo.getItemAt(it).path == path }) traceCombo.addItem(TraceItem(path))
            selectComboItem(traceCombo) { it.path == path }
        }
        loadTrace(path)
    }

    private fun browseLayout() {
        val chooser = JFileChooser(ensuredDir(app.layoutsDir)).apply {
            dialogTitle = "Open layout"
            fileFilter = FileNameExtensionFilter("Animation layout (*.lay.json)", "json")
        }
        if (chooser.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) return
        val choice = LayoutChoice.Saved(chooser.selectedFile.toPath())
        withUpdating { layoutCombo.addItem(choice); layoutCombo.selectedItem = choice }
        applyLayout()
    }

    // ── Helpers ───────────────────────────────────────────────────────────────────

    private inline fun withUpdating(block: () -> Unit) {
        val prev = updating; updating = true
        try { block() } finally { updating = prev }
    }

    private fun <T> selectComboItem(combo: JComboBox<T>, match: (T) -> Boolean) {
        for (i in 0 until combo.itemCount) if (match(combo.getItemAt(i))) { combo.selectedIndex = i; return }
    }

    /**
     * Writes what is currently loaded — this trace, through this layout — as one self-contained web page.
     *
     * The Replay tab is the right home for it because it already holds exactly the two inputs an export
     * needs, and because this is where a layout stops being a work in progress: whatever was polished on
     * the Layout tab and paired with a trace here is what the page will show. The result needs no server
     * and no install, so it can be mailed to someone or posted to a course site as it stands.
     */
    private fun exportHtml() {
        val header = cachedHeader
        if (header == null || cachedEvents.isEmpty()) {
            showError("Load a trace first, then export what you see.")
            return
        }
        val exporter = SelfContainedHtmlExporter.bundled()
        if (exporter == null) {
            showError(SelfContainedHtmlExporter.MISSING_PLAYER_MESSAGE)
            return
        }
        val suggested = (currentTraceFile?.fileName?.toString() ?: "animation")
            .removeSuffix(".gz").removeSuffix(".atf").trim('.')
        // output/, not traces/: an export is something the app produces for the user to keep, and aiming
        // the Save dialog at the folder holding its own input invites the page to be written in among the
        // .atf files it was made from.
        val chooser = JFileChooser(ensuredDir(app.outputDir)).apply {
            dialogTitle = "Export animation to HTML"
            selectedFile = java.io.File(ensuredDir(app.outputDir), "$suggested.html")
        }
        if (chooser.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) return
        val out = chooser.selectedFile.toPath()

        // Export the layout actually on screen, not whichever file happens to be selected: the user may
        // have auto-laid-out or edited it since, and the page should match what they are looking at.
        // The view shown, with the layers and areas as they are set now, goes first so the page opens on it.
        val layout = canvas.replay?.layout
        val exported = exportedPresentation()
        val layoutFile = layout?.let {
            java.nio.file.Files.createTempFile("ksl-export-", ".lay.json")
                .also { tmp -> LayoutDocument(it, exported).write(tmp) }
        }
        try {
            val report = exporter.export(
                trace = currentTraceFile ?: return,
                layout = layoutFile,
                out = out,
                title = suggested,
                view = exported.homeView?.name,
                // A layout with no views carries no projection, so the page is told the one on screen.
                projection = ViewProjection.ISOMETRIC.takeIf { canvas.isometric },
            )
            JOptionPane.showMessageDialog(
                this,
                "Exported to:\n$out\n\n${report.summary()}\n\n" +
                    "This page is self-contained - it needs no server and no KSL install.",
                "Export complete",
                JOptionPane.INFORMATION_MESSAGE
            )
        } catch (e: Exception) {
            showError("Export failed: ${e.message}")
        } finally {
            layoutFile?.let { runCatching { java.nio.file.Files.deleteIfExists(it) } }
        }
    }

    private fun showError(message: String) =
        JOptionPane.showMessageDialog(this, message, "Error", JOptionPane.ERROR_MESSAGE)

    /** A trace choice; displays as the file name. */
    private data class TraceItem(val path: Path) { override fun toString(): String = path.fileName.toString() }

    /** A layout choice in the picker. */
    private sealed class LayoutChoice {
        object Active : LayoutChoice() { override fun toString() = "Active layout (editing)" }
        object AutoLayout : LayoutChoice() { override fun toString() = "Auto layout" }
        data class Saved(val path: Path) : LayoutChoice() { override fun toString(): String = path.fileName.toString() }
    }

    // ── Test hooks (headless) ───────────────────────────────────────────────────────

    /** Loads [path] and returns immediately (the EDT-free path used by tests). */
    internal fun loadTraceForTest(path: Path) = loadTrace(path)

    /** Selects the Auto-layout choice and re-renders. */
    internal fun selectAutoLayoutForTest() {
        withUpdating { selectComboItem(layoutCombo) { it == LayoutChoice.AutoLayout } }
        applyLayout()
    }

    /** Selects a saved layout by file name (must be present in the picker) and re-renders. */
    internal fun selectSavedLayoutForTest(fileName: String) {
        withUpdating { selectComboItem(layoutCombo) { it is LayoutChoice.Saved && it.path.fileName.toString() == fileName } }
        applyLayout()
    }

    /** Picks a saved layout in the picker as the user would, without pressing Load. */
    internal fun pickSavedLayoutForTest(fileName: String) =
        withUpdating { selectComboItem(layoutCombo) { it is LayoutChoice.Saved && it.path.fileName.toString() == fileName } }

    /** The element-binding counts of the layout currently rendered (resources to queues), for swap checks. */
    internal fun renderedLayoutSizeForTest(): Pair<Int, Int> =
        canvas.replay?.layout?.let { it.resources.size to it.queues.size } ?: (0 to 0)

    /** Names offered in the trace picker. */
    internal fun traceChoicesForTest(): List<String> = (0 until traceCombo.itemCount).map { traceCombo.getItemAt(it).toString() }

    /** The compatibility read-out text. */
    internal fun compatibilityTextForTest(): String = compatLabel.text

    /** Whether the Load button is enabled (true once a trace is selectable). */
    internal fun loadEnabledForTest(): Boolean = loadButton.isEnabled

    /** The loaded-state read-out text. */
    internal fun loadedTextForTest(): String = loadedLabel.text

    /** The replay canvas, for the view-bar tests. */
    internal fun previewCanvasForTest(): SimulationCanvas = canvas

    internal fun exportedPresentationForTest(): LayoutPresentation = exportedPresentation()

    /** Whether the Isometric box is ticked, and clicks it. */
    internal fun isometricTickedForTest(): Boolean = isometricToggle.isSelected
    internal fun clickIsometricForTest() = isometricToggle.doClick()

    /** Clicks the turn button, to the right when [clockwise], and whether the turn buttons can be clicked. */
    internal fun clickTurnForTest(clockwise: Boolean) = (if (clockwise) turnRightButton else turnLeftButton).doClick()
    internal fun turnEnabledForTest(): Boolean = turnLeftButton.isEnabled && turnRightButton.isEnabled

    /** The picker's choices: the whole layout, then the layout's views. */
    internal fun viewChoicesForTest(): List<String> = (0 until viewCombo.itemCount).map { viewCombo.getItemAt(it) }

    /** Picks the view at [index] of the picker, as a click would. */
    internal fun selectViewForTest(index: Int) { viewCombo.selectedIndex = index }

    /** The part of the run the playback covers. */
    internal fun playbackRangeForTest(): ClosedRange<Double> = playbackController.timeRange

    /** The replay's current time, for tests. */
    internal fun playbackTimeForTest(): Double = playbackController.currentTime

    /** Moves the replay to [t], for tests. */
    internal fun seekForTest(t: Double) = playbackController.seek(t)

    /** The layers menu's and areas menu's items and whether each is ticked. */
    internal fun layerItemsForTest(): List<Pair<String, Boolean>> =
        layersMenu().subElements.map { (it as JCheckBoxMenuItem).let { m -> m.text to m.isSelected } }

    internal fun areaItemsForTest(): List<Pair<String, Boolean>> =
        areasMenu().subElements.map { (it as JCheckBoxMenuItem).let { m -> m.text to m.isSelected } }

    /** Clicks the item at [index] of the layers or areas menu. */
    internal fun clickLayerItemForTest(index: Int) = (layersMenu().subElements[index] as JCheckBoxMenuItem).doClick()
    internal fun clickAreaItemForTest(index: Int) = (areasMenu().subElements[index] as JCheckBoxMenuItem).doClick()

    /** Clicks the grid toggle, as a user would. */
    internal fun clickGridForTest() = gridToggle.doClick()

    /** Clicks the pan toggle, as a user would. */
    internal fun clickPanForTest() = panToggle.doClick()

    /** Rescan folders, select the trace with [fileName], and press Load — the explicit user flow. */
    internal fun loadByNameForTest(fileName: String) {
        rescan()
        withUpdating { selectComboItem(traceCombo) { it.path.fileName.toString() == fileName } }
        syncLoadEnabled()
        onLoad()
    }

    /** Each overlay toggle as the user sees it: label, and whether it can be clicked. */
    internal fun overlayTogglesForTest(): List<Triple<String, Boolean, String>> =
        overlayToggles.map { Triple(it.box.text, it.box.isEnabled, it.box.toolTipText ?: "") }

    /**
     * Start directories the Browse choosers open in (export here; trace and layout below), created if missing;
     * they should be the model's folders.
     */
    internal fun exportChooserDirForTest(): Path = ensuredDir(app.outputDir).toPath()
    internal fun traceChooserDirForTest(): Path = ensuredDir(app.tracesDir).toPath()
    internal fun layoutChooserDirForTest(): Path = ensuredDir(app.layoutsDir).toPath()

    private companion object {
        /** The name an exported page gives the whole layout when it is the view shown. */
        const val WHOLE_LAYOUT = "Whole layout"
    }
}
