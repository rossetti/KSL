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

import ksl.service.capability.run.dto.ArtifactRef
import java.nio.file.Files
import java.nio.file.Path

/**
 * The on-disk home for a result's run **work**: each result's `output/` (the
 * model's run output — captured Welch/trace files and the KSL database) under
 * [outputDirFor], and its rendered `artifacts/` (reports, plot images, exports)
 * under [dirFor], both at `<root>/<resultId>/`.
 *
 * In the servers the root is the KSLWork workspace work folder
 * (`WorkspaceService.outputRoot()` → `KSLWork/KSLServer/runs/`), the same layout
 * the desktop apps write into — **not** `~/.ksl`, which stays settings + the
 * `ResultStore` JSON cache only. Because this is now a separate root from
 * `ResultStore`, evicting a cached result JSON does not delete its workspace
 * work; the workspace accumulates run output as it does for the desktop apps.
 *
 * The root may be given as a function, looked up on each use, so a server whose workspace changes writes
 * new runs into the new workspace ([beginRun]); a result written under an earlier root is still found there
 * (see [WorkspaceRoots]).
 *
 * Path resolution is normalized and confined to the artifacts directory, so a
 * hostile artifact name cannot escape the root.
 *
 * @param rootOf the work-output root, looked up on each use; servers pass
 *   the output root of the server's current workspace as a function, so the root follows it.
 * @param baseUrl the address this server is reachable at (see [ArtifactUrls.baseUrl]),
 *   used to stamp an openable [ArtifactRef.url] on every listed artifact. Null — the
 *   default — for in-process and test use, where there is no server to link to; the
 *   refs then carry `path` alone, exactly as before.
 */
class ArtifactStore(
    private val rootOf: () -> Path,
    private val baseUrl: String? = null,
) {
    /**
     * A store with one fixed [root] (defaults to [ResultStore.defaultDir] for tests and in-process use).
     */
    constructor(root: Path = ResultStore.defaultDir(), baseUrl: String? = null) : this({ root }, baseUrl)

    private val myRoots = WorkspaceRoots(rootOf)

    /**
     * Records that [resultId] is being run now, so its output, artifacts and description go under the current
     * root, even when an earlier workspace holds a folder for the same id (ids are content hashes, so a rerun of
     * the same configuration has the same one). Call it when a run starts, before asking for its folders.
     */
    fun beginRun(resultId: String) {
        myRoots.begin(resultId)
    }

    /** Undoes [beginRun] for a run that did not start or failed, so an earlier copy of the result is found again. */
    fun abandonRun(resultId: String) {
        myRoots.abandon(resultId)
    }

    /**
     * Deletes what an earlier attempt at [resultId] left in its folder: the artifacts, the output and the
     * description. Call it when an attempt starts, after [beginRun], so the attempt's result lists only its own
     * files. Files the attempt cannot delete are left, and the attempt goes ahead.
     */
    fun clearRun(resultId: String) {
        val dir = rootFor(resultId).resolve(resultId)
        listOf(dir.resolve(ARTIFACTS), dir.resolve(OUTPUT), dir.resolve(META)).forEach { path ->
            runCatching { path.toFile().deleteRecursively() }
        }
    }

    private fun rootFor(resultId: String): Path = myRoots.rootFor(resultId)

    /** The artifacts directory for [resultId], created on demand. */
    fun dirFor(resultId: String): Path =
        Files.createDirectories(artifactsDir(resultId))

    /** Writes [meta] (JSON) to `<root>/<resultId>/meta.json` — a human-readable description of the run so the
     *  content-hash folder is self-explaining to someone browsing the filesystem. Best-effort; I/O errors swallowed. */
    fun writeMeta(resultId: String, meta: String) {
        runCatching {
            val dir = Files.createDirectories(rootFor(resultId).resolve(resultId))
            Files.writeString(dir.resolve(META), meta)
        }
    }

    /**
     * The server-owned capture/output directory for [resultId]
     * (`<root>/<resultId>/output`) — where a run's redirected output (Welch/trace
     * files, the KSL database) lands. The single source of truth shared by run
     * submission (which stamps it onto the run's output config) and later
     * discovery (reporting, database analysis). Not created here; the run creates
     * it, and readers tolerate its absence.
     */
    fun outputDirFor(resultId: String): Path =
        rootFor(resultId).resolve(resultId).resolve(OUTPUT)

    /**
     * Every artifact recorded for [resultId] as wire refs, ordered by name; an
     * empty list when none have been written (or the result is unknown). Nested
     * files (e.g. `plots/welch.png`) are reported with their relative path as
     * the [ArtifactRef.name].
     */
    fun list(resultId: String): List<ArtifactRef> {
        val dir = artifactsDir(resultId)
        if (!Files.isDirectory(dir)) return emptyList()
        return Files.walk(dir).use { walk ->
            walk.filter { Files.isRegularFile(it) }
                .map { f ->
                    val name = dir.relativize(f).toString().replace('\\', '/')
                    ArtifactRef(
                        name = name,
                        mediaType = mediaTypeOf(f),
                        path = f.toString(),
                        url = ArtifactUrls.forArtifact(baseUrl, resultId, name),
                    )
                }
                .sorted(compareBy { it.name })
                .toList()
        }
    }

    /**
     * Resolves an artifact file by [name] within [resultId]'s artifacts
     * directory, or `null` when it does not exist or would escape the directory
     * (path-traversal guard). [name] may include a nested path (`plots/x.png`).
     */
    fun resolve(resultId: String, name: String): Path? {
        val dir = artifactsDir(resultId).toAbsolutePath().normalize()
        val target = dir.resolve(name).toAbsolutePath().normalize()
        if (!target.startsWith(dir) || !Files.isRegularFile(target)) return null
        return target
    }

    private fun artifactsDir(resultId: String): Path =
        rootFor(resultId).resolve(resultId).resolve(ARTIFACTS)

    private fun mediaTypeOf(f: Path): String =
        when (f.fileName.toString().substringAfterLast('.', "").lowercase()) {
            "html" -> "text/html"
            "md" -> "text/markdown"
            "txt" -> "text/plain"
            "csv" -> "text/csv"
            "json" -> "application/json"
            "png" -> "image/png"
            "svg" -> "image/svg+xml"
            "jpg", "jpeg" -> "image/jpeg"
            "tif", "tiff" -> "image/tiff"
            else -> "application/octet-stream"
        }

    private companion object {
        const val ARTIFACTS = "artifacts"
        const val OUTPUT = "output"
        const val META = "meta.json"
    }
}
