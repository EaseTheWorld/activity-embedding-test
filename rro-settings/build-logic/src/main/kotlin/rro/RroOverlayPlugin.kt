package rro

import com.android.build.api.dsl.ApplicationExtension
import com.android.build.api.variant.ApplicationAndroidComponentsExtension
import org.gradle.api.GradleException
import org.gradle.api.Plugin
import org.gradle.api.Project
import java.io.File

// ---------------------------------------------------------------------------
// 1. Enum-backed Type-Safe DSL (`requiredSystemProperty<E>(name, dirPrefix)`)
// ---------------------------------------------------------------------------

class EnumPropertyGroup<E : Enum<E>> internal constructor(
    val dirAlias: String,
    internal val members: List<E>
)

class EnumPropertyUnion<E : Enum<E>> internal constructor(
    internal val members: List<E>
)

class EnumSystemPropertyBuilder<E : Enum<E>> internal constructor(
    private val dirPrefix: String,
    private val name: String,
    private val enumEntries: List<E>,
    private val order: Int
) {
    private val groups = linkedMapOf<String, List<E>>()

    infix fun E.or(other: E): EnumPropertyUnion<E> = EnumPropertyUnion(listOf(this, other))
    infix fun EnumPropertyUnion<E>.or(other: E): EnumPropertyUnion<E> = EnumPropertyUnion(members + other)
    infix fun EnumPropertyGroup<E>.or(other: E): EnumPropertyUnion<E> = EnumPropertyUnion(members + other)
    infix fun E.or(other: EnumPropertyGroup<E>): EnumPropertyUnion<E> = EnumPropertyUnion(listOf(this) + other.members)
    infix fun EnumPropertyGroup<E>.or(other: EnumPropertyGroup<E>): EnumPropertyUnion<E> = EnumPropertyUnion(members + other.members)
    infix fun EnumPropertyUnion<E>.or(other: EnumPropertyGroup<E>): EnumPropertyUnion<E> = EnumPropertyUnion(members + other.members)
    infix fun EnumPropertyUnion<E>.or(other: EnumPropertyUnion<E>): EnumPropertyUnion<E> = EnumPropertyUnion(members + other.members)

    /** Selects all enum values except [excluded] (e.g. `allExcept(Region.KOR)`). */
    fun allExcept(vararg excluded: E): EnumPropertyUnion<E> {
        require(excluded.isNotEmpty()) {
            "[RRO Schema Error] allExcept(...) in property '$dirPrefix' requires at least 1 excluded value."
        }
        val excludedSet = excluded.toSet()
        require(excludedSet.size == excluded.size) {
            "[RRO Schema Error] Duplicate excluded values in allExcept(...) of property '$dirPrefix': ${excluded.toList()}"
        }
        return EnumPropertyUnion(enumEntries.filter { it !in excludedSet })
    }

    operator fun EnumPropertyGroup<E>.minus(excluded: E): EnumPropertyUnion<E> =
        subtract(members, listOf(excluded), "group '$dirAlias'")

    operator fun EnumPropertyGroup<E>.minus(excluded: EnumPropertyGroup<E>): EnumPropertyUnion<E> =
        subtract(members, excluded.members, "group '$dirAlias'")

    operator fun EnumPropertyUnion<E>.minus(excluded: E): EnumPropertyUnion<E> =
        subtract(members, listOf(excluded), "subset")

    operator fun EnumPropertyUnion<E>.minus(excluded: EnumPropertyGroup<E>): EnumPropertyUnion<E> =
        subtract(members, excluded.members, "subset")

    private fun subtract(base: List<E>, toRemove: List<E>, label: String): EnumPropertyUnion<E> {
        val missing = toRemove.filter { it !in base }
        require(missing.isEmpty()) {
            "[RRO Schema Error] Cannot subtract $missing from $label in property '$dirPrefix' (not present in $base)."
        }
        val removeSet = toRemove.toSet()
        return EnumPropertyUnion(base.filter { it !in removeSet })
    }

    fun group(dirAlias: String, subset: EnumPropertyUnion<E>): EnumPropertyGroup<E> {
        val key = dirAlias.lowercase()
        require(key !in groups) {
            "[RRO Schema Error] Duplicate group '$dirAlias' in property '$dirPrefix'."
        }
        groups[key] = subset.members
        return EnumPropertyGroup(key, subset.members)
    }

    internal fun build(): RequiredSystemProperty {
        val specByEnum = enumEntries.associateWith { entry ->
            val propVal = if (entry is RroPropertyValue) entry.propertyValue else entry.name
            RroValueSpec(dirToken = entry.name.lowercase(), propertyValue = propVal)
        }
        return RequiredSystemProperty(
            dirPrefix = dirPrefix.lowercase(),
            name = name,
            values = enumEntries.map { specByEnum.getValue(it) },
            groups = groups.mapValues { (_, members) -> members.map { specByEnum.getValue(it) } },
            order = order
        )
    }
}

