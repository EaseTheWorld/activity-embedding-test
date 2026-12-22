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

        val dbf = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            isIgnoringComments = true
        }
        val mergedValuesByFolder = linkedMapOf<String, LinkedHashMap<String, Element>>()

        for (srcPath in orderedSourcePaths.get()) {
            val resDir = File(srcPath)
            if (!resDir.isDirectory) continue
            val subDirs = resDir.listFiles { f -> f.isDirectory }?.sortedBy { it.name } ?: continue

            for (subDir in subDirs) {
                val folderName = subDir.name
                val resTypeFolder = folderName.substringBefore('-')

                if (resTypeFolder == "values") {
                    val folderEntries = mergedValuesByFolder.getOrPut(folderName) { linkedMapOf() }
                    val xmlFiles = subDir.listFiles { f -> f.isFile && f.extension.equals("xml", ignoreCase = true) }
                        ?.sortedBy { it.name }
                        ?: continue

                    for (xmlFile in xmlFiles) {
                        val doc = dbf.newDocumentBuilder().parse(xmlFile)
                        val root = doc.documentElement ?: continue
                        val children = root.childNodes
                        for (i in 0 until children.length) {
                            val elem = children.item(i) as? Element ?: continue
                            val tag = elem.tagName
                            val typeKey = if (tag == "item") elem.getAttribute("type").trim() else tag
                            val nameKey = elem.getAttribute("name").trim()
                            if (typeKey.isEmpty() || nameKey.isEmpty()) continue
                            folderEntries["$typeKey/$nameKey"] = elem
                        }
                    }
                } else {
                    val destSubDir = File(outRoot, folderName).apply { mkdirs() }
                    val files = subDir.listFiles { f -> f.isFile }?.sortedBy { it.name } ?: continue
                    for (file in files) {
                        file.copyTo(File(destSubDir, file.name), overwrite = true)
                    }
                }
            }
        }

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
            val outFile = File(destSubDir, "rro_merged_values.xml")
            transformer.transform(DOMSource(outDoc), StreamResult(outFile))
        }
    }
}
