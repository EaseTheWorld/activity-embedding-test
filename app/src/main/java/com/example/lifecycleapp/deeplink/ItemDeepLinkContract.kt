package com.example.lifecycleapp.deeplink

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.net.URLDecoder

// ============================================================================
// 1. DeepLinkOption (Option enums own their own deeplink key directly)
// ============================================================================

interface DeepLinkOption {
    val deepLinkKey: String
    val aliases: Set<String> get() = emptySet()

    fun matchesDeepLinkKey(raw: String): Boolean {
        val normalized = raw.trim().lowercase()
        return deepLinkKey.equals(normalized, ignoreCase = true) ||
            aliases.any { it.equals(normalized, ignoreCase = true) }
    }
}

// ============================================================================
// 2. ActionSpec DSL + Pure Action Subtypes with Anonymous deepLinkSpecs
// ============================================================================

interface ActionSpec<out A : ItemAction> {
    val actionName: String
    fun decode(queryParams: Map<String, String>): A?
}

fun <A : ItemAction> actionSpec(
    name: String,
    decode: (Map<String, String>) -> A?
): ActionSpec<A> = object : ActionSpec<A> {
    override val actionName: String = name
    override fun decode(queryParams: Map<String, String>): A? = decode(queryParams)
}

private fun parseLenientBoolean(raw: String?): Boolean? = when (raw?.trim()?.lowercase()) {
    "true", "1", "on", "yes" -> true
    "false", "0", "off", "no" -> false
    else -> null
}

sealed interface ItemAction

sealed interface ToggleAction : ItemAction {
    data object Toggle : ToggleAction
    data class Set(val enabled: Boolean) : ToggleAction

    companion object {
        val deepLinkSpecs: List<ActionSpec<ToggleAction>> = listOf(
            actionSpec("toggle") { Toggle },
            actionSpec("set") { parseLenientBoolean(it["value"])?.let(::Set) }
        )
    }
}

sealed interface RadioAction<out T : DeepLinkOption> : ItemAction {
    data class Set<T : DeepLinkOption>(val value: T) : RadioAction<T>

    companion object {
        fun <T : DeepLinkOption> deepLinkSpecs(options: List<T>): List<ActionSpec<RadioAction<T>>> = listOf(
            actionSpec("set") { params ->
                val raw = params["value"] ?: return@actionSpec null
                options.firstOrNull { it.matchesDeepLinkKey(raw) }?.let(::Set)
            }
        )
    }
}

sealed interface SliderAction : ItemAction {
    data class Set(val value: Int) : SliderAction
    data class Adjust(val delta: Int) : SliderAction

    companion object {
        val deepLinkSpecs: List<ActionSpec<SliderAction>> = listOf(
            actionSpec("set") { it["value"]?.trim()?.toIntOrNull()?.let(::Set) },
            actionSpec("adjust") { it["delta"]?.trim()?.toIntOrNull()?.let(::Adjust) }
        )
    }
}

// ============================================================================
// 3. Pure Stateless Item Definitions (Zero state, zero Action generic!)
// ============================================================================

interface SettingItem {
    val key: String
    val title: String
    val subtitle: String
}

open class ToggleItem(
    override val key: String,
    override val title: String,
    override val subtitle: String = ""
) : SettingItem

open class RadioItem<T : DeepLinkOption>(
    override val key: String,
    override val title: String,
    override val subtitle: String = "",
    val options: List<T>,
    val labelOf: (T) -> String = { it.toString() }
) : SettingItem

open class SliderItem(
    override val key: String,
    override val title: String,
    override val subtitle: String = "",
    val range: IntRange = 0..100
) : SettingItem

// ============================================================================
// 4. UiState Models (Each XXUiState wraps its stateless XXItem + visibility/enabled + value)
// ============================================================================

interface ItemUiState<out I : SettingItem> {
    val item: I
    val isVisible: Boolean get() = true
    val isEnabled: Boolean get() = true
}

data class ToggleUiState(
    override val item: ToggleItem,
    val isChecked: Boolean,
    override val isVisible: Boolean = true,
    override val isEnabled: Boolean = true
) : ItemUiState<ToggleItem>

data class RadioUiState<T : DeepLinkOption>(
    override val item: RadioItem<T>,
    val selected: T,
    override val isVisible: Boolean = true,
    override val isEnabled: Boolean = true
) : ItemUiState<RadioItem<T>>

