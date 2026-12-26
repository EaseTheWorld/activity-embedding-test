package rro

import com.android.build.api.dsl.ApplicationExtension
import com.android.build.api.variant.ApplicationAndroidComponentsExtension
import org.gradle.api.GradleException
import org.gradle.api.Plugin
import org.gradle.api.Project
import java.io.File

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

    internal fun schemaSignature(): String = buildString {
        append(targetPackage).append('|').append(apkNamePrefix)
        for (p in properties) {
            append(';').append(p.order).append(':').append(p.dirPrefix).append('=').append(p.name)
            append('[').append(p.values.joinToString(",") { "${it.dirToken}:${it.propertyValue}" }).append(']')
            append('{').append(p.groups.entries.joinToString(",") { (k, v) -> "$k=${v.map { it.dirToken }}" }).append('}')
        }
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

        configureAndroidExtension(config, rroBasePackage, targetSpecs)
        registerRroTasks(config, sourceSpecs, targetSpecs)
    }

    private fun configureAndroidExtension(
        config: RroOverlaysConfig,
        rroBasePackage: String,
        targetSpecs: List<RroTargetSpec>
    ) {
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

        val targetSpecByFlavor = targetSpecs.associateBy { it.flavorName }
        val androidComponents = project.extensions.getByType(ApplicationAndroidComponentsExtension::class.java)
        androidComponents.beforeVariants { variantBuilder ->
            @Suppress("DEPRECATION")
            variantBuilder.enableUnitTest = false
            variantBuilder.androidTest.enable = false
        }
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
    }

    private fun registerRroTasks(
        config: RroOverlaysConfig,
        sourceSpecs: List<RroSourceDirSpec>,
        targetSpecs: List<RroTargetSpec>
    ) {
        val schemaSig = config.schemaSignature()
        val properties = config.properties.toList()
        val baseResDir = config.baseResDir
        val overlaysDir = config.overlaysDir
        val mainResDir = project.file("src/main/res")
        val apkNamePrefix = config.apkNamePrefix
        val modulePath = project.path
        val buildDirectory = project.layout.buildDirectory

        val verifyRroOverlays = project.tasks.register("verifyRroOverlays") {
            group = "rro"
            description = "Validates RRO schema, unused groups, main res hygiene, base parity, duplicates, format specifiers, no-ops, and collisions."

            val markerOutput = buildDirectory.file("reports/rro/verify.ok")
            inputs.property("rroSchema", schemaSig)
            inputs.dir(overlaysDir)
            inputs.dir(baseResDir)
            if (mainResDir.exists()) inputs.dir(mainResDir)
            outputs.file(markerOutput)

            doLast {
                val errors = verifyOverlays(
                    properties = properties,
                    baseResDir = baseResDir,
                    sourceSpecs = sourceSpecs,
                    targetSpecs = targetSpecs,
                    mainResDir = mainResDir
                )
                if (errors.isNotEmpty()) {
                    throw GradleException(
                        "RRO overlay verification failed with ${errors.size} error(s):\n" +
                            errors.joinToString("\n") { "  - $it" }
                    )
                }
                val summary = "[verifyRroOverlays] OK: Verified ${sourceSpecs.size} source folder(s) -> " +
                    "${targetSpecs.size} concrete APK(s) across ${generateAllConfigurations(properties).size} configurations with 0 errors."
                markerOutput.get().asFile.apply {
                    parentFile.mkdirs()
                    writeText("$summary\n", Charsets.UTF_8)
                }
                logger.lifecycle(summary)
            }
        }

        project.tasks.register("generateRroMatrixReport") {
            group = "rro"
            description = "Simulates all property configurations and writes Markdown resolution matrix report."
            dependsOn(verifyRroOverlays)

            val mdOutput = buildDirectory.file("reports/rro/rro-matrix.md")
            inputs.property("rroSchema", schemaSig)
            inputs.dir(overlaysDir)
            inputs.dir(baseResDir)
            outputs.file(mdOutput)

            doLast {
                val mdFile = mdOutput.get().asFile
                writeRroMatrixReport(
                    properties = properties,
                    baseResDir = baseResDir,
                    sourceSpecs = sourceSpecs,
                    targetSpecs = targetSpecs,
                    mdFile = mdFile
                )
                logger.lifecycle("[generateRroMatrixReport] Generated: ${mdFile.path}")
            }
        }

        project.tasks.register("generateOverlayConfig") {
            group = "rro"
            description = "Generates priority-ordered Android 11+ OverlayConfig config.xml."
            dependsOn(verifyRroOverlays)

            val configXmlOut = buildDirectory.file("outputs/rro/aosp/config.xml")
            inputs.property("rroSchema", schemaSig)
            inputs.dir(overlaysDir)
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

                val outDir = buildDirectory.dir("outputs/rro/$buildType")
                val flavorApkDirs = targetSpecs.associate { spec ->
                    spec.dirName to buildDirectory.dir("outputs/apk/${spec.flavorName}/$buildType")
                }
                inputs.property("rroSchema", schemaSig)
                flavorApkDirs.values.forEach { inputs.dir(it) }
                outputs.dir(outDir)

                doLast {
                    val destDir = outDir.get().asFile
                    destDir.mkdirs()
                    destDir.listFiles { f -> f.extension == "apk" }?.forEach { it.delete() }

                    logger.lifecycle("==========================================================================")
                    logger.lifecycle(" Packaged Conditional Static RRO APKs ($buildType) -> ${destDir.path}")
                    logger.lifecycle("==========================================================================")

                    for (spec in targetSpecs) {
                        val apkDir = flavorApkDirs.getValue(spec.dirName).get().asFile
                        val sourceApk = apkDir.listFiles { f -> f.isFile && f.extension == "apk" }
                            ?.sortedBy { it.name.contains("unsigned") }
                            ?.firstOrNull()
                            ?: throw GradleException("Expected APK not found in ${apkDir.path} for overlay '${spec.dirName}'")

                        val destApk = File(destDir, "${apkNamePrefix}_${spec.dirName}.apk")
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
