package rro

import org.gradle.api.GradleException
import org.junit.Assert.assertEquals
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
    fun `splitTopLevelOrClauses distinguishes same-dim and cross-dim _or_`() {
        assertEquals(
            listOf("region_usa_or_eur"),
            splitTopLevelOrClauses("region_usa_or_eur", dimensions)
        )
        assertEquals(
            listOf("region_usa", "fuel_ev"),
            splitTopLevelOrClauses("region_usa_or_fuel_ev", dimensions)
        )
        assertEquals(
            listOf("region_usa_or_eur__fuel_ev", "steering_rhd__fuel_hev"),
            splitTopLevelOrClauses("region_usa_or_eur__fuel_ev_or_steering_rhd__fuel_hev", dimensions)
        )
    }

    @Test
    fun `parseOverlaySourceDir expands DNF clauses accurately`() {
        val root = tempFolder.newFolder("overlays_dnf")
        val dir = createOverlayDir(
            root,
            "region_usa_or_eur__fuel_ev_or_steering_rhd__fuel_hev",
            "<resources><bool name=\"rro_a\">true</bool></resources>"
        )
        val spec = parseOverlaySourceDir(dir, dimensions)
        val targetNames = spec.expandedTargets.map { canonicalTargetName(it) }
        assertEquals(
            listOf("region_usa__fuel_ev", "region_eur__fuel_ev", "steering_rhd__fuel_hev"),
            targetNames
        )
        assertEquals(3, spec.fanOutCount)
        assertTrue(spec.isSharedOr)
    }

    @Test
    fun `schema rejects non-canonical order, all-default, and redundant full-dim OR`() {
        val root = tempFolder.newFolder("overlays_errors")
        val invalidNames = listOf(
            "region_eur_or_usa" to "Non-canonical value order",
            "fuel_ev__region_usa" to "Non-canonical clause",
            "region_kor" to "only specifies default value",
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
    fun `verifyOverlays allows L2 collision resolution and idempotent cross-dim _or_`() {
        val baseRes = tempFolder.newFolder("base_res_ok")
        File(baseRes, "values").apply { mkdirs() }.let {
            File(it, "rro_base.xml").writeText(
                """
                <resources>
                    <bool name="rro_shared_flag">false</bool>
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
            "region_usa_or_fuel_ev",
            "<resources><bool name=\"rro_shared_flag\">true</bool></resources>"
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
    fun `intra-target collision fails when unresolved and passes when specific target overrides`() {
        val overlaysUnresolved = tempFolder.newFolder("overlays_intra_unresolved")
        createOverlayDir(
            overlaysUnresolved,
            "region_usa_or_eur",
            "<resources><string name=\"rro_label\">overseas</string></resources>"
        )
        createOverlayDir(
            overlaysUnresolved,
            "region_usa_or_fuel_ev",
            "<resources><string name=\"rro_label\">usa_or_ev</string></resources>"
        )

        val (src1, tgt1) = discoverTargetSpecs(overlaysUnresolved, dimensions, "com.example.rro")
        val srcMap1 = src1.associateWith { scanAndroidResDir(it.resDir) }
        val usaTarget1 = tgt1.first { it.dirName == "region_usa" }
        val (_, unresolvedErrors) = resolveTargetMergedResources(usaTarget1, srcMap1)
        assertTrue(
            "Expected Intra-Target Collision error, got: $unresolvedErrors",
            unresolvedErrors.any { it.contains("[Intra-Target Collision]") }
        )

        // Adding explicit specific `region_usa` override resolves the conflict cleanly
        createOverlayDir(
            overlaysUnresolved,
            "region_usa",
            "<resources><string name=\"rro_label\">usa_explicit</string></resources>"
        )
        val (src2, tgt2) = discoverTargetSpecs(overlaysUnresolved, dimensions, "com.example.rro")
        val srcMap2 = src2.associateWith { scanAndroidResDir(it.resDir) }
        val usaTarget2 = tgt2.first { it.dirName == "region_usa" }
        val (merged2, resolvedErrors) = resolveTargetMergedResources(usaTarget2, srcMap2)
        assertTrue("Expected 0 errors after explicit override, got: $resolvedErrors", resolvedErrors.isEmpty())
        assertEquals(
            ResolvedResourceValue("usa_explicit", "region_usa"),
            merged2[RroResourceKey("string", "rro_label", "")]
        )
    }
}
