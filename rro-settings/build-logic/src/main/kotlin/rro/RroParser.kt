package rro

import org.gradle.api.GradleException
import java.io.File

/**
 * Validates declared [RequiredSystemProperty] schemas, values, and named groups.
 */
fun validatePropertySchema(properties: List<RequiredSystemProperty>) {
    require(properties.isNotEmpty()) {
        "[RRO Schema Error] At least one requiredSystemProperty must be declared."
    }
    val aliases = properties.map { it.alias.lowercase() }
    require(aliases.distinct().size == aliases.size) {
        "[RRO Schema Error] Duplicate property aliases found: $aliases"
    }
    val propNames = properties.map { it.name }
    require(propNames.distinct().size == propNames.size) {
        "[RRO Schema Error] Duplicate system property names found: $propNames"
    }

    for (prop in properties) {
        require(prop.alias.isNotBlank() && !prop.alias.contains("__") && !prop.alias.contains("_or_")) {
            "[RRO Schema Error] Property alias '${prop.alias}' must be non-empty and not contain '__' or '_or_'."
        }
        require(prop.name.isNotBlank() && !prop.name.contains(",")) {
            "[RRO Schema Error] System property name '${prop.name}' must be non-empty and not contain ','."
        }
        require(prop.allowedValues.size >= 2) {
            "[RRO Schema Error] Property '${prop.alias}' must declare at least 2 allowed values."
        }

        val valueByLower = linkedMapOf<String, String>()
        for (value in prop.allowedValues) {
            val lower = value.lowercase()
            require(lower.isNotEmpty() && !lower.contains("__") && !lower.contains("_or_") && !value.contains(",")) {
                "[RRO Schema Error] Value '$value' in property '${prop.alias}' must be non-empty and not contain '__', '_or_', or ','."
            }
            require(lower !in valueByLower) {
                "[RRO Schema Error] Duplicate value (case-insensitive) '$value' in property '${prop.alias}'."
            }
            valueByLower[lower] = value
        }

        for ((rawGroupName, members) in prop.groups) {
            val groupKey = rawGroupName.lowercase()
            require(groupKey.isNotEmpty() && !groupKey.contains("__") && !groupKey.contains("_or_")) {
                "[RRO Schema Error] Group name '$rawGroupName' in property '${prop.alias}' must be non-empty and not contain '__' or '_or_'."
            }
            require(groupKey !in valueByLower) {
                "[RRO Schema Error] Group name '$rawGroupName' collides with an allowed value in property '${prop.alias}'."
            }
            require(members.size >= 2) {
                "[RRO Schema Error] Group '$rawGroupName' in property '${prop.alias}' must contain at least 2 values."
            }
            val resolved = members.map { member ->
                valueByLower[member.lowercase()]
                    ?: throw IllegalArgumentException(
                        "[RRO Schema Error] Group '$rawGroupName' in property '${prop.alias}' references unknown value '$member'. " +
                            "Allowed values: ${prop.allowedValues}"
                    )
            }
            require(resolved.distinct().size == resolved.size) {
                "[RRO Schema Error] Group '$rawGroupName' in property '${prop.alias}' contains duplicate values: $members"
            }
            require(resolved.size < prop.allowedValues.size) {
                "[RRO Schema Error] Group '$rawGroupName' in property '${prop.alias}' includes all allowed values; omit the property instead."
            }
        }
    }
}

/**
 * Parses a single property segment (`<alias>_<val>`, `<alias>_<group>`, or `<alias>_<t1>_or_<t2>`).
 * Supports both literal allowed values and declared group aliases, enforcing canonical ordering.
 */
