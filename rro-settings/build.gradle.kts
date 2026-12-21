import org.w3c.dom.Element
import java.util.Properties
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult

plugins {
    alias(libs.plugins.android.application)
}

// ============================================================================
// 1. RRO Schema & Naming Convention (Single Source of Truth)
//    - First value in each dimension is the Base App default (Layer 0).
//    - Uses persist.vendor.* properties for easy runtime switching during testing.
//
//    Folder Naming Grammar (POSIX-safe [a-z0-9_] only):
//      - `<dim>_<val>`                  : Single condition (e.g. `region_usa`)
//      - `<dim>_<val1>_or_<val2>`       : Same-dimension OR (e.g. `region_usa_or_eur`)
//      - `<seg1>__<seg2>`               : Cross-dimension AND (e.g. `region_usa_or_eur__fuel_ev`)
//      - `<clause1>_or_<clause2>`       : Cross-dimension OR / DNF (e.g. `region_usa_or_fuel_ev`)
//        (Unambiguous because dimension keys and values are strictly disjoint:
//         `_or_<dim>_` starts a new DNF clause; `_or_<val>` continues the current dimension.)
// ============================================================================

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

data class RroSourceDirSpec(
    val dirName: String,
    val overlayDir: File,
    val resDir: File,
    val expandedTargets: List<List<RroCondition>>,
    val explicitPriority: Int?
) {
    /** Number of concrete AND targets this folder fans out to (1 = specific, >1 = shared OR). */
    val fanOutCount: Int get() = expandedTargets.size
    val isSharedOr: Boolean get() = fanOutCount > 1
}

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

val rroTargetPackage = "com.example.lifecycleapp"
val rroBasePackage = "$rroTargetPackage.rro"

val rroDimensions = listOf(
    RroDimension(
        id = "steering",
        propertyName = "persist.vendor.car.steering",
        allowedValues = listOf("LHD", "RHD"),
        order = 0
    ),
    RroDimension(
        id = "region",
        propertyName = "persist.vendor.car.region",
        allowedValues = listOf("KOR", "USA", "EUR"),
        order = 1
    ),
    RroDimension(
        id = "fuel",
        propertyName = "persist.vendor.car.fuel",
        allowedValues = listOf("GASOLINE", "EV", "HEV"),
        order = 2
    )
)
val rroDimensionById = rroDimensions.associateBy { it.id }

// Guarantee dimension IDs and values are strictly disjoint so single `_or_` is 100% unambiguous
run {
    val dimIds = rroDimensions.map { it.id.lowercase() }.toSet()
    val allVals = rroDimensions.flatMap { it.allowedValues }.map { it.lowercase() }.toSet()
    val overlap = dimIds.intersect(allVals)
    require(overlap.isEmpty()) {
        "[RRO Schema Error] Dimension IDs and values must be disjoint for unambiguous '_or_' parsing: $overlap"
    }
}

