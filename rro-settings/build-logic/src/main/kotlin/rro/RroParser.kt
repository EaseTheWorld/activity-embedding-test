package rro

import org.gradle.api.GradleException
import java.io.File

/**
 * Validates the declared RRO dimensions before parsing overlay folders.
 */
fun validateDimensionSchema(dimensions: List<RroDimension>) {
    require(dimensions.isNotEmpty()) {
        "[RRO Schema Error] At least one RroDimension must be declared."
    }
    val dimIds = dimensions.map { it.id.lowercase() }
    require(dimIds.distinct().size == dimIds.size) {
        "[RRO Schema Error] Duplicate dimension IDs found: $dimIds"
    }
    for (dim in dimensions) {
        require(dim.allowedValues.size >= 2) {
            "[RRO Schema Error] Dimension '${dim.id}' must declare at least 2 allowed values (default + override)."
        }
        require(!dim.id.contains("__") && !dim.id.contains("_or_")) {
            "[RRO Schema Error] Dimension ID '${dim.id}' must not contain '__' or '_or_'."
        }
        for (value in dim.allowedValues) {
            val lower = value.lowercase()
            require(!lower.contains("__") && !lower.contains("_or_")) {
                "[RRO Schema Error] Value '$value' in dimension '${dim.id}' must not contain '__' or '_or_'."
            }
        }
    }
}

/**
 * Parses a single dimension segment (`<dim>_<val>` or `<dim>_<val1>_or_<val2>`).
 * Enforces allowed values, canonical value ordering, and rejects redundant full-dimension ORs.
 */
private fun parseSegment(
    segment: String,
    dirName: String,
    dimensions: List<RroDimension>,
    dimById: Map<String, RroDimension>
): Pair<RroDimension, List<String>> {
    val sepIdx = segment.indexOf('_')
    if (sepIdx <= 0 || sepIdx == segment.lastIndex) {
        throw GradleException(
            "[RRO Schema Error] Invalid segment '$segment' in overlay '$dirName'. " +
                "Expected '<dimension>_<value>' or '<dimension>_<val1>_or_<val2>'."
        )
    }
    val dimId = segment.substring(0, sepIdx).lowercase()
    val rawValuesPart = segment.substring(sepIdx + 1)
    val dim = dimById[dimId]
        ?: throw GradleException(
            "[RRO Schema Error] Unknown dimension '$dimId' in overlay '$dirName'. " +
                "Allowed dimensions: ${dimensions.map { it.id }}"
        )

    val rawValues = rawValuesPart.split("_or_")
    if (rawValues.isEmpty() || rawValues.any { it.isBlank() }) {
        throw GradleException(
            "[RRO Schema Error] Invalid '_or_' value list in segment '$segment' of overlay '$dirName'."
        )
    }
    val values = rawValues.map { it.uppercase() }
    for (v in values) {
        if (v !in dim.allowedValues) {
            throw GradleException(
                "[RRO Schema Error] Invalid value '$v' for dimension '$dimId' in overlay '$dirName'. " +
                    "Allowed values: ${dim.allowedValues} (note: '_or_' is for same-dimension values only)."
            )
        }
    }
    if (values.distinct().size != values.size) {
        throw GradleException(
            "[RRO Schema Error] Duplicate value in segment '$segment' of overlay '$dirName': $values"
        )
    }
    if (values.size == dim.allowedValues.size) {
        throw GradleException(
            "[RRO Schema Error] Redundant segment '$segment' in overlay '$dirName': " +
                "all allowed values of '$dimId' are listed; omit '$dimId' instead."
        )
    }
    val canonicalValues = values.sortedBy { dim.allowedValues.indexOf(it) }
    if (values != canonicalValues) {
        val expectedSeg = "${dim.id}_${canonicalValues.joinToString("_or_") { it.lowercase() }}"
        throw GradleException(
            "[RRO Schema Error] Non-canonical value order in '$segment' of overlay '$dirName'. " +
                "Use '$expectedSeg' (schema order: ${dim.allowedValues})."
        )
    }
    return dim to canonicalValues
}

/**
 * Parses an overlay authoring folder using the single uniform grammar:
 * `<dim1>_<val1[_or_val2]>__<dim2>_<val1[_or_val2]>`
 * - `__`   : cross-dimension AND
 * - `_or_` : same-dimension value OR
 */
