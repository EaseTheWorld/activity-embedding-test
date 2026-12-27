package rro

import com.android.build.api.variant.BuiltArtifactsLoader
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Nested
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault
import java.io.File

interface RroApkInput {
    @get:Input
    val targetName: Property<String>

    @get:Input
    val layer: Property<Int>

    @get:Input
    val priority: Property<Int>

    @get:Input
    val requiredPropNames: Property<String>

    @get:Input
    val requiredPropValues: Property<String>

    @get:Input
    val sourceDirNames: ListProperty<String>

    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    val apkDir: DirectoryProperty

    @get:Internal
    val builtArtifactsLoader: Property<BuiltArtifactsLoader>
}

@DisableCachingByDefault(because = "Copies already-built local APKs to the output directory.")
abstract class PackageRroApksTask : DefaultTask() {

    @get:Input
    abstract val buildTypeName: Property<String>

    @get:Input
    abstract val apkNamePrefix: Property<String>

    @get:Nested
    abstract val apkInputs: ListProperty<RroApkInput>

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun packageAll() {
        val destDir = outputDir.get().asFile
        destDir.mkdirs()
        destDir.listFiles { f -> f.extension == "apk" }?.forEach { it.delete() }

        val prefix = apkNamePrefix.get()
        val sortedInputs = apkInputs.get().sortedWith(
            compareBy<RroApkInput> { it.priority.get() }.thenBy { it.targetName.get() }
        )

        logger.lifecycle("==========================================================================")
        logger.lifecycle(" Packaged Conditional Static RRO APKs (${buildTypeName.get()}) -> ${destDir.path}")
        logger.lifecycle("==========================================================================")

        for (input in sortedInputs) {
            val targetName = input.targetName.get()
            val apkDirectory = input.apkDir.get()
            val builtArtifacts = input.builtArtifactsLoader.get().load(apkDirectory)
                ?: throw GradleException(
                    "No APK metadata found in ${apkDirectory.asFile.path} for overlay '$targetName'"
                )
            val sourceApk = builtArtifacts.elements.singleOrNull()?.outputFile?.let(::File)
                ?: throw GradleException(
                    "Expected exactly 1 APK for overlay '$targetName', found ${builtArtifacts.elements.size} in ${apkDirectory.asFile.path}"
                )

            val destApk = File(destDir, "${prefix}_${targetName}.apk")
            sourceApk.copyTo(destApk, overwrite = true)

            val sizeKb = "%.1f KB".format(destApk.length() / 1024.0)
            val sources = input.sourceDirNames.get()
            val sourcesTag = if (sources.size > 1) " [merged: ${sources.joinToString("+")}]" else ""
            logger.lifecycle(
                "  [L${input.layer.get()} | p=${input.priority.get()}] ${destApk.name.padEnd(36)} " +
                    "($sizeKb)  ${input.requiredPropNames.get()} == ${input.requiredPropValues.get()}$sourcesTag"
            )
        }
        logger.lifecycle("==========================================================================")
    }
}