// Target app + library resource directories merged into com.example.lifecycleapp APK
val targetResourceDirs: List<File> = listOf(
    rootProject.file("app/src/main/res"),
    rootProject.file("common-ui-settings/src/main/res"),
    rootProject.file("feature-door/src/main/res"),
    rootProject.file("feature-seat/src/main/res"),
    rootProject.file("feature-home/src/main/res")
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
 * Optional override via overlays/<dir>/overlay.properties (priority=<int>).
 */
fun computeDefaultPriority(conditions: List<RroCondition>): Int {
    val layer = conditions.size
    return layer * 100 + conditions.sumOf { (it.dimension.order + 1) * 10 }
}

/**
 * Splits a directory name into top-level DNF OR-clauses by looking ahead after each `_or_`:
 * - Followed by `<knownDim>_` -> cross-dimension OR (new DNF clause)
 * - Followed by `<value>`     -> same-dimension OR (stays inside current clause)
 */
fun splitTopLevelOrClauses(dirName: String): List<String> {
    if (dirName.contains("__or__")) {
        throw GradleException(
            "[RRO Schema Error] Use single '_or_' instead of '__or__' in '$dirName' " +
                "(e.g. 'region_usa_or_fuel_ev')."
        )
    }
    val dimPrefixes = rroDimensions.map { "${it.id}_" }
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

fun parseOverlaySourceDir(dir: File): RroSourceDirSpec {
    val dirName = dir.name
    val orClauses = splitTopLevelOrClauses(dirName)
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

        // Parse each dimension segment: `<dim>_<val1>_or_<val2>`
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
            val dim = rroDimensionById[dimId]
                ?: throw GradleException(
                    "[RRO Schema Error] Unknown dimension '$dimId' in overlay '$dirName'. " +
                        "Allowed dimensions: ${rroDimensions.map { it.id }}"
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

        // Enforce unique dimensions & canonical dimension ordering within clause (steering -> region -> fuel)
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
                    "Rename clause to '$canonicalClause' (canonical order: ${rroDimensions.map { it.id }})."
            )
        }
        canonicalOrClauses += canonicalClause

        // Cartesian product (DNF expansion) for this clause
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
                        "Default values (${rroDimensions.joinToString { "${it.id}=${it.defaultValue}" }}) belong in the Base App; " +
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

fun discoverTargetSpecs(overlaysRoot: File): Pair<List<RroSourceDirSpec>, List<RroTargetSpec>> {
    if (!overlaysRoot.exists()) return emptyList<RroSourceDirSpec>() to emptyList()

    val dirs = overlaysRoot.listFiles { file -> file.isDirectory && !file.name.startsWith(".") }
        ?.sortedBy { it.name }
        ?: emptyList()

    val sourceSpecs = dirs.map { parseOverlaySourceDir(it) }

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
        // Broadest (largest fanOutCount) first -> most specific (fanOutCount == 1) last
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

// ============================================================================
// 2. Resource Scanner & Multi-Source XML Merger (Zero External Dependencies)
// ============================================================================

val scalarValueTags = setOf("bool", "string", "integer", "color", "dimen", "fraction")
val compositeValueTags = setOf("string-array", "integer-array", "array", "plurals", "style")

fun scanAndroidResDir(resDir: File): Map<RroResourceKey, String> {
    if (!resDir.isDirectory) return emptyMap()
    val result = linkedMapOf<RroResourceKey, String>()
    val dbf = DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = false
        isIgnoringComments = true
    }

    val subDirs = resDir.listFiles { f -> f.isDirectory }?.sortedBy { it.name } ?: return emptyMap()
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
                    val node = children.item(i) as? Element ?: continue
                    val tag = node.tagName
                    val (type, name) = when {
                        tag == "item" -> {
                            val itemType = node.getAttribute("type").trim()
                            val itemName = node.getAttribute("name").trim()
                            if (itemType.isEmpty() || itemName.isEmpty()) continue
                            itemType to itemName
                        }
                        tag in scalarValueTags || tag in compositeValueTags -> {
                            val itemName = node.getAttribute("name").trim()
                            if (itemName.isEmpty()) continue
                            tag to itemName
                        }
                        else -> continue
                    }
                    val value = if (tag in compositeValueTags) {
                        node.textContent.trim().replace(Regex("\\s+"), " ")
                    } else {
                        node.textContent.trim()
                    }
                    result[RroResourceKey(type, name, qualifier)] = value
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
                val key = RroResourceKey(resTypeFolder, resName, qualifier)
                result[key] = "res/$folderName/$rawName"
            }
        }
    }
    return result
}

/**
 * Resolves merged resources for a concrete target APK from all its contributing sources
 * (broad shared `_or_` sources first, then specific single-target source overriding).
 */
fun resolveTargetMergedResources(
    target: RroTargetSpec,
    sourceResMaps: Map<RroSourceDirSpec, Map<RroResourceKey, String>>
): Pair<Map<RroResourceKey, ResolvedResourceValue>, List<String>> {
    val merged = linkedMapOf<RroResourceKey, Pair<Int, ResolvedResourceValue>>() // key -> (fanOutCount, value)
    val errors = mutableListOf<String>()

    for (source in target.sources) {
        val resMap = sourceResMaps[source].orEmpty()
        for ((key, value) in resMap) {
            val prev = merged[key]
            if (prev != null && prev.first == source.fanOutCount && prev.second.value != value) {
                errors += "[Intra-Target Collision] Target '${target.dirName}' receives conflicting values for '$key' " +
                    "from equally specific shared overlays '${prev.second.originSourceDir}' ('${prev.second.value}') " +
                    "and '${source.dirName}' ('$value'). Define '$key' explicitly in '${target.dirName}' to resolve."
            }
            merged[key] = source.fanOutCount to ResolvedResourceValue(value, source.dirName)
        }
    }

    return merged.mapValues { it.value.second } to errors
}

