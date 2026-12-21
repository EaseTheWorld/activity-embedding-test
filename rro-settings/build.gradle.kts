import org.w3c.dom.Element
import java.util.Properties
import javax.xml.parsers.DocumentBuilderFactory

plugins {
    alias(libs.plugins.android.application)
}

// ============================================================================
// 1. RRO Schema Definition (Single Source of Truth)
//    - First value in each dimension is the Base App default (Layer 0).
//    - Uses persist.vendor.* properties for easy runtime switching during testing.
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

data class RroOverlaySpec(
    val dirName: String,
    val flavorName: String,
    val applicationId: String,
    val overlayDir: File,
    val resDir: File,
    val conditions: List<RroCondition>,
    val priority: Int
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

fun discoverOverlaySpecs(overlaysRoot: File): List<RroOverlaySpec> {
    if (!overlaysRoot.exists()) return emptyList()

    val dirs = overlaysRoot.listFiles { file -> file.isDirectory && !file.name.startsWith(".") }
        ?.sortedBy { it.name }
        ?: emptyList()

    return dirs.map { dir ->
        val dirName = dir.name
        val segments = dirName.split("__")
        if (segments.isEmpty() || segments.any { it.isBlank() }) {
            throw GradleException(
                "[RRO Schema Error] Invalid overlay directory '$dirName'. " +
                    "Expected '<dim>_<value>' or '<dim1>_<val1>__<dim2>_<val2>'."
            )
        }

        val conditions = segments.map { segment ->
            val sepIdx = segment.indexOf('_')
            if (sepIdx <= 0 || sepIdx == segment.lastIndex) {
                throw GradleException(
                    "[RRO Schema Error] Invalid segment '$segment' in overlay '$dirName'. " +
                        "Expected '<dimension>_<value>' (e.g. 'region_usa')."
                )
            }
            val dimId = segment.substring(0, sepIdx).lowercase()
            val value = segment.substring(sepIdx + 1).uppercase()
            val dim = rroDimensionById[dimId]
                ?: throw GradleException(
                    "[RRO Schema Error] Unknown dimension '$dimId' in overlay '$dirName'. " +
                        "Allowed dimensions: ${rroDimensions.map { it.id }}"
                )
            if (value !in dim.allowedValues) {
                throw GradleException(
                    "[RRO Schema Error] Invalid value '$value' for dimension '$dimId' in overlay '$dirName'. " +
                        "Allowed values: ${dim.allowedValues}"
                )
            }
            RroCondition(dim, value)
        }

        // Enforce unique dimensions & canonical ordering (steering -> region -> fuel)
        val dimIds = conditions.map { it.dimension.id }
        if (dimIds.distinct().size != dimIds.size) {
            throw GradleException(
                "[RRO Schema Error] Duplicate dimension in overlay '$dirName': $dimIds"
            )
        }
        val canonicalDirName = conditions
            .sortedBy { it.dimension.order }
            .joinToString("__") { "${it.dimension.id}_${it.value.lowercase()}" }
        if (dirName != canonicalDirName) {
            throw GradleException(
                "[RRO Schema Error] Non-canonical overlay directory name '$dirName'. " +
                    "Rename to '$canonicalDirName' (canonical order: ${rroDimensions.map { it.id }})."
            )
        }

        // Disallow overlays where EVERY condition is a default value (belongs in Base App)
        if (conditions.all { it.value == it.dimension.defaultValue }) {
            throw GradleException(
                "[RRO Schema Error] Overlay '$dirName' only specifies default value(s). " +
                    "Default values (${rroDimensions.joinToString { "${it.id}=${it.defaultValue}" }}) belong in the Base App."
            )
        }

        val resDir = File(dir, "res")
        if (!resDir.isDirectory) {
            throw GradleException(
                "[RRO Schema Error] Missing 'res/' directory inside overlay '$dirName': ${resDir.path}"
            )
        }

        // Optional per-overlay overrides in overlay.properties
        val propsFile = File(dir, "overlay.properties")
        val props = Properties().apply {
            if (propsFile.isFile) {
                propsFile.inputStream().use { load(it) }
            }
        }
        val priority = props.getProperty("priority")?.trim()?.toIntOrNull()
            ?: computeDefaultPriority(conditions)

        RroOverlaySpec(
            dirName = dirName,
            flavorName = toCamelCaseFlavorName(dirName),
            applicationId = "$rroBasePackage.$dirName",
            overlayDir = dir,
            resDir = resDir,
            conditions = conditions,
            priority = priority
        )
    }.sortedWith(compareBy<RroOverlaySpec> { it.priority }.thenBy { it.dirName })
}

// ============================================================================
// 2. Resource Scanner (Zero external dependencies; uses JDK DOM XML parser)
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
val overlaySpecs: List<RroOverlaySpec> = discoverOverlaySpecs(overlaysRootDir)
require(overlaySpecs.isNotEmpty()) {
    "No RRO overlay directories found under ${overlaysRootDir.path}"
}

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
            getByName(spec.flavorName).res.setSrcDirs(listOf(spec.resDir))
        }
    }
}

// ============================================================================
// 4. Custom Management & Verification Tasks
// ============================================================================

