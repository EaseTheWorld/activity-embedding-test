package rro

import org.gradle.api.GradleException
import java.io.File
import java.util.Properties

/**
 * Validates that dimension IDs and values are strictly disjoint and free of reserved operator tokens
 * so that single `_or_` lookahead parsing is 100% unambiguous.
 */
fun validateDimensionSchema(dimensions: List<RroDimension>) {
    require(dimensions.isNotEmpty()) {
        "[RRO Schema Error] At least one RroDimension must be declared."
    }
    val dimIds = dimensions.map { it.id.lowercase() }
    require(dimIds.distinct().size == dimIds.size) {
        "[RRO Schema Error] Duplicate dimension IDs found: $dimIds"
    }
    val allVals = mutableSetOf<String>()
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
            allVals += lower
        }
    }
    val overlap = dimIds.toSet().intersect(allVals)
    require(overlap.isEmpty()) {
        "[RRO Schema Error] Dimension IDs and values must be disjoint for unambiguous '_or_' parsing: $overlap"
    }
}

/**
 * Splits a directory name into top-level DNF OR-clauses by looking ahead after each `_or_`:
 * - Followed by `<knownDim>_` -> cross-dimension OR (new DNF clause)
 * - Followed by `<value>`     -> same-dimension OR (stays inside current clause)
 */
fun splitTopLevelOrClauses(dirName: String, dimensions: List<RroDimension>): List<String> {
    if (dirName.contains("__or__")) {
        throw GradleException(
            "[RRO Schema Error] Use single '_or_' instead of '__or__' in '$dirName' " +
                "(e.g. 'region_usa_or_fuel_ev')."
        )
    }
    val dimPrefixes = dimensions.map { "${it.id}_" }
    val clauses = mutableListOf<String>()
    var start = 0
    var searchFrom = 0

    while (true) {
        val idx = dirName.indexOf("_or_", startIndex = searchFrom)
        if (idx < 0) {
            clauses += dirName.substring(start)
            break
        }
        val after = dirName.substring(idx + 4)
        if (dimPrefixes.any { after.startsWith(it) }) {
            clauses += dirName.substring(start, idx)
            start = idx + 4
        }
        searchFrom = idx + 4
    }
    return clauses
}

fun parseOverlaySourceDir(
    dir: File,
    dimensions: List<RroDimension>
): RroSourceDirSpec {
    val dimById = dimensions.associateBy { it.id }
    val dirName = dir.name
    val orClauses = splitTopLevelOrClauses(dirName, dimensions)
    if (orClauses.isEmpty() || orClauses.any { it.isBlank() }) {
        throw GradleException(
            "[RRO Schema Error] Invalid overlay directory '$dirName'. " +
                "Expected '<dim>_<val>' (use '_or_' for OR and '__' for AND)."
        )
    }

    val canonicalOrClauses = mutableListOf<String>()
    val expandedTargets = linkedMapOf<String, List<RroCondition>>()

    for (clause in orClauses) {
        val segments = clause.split("__")
        if (segments.isEmpty() || segments.any { it.isBlank() }) {
            throw GradleException(
                "[RRO Schema Error] Invalid AND clause '$clause' in overlay '$dirName'."
            )
        }

        val dimSelections = mutableListOf<Pair<RroDimension, List<String>>>()
        for (segment in segments) {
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
                            "Allowed values: ${dim.allowedValues}"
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
            dimSelections += dim to canonicalValues
        }

        val dimIds = dimSelections.map { it.first.id }
        if (dimIds.distinct().size != dimIds.size) {
            throw GradleException(
                "[RRO Schema Error] Duplicate dimension in clause '$clause' of overlay '$dirName': $dimIds"
            )
        }
        val canonicalClause = dimSelections
            .sortedBy { it.first.order }
            .joinToString("__") { (dim, vals) ->
                "${dim.id}_${vals.joinToString("_or_") { it.lowercase() }}"
            }
        if (clause != canonicalClause) {
            throw GradleException(
                "[RRO Schema Error] Non-canonical clause '$clause' in overlay '$dirName'. " +
                    "Rename clause to '$canonicalClause' (canonical order: ${dimensions.map { it.id }})."
            )
        }
        canonicalOrClauses += canonicalClause

        var clauseTargets = listOf(emptyList<RroCondition>())
        for ((dim, vals) in dimSelections.sortedBy { it.first.order }) {
            clauseTargets = clauseTargets.flatMap { acc ->
                vals.map { v -> acc + RroCondition(dim, v) }
            }
        }
        for (targetConds in clauseTargets) {
            val targetName = canonicalTargetName(targetConds)
            if (targetConds.all { it.value == it.dimension.defaultValue }) {
                throw GradleException(
                    "[RRO Schema Error] Target '$targetName' (from overlay '$dirName') only specifies default value(s). " +
                        "Default values (${dimensions.joinToString { "${it.id}=${it.defaultValue}" }}) belong in the Base App; " +
                        "override the non-default complement instead."
                )
            }
            expandedTargets[targetName] = targetConds
        }
    }

    if (canonicalOrClauses.distinct().size != canonicalOrClauses.size) {
        throw GradleException(
            "[RRO Schema Error] Duplicate '_or_' clause in overlay '$dirName'."
        )
    }

    val resDir = File(dir, "res")
    if (!resDir.isDirectory) {
        throw GradleException(
            "[RRO Schema Error] Missing 'res/' directory inside overlay '$dirName': ${resDir.path}"
        )
    }

    val propsFile = File(dir, "overlay.properties")
    val props = Properties().apply {
        if (propsFile.isFile) {
            propsFile.inputStream().use { load(it) }
        }
    }
    val explicitPriority = props.getProperty("priority")?.trim()?.toIntOrNull()
    if (explicitPriority != null && expandedTargets.size > 1) {
        throw GradleException(
            "[RRO Schema Error] Explicit 'priority' in overlay.properties is only supported on single-target overlays, " +
                "not shared OR overlay '$dirName'."
        )
    }

    return RroSourceDirSpec(
        dirName = dirName,
        overlayDir = dir,
        resDir = resDir,
        expandedTargets = expandedTargets.values.toList(),
        explicitPriority = explicitPriority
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
        val explicitPriority = orderedSources.firstOrNull { it.explicitPriority != null }?.explicitPriority
        val priority = explicitPriority ?: computeDefaultPriority(conditions)

        RroTargetSpec(
            dirName = targetName,
            flavorName = toCamelCaseFlavorName(targetName),
            applicationId = "$rroBasePackage.$targetName",
            conditions = conditions,
            priority = priority,
            sources = orderedSources
        )
    }.sortedWith(compareBy<RroTargetSpec> { it.priority }.thenBy { it.dirName })

    return sourceSpecs to targetSpecs
}