/**
 * Gradle Task that merges multiple contributing RRO `res/` directories (broad `_or_` -> specific)
 * into a single generated `res/` directory so AGP never sees duplicate resource declarations.
 */
abstract class MergeRroResTask : DefaultTask() {
    @get:Input
    abstract val orderedSourcePaths: ListProperty<String>

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val inputFiles: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun merge() {
        val outRoot = outputDir.get().asFile
        if (outRoot.exists()) outRoot.deleteRecursively()
        outRoot.mkdirs()

        val dbf = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            isIgnoringComments = true
        }
        val mergedValuesByFolder = linkedMapOf<String, LinkedHashMap<String, Element>>()

        for (srcPath in orderedSourcePaths.get()) {
            val resDir = File(srcPath)
            if (!resDir.isDirectory) continue
            val subDirs = resDir.listFiles { f -> f.isDirectory }?.sortedBy { it.name } ?: continue

            for (subDir in subDirs) {
                val folderName = subDir.name
                val resTypeFolder = folderName.substringBefore('-')

                if (resTypeFolder == "values") {
                    val folderEntries = mergedValuesByFolder.getOrPut(folderName) { linkedMapOf() }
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
                            val typeKey = if (tag == "item") elem.getAttribute("type").trim() else tag
                            val nameKey = elem.getAttribute("name").trim()
                            if (typeKey.isEmpty() || nameKey.isEmpty()) continue
                            // Narrower source later in orderedSourcePaths cleanly overrides broader `_or_` entry
                            folderEntries["$typeKey/$nameKey"] = elem
                        }
                    }
                } else {
                    val destSubDir = File(outRoot, folderName).apply { mkdirs() }
                    val files = subDir.listFiles { f -> f.isFile }?.sortedBy { it.name } ?: continue
                    for (file in files) {
                        file.copyTo(File(destSubDir, file.name), overwrite = true)
                    }
                }
            }
        }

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

            for (elem in entries.values) {
                resourcesElem.appendChild(outDoc.importNode(elem, true))
            }

            val destSubDir = File(outRoot, folderName).apply { mkdirs() }
            val outFile = File(destSubDir, "rro_merged_values.xml")
            transformer.transform(DOMSource(outDoc), StreamResult(outFile))
        }
    }
}

fun generateAllVehicleConfigs(): List<Map<String, String>> {
    var acc = listOf(emptyMap<String, String>())
    for (dim in rroDimensions) {
        acc = acc.flatMap { current ->
            dim.allowedValues.map { value -> current + (dim.id to value) }
        }
    }
    return acc
}

fun escapeJson(value: String): String = buildString {
    for (c in value) {
        when (c) {
            '\\' -> append("\\\\")
            '"' -> append("\\\"")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> append(c)
        }
    }
}

// ============================================================================
// 3. Auto-Discover Overlays & Configure Single-Module Android Flavors
// ============================================================================

val overlaysRootDir = file("overlays")
val (sourceSpecs, overlaySpecs) = discoverTargetSpecs(overlaysRootDir)
require(overlaySpecs.isNotEmpty()) {
    "No RRO overlay directories found under ${overlaysRootDir.path}"
}
val targetSpecByFlavor = overlaySpecs.associateBy { it.flavorName }

