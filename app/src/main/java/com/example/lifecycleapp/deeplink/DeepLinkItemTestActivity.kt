package com.example.lifecycleapp.deeplink

import android.content.Intent
import android.os.Bundle
import android.util.Log
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

private const val DL_TAG = "ItemDeepLinkTest"
private const val HIGHLIGHT_DURATION_MS = 2000L
private const val ACTION_SETTLE_DELAY_MS = 350L

enum class DoorLock(
    override val deepLinkKey: String,
    override val aliases: Set<String> = emptySet()
) : DeepLinkOption {
    LEFT1("left1", aliases = setOf("left")),
    RIGHT1("right1", aliases = setOf("right")),
    LEFT2("left2"),
    RIGHT2("right2")
}

enum class AmbientColor(
    override val deepLinkKey: String
) : DeepLinkOption {
    BLUE("blue"),
    GREEN("green"),
    ORANGE("orange"),
    RED("red")
}

// ============================================================================
// Pre-declared Stateless Item Objects (Used for UI rendering & DeepLink decoding)
// ============================================================================

object AutoLockToggleItem : ToggleItem("auto_lock", "Auto Lock", "Lock doors automatically when driving")
object ChildLockToggleItem : ToggleItem("child_lock", "Child Safety Lock", "Disable rear interior door handles")
object UnlockOnParkToggleItem : ToggleItem("unlock_on_park", "Unlock on Park", "Unlock all doors when shifted to P")
object AutoRelockToggleItem : ToggleItem("auto_relock", "Auto Relock", "Relock after 30s if no door opens")
object WalkAwayLockToggleItem : ToggleItem("walk_away_lock", "Walk-Away Lock", "Lock automatically when key leaves range")
object ApproachUnlockToggleItem : ToggleItem("approach_unlock", "Approach Unlock", "Unlock automatically when approaching")
object BrightnessSliderItem : SliderItem("cluster_brightness", "Cluster Brightness", "Instrument display brightness (%)", range = 0..100)
object WelcomeSoundToggleItem : ToggleItem("welcome_sound", "Welcome Chime", "Play chime when entering vehicle")
object MirrorFoldToggleItem : ToggleItem("mirror_fold", "Auto Fold Mirrors", "Fold side mirrors on lock")
object TrunkHandsFreeToggleItem : ToggleItem("trunk_handsfree", "Hands-Free Trunk", "Open trunk when standing behind vehicle")

object DoorLockRadioItem : RadioItem<DoorLock>(
    key = "door_lock",
    title = "Door Lock Zone (RadioItem<DoorLock>)",
    subtitle = "Option keys owned by DoorLock enum (left/left1, right/right1, left2, right2)",
    options = DoorLock.entries
)

object AmbientColorRadioItem : RadioItem<AmbientColor>(
    key = "ambient_color",
    title = "Ambient Color (RadioItem<AmbientColor>)",
    subtitle = "Option keys owned by AmbientColor enum",
    options = AmbientColor.entries
)

// ============================================================================
// Custom Feature Item + Action + Controller (0 edits to DeepLinkActionDispatcher!)
// ============================================================================

object SeatMassageItem : SettingItem {
    override val key: String = "seat_massage"
    override val title: String = "Seat Massage (CustomController)"
    override val subtitle: String = "Custom actions: ?action=start&intensity=1..3 | ?action=stop"
}

data class SeatMassageUiState(
    override val item: SeatMassageItem = SeatMassageItem,
    val isRunning: Boolean = false,
    val intensity: Int = 1
) : ItemUiState<SeatMassageItem>

sealed interface SeatMassageAction : ItemAction {
    data class Start(val intensity: Int) : SeatMassageAction {
        companion object : ActionSpec<Start> {
            override val actionName: String = "start"
            override fun decode(queryParams: Map<String, String>): Start {
                val level = queryParams["intensity"]?.trim()?.toIntOrNull()?.coerceIn(1, 3) ?: 1
                return Start(level)
            }
        }
    }

    data object Stop : SeatMassageAction, ActionSpec<Stop> {
        override val actionName: String = "stop"
        override fun decode(queryParams: Map<String, String>): Stop = this
    }
}

class SeatMassageController :
    ItemController<SeatMassageItem, SeatMassageUiState, SeatMassageAction> {
    override val item: SeatMassageItem = SeatMassageItem
    private val _uiState = kotlinx.coroutines.flow.MutableStateFlow(SeatMassageUiState())
    override val uiState = _uiState
    override val supportedActions: List<ActionSpec<SeatMassageAction>> =
        listOf(SeatMassageAction.Start, SeatMassageAction.Stop)

    override fun handleAction(action: SeatMassageAction) {
        when (action) {
            is SeatMassageAction.Start -> _uiState.value = _uiState.value.copy(isRunning = true, intensity = action.intensity)
            SeatMassageAction.Stop -> _uiState.value = _uiState.value.copy(isRunning = false)
        }
    }
}

