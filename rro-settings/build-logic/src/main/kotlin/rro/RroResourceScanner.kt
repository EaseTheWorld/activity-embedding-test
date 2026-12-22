package rro

import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

private val scalarValueTags = setOf("bool", "string", "integer", "color", "dimen", "fraction")
private val compositeValueTags = setOf("string-array", "integer-array", "array", "plurals", "style")

/**
 * Shared Android `res/` directory walker used by both [scanAndroidResDir] and [MergeRroResTask]
 * to avoid duplicating values XML / raw resource traversal logic.
 */
internal fun walkAndroidResDir(
    resDir: File,
    namespaceAware: Boolean = false,
    onValueElement: (folderName: String, qualifier: String, type: String, name: String, elem: Element) -> Unit,
    onResourceFile: (folderName: String, resType: String, qualifier: String, resName: String, file: File) -> Unit
) {
    if (!resDir.isDirectory) return
    val dbf = DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = namespaceAware
        isIgnoringComments = true
    }

    val subDirs = resDir.listFiles { f -> f.isDirectory }?.sortedBy { it.name } ?: return
    for (subDir in subDirs) {
        val folderName = subDir.name
        val dashIdx = folderName.indexOf('-')
        val resTypeFolder = if (dashIdx >= 0) folderName.substring(0, dashIdx) else folderName
        val qualifier = if (dashIdx >= 0) folderName.substring(dashIdx + 1) else ""

        if (resTypeFolder == "values") {
            val xmlFiles = subDir.listFiles { f -> f.isFile && f.extension.equals("xml", ignoreCase = true) }
                ?.sortedBy { it.name }
                ?: continue
            for (xmlFile in xmlFiles) {
                val doc = dbf.newDocumentBuilder().parse(xmlFile)
                val root = doc.documentElement ?: continue
                val children = root.childNodes
                for (i in 0 until children.length) {
                    val elem = children.item(i) as? Element ?: continue
                    val tag = elem.tagName
                    val (type, name) = when {
                        tag == "item" -> {
                            val itemType = elem.getAttribute("type").trim()
                            val itemName = elem.getAttribute("name").trim()
                            if (itemType.isEmpty() || itemName.isEmpty()) continue
                            itemType to itemName
                        }
                        tag in scalarValueTags || tag in compositeValueTags -> {
                            val itemName = elem.getAttribute("name").trim()
                            if (itemName.isEmpty()) continue
                            tag to itemName
                        }
                        else -> continue
                    }
                    onValueElement(folderName, qualifier, type, name, elem)
                }
            }
        } else {
            val resFiles = subDir.listFiles { f -> f.isFile }?.sortedBy { it.name } ?: continue
            for (file in resFiles) {
                val rawName = file.name
                val resName = when {
                    rawName.endsWith(".9.png", ignoreCase = true) -> rawName.removeSuffix(".9.png")
                    rawName.contains('.') -> rawName.substringBeforeLast('.')
                    else -> rawName
                }
                onResourceFile(folderName, resTypeFolder, qualifier, resName, file)
            }
        }
    }
}

fun scanAndroidResDir(resDir: File): Map<RroResourceKey, String> {
    val result = linkedMapOf<RroResourceKey, String>()
    walkAndroidResDir(
        resDir = resDir,
        namespaceAware = false,
        onValueElement = { _, qualifier, type, name, elem ->
            val value = if (elem.tagName in compositeValueTags) {
                elem.textContent.trim().replace(Regex("\\s+"), " ")
            } else {
                elem.textContent.trim()
            }
            result[RroResourceKey(type, name, qualifier)] = value
        },
        onResourceFile = { folderName, resType, qualifier, resName, file ->
            result[RroResourceKey(resType, resName, qualifier)] = "res/$folderName/${file.name}"
        }
    )
    return result
}

/**
 * Resolves merged resources for a concrete target APK from all its contributing sources
 * (broad shared `_or_` sources first, then specific single-target source overriding).
 * Only reports an intra-target collision when multiple equally narrowest (minimum `fanOutCount`)
 * contributors provide conflicting values without a narrower override resolving them.
 */