android {
    namespace = rroBasePackage
    compileSdk = 34

    defaultConfig {
        applicationId = rroBasePackage
        minSdk = 29
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
    }

    // Preserve all overlay resources without AAPT2 stripping or deduplicating
    androidResources {
        additionalParameters += listOf(
            "--no-resource-deduping",
            "--no-resource-removal"
        )
    }

    buildFeatures {
        buildConfig = false
        resValues = false
    }

    lint {
        checkReleaseBuilds = false
    }

    // Optional platform signing config via gradle properties (-Prro.keystore.file=...)
    // Falls back to shared debug keystore so target & RRO share the same key in local builds.
    val platformStorePath = providers.gradleProperty("rro.keystore.file").orNull
    if (platformStorePath != null) {
        signingConfigs {
            create("platform") {
                storeFile = file(platformStorePath)
                storePassword = providers.gradleProperty("rro.keystore.password").getOrElse("")
                keyAlias = providers.gradleProperty("rro.key.alias").getOrElse("platform")
                keyPassword = providers.gradleProperty("rro.key.password").getOrElse("")
            }
        }
    }

    buildTypes {
        debug {
            // Pure codeless RRO (android:hasCode="false") does not need JDWP debuggable flag
            isDebuggable = false
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = false
            signingConfig = if (platformStorePath != null) {
                signingConfigs.getByName("platform")
            } else {
                signingConfigs.getByName("debug")
            }
        }
    }

    flavorDimensions += "overlay"
    productFlavors {
        overlaySpecs.forEach { spec ->
            create(spec.flavorName) {
                dimension = "overlay"
                applicationId = spec.applicationId
                manifestPlaceholders["rroTargetPackage"] = rroTargetPackage
                manifestPlaceholders["rroPriority"] = spec.priority.toString()
                manifestPlaceholders["rroPropName"] = spec.requiredPropNames
                manifestPlaceholders["rroPropValue"] = spec.requiredPropValues
            }
        }
    }

    sourceSets {
        overlaySpecs.forEach { spec ->
            if (spec.sources.size == 1) {
                // Single source directory: wire directly for instant Android Studio IDE navigation
                getByName(spec.flavorName).res.setSrcDirs(listOf(spec.sources.single().resDir))
            } else {
                // Multiple contributing sources (shared `_or_` + specific): merged via MergeRroResTask
                getByName(spec.flavorName).res.setSrcDirs(emptyList<File>())
            }
        }
    }
}

androidComponents {
    onVariants { variant ->
        val flavorName = variant.flavorName ?: return@onVariants
        val spec = targetSpecByFlavor[flavorName] ?: return@onVariants
        if (spec.sources.size > 1) {
            val variantCap = variant.name.replaceFirstChar { it.uppercaseChar() }
            val mergeTask = tasks.register<MergeRroResTask>("mergeRroRes$variantCap") {
                group = "rro"
                description = "Merges shared '_or_' and specific overlay resources for ${spec.dirName} (${variant.name})."
                orderedSourcePaths.set(spec.sources.map { it.resDir.absolutePath })
                inputFiles.from(spec.sources.map { it.resDir })
            }
            variant.sources.res?.addGeneratedSourceDirectory(mergeTask, MergeRroResTask::outputDir)
        }
    }
}

// ============================================================================
// 4. Custom Management & Verification Tasks
// ============================================================================

/**
 * Task 1: Static build-time validation of all RRO overlays (including same-dim and cross-dim `_or_` sources).
 *   1) Every overlay resource must exist in the target Base App resources (prevents silent typos).
 *   2) Intra-target collision detection (two equally specific shared OR sources conflicting).
 *   3) Orthogonal same-layer collision detection across all 18 vehicle configurations:
 *      - Allowed if overlapping Layer-N APKs share the exact same origin `_or_` source (idempotent OR).
 *      - Fails if independent Layer-N APKs override the same resource without a higher-layer resolution overlay.
 */
