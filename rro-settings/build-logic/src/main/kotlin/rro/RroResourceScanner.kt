package rro

import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult

private val formatSpecifierRegex =
    Regex("%(?:(\\d+)\\$)?[-#+ 0,(]*\\d*(?:\\.\\d+)?([tT][a-zA-Z]|[bBhHsScCdoxXeEfgGaA%])")

private val arrayResourceTypes = setOf("string-array", "integer-array", "array")

internal data class ScannedResource(
    val displayValue: String,
    val comparableValue: String,
    val isFileResource: Boolean = false,
    val isFormattedString: Boolean = true
)

/**
 * Extracts normalized Android/Java Formatter argument signature (1-based index -> conversion token)
 * from a `<string>` value, ignoring literal `%%`.
 * Supports sequential (`%d`, `%s`), reordered positional (`%2$s %1$d`), and date/time (`%tY`, `%1$tH`).
 */
internal fun extractFormatSpecifiers(text: String): Map<Int, String> {
    val result = linkedMapOf<Int, String>()
    var nextSequentialPos = 1
    for (match in formatSpecifierRegex.findAll(text)) {
        val rawConv = match.groupValues[2]
        if (rawConv == "%") continue
        val explicitPos = match.groupValues[1].toIntOrNull()
        val pos = explicitPos ?: nextSequentialPos++
        val normalizedConv = if (rawConv.length == 2 && rawConv[0].lowercaseChar() == 't') {
            "t${rawConv[1]}" // Preserve case of date/time suffix (%tY != %ty)
        } else {
            rawConv.lowercase()
        }
        result[pos] = normalizedConv
    }
    return result
}

private fun extractScannedValue(type: String, elem: Element): ScannedResource {
    if (type == "plurals") {
        val items = childItemElements(elem)
        val comparable = items.joinToString("\u001F") { "${it.getAttribute("quantity").trim()}=${it.textContent.trim()}" }
        val display = items.joinToString("; ") { "${it.getAttribute("quantity").trim()}: ${it.textContent.trim()}" }
        return ScannedResource(displayValue = display, comparableValue = comparable)
    }
    if (type in arrayResourceTypes) {
        val items = childItemElements(elem)
        val comparable = items.joinToString("\u001F") { it.textContent.trim() }
        val display = "[${items.joinToString(", ") { it.textContent.trim() }}]"
        return ScannedResource(displayValue = display, comparableValue = comparable)
    }
    val raw = elem.textContent.trim()
    val value = if (type == "string") raw else raw.replace(Regex("\\s+"), " ")
    val formattedAttr = elem.getAttribute("formatted").trim()
    val isFormatted = !formattedAttr.equals("false", ignoreCase = true)
    return ScannedResource(displayValue = value, comparableValue = value, isFormattedString = isFormatted)
}

private fun childItemElements(elem: Element): List<Element> {
    val items = mutableListOf<Element>()
    val nodes = elem.childNodes
    for (i in 0 until nodes.length) {
        val child = nodes.item(i) as? Element ?: continue
        if (child.tagName == "item") items += child
    }
    return items
}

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

internal fun scanAndroidResDirDetailed(resDir: File): Pair<Map<RroResourceKey, ScannedResource>, Set<RroResourceKey>> {
    val result = linkedMapOf<RroResourceKey, ScannedResource>()
    val duplicates = linkedSetOf<RroResourceKey>()
    walkAndroidResDir(
        resDir = resDir,
        onValueElement = { _, qualifier, type, name, elem ->
            val key = RroResourceKey(type, name, qualifier)
            if (result.put(key, extractScannedValue(type, elem)) != null) duplicates += key
        },
        onResourceFile = { folderName, resType, qualifier, resName, file ->
            val key = RroResourceKey(resType, resName, qualifier)
            val path = "res/$folderName/${file.name}"
            if (result.put(key, ScannedResource(displayValue = path, comparableValue = path, isFileResource = true)) != null) {
                duplicates += key
            }
        }
    )
    return result to duplicates
}

fun scanAndroidResDir(resDir: File): Map<RroResourceKey, String> =
    scanAndroidResDirDetailed(resDir).first.mapValues { it.value.displayValue }

/**
 * Merges multiple `res/` directories (ordered broad group/`_or_` -> specific) into [outRoot].
 * Overwrites both XML value entries and file resources cleanly even when extensions change
 * (e.g. `ic_badge.png` overridden by `ic_badge.xml`).
 */
