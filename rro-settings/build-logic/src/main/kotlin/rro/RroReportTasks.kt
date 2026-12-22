package rro

import java.io.File

private fun escapeJson(value: String): String = buildString {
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

fun writeRroMatrixReports(
    dimensions: List<RroDimension>,
    targetResourceDirs: List<File>,
    sourceSpecs: List<RroSourceDirSpec>,
    targetSpecs: List<RroTargetSpec>,
    mdFile: File,
    jsonFile: File
) {
    val baseResources = linkedMapOf<RroResourceKey, String>()
    targetResourceDirs.forEach { dir ->
        baseResources.putAll(scanAndroidResDir(dir))
    }
    val sourceResMaps = sourceSpecs.associateWith { scanAndroidResDir(it.resDir) }
    val targetMergedResources = targetSpecs.associateWith { spec ->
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

    val allConfigs = generateAllVehicleConfigs(dimensions)
    val md = StringBuilder()
    md.appendLine("# Conditional RRO Resolution Matrix (${allConfigs.size} Vehicle Configurations)")
    md.appendLine()
    md.appendLine("## Concrete RRO APKs (${targetSpecs.size} APKs from ${sourceSpecs.size} Source Folders)")
    md.appendLine()
    md.appendLine("| Concrete APK | Layer | Priority | Contributing Sources (broad -> specific) | Required System Properties |")
    md.appendLine("| :--- | :---: | :---: | :--- | :--- |")
    for (spec in targetSpecs) {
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
        val configLabel = dimensions.joinToString(" / ") { config.getValue(it.id) }
        val activeSpecs = targetSpecs.filter { it.matches(config) }.sortedBy { it.priority }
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

        val propsJson = dimensions.joinToString(", ") {
            "\"${it.id}\": \"${escapeJson(config.getValue(it.id))}\""
        }
        val activeJson = activeSpecs.joinToString(", ") { "\"${escapeJson(it.dirName)}\"" }
        val resJson = resolvedValues.entries.joinToString(", ") { (k, resolved) ->
            "\"${escapeJson(k.toString())}\": {\"value\": \"${escapeJson(resolved.value)}\", \"source\": \"${escapeJson(resolved.originSourceDir)}\"}"
        }
        jsonEntries += "  {\"config\": {$propsJson}, \"activeOverlays\": [$activeJson], \"resources\": {$resJson}}"
    }

    mdFile.parentFile.mkdirs()
    mdFile.writeText(md.toString(), Charsets.UTF_8)

    jsonFile.parentFile.mkdirs()
    jsonFile.writeText("[\n${jsonEntries.joinToString(",\n")}\n]\n", Charsets.UTF_8)
}

fun writeAospOverlayConfigFiles(
    targetSpecs: List<RroTargetSpec>,
    configXmlFile: File,
    androidBpFile: File
) {
    val sorted = targetSpecs.sortedWith(compareBy<RroTargetSpec> { it.priority }.thenBy { it.dirName })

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

    configXmlFile.parentFile.mkdirs()
    configXmlFile.writeText(xml, Charsets.UTF_8)

    androidBpFile.parentFile.mkdirs()
    androidBpFile.writeText(bp, Charsets.UTF_8)
}
