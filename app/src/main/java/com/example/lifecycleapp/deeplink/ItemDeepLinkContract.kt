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
// 2. Per-Action ActionSpec<out A> (Each individual Action owns its own parsing!)
// ============================================================================

/**
 * Self-describing deeplink specification for a single concrete [ItemAction].
 * - Eliminates big `when (actionName)` blocks.
 * - Enables per-controller action subsets (e.g. `listOf(ToggleAction.Set)` or `emptyList()`).
 * - Enables runtime introspection (`controller.supportedActions.map { it.actionName }`).
 */
interface ActionSpec<out A : ItemAction> {
    val actionName: String
    fun decode(queryParams: Map<String, String>): A?
}

sealed interface ItemAction

sealed interface ToggleAction : ItemAction {
    /** Parameter-less `data object` action is its own [ActionSpec]! */
    data object Toggle : ToggleAction, ActionSpec<Toggle> {
        override val actionName: String = "toggle"
        override fun decode(queryParams: Map<String, String>): Toggle = this
    }

    data class Set(val enabled: Boolean) : ToggleAction {
        companion object : ActionSpec<Set> {
            override val actionName: String = "set"
            override fun decode(queryParams: Map<String, String>): Set? {
                val raw = queryParams["value"]?.trim()?.lowercase() ?: return null
                val enabled = when (raw) {
                    "true", "1", "on", "yes" -> true
                    "false", "0", "off", "no" -> false
                    else -> return null
                }
                return Set(enabled)
            }
        }
    }

    companion object {
        val AllSpecs: List<ActionSpec<ToggleAction>> = listOf(Toggle, Set)
    }
}

sealed interface RadioAction<out T : DeepLinkOption> : ItemAction {
    data class Set<T : DeepLinkOption>(val value: T) : RadioAction<T>

    companion object {
        /** Factory binding generic [T] options into a typed `ActionSpec<Set<T>>`. */
        fun <T : DeepLinkOption> setSpec(options: List<T>): ActionSpec<Set<T>> =
            object : ActionSpec<Set<T>> {
                override val actionName: String = "set"
                override fun decode(queryParams: Map<String, String>): Set<T>? {
                    val raw = queryParams["value"] ?: return null
                    val matched = options.firstOrNull { it.matchesDeepLinkKey(raw) } ?: return null
                    return Set(matched)
                }
            }
    }
}

sealed interface SliderAction : ItemAction {
    data class Set(val value: Int) : SliderAction {
        companion object : ActionSpec<Set> {
            override val actionName: String = "set"
            override fun decode(queryParams: Map<String, String>): Set? =
                queryParams["value"]?.trim()?.toIntOrNull()?.let { Set(it) }
        }
    }

    data class Adjust(val delta: Int) : SliderAction {
        companion object : ActionSpec<Adjust> {
            override val actionName: String = "adjust"
            override fun decode(queryParams: Map<String, String>): Adjust? =
                queryParams["delta"]?.trim()?.toIntOrNull()?.let { Adjust(it) }
        }
    }

