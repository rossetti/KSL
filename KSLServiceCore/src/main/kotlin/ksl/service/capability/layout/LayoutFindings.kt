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
 *     along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package ksl.service.capability.layout

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import ksl.app.animation.diagnostics.LayoutFinding
import ksl.app.animation.diagnostics.LayoutFix

/**
 * Layout findings in the form the server replies with: each finding's facts, and its fix as the operations
 * [LayoutEdits] applies, so a caller can make any one fix with the edit tool exactly as Tidy would.
 */
object LayoutFindings {

    /** [finding] as a JSON object: its check, severity, element, message, when it was seen, and its fix. */
    fun toJson(finding: LayoutFinding): JsonObject = buildJsonObject {
        put("check", finding.check.id)
        put("severity", finding.severity.name.lowercase())
        put("kind", finding.kind)
        put("name", finding.name)
        finding.other?.let { put("other", it) }
        put("message", finding.message)
        finding.time?.let { put("time", it) }
        finding.fix?.let { fix ->
            putJsonObject("fix") {
                put("description", fix.description)
                put("operations", operations(fix))
            }
        }
    }

    /** [fix] as the edit operations that make it, in order. */
    fun operations(fix: LayoutFix): JsonArray = buildJsonArray { addAll(fix) }

    private fun kotlinx.serialization.json.JsonArrayBuilder.addAll(fix: LayoutFix) {
        when (fix) {
            is LayoutFix.Move -> add(op("move") { put("kind", fix.kind.name.lowercase()); put("name", fix.name); put("x", fix.x); put("y", fix.y) })
            is LayoutFix.HideName -> add(op("label") { put("kind", fix.kind.name.lowercase()); put("name", fix.name); put("visible", false) })
            is LayoutFix.Queue -> add(op("queue") {
                put("name", fix.name); put("growthDegrees", fix.growthDegrees); put("spacing", fix.spacing); put("maxShown", fix.maxShown)
            })
            is LayoutFix.MoverColor -> add(op("mover") { put("name", fix.name); put("color", fix.color) })
            is LayoutFix.TransporterColor -> add(op("transporter") { put("name", fix.name); put("color", fix.color) })
            is LayoutFix.EntityColor -> add(op("entityStyle") { put("type", fix.type); put("color", fix.color) })
            is LayoutFix.Route -> add(op("route") { put("from", fix.from.name); put("to", fix.to.name) })
            is LayoutFix.Together -> fix.fixes.forEach { addAll(it) }
        }
    }

    private fun op(name: String, fields: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit): JsonObject =
        buildJsonObject { put("op", name); fields() }
}
