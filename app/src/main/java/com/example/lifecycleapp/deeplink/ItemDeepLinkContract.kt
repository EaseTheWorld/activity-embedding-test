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
// 2. Covariant ActionDecoder & Per-ViewType Sealed Actions
// ============================================================================

/**
 * Decodes deeplink query parameters into a concrete [ItemAction].
 * Covariant (`out A`) so [Unsupported] (`ActionDecoder<Nothing>`) is valid for any Action type.
 */
fun interface ActionDecoder<out A : ItemAction> {
    fun decode(queryParams: Map<String, String>): A?

    companion object {
        /** Explicit opt-out for controllers that support scroll+highlight only (no deeplink actions). */
        val Unsupported: ActionDecoder<Nothing> = ActionDecoder { null }
    }
}

sealed interface ItemAction

sealed interface ToggleAction : ItemAction {
    data object Toggle : ToggleAction
    data class Set(val enabled: Boolean) : ToggleAction

    companion object : ActionDecoder<ToggleAction> {
        override fun decode(queryParams: Map<String, String>): ToggleAction? {
            return when (queryParams["action"]?.trim()?.lowercase()) {
                "toggle" -> Toggle
                "set" -> {
                    val raw = queryParams["value"]?.trim()?.lowercase() ?: return null
                    val enabled = when (raw) {
                        "true", "1", "on", "yes" -> true
                        "false", "0", "off", "no" -> false
                        else -> return null
                    }
                    Set(enabled)
                }
                else -> null
            }
        }
    }
}

sealed interface RadioAction<out T : DeepLinkOption> : ItemAction {
    data class Set<T : DeepLinkOption>(val value: T) : RadioAction<T>

    companion object {
        fun <T : DeepLinkOption> decoder(options: List<T>): ActionDecoder<RadioAction<T>> =
            ActionDecoder { queryParams ->
                when (queryParams["action"]?.trim()?.lowercase()) {
                    "set" -> {
                        val raw = queryParams["value"] ?: return@ActionDecoder null
                        val matched = options.firstOrNull { it.matchesDeepLinkKey(raw) }
                            ?: return@ActionDecoder null
                        Set(matched)
                    }
                    else -> null
                }
            }
    }
}

sealed interface SliderAction : ItemAction {
    data class Set(val value: Int) : SliderAction
    data class Adjust(val delta: Int) : SliderAction

    companion object : ActionDecoder<SliderAction> {
        override fun decode(queryParams: Map<String, String>): SliderAction? {
            return when (queryParams["action"]?.trim()?.lowercase()) {
                "set" -> queryParams["value"]?.trim()?.toIntOrNull()?.let { Set(it) }
                "adjust" -> queryParams["delta"]?.trim()?.toIntOrNull()?.let { Adjust(it) }
                else -> null
            }
        }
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
// 5. Open ItemController + Standard ViewType Interfaces (0-line decode in features!)
// ============================================================================

/**
 * Open (non-sealed) controller contract so any feature module can add CustomControllers
 * without touching [DeepLinkActionDispatcher].
 * - Standard controllers inherit [ToggleController]/[RadioController]/[SliderController]
 *   and get [actionDecoder] automatically (0 lines).
 * - Custom controllers must explicitly supply [actionDecoder] (or [ActionDecoder.Unsupported]),
 *   preventing accidental omission at compile time.
 */
interface ItemController<I : SettingItem, S : ItemUiState<I>, A : ItemAction> {
    val item: I
    val uiState: StateFlow<S>
    val actionDecoder: ActionDecoder<A>

    fun handleAction(action: A)
}

interface ToggleController : ItemController<ToggleItem, ToggleUiState, ToggleAction> {
    override val actionDecoder: ActionDecoder<ToggleAction> get() = ToggleAction
}

interface RadioController<T : DeepLinkOption> :
    ItemController<RadioItem<T>, RadioUiState<T>, RadioAction<T>> {
    override val actionDecoder: ActionDecoder<RadioAction<T>>
        get() = RadioAction.decoder(item.options)
}

interface SliderController : ItemController<SliderItem, SliderUiState, SliderAction> {
    override val actionDecoder: ActionDecoder<SliderAction> get() = SliderAction
}

// Concrete standard controllers — ZERO deeplink decode boilerplate!
class ToggleItemController(
    override val item: ToggleItem,
    initialChecked: Boolean = false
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
// 6. Decoupled DeepLinkActionDispatcher (0 `when`, 0 concrete deps, 0 casts!)
// ============================================================================

sealed interface DeepLinkDispatchResult {
    val itemKey: String

    data class HighlightOnly(override val itemKey: String) : DeepLinkDispatchResult
    data class Dispatched(override val itemKey: String, val action: ItemAction) : DeepLinkDispatchResult
    data class DecodeFailed(override val itemKey: String, val queryParams: Map<String, String>) : DeepLinkDispatchResult
    data class ItemNotFound(override val itemKey: String) : DeepLinkDispatchResult
}

object DeepLinkActionDispatcher {
    /**
     * Dispatches a deeplink query to ANY [ItemController] (Standard OR Custom) without
     * knowing any concrete controller types and without any unchecked casts.
     */
    fun <A : ItemAction> dispatch(
        controller: ItemController<*, *, A>,
        queryParams: Map<String, String>
    ): DeepLinkDispatchResult {
        if (!queryParams.containsKey("action")) {
            return DeepLinkDispatchResult.HighlightOnly(controller.item.key)
        }
        val action = controller.actionDecoder.decode(queryParams)
            ?: return DeepLinkDispatchResult.DecodeFailed(controller.item.key, queryParams)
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
