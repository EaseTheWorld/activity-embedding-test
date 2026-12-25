package rro

import java.io.File

/**
 * Single orthogonal dimension in the RRO schema.
 * The first entry of [allowedValues] is always the Base App default (Layer 0).
 */
data class RroDimension(
    val id: String,
    val propertyName: String,
    val allowedValues: List<String>,
    val order: Int
) {
    val defaultValue: String get() = allowedValues.first()
}

data class RroCondition(
    val dimension: RroDimension,
    val value: String
)

/**
 * An authoring directory under `overlays/` (may represent a single concrete target
 * or a shared `_or_` folder that fans out to multiple concrete targets).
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
    val requiredPropNames: String get() = conditions.joinToString(",") { it.dimension.propertyName }
    val requiredPropValues: String get() = conditions.joinToString(",") { it.value }

    fun matches(config: Map<String, String>): Boolean =
        conditions.all { config[it.dimension.id] == it.value }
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
        .sortedBy { it.dimension.order }
        .joinToString("__") { "${it.dimension.id}_${it.value.lowercase()}" }

/**
 * Deterministic priority formula by layer and dimension order:
 * `layer * 1000 + sum((order + 1) * 10)`
 * - Layer 1 (1D): order 0 -> 1010, order 1 -> 1020, order 2 -> 1030
 * - Layer 2 (2D): (0+1) -> 2030, (0+2) -> 2040, (1+2) -> 2050
 * - Layer 3 (3D): (0+1+2) -> 3060
 * Uses a 1000-wide band per layer so even schemas with 10+ dimensions never overflow into the next layer.
 */
fun computeDefaultPriority(conditions: List<RroCondition>): Int {
    val layer = conditions.size
    return layer * 1000 + conditions.sumOf { (it.dimension.order + 1) * 10 }
}

fun generateAllConfigurations(dimensions: List<RroDimension>): List<Map<String, String>> {
    var acc = listOf(emptyMap<String, String>())
    for (dim in dimensions) {
        acc = acc.flatMap { current ->
            dim.allowedValues.map { value -> current + (dim.id to value) }
        }
    }
    return acc
}