    companion object {
        val AllSpecs: List<ActionSpec<SliderAction>> = listOf(Set, Adjust)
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
// 4. UiState Models (Each XXUiState wraps its stateless XXItem + current value)
// ============================================================================

interface ItemUiState<out I : SettingItem> {
    val item: I
}

data class ToggleUiState(
    override val item: ToggleItem,
    val isChecked: Boolean
) : ItemUiState<ToggleItem>

data class RadioUiState<T : DeepLinkOption>(
    override val item: RadioItem<T>,
    val selected: T
) : ItemUiState<RadioItem<T>>

data class SliderUiState(
    override val item: SliderItem,
    val value: Int
) : ItemUiState<SliderItem>

// ============================================================================
// 5. Open ItemController + Standard ViewType Interfaces (supportedActions list)
// ============================================================================

interface ItemController<I : SettingItem, S : ItemUiState<I>, A : ItemAction> {
    val item: I
    val uiState: StateFlow<S>

    /**
     * Explicit list of deeplink actions supported by this controller.
     * - Standard controllers inherit defaults (`ToggleAction.AllSpecs`, etc.) -> 0 lines.
     * - Sensitive controllers can restrict to a subset (e.g. `listOf(ToggleAction.Set)`).
     * - Highlight-only controllers simply return `emptyList()`.
     */
    val supportedActions: List<ActionSpec<A>>

    fun handleAction(action: A)
}

interface ToggleController : ItemController<ToggleItem, ToggleUiState, ToggleAction> {
    override val supportedActions: List<ActionSpec<ToggleAction>> get() = ToggleAction.AllSpecs
}

interface RadioController<T : DeepLinkOption> :
    ItemController<RadioItem<T>, RadioUiState<T>, RadioAction<T>> {
    override val supportedActions: List<ActionSpec<RadioAction<T>>>
        get() = listOf(RadioAction.setSpec(item.options))
}

interface SliderController : ItemController<SliderItem, SliderUiState, SliderAction> {
    override val supportedActions: List<ActionSpec<SliderAction>> get() = SliderAction.AllSpecs
}

open class ToggleItemController(
    override val item: ToggleItem,
    initialChecked: Boolean = false,
    override val supportedActions: List<ActionSpec<ToggleAction>> = ToggleAction.AllSpecs
) : ToggleController {

    private val _uiState = MutableStateFlow(ToggleUiState(item = item, isChecked = initialChecked))
    override val uiState: StateFlow<ToggleUiState> = _uiState.asStateFlow()

    override fun handleAction(action: ToggleAction) {
        when (action) {
            ToggleAction.Toggle -> _uiState.update { it.copy(isChecked = !it.isChecked) }
            is ToggleAction.Set -> _uiState.update { it.copy(isChecked = action.enabled) }
        }
    }
}

class RadioItemController<T : DeepLinkOption>(
    override val item: RadioItem<T>,
    initialSelected: T
) : RadioController<T> {

    private val _uiState = MutableStateFlow(RadioUiState(item = item, selected = initialSelected))
    override val uiState: StateFlow<RadioUiState<T>> = _uiState.asStateFlow()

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
    override val item: SliderItem,
    initialValue: Int = item.range.first
) : SliderController {

    private val _uiState = MutableStateFlow(
        SliderUiState(item = item, value = initialValue.coerceIn(item.range))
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
// 6. Decoupled DeepLinkActionDispatcher (Distinct UnsupportedAction vs InvalidParams)
// ============================================================================

sealed interface DeepLinkDispatchResult {
    val itemKey: String

    data class HighlightOnly(override val itemKey: String) : DeepLinkDispatchResult
    data class Dispatched(override val itemKey: String, val action: ItemAction) : DeepLinkDispatchResult
    data class UnsupportedAction(override val itemKey: String, val actionName: String) : DeepLinkDispatchResult
    data class InvalidParams(
        override val itemKey: String,
        val actionName: String,
        val queryParams: Map<String, String>
    ) : DeepLinkDispatchResult
    data class ItemNotFound(override val itemKey: String) : DeepLinkDispatchResult
}

object DeepLinkActionDispatcher {
    /**
     * Iterates only over `controller.supportedActions`, decodes the matching [ActionSpec],
     * and invokes `controller.handleAction(action)` with zero concrete type dependencies or casts.
     */
    fun <A : ItemAction> dispatch(
        controller: ItemController<*, *, A>,
        queryParams: Map<String, String>
    ): DeepLinkDispatchResult {
        val actionName = queryParams["action"]?.trim()?.lowercase()
            ?: return DeepLinkDispatchResult.HighlightOnly(controller.item.key)

        val spec = controller.supportedActions
            .firstOrNull { it.actionName.equals(actionName, ignoreCase = true) }
            ?: return DeepLinkDispatchResult.UnsupportedAction(controller.item.key, actionName)

        val action = spec.decode(queryParams)
            ?: return DeepLinkDispatchResult.InvalidParams(controller.item.key, actionName, queryParams)

        controller.handleAction(action)
        return DeepLinkDispatchResult.Dispatched(controller.item.key, action)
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
    val controllers: List<ItemController<*, *, *>>
) {
    private val indexByKey: Map<String, Int> =
        controllers.withIndex().associate { it.value.item.key to it.index }

    fun indexOf(key: String): Int = indexByKey[key] ?: -1

    fun findByKey(key: String): ItemController<*, *, *>? =
        indexByKey[key]?.let { controllers[it] }

    fun dispatch(request: ItemDeepLinkRequest): DeepLinkDispatchResult {
        val controller = findByKey(request.itemKey)
            ?: return DeepLinkDispatchResult.ItemNotFound(request.itemKey)
        return DeepLinkActionDispatcher.dispatch(controller, request.queryParams)
    }
}