/**
 * Task 1: Static build-time validation of all RRO overlays.
 *   1) Every overlay resource must exist in the target Base App resources (prevents silent typos).
 *   2) Orthogonal same-layer collision detection across all 18 vehicle configurations:
 *      if two overlays in the same layer (e.g. region_usa & fuel_ev) both override the same
 *      resource without a higher-layer resolution overlay (e.g. region_usa__fuel_ev), fail build.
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

        val overlayResourcesBySpec = overlaySpecs.associateWith { spec ->
            scanAndroidResDir(spec.resDir)
        }

        val errors = mutableListOf<String>()

        // Check 1: Every RRO resource must exist in the target app
        for ((spec, resMap) in overlayResourcesBySpec) {
            if (resMap.isEmpty()) {
                errors += "[Empty Overlay] '${spec.dirName}' defines no resources under ${spec.resDir}."
            }
            for (key in resMap.keys) {
                if (key.baseId !in baseResourceIds) {
                    errors += "[Missing Base Resource] Overlay '${spec.dirName}' overrides '$key', " +
                        "but '${key.baseId}' does not exist in target app resources."
                }
            }
        }

        // Check 2: Same-layer orthogonal collision detection across all vehicle combinations
        val reportedCollisions = mutableSetOf<String>()
        for (config in generateAllVehicleConfigs()) {
            val activeSpecs = overlaySpecs.filter { it.matches(config) }
            val activeKeys = activeSpecs.flatMap { overlayResourcesBySpec[it]?.keys.orEmpty() }.toSet()

            for (resKey in activeKeys) {
                val contributors = activeSpecs.filter { overlayResourcesBySpec[it]?.containsKey(resKey) == true }
                if (contributors.size <= 1) continue

                val maxLayer = contributors.maxOf { it.layer }
                val topContributors = contributors.filter { it.layer == maxLayer }
                if (topContributors.size > 1) {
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
            "[verifyRroOverlays] OK: Verified ${overlaySpecs.size} overlay(s) across " +
                "${generateAllVehicleConfigs().size} vehicle configurations with 0 collisions."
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
        val overlayResourcesBySpec = overlaySpecs.associateWith { spec ->
            scanAndroidResDir(spec.resDir)
        }

        // Track all resources touched by any RRO overlay (plus any rro_* base resource)
        val trackedKeys = linkedSetOf<RroResourceKey>().apply {
            baseResources.keys
                .filter { it.name.startsWith("rro_") }
                .sortedWith(compareBy<RroResourceKey> { it.type }.thenBy { it.name }.thenBy { it.qualifier })
                .forEach { add(it) }
            overlayResourcesBySpec.values
                .flatMap { it.keys }
                .sortedWith(compareBy<RroResourceKey> { it.type }.thenBy { it.name }.thenBy { it.qualifier })
                .forEach { add(it) }
        }

        val allConfigs = generateAllVehicleConfigs()
        val md = StringBuilder()
        md.appendLine("# Conditional RRO Resolution Matrix (${allConfigs.size} Vehicle Configurations)")
        md.appendLine()
        md.appendLine("## Registered Overlays (${overlaySpecs.size} APKs)")
        md.appendLine()
        md.appendLine("| Overlay | Layer | Priority | Package | Required System Properties |")
        md.appendLine("| :--- | :---: | :---: | :--- | :--- |")
        for (spec in overlaySpecs) {
            val condExpr = spec.conditions.joinToString(" && ") { "${it.dimension.propertyName}=${it.value}" }
            md.appendLine("| `${spec.dirName}` | L${spec.layer} | `${spec.priority}` | `${spec.applicationId}` | `$condExpr` |")
        }
        md.appendLine()
        md.appendLine("## Effective Resource Values Across All ${allConfigs.size} Combinations")
        md.appendLine()

        val headerCols = listOf("Vehicle Config", "Active Overlays") + trackedKeys.map { "`${it.name}`" }
        md.appendLine("| ${headerCols.joinToString(" | ")} |")
        md.appendLine("| ${headerCols.joinToString(" | ") { ":---" }} |")

        val jsonEntries = mutableListOf<String>()

        for (config in allConfigs) {
            val configLabel = rroDimensions.joinToString(" / ") { config.getValue(it.id) }
            val activeSpecs = overlaySpecs.filter { it.matches(config) }.sortedBy { it.priority }
            val activeLabel = if (activeSpecs.isEmpty()) "(Base Only)" else activeSpecs.joinToString(", ") { "`${it.dirName}`" }

            val resolvedValues = linkedMapOf<RroResourceKey, Pair<String, String>>() // key -> (value, source)
            for (key in trackedKeys) {
                var currentVal = baseResources[key] ?: ""
                var source = "base"
                for (spec in activeSpecs) {
                    val overrideVal = overlayResourcesBySpec[spec]?.get(key)
                    if (overrideVal != null) {
                        currentVal = overrideVal
                        source = spec.dirName
                    }
                }
                resolvedValues[key] = currentVal to source
            }

            val rowCols = listOf("`$configLabel`", activeLabel) + trackedKeys.map { key ->
                val (value, source) = resolvedValues.getValue(key)
                if (source == "base") value else "**$value** _($source)_"
            }
            md.appendLine("| ${rowCols.joinToString(" | ")} |")

            val propsJson = rroDimensions.joinToString(", ") {
                "\"${it.id}\": \"${escapeJson(config.getValue(it.id))}\""
            }
            val activeJson = activeSpecs.joinToString(", ") { "\"${escapeJson(it.dirName)}\"" }
            val resJson = resolvedValues.entries.joinToString(", ") { (k, pair) ->
                "\"${escapeJson(k.toString())}\": {\"value\": \"${escapeJson(pair.first)}\", \"source\": \"${escapeJson(pair.second)}\"}"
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
        val sorted = overlaySpecs.sortedWith(compareBy<RroOverlaySpec> { it.priority }.thenBy { it.dirName })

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
                logger.lifecycle(
                    "  [L${spec.layer} | p=${spec.priority}] ${destApk.name.padEnd(36)} " +
                        "($sizeKb)  ${spec.requiredPropNames} == ${spec.requiredPropValues}"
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
