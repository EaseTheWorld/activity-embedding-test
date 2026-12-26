package rro

import org.gradle.api.GradleException
import java.io.File

private val safeDirPrefixRegex = Regex("^[a-z][a-z0-9_]*$")
private val safeTokenRegex = Regex("^[a-z0-9_]+$")

/**
 * Validates declared [RequiredSystemProperty] schemas, values, and named groups.
 */
fun validatePropertySchema(properties: List<RequiredSystemProperty>) {
    require(properties.isNotEmpty()) {
        "[RRO Schema Error] At least one requiredSystemProperty must be declared."
    }
    val prefixes = properties.map { it.dirPrefix.lowercase() }
    require(prefixes.distinct().size == prefixes.size) {
        "[RRO Schema Error] Duplicate property dirPrefix found: $prefixes"
    }
    val propNames = properties.map { it.name }
    require(propNames.distinct().size == propNames.size) {
        "[RRO Schema Error] Duplicate system property names found: $propNames"
    }

    for (prop in properties) {
        require(safeDirPrefixRegex.matches(prop.dirPrefix) && !prop.dirPrefix.contains("__") && !prop.dirPrefix.contains("_or_")) {
            "[RRO Schema Error] Property dirPrefix '${prop.dirPrefix}' must start with [a-z], match [a-z0-9_]+, and not contain '__' or '_or_'."
        }
        require(prop.name.isNotBlank() && !prop.name.contains(",")) {
            "[RRO Schema Error] System property name '${prop.name}' must be non-empty and not contain ','."
        }
        require(prop.values.size >= 2) {
            "[RRO Schema Error] Property '${prop.dirPrefix}' must declare at least 2 allowed values."
        }

        val valueByToken = linkedMapOf<String, RroValueSpec>()
        val seenPropertyValues = linkedSetOf<String>()
        for (value in prop.values) {
            require(safeTokenRegex.matches(value.dirToken) && !value.dirToken.contains("__") && !value.dirToken.contains("_or_")) {
                "[RRO Schema Error] dirToken '${value.dirToken}' in property '${prop.dirPrefix}' must match [a-z0-9_]+ and not contain '__' or '_or_'."
            }
            require(value.propertyValue.isNotBlank() && !value.propertyValue.contains(",")) {
                "[RRO Schema Error] propertyValue '${value.propertyValue}' in property '${prop.dirPrefix}' must be non-empty and not contain ','."
            }
            require(value.dirToken !in valueByToken) {
                "[RRO Schema Error] Duplicate dirToken '${value.dirToken}' in property '${prop.dirPrefix}'."
            }
            require(seenPropertyValues.add(value.propertyValue)) {
                "[RRO Schema Error] Duplicate propertyValue '${value.propertyValue}' in property '${prop.dirPrefix}'."
            }
            valueByToken[value.dirToken] = value
        }

        for ((rawGroupName, members) in prop.groups) {
            val groupKey = rawGroupName.lowercase()
            require(safeTokenRegex.matches(groupKey) && !groupKey.contains("__") && !groupKey.contains("_or_")) {
                "[RRO Schema Error] Group name '$rawGroupName' in property '${prop.dirPrefix}' must match [a-z0-9_]+ and not contain '__' or '_or_'."
            }
            require(groupKey !in valueByToken) {
                "[RRO Schema Error] Group name '$rawGroupName' collides with a value dirToken in property '${prop.dirPrefix}'."
            }
            require(members.size >= 2) {
                "[RRO Schema Error] Group '$rawGroupName' in property '${prop.dirPrefix}' must contain at least 2 values."
            }
            val resolved = members.map { member ->
                val expected = valueByToken[member.dirToken]
                require(expected != null && expected == member) {
                    "[RRO Schema Error] Group '$rawGroupName' in property '${prop.dirPrefix}' references unknown value '$member'. " +
                        "Allowed values: ${prop.values.map { it.propertyValue }}"
                }
                expected
            }
            require(resolved.distinct().size == resolved.size) {
                "[RRO Schema Error] Group '$rawGroupName' in property '${prop.dirPrefix}' contains duplicate values: ${members.map { it.propertyValue }}"
            }
            require(resolved.size < prop.values.size) {
                "[RRO Schema Error] Group '$rawGroupName' in property '${prop.dirPrefix}' includes all allowed values; omit the property instead."
            }
        }
    }
}

