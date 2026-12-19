package com.example.lifecycleapp.deeplink

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.net.URLDecoder

// ============================================================================
// 1. Per-ViewType Sealed Action Hierarchy
// ============================================================================

sealed interface ItemAction

sealed interface ToggleAction : ItemAction {
    data object Toggle : ToggleAction
    data class Set(val enabled: Boolean) : ToggleAction
}

sealed interface RadioAction<out T> : ItemAction {
    data class Set<T>(val value: T) : RadioAction<T>
}

sealed interface SliderAction : ItemAction {
    data class Set(val value: Int) : SliderAction
    data class Adjust(val delta: Int) : SliderAction
}

// ============================================================================
// 2. Type-Safe DeepLink Query Deserializers (Solves Generic Erasure for Radio<T>)
// ============================================================================

/**
 * Decodes a raw deeplink query string into a strongly-typed domain value [T].
 * Captured at stateless Item declaration time (e.g. `object DoorLockRadioItem`)
 * so generic items retain full type information at runtime despite JVM type erasure.
 */
fun interface ValueDecoder<out T> {
    fun decode(raw: String): T?
}

/**
 * Decodes deeplink query parameters into a concrete [ItemAction] for a specific item view type.
 */
fun interface DeepLinkActionDecoder<out A : ItemAction> {
    fun decode(queryParams: Map<String, String>): A?
}

/**
 * Zero-boilerplate [ValueDecoder] for any Kotlin [Enum].
 * Supports case-insensitive enum names plus optional aliases (e.g. "left" -> DoorLock.LEFT1).
 */
inline fun <reified E : Enum<E>> enumValueDecoder(
    aliases: Map<String, E> = emptyMap()
): ValueDecoder<E> {
    val normalizedAliases = aliases.mapKeys { it.key.trim().lowercase() }
    val values = enumValues<E>()
    return ValueDecoder { raw ->
        val key = raw.trim().lowercase()
        normalizedAliases[key]
            ?: values.firstOrNull { it.name.equals(key, ignoreCase = true) }
    }
}

object ToggleActionDecoder : DeepLinkActionDecoder<ToggleAction> {
    override fun decode(queryParams: Map<String, String>): ToggleAction? {
        return when (queryParams["action"]?.trim()?.lowercase()) {
            "toggle" -> ToggleAction.Toggle
            "set" -> {
                val raw = queryParams["value"]?.trim()?.lowercase() ?: return null
                val enabled = when (raw) {
                    "true", "1", "on", "yes" -> true
                    "false", "0", "off", "no" -> false
                    else -> return null
                }
                ToggleAction.Set(enabled)
            }
            else -> null
        }
    }
}

class RadioActionDecoder<T>(
    private val valueDecoder: ValueDecoder<T>
) : DeepLinkActionDecoder<RadioAction<T>> {
    override fun decode(queryParams: Map<String, String>): RadioAction<T>? {
        return when (queryParams["action"]?.trim()?.lowercase()) {
            "set" -> {
                val raw = queryParams["value"] ?: return null
                val parsed = valueDecoder.decode(raw) ?: return null
                RadioAction.Set(parsed)
            }
            else -> null
        }
    }
}

object SliderActionDecoder : DeepLinkActionDecoder<SliderAction> {
    override fun decode(queryParams: Map<String, String>): SliderAction? {
        return when (queryParams["action"]?.trim()?.lowercase()) {
            "set" -> queryParams["value"]?.trim()?.toIntOrNull()?.let { SliderAction.Set(it) }
            "adjust" -> queryParams["delta"]?.trim()?.toIntOrNull()?.let { SliderAction.Adjust(it) }
            else -> null
        }
    }
}

// ============================================================================
// 3. Stateless Item Definitions (Safe to declare as singleton `object`s)
// ============================================================================

/**
 * Stateless declarative Item specification used for UI rendering and deeplink action decoding.
 * Holds ZERO mutable state.
 */
interface DeepLinkItem<out A : ItemAction> {
    val key: String
    val title: String
    val subtitle: String
    val actionDecoder: DeepLinkActionDecoder<A>
}

open class ToggleItem(
    override val key: String,
    override val title: String,
    override val subtitle: String = ""
) : DeepLinkItem<ToggleAction> {
    override val actionDecoder: DeepLinkActionDecoder<ToggleAction> = ToggleActionDecoder
}

