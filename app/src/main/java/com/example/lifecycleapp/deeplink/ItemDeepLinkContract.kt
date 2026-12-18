package com.example.lifecycleapp.deeplink

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
// 2. Type-Safe Deserialization Contracts (Solves Generic Erasure for Radio<T>)
// ============================================================================

/**
 * Decodes a raw deeplink query string into a strongly-typed domain value [T].
 * Captured at item declaration time so generic items like `RadioItem<DoorLock>`
 * retain full type information at runtime despite JVM type erasure.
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
 * Supports case-insensitive enum names plus optional short aliases (e.g. "left" -> DoorLock.LEFT1).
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
// 3. Actionable Item Models (Heterogeneous List Safe, Zero Unchecked Casts)
// ============================================================================

sealed interface DeepLinkDispatchResult {
    val itemKey: String

    data class HighlightOnly(override val itemKey: String) : DeepLinkDispatchResult
    data class Dispatched(override val itemKey: String, val action: ItemAction) : DeepLinkDispatchResult
    data class DecodeFailed(override val itemKey: String, val queryParams: Map<String, String>) : DeepLinkDispatchResult
    data class ItemNotFound(override val itemKey: String) : DeepLinkDispatchResult
}

/**
 * Base contract for any item that can be targeted by a deeplink (`myapp://deeplink/<key>?...`).
 *
 * Each item owns BOTH its [actionDecoder] and its typed [onAction] handler, so callers holding
 * a heterogeneous `List<ActionableItem<*>>` simply call [dispatchFromDeepLink] with zero casts.
 */
interface ActionableItem<A : ItemAction> {
    val key: String
    val title: String
    val subtitle: String
    val actionDecoder: DeepLinkActionDecoder<A>

    fun onAction(action: A)

    fun dispatchFromDeepLink(queryParams: Map<String, String>): DeepLinkDispatchResult {
        if (!queryParams.containsKey("action")) {
            return DeepLinkDispatchResult.HighlightOnly(key)
        }
        val action = actionDecoder.decode(queryParams)
            ?: return DeepLinkDispatchResult.DecodeFailed(key, queryParams)
        onAction(action)
        return DeepLinkDispatchResult.Dispatched(key, action)
    }
}

class ToggleItem(
    override val key: String,
    override val title: String,
    override val subtitle: String = "",
    initialValue: Boolean = false
) : ActionableItem<ToggleAction> {

    private val _checked = MutableStateFlow(initialValue)
    val checked: StateFlow<Boolean> = _checked.asStateFlow()

    override val actionDecoder: DeepLinkActionDecoder<ToggleAction> = ToggleActionDecoder

    override fun onAction(action: ToggleAction) {
        when (action) {
            ToggleAction.Toggle -> _checked.value = !_checked.value
            is ToggleAction.Set -> _checked.value = action.enabled
        }
    }
}

class RadioItem<T>(
    override val key: String,
    override val title: String,
    override val subtitle: String = "",
    val options: List<T>,
    initialValue: T,
    valueDecoder: ValueDecoder<T>,
    val labelOf: (T) -> String = { it.toString() }
) : ActionableItem<RadioAction<T>> {

    private val _selected = MutableStateFlow(initialValue)
    val selected: StateFlow<T> = _selected.asStateFlow()

    override val actionDecoder: DeepLinkActionDecoder<RadioAction<T>> = RadioActionDecoder(valueDecoder)

    override fun onAction(action: RadioAction<T>) {
        when (action) {
            is RadioAction.Set -> {
                if (action.value in options) {
                    _selected.value = action.value
                }
            }
        }
    }
}

/**
 * Convenience factory for creating a [RadioItem] backed by any [Enum] without repeating
 * `enumValues()` or manually wiring a `ValueDecoder`.
 */
inline fun <reified E : Enum<E>> enumRadioItem(
    key: String,
    title: String,
    subtitle: String = "",
    initialValue: E,
    aliases: Map<String, E> = emptyMap(),
    noinline labelOf: (E) -> String = { it.name }
): RadioItem<E> = RadioItem(
    key = key,
    title = title,
    subtitle = subtitle,
    options = enumValues<E>().toList(),
    initialValue = initialValue,
    valueDecoder = enumValueDecoder(aliases),
    labelOf = labelOf
)

class SliderItem(
    override val key: String,
    override val title: String,
    override val subtitle: String = "",
    val range: IntRange = 0..100,
    initialValue: Int = range.first
) : ActionableItem<SliderAction> {

    private val _value = MutableStateFlow(initialValue.coerceIn(range))
    val value: StateFlow<Int> = _value.asStateFlow()

    override val actionDecoder: DeepLinkActionDecoder<SliderAction> = SliderActionDecoder

    override fun onAction(action: SliderAction) {
        when (action) {
            is SliderAction.Set -> _value.value = action.value.coerceIn(range)
            is SliderAction.Adjust -> _value.value = (_value.value + action.delta).coerceIn(range)
        }
    }
}

// ============================================================================
// 4. Pure-Kotlin DeepLink URI Parser (Testable on JVM without Android Uri)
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

    /**
     * Parses URIs of the form:
     * - `myapp://deeplink/door_lock`
     * - `myapp://deeplink/door_lock?action=set&value=left`
     */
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
 * Resolves a deeplink request against a heterogeneous list of [ActionableItem]s.
 */
class ItemDeepLinkRegistry(
    val items: List<ActionableItem<*>>
) {
    private val indexByKey: Map<String, Int> = items.withIndex().associate { it.value.key to it.index }

    fun indexOf(key: String): Int = indexByKey[key] ?: -1

    fun findByKey(key: String): ActionableItem<*>? = indexByKey[key]?.let { items[it] }

    fun dispatch(request: ItemDeepLinkRequest): DeepLinkDispatchResult {
        val item = findByKey(request.itemKey)
            ?: return DeepLinkDispatchResult.ItemNotFound(request.itemKey)
        return item.dispatchFromDeepLink(request.queryParams)
    }
}