private fun parseSegment(
    segment: String,
    dirName: String,
    properties: List<RequiredSystemProperty>,
    propByAlias: Map<String, RequiredSystemProperty>
): Pair<RequiredSystemProperty, List<String>> {
    val sepIdx = segment.indexOf('_')
    if (sepIdx <= 0 || sepIdx == segment.lastIndex) {
        throw GradleException(
            "[RRO Schema Error] Invalid segment '$segment' in overlay '$dirName'. " +
                "Expected '<alias>_<value|group>' or '<alias>_<v1>_or_<v2>'."
        )
    }
    val alias = segment.substring(0, sepIdx).lowercase()
    val rawTokensPart = segment.substring(sepIdx + 1)
    val prop = propByAlias[alias]
        ?: throw GradleException(
            "[RRO Schema Error] Unknown property alias '$alias' in overlay '$dirName'. " +
                "Allowed aliases: ${properties.map { it.alias }}"
        )

    val rawTokens = rawTokensPart.split("_or_")
    if (rawTokens.isEmpty() || rawTokens.any { it.isBlank() }) {
        throw GradleException(
            "[RRO Schema Error] Invalid '_or_' token list in segment '$segment' of overlay '$dirName'."
        )
    }

    val valueByLower = prop.allowedValues.associateBy { it.lowercase() }
    val groupByLower = prop.groups.entries.associate { (groupKey, members) ->
        groupKey.lowercase() to members.map { valueByLower.getValue(it.lowercase()) }
            .sortedBy { prop.allowedValues.indexOf(it) }
    }

    // Resolve each token to either a single value or a group's expanded values
    val resolvedTokenPairs = rawTokens.map { rawToken ->
        val tokenLower = rawToken.lowercase()
        when {
            tokenLower in valueByLower -> tokenLower to listOf(valueByLower.getValue(tokenLower))
            tokenLower in groupByLower -> tokenLower to groupByLower.getValue(tokenLower)
            else -> throw GradleException(
                "[RRO Schema Error] Invalid value or group '$rawToken' for property '$alias' in overlay '$dirName'. " +
                    "Allowed values: ${prop.allowedValues}" +
                    (if (prop.groups.isNotEmpty()) ", groups: ${prop.groups.keys}" else "") +
                    " (note: '_or_' is for same-property values/groups only)."
            )
        }
    }

    val expandedValues = resolvedTokenPairs.flatMap { it.second }
    if (expandedValues.distinct().size != expandedValues.size) {
        throw GradleException(
            "[RRO Schema Error] Duplicate or overlapping value in segment '$segment' of overlay '$dirName': $expandedValues"
        )
    }
    if (expandedValues.size == prop.allowedValues.size) {
        throw GradleException(
            "[RRO Schema Error] Redundant segment '$segment' in overlay '$dirName': " +
                "all allowed values of '$alias' are covered; omit '$alias' instead."
        )
    }

    // Enforce canonical token ordering by each token's earliest index in allowedValues
    val canonicalTokens = resolvedTokenPairs
        .sortedBy { pair -> pair.second.minOf { prop.allowedValues.indexOf(it) } }
        .map { it.first }
    val actualTokens = resolvedTokenPairs.map { it.first }
    if (actualTokens != canonicalTokens) {
        val expectedSeg = "${prop.alias}_${canonicalTokens.joinToString("_or_")}"
        throw GradleException(
            "[RRO Schema Error] Non-canonical token order in '$segment' of overlay '$dirName'. " +
                "Use '$expectedSeg' (schema order: ${prop.allowedValues})."
        )
    }

    val canonicalExpandedValues = expandedValues.sortedBy { prop.allowedValues.indexOf(it) }
    return prop to canonicalExpandedValues
}

/**
 * Parses an overlay authoring folder using the single uniform grammar:
 * `<alias1>_<val_or_group>__<alias2>_<val_or_group>`
 * - `__`   : cross-property AND
 * - `_or_` : same-property value/group OR
 */
fun parseOverlaySourceDir(
    dir: File,
    properties: List<RequiredSystemProperty>
): RroSourceDirSpec {
    val propByAlias = properties.associateBy { it.alias }
    val dirName = dir.name
    val segments = dirName.split("__")
    if (segments.isEmpty() || segments.any { it.isBlank() }) {
        throw GradleException(
            "[RRO Schema Error] Invalid overlay directory '$dirName'. " +
                "Expected '<alias>_<value|group>' (use '_or_' for same-property OR and '__' for cross-property AND)."
        )
    }

    val propSelections = segments.map { parseSegment(it, dirName, properties, propByAlias) }

    val aliases = propSelections.map { it.first.alias }
    if (aliases.distinct().size != aliases.size) {
        throw GradleException(
            "[RRO Schema Error] Duplicate property in overlay '$dirName': $aliases"
        )
    }

    // Enforce canonical property ordering across `__` segments
    val actualOrder = propSelections.map { it.first.order }
    if (actualOrder != actualOrder.sorted()) {
        val canonicalSegmentOrder = segments.zip(propSelections)
            .sortedBy { it.second.first.order }
            .joinToString("__") { it.first }
        throw GradleException(
            "[RRO Schema Error] Non-canonical overlay name '$dirName'. " +
                "Rename to '$canonicalSegmentOrder' (canonical order: ${properties.map { it.alias }})."
        )
    }

    var expandedTargets = listOf(emptyList<RroCondition>())
    for ((prop, vals) in propSelections.sortedBy { it.first.order }) {
        expandedTargets = expandedTargets.flatMap { acc ->
            vals.map { v -> acc + RroCondition(prop, v) }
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
    properties: List<RequiredSystemProperty>,
    rroBasePackage: String
): Pair<List<RroSourceDirSpec>, List<RroTargetSpec>> {
    validatePropertySchema(properties)
    if (!overlaysRoot.exists()) return emptyList<RroSourceDirSpec>() to emptyList()

    val dirs = overlaysRoot.listFiles { file -> file.isDirectory && !file.name.startsWith(".") }
        ?.sortedBy { it.name }
        ?: emptyList()

    val sourceSpecs = dirs.map { parseOverlaySourceDir(it, properties) }

    // Detect duplicate overlay scopes (e.g. `region_overseas` and `region_usa_or_eur` coexisting)
    val scopeOwners = linkedMapOf<Set<String>, String>()
    for (source in sourceSpecs) {
        val scope = source.expandedTargets.map { canonicalTargetName(it) }.toSet()
        val existingOwner = scopeOwners.putIfAbsent(scope, source.dirName)
        if (existingOwner != null) {
            throw GradleException(
                "[Duplicate Overlay Scope] Overlays '$existingOwner' and '${source.dirName}' expand to the exact same " +
                    "target APK set (${scope.sorted()}). Consolidate them into a single overlay folder."
            )
        }
    }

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