open class RadioItem<T>(
    override val key: String,
    override val title: String,
    override val subtitle: String = "",
    val options: List<T>,
    valueDecoder: ValueDecoder<T>,
    val labelOf: (T) -> String = { it.toString() }
) : DeepLinkItem<RadioAction<T>> {
    override val actionDecoder: DeepLinkActionDecoder<RadioAction<T>> = RadioActionDecoder(valueDecoder)
}

open class SliderItem(
    override val key: String,
    override val title: String,
    override val subtitle: String = "",
    val range: IntRange = 0..100
) : DeepLinkItem<SliderAction> {
    override val actionDecoder: DeepLinkActionDecoder<SliderAction> = SliderActionDecoder
}

// ============================================================================
// 4. UiState Models (Each XXUiState wraps its stateless XXItem + current value)
// ============================================================================

sealed interface ItemUiState<out I : DeepLinkItem<*>> {
    val item: I
}

data class ToggleUiState(
    override val item: ToggleItem,
    val isChecked: Boolean
) : ItemUiState<ToggleItem>

data class RadioUiState<T>(
    override val item: RadioItem<T>,
    val selected: T
) : ItemUiState<RadioItem<T>>

data class SliderUiState(
    override val item: SliderItem,
    val value: Int
) : ItemUiState<SliderItem>

// ============================================================================
// 5. ItemController (Emits StateFlow<XXUiState> & Handles UI + DeepLink Actions)
// ============================================================================

sealed interface DeepLinkDispatchResult {
    val itemKey: String

    data class HighlightOnly(override val itemKey: String) : DeepLinkDispatchResult
    data class Dispatched(override val itemKey: String, val action: ItemAction) : DeepLinkDispatchResult
    data class DecodeFailed(override val itemKey: String, val queryParams: Map<String, String>) : DeepLinkDispatchResult
    data class ItemNotFound(override val itemKey: String) : DeepLinkDispatchResult
}

/**
 * Stateful controller for a stateless [DeepLinkItem].
 * - Exposes reactive [uiState] (`StateFlow<S>`) where `S` contains the [item] and its current state.
 * - Both UI interactions and deeplinks converge onto [handleAction].
 */
interface ItemController<I : DeepLinkItem<A>, S : ItemUiState<I>, A : ItemAction> {
    val item: I
    val uiState: StateFlow<S>

    fun handleAction(action: A)

    /**
     * Type-safe bridge for heterogeneous `List<ItemController<*, *, *>>`:
     * decodes query params via `item.actionDecoder` and invokes `handleAction(A)` with zero casts.
     */
    fun dispatchDeepLink(queryParams: Map<String, String>): DeepLinkDispatchResult {
        if (!queryParams.containsKey("action")) {
            return DeepLinkDispatchResult.HighlightOnly(item.key)
        }
        val action = item.actionDecoder.decode(queryParams)
            ?: return DeepLinkDispatchResult.DecodeFailed(item.key, queryParams)
        handleAction(action)
        return DeepLinkDispatchResult.Dispatched(item.key, action)
    }
}

class ToggleItemController(
    override val item: ToggleItem,
    initialChecked: Boolean = false
) : ItemController<ToggleItem, ToggleUiState, ToggleAction> {

    private val _uiState = MutableStateFlow(ToggleUiState(item = item, isChecked = initialChecked))
    override val uiState: StateFlow<ToggleUiState> = _uiState.asStateFlow()

    override fun handleAction(action: ToggleAction) {
        when (action) {
            ToggleAction.Toggle -> _uiState.update { it.copy(isChecked = !it.isChecked) }
            is ToggleAction.Set -> _uiState.update { it.copy(isChecked = action.enabled) }
        }
    }
}

class RadioItemController<T>(
    override val item: RadioItem<T>,
    initialSelected: T
) : ItemController<RadioItem<T>, RadioUiState<T>, RadioAction<T>> {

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
) : ItemController<SliderItem, SliderUiState, SliderAction> {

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
// 6. Pure-Kotlin DeepLink URI Parser & Controller Registry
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

/**
 * Registry mapping pre-declared Item keys to their [ItemController].
 */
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
        return controller.dispatchDeepLink(request.queryParams)
    }
}
