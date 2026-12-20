package com.example.lifecycleapp.deeplink

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ItemDeepLinkTest {

    private fun createTestRegistry(): Triple<ItemControllerRegistry, RadioItemController<DoorLock>, ToggleItemController> {
        val doorLockController = RadioItemController(DoorLockRadioItem, initialSelected = DoorLock.RIGHT2)
        val autoLockController = ToggleItemController(AutoLockToggleItem, initialChecked = false)
        val ambientController = RadioItemController(AmbientColorRadioItem, initialSelected = AmbientColor.BLUE)
        val brightnessController = SliderItemController(BrightnessSliderItem, initialValue = 50)
        val registry = ItemControllerRegistry(
            listOf(autoLockController, brightnessController, doorLockController, ambientController)
        )
        return Triple(registry, doorLockController, autoLockController)
    }

    @Test
    fun uiStateEmitsStatelessItemReferenceAndCurrentValue() {
        val (_, doorLockController, autoLockController) = createTestRegistry()

        assertSame(DoorLockRadioItem, doorLockController.uiState.value.item)
        assertEquals(DoorLock.RIGHT2, doorLockController.uiState.value.selected)

        assertSame(AutoLockToggleItem, autoLockController.uiState.value.item)
        assertFalse(autoLockController.uiState.value.isChecked)
    }

    @Test
    fun parseHighlightOnlyAndActionUris() {
        val highlightOnly = DeepLinkUriParser.parse("myapp://deeplink/door_lock")
        assertNotNull(highlightOnly)
        assertEquals("door_lock", highlightOnly!!.itemKey)
        assertFalse(highlightOnly.hasAction)

        val withAction = DeepLinkUriParser.parse("myapp://deeplink/door_lock?action=set&value=left")
        assertNotNull(withAction)
        assertEquals("door_lock", withAction!!.itemKey)
        assertTrue(withAction.hasAction)
        assertEquals("set", withAction.queryParams["action"])
        assertEquals("left", withAction.queryParams["value"])

        assertNull(DeepLinkUriParser.parse("https://deeplink/door_lock"))
        assertNull(DeepLinkUriParser.parse("myapp://deeplink/"))
    }

    @Test
    fun dispatchHighlightOnlyDoesNotMutateUiState() {
        val (registry, doorLockController, _) = createTestRegistry()
        val req = DeepLinkUriParser.parse("myapp://deeplink/door_lock")!!

        val result = registry.dispatch(req)

        assertEquals(DeepLinkDispatchResult.HighlightOnly("door_lock"), result)
        assertEquals(DoorLock.RIGHT2, doorLockController.uiState.value.selected)
    }

    @Test
    fun dispatchGenericRadioController_withAliasAndExactEnumNames() {
        val (registry, doorLockController, _) = createTestRegistry()

        // Alias: "left" -> DoorLock.LEFT1
        val r1 = registry.dispatch(DeepLinkUriParser.parse("myapp://deeplink/door_lock?action=set&value=left")!!)
        assertEquals(DeepLinkDispatchResult.Dispatched("door_lock", RadioAction.Set(DoorLock.LEFT1)), r1)
        assertEquals(DoorLock.LEFT1, doorLockController.uiState.value.selected)

        // Exact enum name (case-insensitive): "left2" -> DoorLock.LEFT2
        val r2 = registry.dispatch(DeepLinkUriParser.parse("myapp://deeplink/door_lock?action=set&value=left2")!!)
        assertEquals(DeepLinkDispatchResult.Dispatched("door_lock", RadioAction.Set(DoorLock.LEFT2)), r2)
        assertEquals(DoorLock.LEFT2, doorLockController.uiState.value.selected)

        // Invalid enum value -> InvalidParams (action "set" IS supported, param "value" is bad)
        val r3 = registry.dispatch(DeepLinkUriParser.parse("myapp://deeplink/door_lock?action=set&value=invalid_zone")!!)
        assertTrue(r3 is DeepLinkDispatchResult.InvalidParams)
        assertEquals(DoorLock.LEFT2, doorLockController.uiState.value.selected)

        // Unsupported action name -> UnsupportedAction (distinct from InvalidParams!)
        val r4 = registry.dispatch(DeepLinkUriParser.parse("myapp://deeplink/door_lock?action=toggle")!!)
        assertEquals(DeepLinkDispatchResult.UnsupportedAction("door_lock", "toggle"), r4)
    }

    @Test
    fun dispatchDifferentGenericRadioControllerInSameHeterogeneousList() {
        val (registry, _, _) = createTestRegistry()
        val ambientController = registry.findByKey("ambient_color") as RadioItemController<*>

        val res = registry.dispatch(DeepLinkUriParser.parse("myapp://deeplink/ambient_color?action=set&value=orange")!!)
        assertEquals(DeepLinkDispatchResult.Dispatched("ambient_color", RadioAction.Set(AmbientColor.ORANGE)), res)
        assertEquals(AmbientColor.ORANGE, ambientController.uiState.value.selected)
    }

    @Test
    fun dispatchToggleController_toggleAndSetActions() {
        val (registry, _, autoLockController) = createTestRegistry()

        val r1 = registry.dispatch(DeepLinkUriParser.parse("myapp://deeplink/auto_lock?action=toggle")!!)
        assertEquals(DeepLinkDispatchResult.Dispatched("auto_lock", ToggleAction.Toggle), r1)
        assertTrue(autoLockController.uiState.value.isChecked)

        val r2 = registry.dispatch(DeepLinkUriParser.parse("myapp://deeplink/auto_lock?action=set&value=off")!!)
        assertEquals(DeepLinkDispatchResult.Dispatched("auto_lock", ToggleAction.Set(false)), r2)
        assertFalse(autoLockController.uiState.value.isChecked)
    }

    @Test
    fun dispatchSliderController_setAndAdjustActions() {
        val (registry, _, _) = createTestRegistry()
        val sliderController = registry.findByKey("cluster_brightness") as SliderItemController

        val r1 = registry.dispatch(DeepLinkUriParser.parse("myapp://deeplink/cluster_brightness?action=set&value=80")!!)
        assertEquals(DeepLinkDispatchResult.Dispatched("cluster_brightness", SliderAction.Set(80)), r1)
        assertEquals(80, sliderController.uiState.value.value)

        val r2 = registry.dispatch(DeepLinkUriParser.parse("myapp://deeplink/cluster_brightness?action=adjust&delta=-15")!!)
        assertEquals(DeepLinkDispatchResult.Dispatched("cluster_brightness", SliderAction.Adjust(-15)), r2)
        assertEquals(65, sliderController.uiState.value.value)
    }

    @Test
    fun uiInteractionUsesSameHandleActionPath() {
        val (_, doorLockController, autoLockController) = createTestRegistry()

        autoLockController.handleAction(ToggleAction.Toggle)
        assertTrue(autoLockController.uiState.value.isChecked)

        doorLockController.handleAction(RadioAction.Set(DoorLock.LEFT2))
        assertEquals(DoorLock.LEFT2, doorLockController.uiState.value.selected)
    }

    @Test
    fun dispatchUnknownKeyReturnsItemNotFound() {
        val (registry, _, _) = createTestRegistry()
        val res = registry.dispatch(DeepLinkUriParser.parse("myapp://deeplink/unknown_key?action=toggle")!!)
        assertEquals(DeepLinkDispatchResult.ItemNotFound("unknown_key"), res)
    }

    @Test
    fun dispatchCustomControllerWithoutTouchingDispatcher() {
        val massageController = SeatMassageController()
        val registry = ItemControllerRegistry(listOf(massageController))

        val r1 = registry.dispatch(DeepLinkUriParser.parse("myapp://deeplink/seat_massage?action=start&intensity=3")!!)
        assertEquals(DeepLinkDispatchResult.Dispatched("seat_massage", SeatMassageAction.Start(3)), r1)
        assertTrue(massageController.uiState.value.isRunning)
        assertEquals(3, massageController.uiState.value.intensity)

        val r2 = registry.dispatch(DeepLinkUriParser.parse("myapp://deeplink/seat_massage?action=stop")!!)
        assertEquals(DeepLinkDispatchResult.Dispatched("seat_massage", SeatMassageAction.Stop), r2)
        assertFalse(massageController.uiState.value.isRunning)
    }

    @Test
    fun controllerCanRestrictToActionSubset_andIntrospectSupportedActions() {
        val childLockController = ToggleItemController(
            item = ChildLockToggleItem,
            initialChecked = false,
            supportedActions = ToggleAction.deepLinkSpecs.filter { it.actionName == "set" }
        )
        val registry = ItemControllerRegistry(listOf(childLockController))

        // Runtime introspection
        assertEquals(listOf("set"), childLockController.supportedActions.map { it.actionName })

        // `toggle` rejected as UnsupportedAction
        val r1 = registry.dispatch(DeepLinkUriParser.parse("myapp://deeplink/child_lock?action=toggle")!!)
        assertEquals(DeepLinkDispatchResult.UnsupportedAction("child_lock", "toggle"), r1)
        assertFalse(childLockController.uiState.value.isChecked)

        // Explicit `set` succeeds
        val r2 = registry.dispatch(DeepLinkUriParser.parse("myapp://deeplink/child_lock?action=set&value=true")!!)
        assertEquals(DeepLinkDispatchResult.Dispatched("child_lock", ToggleAction.Set(true)), r2)
        assertTrue(childLockController.uiState.value.isChecked)
    }

    @Test
    fun customControllerOptingOutWithEmptySupportedActions() {
        val readOnlyItem = object : SettingItem {
            override val key = "software_version"
            override val title = "Software Version"
            override val subtitle = "Read-only info"
        }
        val readOnlyController = object : ItemController<ItemUiState<SettingItem>, ItemAction> {
            override val uiState = kotlinx.coroutines.flow.MutableStateFlow(
                object : ItemUiState<SettingItem> { override val item = readOnlyItem }
            )
            override val supportedActions: List<ActionSpec<ItemAction>> = emptyList()
            override fun handleAction(action: ItemAction) = Unit
        }
        val registry = ItemControllerRegistry(listOf(readOnlyController))

        // Scroll + highlight only -> succeeds
        val r1 = registry.dispatch(DeepLinkUriParser.parse("myapp://deeplink/software_version")!!)
        assertEquals(DeepLinkDispatchResult.HighlightOnly("software_version"), r1)

        // Any action query -> UnsupportedAction
        val r2 = registry.dispatch(DeepLinkUriParser.parse("myapp://deeplink/software_version?action=set&value=1")!!)
        assertEquals(DeepLinkDispatchResult.UnsupportedAction("software_version", "set"), r2)
    }

    @Test
    fun dispatcherBlocksHiddenAndDisabledItems() {
        val disabledController = ToggleItemController(
            item = AutoLockToggleItem,
            initialChecked = false,
            isEnabled = false
        )
        val hiddenController = RadioItemController(
            item = DoorLockRadioItem,
            initialSelected = DoorLock.RIGHT2,
            isVisible = false
        )
        val registry = ItemControllerRegistry(listOf(disabledController, hiddenController))

        // Disabled item: highlight-only still allowed, action blocked as ItemDisabled
        val r1 = registry.dispatch(DeepLinkUriParser.parse("myapp://deeplink/auto_lock")!!)
        assertEquals(DeepLinkDispatchResult.HighlightOnly("auto_lock"), r1)

        val r2 = registry.dispatch(DeepLinkUriParser.parse("myapp://deeplink/auto_lock?action=toggle")!!)
        assertEquals(DeepLinkDispatchResult.ItemDisabled("auto_lock"), r2)
        assertFalse(disabledController.uiState.value.isChecked)

        // Hidden item: blocked as ItemHidden even for highlight-only
        val r3 = registry.dispatch(DeepLinkUriParser.parse("myapp://deeplink/door_lock?action=set&value=left")!!)
        assertEquals(DeepLinkDispatchResult.ItemHidden("door_lock"), r3)
        assertEquals(DoorLock.RIGHT2, hiddenController.uiState.value.selected)
    }
}