private data class ParsedSegment(
    val property: RequiredSystemProperty,
    val values: List<RroValueSpec>,
    val referencedGroups: Set<Pair<String, String>>
)

/**
 * Parses a single property segment (`<dirPrefix>_<token>`, `<dirPrefix>_<group>`, or `<dirPrefix>_<t1>_or_<t2>`).
 * Supports multi-word `dirPrefix` (e.g. `drive_mode`), literal tokens, and declared group aliases.
 */
private fun parseSegment(
    segment: String,
    dirName: String,
    properties: List<RequiredSystemProperty>,
    propertiesByLongestPrefix: List<RequiredSystemProperty>
): ParsedSegment {
    val lowerSegment = segment.lowercase()
    val prop = propertiesByLongestPrefix.firstOrNull { lowerSegment.startsWith("${it.dirPrefix}_") }
        ?: throw GradleException(
            "[RRO Schema Error] Invalid or unknown property dirPrefix in segment '$segment' of overlay '$dirName'. " +
                "Expected '<dirPrefix>_<value|group>'. Allowed dirPrefixes: ${properties.map { it.dirPrefix }}"
        )

    val rawTokensPart = lowerSegment.substring(prop.dirPrefix.length + 1)
    if (rawTokensPart.isBlank()) {
        throw GradleException(
            "[RRO Schema Error] Missing value or group after dirPrefix '${prop.dirPrefix}_' in overlay '$dirName'."
        )
    }

    val rawTokens = rawTokensPart.split("_or_")
    if (rawTokens.isEmpty() || rawTokens.any { it.isBlank() }) {
        throw GradleException(
            "[RRO Schema Error] Invalid '_or_' token list in segment '$segment' of overlay '$dirName'."
        )
    }

    val valueByToken = prop.values.associateBy { it.dirToken }
    val groupByAlias = prop.groups.entries.associate { (groupKey, members) ->
        groupKey.lowercase() to members.sortedBy { prop.values.indexOf(it) }
    }

    val referencedGroups = linkedSetOf<Pair<String, String>>()
    val resolvedTokenPairs = rawTokens.map { rawToken ->
        when {
            rawToken in valueByToken -> rawToken to listOf(valueByToken.getValue(rawToken))
            rawToken in groupByAlias -> {
                referencedGroups += prop.dirPrefix to rawToken
                rawToken to groupByAlias.getValue(rawToken)
            }
            else -> throw GradleException(
                "[RRO Schema Error] Invalid value or group '$rawToken' for property '${prop.dirPrefix}' in overlay '$dirName'. " +
                    "Allowed tokens: ${prop.values.map { it.dirToken }}" +
                    (if (prop.groups.isNotEmpty()) ", groups: ${prop.groups.keys}" else "") +
                    " (note: '_or_' is for same-property values/groups only)."
            )
        }
    }

    val expandedValues = resolvedTokenPairs.flatMap { it.second }
    if (expandedValues.distinct().size != expandedValues.size) {
        throw GradleException(
            "[RRO Schema Error] Duplicate or overlapping value in segment '$segment' of overlay '$dirName': ${expandedValues.map { it.dirToken }}"
        )
    }
    if (expandedValues.size == prop.values.size) {
        throw GradleException(
            "[RRO Schema Error] Redundant segment '$segment' in overlay '$dirName': " +
                "all allowed values of '${prop.dirPrefix}' are covered; omit '${prop.dirPrefix}' instead."
        )
    }

    // Enforce canonical token ordering by each token's earliest index in prop.values
    val canonicalTokens = resolvedTokenPairs
        .sortedBy { pair -> pair.second.minOf { prop.values.indexOf(it) } }
        .map { it.first }
    val actualTokens = resolvedTokenPairs.map { it.first }
    if (actualTokens != canonicalTokens) {
        val expectedSeg = "${prop.dirPrefix}_${canonicalTokens.joinToString("_or_")}"
        throw GradleException(
            "[RRO Schema Error] Non-canonical token order in '$segment' of overlay '$dirName'. " +
                "Use '$expectedSeg' (schema order: ${prop.values.map { it.dirToken }})."
        )
    }

    val canonicalExpandedValues = expandedValues.sortedBy { prop.values.indexOf(it) }
    return ParsedSegment(prop, canonicalExpandedValues, referencedGroups)
}

