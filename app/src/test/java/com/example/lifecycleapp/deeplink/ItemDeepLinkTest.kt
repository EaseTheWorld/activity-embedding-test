package com.example.lifecycleapp.deeplink

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ItemDeepLinkTest {

    private fun createTestRegistry(): Triple<ItemDeepLinkRegistry, RadioItem<DoorLock>, ToggleItem> {
        val doorLock = enumRadioItem<DoorLock>(
            key = "door_lock",
            title = "Door Lock",
            initialValue = DoorLock.RIGHT2,
            aliases = mapOf(
                "left" to DoorLock.LEFT1,
                "right" to DoorLock.RIGHT1
            )
        )
        val autoLock = ToggleItem(
            key = "auto_lock",
            title = "Auto Lock",
            initialValue = false
        )
        val ambientColor = enumRadioItem<AmbientColor>(
            key = "ambient_color",
            title = "Ambient Color",
            initialValue = AmbientColor.BLUE
        )
        val brightness = SliderItem(
            key = "cluster_brightness",
            title = "Brightness",
            range = 0..100,
            initialValue = 50
        )
        val registry = ItemDeepLinkRegistry(listOf(autoLock, brightness, doorLock, ambientColor))
        return Triple(registry, doorLock, autoLock)
    }

    @Test
    fun parseHighlightOnlyUri() {
        val req = DeepLinkUriParser.parse("myapp://deeplink/door_lock")
        assertNotNull(req)
        assertEquals("door_lock", req!!.itemKey)
        assertFalse(req.hasAction)
        assertTrue(req.queryParams.isEmpty())
    }

    @Test
    fun parseActionUriWithQueryParams() {
        val req = DeepLinkUriParser.parse("myapp://deeplink/door_lock?action=set&value=left")
        assertNotNull(req)
        assertEquals("door_lock", req!!.itemKey)
        assertTrue(req.hasAction)
        assertEquals("set", req.queryParams["action"])
        assertEquals("left", req.queryParams["value"])
    }

    @Test
    fun parseInvalidSchemeOrHostReturnsNull() {
        assertNull(DeepLinkUriParser.parse("https://deeplink/door_lock"))
        assertNull(DeepLinkUriParser.parse("myapp://other/door_lock"))
        assertNull(DeepLinkUriParser.parse("myapp://deeplink/"))
    }

    @Test
    fun dispatchHighlightOnlyDoesNotMutateItem() {
        val (registry, doorLock, _) = createTestRegistry()
        val req = DeepLinkUriParser.parse("myapp://deeplink/door_lock")!!

        val result = registry.dispatch(req)

        assertEquals(DeepLinkDispatchResult.HighlightOnly("door_lock"), result)
        assertEquals(DoorLock.RIGHT2, doorLock.selected.value)
    }

    @Test
    fun dispatchGenericRadioItem_withAliasAndExactEnumNames() {
        val (registry, doorLock, _) = createTestRegistry()

        // Alias: "left" -> DoorLock.LEFT1
        val r1 = registry.dispatch(DeepLinkUriParser.parse("myapp://deeplink/door_lock?action=set&value=left")!!)
        assertEquals(DeepLinkDispatchResult.Dispatched("door_lock", RadioAction.Set(DoorLock.LEFT1)), r1)
        assertEquals(DoorLock.LEFT1, doorLock.selected.value)

        // Exact enum name (case-insensitive): "left2" -> DoorLock.LEFT2
        val r2 = registry.dispatch(DeepLinkUriParser.parse("myapp://deeplink/door_lock?action=set&value=left2")!!)
        assertEquals(DeepLinkDispatchResult.Dispatched("door_lock", RadioAction.Set(DoorLock.LEFT2)), r2)
        assertEquals(DoorLock.LEFT2, doorLock.selected.value)

        // Invalid enum value -> DecodeFailed, state unchanged
        val r3 = registry.dispatch(DeepLinkUriParser.parse("myapp://deeplink/door_lock?action=set&value=invalid_zone")!!)
        assertTrue(r3 is DeepLinkDispatchResult.DecodeFailed)
        assertEquals(DoorLock.LEFT2, doorLock.selected.value)
    }

    @Test
    fun dispatchDifferentGenericRadioTypeInSameHeterogeneousList() {
        val (registry, _, _) = createTestRegistry()
        val ambient = registry.findByKey("ambient_color") as RadioItem<*>

        val res = registry.dispatch(DeepLinkUriParser.parse("myapp://deeplink/ambient_color?action=set&value=orange")!!)
        assertEquals(DeepLinkDispatchResult.Dispatched("ambient_color", RadioAction.Set(AmbientColor.ORANGE)), res)
        assertEquals(AmbientColor.ORANGE, ambient.selected.value)
    }

    @Test
    fun dispatchToggleItem_toggleAndSetActions() {
        val (registry, _, autoLock) = createTestRegistry()

        // ToggleAction.Toggle (data object)
        val r1 = registry.dispatch(DeepLinkUriParser.parse("myapp://deeplink/auto_lock?action=toggle")!!)
        assertEquals(DeepLinkDispatchResult.Dispatched("auto_lock", ToggleAction.Toggle), r1)
        assertTrue(autoLock.checked.value)

        // ToggleAction.Set(false)
        val r2 = registry.dispatch(DeepLinkUriParser.parse("myapp://deeplink/auto_lock?action=set&value=off")!!)
        assertEquals(DeepLinkDispatchResult.Dispatched("auto_lock", ToggleAction.Set(false)), r2)
        assertFalse(autoLock.checked.value)
    }

    @Test
    fun dispatchSliderItem_setAndAdjustActions() {
        val (registry, _, _) = createTestRegistry()
        val slider = registry.findByKey("cluster_brightness") as SliderItem

        val r1 = registry.dispatch(DeepLinkUriParser.parse("myapp://deeplink/cluster_brightness?action=set&value=80")!!)
        assertEquals(DeepLinkDispatchResult.Dispatched("cluster_brightness", SliderAction.Set(80)), r1)
        assertEquals(80, slider.value.value)

        val r2 = registry.dispatch(DeepLinkUriParser.parse("myapp://deeplink/cluster_brightness?action=adjust&delta=-15")!!)
        assertEquals(DeepLinkDispatchResult.Dispatched("cluster_brightness", SliderAction.Adjust(-15)), r2)
        assertEquals(65, slider.value.value)
    }

    @Test
    fun dispatchUnknownKeyReturnsItemNotFound() {
        val (registry, _, _) = createTestRegistry()
        val res = registry.dispatch(DeepLinkUriParser.parse("myapp://deeplink/unknown_key?action=toggle")!!)
        assertEquals(DeepLinkDispatchResult.ItemNotFound("unknown_key"), res)
    }
}
