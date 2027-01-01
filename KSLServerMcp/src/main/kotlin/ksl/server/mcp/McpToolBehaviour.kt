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


package ksl.server.mcp

import io.modelcontextprotocol.kotlin.sdk.types.ToolAnnotations

/**
 * What each tool does to the world, as MCP tool annotations: whether it only reads, whether it can destroy or
 * overwrite something, and whether repeating a call with the same arguments has no further effect. A host uses
 * these to decide what it may run without asking the user.
 *
 * Every tool is listed, so registering one that is not fails at once: a new tool states its behaviour, it does
 * not inherit the protocol's defaults, which assume the worst (destructive, open world). Every tool is closed
 * world: it acts on this server's models, results, documents and settings, never on the outside world.
 */
object McpToolBehaviour {

    /** Reads, or computes without keeping anything. */
    private val READS = ToolAnnotations(readOnlyHint = true, destructiveHint = false, idempotentHint = true, openWorldHint = false)

    /** Adds a result, report or file without changing what exists; a repeated call gives the same thing back. */
    private val ADDS = ToolAnnotations(readOnlyHint = false, destructiveHint = false, idempotentHint = true, openWorldHint = false)

    /** Adds a job each time it is called. */
    private val STARTS = ToolAnnotations(readOnlyHint = false, destructiveHint = false, idempotentHint = false, openWorldHint = false)

    /** Replaces, removes or stops something that exists: a document, a file, a setting, a running job. */
    private val CHANGES = ToolAnnotations(readOnlyHint = false, destructiveHint = true, idempotentHint = true, openWorldHint = false)

    /** Changes a layout by a list of edits; repeating one may not be safe, since an add fails the second time. */
    private val EDITS = ToolAnnotations(readOnlyHint = false, destructiveHint = true, idempotentHint = false, openWorldHint = false)

    /**
     * The textbook and source-code tools, which only the suite serves; every one reads. The standalone server
     * serves the rest of [names].
     */
    val textbookAndCodeNames: Set<String> = setOf(
        "search_textbook", "get_section", "get_chapter_outline", "list_chapters", "get_exercises",
        "get_related_sections", "search_code", "get_class", "get_example", "get_package_overview",
        "find_subclasses", "get_related_examples", "list_modules", "get_server_info",
    )

    private val byName: Map<String, ToolAnnotations> = buildMap {
        listOf(
            // discovery and orientation
            "get_started", "list_bundles", "list_models", "describe_model", "get_workspace",
            // templates, validation and cost previews
            "run_template", "experiment_template", "optimization_template", "fit_template",
            "validate_run_config", "validate_experiment_config", "validate_optimization_config", "validate_fit_config",
            "validate_animation_layout", "validate_moda_study",
            "preview_run_config", "preview_experiment_config", "preview_optimization_config", "preview_fit_config",
            "bundle_authoring_candidates", "preview_bundle_authoring", "auto_layout",
            // runs in flight and retained results
            "get_run_events", "get_run_result", "get_result", "list_results", "list_responses", "get_response",
            "get_design_point", "get_artifacts", "get_artifact", "get_trace_facts",
            // a model's working layouts
            "list_animation_layouts", "open_animation_layout", "get_animation_playbook", "check_animation_layout",
            // documents
            "list_documents", "load_document",
            // result databases
            "db_status", "db_experiments", "db_summary", "db_compare", "db_views", "db_view",
            // input analysis and generation, computed and returned
            "summarize_data", "acf_analysis", "shift_analysis", "family_frequency_bootstrap", "list_distributions",
            "get_fit_data_summary", "get_fit_scoring",
            // decision studies, computed and returned
            "list_value_functions", "run_moda_study",
        ).forEach { put(it, READS) }
        textbookAndCodeNames.forEach { put(it, READS) }
        listOf(
            "run_model", "run_config", "run_experiment", "experiment_config", "run_optimization",
            "run_optimization_config", "fit_dataset", "fit_config",
            "get_fit_report",
            "db_compare_report", "db_summary_report", "db_export", "experiment_regression", "db_open_external",
        ).forEach { put(it, ADDS) }
        put("submit_run", STARTS)
        listOf(
            "save_document", "delete_document", "export_layout", "assemble_bundle", "set_workspace", "cancel_run",
            // each replaces the image, page or frames an earlier call for the same run made
            "render_animation_layout", "render_animation_html", "render_animation_frames",
            // a large sample is written to a file named for it, replacing one of that name
            "generate_variates",
            // the working layout or a version of that name is replaced
            "save_animation_layout", "save_layout_version", "restore_layout_version",
        ).forEach { put(it, CHANGES) }
        put("edit_animation_layout", EDITS)
        put("tidy_animation_layout", EDITS)
    }

    /** The annotations of the tool [name]; a tool not listed here is an error, so none is registered unstated. */
    fun of(name: String): ToolAnnotations =
        byName[name] ?: throw IllegalArgumentException("tool '$name' has no stated behaviour in McpToolBehaviour")

    /** Every tool with a stated behaviour. */
    val names: Set<String> get() = byName.keys
}