fun resolveTargetMergedResources(
    target: RroTargetSpec,
    sourceResMaps: Map<RroSourceDirSpec, Map<RroResourceKey, String>>
): Pair<Map<RroResourceKey, ResolvedResourceValue>, List<String>> {
    val contributorsByKey = linkedMapOf<RroResourceKey, MutableList<Pair<RroSourceDirSpec, String>>>()
    for (source in target.sources) {
        for ((key, value) in sourceResMaps[source].orEmpty()) {
            contributorsByKey.getOrPut(key) { mutableListOf() } += source to value
        }
    }

    val merged = linkedMapOf<RroResourceKey, ResolvedResourceValue>()
    val errors = mutableListOf<String>()

    for ((key, entries) in contributorsByKey) {
        val minFanOut = entries.minOf { it.first.fanOutCount }
        val narrowest = entries.filter { it.first.fanOutCount == minFanOut }
        val distinctValues = narrowest.map { it.second }.distinct()
        if (distinctValues.size > 1) {
            val details = narrowest.joinToString(" and ") { "'${it.first.dirName}' ('${it.second}')" }
            errors += "[Intra-Target Collision] Target '${target.dirName}' receives conflicting values for '$key' " +
                "from equally specific shared overlays $details. " +
                "Define '$key' explicitly in '${target.dirName}' to resolve."
        }
        val winner = narrowest.last()
        merged[key] = ResolvedResourceValue(winner.second, winner.first.dirName)
    }

    return merged to errors
}

/**
 * Pure verification engine used by `verifyRroOverlays` task and unit tests.
 * Returns a list of human-readable error strings (empty if valid).
 */
fun verifyOverlays(
    dimensions: List<RroDimension>,
    baseResDir: File,
    sourceSpecs: List<RroSourceDirSpec>,
    targetSpecs: List<RroTargetSpec>
): List<String> {
    val baseResources = scanAndroidResDir(baseResDir)
    val baseResourceIds = baseResources.keys.map { it.baseId }.toSet()

    val sourceResMaps = sourceSpecs.associateWith { scanAndroidResDir(it.resDir) }
    val errors = mutableListOf<String>()

    // Check 1: Every source folder must be non-empty and only override existing base resources
    for ((source, resMap) in sourceResMaps) {
        if (resMap.isEmpty()) {
            errors += "[Empty Overlay] '${source.dirName}' defines no resources under ${source.resDir}."
        }
        for (key in resMap.keys) {
            if (key.baseId !in baseResourceIds) {
                errors += "[Missing Base Resource] Overlay '${source.dirName}' overrides '$key', " +
                    "but '${key.baseId}' does not exist in base resources (${baseResDir.path})."
            }
        }
    }

    // Check 2: Merge each concrete target's contributing sources & detect intra-target conflicts
    val targetMergedResources = linkedMapOf<RroTargetSpec, Map<RroResourceKey, ResolvedResourceValue>>()
    for (spec in targetSpecs) {
        val (merged, mergeErrors) = resolveTargetMergedResources(spec, sourceResMaps)
        targetMergedResources[spec] = merged
        errors += mergeErrors
    }

    // Check 3: Same-layer orthogonal collision detection across all vehicle combinations
    val reportedCollisions = mutableSetOf<String>()
    for (config in generateAllVehicleConfigs(dimensions)) {
        val activeSpecs = targetSpecs.filter { it.matches(config) }
        val activeKeys = activeSpecs.flatMap { targetMergedResources[it]?.keys.orEmpty() }.toSet()

        for (resKey in activeKeys) {
            val contributors = activeSpecs.filter { targetMergedResources[it]?.containsKey(resKey) == true }
            if (contributors.size <= 1) continue

            val maxLayer = contributors.maxOf { it.layer }
            val topContributors = contributors.filter { it.layer == maxLayer }
            if (topContributors.size > 1) {
                // Idempotent cross-dimension `_or_` sharing: same origin folder & identical value is safe
                val origins = topContributors.map { targetMergedResources[it]!!.getValue(resKey).originSourceDir }.toSet()
                val values = topContributors.map { targetMergedResources[it]!!.getValue(resKey).value }.toSet()
                if (origins.size == 1 && values.size == 1) continue

                val names = topContributors.map { it.dirName }.sorted().joinToString(" & ")
                val collisionId = "$resKey::$names"
                if (reportedCollisions.add(collisionId)) {
                    val mergedConds = topContributors
                        .flatMap { it.conditions }
                        .distinctBy { it.dimension.id }
                        .sortedBy { it.dimension.order }
                        .joinToString("__") { "${it.dimension.id}_${it.value.lowercase()}" }
                    val configLabel = dimensions.joinToString("+") { config.getValue(it.id) }
                    errors += "[Overlay Collision] Resource '$resKey' is overridden by multiple Layer-$maxLayer " +
                        "overlays ($names) in vehicle config [$configLabel]. " +
                        "Create a higher-layer resolution overlay '$mergedConds' to explicitly define the winning value."
                }
            }
        }
    }

    return errors
}
