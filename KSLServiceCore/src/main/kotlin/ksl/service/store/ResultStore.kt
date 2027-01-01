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

import com.github.benmanes.caffeine.cache.Cache
import com.github.benmanes.caffeine.cache.Caffeine
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

/** The capability that produced a stored result. */
@Serializable
enum class ResultKind { RUN, BATCH, OPTIMIZATION, FIT }

/** A retained, content-addressed result: the request that produced it and the
 *  serialized result payload (a `RunResultDto` / `FitResultData`). */
@Serializable
data class StoredResult(
    val resultId: String,
    val kind: ResultKind,
    val createdAt: Instant,
    val request: JsonElement,
    val payload: JsonElement,
)

/**
 * The outcome of a cache-aware run: the stored result, whether it was a full
 * cache hit ([fromCache]), and how many replications were reused from a cached
 * shorter run when this was an incremental top-up ([reusedReplications], 0 when
 * not incremental).
 */
data class CachedResult(
    val stored: StoredResult,
    val fromCache: Boolean,
    val reusedReplications: Int = 0,
)

/**
 * A persistent, content-addressed store of completed results — the keystone of
 * the result side. It is **both** the cache (look up a result by its content
 * key before re-running) **and** the retention backbone for fine-grained
 * projection ([get] by id).
 *
 * Two tiers: Caffeine in memory (size-bounded LRU, the part worth not
 * reinventing) over a thin JSON-on-disk store under the configured result-cache directory
 * (`KSLWork/KSLServer/result-cache/` in the server) (inspectable, survives restart, best-effort —
 * an I/O error is swallowed, never breaking a request).
 *
 * A batch result's per-replication values (each item's `replicationObservations`) are kept beside the result
 * in `observations.json`, never inside it. In a large batch they outweigh the statistics many times over (ten
 * scenarios of 338 responses and 2,000 replications are 6.8 million numbers), and everything that reads a
 * result, a reply, a projection or the memory tier, needs only the statistics. [put] splits them off, and so
 * does a read of a result written with them inside; [payloadWithObservations] puts them back for a comparison
 * that needs them.
 */
