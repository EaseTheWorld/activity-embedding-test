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

enum class DoorLock {
    LEFT1,
    RIGHT1,
    LEFT2,
    RIGHT2
}

enum class AmbientColor {
    BLUE,
    GREEN,
    ORANGE,
    RED
}

/**
 * Interactive test Activity for `myapp://deeplink/<itemKey>?action=...` deep links.
 *
 * Examples:
 * - `adb shell am start -a android.intent.action.VIEW -d "myapp://deeplink/door_lock"`
 * - `adb shell am start -a android.intent.action.VIEW -d "myapp://deeplink/door_lock?action=set&value=left"`
 * - `adb shell am start -a android.intent.action.VIEW -d "myapp://deeplink/door_lock?action=set&value=RIGHT2"`
 * - `adb shell am start -a android.intent.action.VIEW -d "myapp://deeplink/auto_lock?action=toggle"`
 * - `adb shell am start -a android.intent.action.VIEW -d "myapp://deeplink/ambient_color?action=set&value=orange"`
 * - `adb shell am start -a android.intent.action.VIEW -d "myapp://deeplink/cluster_brightness?action=set&value=85"`
 */
class DeepLinkItemTestActivity : AppCompatActivity() {

    private val registry = ItemDeepLinkRegistry(
        items = listOf(
            ToggleItem("auto_lock", "Auto Lock", "Lock doors automatically when driving", initialValue = false),
            ToggleItem("child_lock", "Child Safety Lock", "Disable rear interior door handles", initialValue = false),
            ToggleItem("unlock_on_park", "Unlock on Park", "Unlock all doors when shifted to P", initialValue = true),
            ToggleItem("auto_relock", "Auto Relock", "Relock after 30s if no door opens", initialValue = false),
            ToggleItem("walk_away_lock", "Walk-Away Lock", "Lock automatically when key leaves range", initialValue = true),
            ToggleItem("approach_unlock", "Approach Unlock", "Unlock automatically when approaching", initialValue = false),
            SliderItem("cluster_brightness", "Cluster Brightness", "Instrument display brightness (%)", range = 0..100, initialValue = 50),
            ToggleItem("welcome_sound", "Welcome Chime", "Play chime when entering vehicle", initialValue = true),
            ToggleItem("mirror_fold", "Auto Fold Mirrors", "Fold side mirrors on lock", initialValue = true),
            ToggleItem("trunk_handsfree", "Hands-Free Trunk", "Open trunk when standing behind vehicle", initialValue = false),
            // Placed below the fold so deeplinks visibly scroll down to it!
            enumRadioItem<DoorLock>(
                key = "door_lock",
                title = "Door Lock Zone (RadioItem<DoorLock>)",
                subtitle = "Aliases: left -> LEFT1, right -> RIGHT1",
                initialValue = DoorLock.RIGHT2,
                aliases = mapOf(
                    "left" to DoorLock.LEFT1,
                    "right" to DoorLock.RIGHT1
                )
            ),
            enumRadioItem<AmbientColor>(
                key = "ambient_color",
                title = "Ambient Color (RadioItem<AmbientColor>)",
                subtitle = "Second generic RadioItem<T> to prove type-safe decoding",
                initialValue = AmbientColor.BLUE
            )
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
    registry: ItemDeepLinkRegistry,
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
            // Status Banner
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF1E293B)),
                shape = RoundedCornerShape(12.dp)
            ) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Text(
                        text = "DeepLink Item & Generic Action Test",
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
                    }
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                itemsIndexed(registry.items, key = { _, item -> item.key }) { _, item ->
                    val isHighlighted = highlightedKey == item.key
                    ActionableItemCard(item = item, isHighlighted = isHighlighted)
                }
            }
        }
    }
}

@Composable
private fun ActionableItemCard(
    item: ActionableItem<*>,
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
                    Text(
                        text = "key=\"${item.key}\" • ${item.subtitle}",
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

            when (item) {
                is ToggleItem -> ToggleItemBody(item)
                is RadioItem<*> -> RadioItemBody(item)
                is SliderItem -> SliderItemBody(item)
            }
        }
    }
}

@Composable
private fun ToggleItemBody(item: ToggleItem) {
    val checked by item.checked.collectAsState()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { item.onAction(ToggleAction.Toggle) },
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = if (checked) "State: ON" else "State: OFF",
            fontWeight = FontWeight.Medium,
            color = if (checked) Color(0xFF15803D) else Color(0xFF64748B)
        )
        Switch(
            checked = checked,
            onCheckedChange = { item.onAction(ToggleAction.Set(it)) }
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun <T> RadioItemBody(item: RadioItem<T>) {
    val selected by item.selected.collectAsState()
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        item.options.forEach { option ->
            FilterChip(
                selected = (option == selected),
                onClick = { item.onAction(RadioAction.Set(option)) },
                label = { Text(item.labelOf(option)) }
            )
        }
    }
}

@Composable
private fun SliderItemBody(item: SliderItem) {
    val value by item.value.collectAsState()
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(text = "Value: $value", fontWeight = FontWeight.Medium)
        Slider(
            value = value.toFloat(),
            onValueChange = { item.onAction(SliderAction.Set(it.toInt())) },
            valueRange = item.range.first.toFloat()..item.range.last.toFloat()
        )
    }
}