val verifyRroOverlays by tasks.registering {
    group = "rro"
    description = "Validates RRO schema, target base resource parity, and orthogonal overlay collisions."

    inputs.dir(overlaysRootDir)
    targetResourceDirs.filter { it.exists() }.forEach { inputs.dir(it) }

    doLast {
        val baseResources = linkedMapOf<RroResourceKey, String>()
        targetResourceDirs.forEach { dir ->
            baseResources.putAll(scanAndroidResDir(dir))
        }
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
                        "but '${key.baseId}' does not exist in target app resources."
                }
            }
        }

        // Check 2: Merge each concrete target's contributing sources & detect intra-target conflicts
        val targetMergedResources = linkedMapOf<RroTargetSpec, Map<RroResourceKey, ResolvedResourceValue>>()
        for (spec in overlaySpecs) {
            val (merged, mergeErrors) = resolveTargetMergedResources(spec, sourceResMaps)
            targetMergedResources[spec] = merged
            errors += mergeErrors
        }

        // Check 3: Same-layer orthogonal collision detection across all vehicle combinations
        val reportedCollisions = mutableSetOf<String>()
        for (config in generateAllVehicleConfigs()) {
            val activeSpecs = overlaySpecs.filter { it.matches(config) }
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
                        val configLabel = rroDimensions.joinToString("+") { config.getValue(it.id) }
                        errors += "[Overlay Collision] Resource '$resKey' is overridden by multiple Layer-$maxLayer " +
                            "overlays ($names) in vehicle config [$configLabel]. " +
                            "Create a higher-layer resolution overlay '$mergedConds' to explicitly define the winning value."
                    }
                }
            }
        }

        if (errors.isNotEmpty()) {
            throw GradleException(
                "RRO overlay verification failed with ${errors.size} error(s):\n" +
                    errors.joinToString("\n") { "  - $it" }
            )
        }

        logger.lifecycle(
            "[verifyRroOverlays] OK: Verified ${sourceSpecs.size} source folder(s) -> ${overlaySpecs.size} concrete APK(s) " +
                "across ${generateAllVehicleConfigs().size} vehicle configurations with 0 collisions."
        )
    }
}

/**
 * Task 2: Generates complete 18-configuration resolved truth table (.md & .json).
 */