// ---------------------------------------------------------------------------
// 2. Inline Type-Safe DSL (`requiredSystemProperty(name, dirPrefix) { ... }`)
// ---------------------------------------------------------------------------

class PropertyValue internal constructor(
    internal val ownerDirPrefix: String,
    internal val spec: RroValueSpec
)

class PropertyValueGroup internal constructor(
    internal val ownerDirPrefix: String,
    val dirAlias: String,
    internal val members: List<PropertyValue>
)

class PropertyValueUnion internal constructor(
    internal val ownerDirPrefix: String,
    internal val members: List<PropertyValue>
)

class InlineSystemPropertyBuilder internal constructor(
    private val dirPrefix: String,
    private val name: String,
    private val order: Int
) {
    private val values = mutableListOf<RroValueSpec>()
    private val groups = linkedMapOf<String, List<RroValueSpec>>()

    fun values(vararg rawValues: String) {
        rawValues.forEach { value(it) }
    }

    fun value(propertyValue: String, dirToken: String = propertyValue.lowercase()): PropertyValue {
        val spec = RroValueSpec(dirToken = dirToken.lowercase(), propertyValue = propertyValue)
        values += spec
        return PropertyValue(dirPrefix.lowercase(), spec)
    }

    infix fun PropertyValue.or(other: PropertyValue): PropertyValueUnion = union(listOf(this, other))
    infix fun PropertyValueUnion.or(other: PropertyValue): PropertyValueUnion = union(members + other)
    infix fun PropertyValueGroup.or(other: PropertyValue): PropertyValueUnion = union(members + other)
    infix fun PropertyValue.or(other: PropertyValueGroup): PropertyValueUnion = union(listOf(this) + other.members)
    infix fun PropertyValueGroup.or(other: PropertyValueGroup): PropertyValueUnion = union(members + other.members)
    infix fun PropertyValueUnion.or(other: PropertyValueGroup): PropertyValueUnion = union(members + other.members)
    infix fun PropertyValueUnion.or(other: PropertyValueUnion): PropertyValueUnion = union(members + other.members)

    /** Selects all declared values except [excluded]. Call after declaring all values. */
    fun allExcept(vararg excluded: PropertyValue): PropertyValueUnion {
        val owner = dirPrefix.lowercase()
        require(excluded.isNotEmpty()) {
            "[RRO Schema Error] allExcept(...) in property '$dirPrefix' requires at least 1 excluded value."
        }
        excluded.forEach {
            require(it.ownerDirPrefix == owner) {
                "[RRO Schema Error] Value '${it.spec.propertyValue}' belongs to property '${it.ownerDirPrefix}', not '$owner'."
            }
        }
        val excludedSpecs = excluded.map { it.spec }.toSet()
        require(excludedSpecs.size == excluded.size) {
            "[RRO Schema Error] Duplicate excluded values in allExcept(...) of property '$dirPrefix'."
        }
        return PropertyValueUnion(owner, values.filter { it !in excludedSpecs }.map { PropertyValue(owner, it) })
    }

    operator fun PropertyValueGroup.minus(excluded: PropertyValue): PropertyValueUnion =
        subtract(members, listOf(excluded), "group '$dirAlias'")

    operator fun PropertyValueGroup.minus(excluded: PropertyValueGroup): PropertyValueUnion =
        subtract(members, excluded.members, "group '$dirAlias'")

    operator fun PropertyValueUnion.minus(excluded: PropertyValue): PropertyValueUnion =
        subtract(members, listOf(excluded), "subset")

    operator fun PropertyValueUnion.minus(excluded: PropertyValueGroup): PropertyValueUnion =
        subtract(members, excluded.members, "subset")

    private fun subtract(base: List<PropertyValue>, toRemove: List<PropertyValue>, label: String): PropertyValueUnion {
        val owner = dirPrefix.lowercase()
        toRemove.forEach {
            require(it.ownerDirPrefix == owner) {
                "[RRO Schema Error] Value '${it.spec.propertyValue}' belongs to property '${it.ownerDirPrefix}', not '$owner'."
            }
        }
        val baseSpecs = base.map { it.spec }.toSet()
        val missing = toRemove.filter { it.spec !in baseSpecs }
        require(missing.isEmpty()) {
            "[RRO Schema Error] Cannot subtract ${missing.map { it.spec.propertyValue }} from $label in property '$dirPrefix'."
        }
        val removeSpecs = toRemove.map { it.spec }.toSet()
        return PropertyValueUnion(owner, base.filter { it.spec !in removeSpecs })
    }

    private fun union(items: List<PropertyValue>): PropertyValueUnion {
        val owner = dirPrefix.lowercase()
        items.forEach {
            require(it.ownerDirPrefix == owner) {
                "[RRO Schema Error] Value '${it.spec.propertyValue}' belongs to property '${it.ownerDirPrefix}', not '$owner'."
            }
        }
        return PropertyValueUnion(owner, items)
    }

    fun group(dirAlias: String, subset: PropertyValueUnion): PropertyValueGroup {
        val owner = dirPrefix.lowercase()
        require(subset.ownerDirPrefix == owner) {
            "[RRO Schema Error] Group '$dirAlias' references values from property '${subset.ownerDirPrefix}', not '$owner'."
        }
        val key = dirAlias.lowercase()
        require(key !in groups) {
            "[RRO Schema Error] Duplicate group '$dirAlias' in property '$dirPrefix'."
        }
        groups[key] = subset.members.map { it.spec }
        return PropertyValueGroup(owner, key, subset.members)
    }

    internal fun build(): RequiredSystemProperty =
        RequiredSystemProperty(
            dirPrefix = dirPrefix.lowercase(),
            name = name,
            values = values.toList(),
            groups = groups.toMap(),
            order = order
        )
}

