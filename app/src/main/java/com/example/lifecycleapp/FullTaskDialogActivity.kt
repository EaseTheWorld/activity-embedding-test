package com.example.lifecycleapp

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.util.Log
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Translucent Full-Task Dialog Activity matched by `ActivityRule(alwaysExpand = true)` via
 * [ACTION_FULL_TASK_DIALOG].
 *
 * Spans the ENTIRE Task (Left List + Right Detail combined) so:
 * 1. Both List and Detail are uniformly dimmed (and List touches are blocked).
 * 2. The dialog card sits at the exact center of the entire app window (hiding Split seam from user).
 * 3. Returns its result cleanly via `setResult()` -> caller's `ActivityResultLauncher`.
 */
class FullTaskDialogActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_TITLE = "extra_title"
        const val EXTRA_MESSAGE = "extra_message"
        const val EXTRA_RESULT_CHOICE = "extra_result_choice"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
        window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        val title = intent?.getStringExtra(EXTRA_TITLE) ?: "Full-Task Modal Dialog"
        val message = intent?.getStringExtra(EXTRA_MESSAGE)
            ?: "Centered across List + Detail with unified full-screen dim (ActivityRule alwaysExpand=true)."

        Log.d("ScvhBgTest", "[FullTaskDialogActivity] onCreate (title='$title')")

        setContent {
            // Full-Task dim scrim covering both Left List (35%) and Right Detail (65%)
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(ComposeColor(0x99000000))
                    .clickable(
                        indication = null,
                        interactionSource = remember { MutableInteractionSource() }
                    ) {
                        finishWithResult(Activity.RESULT_CANCELED, "DISMISSED")
                    },
                contentAlignment = Alignment.Center
            ) {
                Surface(
                    modifier = Modifier
                        .widthIn(min = 420.dp, max = 560.dp)
                        .clickable(
                            indication = null,
                            interactionSource = remember { MutableInteractionSource() }
                        ) { /* consume click inside dialog card */ },
                    shape = RoundedCornerShape(20.dp),
                    color = ComposeColor(0xFF1F2937),
                    tonalElevation = 8.dp,
                    shadowElevation = 16.dp
                ) {
                    Column(modifier = Modifier.padding(28.dp)) {
                        Text(
                            text = title,
                            color = ComposeColor.White,
                            fontSize = 22.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        Text(
                            text = message,
                            color = ComposeColor(0xFFD1D5DB),
                            fontSize = 16.sp
                        )
                        Spacer(modifier = Modifier.height(24.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End)
                        ) {
                            OutlinedButton(
                                onClick = { finishWithResult(Activity.RESULT_CANCELED, "CANCELLED") }
                            ) {
                                Text("Cancel", color = ComposeColor.White)
                            }
                            Button(
                                onClick = { finishWithResult(Activity.RESULT_OK, "CONFIRMED") }
                            ) {
                                Text("Confirm")
                            }
                        }
                    }
                }
            }
        }
    }

    private fun finishWithResult(resultCode: Int, choice: String) {
        Log.d("ScvhBgTest", "[FullTaskDialogActivity] finishWithResult(resultCode=$resultCode, choice=$choice)")
        setResult(resultCode, Intent().putExtra(EXTRA_RESULT_CHOICE, choice))
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }
}