val generateRroMatrixReport by tasks.registering {
    group = "rro"
    description = "Simulates all 18 vehicle configurations and writes Markdown & JSON resolution reports."
    dependsOn(verifyRroOverlays)

    val reportDir = layout.buildDirectory.dir("reports/rro")
    val mdOutput = reportDir.map { it.file("rro-matrix.md") }
    val jsonOutput = reportDir.map { it.file("rro-matrix.json") }

    inputs.dir(overlaysRootDir)
    targetResourceDirs.filter { it.exists() }.forEach { inputs.dir(it) }
    outputs.files(mdOutput, jsonOutput)

    doLast {
        val baseResources = linkedMapOf<RroResourceKey, String>()
        targetResourceDirs.forEach { dir ->
            baseResources.putAll(scanAndroidResDir(dir))
        }
        val sourceResMaps = sourceSpecs.associateWith { scanAndroidResDir(it.resDir) }
        val targetMergedResources = overlaySpecs.associateWith { spec ->
            resolveTargetMergedResources(spec, sourceResMaps).first
        }

        val trackedKeys = linkedSetOf<RroResourceKey>().apply {
            baseResources.keys
                .filter { it.name.startsWith("rro_") }
                .sortedWith(compareBy<RroResourceKey> { it.type }.thenBy { it.name }.thenBy { it.qualifier })
                .forEach { add(it) }
            targetMergedResources.values
                .flatMap { it.keys }
                .sortedWith(compareBy<RroResourceKey> { it.type }.thenBy { it.name }.thenBy { it.qualifier })
                .forEach { add(it) }
        }

        val allConfigs = generateAllVehicleConfigs()
        val md = StringBuilder()
        md.appendLine("# Conditional RRO Resolution Matrix (${allConfigs.size} Vehicle Configurations)")
        md.appendLine()
        md.appendLine("## Concrete RRO APKs (${overlaySpecs.size} APKs from ${sourceSpecs.size} Source Folders)")
        md.appendLine()
        md.appendLine("| Concrete APK | Layer | Priority | Contributing Sources (broad -> specific) | Required System Properties |")
        md.appendLine("| :--- | :---: | :---: | :--- | :--- |")
        for (spec in overlaySpecs) {
            val condExpr = spec.conditions.joinToString(" && ") { "${it.dimension.propertyName}=${it.value}" }
            val sourcesLabel = spec.sources.joinToString(" -> ") { "`${it.dirName}`" }
            md.appendLine("| `${spec.dirName}` | L${spec.layer} | `${spec.priority}` | $sourcesLabel | `$condExpr` |")
        }
        md.appendLine()
        md.appendLine("## Effective Resource Values Across All ${allConfigs.size} Combinations")
        md.appendLine()

        val headerCols = listOf("Vehicle Config", "Active APKs") + trackedKeys.map { "`${it.name}`" }
        md.appendLine("| ${headerCols.joinToString(" | ")} |")
        md.appendLine("| ${headerCols.joinToString(" | ") { ":---" }} |")

        val jsonEntries = mutableListOf<String>()

        for (config in allConfigs) {
            val configLabel = rroDimensions.joinToString(" / ") { config.getValue(it.id) }
            val activeSpecs = overlaySpecs.filter { it.matches(config) }.sortedBy { it.priority }
            val activeLabel = if (activeSpecs.isEmpty()) "(Base Only)" else activeSpecs.joinToString(", ") { "`${it.dirName}`" }

            val resolvedValues = linkedMapOf<RroResourceKey, ResolvedResourceValue>()
            for (key in trackedKeys) {
                var current = ResolvedResourceValue(baseResources[key] ?: "", "base")
                for (spec in activeSpecs) {
                    val overrideVal = targetMergedResources[spec]?.get(key)
                    if (overrideVal != null) {
                        current = overrideVal
                    }
                }
                resolvedValues[key] = current
            }

            val rowCols = listOf("`$configLabel`", activeLabel) + trackedKeys.map { key ->
                val resolved = resolvedValues.getValue(key)
                if (resolved.originSourceDir == "base") resolved.value else "**${resolved.value}** _(${resolved.originSourceDir})_"
            }
            md.appendLine("| ${rowCols.joinToString(" | ")} |")

            val propsJson = rroDimensions.joinToString(", ") {
                "\"${it.id}\": \"${escapeJson(config.getValue(it.id))}\""
            }
            val activeJson = activeSpecs.joinToString(", ") { "\"${escapeJson(it.dirName)}\"" }
            val resJson = resolvedValues.entries.joinToString(", ") { (k, resolved) ->
                "\"${escapeJson(k.toString())}\": {\"value\": \"${escapeJson(resolved.value)}\", \"source\": \"${escapeJson(resolved.originSourceDir)}\"}"
            }
            jsonEntries += "  {\"config\": {$propsJson}, \"activeOverlays\": [$activeJson], \"resources\": {$resJson}}"
        }

        val mdFile = mdOutput.get().asFile
        mdFile.parentFile.mkdirs()
        mdFile.writeText(md.toString(), Charsets.UTF_8)

        val jsonFile = jsonOutput.get().asFile
        jsonFile.writeText("[\n${jsonEntries.joinToString(",\n")}\n]\n", Charsets.UTF_8)

        logger.lifecycle("[generateRroMatrixReport] Generated:\n  - ${mdFile.path}\n  - ${jsonFile.path}")
    }
}

/**
 * Task 3: Generates AOSP Android 11+ OverlayConfig (config.xml) sorted by priority ascending
 * and a reference Android.bp snippet for system/product partition integration.
 */
