package rro

import com.android.build.api.dsl.ApplicationExtension
import com.android.build.api.variant.ApplicationAndroidComponentsExtension
import com.android.build.api.variant.DeviceTestBuilder
import com.android.build.api.variant.HostTestBuilder
import org.gradle.api.GradleException
import org.gradle.api.Plugin
import org.gradle.api.Project
import java.io.File

@RroDsl
class RroOverlaysConfig(project: Project) {
    var targetPackage: String = ""
    var apkNamePrefix: String = project.name
    var baseResDir: File = project.file("base/src/main/res")
    var overlaysDir: File = project.file("overlays")
    var compileSdk: Int = 37
    var minSdk: Int = 37
    var targetSdk: Int = 37
    var versionCode: Int = 1
    var versionName: String = "1.0"

    internal val properties = mutableListOf<RequiredSystemProperty>()

    @PublishedApi
    internal fun <E : Enum<E>> registerEnumProperty(
        name: String,
        dirPrefix: String,
        enumEntries: List<E>,
        block: RequiredSystemPropertyBuilder<E>.() -> Unit
    ) {
        properties += RequiredSystemPropertyBuilder(dirPrefix, name, enumEntries, order = properties.size)
            .apply(block)
            .build()
    }

    inline fun <reified E : Enum<E>> requiredSystemProperty(
        name: String,
        dirPrefix: String,
        noinline block: RequiredSystemPropertyBuilder<E>.() -> Unit = {}
    ) {
        registerEnumProperty(name, dirPrefix, enumValues<E>().toList(), block)
    }

    internal fun schemaSignature(): String = "$targetPackage|$apkNamePrefix|$properties"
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
        val (sourceSpecs, targetSpecs) = discoverOverlays(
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
            enableKotlin = false

            defaultConfig {
                minSdk = config.minSdk
                targetSdk = config.targetSdk
                versionCode = config.versionCode
                versionName = config.versionName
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
                shaders = false
            }

            dependenciesInfo {
                includeInApk = false
                includeInBundle = false
            }

            lint {
                checkReleaseBuilds = false
                disable += setOf(
                    "MissingApplicationIcon",
                    "ExtraTranslation",
                    "MissingDefaultResource",
                    "UnusedResources"
                )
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
                targetSpecs.filter { it.sources.size == 1 }.forEach { spec ->
                    getByName(spec.flavorName).res.directories.apply {
                        clear()
                        add(spec.sources.single().resDir.path)
                    }
                }
            }
        }

        val targetSpecByFlavor = targetSpecs.associateBy { it.flavorName }
        val androidComponents = project.extensions.getByType(ApplicationAndroidComponentsExtension::class.java)
        androidComponents.beforeVariants { variantBuilder ->
            variantBuilder.hostTests[HostTestBuilder.UNIT_TEST_TYPE]?.enable = false
            variantBuilder.deviceTests[DeviceTestBuilder.ANDROID_TEST_TYPE]?.enable = false
        }
        androidComponents.onVariants { variant ->
            val flavorName = variant.flavorName ?: return@onVariants
            val spec = targetSpecByFlavor[flavorName] ?: return@onVariants
            if (spec.sources.size > 1) {
                val variantCap = variant.name.replaceFirstChar { it.uppercaseChar() }
                val mergeTask = project.tasks.register("mergeRroRes$variantCap", MergeRroResTask::class.java) {
                    group = "rro"
                    description = "Merges shared group/'_or_' and specific overlay resources for ${spec.targetName} (${variant.name})."
                    spec.sources.forEach { src ->
                        orderedSourceDirs.add(project.layout.dir(project.provider { src.resDir }))
                    }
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
                val summary = "[verifyRroOverlays] OK: Verified ${sourceSpecs.size} overlay directory(ies) -> " +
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
                targetSpecs.forEach { spec ->
                    val flavorCap = spec.flavorName.replaceFirstChar { it.uppercaseChar() }
                    dependsOn("assemble$flavorCap$buildTypeCap")
                }

                val outDir = buildDirectory.dir("outputs/rro/$buildType")
                val flavorApkDirs = targetSpecs.associate { spec ->
                    spec.targetName to buildDirectory.dir("outputs/apk/${spec.flavorName}/$buildType")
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
                        val apkDir = flavorApkDirs.getValue(spec.targetName).get().asFile
                        val sourceApk = apkDir.listFiles { f -> f.isFile && f.extension == "apk" }
                            ?.sortedBy { it.name.contains("unsigned") }
                            ?.firstOrNull()
                            ?: throw GradleException("Expected APK not found in ${apkDir.path} for overlay '${spec.targetName}'")

                        val destApk = File(destDir, "${apkNamePrefix}_${spec.targetName}.apk")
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