data class SliderUiState(
    override val item: SliderItem,
    val value: Int,
    override val isVisible: Boolean = true,
    override val isEnabled: Boolean = true
) : ItemUiState<SliderItem>

// ============================================================================
// 5. Open 2-Generic ItemController<S, A> + Standard ViewType Interfaces
// ============================================================================

/**
 * Slim 2-generic controller contract:
 * - `S` already carries `item: I`, so `I` is derived via `item` without a 3rd type parameter.
 * - `A` is retained so `supportedActions: List<ActionSpec<A>>` and `handleAction(action: A)`
 *   stay strictly type-coupled at compile time with exhaustive `when (action)` checks.
 */
interface ItemController<S : ItemUiState<*>, A : ItemAction> {
    val uiState: StateFlow<S>
    val item: SettingItem get() = uiState.value.item
    val supportedActions: List<ActionSpec<A>>

    fun handleAction(action: A)
}

interface ToggleController : ItemController<ToggleUiState, ToggleAction> {
    override val item: ToggleItem get() = uiState.value.item
    override val supportedActions: List<ActionSpec<ToggleAction>> get() = ToggleAction.deepLinkSpecs
}

interface RadioController<T : DeepLinkOption> : ItemController<RadioUiState<T>, RadioAction<T>> {
    override val item: RadioItem<T> get() = uiState.value.item
    override val supportedActions: List<ActionSpec<RadioAction<T>>>
        get() = RadioAction.deepLinkSpecs(item.options)
}

interface SliderController : ItemController<SliderUiState, SliderAction> {
    override val item: SliderItem get() = uiState.value.item
    override val supportedActions: List<ActionSpec<SliderAction>> get() = SliderAction.deepLinkSpecs
}

open class ToggleItemController(
    item: ToggleItem,
    initialChecked: Boolean = false,
    isVisible: Boolean = true,
    isEnabled: Boolean = true,
    override val supportedActions: List<ActionSpec<ToggleAction>> = ToggleAction.deepLinkSpecs
) : ToggleController {

    private val _uiState = MutableStateFlow(
        ToggleUiState(item = item, isChecked = initialChecked, isVisible = isVisible, isEnabled = isEnabled)
    )
    override val uiState: StateFlow<ToggleUiState> = _uiState.asStateFlow()

    override fun handleAction(action: ToggleAction) {
        when (action) {
            ToggleAction.Toggle -> _uiState.update { it.copy(isChecked = !it.isChecked) }
            is ToggleAction.Set -> _uiState.update { it.copy(isChecked = action.enabled) }
        }
    }
}

class RadioItemController<T : DeepLinkOption>(
    item: RadioItem<T>,
    initialSelected: T,
    isVisible: Boolean = true,
    isEnabled: Boolean = true
) : RadioController<T> {

    private val _uiState = MutableStateFlow(
        RadioUiState(item = item, selected = initialSelected, isVisible = isVisible, isEnabled = isEnabled)
    )
    override val uiState: StateFlow<RadioUiState<T>> = _uiState.asStateFlow()

    // Cached once instead of re-allocating on every getter access
    override val supportedActions: List<ActionSpec<RadioAction<T>>> =
        RadioAction.deepLinkSpecs(item.options)

    override fun handleAction(action: RadioAction<T>) {
        when (action) {
            is RadioAction.Set -> {
                if (action.value in item.options) {
                    _uiState.update { it.copy(selected = action.value) }
                }
            }
        }
    }
}

class SliderItemController(
    item: SliderItem,
    initialValue: Int = item.range.first,
    isVisible: Boolean = true,
    isEnabled: Boolean = true
) : SliderController {

    private val _uiState = MutableStateFlow(
        SliderUiState(
            item = item,
            value = initialValue.coerceIn(item.range),
            isVisible = isVisible,
            isEnabled = isEnabled
        )
    )
    override val uiState: StateFlow<SliderUiState> = _uiState.asStateFlow()

    override fun handleAction(action: SliderAction) {
        when (action) {
            is SliderAction.Set -> _uiState.update { it.copy(value = action.value.coerceIn(item.range)) }
            is SliderAction.Adjust -> _uiState.update { it.copy(value = (it.value + action.delta).coerceIn(item.range)) }
        }
    }
}

// ============================================================================
// 6. Decoupled DeepLinkActionDispatcher (With Visibility/Enabled Guards)
// ============================================================================

sealed interface DeepLinkDispatchResult {
    val itemKey: String