val generateOverlayConfig by tasks.registering {
    group = "rro"
    description = "Generates AOSP OverlayConfig config.xml (priority-ordered) and Android.bp snippet."
    dependsOn(verifyRroOverlays)

    val outDir = layout.buildDirectory.dir("outputs/rro/aosp")
    val configXmlOut = outDir.map { it.file("config.xml") }
    val androidBpOut = outDir.map { it.file("Android.bp") }

    inputs.dir(overlaysRootDir)
    outputs.files(configXmlOut, androidBpOut)

    doLast {
        val sorted = overlaySpecs.sortedWith(compareBy<RroTargetSpec> { it.priority }.thenBy { it.dirName })

        val xml = buildString {
            appendLine("<?xml version=\"1.0\" encoding=\"utf-8\"?>")
            appendLine("<!-- Auto-generated by :rro-settings:generateOverlayConfig -->")
            appendLine("<!-- Order determines precedence in Android 11+ OverlayConfig (bottom = highest priority) -->")
            appendLine("<config>")
            for (spec in sorted) {
                appendLine("    <!-- Layer ${spec.layer} | priority=${spec.priority} | ${spec.requiredPropNames} == ${spec.requiredPropValues} -->")
                appendLine("    <overlay package=\"${spec.applicationId}\" mutable=\"false\" enabled=\"true\" />")
            }
            appendLine("</config>")
        }

        val bp = buildString {
            appendLine("// Auto-generated reference Android.bp for prebuilt static conditional RRO APKs")
            for (spec in sorted) {
                val moduleName = "SettingsRro_${spec.dirName}"
                appendLine()
                appendLine("android_app_import {")
                appendLine("    name: \"$moduleName\",")
                appendLine("    apk: \"${moduleName}.apk\",")
                appendLine("    certificate: \"platform\",")
                appendLine("    product_specific: true,")
                appendLine("}")
            }
        }

        val xmlFile = configXmlOut.get().asFile
        xmlFile.parentFile.mkdirs()
        xmlFile.writeText(xml, Charsets.UTF_8)

        val bpFile = androidBpOut.get().asFile
        bpFile.writeText(bp, Charsets.UTF_8)

        logger.lifecycle("[generateOverlayConfig] Generated:\n  - ${xmlFile.path}\n  - ${bpFile.path}")
    }
}

/**
 * Task 4: Aggregates all flavor RRO APK builds into a single flat output directory:
 *   - :rro-settings:packageAllRrosDebug   -> build/outputs/rro/debug/SettingsRro_<overlay>.apk
 *   - :rro-settings:packageAllRrosRelease -> build/outputs/rro/release/SettingsRro_<overlay>.apk
 */
fun registerPackageAllTask(buildType: String) {
    val buildTypeCap = buildType.replaceFirstChar { it.uppercaseChar() }
    tasks.register("packageAllRros$buildTypeCap") {
        group = "rro"
        description = "Validates, builds, and collects all conditional RRO ($buildType) APKs into build/outputs/rro/$buildType/."
        dependsOn(verifyRroOverlays, generateOverlayConfig, generateRroMatrixReport)
        overlaySpecs.forEach { spec ->
            val flavorCap = spec.flavorName.replaceFirstChar { it.uppercaseChar() }
            dependsOn("assemble$flavorCap$buildTypeCap")
        }

        val outDir = layout.buildDirectory.dir("outputs/rro/$buildType")
        outputs.dir(outDir)

        doLast {
            val destDir = outDir.get().asFile
            destDir.mkdirs()
            destDir.listFiles { f -> f.extension == "apk" }?.forEach { it.delete() }

            logger.lifecycle("==========================================================================")
            logger.lifecycle(" Packaged Conditional Static RRO APKs ($buildType) -> ${destDir.path}")
            logger.lifecycle("==========================================================================")

            for (spec in overlaySpecs) {
                val apkDir = layout.buildDirectory.dir("outputs/apk/${spec.flavorName}/$buildType").get().asFile
                val sourceApk = apkDir.listFiles { f -> f.isFile && f.extension == "apk" }
                    ?.sortedBy { it.name.contains("unsigned") }
                    ?.firstOrNull()
                    ?: throw GradleException("Expected APK not found in ${apkDir.path} for overlay '${spec.dirName}'")

                val destApk = File(destDir, "SettingsRro_${spec.dirName}.apk")
                sourceApk.copyTo(destApk, overwrite = true)

                val sizeKb = "%.1f KB".format(destApk.length() / 1024.0)
                val sourcesTag = if (spec.sources.size > 1) " [merged: ${spec.sources.joinToString("+") { it.dirName }}]" else ""
                logger.lifecycle(
                    "  [L${spec.layer} | p=${spec.priority}] ${destApk.name.padEnd(36)} " +
                        "($sizeKb)  ${spec.requiredPropNames} == ${spec.requiredPropValues}$sourcesTag"
                )
            }
            logger.lifecycle("==========================================================================")
        }
    }
}

registerPackageAllTask("debug")
registerPackageAllTask("release")

// Hook verification automatically into standard check lifecycle
tasks.named("check") {
    dependsOn(verifyRroOverlays)
}
