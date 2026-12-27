package rro

import org.gradle.api.DefaultTask
import org.gradle.api.file.Directory
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

/**
 * Merges multiple contributing RRO `res/` directories (ordered broad group/`_or_` -> specific)
 * into a single generated `res/` directory registered via AGP `addGeneratedSourceDirectory`.
 */
@CacheableTask
abstract class MergeRroResTask : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val orderedSourceDirs: ListProperty<Directory>

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun merge() {
        mergeAndroidResDirs(
            orderedSourceDirs = orderedSourceDirs.get().map { it.asFile },
            outRoot = outputDir.get().asFile
        )
    }
}
