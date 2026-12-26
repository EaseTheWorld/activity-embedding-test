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

    private val properties = listOf(
        RequiredSystemProperty("steering", "persist.vendor.car.steering", listOf("LHD", "RHD"), order = 0),
        RequiredSystemProperty(
            alias = "region",
            name = "persist.vendor.car.region",
            allowedValues = listOf("KOR", "USA", "EUR"),
            groups = mapOf("overseas" to listOf("USA", "EUR")),
            order = 1
        ),
        RequiredSystemProperty(
            alias = "fuel",
            name = "persist.vendor.car.fuel",
            allowedValues = listOf("GASOLINE", "EV", "HEV"),
            groups = mapOf("electrified" to listOf("EV", "HEV")),
            order = 2
        )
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
    fun `parseOverlaySourceDir expands same-property _or_ and group aliases with cross-property AND`() {
        val root = tempFolder.newFolder("overlays_or_and")
        val rawOrDir = createOverlayDir(
            root,
            "region_usa_or_eur__fuel_ev_or_hev",
            "<resources><bool name=\"rro_a\">true</bool></resources>"
        )
        val groupDir = createOverlayDir(
            root,
            "region_overseas__fuel_electrified",
            "<resources><bool name=\"rro_a\">true</bool></resources>"
        )

        val expectedTargets = listOf(
            "region_usa__fuel_ev",
            "region_usa__fuel_hev",
            "region_eur__fuel_ev",
            "region_eur__fuel_hev"
        )

        for (dir in listOf(rawOrDir, groupDir)) {
            val spec = parseOverlaySourceDir(dir, properties)
            assertEquals(expectedTargets, spec.expandedTargets.map { canonicalTargetName(it) })
            assertEquals(4, spec.fanOutCount)
            assertTrue(spec.isSharedOr)
        }
    }

    @Test
    fun `group builder supports Kotlin variable composition and _or_ combinations`() {
        val regionProp = RequiredSystemPropertyBuilder("region", "persist.vendor.car.region", order = 0).apply {
            values("KOR", "USA", "CAN", "EUR", "JPN")
            val na = group("na", "USA", "CAN")
            group("west", na + "EUR")
        }.build()
        val fuelProp = RequiredSystemPropertyBuilder("fuel", "persist.vendor.car.fuel", order = 1).apply {
            values("GASOLINE", "EV", "HEV", "HYDROGEN")
            group("zero_emission", "EV", "HYDROGEN")
        }.build()
        val schema = listOf(regionProp, fuelProp)
        validatePropertySchema(schema)

        val root = tempFolder.newFolder("overlays_groups")
        val westSpec = parseOverlaySourceDir(
            createOverlayDir(root, "region_west", "<resources><bool name=\"a\">true</bool></resources>"),
            schema
        )
        assertEquals(
            listOf("region_usa", "region_can", "region_eur"),
            westSpec.expandedTargets.map { canonicalTargetName(it) }
        )

        val comboSpec = parseOverlaySourceDir(
            createOverlayDir(root, "region_na_or_jpn__fuel_zero_emission", "<resources><bool name=\"a\">true</bool></resources>"),
            schema
        )
        assertEquals(
            listOf(
                "region_usa__fuel_ev",
                "region_usa__fuel_hydrogen",
                "region_can__fuel_ev",
                "region_can__fuel_hydrogen",
                "region_jpn__fuel_ev",
                "region_jpn__fuel_hydrogen"
            ),
            comboSpec.expandedTargets.map { canonicalTargetName(it) }
        )
    }

    @Test
    fun `schema rejects invalid groups, cross-property _or_, overlapping tokens, and non-canonical order`() {
        // 1. Invalid group declarations in validatePropertySchema
        val invalidSchemas = listOf(
            RequiredSystemProperty("region", "p.region", listOf("KOR", "USA", "EUR"), mapOf("bad" to listOf("USA", "UNKNOWN")), 0) to "references unknown value",
            RequiredSystemProperty("region", "p.region", listOf("KOR", "USA", "EUR"), mapOf("dup" to listOf("USA", "USA")), 0) to "duplicate values",
            RequiredSystemProperty("region", "p.region", listOf("KOR", "USA", "EUR"), mapOf("all" to listOf("KOR", "USA", "EUR")), 0) to "includes all allowed values",
            RequiredSystemProperty("region", "p.region", listOf("KOR", "USA", "EUR"), mapOf("usa" to listOf("USA", "EUR")), 0) to "collides with an allowed value",
            RequiredSystemProperty("region", "p.region", listOf("KOR", "USA", "EUR"), mapOf("single" to listOf("USA")), 0) to "at least 2 values"
        )
        for ((badProp, expectedMsg) in invalidSchemas) {
            try {
                validatePropertySchema(listOf(badProp))
                fail("Expected IllegalArgumentException for group ${badProp.groups}")
            } catch (e: IllegalArgumentException) {
                assertTrue(
                    "Expected '$expectedMsg', got: ${e.message}",
                    e.message!!.contains(expectedMsg)
                )
            }
        }

        // 2. Invalid folder names in parseOverlaySourceDir
        val root = tempFolder.newFolder("overlays_errors")
        val invalidNames = listOf(
            "region_usa_or_fuel_ev" to "same-property values/groups only",
            "region_eur_or_usa" to "Non-canonical token order",
            "fuel_ev__region_usa" to "Non-canonical overlay name",
            "steering_lhd_or_rhd" to "Redundant segment",
            "region_overseas_or_usa" to "Duplicate or overlapping value",
            "region_kor_or_overseas" to "Redundant segment"
        )
        for ((name, expectedMsg) in invalidNames) {
            val dir = createOverlayDir(root, name, "<resources><bool name=\"a\">true</bool></resources>")
            try {
                parseOverlaySourceDir(dir, properties)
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
    fun `discoverTargetSpecs rejects duplicate overlay scopes across group and raw _or_`() {
        val root = tempFolder.newFolder("overlays_dup_scope")
        createOverlayDir(root, "region_overseas", "<resources><bool name=\"a\">false</bool></resources>")
        createOverlayDir(root, "region_usa_or_eur", "<resources><bool name=\"b\">false</bool></resources>")

        try {
            discoverTargetSpecs(root, properties, "com.example.rro")
            fail("Expected GradleException for duplicate overlay scope")
        } catch (e: GradleException) {
            assertTrue("Expected [Duplicate Overlay Scope], got: ${e.message}", e.message!!.contains("[Duplicate Overlay Scope]"))
            assertTrue(e.message!!.contains("region_overseas"))
            assertTrue(e.message!!.contains("region_usa_or_eur"))
        }
    }

    @Test
    fun `any allowed value can have an overlay and exact property value casing is preserved`() {
        val mixedCaseProps = listOf(
            RequiredSystemProperty("steering", "persist.vendor.car.steering", listOf("lhd", "rhd"), order = 0),
            RequiredSystemProperty("market", "persist.vendor.car.market", listOf("Korea", "NorthAmerica", "Europe"), order = 1)
        )
        val root = tempFolder.newFolder("overlays_mixed_case")
        createOverlayDir(root, "market_korea", "<resources><bool name=\"a\">true</bool></resources>")
        createOverlayDir(root, "steering_rhd__market_northamerica", "<resources><bool name=\"a\">true</bool></resources>")

        val (_, targets) = discoverTargetSpecs(root, mixedCaseProps, "com.example.rro")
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

        val (_, targets) = discoverTargetSpecs(root, properties, "com.example.rro")
        val byName = targets.associateBy { it.dirName }
        assertEquals(1010, byName.getValue("steering_rhd").priority)
        assertEquals(1020, byName.getValue("region_usa").priority)
        assertEquals(1030, byName.getValue("fuel_ev").priority)
        assertEquals(2050, byName.getValue("region_usa__fuel_ev").priority)
        assertEquals(3060, byName.getValue("steering_rhd__region_eur__fuel_ev").priority)

        // Verify 1000-wide layer band never overflows even with 6+ properties
        val sixProps = (0 until 6).map { i ->
            RequiredSystemProperty("dim$i", "persist.vendor.d$i", listOf("A", "B"), order = i)
        }
        val maxL2 = computeDefaultPriority(listOf(RroCondition(sixProps[4], "B"), RroCondition(sixProps[5], "B")))
        val minL3 = computeDefaultPriority(listOf(RroCondition(sixProps[0], "B"), RroCondition(sixProps[1], "B"), RroCondition(sixProps[2], "B")))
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

        val (sources, targets) = discoverTargetSpecs(overlays, properties, "com.example.rro")
        val errors = verifyOverlays(properties, baseRes, sources, targets)

        assertTrue(errors.any { it.contains("[Missing Base Resource]") && it.contains("rro_typo_missing") })
        assertTrue(errors.any { it.contains("[Overlay Collision]") && it.contains("region_usa__fuel_ev") })
    }

    @Test
    fun `verifyOverlays allows L2 collision resolution and group sharing`() {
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
            "region_overseas",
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

        val (sources, targets) = discoverTargetSpecs(overlays, properties, "com.example.rro")
        val errors = verifyOverlays(properties, baseRes, sources, targets)
        assertTrue("Expected 0 errors, got: $errors", errors.isEmpty())
    }

    @Test
    fun `verifyOverlays rejects duplicate resource keys within a single base or overlay folder`() {
        val baseRes = tempFolder.newFolder("base_res_dup")
        val baseValues = File(baseRes, "values").apply { mkdirs() }
        File(baseValues, "file1.xml").writeText("<resources><bool name=\"rro_a\">false</bool><bool name=\"rro_b\">false</bool></resources>")
        File(baseValues, "file2.xml").writeText("<resources><bool name=\"rro_a\">true</bool></resources>")

        val overlays = tempFolder.newFolder("overlays_dup_key")
        val usaValues = File(overlays, "region_usa/res/values").apply { mkdirs() }
        File(usaValues, "part1.xml").writeText("<resources><bool name=\"rro_b\">true</bool></resources>")
        File(usaValues, "part2.xml").writeText("<resources><bool name=\"rro_b\">true</bool></resources>")

        val (sources, targets) = discoverTargetSpecs(overlays, properties, "com.example.rro")
        val errors = verifyOverlays(properties, baseRes, sources, targets)

        assertTrue(
            "Expected [Duplicate Resource in Base] for rro_a, got: $errors",
            errors.any { it.contains("[Duplicate Resource in Base]") && it.contains("bool/rro_a") }
        )
        assertTrue(
            "Expected [Duplicate Resource in Source] for rro_b, got: $errors",
            errors.any { it.contains("[Duplicate Resource in Source]") && it.contains("bool/rro_b") }
        )
    }

    @Test
    fun `verifyOverlays catches redundant no-op overrides while exempting collision resolutions`() {
        val baseRes = tempFolder.newFolder("base_res_noop")
        File(baseRes, "values").apply { mkdirs() }.let {
            File(it, "rro_base.xml").writeText(
                """
                <resources>
                    <bool name="rro_same_as_base">false</bool>
                    <bool name="rro_hipass">true</bool>
                    <string name="rro_usa_only">base</string>
                    <string name="rro_port">N/A</string>
                </resources>
                """.trimIndent()
            )
        }

        val overlays = tempFolder.newFolder("overlays_noop")
        createOverlayDir(
            overlays,
            "region_overseas",
            "<resources><bool name=\"rro_hipass\">false</bool></resources>"
        )
        createOverlayDir(
            overlays,
            "region_usa",
            """
            <resources>
                <bool name="rro_same_as_base">false</bool>
                <bool name="rro_hipass">false</bool>
                <string name="rro_usa_only">usa_val</string>
                <string name="rro_port">USA-1D</string>
            </resources>
            """.trimIndent()
        )
        createOverlayDir(
            overlays,
            "fuel_ev",
            "<resources><string name=\"rro_port\">EV-1D</string></resources>"
        )
        // L2 sets rro_usa_only identically to unambiguous L1 (redundant!),
        // AND sets rro_port identically to L1 region_usa to resolve the L1 collision with fuel_ev (NOT redundant!).
        createOverlayDir(
            overlays,
            "region_usa__fuel_ev",
            """
            <resources>
                <string name="rro_usa_only">usa_val</string>
                <string name="rro_port">USA-1D</string>
            </resources>
            """.trimIndent()
        )

        val (sources, targets) = discoverTargetSpecs(overlays, properties, "com.example.rro")
        val errors = verifyOverlays(properties, baseRes, sources, targets)

        assertTrue(
            "Expected redundant vs base error, got: $errors",
            errors.any { it.contains("[Redundant Override]") && it.contains("rro_same_as_base") && it.contains("'base'") }
        )
        assertTrue(
            "Expected redundant vs broader group error, got: $errors",
            errors.any { it.contains("[Redundant Override]") && it.contains("rro_hipass") && it.contains("'region_overseas'") }
        )
        assertTrue(
            "Expected redundant vs unambiguous L1 error, got: $errors",
            errors.any { it.contains("[Redundant Override]") && it.contains("rro_usa_only") && it.contains("'region_usa'") }
        )
        assertFalse(
            "L2 collision resolution for rro_port must NOT be flagged as redundant: $errors",
            errors.any { it.contains("rro_port") }
        )
    }

    @Test
    fun `verifyOverlays validates string format specifier parity`() {
        val baseRes = tempFolder.newFolder("base_res_fmt")
        File(baseRes, "values").apply { mkdirs() }.let {
            File(it, "rro_base.xml").writeText(
                """
                <resources>
                    <string name="rro_range">Max %d km for %s (100%%)</string>
                    <string name="rro_energy">%.1f kWh</string>
                </resources>
                """.trimIndent()
            )
        }

        // Valid: reordered positional specifiers, literal %%, precision change
        val validOverlays = tempFolder.newFolder("overlays_fmt_ok")
        createOverlayDir(
            validOverlays,
            "region_usa",
            """
            <resources>
                <string name="rro_range">%2${'$'}s: up to %1${'$'}d miles (100%%)</string>
                <string name="rro_energy">%.2f kWh</string>
            </resources>
            """.trimIndent()
        )
        val (vSources, vTargets) = discoverTargetSpecs(validOverlays, properties, "com.example.rro")
        val validErrors = verifyOverlays(properties, baseRes, vSources, vTargets)
        assertTrue("Expected 0 errors for compatible format specifiers, got: $validErrors", validErrors.isEmpty())

        // Invalid: mismatched type (%s vs %d) and missing placeholder
        val invalidOverlays = tempFolder.newFolder("overlays_fmt_bad")
        createOverlayDir(
            invalidOverlays,
            "region_usa",
            """
            <resources>
                <string name="rro_range">Max %s miles for %s</string>
                <string name="rro_energy">No placeholder</string>
            </resources>
            """.trimIndent()
        )
        val (iSources, iTargets) = discoverTargetSpecs(invalidOverlays, properties, "com.example.rro")
        val invalidErrors = verifyOverlays(properties, baseRes, iSources, iTargets)
        assertTrue(
            "Expected Format Specifier Mismatch for rro_range, got: $invalidErrors",
            invalidErrors.any { it.contains("[Format Specifier Mismatch]") && it.contains("rro_range") }
        )
        assertTrue(
            "Expected Format Specifier Mismatch for rro_energy, got: $invalidErrors",
            invalidErrors.any { it.contains("[Format Specifier Mismatch]") && it.contains("rro_energy") }
        )
    }

    @Test
    fun `intra-target collision fails when overlapping same-property _or_ conflict and passes when specific resolves even with same value`() {
        val fourRegionProps = listOf(
            RequiredSystemProperty("region", "persist.vendor.car.region", listOf("KOR", "USA", "EUR", "CHN"), order = 0)
        )
        val baseRes = tempFolder.newFolder("base_res_intra")
        File(baseRes, "values").apply { mkdirs() }.let {
            File(it, "rro_base.xml").writeText("<resources><string name=\"rro_label\">base</string></resources>")
        }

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

        val (src1, tgt1) = discoverTargetSpecs(overlays, fourRegionProps, "com.example.rro")
        val errors1 = verifyOverlays(fourRegionProps, baseRes, src1, tgt1)
        assertTrue(
            "Expected Intra-Target Collision error on region_eur, got: $errors1",
            errors1.any { it.contains("[Intra-Target Collision]") }
        )

        // Adding explicit `region_eur` picking "west" resolves the conflict without triggering [Redundant Override]
        createOverlayDir(
            overlays,
            "region_eur",
            "<resources><string name=\"rro_label\">west</string></resources>"
        )
        val (src2, tgt2) = discoverTargetSpecs(overlays, fourRegionProps, "com.example.rro")
        val errors2 = verifyOverlays(fourRegionProps, baseRes, src2, tgt2)
        assertTrue("Expected 0 errors after explicit intra-target resolution, got: $errors2", errors2.isEmpty())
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

        val (vSources, vTargets) = discoverTargetSpecs(validOverlays, properties, "com.example.rro")
        val validErrors = verifyOverlays(properties, baseRes, vSources, vTargets)
        assertTrue("Expected 0 errors for valid qualifiers/drawables/item tags, got: $validErrors", validErrors.isEmpty())

        // 2. Type mismatch (bool vs string) + Empty overlay must fail
        val invalidOverlays = tempFolder.newFolder("overlays_invalid_types")
        createOverlayDir(
            invalidOverlays,
            "region_usa",
            "<resources><string name=\"rro_flag\">wrong_type</string></resources>"
        )
        createOverlayDir(invalidOverlays, "fuel_ev", valuesXml = null)

        val (iSources, iTargets) = discoverTargetSpecs(invalidOverlays, properties, "com.example.rro")
        val invalidErrors = verifyOverlays(properties, baseRes, iSources, iTargets)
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

        val (src1, tgt1) = discoverTargetSpecs(overlays, properties, "com.example.rro")
        val l2Errors = verifyOverlays(properties, baseRes, src1, tgt1)
        assertTrue(
            "Expected Layer-2 collision suggesting L3 overlay, got: $l2Errors",
            l2Errors.any { it.contains("[Overlay Collision]") && it.contains("steering_rhd__region_usa__fuel_ev") }
        )

        createOverlayDir(overlays, "steering_rhd__region_usa__fuel_ev", "<resources><string name=\"rro_notice\">rhd_usa_ev</string></resources>")
        val (src2, tgt2) = discoverTargetSpecs(overlays, properties, "com.example.rro")
        val resolvedErrors = verifyOverlays(properties, baseRes, src2, tgt2)
        assertTrue("Expected 0 errors after L3 resolution, got: $resolvedErrors", resolvedErrors.isEmpty())
    }

    @Test
    fun `MergeRroResTask merges broad group and specific XML values and drawable files`() {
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
        createOverlayDir(overlays, "region_overseas", "<resources><bool name=\"rro_hipass\">false</bool></resources>")
        createOverlayDir(overlays, "fuel_ev", "<resources><string name=\"rro_port\">CCS1</string></resources>")
        createOverlayDir(overlays, "region_usa__fuel_ev", "<resources><string name=\"rro_port\">NACS</string></resources>")

        val (sources, targets) = discoverTargetSpecs(overlays, properties, "com.example.rro")
        val mdFile = File(tempFolder.root, "matrix.md")
        writeRroMatrixReport(properties, baseRes, sources, targets, mdFile)
        val mdText = mdFile.readText()
        assertTrue(mdText.contains("**NACS** _(region_usa__fuel_ev)_"))
        assertTrue(mdText.contains("**false** _(region_overseas)_"))
        assertFalse(mdText.contains("Vehicle"))

        val configXml = File(tempFolder.root, "config.xml")
        writeOverlayConfigXml(":rro-custom", targets, configXml)
        val xmlText = configXml.readText()
        assertTrue(xmlText.contains(":rro-custom:generateOverlayConfig"))
        assertTrue(xmlText.indexOf("com.example.rro.fuel_ev") < xmlText.indexOf("com.example.rro.region_usa__fuel_ev"))
    }
}
