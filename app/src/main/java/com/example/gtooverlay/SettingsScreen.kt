package com.example.gtooverlay

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// Same palette as the main screen, so Settings does not look like a different app.
private val BgTop = Color(0xFF0B3B2E)
private val BgBottom = Color(0xFF06110D)
private val Accent = Color(0xFF6EE7A8)
private val Body = Color(0xFFDDE7E1)
private val Muted = Color(0xFF9AA8A0)
private val FieldBg = Color(0xFF121A16)
private val FieldBorder = Color(0xFF2A3A32)
private val Warn = Color(0xFFFFD180)

/**
 * Settings: the Gemini API key and the capture source.
 *
 * Both are persisted in SharedPreferences and read on every use, so a change here
 * takes effect immediately and survives a restart.
 *
 * @param onSourceChanged called after the capture source is saved, so the main
 *   screen can start or stop the camera service without a restart.
 */
@Composable
fun SettingsScreen(
    onBack: () -> Unit,
    onSourceChanged: (CaptureSource) -> Unit = {}
) {
    val ctx = LocalContext.current
    var stored by remember { mutableStateOf(ApiKeyStore.read(ctx)) }
    var draft by remember { mutableStateOf(ApiKeyStore.read(ctx)) }
    var source by remember { mutableStateOf(CaptureSettings.source(ctx)) }

    Box(
        Modifier.fillMaxSize().background(
            Brush.verticalGradient(listOf(BgTop, BgBottom))
        )
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 20.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedButton(
                    onClick = onBack,
                    modifier = Modifier.heightIn(min = 48.dp),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text("Back", color = Body, fontSize = 14.sp)
                }
                Spacer(Modifier.width(12.dp))
                Text("Settings", color = Accent, fontSize = 20.sp, fontWeight = FontWeight.Bold)
            }

            Spacer(Modifier.height(22.dp))

            // ---------------------------------------------------- capture source
            Text("Capture source", color = Body, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(6.dp))
            Text(
                "Screen capture reads the table on this phone. The back camera reads a " +
                    "table shown on another device \u2014 point the rear lens at it.",
                color = Muted, fontSize = 12.sp, lineHeight = 17.sp
            )

            Spacer(Modifier.height(10.dp))

            Row(
                Modifier
                    .fillMaxWidth()
                    .background(FieldBg, RoundedCornerShape(12.dp))
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Use back camera", color = Body, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                    Text(
                        if (source == CaptureSource.BACK_CAMERA) "On \u00b7 rear lens"
                        else "Off \u00b7 screen capture",
                        color = if (source == CaptureSource.BACK_CAMERA) Accent else Muted,
                        fontSize = 12.sp
                    )
                }
                Switch(
                    checked = source == CaptureSource.BACK_CAMERA,
                    onCheckedChange = { on ->
                        val next = if (on) CaptureSource.BACK_CAMERA else CaptureSource.SCREEN
                        CaptureSettings.setSource(ctx, next)
                        source = next
                        onSourceChanged(next)
                    },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = Color(0xFF06110D),
                        checkedTrackColor = Accent,
                        uncheckedThumbColor = Muted,
                        uncheckedTrackColor = FieldBorder
                    )
                )
            }

            Spacer(Modifier.height(8.dp))
            Text(
                "The camera needs permission the first time. If it is denied, or the phone " +
                    "has no rear camera, capture falls back to the screen and says so.",
                color = Color(0xFF7E8C85), fontSize = 11.sp, lineHeight = 16.sp
            )

            Spacer(Modifier.height(26.dp))

            // ------------------------------------------------------- API key
            Text("Gemini API key", color = Body, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(6.dp))
            Text(
                "The app ships with no key. Paste your own below \u2014 it is stored on this " +
                    "device only and is never sent anywhere except Google's API.",
                color = Muted, fontSize = 12.sp, lineHeight = 17.sp
            )

            Spacer(Modifier.height(14.dp))

            OutlinedTextField(
                value = draft,
                onValueChange = { draft = it },
                modifier = Modifier.fillMaxWidth().heightIn(min = 128.dp),
                label = { Text("API key", color = Muted) },
                placeholder = { Text("AIza\u2026", color = Color(0x66FFFFFF)) },
                textStyle = LocalTextStyle.current.copy(
                    fontFamily = FontFamily.Monospace,
                    fontSize = 13.sp,
                    color = Body
                ),
                minLines = 3,
                maxLines = 6,
                shape = RoundedCornerShape(12.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedTextColor = Body,
                    unfocusedTextColor = Body,
                    focusedBorderColor = Accent,
                    unfocusedBorderColor = FieldBorder,
                    cursorColor = Accent,
                    focusedContainerColor = FieldBg,
                    unfocusedContainerColor = FieldBg,
                    focusedLabelColor = Accent,
                    unfocusedLabelColor = Muted
                )
            )

            Spacer(Modifier.height(16.dp))

            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Button(
                    onClick = {
                        ApiKeyStore.save(ctx, draft)
                        stored = ApiKeyStore.read(ctx)
                        draft = stored
                    },
                    modifier = Modifier.weight(1f).heightIn(min = 50.dp),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Accent,
                        contentColor = Color(0xFF06110D)
                    )
                ) {
                    Text("Save", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                }

                OutlinedButton(
                    onClick = {
                        ApiKeyStore.clear(ctx)
                        stored = ""
                        draft = ""
                    },
                    modifier = Modifier.weight(1f).heightIn(min = 50.dp),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text("Clear", color = Body, fontSize = 15.sp)
                }
            }

            Spacer(Modifier.height(18.dp))

            // Current state, read back from storage rather than from the draft.
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(8.dp)
                        .background(
                            if (stored.isBlank()) Color(0xFF8A6A3A) else Accent,
                            RoundedCornerShape(4.dp)
                        )
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    if (stored.isBlank()) "No key set"
                    else "Key saved (\u2026${stored.takeLast(6)})",
                    color = if (stored.isBlank()) Warn else Body,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium
                )
            }

            Spacer(Modifier.height(10.dp))
            Text(
                "Free keys: aistudio.google.com \u2192 Get API key",
                color = Muted, fontSize = 12.sp, lineHeight = 17.sp
            )

            Spacer(Modifier.height(24.dp))
            Text(
                "Without a key, capture and explain fail with \u201cAPI error 401 \u2014 no API key " +
                    "configured\u201d. The Monte Carlo math runs on-device and needs no key.",
                color = Color(0xFF7E8C85), fontSize = 11.sp, lineHeight = 16.sp
            )
        }
    }
}
