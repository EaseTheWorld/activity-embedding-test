package rro

import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import java.io.File

/**
 * Merges multiple contributing RRO `res/` directories (ordered broad `_or_` -> specific)
 * into a single generated `res/` directory registered via AGP `addGeneratedSourceDirectory`.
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
        mergeAndroidResDirs(
            orderedSourceDirs = orderedSourcePaths.get().map(::File),
            outRoot = outputDir.get().asFile
        )
    }
}