fun parseOverlaySourceDir(
    dir: File,
    dimensions: List<RroDimension>
): RroSourceDirSpec {
    val dimById = dimensions.associateBy { it.id }
    val dirName = dir.name
    val segments = dirName.split("__")
    if (segments.isEmpty() || segments.any { it.isBlank() }) {
        throw GradleException(
            "[RRO Schema Error] Invalid overlay directory '$dirName'. " +
                "Expected '<dim>_<val>' (use '_or_' for same-dimension OR and '__' for cross-dimension AND)."
        )
    }

    val dimSelections = segments.map { parseSegment(it, dirName, dimensions, dimById) }

    val dimIds = dimSelections.map { it.first.id }
    if (dimIds.distinct().size != dimIds.size) {
        throw GradleException(
            "[RRO Schema Error] Duplicate dimension in overlay '$dirName': $dimIds"
        )
    }
    val canonicalDirName = dimSelections
        .sortedBy { it.first.order }
        .joinToString("__") { (dim, vals) ->
            "${dim.id}_${vals.joinToString("_or_") { it.lowercase() }}"
        }
    if (dirName != canonicalDirName) {
        throw GradleException(
            "[RRO Schema Error] Non-canonical overlay name '$dirName'. " +
                "Rename to '$canonicalDirName' (canonical order: ${dimensions.map { it.id }})."
        )
    }

    var expandedTargets = listOf(emptyList<RroCondition>())
    for ((dim, vals) in dimSelections.sortedBy { it.first.order }) {
        expandedTargets = expandedTargets.flatMap { acc ->
            vals.map { v -> acc + RroCondition(dim, v) }
        }
    }
    for (targetConds in expandedTargets) {
        if (targetConds.all { it.value == it.dimension.defaultValue }) {
            val targetName = canonicalTargetName(targetConds)
            throw GradleException(
                "[RRO Schema Error] Target '$targetName' (from overlay '$dirName') only specifies default value(s). " +
                    "Default values (${dimensions.joinToString { "${it.id}=${it.defaultValue}" }}) belong in the Base App; " +
                    "override the non-default complement instead."
            )
        }
    }

    val resDir = File(dir, "res")
    if (!resDir.isDirectory) {
        throw GradleException(
            "[RRO Schema Error] Missing 'res/' directory inside overlay '$dirName': ${resDir.path}"
        )
    }

    return RroSourceDirSpec(
        dirName = dirName,
        resDir = resDir,
        expandedTargets = expandedTargets
    )
}

fun discoverTargetSpecs(
    overlaysRoot: File,
    dimensions: List<RroDimension>,
    rroBasePackage: String
): Pair<List<RroSourceDirSpec>, List<RroTargetSpec>> {
    validateDimensionSchema(dimensions)
    if (!overlaysRoot.exists()) return emptyList<RroSourceDirSpec>() to emptyList()

    val dirs = overlaysRoot.listFiles { file -> file.isDirectory && !file.name.startsWith(".") }
        ?.sortedBy { it.name }
        ?: emptyList()

    val sourceSpecs = dirs.map { parseOverlaySourceDir(it, dimensions) }

    val targetsByName = linkedMapOf<String, Pair<List<RroCondition>, MutableList<RroSourceDirSpec>>>()
    for (source in sourceSpecs) {
        for (targetConds in source.expandedTargets) {
            val targetName = canonicalTargetName(targetConds)
            val entry = targetsByName.getOrPut(targetName) { targetConds to mutableListOf() }
            entry.second += source
        }
    }

    val targetSpecs = targetsByName.map { (targetName, pair) ->
        val (conditions, contributors) = pair
        val orderedSources = contributors.sortedWith(
            compareByDescending<RroSourceDirSpec> { it.fanOutCount }.thenBy { it.dirName }
        )

        RroTargetSpec(
            dirName = targetName,
            flavorName = toCamelCaseFlavorName(targetName),
            applicationId = "$rroBasePackage.$targetName",
            conditions = conditions,
            priority = computeDefaultPriority(conditions),
            sources = orderedSources
        )
    }.sortedWith(compareBy<RroTargetSpec> { it.priority }.thenBy { it.dirName })

    return sourceSpecs to targetSpecs
}