/**
 * Interactive test Activity for `myapp://deeplink/<itemKey>?action=...` deep links.
 *
 * Architecture:
 * - Stateless `object` Items (`DoorLockRadioItem`, `BrightnessSliderItem`, ...)
 * - `ItemController` emits `StateFlow<XXUiState>` wrapping `XXItem` + state
 * - Both UI interactions and DeepLinks invoke `controller.handleAction(action)`
 */
class DeepLinkItemTestActivity : AppCompatActivity() {

    private val registry = ItemControllerRegistry(
        controllers = listOf(
            ToggleItemController(AutoLockToggleItem, initialChecked = false),
            // Subset restriction demo: Child Safety Lock allows explicit `set` ONLY (blocks `toggle`)
            ToggleItemController(
                ChildLockToggleItem,
                initialChecked = false,
                supportedActions = listOf(ToggleAction.Set)
            ),
            ToggleItemController(UnlockOnParkToggleItem, initialChecked = true),
            ToggleItemController(AutoRelockToggleItem, initialChecked = false),
            ToggleItemController(WalkAwayLockToggleItem, initialChecked = true),
            ToggleItemController(ApproachUnlockToggleItem, initialChecked = false),
            SliderItemController(BrightnessSliderItem, initialValue = 50),
            ToggleItemController(WelcomeSoundToggleItem, initialChecked = true),
            ToggleItemController(MirrorFoldToggleItem, initialChecked = true),
            ToggleItemController(TrunkHandsFreeToggleItem, initialChecked = false),
            RadioItemController(DoorLockRadioItem, initialSelected = DoorLock.RIGHT2),
            RadioItemController(AmbientColorRadioItem, initialSelected = AmbientColor.BLUE),
            SeatMassageController()
        )
    )

    private val incomingRequest = mutableStateOf<ItemDeepLinkRequest?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleIncomingIntent(intent)

        setContent {
            MaterialTheme {
                DeepLinkItemTestScreen(
                    registry = registry,
                    request = incomingRequest.value,
                    onSimulateDeepLink = { uri ->
                        DeepLinkUriParser.parse(uri)?.let { parsed ->
                            incomingRequest.value = parsed
                        }
                    }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(sourceIntent: Intent?) {
        val rawUri = sourceIntent?.dataString ?: return
        val parsed = DeepLinkUriParser.parse(rawUri)
        Log.d(DL_TAG, "Received deeplink uri=$rawUri -> parsed=$parsed")
        if (parsed != null) {
            incomingRequest.value = parsed
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DeepLinkItemTestScreen(
    registry: ItemControllerRegistry,
    request: ItemDeepLinkRequest?,
    onSimulateDeepLink: (String) -> Unit
) {
    val listState = rememberLazyListState()
    var highlightedKey by remember { mutableStateOf<String?>(null) }
    var lastStatus by remember { mutableStateOf("Ready. Send myapp://deeplink/<key>?action=...") }

    LaunchedEffect(request?.timestampMs) {
        val req = request ?: return@LaunchedEffect
        val targetIndex = registry.indexOf(req.itemKey)
        if (targetIndex < 0) {
            lastStatus = "ItemNotFound: key='${req.itemKey}' (${req.rawUri})"
            Log.w(DL_TAG, lastStatus)
            return@LaunchedEffect
        }

        // 1. Scroll to target item
        listState.animateScrollToItem(targetIndex)

        // 2. Highlight for 2 seconds
        highlightedKey = req.itemKey
        Log.d(DL_TAG, "Highlight START key='${req.itemKey}' (${HIGHLIGHT_DURATION_MS}ms)")

        if (req.hasAction) {
            delay(ACTION_SETTLE_DELAY_MS)
            val result = registry.dispatch(req)
            lastStatus = "URI: ${req.rawUri}\nResult: $result"
            Log.d(DL_TAG, "Dispatched action -> $result")
            delay(HIGHLIGHT_DURATION_MS - ACTION_SETTLE_DELAY_MS)
        } else {
            lastStatus = "URI: ${req.rawUri}\nResult: HighlightOnly(itemKey=${req.itemKey})"
            delay(HIGHLIGHT_DURATION_MS)
        }

        highlightedKey = null
        Log.d(DL_TAG, "Highlight END key='${req.itemKey}'")
    }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = Color(0xFFF4F6FA)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(16.dp)
        ) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF1E293B)),
                shape = RoundedCornerShape(12.dp)
            ) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Text(
                        text = "DeepLink Stateless Item + ItemController Test",
                        color = Color.White,
                        fontWeight = FontWeight.Bold,
                        fontSize = 18.sp
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = lastStatus,
                        color = Color(0xFF93C5FD),
                        fontSize = 13.sp
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Button(onClick = { onSimulateDeepLink("myapp://deeplink/door_lock") }) {
                            Text("Scroll door_lock", fontSize = 12.sp)
                        }
                        Button(onClick = { onSimulateDeepLink("myapp://deeplink/door_lock?action=set&value=left") }) {
                            Text("door_lock=left(LEFT1)", fontSize = 12.sp)
                        }
                        Button(onClick = { onSimulateDeepLink("myapp://deeplink/auto_lock?action=toggle") }) {
                            Text("toggle auto_lock", fontSize = 12.sp)
                        }
                        Button(onClick = { onSimulateDeepLink("myapp://deeplink/ambient_color?action=set&value=orange") }) {
                            Text("ambient=orange", fontSize = 12.sp)
                        }
                        Button(onClick = { onSimulateDeepLink("myapp://deeplink/seat_massage?action=start&intensity=3") }) {
                            Text("custom massage=3", fontSize = 12.sp)
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                itemsIndexed(registry.controllers, key = { _, c -> c.item.key }) { _, controller ->
                    val isHighlighted = highlightedKey == controller.item.key
                    ItemControllerCard(controller = controller, isHighlighted = isHighlighted)
                }
            }
        }
    }
}

@Composable
private fun ItemControllerCard(
    controller: ItemController<*, *, *>,
    isHighlighted: Boolean
) {
    val bgColor by animateColorAsState(
        targetValue = if (isHighlighted) Color(0xFFFFF3CD) else Color.White,
        animationSpec = tween(durationMillis = 250),
        label = "DeepLinkHighlightBg"
    )
    val borderColor by animateColorAsState(
        targetValue = if (isHighlighted) Color(0xFFFF8F00) else Color(0xFFE2E8F0),
        animationSpec = tween(durationMillis = 250),
        label = "DeepLinkHighlightBorder"
    )

    val item = controller.item
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = bgColor),
        border = BorderStroke(if (isHighlighted) 3.dp else 1.dp, borderColor),
        elevation = CardDefaults.cardElevation(defaultElevation = if (isHighlighted) 6.dp else 1.dp)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = item.title,
                        fontWeight = FontWeight.Bold,
                        fontSize = 16.sp,
                        color = Color(0xFF0F172A)
                    )
                    val actionSummary = controller.supportedActions
                        .joinToString(", ") { it.actionName }
                        .ifEmpty { "none (highlight-only)" }
                    Text(
                        text = "key=\"${item.key}\" • actions=[$actionSummary] • ${item.subtitle}",
                        fontSize = 12.sp,
                        color = Color(0xFF64748B)
                    )
                }
                if (isHighlighted) {
                    Text(
                        text = "HIGHLIGHT 2s",
                        color = Color(0xFFE65100),
                        fontWeight = FontWeight.Bold,
                        fontSize = 12.sp,
                        modifier = Modifier
                            .background(Color(0xFFFFE0B2), RoundedCornerShape(6.dp))
                            .padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            when (controller) {
                is ToggleItemController -> ToggleControllerBody(controller)
                is RadioItemController<*> -> RadioControllerBody(controller)
                is SliderItemController -> SliderControllerBody(controller)
                is SeatMassageController -> SeatMassageControllerBody(controller)
            }
        }
    }
}

