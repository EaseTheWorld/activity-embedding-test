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
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult

/**
 * Merges multiple contributing RRO `res/` directories (ordered broad `_or_` -> specific)
 * into a single generated `res/` directory registered via AGP `addGeneratedSourceDirectory`,
 * avoiding AGP's same-sourceSet duplicate resource errors while allowing specific overrides.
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
        val outRoot = outputDir.get().asFile
        if (outRoot.exists()) outRoot.deleteRecursively()
        outRoot.mkdirs()

        val mergedValuesByFolder = linkedMapOf<String, LinkedHashMap<String, Element>>()

        for (srcPath in orderedSourcePaths.get()) {
            walkAndroidResDir(
                resDir = File(srcPath),
                namespaceAware = true,
                onValueElement = { folderName, _, type, name, elem ->
                    mergedValuesByFolder
                        .getOrPut(folderName) { linkedMapOf() }["$type/$name"] = elem
                },
                onResourceFile = { folderName, _, _, _, file ->
                    val destSubDir = File(outRoot, folderName).apply { mkdirs() }
                    file.copyTo(File(destSubDir, file.name), overwrite = true)
                }
            )
        }

        val dbf = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val transformer = TransformerFactory.newInstance().newTransformer().apply {
            setOutputProperty(OutputKeys.INDENT, "yes")
            setOutputProperty("{http://xml.apache.org/xslt}indent-amount", "4")
            setOutputProperty(OutputKeys.ENCODING, "UTF-8")
        }

        for ((folderName, entries) in mergedValuesByFolder) {
            if (entries.isEmpty()) continue
            val outDoc = dbf.newDocumentBuilder().newDocument()
            val resourcesElem = outDoc.createElement("resources")
            outDoc.appendChild(resourcesElem)

            for (elem in entries.values) {
                resourcesElem.appendChild(outDoc.importNode(elem, true))
            }

            val destSubDir = File(outRoot, folderName).apply { mkdirs() }
            transformer.transform(DOMSource(outDoc), StreamResult(File(destSubDir, "rro_merged_values.xml")))
        }
    }
}