// ---------------------------------------------------------------------------
// 3. Gradle Extension & Plugin
// ---------------------------------------------------------------------------

class RroOverlaysConfig(project: Project) {
    var targetPackage: String = ""
    var apkNamePrefix: String = project.name
    var baseResDir: File = project.file("base/src/main/res")
    var overlaysDir: File = project.file("overlays")
    var compileSdk: Int = 34
    var minSdk: Int = 29
    var targetSdk: Int = 34

    internal val properties = mutableListOf<RequiredSystemProperty>()

    @PublishedApi
    internal fun <E : Enum<E>> registerEnumProperty(
        name: String,
        dirPrefix: String,
        enumEntries: List<E>,
        block: EnumSystemPropertyBuilder<E>.() -> Unit
    ) {
        properties += EnumSystemPropertyBuilder(dirPrefix, name, enumEntries, order = properties.size)
            .apply(block)
            .build()
    }

    inline fun <reified E : Enum<E>> requiredSystemProperty(
        name: String,
        dirPrefix: String,
        noinline block: EnumSystemPropertyBuilder<E>.() -> Unit = {}
    ) {
        registerEnumProperty(name, dirPrefix, enumValues<E>().toList(), block)
    }

    @JvmName("requiredInlineSystemProperty")
    fun requiredSystemProperty(
        name: String,
        dirPrefix: String,
        block: InlineSystemPropertyBuilder.() -> Unit
    ) {
        properties += InlineSystemPropertyBuilder(dirPrefix, name, order = properties.size)
            .apply(block)
            .build()
    }
}

open class RroOverlaysExtension(private val project: Project) {
    private var configured = false