/**
 * Parses an overlay authoring folder using the single uniform grammar:
 * `<dirPrefix1>_<val_or_group>__<dirPrefix2>_<val_or_group>`
 * - `__`   : cross-property AND
 * - `_or_` : same-property value/group OR
 */
fun parseOverlaySourceDir(
    dir: File,
    properties: List<RequiredSystemProperty>
): RroSourceDirSpec {
    val propertiesByLongestPrefix = properties.sortedByDescending { it.dirPrefix.length }
    val dirName = dir.name
    if (dirName != dirName.lowercase()) {
        throw GradleException(
            "[RRO Schema Error] Overlay directory '$dirName' must be lowercase (rename to '${dirName.lowercase()}')."
        )
    }
    val segments = dirName.split("__")
    if (segments.isEmpty() || segments.any { it.isBlank() }) {
        throw GradleException(
            "[RRO Schema Error] Invalid overlay directory '$dirName'. " +
                "Expected '<dirPrefix>_<value|group>' (use '_or_' for same-property OR and '__' for cross-property AND)."
        )
    }

    val propSelections = segments.map { parseSegment(it, dirName, properties, propertiesByLongestPrefix) }

    val prefixes = propSelections.map { it.property.dirPrefix }
    if (prefixes.distinct().size != prefixes.size) {
        throw GradleException(
            "[RRO Schema Error] Duplicate property in overlay '$dirName': $prefixes"
        )
    }

    // Enforce canonical property ordering across `__` segments
    val actualOrder = propSelections.map { it.property.order }
    if (actualOrder != actualOrder.sorted()) {
        val canonicalSegmentOrder = segments.zip(propSelections)
            .sortedBy { it.second.property.order }
            .joinToString("__") { it.first }
        throw GradleException(
            "[RRO Schema Error] Non-canonical overlay name '$dirName'. " +
                "Rename to '$canonicalSegmentOrder' (canonical order: ${properties.map { it.dirPrefix }})."
        )
    }

    var expandedTargets = listOf(emptyList<RroCondition>())
    for (sel in propSelections.sortedBy { it.property.order }) {
        expandedTargets = expandedTargets.flatMap { acc ->
            sel.values.map { v -> acc + RroCondition(sel.property, v) }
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
        expandedTargets = expandedTargets,
        referencedGroups = propSelections.flatMapTo(linkedSetOf()) { it.referencedGroups }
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

    // Ensure camelCase AGP productFlavor names never collide (e.g. `a_b__c` vs `a__b_c`)
    val flavorOwners = linkedMapOf<String, String>()
    for (spec in targetSpecs) {
        val existing = flavorOwners.putIfAbsent(spec.flavorName, spec.dirName)
        if (existing != null) {
            throw GradleException(
                "[RRO Schema Error] AGP flavor name collision: targets '$existing' and '${spec.dirName}' " +
                    "both map to flavor '${spec.flavorName}'. Use distinct dirPrefix/dirToken names."
            )
        }
    }

    return sourceSpecs to targetSpecs
}
