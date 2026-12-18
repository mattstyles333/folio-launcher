package com.folio.launcher.health

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.folio.launcher.ui.FolioTheme
import com.folio.launcher.ui.PrintInk
import com.folio.launcher.ui.VoidBlack

/**
 * The plain-text Health Connect rationale: what Opagent reads, that it stays on this phone except
 * for numbers and times sent to the owner's own hub and the agents he has allowed, and that it is
 * never logged or sent to telemetry. Opened by Health Connect's privacy-policy link.
 */
class HealthRationaleActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            FolioTheme {
                Column(
                    Modifier
                        .fillMaxSize()
                        .background(VoidBlack)
                        .verticalScroll(rememberScrollState())
                        .padding(24.dp),
                ) {
                    Text(
                        "Health Connect and Opagent",
                        color = PrintInk,
                        fontFamily = FontFamily.Serif,
                        fontWeight = FontWeight.Light,
                        fontSize = 28.sp,
                    )
                    Text(
                        "Opagent reads these from Health Connect on this phone: steps, active " +
                            "calories, resting heart rate, heart rate variability, sleep times and " +
                            "stage minutes, and exercise sessions (title, type and times). " +
                            "Background reading lets Opagent read them while Opagent is not on screen. " +
                            "With your permission, Finish in Gym saves a strength session with its start and end times.",
                        color = PrintInk,
                        fontSize = 16.sp,
                        modifier = Modifier.padding(top = 20.dp),
                    )
                    Text(
                        "What Opagent reads stays on this phone, except the health numbers, " +
                            "times and an exercise session's own title and type it sends to the " +
                            "owner's own hub and to agents the owner has allowed. Nothing from " +
                            "Health Connect is logged or sent to telemetry, and nothing is sent " +
                            "to anyone else or sold.",
                        color = PrintInk,
                        fontSize = 16.sp,
                        modifier = Modifier.padding(top = 16.dp),
                    )
                    Text(
                        "You can change or revoke these permissions in Health Connect at any " +
                            "time. Opagent's Settings › Health shows each grant and opens Health " +
                            "Connect's permission screen.",
                        color = PrintInk,
                        fontSize = 16.sp,
                        modifier = Modifier.padding(top = 16.dp),
                    )
                }
            }
        }
    }
}