    fun configure(block: RroOverlaysConfig.() -> Unit) {
        check(!configured) { "rroOverlays.configure { ... } may only be called once per module." }
        configured = true

        val config = RroOverlaysConfig(project).apply(block)
        require(config.targetPackage.isNotBlank()) {
            "[RRO Config Error] 'targetPackage' must be set inside rroOverlays.configure { ... }."
        }
        require(config.baseResDir.isDirectory) {
            "[RRO Config Error] Base resource directory not found: ${config.baseResDir.path}"
        }

        val rroBasePackage = "${config.targetPackage}.rro"
        val (sourceSpecs, targetSpecs) = discoverTargetSpecs(
            overlaysRoot = config.overlaysDir,
            properties = config.properties,
            rroBasePackage = rroBasePackage
        )
        require(targetSpecs.isNotEmpty()) {
            "No RRO overlay directories found under ${config.overlaysDir.path}"
        }

        val targetSpecByFlavor = targetSpecs.associateBy { it.flavorName }

        // 1. Configure AGP ApplicationExtension
        val android = project.extensions.findByType(ApplicationExtension::class.java)
            ?: throw GradleException("Plugin 'com.android.application' must be applied before rroOverlays.configure.")

        android.apply {
            namespace = rroBasePackage
            compileSdk = config.compileSdk

            defaultConfig {
                applicationId = rroBasePackage
                minSdk = config.minSdk
                targetSdk = config.targetSdk
                versionCode = 1
                versionName = "1.0"
            }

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

            val platformStorePath = project.providers.gradleProperty("rro.keystore.file").orNull
            if (platformStorePath != null) {
                signingConfigs {
                    create("platform") {
                        storeFile = project.file(platformStorePath)
                        storePassword = project.providers.gradleProperty("rro.keystore.password").getOrElse("")
                        keyAlias = project.providers.gradleProperty("rro.key.alias").getOrElse("platform")
                        keyPassword = project.providers.gradleProperty("rro.key.password").getOrElse("")
                    }
                }
            }

            buildTypes {
                getByName("debug") {
                    isDebuggable = false
                    isMinifyEnabled = false
                }
                getByName("release") {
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
                targetSpecs.forEach { spec ->
                    create(spec.flavorName) {
                        dimension = "overlay"
                        applicationId = spec.applicationId
                        manifestPlaceholders["rroTargetPackage"] = config.targetPackage
                        manifestPlaceholders["rroPriority"] = spec.priority.toString()
                        manifestPlaceholders["rroPropName"] = spec.requiredPropNames
                        manifestPlaceholders["rroPropValue"] = spec.requiredPropValues
                    }
                }
            }

            sourceSets {
                targetSpecs.forEach { spec ->
                    if (spec.sources.size == 1) {
                        getByName(spec.flavorName).res.setSrcDirs(listOf(spec.sources.single().resDir))
                    } else {
                        getByName(spec.flavorName).res.setSrcDirs(emptyList<File>())
                    }
                }
            }
        }

        // 2. Wire AGP generated merged resources for multi-source (group/`_or_` + specific) flavors
        val androidComponents = project.extensions.getByType(ApplicationAndroidComponentsExtension::class.java)
        androidComponents.onVariants { variant ->
            val flavorName = variant.flavorName ?: return@onVariants
            val spec = targetSpecByFlavor[flavorName] ?: return@onVariants
            if (spec.sources.size > 1) {
                val variantCap = variant.name.replaceFirstChar { it.uppercaseChar() }
                val mergeTask = project.tasks.register("mergeRroRes$variantCap", MergeRroResTask::class.java) {
                    group = "rro"
                    description = "Merges shared group/'_or_' and specific overlay resources for ${spec.dirName} (${variant.name})."
                    orderedSourcePaths.set(spec.sources.map { it.resDir.absolutePath })
                    inputFiles.from(spec.sources.map { it.resDir })
                }
                variant.sources.res?.addGeneratedSourceDirectory(mergeTask, MergeRroResTask::outputDir)
            }
        }

        // 3. Register Custom Management & Verification Tasks
        val verifyRroOverlays = project.tasks.register("verifyRroOverlays") {
            group = "rro"
            description = "Validates RRO schema, base parity, duplicates, format specifiers, no-ops, and collisions."

            inputs.dir(config.overlaysDir)
            inputs.dir(config.baseResDir)

            doLast {
                val errors = verifyOverlays(
                    properties = config.properties,
                    baseResDir = config.baseResDir,
                    sourceSpecs = sourceSpecs,
                    targetSpecs = targetSpecs
                )
                if (errors.isNotEmpty()) {
                    throw GradleException(
                        "RRO overlay verification failed with ${errors.size} error(s):\n" +
                            errors.joinToString("\n") { "  - $it" }
                    )
                }
                logger.lifecycle(
                    "[verifyRroOverlays] OK: Verified ${sourceSpecs.size} source folder(s) -> ${targetSpecs.size} concrete APK(s) " +
                        "across ${generateAllConfigurations(config.properties).size} configurations with 0 errors."
                )
            }
        }

        project.tasks.register("generateRroMatrixReport") {
            group = "rro"
            description = "Simulates all property configurations and writes Markdown resolution matrix report."
            dependsOn(verifyRroOverlays)

            val mdOutput = project.layout.buildDirectory.file("reports/rro/rro-matrix.md")
            inputs.dir(config.overlaysDir)
            inputs.dir(config.baseResDir)
            outputs.file(mdOutput)

            doLast {
                val mdFile = mdOutput.get().asFile
                writeRroMatrixReport(
                    properties = config.properties,
                    baseResDir = config.baseResDir,
                    sourceSpecs = sourceSpecs,
                    targetSpecs = targetSpecs,
                    mdFile = mdFile
                )
                logger.lifecycle("[generateRroMatrixReport] Generated: ${mdFile.path}")
            }
        }

        val modulePath = project.path
        project.tasks.register("generateOverlayConfig") {
            group = "rro"
            description = "Generates priority-ordered Android 11+ OverlayConfig config.xml."
            dependsOn(verifyRroOverlays)

            val configXmlOut = project.layout.buildDirectory.file("outputs/rro/aosp/config.xml")
            inputs.dir(config.overlaysDir)
            outputs.file(configXmlOut)

            doLast {
                val xmlFile = configXmlOut.get().asFile
                writeOverlayConfigXml(
                    projectPath = modulePath,
                    targetSpecs = targetSpecs,
                    configXmlFile = xmlFile
                )
                logger.lifecycle("[generateOverlayConfig] Generated: ${xmlFile.path}")
            }
        }

        fun registerPackageAllTask(buildType: String) {
            val buildTypeCap = buildType.replaceFirstChar { it.uppercaseChar() }
            project.tasks.register("packageAllRros$buildTypeCap") {
                group = "rro"
                description = "Validates, builds, and collects all conditional RRO ($buildType) APKs into build/outputs/rro/$buildType/."
                dependsOn(verifyRroOverlays)
                targetSpecs.forEach { spec ->
                    val flavorCap = spec.flavorName.replaceFirstChar { it.uppercaseChar() }
                    dependsOn("assemble$flavorCap$buildTypeCap")
                }

                val outDir = project.layout.buildDirectory.dir("outputs/rro/$buildType")
                outputs.dir(outDir)

                doLast {
                    val destDir = outDir.get().asFile
                    destDir.mkdirs()
                    destDir.listFiles { f -> f.extension == "apk" }?.forEach { it.delete() }

                    logger.lifecycle("==========================================================================")
                    logger.lifecycle(" Packaged Conditional Static RRO APKs ($buildType) -> ${destDir.path}")
                    logger.lifecycle("==========================================================================")

                    for (spec in targetSpecs) {
                        val apkDir = project.layout.buildDirectory.dir("outputs/apk/${spec.flavorName}/$buildType").get().asFile
                        val sourceApk = apkDir.listFiles { f -> f.isFile && f.extension == "apk" }
                            ?.sortedBy { it.name.contains("unsigned") }
                            ?.firstOrNull()
                            ?: throw GradleException("Expected APK not found in ${apkDir.path} for overlay '${spec.dirName}'")

                        val destApk = File(destDir, "${config.apkNamePrefix}_${spec.dirName}.apk")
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

        project.tasks.named("preBuild") {
            dependsOn(verifyRroOverlays)
        }

        project.tasks.named("check") {
            dependsOn(verifyRroOverlays)
        }
    }
}

class RroOverlayPlugin : Plugin<Project> {
    override fun apply(project: Project) {
        project.extensions.create("rroOverlays", RroOverlaysExtension::class.java, project)
    }
}
