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

package ksl.server.rest

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import ksl.service.capability.run.schema.SchemaTranslator

// The models and bundles operations of the REST service, with the helpers only they use.

fun KslRestService.listBundles() = registry.listBundles()

/** JARs in the bundle directories refused as non-bundles or incomplete bundles,
 *  as a JSON array of {jar, reason} — so a user knows to (re)assemble them. */
fun KslRestService.skippedBundles(): JsonElement = buildJsonArray {
    registry.skipped().forEach { add(buildJsonObject { put("jar", it.jar.toString()); put("reason", it.reason) }) }
}

fun KslRestService.listModels(bundleId: String): List<String> = registry.listModels(bundleId)

/** A model's identity plus catalog-led input/output JSON Schemas, or null. */
fun KslRestService.describe(bundleId: String, modelId: String): JsonObject? {
    val descriptor = try {
        registry.describeModel(bundleId, modelId)
    } catch (e: Exception) {
        null
    } ?: return null
    return buildJsonObject {
        put("modelIdentifier", descriptor.modelIdentifier)
        put("modelName", descriptor.modelName)
        putJsonArray("supportedApps") { registry.modelKinds(bundleId, modelId).forEach { add(it.name) } }
        putJsonArray("responseNames") { descriptor.responseNames.forEach { add(it) } }
        put("hasCatalog", descriptor.catalog != null)
        put("inputSchema", SchemaTranslator.inputSchema(descriptor))
        put("outputSchema", SchemaTranslator.outputSchema(descriptor))
    }
}

// ----- authoring help -----
