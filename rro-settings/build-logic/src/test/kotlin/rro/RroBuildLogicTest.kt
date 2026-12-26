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

private enum class TestSteering { LHD, RHD }
private enum class TestRegion { KOR, USA, EUR }
private enum class TestFuel { GASOLINE, EV, HEV }
private enum class ExtendedRegion { KOR, USA, CAN, EUR, JPN }
private enum class ExtendedFuel { GASOLINE, EV, HEV, HYDROGEN }
private enum class CustomTrim(override val propertyValue: String) : RroPropertyValue {
    BASE("1.0"),
    GT_LINE("gt-line"),
    RS_PRO("RS.Pro")
}

class RroBuildLogicTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun spec(v: String) = RroValueSpec(dirToken = v.lowercase(), propertyValue = v)

    private val baseProperties = listOf(
        EnumSystemPropertyBuilder("steering", "persist.vendor.car.steering", TestSteering.values().toList(), order = 0).build(),
        EnumSystemPropertyBuilder("region", "persist.vendor.car.region", TestRegion.values().toList(), order = 1).build(),
        EnumSystemPropertyBuilder("fuel", "persist.vendor.car.fuel", TestFuel.values().toList(), order = 2).build()
    )

    private val properties = listOf(
        EnumSystemPropertyBuilder("steering", "persist.vendor.car.steering", TestSteering.values().toList(), order = 0).build(),
        EnumSystemPropertyBuilder("region", "persist.vendor.car.region", TestRegion.values().toList(), order = 1).apply {
            group("overseas", allExcept(TestRegion.KOR))
        }.build(),
        EnumSystemPropertyBuilder("fuel", "persist.vendor.car.fuel", TestFuel.values().toList(), order = 2).apply {
            group("electrified", allExcept(TestFuel.GASOLINE))
        }.build()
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
    fun `enum DSL supports nested group composition with or, custom RroPropertyValue, and multi-word dirPrefix`() {
        val regionProp = EnumSystemPropertyBuilder("region", "persist.vendor.car.region", ExtendedRegion.values().toList(), order = 0).apply {
            val na = group("na", ExtendedRegion.USA or ExtendedRegion.CAN)
            group("west", na or ExtendedRegion.EUR)
        }.build()
        val fuelProp = EnumSystemPropertyBuilder("fuel", "persist.vendor.car.fuel", ExtendedFuel.values().toList(), order = 1).apply {
            group("zero_emission", ExtendedFuel.EV or ExtendedFuel.HYDROGEN)
        }.build()
        val trimProp = EnumSystemPropertyBuilder("car_trim", "persist.vendor.car.trim", CustomTrim.values().toList(), order = 2).apply {
            group("sport", CustomTrim.GT_LINE or CustomTrim.RS_PRO)
        }.build()

        val schema = listOf(regionProp, fuelProp, trimProp)
        validatePropertySchema(schema)

        val root = tempFolder.newFolder("overlays_enum_groups")
        createOverlayDir(root, "region_west", "<resources><bool name=\"a\">true</bool></resources>")
        createOverlayDir(root, "region_na_or_jpn__fuel_zero_emission", "<resources><bool name=\"a\">true</bool></resources>")
        createOverlayDir(root, "car_trim_sport", "<resources><bool name=\"a\">true</bool></resources>")

        val (sources, targets) = discoverTargetSpecs(root, schema, "com.example.rro")
        val westTargets = sources.first { it.dirName == "region_west" }.expandedTargets.map { canonicalTargetName(it) }
        assertEquals(listOf("region_usa", "region_can", "region_eur"), westTargets)

        val comboTargets = sources.first { it.dirName == "region_na_or_jpn__fuel_zero_emission" }.expandedTargets.map { canonicalTargetName(it) }
        assertEquals(
            listOf(
                "region_usa__fuel_ev",
                "region_usa__fuel_hydrogen",
                "region_can__fuel_ev",
                "region_can__fuel_hydrogen",
                "region_jpn__fuel_ev",
                "region_jpn__fuel_hydrogen"
            ),
            comboTargets
        )

        // Verify RroPropertyValue preserves exact raw values ("gt-line", "RS.Pro") while using safe enum dirTokens
        val byName = targets.associateBy { it.dirName }
        assertEquals("gt-line", byName.getValue("car_trim_gt_line").requiredPropValues)
        assertEquals("RS.Pro", byName.getValue("car_trim_rs_pro").requiredPropValues)
    }

    @Test
    fun `enum and inline DSL support allExcept and minus with both groups and local val unions`() {
        val regionProp = EnumSystemPropertyBuilder("region", "persist.vendor.car.region", ExtendedRegion.values().toList(), order = 0).apply {
            val overseas = group("overseas", allExcept(ExtendedRegion.KOR))
            val naLocalUnion = ExtendedRegion.USA or ExtendedRegion.CAN
            group("non_us_overseas", overseas - ExtendedRegion.USA)
            group("non_na_overseas", overseas - naLocalUnion)
        }.build()
        validatePropertySchema(listOf(regionProp))

        assertEquals(
            listOf("usa", "can", "eur", "jpn"),
            regionProp.groups.getValue("overseas").map { it.dirToken }
        )
        assertEquals(
            listOf("can", "eur", "jpn"),
            regionProp.groups.getValue("non_us_overseas").map { it.dirToken }
        )
        assertEquals(
            listOf("eur", "jpn"),
            regionProp.groups.getValue("non_na_overseas").map { it.dirToken }
        )

        // Subtracting a value not present in the group must fail immediately
        try {
            EnumSystemPropertyBuilder("region", "persist.vendor.car.region", ExtendedRegion.values().toList(), order = 0).apply {
                val overseas = group("overseas", allExcept(ExtendedRegion.KOR))
                group("bad", overseas - ExtendedRegion.KOR)
            }
            fail("Expected IllegalArgumentException when subtracting value not in group")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("Cannot subtract [KOR]"))
        }

        // Inline DSL allExcept + minus (with both value and local union)
        val inlineProp = InlineSystemPropertyBuilder("market", "persist.vendor.car.market", order = 0).apply {
            val kr = value("KOR")
            val us = value("USA")
            val ca = value("CAN")
            value("EUR")
            value("JPN")
            val na = us or ca
            val overseas = group("overseas", allExcept(kr))
            group("eur_jpn", overseas - na)
        }.build()
        validatePropertySchema(listOf(inlineProp))
        assertEquals(listOf("eur", "jpn"), inlineProp.groups.getValue("eur_jpn").map { it.dirToken })
    }

    @Test
    fun `verifyOverlays detects unused groups and allows local val union composition`() {
        val baseRes = tempFolder.newFolder("base_res_unused_group")
        File(baseRes, "values").apply { mkdirs() }.let {
            File(it, "rro_base.xml").writeText("<resources><bool name=\"rro_a\">false</bool></resources>")
        }

        // Only region_overseas exists -> fuel's `electrified` group is unused!
        val overlays1 = tempFolder.newFolder("overlays_unused_group")
        createOverlayDir(overlays1, "region_overseas", "<resources><bool name=\"rro_a\">true</bool></resources>")
        val (src1, tgt1) = discoverTargetSpecs(overlays1, properties, "com.example.rro")
        val errors1 = verifyOverlays(properties, baseRes, src1, tgt1)
        assertTrue(
            "Expected [Unused Group] for electrified, got: $errors1",
            errors1.any { it.contains("[Unused Group]") && it.contains("'electrified'") }
        )
        assertFalse(
            "Used group 'overseas' must NOT be flagged: $errors1",
            errors1.any { it.contains("'overseas'") }
        )

        // Using a local `val` union (not registered via group()) for composition triggers 0 [Unused Group] errors
        val composedProp = EnumSystemPropertyBuilder("region", "persist.vendor.car.region", ExtendedRegion.values().toList(), order = 0).apply {
            val na = ExtendedRegion.USA or ExtendedRegion.CAN
            group("west", na or ExtendedRegion.EUR)
        }.build()
        val overlays2 = tempFolder.newFolder("overlays_val_union_ok")
        createOverlayDir(overlays2, "region_west", "<resources><bool name=\"rro_a\">true</bool></resources>")
        val (src2, tgt2) = discoverTargetSpecs(overlays2, listOf(composedProp), "com.example.rro")
        val errors2 = verifyOverlays(listOf(composedProp), baseRes, src2, tgt2)
        assertTrue("Expected 0 errors when local val union is used, got: $errors2", errors2.isEmpty())
    }

    @Test
    fun `inline DSL supports value handles, or groups, custom dirToken, and blocks cross-property mixup`() {
        val marketProp = InlineSystemPropertyBuilder("market", "persist.vendor.car.market", order = 0).apply {
            value("Korea", dirToken = "kr")
            val us = value("en-US", dirToken = "en_us")
            val eu = value("de-DE", dirToken = "de_de")
            group("overseas", us or eu)
        }.build()
        val modeProp = InlineSystemPropertyBuilder("drive_mode", "persist.vendor.car.mode", order = 1).apply {
            values("NORMAL", "SPORT")
        }.build()
        val schema = listOf(marketProp, modeProp)
        validatePropertySchema(schema)

        val root = tempFolder.newFolder("overlays_inline_dsl")
        createOverlayDir(root, "market_overseas__drive_mode_sport", "<resources><bool name=\"a\">true</bool></resources>")
        val (_, targets) = discoverTargetSpecs(root, schema, "com.example.rro")
        val byName = targets.associateBy { it.dirName }

        assertEquals("en-US,SPORT", byName.getValue("market_en_us__drive_mode_sport").requiredPropValues)
        assertEquals("de-DE,SPORT", byName.getValue("market_de_de__drive_mode_sport").requiredPropValues)

        // Cross-property value mixup in inline builder must fail immediately
        val p1 = InlineSystemPropertyBuilder("p1", "prop.p1", order = 0)
        val p1Val = p1.value("A")
        p1.value("B")
        val p2 = InlineSystemPropertyBuilder("p2", "prop.p2", order = 1)
        val p2Val = p2.value("X")
        try {
            p2.apply { group("bad", p1Val or p2Val) }
            fail("Expected IllegalArgumentException for cross-property value mixup")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("belongs to property 'p1'"))
        }
    }

    @Test
    fun `schema rejects invalid groups, cross-property _or_, overlapping tokens, and non-canonical order`() {
        val kor = spec("KOR")
        val usa = spec("USA")
        val eur = spec("EUR")
        val unknown = spec("UNKNOWN")

        // 1. Invalid group declarations in validatePropertySchema
        val invalidSchemas = listOf(
            RequiredSystemProperty("region", "p.region", listOf(kor, usa, eur), mapOf("bad" to listOf(usa, unknown)), 0) to "references unknown value",
            RequiredSystemProperty("region", "p.region", listOf(kor, usa, eur), mapOf("dup" to listOf(usa, usa)), 0) to "duplicate values",
            RequiredSystemProperty("region", "p.region", listOf(kor, usa, eur), mapOf("all" to listOf(kor, usa, eur)), 0) to "includes all allowed values",
            RequiredSystemProperty("region", "p.region", listOf(kor, usa, eur), mapOf("usa" to listOf(usa, eur)), 0) to "collides with a value dirToken",
            RequiredSystemProperty("region", "p.region", listOf(kor, usa, eur), mapOf("single" to listOf(usa)), 0) to "at least 2 values"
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
            "Region_USA" to "must be lowercase",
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
            RequiredSystemProperty("steering", "persist.vendor.car.steering", listOf(spec("lhd"), spec("rhd")), order = 0),
            RequiredSystemProperty("market", "persist.vendor.car.market", listOf(spec("Korea"), spec("NorthAmerica"), spec("Europe")), order = 1)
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
            RequiredSystemProperty("dim$i", "persist.vendor.d$i", listOf(spec("A"), spec("B")), order = i)
        }
        val b = spec("B")
        val maxL2 = computeDefaultPriority(listOf(RroCondition(sixProps[4], b), RroCondition(sixProps[5], b)))
        val minL3 = computeDefaultPriority(listOf(RroCondition(sixProps[0], b), RroCondition(sixProps[1], b), RroCondition(sixProps[2], b)))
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

        val (sources, targets) = discoverTargetSpecs(overlays, baseProperties, "com.example.rro")
        val errors = verifyOverlays(baseProperties, baseRes, sources, targets)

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
                    <bool name="rro_regen">false</bool>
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
            "fuel_electrified",
            "<resources><bool name=\"rro_regen\">true</bool></resources>"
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
        val (vSources, vTargets) = discoverTargetSpecs(validOverlays, baseProperties, "com.example.rro")
        val validErrors = verifyOverlays(baseProperties, baseRes, vSources, vTargets)
        assertTrue("Expected 0 errors for compatible format specifiers, got: $validErrors", validErrors.isEmpty())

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
        val (iSources, iTargets) = discoverTargetSpecs(invalidOverlays, baseProperties, "com.example.rro")
        val invalidErrors = verifyOverlays(baseProperties, baseRes, iSources, iTargets)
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
            RequiredSystemProperty("region", "persist.vendor.car.region", listOf(spec("KOR"), spec("USA"), spec("EUR"), spec("CHN")), order = 0)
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

        val (vSources, vTargets) = discoverTargetSpecs(validOverlays, baseProperties, "com.example.rro")
        val validErrors = verifyOverlays(baseProperties, baseRes, vSources, vTargets)
        assertTrue("Expected 0 errors for valid qualifiers/drawables/item tags, got: $validErrors", validErrors.isEmpty())

        val invalidOverlays = tempFolder.newFolder("overlays_invalid_types")
        createOverlayDir(
            invalidOverlays,
            "region_usa",
            "<resources><string name=\"rro_flag\">wrong_type</string></resources>"
        )
        createOverlayDir(invalidOverlays, "fuel_ev", valuesXml = null)

        val (iSources, iTargets) = discoverTargetSpecs(invalidOverlays, baseProperties, "com.example.rro")
        val invalidErrors = verifyOverlays(baseProperties, baseRes, iSources, iTargets)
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

        val (src1, tgt1) = discoverTargetSpecs(overlays, baseProperties, "com.example.rro")
        val l2Errors = verifyOverlays(baseProperties, baseRes, src1, tgt1)
        assertTrue(
            "Expected Layer-2 collision suggesting L3 overlay, got: $l2Errors",
            l2Errors.any { it.contains("[Overlay Collision]") && it.contains("steering_rhd__region_usa__fuel_ev") }
        )

        createOverlayDir(overlays, "steering_rhd__region_usa__fuel_ev", "<resources><string name=\"rro_notice\">rhd_usa_ev</string></resources>")
        val (src2, tgt2) = discoverTargetSpecs(overlays, baseProperties, "com.example.rro")
        val resolvedErrors = verifyOverlays(baseProperties, baseRes, src2, tgt2)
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
            File(it, "ic_badge.png").writeBytes(byteArrayOf(1, 2, 3))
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
        assertFalse("Broad .png must not remain when specific .xml overrides same drawable", File(outDir, "drawable/ic_badge.png").exists())
    }

    @Test
    fun `audit hardening validates dirPrefix rules, 1to1 flavor names, main res contamination, formatted=false, date specifiers, plurals, arrays, and report escaping`() {
        // 1. Digit-starting and AGP-reserved ('test*') dirPrefix rejected
        try {
            validatePropertySchema(listOf(RequiredSystemProperty("1st", "p.1st", listOf(spec("A"), spec("B")), order = 0)))
            fail("Expected IllegalArgumentException for digit-starting dirPrefix")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("must start with [a-z]"))
        }
        try {
            validatePropertySchema(listOf(RequiredSystemProperty("test_mode", "p.test", listOf(spec("A"), spec("B")), order = 0)))
            fail("Expected IllegalArgumentException for 'test' prefix")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("AGP-reserved prefix"))
        }

        // 2. 1:1 flavorName == dirName avoids camelCase collisions (`a_b__c_d_e` and `a_b_c__d_e` coexist cleanly)
        val multiWordProps = listOf(
            RequiredSystemProperty("a", "p.a", listOf(spec("b"), spec("z")), order = 0),
            RequiredSystemProperty("a_b", "p.ab", listOf(spec("c"), spec("z")), order = 1),
            RequiredSystemProperty("c_d", "p.cd", listOf(spec("e"), spec("z")), order = 2),
            RequiredSystemProperty("d", "p.d", listOf(spec("e"), spec("z")), order = 3)
        )
        val flavorRoot = tempFolder.newFolder("overlays_flavor_1to1")
        createOverlayDir(flavorRoot, "a_b__c_d_e", "<resources><bool name=\"x\">true</bool></resources>")
        createOverlayDir(flavorRoot, "a_b_c__d_e", "<resources><bool name=\"x\">true</bool></resources>")
        val (_, flavorTargets) = discoverTargetSpecs(flavorRoot, multiWordProps, "com.example.rro")
        assertEquals(setOf("a_b__c_d_e", "a_b_c__d_e"), flavorTargets.map { it.flavorName }.toSet())

        // 3. formatted="false", %tY vs %tH, string-array item boundaries, plurals quantity, "res/" literal string, and main res contamination
        val baseRes = tempFolder.newFolder("base_res_audit")
        File(baseRes, "values").apply { mkdirs() }.let {
            File(it, "rro_base.xml").writeText(
                """
                <resources>
                    <string name="rro_unformatted" formatted="false">%d %s raw</string>
                    <string name="rro_year">Year %tY</string>
                    <string name="rro_res_prefix">res/path/text</string>
                    <string-array name="rro_items">
                        <item>A B</item>
                        <item>C</item>
                    </string-array>
                    <plurals name="rro_count">
                        <item quantity="one">item</item>
                        <item quantity="other">items</item>
                    </plurals>
                </resources>
                """.trimIndent()
            )
        }
        val mainRes = tempFolder.newFolder("main_res_dirty")
        File(mainRes, "values").apply { mkdirs() }.let {
            File(it, "accidental.xml").writeText("<resources><bool name=\"leak\">true</bool></resources>")
        }

        val overlays = tempFolder.newFolder("overlays_audit")
        createOverlayDir(
            overlays,
            "region_usa",
            """
            <resources>
                <string name="rro_unformatted" formatted="false">no placeholders at all</string>
                <string name="rro_year">Hour %tH</string>
                <string name="rro_res_prefix">res/path/text</string>
                <string-array name="rro_items">
                    <item>A</item>
                    <item>B C</item>
                </string-array>
                <plurals name="rro_count">
                    <item quantity="few">item</item>
                    <item quantity="many">items</item>
                </plurals>
            </resources>
            """.trimIndent()
        )
        val (src, tgt) = discoverTargetSpecs(overlays, baseProperties, "com.example.rro")
        val errors = verifyOverlays(baseProperties, baseRes, src, tgt, mainResDir = mainRes)

        assertTrue("Expected [Main Res Contamination], got: $errors", errors.any { it.contains("[Main Res Contamination]") })
        assertTrue("Expected [Format Specifier Mismatch] for %tY vs %tH, got: $errors", errors.any { it.contains("[Format Specifier Mismatch]") && it.contains("rro_year") })
        assertFalse("formatted=\"false\" string must not fail format parity: $errors", errors.any { it.contains("rro_unformatted") })
        assertTrue("String starting with 'res/' must still be checked for [Redundant Override]: $errors", errors.any { it.contains("[Redundant Override]") && it.contains("rro_res_prefix") })
        assertFalse("Different array item boundaries must NOT be flagged redundant: $errors", errors.any { it.contains("rro_items") })
        assertFalse("Different plural quantities must NOT be flagged redundant: $errors", errors.any { it.contains("rro_count") })

        // 4. Markdown report escapes pipe/newline and disambiguates qualified headers
        val mdOverlays = tempFolder.newFolder("overlays_md_escape")
        val usaRes = File(mdOverlays, "region_usa/res").apply { mkdirs() }
        File(usaRes, "values-ko").apply { mkdirs() }.let {
            File(it, "rro_ko.xml").writeText("<resources><string name=\"rro_year\">연도 | %tY</string></resources>")
        }
        val (mdSrc, mdTgt) = discoverTargetSpecs(mdOverlays, baseProperties, "com.example.rro")
        val mdOut = File(tempFolder.root, "audit_matrix.md")
        writeRroMatrixReport(baseProperties, baseRes, mdSrc, mdTgt, mdOut)
        val mdText = mdOut.readText()
        assertTrue("Expected disambiguated qualified header string-ko/rro_year", mdText.contains("`string-ko/rro_year`"))
        assertTrue("Expected escaped pipe character in markdown cell", mdText.contains("연도 \\| %tY"))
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
