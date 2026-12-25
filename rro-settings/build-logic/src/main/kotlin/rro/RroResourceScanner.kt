package rro

import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult

/**
 * Shared Android `res/` directory walker used by [scanAndroidResDir] and [mergeAndroidResDirs].
 */
internal fun walkAndroidResDir(
    resDir: File,
    onValueElement: (folderName: String, qualifier: String, type: String, name: String, elem: Element) -> Unit,
    onResourceFile: (folderName: String, resType: String, qualifier: String, resName: String, file: File) -> Unit
) {
    if (!resDir.isDirectory) return
    val dbf = DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = true
        isIgnoringComments = true
    }

    val subDirs = resDir.listFiles { f -> f.isDirectory }?.sortedBy { it.name } ?: return
    for (subDir in subDirs) {
        val folderName = subDir.name
        val resTypeFolder = folderName.substringBefore('-')
        val qualifier = folderName.substringAfter('-', missingDelimiterValue = "")

        if (resTypeFolder == "values") {
            val xmlFiles = subDir.listFiles { f -> f.isFile && f.extension.equals("xml", ignoreCase = true) }
                ?.sortedBy { it.name }
                ?: continue
            for (xmlFile in xmlFiles) {
                val root = dbf.newDocumentBuilder().parse(xmlFile).documentElement ?: continue
                val children = root.childNodes
                for (i in 0 until children.length) {
                    val elem = children.item(i) as? Element ?: continue
                    val name = elem.getAttribute("name").trim()
                    if (name.isEmpty()) continue
                    val type = if (elem.tagName == "item") elem.getAttribute("type").trim() else elem.tagName
                    if (type.isEmpty()) continue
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
        onValueElement = { _, qualifier, type, name, elem ->
            val raw = elem.textContent.trim()
            val value = if (type == "string") raw else raw.replace(Regex("\\s+"), " ")
            result[RroResourceKey(type, name, qualifier)] = value
        },
        onResourceFile = { folderName, resType, qualifier, resName, file ->
            result[RroResourceKey(resType, resName, qualifier)] = "res/$folderName/${file.name}"
        }
    )
    return result
}

/**
 * Merges multiple `res/` directories (ordered broad `_or_` -> specific) into [outRoot].
 */
fun mergeAndroidResDirs(orderedSourceDirs: List<File>, outRoot: File) {
    if (outRoot.exists()) outRoot.deleteRecursively()
    outRoot.mkdirs()

    val mergedValuesByFolder = linkedMapOf<String, LinkedHashMap<String, Element>>()
    for (resDir in orderedSourceDirs) {
        walkAndroidResDir(
            resDir = resDir,
            onValueElement = { folderName, _, type, name, elem ->
                mergedValuesByFolder
                    .getOrPut(folderName) { linkedMapOf() }["$type/$name"] = elem
            },
            onResourceFile = { folderName, _, _, _, file ->
                val destSubDir = File(outRoot, folderName).apply { mkdirs() }
                file.copyTo(File(destSubDir, file.name), overwrite = true)
            }
        )
    }

    val dbf = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
    val transformer = TransformerFactory.newInstance().newTransformer().apply {
        setOutputProperty(OutputKeys.INDENT, "yes")
        setOutputProperty("{http://xml.apache.org/xslt}indent-amount", "4")
        setOutputProperty(OutputKeys.ENCODING, "UTF-8")
    }

    for ((folderName, entries) in mergedValuesByFolder) {
        if (entries.isEmpty()) continue
        val outDoc = dbf.newDocumentBuilder().newDocument()
        val resourcesElem = outDoc.createElement("resources")
        outDoc.appendChild(resourcesElem)
        entries.values.forEach { resourcesElem.appendChild(outDoc.importNode(it, true)) }

        val destSubDir = File(outRoot, folderName).apply { mkdirs() }
        transformer.transform(DOMSource(outDoc), StreamResult(File(destSubDir, "rro_merged_values.xml")))
    }
}

/**
 * Resolves merged resources for a concrete target APK from all its contributing sources
 * (broad shared `_or_` sources first, then specific single-target source overriding).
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
        if (narrowest.map { it.second }.distinct().size > 1) {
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

private fun checkBaseResourceParity(
    baseResDir: File,
    sourceResMaps: Map<RroSourceDirSpec, Map<RroResourceKey, String>>
): List<String> {
    val baseResourceIds = scanAndroidResDir(baseResDir).keys.map { it.baseId }.toSet()
    val errors = mutableListOf<String>()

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
    return errors
}

private fun checkCrossLayerCollisions(
    dimensions: List<RroDimension>,
    targetSpecs: List<RroTargetSpec>,
    targetMergedResources: Map<RroTargetSpec, Map<RroResourceKey, ResolvedResourceValue>>
): List<String> {
    val errors = mutableListOf<String>()
    val reported = mutableSetOf<String>()

    for (config in generateAllConfigurations(dimensions)) {
        val activeSpecs = targetSpecs.filter { it.matches(config) }
        val activeKeys = activeSpecs.flatMap { targetMergedResources[it]?.keys.orEmpty() }.toSet()

        for (resKey in activeKeys) {
            val contributors = activeSpecs.filter { targetMergedResources[it]?.containsKey(resKey) == true }
            if (contributors.size <= 1) continue

            val maxLayer = contributors.maxOf { it.layer }
            val topContributors = contributors.filter { it.layer == maxLayer }
            if (topContributors.size <= 1) continue

            val names = topContributors.map { it.dirName }.sorted().joinToString(" & ")
            if (!reported.add("$resKey::$names")) continue

            val suggestedOverlay = canonicalTargetName(
                topContributors.flatMap { it.conditions }.distinctBy { it.dimension.id }
            )
            val configLabel = dimensions.joinToString("+") { config.getValue(it.id) }
            errors += "[Overlay Collision] Resource '$resKey' is overridden by multiple Layer-$maxLayer " +
                "overlays ($names) in configuration [$configLabel]. " +
                "Create a higher-layer resolution overlay '$suggestedOverlay' to explicitly define the winning value."
        }
    }
    return errors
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
    val sourceResMaps = sourceSpecs.associateWith { scanAndroidResDir(it.resDir) }
    val errors = mutableListOf<String>()

    // 1. Every source folder must be non-empty and only override existing base resources
    errors += checkBaseResourceParity(baseResDir, sourceResMaps)

    // 2. Merge each concrete target's contributing sources & check intra-target conflicts
    val targetMergedResources = linkedMapOf<RroTargetSpec, Map<RroResourceKey, ResolvedResourceValue>>()
    for (spec in targetSpecs) {
        val (merged, mergeErrors) = resolveTargetMergedResources(spec, sourceResMaps)
        targetMergedResources[spec] = merged
        errors += mergeErrors
    }

    // 3. Detect orthogonal same-layer collisions across all property combinations
    errors += checkCrossLayerCollisions(dimensions, targetSpecs, targetMergedResources)

    return errors
}
