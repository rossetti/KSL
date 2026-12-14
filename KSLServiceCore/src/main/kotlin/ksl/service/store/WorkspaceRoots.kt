/*
 *     The KSL provides a discrete-event simulation library for the Kotlin programming language.
 *     Copyright (C) 2023  Manuel D. Rossetti, rossetti@uark.edu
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

package ksl.service.store

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/**
 * The folder a store keeps its results in, when that folder follows the user's workspace.
 *
 * A server's workspace can change while it runs. A result written from then on belongs to the new workspace;
 * one written before stays where it was written and is still found there. So a result is written under the
 * [current] root and looked for with [rootFor]: the root a run of it was last started under in this server's
 * life ([begin]), else the current root if it holds the result, else an earlier root that does.
 *
 * Result ids are content hashes, so the same run in two workspaces has one id. That is why a run is begun
 * explicitly rather than found: rerunning a result first run in an earlier workspace writes it into the current
 * one, not back into the old one.
 *
 * @param currentRoot the current root, looked up on each use.
 */
class WorkspaceRoots(private val currentRoot: () -> Path) {

    // Every root seen, in the order first seen, so a result written before the workspace changed is still found.
    private val myRoots = LinkedHashSet<Path>()

    // The root each result was last begun under, in this server's life.
    private val myBegun = ConcurrentHashMap<String, Path>()

    init {
        current() // the starting root holds the results of earlier sessions, so it is remembered from the outset
    }

    /** The current root, remembered as one results may be found under. */
    fun current(): Path {
        val root = currentRoot()
        synchronized(myRoots) { myRoots.add(root) }
        return root
    }

    /** Records that [resultId] is being produced now, under the current root, and returns that root. */
    fun begin(resultId: String): Path = current().also { myBegun[resultId] = it }

    /** Forgets that [resultId] was begun, for a run that did not start or failed before storing anything. */
    fun abandon(resultId: String) {
        myBegun.remove(resultId)
    }

    /** The root [resultId] was last begun under in this server's life, or null. */
    fun begun(resultId: String): Path? = myBegun[resultId]

    /**
     * The root holding [resultId]: where it was last begun, else the current root if [holds] it there, else the
     * first earlier root that holds it, else the current root.
     */
    fun rootFor(resultId: String, holds: (Path) -> Boolean = { Files.exists(it.resolve(resultId)) }): Path {
        myBegun[resultId]?.let { return it }
        val now = current()
        if (holds(now)) return now
        val earlier = synchronized(myRoots) { myRoots.filter { it != now } }
        return earlier.firstOrNull(holds) ?: now
    }
}