@Composable
private fun ToggleControllerBody(controller: ToggleItemController) {
    val state by controller.uiState.collectAsState()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { controller.handleAction(ToggleAction.Toggle) },
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = if (state.isChecked) "State: ON" else "State: OFF",
            fontWeight = FontWeight.Medium,
            color = if (state.isChecked) Color(0xFF15803D) else Color(0xFF64748B)
        )
        Switch(
            checked = state.isChecked,
            onCheckedChange = { controller.handleAction(ToggleAction.Set(it)) }
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun <T : DeepLinkOption> RadioControllerBody(controller: RadioItemController<T>) {
    val state by controller.uiState.collectAsState()
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        state.item.options.forEach { option ->
            FilterChip(
                selected = (option == state.selected),
                onClick = { controller.handleAction(RadioAction.Set(option)) },
                label = { Text(state.item.labelOf(option)) }
            )
        }
    }
}

@Composable
private fun SliderControllerBody(controller: SliderItemController) {
    val state by controller.uiState.collectAsState()
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(text = "Value: ${state.value}", fontWeight = FontWeight.Medium)
        Slider(
            value = state.value.toFloat(),
            onValueChange = { controller.handleAction(SliderAction.Set(it.toInt())) },
            valueRange = state.item.range.first.toFloat()..state.item.range.last.toFloat()
        )
    }
}

@Composable
private fun SeatMassageControllerBody(controller: SeatMassageController) {
    val state by controller.uiState.collectAsState()
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = if (state.isRunning) "Running (Intensity ${state.intensity})" else "Stopped",
            fontWeight = FontWeight.Medium,
            color = if (state.isRunning) Color(0xFF15803D) else Color(0xFF64748B)
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { controller.handleAction(SeatMassageAction.Start(intensity = 3)) }) {
                Text("Start Lv3", fontSize = 12.sp)
            }
            Button(onClick = { controller.handleAction(SeatMassageAction.Stop) }) {
                Text("Stop", fontSize = 12.sp)
            }
        }
    }
}