fun mergeAndroidResDirs(orderedSourceDirs: List<File>, outRoot: File) {
    if (outRoot.exists()) outRoot.deleteRecursively()
    outRoot.mkdirs()

    val mergedValuesByFolder = linkedMapOf<String, LinkedHashMap<String, Element>>()
    val mergedFilesByFolder = linkedMapOf<String, LinkedHashMap<String, File>>()
    for (resDir in orderedSourceDirs) {
        walkAndroidResDir(
            resDir = resDir,
            onValueElement = { folderName, _, type, name, elem ->
                mergedValuesByFolder
                    .getOrPut(folderName) { linkedMapOf() }["$type/$name"] = elem
            },
            onResourceFile = { folderName, _, _, resName, file ->
                mergedFilesByFolder
                    .getOrPut(folderName) { linkedMapOf() }[resName] = file
            }
        )
    }

    for ((folderName, filesByResName) in mergedFilesByFolder) {
        val destSubDir = File(outRoot, folderName).apply { mkdirs() }
        for (file in filesByResName.values) {
            file.copyTo(File(destSubDir, file.name), overwrite = true)
        }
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
 * (broad shared group/`_or_` sources first, then specific single-target source overriding).
 */
internal fun resolveTargetMergedResourcesDetailed(
    target: RroTargetSpec,
    sourceResMaps: Map<RroSourceDirSpec, Map<RroResourceKey, ScannedResource>>
): Pair<Map<RroResourceKey, Pair<ScannedResource, String>>, List<String>> {
    val contributorsByKey = linkedMapOf<RroResourceKey, MutableList<Pair<RroSourceDirSpec, ScannedResource>>>()
    for (source in target.sources) {
        for ((key, res) in sourceResMaps[source].orEmpty()) {
            contributorsByKey.getOrPut(key) { mutableListOf() } += source to res
        }
    }

    val merged = linkedMapOf<RroResourceKey, Pair<ScannedResource, String>>()
    val errors = mutableListOf<String>()

    for ((key, entries) in contributorsByKey) {
        val minFanOut = entries.minOf { it.first.fanOutCount }
        val narrowest = entries.filter { it.first.fanOutCount == minFanOut }
        if (narrowest.map { it.second.comparableValue }.distinct().size > 1) {
            val details = narrowest.joinToString(" and ") { "'${it.first.dirName}' ('${it.second.displayValue}')" }
            errors += "[Intra-Target Collision] Target '${target.dirName}' receives conflicting values for '$key' " +
                "from equally specific shared overlays $details. " +
                "Define '$key' explicitly in '${target.dirName}' to resolve."
        }
        val winner = narrowest.last()
        merged[key] = winner.second to winner.first.dirName
    }

    return merged to errors
}

fun resolveTargetMergedResources(
    target: RroTargetSpec,
    sourceResMaps: Map<RroSourceDirSpec, Map<RroResourceKey, String>>
): Pair<Map<RroResourceKey, ResolvedResourceValue>, List<String>> {
    val detailed = sourceResMaps.mapValues { (_, map) ->
        map.mapValues { (_, v) -> ScannedResource(displayValue = v, comparableValue = v) }
    }
    val (merged, errors) = resolveTargetMergedResourcesDetailed(target, detailed)
    return merged.mapValues { (_, pair) -> ResolvedResourceValue(pair.first.displayValue, pair.second) } to errors
}

private fun checkBaseAndSourceIntegrity(
    baseResDir: File,
    baseResources: Map<RroResourceKey, ScannedResource>,
    baseDuplicates: Set<RroResourceKey>,
    sourceResMaps: Map<RroSourceDirSpec, Map<RroResourceKey, ScannedResource>>,
    sourceDuplicates: Map<RroSourceDirSpec, Set<RroResourceKey>>
): List<String> {
    val baseResourceIds = baseResources.keys.map { it.baseId }.toSet()
    val errors = mutableListOf<String>()

    for (dupKey in baseDuplicates) {
        errors += "[Duplicate Resource in Base] Base resources (${baseResDir.path}) define '$dupKey' multiple times."
    }

    for ((source, resMap) in sourceResMaps) {
        for (dupKey in sourceDuplicates[source].orEmpty()) {
            errors += "[Duplicate Resource in Source] Overlay '${source.dirName}' defines '$dupKey' multiple times."
        }
        if (resMap.isEmpty()) {
            errors += "[Empty Overlay] '${source.dirName}' defines no resources under ${source.resDir}."
        }
        for ((key, res) in resMap) {
            if (key.baseId !in baseResourceIds) {
                errors += "[Missing Base Resource] Overlay '${source.dirName}' overrides '$key', " +
                    "but '${key.baseId}' does not exist in base resources (${baseResDir.path})."
                continue
            }
            // Format specifier parity check for formatted <string> resources
            if (key.type == "string") {
                val baseString = baseResources[RroResourceKey("string", key.name, "")]
                if (baseString != null && baseString.isFormattedString) {
                    val baseSpecifiers = extractFormatSpecifiers(baseString.comparableValue)
                    val overlaySpecifiers = if (res.isFormattedString) extractFormatSpecifiers(res.comparableValue) else emptyMap()
                    if (baseSpecifiers != overlaySpecifiers) {
                        errors += "[Format Specifier Mismatch] Overlay '${source.dirName}' overrides '$key' with " +
                            "format specifiers $overlaySpecifiers, but base expects $baseSpecifiers."
                    }
                }
            }
        }
    }
    return errors
}

private fun checkCrossLayerCollisions(
    properties: List<RequiredSystemProperty>,
    targetSpecs: List<RroTargetSpec>,
    targetMergedResources: Map<RroTargetSpec, Map<RroResourceKey, Pair<ScannedResource, String>>>
): List<String> {
    val errors = mutableListOf<String>()
    val reported = mutableSetOf<String>()

    for (config in generateAllConfigurations(properties)) {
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
                topContributors.flatMap { it.conditions }.distinctBy { it.property.dirPrefix }
            )
            val configLabel = properties.joinToString("+") { config.getValue(it.dirPrefix).propertyValue }
            errors += "[Overlay Collision] Resource '$resKey' is overridden by multiple Layer-$maxLayer " +
                "overlays ($names) in configuration [$configLabel]. " +
                "Create a higher-layer resolution overlay '$suggestedOverlay' to explicitly define the winning value."
        }
    }
    return errors
}

