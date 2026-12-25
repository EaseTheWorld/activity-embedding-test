package rro

import org.gradle.api.GradleException
import org.gradle.testfixtures.ProjectBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RroBuildLogicTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val dimensions = listOf(
        RroDimension("steering", "persist.vendor.car.steering", listOf("LHD", "RHD"), order = 0),
        RroDimension("region", "persist.vendor.car.region", listOf("KOR", "USA", "EUR"), order = 1),
        RroDimension("fuel", "persist.vendor.car.fuel", listOf("GASOLINE", "EV", "HEV"), order = 2)
    )

    private fun createOverlayDir(root: File, name: String, valuesXml: String? = null): File {
        val dir = File(root, name).apply { mkdirs() }
        val resValues = File(dir, "res/values").apply { mkdirs() }
        if (valuesXml != null) {
            File(resValues, "rro_values.xml").writeText(valuesXml)
        }
        return dir
    }

    @Test
    fun `parseOverlaySourceDir expands same-dimension _or_ with cross-dimension AND`() {
        val root = tempFolder.newFolder("overlays_or_and")
        val dir = createOverlayDir(
            root,
            "region_usa_or_eur__fuel_ev_or_hev",
            "<resources><bool name=\"rro_a\">true</bool></resources>"
        )
        val spec = parseOverlaySourceDir(dir, dimensions)
        val targetNames = spec.expandedTargets.map { canonicalTargetName(it) }
        assertEquals(
            listOf(
                "region_usa__fuel_ev",
                "region_usa__fuel_hev",
                "region_eur__fuel_ev",
                "region_eur__fuel_hev"
            ),
            targetNames
        )
        assertEquals(4, spec.fanOutCount)
        assertTrue(spec.isSharedOr)
    }

    @Test
    fun `schema rejects cross-dimension _or_, non-canonical order, and redundant full-dim OR`() {
        val root = tempFolder.newFolder("overlays_errors")
        val invalidNames = listOf(
            "region_usa_or_fuel_ev" to "same-dimension values only",
            "region_eur_or_usa" to "Non-canonical value order",
            "fuel_ev__region_usa" to "Non-canonical overlay name",
            "steering_lhd_or_rhd" to "Redundant segment"
        )
        for ((name, expectedMsg) in invalidNames) {
            val dir = createOverlayDir(root, name, "<resources><bool name=\"a\">true</bool></resources>")
            try {
                parseOverlaySourceDir(dir, dimensions)
                fail("Expected GradleException for '$name'")
            } catch (e: GradleException) {
                assertTrue(
                    "Expected message containing '$expectedMsg' for '$name', got: ${e.message}",
                    e.message!!.contains(expectedMsg)
                )
            }
        }
    }

    @Test
    fun `any allowed value can have an overlay and exact property value casing is preserved`() {
        val mixedCaseDims = listOf(
            RroDimension("steering", "persist.vendor.car.steering", listOf("lhd", "rhd"), order = 0),
            RroDimension("market", "persist.vendor.car.market", listOf("Korea", "NorthAmerica", "Europe"), order = 1)
        )
        val root = tempFolder.newFolder("overlays_mixed_case")
        createOverlayDir(root, "market_korea", "<resources><bool name=\"a\">true</bool></resources>")
        createOverlayDir(root, "steering_rhd__market_northamerica", "<resources><bool name=\"a\">true</bool></resources>")

        val (_, targets) = discoverTargetSpecs(root, mixedCaseDims, "com.example.rro")
        val byName = targets.associateBy { it.dirName }

        assertEquals("Korea", byName.getValue("market_korea").requiredPropValues)
        assertEquals("rhd,NorthAmerica", byName.getValue("steering_rhd__market_northamerica").requiredPropValues)
    }

    @Test
    fun `computeDefaultPriority assigns deterministic layer priorities`() {
        val root = tempFolder.newFolder("overlays_priority")
        createOverlayDir(root, "steering_rhd", "<resources><bool name=\"a\">true</bool></resources>")
        createOverlayDir(root, "region_usa", "<resources><bool name=\"a\">true</bool></resources>")
        createOverlayDir(root, "fuel_ev", "<resources><bool name=\"a\">true</bool></resources>")
        createOverlayDir(root, "region_usa__fuel_ev", "<resources><bool name=\"a\">true</bool></resources>")
        createOverlayDir(root, "steering_rhd__region_eur__fuel_ev", "<resources><bool name=\"a\">true</bool></resources>")

        val (_, targets) = discoverTargetSpecs(root, dimensions, "com.example.rro")
        val byName = targets.associateBy { it.dirName }
        assertEquals(1010, byName.getValue("steering_rhd").priority)
        assertEquals(1020, byName.getValue("region_usa").priority)
        assertEquals(1030, byName.getValue("fuel_ev").priority)
        assertEquals(2050, byName.getValue("region_usa__fuel_ev").priority)
        assertEquals(3060, byName.getValue("steering_rhd__region_eur__fuel_ev").priority)

        // Verify 1000-wide layer band never overflows even with 6+ dimensions
        val sixDims = (0 until 6).map { i ->
            RroDimension("dim$i", "persist.vendor.d$i", listOf("A", "B"), order = i)
        }
        val maxL2 = computeDefaultPriority(listOf(RroCondition(sixDims[4], "B"), RroCondition(sixDims[5], "B")))
        val minL3 = computeDefaultPriority(listOf(RroCondition(sixDims[0], "B"), RroCondition(sixDims[1], "B"), RroCondition(sixDims[2], "B")))
        assertTrue("Expected max L2 ($maxL2) < min L3 ($minL3)", maxL2 < minL3)
    }

    @Test
    fun `verifyOverlays catches missing base resources and orthogonal collisions`() {
        val baseRes = tempFolder.newFolder("base_res")
        File(baseRes, "values").apply { mkdirs() }.let {
            File(it, "rro_base.xml").writeText(
                """
                <resources>
                    <bool name="rro_flag_a">false</bool>
                    <string name="rro_str_a">base</string>
                </resources>
                """.trimIndent()
            )
        }

        val overlays = tempFolder.newFolder("overlays_verify")
        createOverlayDir(
            overlays,
            "region_usa",
            """
            <resources>
                <string name="rro_str_a">usa</string>
                <bool name="rro_typo_missing">true</bool>
            </resources>
            """.trimIndent()
        )
        createOverlayDir(
            overlays,
            "fuel_ev",
            """
            <resources>
                <string name="rro_str_a">ev</string>
            </resources>
            """.trimIndent()
        )

        val (sources, targets) = discoverTargetSpecs(overlays, dimensions, "com.example.rro")
        val errors = verifyOverlays(dimensions, baseRes, sources, targets)

        assertTrue(errors.any { it.contains("[Missing Base Resource]") && it.contains("rro_typo_missing") })
        assertTrue(errors.any { it.contains("[Overlay Collision]") && it.contains("region_usa__fuel_ev") })
    }

    @Test
    fun `verifyOverlays allows L2 collision resolution and same-dim _or_ sharing`() {
        val baseRes = tempFolder.newFolder("base_res_ok")
        File(baseRes, "values").apply { mkdirs() }.let {
            File(it, "rro_base.xml").writeText(
                """
                <resources>
                    <bool name="rro_hipass">true</bool>
                    <string name="rro_port">N/A</string>
                    <string-array name="rro_supported_locales">
                        <item>ko-KR</item>
                    </string-array>
                </resources>
                """.trimIndent()
            )
        }

        val overlays = tempFolder.newFolder("overlays_ok")
        createOverlayDir(
            overlays,
            "region_usa_or_eur",
            "<resources><bool name=\"rro_hipass\">false</bool></resources>"
        )
        createOverlayDir(
            overlays,
            "region_usa",
            """
            <resources>
                <string name="rro_port">USA-1D</string>
                <string-array name="rro_supported_locales">
                    <item>en-US</item>
                    <item>es-US</item>
                </string-array>
            </resources>
            """.trimIndent()
        )
        createOverlayDir(
            overlays,
            "fuel_ev",
            "<resources><string name=\"rro_port\">EV-1D</string></resources>"
        )
        createOverlayDir(
            overlays,
            "region_usa__fuel_ev",
            "<resources><string name=\"rro_port\">NACS</string></resources>"
        )

        val (sources, targets) = discoverTargetSpecs(overlays, dimensions, "com.example.rro")
        val errors = verifyOverlays(dimensions, baseRes, sources, targets)
        assertTrue("Expected 0 errors, got: $errors", errors.isEmpty())
    }

    @Test
    fun `intra-target collision fails when overlapping same-dim _or_ conflict and passes when specific overrides`() {
        val fourRegionDims = listOf(
            RroDimension("region", "persist.vendor.car.region", listOf("KOR", "USA", "EUR", "CHN"), order = 0)
        )
        val overlays = tempFolder.newFolder("overlays_intra_same_dim")
        createOverlayDir(
            overlays,
            "region_usa_or_eur",
            "<resources><string name=\"rro_label\">west</string></resources>"
        )
        createOverlayDir(
            overlays,
            "region_eur_or_chn",
            "<resources><string name=\"rro_label\">eurasia</string></resources>"
        )

        val (src1, tgt1) = discoverTargetSpecs(overlays, fourRegionDims, "com.example.rro")
        val srcMap1 = src1.associateWith { scanAndroidResDir(it.resDir) }
        val eurTarget1 = tgt1.first { it.dirName == "region_eur" }
        val (_, unresolvedErrors) = resolveTargetMergedResources(eurTarget1, srcMap1)
        assertTrue(
            "Expected Intra-Target Collision error on region_eur, got: $unresolvedErrors",
            unresolvedErrors.any { it.contains("[Intra-Target Collision]") }
        )

        // Adding explicit specific `region_eur` override resolves the conflict cleanly
        createOverlayDir(
            overlays,
            "region_eur",
            "<resources><string name=\"rro_label\">eur_explicit</string></resources>"
        )
        val (src2, tgt2) = discoverTargetSpecs(overlays, fourRegionDims, "com.example.rro")
        val srcMap2 = src2.associateWith { scanAndroidResDir(it.resDir) }
        val eurTarget2 = tgt2.first { it.dirName == "region_eur" }
        val (merged2, resolvedErrors) = resolveTargetMergedResources(eurTarget2, srcMap2)
        assertTrue("Expected 0 errors after explicit override, got: $resolvedErrors", resolvedErrors.isEmpty())
        assertEquals(
            ResolvedResourceValue("eur_explicit", "region_eur"),
            merged2[RroResourceKey("string", "rro_label", "")]
        )
    }

    @Test
    fun `verifyOverlays validates type mismatch, empty overlay, qualifiers, drawables, and item tag`() {
        val baseRes = tempFolder.newFolder("base_res_types")
        File(baseRes, "values").apply { mkdirs() }.let {
            File(it, "rro_base.xml").writeText(
                """
                <resources>
                    <bool name="rro_flag">false</bool>
                    <string name="rro_title">Default Title</string>
                    <item type="integer" name="rro_max_speed">200</item>
                </resources>
                """.trimIndent()
            )
        }
        File(baseRes, "drawable").apply { mkdirs() }.let {
            File(it, "ic_seat.xml").writeText("<vector/>")
        }
        File(baseRes, "drawable-hdpi").apply { mkdirs() }.let {
            File(it, "bg_card.9.png").writeBytes(byteArrayOf(1, 2, 3))
        }

        // 1. Valid qualifier + drawable + 9-patch + <item type=...> overrides
        val validOverlays = tempFolder.newFolder("overlays_valid_types")
        val rhdDir = File(validOverlays, "steering_rhd/res").apply { mkdirs() }
        File(rhdDir, "values-ko").apply { mkdirs() }.let {
            File(it, "rro_strings.xml").writeText("<resources><string name=\"rro_title\">우핸들</string></resources>")
        }
        File(rhdDir, "values").apply { mkdirs() }.let {
            File(it, "rro_ints.xml").writeText("<resources><item type=\"integer\" name=\"rro_max_speed\">180</item></resources>")
        }
        File(rhdDir, "drawable-night").apply { mkdirs() }.let {
            File(it, "ic_seat.xml").writeText("<vector/>")
        }
        File(rhdDir, "drawable-xhdpi").apply { mkdirs() }.let {
            File(it, "bg_card.9.png").writeBytes(byteArrayOf(4, 5, 6))
        }

        val (vSources, vTargets) = discoverTargetSpecs(validOverlays, dimensions, "com.example.rro")
        val validErrors = verifyOverlays(dimensions, baseRes, vSources, vTargets)
        assertTrue("Expected 0 errors for valid qualifiers/drawables/item tags, got: $validErrors", validErrors.isEmpty())

        // 2. Type mismatch (bool vs string) + Empty overlay must fail
        val invalidOverlays = tempFolder.newFolder("overlays_invalid_types")
        createOverlayDir(
            invalidOverlays,
            "region_usa",
            "<resources><string name=\"rro_flag\">wrong_type</string></resources>"
        )
        createOverlayDir(invalidOverlays, "fuel_ev", valuesXml = null)

        val (iSources, iTargets) = discoverTargetSpecs(invalidOverlays, dimensions, "com.example.rro")
        val invalidErrors = verifyOverlays(dimensions, baseRes, iSources, iTargets)
        assertTrue(
            "Expected Missing Base Resource for type mismatch, got: $invalidErrors",
            invalidErrors.any { it.contains("[Missing Base Resource]") && it.contains("string/rro_flag") }
        )
        assertTrue(
            "Expected Empty Overlay error for fuel_ev, got: $invalidErrors",
            invalidErrors.any { it.contains("[Empty Overlay]") && it.contains("fuel_ev") }
        )
    }

    @Test
    fun `verifyOverlays catches L2 collision and passes when L3 resolves it`() {
        val baseRes = tempFolder.newFolder("base_res_l3")
        File(baseRes, "values").apply { mkdirs() }.let {
            File(it, "rro_base.xml").writeText("<resources><string name=\"rro_notice\">base</string></resources>")
        }

        val overlays = tempFolder.newFolder("overlays_l3")
        createOverlayDir(overlays, "steering_rhd__region_usa", "<resources><string name=\"rro_notice\">rhd_usa</string></resources>")
        createOverlayDir(overlays, "region_usa__fuel_ev", "<resources><string name=\"rro_notice\">usa_ev</string></resources>")

        val (src1, tgt1) = discoverTargetSpecs(overlays, dimensions, "com.example.rro")
        val l2Errors = verifyOverlays(dimensions, baseRes, src1, tgt1)
        assertTrue(
            "Expected Layer-2 collision suggesting L3 overlay, got: $l2Errors",
            l2Errors.any { it.contains("[Overlay Collision]") && it.contains("steering_rhd__region_usa__fuel_ev") }
        )

        createOverlayDir(overlays, "steering_rhd__region_usa__fuel_ev", "<resources><string name=\"rro_notice\">rhd_usa_ev</string></resources>")
        val (src2, tgt2) = discoverTargetSpecs(overlays, dimensions, "com.example.rro")
        val resolvedErrors = verifyOverlays(dimensions, baseRes, src2, tgt2)
        assertTrue("Expected 0 errors after L3 resolution, got: $resolvedErrors", resolvedErrors.isEmpty())
    }

    @Test
    fun `MergeRroResTask merges broad _or_ and specific XML values and drawable files`() {
        val broadRes = tempFolder.newFolder("broad_res")
        File(broadRes, "values").apply { mkdirs() }.let {
            File(it, "rro_flags.xml").writeText(
                """
                <resources>
                    <bool name="rro_shared">true</bool>
                    <string name="rro_label">overseas</string>
                </resources>
                """.trimIndent()
            )
        }
        File(broadRes, "drawable").apply { mkdirs() }.let {
            File(it, "ic_badge.xml").writeText("<vector name=\"broad\"/>")
        }

        val specificRes = tempFolder.newFolder("specific_res")
        File(specificRes, "values").apply { mkdirs() }.let {
            File(it, "rro_strings.xml").writeText(
                """
                <resources>
                    <string name="rro_label">usa_only</string>
                </resources>
                """.trimIndent()
            )
        }
        File(specificRes, "drawable").apply { mkdirs() }.let {
            File(it, "ic_badge.xml").writeText("<vector name=\"specific\"/>")
        }

        val outDir = tempFolder.newFolder("merged_out")
        val project = ProjectBuilder.builder().withProjectDir(tempFolder.newFolder("gradle_proj")).build()
        val task = project.tasks.register("testMerge", MergeRroResTask::class.java) {
            orderedSourcePaths.set(listOf(broadRes.absolutePath, specificRes.absolutePath))
            inputFiles.from(broadRes, specificRes)
            outputDir.set(outDir)
        }.get()
        task.merge()

        val scanned = scanAndroidResDir(outDir)
        assertEquals("true", scanned[RroResourceKey("bool", "rro_shared", "")])
        assertEquals("usa_only", scanned[RroResourceKey("string", "rro_label", "")])
        assertEquals("<vector name=\"specific\"/>", File(outDir, "drawable/ic_badge.xml").readText())
    }

    @Test
    fun `writeRroMatrixReport and writeOverlayConfigXml output sorted priority and resolved values`() {
        val baseRes = tempFolder.newFolder("base_res_report")
        File(baseRes, "values").apply { mkdirs() }.let {
            File(it, "rro_base.xml").writeText(
                """
                <resources>
                    <bool name="rro_hipass">true</bool>
                    <string name="rro_port">N/A</string>
                </resources>
                """.trimIndent()
            )
        }
        val overlays = tempFolder.newFolder("overlays_report")
        createOverlayDir(overlays, "region_usa_or_eur", "<resources><bool name=\"rro_hipass\">false</bool></resources>")
        createOverlayDir(overlays, "fuel_ev", "<resources><string name=\"rro_port\">CCS1</string></resources>")
        createOverlayDir(overlays, "region_usa__fuel_ev", "<resources><string name=\"rro_port\">NACS</string></resources>")

        val (sources, targets) = discoverTargetSpecs(overlays, dimensions, "com.example.rro")
        val mdFile = File(tempFolder.root, "matrix.md")
        writeRroMatrixReport(dimensions, baseRes, sources, targets, mdFile)
        val mdText = mdFile.readText()
        assertTrue(mdText.contains("**NACS** _(region_usa__fuel_ev)_"))
        assertTrue(mdText.contains("**false** _(region_usa_or_eur)_"))
        assertFalse(mdText.contains("Vehicle"))

        val configXml = File(tempFolder.root, "config.xml")
        writeOverlayConfigXml(":rro-custom", targets, configXml)
        val xmlText = configXml.readText()
        assertTrue(xmlText.contains(":rro-custom:generateOverlayConfig"))
        assertTrue(xmlText.indexOf("com.example.rro.fuel_ev") < xmlText.indexOf("com.example.rro.region_usa__fuel_ev"))
    }
}
