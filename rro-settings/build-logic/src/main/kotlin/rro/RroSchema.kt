package rro

import java.io.File

/**
 * Single orthogonal Android RRO `requiredSystemProperty` dimension.
 * - [alias]         : short folder/APK identifier (e.g. `"region"`)
 * - [name]          : actual Android `requiredSystemPropertyName` (e.g. `"persist.vendor.car.region"`)
 * - [allowedValues] : exact permitted `requiredSystemPropertyValue` strings (original casing preserved)
 * - [groups]        : named subsets of [allowedValues] (e.g. `"overseas" -> ["USA", "EUR"]`)
 */
data class RequiredSystemProperty(
    val alias: String,
    val name: String,
    val allowedValues: List<String>,
    val groups: Map<String, List<String>> = emptyMap(),
    val order: Int
)

data class RroCondition(
    val property: RequiredSystemProperty,
    val value: String
)

/**
 * An authoring directory under `overlays/` (may represent a single concrete target
 * or a shared group / `_or_` folder that fans out to multiple concrete targets).
 */
data class RroSourceDirSpec(
    val dirName: String,
    val resDir: File,
    val expandedTargets: List<List<RroCondition>>
) {
    val fanOutCount: Int get() = expandedTargets.size
    val isSharedOr: Boolean get() = fanOutCount > 1
}

/**
 * A concrete Android RRO APK / AGP product flavor generated from one or more contributing source folders.
 */
data class RroTargetSpec(
    val dirName: String,
    val flavorName: String,
    val applicationId: String,
    val conditions: List<RroCondition>,
    val priority: Int,
    /** Contributing source folders ordered from broadest (largest fanOutCount) to most specific (fanOutCount == 1). */
    val sources: List<RroSourceDirSpec>
) {
    val layer: Int get() = conditions.size
    val requiredPropNames: String get() = conditions.joinToString(",") { it.property.name }
    val requiredPropValues: String get() = conditions.joinToString(",") { it.value }

    fun matches(config: Map<String, String>): Boolean =
        conditions.all { config[it.property.alias] == it.value }
}

data class RroResourceKey(
    val type: String,
    val name: String,
    val qualifier: String
) {
    val baseId: String get() = "$type/$name"
    override fun toString(): String =
        if (qualifier.isEmpty()) "$type/$name" else "$type-$qualifier/$name"
}

data class ResolvedResourceValue(
    val value: String,
    val originSourceDir: String
)

fun toCamelCaseFlavorName(dirName: String): String {
    val tokens = dirName.split("_").filter { it.isNotEmpty() }
    return tokens.mapIndexed { idx, token ->
        val lower = token.lowercase()
        if (idx == 0) lower else lower.replaceFirstChar { it.uppercaseChar() }
    }.joinToString("")
}

fun canonicalTargetName(conditions: List<RroCondition>): String =
    conditions
        .sortedBy { it.property.order }
        .joinToString("__") { "${it.property.alias}_${it.value.lowercase()}" }

/**
 * Deterministic priority formula by layer and property order:
 * `layer * 1000 + sum((order + 1) * 10)`
 * - Layer 1 (1D): order 0 -> 1010, order 1 -> 1020, order 2 -> 1030
 * - Layer 2 (2D): (0+1) -> 2030, (0+2) -> 2040, (1+2) -> 2050
 * - Layer 3 (3D): (0+1+2) -> 3060
 */
fun computeDefaultPriority(conditions: List<RroCondition>): Int {
    val layer = conditions.size
    return layer * 1000 + conditions.sumOf { (it.property.order + 1) * 10 }
}

fun generateAllConfigurations(properties: List<RequiredSystemProperty>): List<Map<String, String>> {
    var acc = listOf(emptyMap<String, String>())
    for (prop in properties) {
        acc = acc.flatMap { current ->
            prop.allowedValues.map { value -> current + (prop.alias to value) }
        }
    }
    return acc
}