/**
 * Detects redundant no-op overrides where a source sets a value identical to what would
 * already be inherited from base or a broader/lower-layer overlay (excluding intentional
 * collision resolutions where multiple lower-layer overlays conflict on that key).
 */
private fun checkRedundantOverrides(
    baseResources: Map<RroResourceKey, ScannedResource>,
    sourceSpecs: List<RroSourceDirSpec>,
    sourceResMaps: Map<RroSourceDirSpec, Map<RroResourceKey, ScannedResource>>,
    targetSpecs: List<RroTargetSpec>,
    targetMergedResources: Map<RroTargetSpec, Map<RroResourceKey, Pair<ScannedResource, String>>>
): List<String> {
    val errors = mutableListOf<String>()
    val targetByName = targetSpecs.associateBy { it.dirName }

    for (source in sourceSpecs) {
        val resMap = sourceResMaps[source].orEmpty()
        val expandedTargets = source.expandedTargets.mapNotNull { targetByName[canonicalTargetName(it)] }
        if (expandedTargets.isEmpty()) continue

        for ((key, res) in resMap) {
            // Only compare values XML entries (file resources like drawables differ in binary content)
            if (res.isFileResource) continue

            var allTargetsRedundant = true
            var redundantOrigin: String? = null

            for (target in expandedTargets) {
                // 1. Check broader shared source within the same target APK
                val broaderSameTarget = target.sources
                    .filter { it.fanOutCount > source.fanOutCount && sourceResMaps[it]?.containsKey(key) == true }
                if (broaderSameTarget.isNotEmpty()) {
                    val minBroaderFanOut = broaderSameTarget.minOf { it.fanOutCount }
                    val narrowestBroader = broaderSameTarget.filter { it.fanOutCount == minBroaderFanOut }
                    // If equally broad shared overlays conflict, repeating one value is an intentional resolution
                    if (narrowestBroader.map { sourceResMaps[it]!!.getValue(key).comparableValue }.distinct().size > 1) {
                        allTargetsRedundant = false
                        break
                    }
                    val parent = narrowestBroader.last()
                    val parentVal = sourceResMaps[parent]!!.getValue(key)
                    if (parentVal.comparableValue == res.comparableValue) {
                        redundantOrigin = parent.dirName
                        continue
                    } else {
                        allTargetsRedundant = false
                        break
                    }
                }

                // 2. Check lower-layer active APKs for this target's conditions
                val targetCondMap = target.conditions.associate { it.property.dirPrefix to it.value }
                val lowerActive = targetSpecs.filter { other ->
                    other.layer < target.layer &&
                        other.conditions.all { targetCondMap[it.property.dirPrefix] == it.value } &&
                        targetMergedResources[other]?.containsKey(key) == true
                }

                if (lowerActive.isEmpty()) {
                    val baseVal = baseResources[key]
                    if (baseVal != null && baseVal.comparableValue == res.comparableValue) {
                        redundantOrigin = "base"
                    } else {
                        allTargetsRedundant = false
                        break
                    }
                } else {
                    val maxLowerLayer = lowerActive.maxOf { it.layer }
                    val topLower = lowerActive.filter { it.layer == maxLowerLayer }
                    // If multiple lower-layer overlays collide, repeating one of their values is an intentional resolution
                    if (topLower.size > 1) {
                        allTargetsRedundant = false
                        break
                    }
                    val (inheritedRes, inheritedOrigin) = targetMergedResources[topLower.single()]!!.getValue(key)
                    if (inheritedRes.comparableValue == res.comparableValue) {
                        redundantOrigin = inheritedOrigin
                    } else {
                        allTargetsRedundant = false
                        break
                    }
                }
            }

            if (allTargetsRedundant && redundantOrigin != null) {
                errors += "[Redundant Override] Overlay '${source.dirName}' sets '$key' to '${res.displayValue}', " +
                    "which is already identical to '$redundantOrigin'. Remove the duplicate entry."
            }
        }
    }
    return errors
}