    data class HighlightOnly(override val itemKey: String) : DeepLinkDispatchResult
    data class Dispatched(override val itemKey: String, val action: ItemAction) : DeepLinkDispatchResult
    data class ItemHidden(override val itemKey: String) : DeepLinkDispatchResult
    data class ItemDisabled(override val itemKey: String) : DeepLinkDispatchResult
    data class UnsupportedAction(override val itemKey: String, val actionName: String) : DeepLinkDispatchResult
    data class InvalidParams(
        override val itemKey: String,
        val actionName: String,
        val queryParams: Map<String, String>
    ) : DeepLinkDispatchResult
    data class ItemNotFound(override val itemKey: String) : DeepLinkDispatchResult
}

object DeepLinkActionDispatcher {
    fun <A : ItemAction> dispatch(
        controller: ItemController<*, A>,
        queryParams: Map<String, String>
    ): DeepLinkDispatchResult {
        val state = controller.uiState.value
        val key = state.item.key

        if (!state.isVisible) {
            return DeepLinkDispatchResult.ItemHidden(key)
        }

        val actionName = queryParams["action"]?.trim()?.lowercase()
            ?: return DeepLinkDispatchResult.HighlightOnly(key)

        if (!state.isEnabled) {
            return DeepLinkDispatchResult.ItemDisabled(key)
        }

        val spec = controller.supportedActions
            .firstOrNull { it.actionName.equals(actionName, ignoreCase = true) }
            ?: return DeepLinkDispatchResult.UnsupportedAction(key, actionName)

        val action = spec.decode(queryParams)
            ?: return DeepLinkDispatchResult.InvalidParams(key, actionName, queryParams)

        controller.handleAction(action)
        return DeepLinkDispatchResult.Dispatched(key, action)
    }
}

// ============================================================================
// 7. Pure-Kotlin DeepLink URI Parser & Controller Registry
// ============================================================================

data class ItemDeepLinkRequest(
    val itemKey: String,
    val queryParams: Map<String, String>,
    val rawUri: String,
    val timestampMs: Long = System.currentTimeMillis()
) {
    val hasAction: Boolean get() = queryParams.containsKey("action")
}

object DeepLinkUriParser {
    const val SCHEME = "myapp"
    const val HOST = "deeplink"

    fun parse(rawUri: String): ItemDeepLinkRequest? {
        val prefix = "$SCHEME://$HOST/"
        if (!rawUri.startsWith(prefix, ignoreCase = true)) return null

        val remainder = rawUri.substring(prefix.length)
        val qIdx = remainder.indexOf('?')
        val pathPart = if (qIdx >= 0) remainder.substring(0, qIdx) else remainder
        val queryPart = if (qIdx >= 0) remainder.substring(qIdx + 1) else ""

        val itemKey = pathPart.trim('/').substringBefore('/').trim()
        if (itemKey.isEmpty()) return null

        val params = linkedMapOf<String, String>()
        if (queryPart.isNotEmpty()) {
            queryPart.split('&').forEach { pair ->
                if (pair.isBlank()) return@forEach
                val eqIdx = pair.indexOf('=')
                if (eqIdx > 0) {
                    val k = urlDecode(pair.substring(0, eqIdx)).trim()
                    val v = urlDecode(pair.substring(eqIdx + 1)).trim()
                    if (k.isNotEmpty()) params[k] = v
                } else {
                    val k = urlDecode(pair).trim()
                    if (k.isNotEmpty()) params[k] = ""
                }
            }
        }

        return ItemDeepLinkRequest(
            itemKey = itemKey,
            queryParams = params,
            rawUri = rawUri
        )
    }

    private fun urlDecode(value: String): String =
        runCatching { URLDecoder.decode(value, "UTF-8") }.getOrDefault(value)
}

class ItemControllerRegistry(
    val controllers: List<ItemController<*, *>>
) {
    private val indexByKey: Map<String, Int> =
        controllers.withIndex().associate { it.value.item.key to it.index }

    fun indexOf(key: String): Int = indexByKey[key] ?: -1

    fun findByKey(key: String): ItemController<*, *>? =
        indexByKey[key]?.let { controllers[it] }

    fun dispatch(request: ItemDeepLinkRequest): DeepLinkDispatchResult {
        val controller = findByKey(request.itemKey)
            ?: return DeepLinkDispatchResult.ItemNotFound(request.itemKey)
        return DeepLinkActionDispatcher.dispatch(controller, request.queryParams)
    }
}