class ResultStore(
    dirOf: () -> Path,
    maxMemoryBytes: Long = DEFAULT_MAX_MEMORY_BYTES,
    private val maxDiskEntries: Int = 500,
    private val maxDiskBytes: Long = DEFAULT_MAX_DISK_BYTES,
) {
    /** A store kept in one fixed [dir] (defaults to [defaultDir] for tests and in-process use). */
    constructor(
        dir: Path = defaultDir(),
        maxMemoryBytes: Long = DEFAULT_MAX_MEMORY_BYTES,
        maxDiskEntries: Int = 500,
        maxDiskBytes: Long = DEFAULT_MAX_DISK_BYTES,
    ) : this({ dir }, maxMemoryBytes, maxDiskEntries, maxDiskBytes)

    // The folder follows the workspace when given as a function: a result is written into the current one, and one
    // written into an earlier one is still found there.
    private val myRoots = WorkspaceRoots(dirOf)

    /** The current folder: where results are written, listed and retained. */
    private fun dir(): Path = myRoots.current()

    /** The folder holding [resultId]'s entry: the current one unless only an earlier one has it. */
    private fun dirHolding(resultId: String): Path =
        myRoots.rootFor(resultId) { Files.isRegularFile(it.resolve(resultId).resolve("result.json")) }

    private val json = Json {
        encodeDefaults = true
        allowSpecialFloatingPointValues = true // ControlData bounds can be ±∞
    }
    // Bound the in-memory tier by payload *bytes*, not entry count: a few large
    // batch/experiment results (per-design-point snapshots) won't dominate RAM,
    // and a single result heavier than the budget is simply never memory-cached —
    // it stays on disk, still retrievable for projection. The disk
    // tier is the durable store; the retention cap bounds its growth.
    // Weighed by the length of the JSON written for the entry, which [put] and [readDisk] already have:
    // rendering the payload again just to weigh it doubled the cost of every large result.
    private val memory: Cache<String, Weighed> =
        Caffeine.newBuilder()
            .maximumWeight(maxMemoryBytes)
            .weigher<String, Weighed> { _, value -> value.chars }
            .build()

    /** A retained result with the length of its JSON, the memory tier's weight. */
    private class Weighed(val stored: StoredResult, val chars: Int)
    private val mapSerializer = MapSerializer(String.serializer(), String.serializer())

    // Secondary index for incremental-replication caching: a "family" key (a run
    // identity = the document minus its replication count) -> the retained result
    // ids keyed by their replication count. Kept in its own subdirectory so the
    // retention sweep ignores it.
    private fun familyDir(): Path = dir().resolve("_family")
    private val familyLock = Any()

    init {
        runCatching { Files.createDirectories(dir()) }
    }

    /**
     * Records that [resultId] is being produced now, so it is kept in the current folder when it is stored, even
     * if the workspace changes before then or an earlier folder holds a result with the same id. [cachedRun] does
     * this itself; a caller that stores through [put] calls it when its run starts.
     */
    fun beginRun(resultId: String) {
        myRoots.begin(resultId)
    }

    /** Undoes [beginRun] for a run that did not start or failed, so an earlier copy of the result is found again. */
    fun abandonRun(resultId: String) {
        myRoots.abandon(resultId)
    }

    /** Looks up a result by id (memory → disk → null), promoting a disk hit. */
    fun lookup(resultId: String): StoredResult? {
        memory.getIfPresent(resultId)?.let { return it.stored }
        return readDisk(resultId)?.also { memory.put(resultId, it) }?.stored
    }

    /** Retrieves a retained result for projection. */
    fun get(resultId: String): StoredResult? = lookup(resultId)

    /**
     * The payload of [resultId] with each batch item's per-replication values put back, for a comparison that
     * needs them; the payload alone when there are none. Null when no such result is retained.
     */
    fun payloadWithObservations(resultId: String): JsonElement? {
        val payload = lookup(resultId)?.payload ?: return null
        val observations = readObservations(resultId) ?: return payload
        val obj = payload as? JsonObject ?: return payload
        val items = obj["items"] as? JsonArray ?: return payload
        val merged = items.mapIndexed { i, item ->
            val values = observations.getOrNull(i) as? JsonObject
            if (item is JsonObject && values != null) JsonObject(item + (OBSERVATIONS to values)) else item
        }
        return JsonObject(obj + ("items" to JsonArray(merged)))
    }

    /** Every retained result id (a durable on-disk entry with a `result.json`), for discovery
     *  (`list_results`). Excludes the `_family` index. */
    fun allIds(): List<String> {
        val dir = dir()
        if (!Files.isDirectory(dir)) return emptyList()
        return Files.list(dir).use { stream ->
            stream.filter { Files.isDirectory(it) && Files.isRegularFile(it.resolve("result.json")) }
                .map { it.fileName.toString() }
                .sorted()
                .toList()
        }
    }

    /**
     * Stores a result in both tiers, then enforces the disk retention cap. Returns the result as retained:
     * the same, less any per-replication values, which are kept beside it.
     */
    fun put(stored: StoredResult): StoredResult {
        val (retained, observations) = split(stored)
        val text = json.encodeToString(StoredResult.serializer(), retained)
        memory.put(retained.resultId, Weighed(retained, text.length))
        // Where its run was begun, so a run that spans a change of workspace keeps its result beside its output.
        val root = myRoots.begun(retained.resultId) ?: myRoots.begin(retained.resultId)
        writeDisk(root, retained.resultId, text, observations)
        evictDiskIfNeeded()
        return retained
    }

    /**
     * Runs [produce] only on a cache miss (or when [useCache] is false), storing
     * the result under [key]. On a hit, returns the stored result without
     * running — the "don't re-run an identical document" guarantee. Soundness
     * rests on [key] capturing everything that affects output (the normalized
     * document).
     *
     * A stored result counts as a hit only when [serves] accepts it. A caller whose
     * [produce] can return a failure that is stored for diagnosis passes a check that
     * rejects it, so the identical request runs again and its result replaces the
     * stored one.
     */
    suspend fun cachedRun(
        key: String,
        kind: ResultKind,
        request: JsonElement,
        useCache: Boolean,
        serves: (StoredResult) -> Boolean = { true },
        produce: suspend () -> JsonElement,
    ): CachedResult {
        if (useCache) lookup(key)?.takeIf(serves)?.let { return CachedResult(it, fromCache = true) }
        beginRun(key)
        val payload = try {
            produce()
        } catch (e: Throwable) {
            abandonRun(key)
            throw e
        }
        val stored = put(
            StoredResult(
                resultId = key,
                kind = kind,
                createdAt = Clock.System.now(),
                request = request,
                payload = payload,
            )
        )
        return CachedResult(stored, fromCache = false)
    }

    /**
     * Records that [resultId] is the retained result for run-identity [familyKey]
     * at replication count [size] — the index an incremental top-up consults to
     * find a shorter cached run to extend. Best-effort.
     */
    fun indexFamily(familyKey: String, size: Int, resultId: String) {
        synchronized(familyLock) {
            runCatching {
                // Beside the result it indexes, which is where its run was begun.
                val familyDir = (myRoots.begun(resultId) ?: dir()).resolve("_family")
                Files.createDirectories(familyDir)
                val file = familyDir.resolve("$familyKey.json")
                val current = readFamily(file).toMutableMap()
                current[size.toString()] = resultId
                Files.writeString(file, json.encodeToString(mapSerializer, current))
            }
        }
    }

    /**
     * The `replicationCount -> resultId` members recorded for run-identity
     * [familyKey], filtered to those still retained (a member whose result was
     * evicted is dropped).
     */
    fun familyMembers(familyKey: String): Map<Int, String> {
        val raw = synchronized(familyLock) { readFamily(familyDir().resolve("$familyKey.json")) }
        return raw.mapNotNull { (size, id) ->
            val n = size.toIntOrNull() ?: return@mapNotNull null
            if (lookup(id) != null) n to id else null
        }.toMap()
    }

    private fun readFamily(file: Path): Map<String, String> = runCatching {
        if (!Files.exists(file)) emptyMap() else json.decodeFromString(mapSerializer, Files.readString(file))
    }.getOrDefault(emptyMap())

    /** Reads [resultId] from disk; a result written with its per-replication values inside is split and rewritten. */
    private fun readDisk(resultId: String): Weighed? = runCatching {
        val dir = dirHolding(resultId)
        val file = dir.resolve(resultId).resolve("result.json")
        if (!Files.exists(file)) return@runCatching null
        val text = Files.readString(file)
        val (retained, observations) = split(json.decodeFromString(StoredResult.serializer(), text))
        if (observations == null) Weighed(retained, text.length) else {
            val lean = json.encodeToString(StoredResult.serializer(), retained)
            // Rewriting is housekeeping, not a new result: keep the entry's age, which eviction goes by.
            val entry = dir.resolve(resultId)
            val age = runCatching { Files.getLastModifiedTime(entry) }.getOrNull()
            writeDisk(dir, resultId, lean, observations)
            age?.let { runCatching { Files.setLastModifiedTime(entry, it) } }
            Weighed(retained, lean.length)
        }
    }.getOrNull()

    private fun writeDisk(dir: Path, resultId: String, text: String, observations: JsonArray?) {
        runCatching {
            val entry = dir.resolve(resultId)
            Files.createDirectories(entry)
            // The values first: a result.json without them must never sit beside a missing values file.
            val valuesFile = entry.resolve(OBSERVATIONS_FILE)
            if (observations != null) {
                Files.writeString(valuesFile, json.encodeToString(JsonArray.serializer(), observations))
            } else {
                Files.deleteIfExists(valuesFile)
            }
            Files.writeString(entry.resolve("result.json"), text)
        }
    }

    private fun readObservations(resultId: String): JsonArray? = runCatching {
        val file = dirHolding(resultId).resolve(resultId).resolve(OBSERVATIONS_FILE)
        if (!Files.exists(file)) null else json.decodeFromString(JsonArray.serializer(), Files.readString(file))
    }.getOrNull()

    /**
     * [stored] without its batch items' per-replication values, and those values by item position (null for an
     * item that has none), or null when no item has any.
     */
    private fun split(stored: StoredResult): Pair<StoredResult, JsonArray?> {
        val obj = stored.payload as? JsonObject ?: return stored to null
        val items = obj["items"] as? JsonArray ?: return stored to null
        if (items.none { it is JsonObject && OBSERVATIONS in it }) return stored to null
        val values = JsonArray(items.map { (it as? JsonObject)?.get(OBSERVATIONS) ?: JsonNull })
        val lean = JsonArray(items.map { if (it is JsonObject) JsonObject(it - OBSERVATIONS) else it })
        return stored.copy(payload = JsonObject(obj + ("items" to lean))) to values
    }

    /**
     * Bounds disk growth: evicts the oldest result directories
     * (by last-modified time) until BOTH the entry-count cap [maxDiskEntries] and
     * the total-byte cap [maxDiskBytes] hold, invalidating each from memory. A cap
     * of `0` disables that bound. When anything is evicted, orphaned `_family`
     * index files (no surviving member) are pruned too. Best-effort — an I/O error
     * never breaks a request.
     */
    private fun evictDiskIfNeeded() {
        if (maxDiskEntries <= 0 && maxDiskBytes <= 0) return
        runCatching {
            val dir = dir()
            val entries = Files.list(dir).use { stream ->
                // Result entries (a dir with result.json, or the values file of one whose result.json was never
                // written, which would otherwise outlive every sweep); never the _family index.
                stream.filter { Files.isRegularFile(it.resolve("result.json")) || Files.isRegularFile(it.resolve(OBSERVATIONS_FILE)) }
                    .toList()
            }
            // Oldest first, each paired with its on-disk size.
            val sized = entries
                .sortedBy { runCatching { Files.getLastModifiedTime(it).toMillis() }.getOrDefault(0L) }
                .map { it to dirBytes(it) }
            var count = sized.size
            var total = sized.sumOf { it.second }
            var evicted = false
            for ((entry, bytes) in sized) {
                val overCount = maxDiskEntries > 0 && count > maxDiskEntries
                val overBytes = maxDiskBytes > 0 && total > maxDiskBytes
                if (!overCount && !overBytes) break
                deleteRecursively(entry)
                memory.invalidate(entry.fileName.toString())
                count--
                total -= bytes
                evicted = true
            }
            if (evicted) pruneOrphanedFamilies()
        }
    }

    /** Total bytes of the regular files under [entry] (its `result.json` and any siblings). */
    private fun dirBytes(entry: Path): Long = runCatching {
        Files.walk(entry).use { walk ->
            walk.filter { Files.isRegularFile(it) }.toList()
        }.sumOf { runCatching { Files.size(it) }.getOrDefault(0L) }
    }.getOrDefault(0L)

    /** Deletes `_family` index files that no longer reference any retained result. */
    private fun pruneOrphanedFamilies() {
        synchronized(familyLock) {
            runCatching {
                val dir = dir()
                val familyDir = familyDir()
                if (!Files.isDirectory(familyDir)) return
                val files = Files.list(familyDir).use { stream ->
                    stream.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".json") }.toList()
                }
                for (file in files) {
                    val anyLive = readFamily(file).values.any {
                        Files.exists(dir.resolve(it).resolve("result.json"))
                    }
                    if (!anyLive) runCatching { Files.delete(file) }
                }
            }
        }
    }

    private fun deleteRecursively(path: Path) {
        if (!Files.exists(path)) return
        Files.walk(path).use { walk ->
            walk.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.delete(it) } }
        }
    }

    companion object {
        private const val OBSERVATIONS = "replicationObservations"
        private const val OBSERVATIONS_FILE = "observations.json"

        /** Default in-memory budget for retained result payloads: 64 MB. */
        const val DEFAULT_MAX_MEMORY_BYTES: Long = 64L * 1024 * 1024

        /** Default on-disk budget for the result cache: 128 MB. */
        const val DEFAULT_MAX_DISK_BYTES: Long = 128L * 1024 * 1024

        /** Standalone fallback for a bare `ResultStore()` (`~/.ksl/result-cache`). The server overrides this via
         *  `WorkspaceService.resultCacheDir()`, which places the cache in the KSLWork workspace so `~/.ksl` stays
         *  settings-only. */
        fun defaultDir(): Path =
            Path.of(System.getProperty("user.home")).resolve(".ksl").resolve("result-cache")

        /** Hex SHA-256 of [text] — the content key for a normalized document. */
        fun sha256(text: String): String =
            MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
    }
}