/**
 * Pure verification engine used by `verifyRroOverlays` task and unit tests.
 * Returns a list of human-readable error strings (empty if valid).
 */
fun verifyOverlays(
    properties: List<RequiredSystemProperty>,
    baseResDir: File,
    sourceSpecs: List<RroSourceDirSpec>,
    targetSpecs: List<RroTargetSpec>,
    mainResDir: File? = null
): List<String> {
    val (baseResources, baseDuplicates) = scanAndroidResDirDetailed(baseResDir)
    val scannedSources = sourceSpecs.associateWith { scanAndroidResDirDetailed(it.resDir) }
    val sourceResMaps = scannedSources.mapValues { it.value.first }
    val sourceDuplicates = scannedSources.mapValues { it.value.second }

    val errors = mutableListOf<String>()

    // 0a. Guard against placing resources in src/main/res/ (which would bleed into EVERY RRO APK)
    if (mainResDir != null && scanAndroidResDirDetailed(mainResDir).first.isNotEmpty()) {
        errors += "[Main Res Contamination] Module main res directory (${mainResDir.path}) must not contain resources; " +
            "place base defaults in ':rro-settings:base' and overrides under 'overlays/'."
    }

    // 0b. Detect declared groups never referenced by any overlay directory
    val usedGroups = sourceSpecs.flatMapTo(linkedSetOf()) { it.referencedGroups }
    for (prop in properties) {
        for (groupAlias in prop.groups.keys) {
            if ((prop.dirPrefix to groupAlias.lowercase()) !in usedGroups) {
                errors += "[Unused Group] Group '$groupAlias' in property '${prop.dirPrefix}' is not referenced by any overlay folder. " +
                    "Remove it, or use a local 'val' union (e.g. 'val $groupAlias = ...') if it is only used for composing other groups."
            }
        }
    }

    // 1. Base & source integrity (duplicate keys, empty overlays, missing base, format specifiers)
    errors += checkBaseAndSourceIntegrity(baseResDir, baseResources, baseDuplicates, sourceResMaps, sourceDuplicates)

    // 2. Merge each concrete target's contributing sources & check intra-target conflicts
    val targetMergedResources = linkedMapOf<RroTargetSpec, Map<RroResourceKey, Pair<ScannedResource, String>>>()
    for (spec in targetSpecs) {
        val (merged, mergeErrors) = resolveTargetMergedResourcesDetailed(spec, sourceResMaps)
        targetMergedResources[spec] = merged
        errors += mergeErrors
    }

    // 3. Detect orthogonal same-layer collisions across all property combinations
    errors += checkCrossLayerCollisions(properties, targetSpecs, targetMergedResources)

    // 4. Detect redundant no-op overrides (identical to base or unambiguous parent/lower-layer value)
    errors += checkRedundantOverrides(baseResources, sourceSpecs, sourceResMaps, targetSpecs, targetMergedResources)

    return errors
}
