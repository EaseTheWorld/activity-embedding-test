package rro

import java.io.File

/**
 * Optional interface for enum classes whose Android `requiredSystemPropertyValue`
 * differs from `enum.name` (e.g. `"en-US"`, `"gt-line"`, `"1.0"`).
 * Plain enums without this interface use `enum.name` as `propertyValue`
 * and `enum.name.lowercase()` as `dirToken`.
 */
interface RroPropertyValue {
    val propertyValue: String
}

/**
 * Single allowed value of a [RequiredSystemProperty].
 * - [dirToken]      : POSIX/Android-package-safe lowercase folder & APK token (e.g. `"usa"`, `"gt_line"`)
 * - [propertyValue] : exact Android `requiredSystemPropertyValue` string (e.g. `"USA"`, `"gt-line"`)
 */
data class RroValueSpec(
    val dirToken: String,
    val propertyValue: String
)

/**
 * Single orthogonal Android RRO `requiredSystemProperty` dimension.
 * - [dirPrefix] : short folder/APK prefix (e.g. `"region"` -> `overlays/region_<value|group>/`)
 * - [name]      : actual Android `requiredSystemPropertyName` (e.g. `"persist.vendor.car.region"`)
 * - [values]    : permitted values in canonical order
 * - [groups]    : named subsets of [values] (e.g. `"overseas" -> [USA, EUR]`)
 */
data class RequiredSystemProperty(
    val dirPrefix: String,
    val name: String,
    val values: List<RroValueSpec>,
    val groups: Map<String, List<RroValueSpec>> = emptyMap(),
    val order: Int
)

data class RroCondition(
    val property: RequiredSystemProperty,
    val value: RroValueSpec
)

/**
 * An authoring directory under `overlays/` (may represent a single concrete target
 * or a shared group / `_or_` folder that fans out to multiple concrete targets).
 */
data class RroSourceDirSpec(
    val dirName: String,
    val resDir: File,
    val expandedTargets: List<List<RroCondition>>,
    /** `(dirPrefix, groupAlias)` pairs referenced in this overlay folder's name. */
    val referencedGroups: Set<Pair<String, String>> = emptySet()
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
    val requiredPropValues: String get() = conditions.joinToString(",") { it.value.propertyValue }

    fun matches(config: Map<String, RroValueSpec>): Boolean =
        conditions.all { config[it.property.dirPrefix] == it.value }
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
        .joinToString("__") { "${it.property.dirPrefix}_${it.value.dirToken}" }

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

fun generateAllConfigurations(properties: List<RequiredSystemProperty>): List<Map<String, RroValueSpec>> {
    var acc = listOf(emptyMap<String, RroValueSpec>())
    for (prop in properties) {
        acc = acc.flatMap { current ->
            prop.values.map { value -> current + (prop.dirPrefix to value) }
        }
    }
    return acc
}
