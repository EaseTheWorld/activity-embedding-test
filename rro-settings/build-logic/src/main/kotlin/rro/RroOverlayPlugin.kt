package rro

import com.android.build.api.artifact.SingleArtifact
import com.android.build.api.dsl.ApplicationExtension
import com.android.build.api.variant.ApplicationAndroidComponentsExtension
import com.android.build.api.variant.DeviceTestBuilder
import com.android.build.api.variant.HostTestBuilder
import org.gradle.api.GradleException
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.tasks.TaskProvider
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

        val android = project.extensions.findByType(ApplicationExtension::class.java)
            ?: throw GradleException("Plugin 'com.android.application' must be applied before rroOverlays.configure.")

        val mainResDirs = android.sourceSets.getByName("main").res.directories.map { project.file(it) }
        val packageTasksByBuildType = registerRroTasks(config, sourceSpecs, targetSpecs, mainResDirs)
        configureAndroidExtension(android, config, rroBasePackage, targetSpecs, packageTasksByBuildType)
    }

    private fun configureAndroidExtension(
        android: ApplicationExtension,
        config: RroOverlaysConfig,
        rroBasePackage: String,
        targetSpecs: List<RroTargetSpec>,
        packageTasksByBuildType: Map<String, TaskProvider<PackageRroApksTask>>
    ) {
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
            if (spec.sources.size == 1) {
                variant.sources.res?.addStaticSourceDirectory(spec.sources.single().resDir.path)
            } else {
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

            val buildType = variant.buildType ?: return@onVariants
            val apkDirProvider = variant.artifacts.get(SingleArtifact.APK)
            val artifactsLoader = variant.artifacts.getBuiltArtifactsLoader()
            packageTasksByBuildType[buildType]?.configure {
                apkInputs.add(
                    project.objects.newInstance(RroApkInput::class.java).apply {
                        targetName.set(spec.targetName)
                        layer.set(spec.layer)
                        priority.set(spec.priority)
                        requiredPropNames.set(spec.requiredPropNames)
                        requiredPropValues.set(spec.requiredPropValues)
                        sourceDirNames.set(spec.sources.map { it.dirName })
                        apkDir.set(apkDirProvider)
                        builtArtifactsLoader.set(artifactsLoader)
                    }
                )
            }
        }
    }

    private fun registerRroTasks(
        config: RroOverlaysConfig,
        sourceSpecs: List<RroSourceDirSpec>,
        targetSpecs: List<RroTargetSpec>,
        mainResDirs: List<File>
    ): Map<String, TaskProvider<PackageRroApksTask>> {
        val schemaSig = config.schemaSignature()
        val properties = config.properties.toList()
        val baseResDir = config.baseResDir
        val overlaysDir = config.overlaysDir
        val apkNamePrefixValue = config.apkNamePrefix
        val modulePath = project.path
        val buildDirectory = project.layout.buildDirectory

        val verifyRroOverlays = project.tasks.register("verifyRroOverlays") {
            group = "rro"
            description = "Validates RRO schema, unused groups, main res hygiene, base parity, duplicates, format specifiers, no-ops, and collisions."

            val markerOutput = buildDirectory.file("reports/rro/verify.ok")
            inputs.property("rroSchema", schemaSig)
            inputs.dir(overlaysDir)
            inputs.dir(baseResDir)
            mainResDirs.filter { it.exists() }.forEach { inputs.dir(it) }
            outputs.file(markerOutput)

            doLast {
                val errors = verifyOverlays(
                    properties = properties,
                    baseResDir = baseResDir,
                    sourceSpecs = sourceSpecs,
                    targetSpecs = targetSpecs,
                    mainResDirs = mainResDirs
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

        val packageTasksByBuildType = listOf("debug", "release").associateWith { buildType ->
            val buildTypeCap = buildType.replaceFirstChar { it.uppercaseChar() }
            project.tasks.register("packageAllRros$buildTypeCap", PackageRroApksTask::class.java) {
                group = "rro"
                description = "Validates, builds, and collects all conditional RRO ($buildType) APKs into build/outputs/rro/$buildType/."
                buildTypeName.set(buildType)
                apkNamePrefix.set(apkNamePrefixValue)
                outputDir.set(buildDirectory.dir("outputs/rro/$buildType"))
            }
        }

        project.tasks.named("preBuild") {
            dependsOn(verifyRroOverlays)
        }

        project.tasks.named("check") {
            dependsOn(verifyRroOverlays)
        }

        return packageTasksByBuildType
    }
}

class RroOverlayPlugin : Plugin<Project> {
    override fun apply(project: Project) {
        project.extensions.create("rroOverlays", RroOverlaysExtension::class.java, project)
    }
}
