package rro

import com.android.build.api.dsl.ApplicationExtension
import com.android.build.api.variant.ApplicationAndroidComponentsExtension
import org.gradle.api.GradleException
import org.gradle.api.Plugin
import org.gradle.api.Project
import java.io.File

class RroOverlaysConfig(private val project: Project) {
    var targetPackage: String = ""
    var rroBasePackageSuffix: String = "rro"
    var baseResDir: File = project.file("base/src/main/res")
    var overlaysDir: File = project.file("overlays")
    var compileSdk: Int = 34
    var minSdk: Int = 29
    var targetSdk: Int = 34
    var versionCode: Int = 1
    var versionName: String = "1.0"

    internal val dimensions = mutableListOf<RroDimension>()
    private val extraTargetResDirs = mutableListOf<File>()

    internal fun resolvedTargetResDirs(): List<File> = buildList {
        if (baseResDir.exists()) add(baseResDir)
        addAll(extraTargetResDirs)
    }.distinctBy { it.canonicalPath }

    fun dimension(id: String, propertyName: String, allowedValues: List<String>) {
        dimensions += RroDimension(
            id = id.lowercase(),
            propertyName = propertyName,
            allowedValues = allowedValues.map { it.uppercase() },
            order = dimensions.size
        )
    }

    /** Optional: add extra target resource directories outside `:rro-settings:base` if needed. */
    fun extraTargetResourceDirs(vararg dirs: File) {
        extraTargetResDirs += dirs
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

        val rroBasePackage = "${config.targetPackage}.${config.rroBasePackageSuffix}"
        val (sourceSpecs, targetSpecs) = discoverTargetSpecs(
            overlaysRoot = config.overlaysDir,
            dimensions = config.dimensions,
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

        // 2. Wire AGP generated merged resources for multi-source (`_or_` + specific) flavors
        val androidComponents = project.extensions.getByType(ApplicationAndroidComponentsExtension::class.java)
        androidComponents.onVariants { variant ->
            val flavorName = variant.flavorName ?: return@onVariants
            val spec = targetSpecByFlavor[flavorName] ?: return@onVariants
            if (spec.sources.size > 1) {
                val variantCap = variant.name.replaceFirstChar { it.uppercaseChar() }
                val mergeTask = project.tasks.register("mergeRroRes$variantCap", MergeRroResTask::class.java) {
                    group = "rro"
                    description = "Merges shared '_or_' and specific overlay resources for ${spec.dirName} (${variant.name})."
                    orderedSourcePaths.set(spec.sources.map { it.resDir.absolutePath })
                    inputFiles.from(spec.sources.map { it.resDir })
                }
                variant.sources.res?.addGeneratedSourceDirectory(mergeTask, MergeRroResTask::outputDir)
            }
        }

        // 3. Register Custom Management & Verification Tasks
        val targetResDirs = config.resolvedTargetResDirs()
        require(targetResDirs.isNotEmpty()) {
            "[RRO Config Error] No base resource directory found (checked ${config.baseResDir.path})."
        }

        val verifyRroOverlays = project.tasks.register("verifyRroOverlays") {
            group = "rro"
            description = "Validates RRO schema, target base resource parity, and orthogonal overlay collisions."

            inputs.dir(config.overlaysDir)
            targetResDirs.filter { it.exists() }.forEach { inputs.dir(it) }

            doLast {
                val errors = verifyOverlays(
                    dimensions = config.dimensions,
                    targetResourceDirs = targetResDirs,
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
                        "across ${generateAllVehicleConfigs(config.dimensions).size} vehicle configurations with 0 collisions."
                )
            }
        }

        val generateRroMatrixReport = project.tasks.register("generateRroMatrixReport") {
            group = "rro"
            description = "Simulates all vehicle configurations and writes Markdown & JSON resolution reports."
            dependsOn(verifyRroOverlays)

            val reportDir = project.layout.buildDirectory.dir("reports/rro")
            val mdOutput = reportDir.map { it.file("rro-matrix.md") }
            val jsonOutput = reportDir.map { it.file("rro-matrix.json") }

            inputs.dir(config.overlaysDir)
            targetResDirs.filter { it.exists() }.forEach { inputs.dir(it) }
            outputs.files(mdOutput, jsonOutput)

            doLast {
                val mdFile = mdOutput.get().asFile
                val jsonFile = jsonOutput.get().asFile
                writeRroMatrixReports(
                    dimensions = config.dimensions,
                    targetResourceDirs = targetResDirs,
                    sourceSpecs = sourceSpecs,
                    targetSpecs = targetSpecs,
                    mdFile = mdFile,
                    jsonFile = jsonFile
                )
                logger.lifecycle("[generateRroMatrixReport] Generated:\n  - ${mdFile.path}\n  - ${jsonFile.path}")
            }
        }

        val generateOverlayConfig = project.tasks.register("generateOverlayConfig") {
            group = "rro"
            description = "Generates AOSP OverlayConfig config.xml (priority-ordered) and Android.bp snippet."
            dependsOn(verifyRroOverlays)

            val outDir = project.layout.buildDirectory.dir("outputs/rro/aosp")
            val configXmlOut = outDir.map { it.file("config.xml") }
            val androidBpOut = outDir.map { it.file("Android.bp") }

            inputs.dir(config.overlaysDir)
            outputs.files(configXmlOut, androidBpOut)

            doLast {
                val xmlFile = configXmlOut.get().asFile
                val bpFile = androidBpOut.get().asFile
                writeAospOverlayConfigFiles(
                    targetSpecs = targetSpecs,
                    configXmlFile = xmlFile,
                    androidBpFile = bpFile
                )
                logger.lifecycle("[generateOverlayConfig] Generated:\n  - ${xmlFile.path}\n  - ${bpFile.path}")
            }
        }

        fun registerPackageAllTask(buildType: String) {
            val buildTypeCap = buildType.replaceFirstChar { it.uppercaseChar() }
            project.tasks.register("packageAllRros$buildTypeCap") {
                group = "rro"
                description = "Validates, builds, and collects all conditional RRO ($buildType) APKs into build/outputs/rro/$buildType/."
                dependsOn(verifyRroOverlays, generateOverlayConfig, generateRroMatrixReport)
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

        project.tasks.named("check") {
            dependsOn(verifyRroOverlays)
        }
    }
}

class RroSettingsPlugin : Plugin<Project> {
    override fun apply(project: Project) {
        project.extensions.create("rroOverlays", RroOverlaysExtension::class.java, project)
    }
}
