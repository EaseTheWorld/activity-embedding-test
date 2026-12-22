package rro

import java.io.File

/**
 * Single orthogonal dimension in the vehicle RRO schema.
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
 * An authoring directory under `rro-settings/overlays/` (may represent a single concrete target
 * or a shared `_or_` folder that fans out to multiple concrete targets).
 */
data class RroSourceDirSpec(
    val dirName: String,
    val overlayDir: File,
    val resDir: File,
    val expandedTargets: List<List<RroCondition>>,
    val explicitPriority: Int?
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
 * - Layer 1 (1D): steering=110, region=120, fuel=130
 * - Layer 2 (2D): steering+region=230, steering+fuel=240, region+fuel=250
 * - Layer 3 (3D): steering+region+fuel=360
 */
fun computeDefaultPriority(conditions: List<RroCondition>): Int {
    val layer = conditions.size
    return layer * 100 + conditions.sumOf { (it.dimension.order + 1) * 10 }
}

fun generateAllVehicleConfigs(dimensions: List<RroDimension>): List<Map<String, String>> {
    var acc = listOf(emptyMap<String, String>())
    for (dim in dimensions) {
        acc = acc.flatMap { current ->
            dim.allowedValues.map { value -> current + (dim.id to value) }
        }
    }
    return acc
}
