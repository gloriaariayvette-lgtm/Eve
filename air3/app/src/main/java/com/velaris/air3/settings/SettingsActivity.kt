package com.velaris.air3.settings

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.velaris.air3.ui.theme.VelarisAir3Theme
import com.velaris.air3.ui.theme.VelarisPink
import kotlinx.coroutines.launch

/**
 * Settings screen for configuring Velaris connection.
 *
 * Fields:
 * - Velaris URL (e.g. http://100.72.225.119:8400)
 * - MiniMax API Key
 * - MiniMax Voice ID
 * - Continuous listening toggle
 */
class SettingsActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val store = SettingsStore(this)

        setContent {
            VelarisAir3Theme {
                SettingsScreen(store = store, onDone = { finish() })
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsScreen(store: SettingsStore, onDone: () -> Unit) {
    val scope = rememberCoroutineScope()
    val currentSettings by store.settings.collectAsState(initial = SettingsStore.Settings())

    var vintosUrl by remember(currentSettings) { mutableStateOf(currentSettings.vintosUrl) }
    var vintosSecret by remember(currentSettings) { mutableStateOf(currentSettings.vintosSecret) }
    var minimaxKey by remember(currentSettings) { mutableStateOf(currentSettings.minimaxApiKey) }
    var minimaxVoice by remember(currentSettings) { mutableStateOf(currentSettings.minimaxVoice) }
    var continuousListen by remember(currentSettings) { mutableStateOf(currentSettings.continuousListen) }
    var glasses by remember(currentSettings) { mutableStateOf(currentSettings.glasses) }
    var mirror by remember(currentSettings) { mutableStateOf(currentSettings.binocularMirror) }
    var callLane by remember(currentSettings) { mutableStateOf(currentSettings.callLane) }
    var eyes by remember(currentSettings) { mutableStateOf(currentSettings.eyes) }
    var eyesUrl by remember(currentSettings) { mutableStateOf(currentSettings.eyesUrl) }
    var eyesSecret by remember(currentSettings) { mutableStateOf(currentSettings.eyesSecret) }
    var eyesRecall by remember(currentSettings) { mutableStateOf(currentSettings.eyesRecall) }
    var eyesMotion by remember(currentSettings) { mutableStateOf(currentSettings.eyesMotion) }
    var voiceOut by remember(currentSettings) { mutableStateOf(currentSettings.voiceOut) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .padding(32.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            // Scrolls: the X3 Pro canvas is 640x480, too short for every field at once.
            modifier = Modifier.fillMaxWidth(0.7f).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                text = "Vintos Air3 Settings",
                style = MaterialTheme.typography.headlineSmall,
                color = VelarisPink,
            )

            Spacer(Modifier.height(8.dp))

            // Vintos house URL (Aegis over Tailscale)
            OutlinedTextField(
                value = vintosUrl,
                onValueChange = { vintosUrl = it },
                label = { Text("Vintos URL") },
                placeholder = { Text(SettingsStore.DEFAULT_URL) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                colors = velarisTextFieldColors(),
            )

            // App secret — the same X-Vintos-Secret the phone app sends
            OutlinedTextField(
                value = vintosSecret,
                onValueChange = { vintosSecret = it },
                label = { Text("Vintos app secret") },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                modifier = Modifier.fillMaxWidth(),
                colors = velarisTextFieldColors(),
            )

            // MiniMax API Key
            OutlinedTextField(
                value = minimaxKey,
                onValueChange = { minimaxKey = it },
                label = { Text("MiniMax API Key (Gemma-mode TTS, optional)") },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                modifier = Modifier.fillMaxWidth(),
                colors = velarisTextFieldColors(),
            )

            // MiniMax Voice
            OutlinedTextField(
                value = minimaxVoice,
                onValueChange = { minimaxVoice = it },
                label = { Text("MiniMax Voice ID") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                colors = velarisTextFieldColors(),
            )

            // Continuous listening toggle
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Continuous listening",
                    style = MaterialTheme.typography.bodyLarge,
                    color = Color.White,
                )
                Switch(
                    checked = continuousListen,
                    onCheckedChange = { continuousListen = it },
                    colors = SwitchDefaults.colors(checkedThumbColor = VelarisPink),
                )
            }

            // Glasses profile and two-eye mirror. Tap to cycle; "auto" follows the device.
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Glasses", style = MaterialTheme.typography.bodyLarge, color = Color.White)
                OutlinedButton(onClick = { glasses = cycle(glasses, listOf("auto", "inmo", "rayneo")) }) {
                    Text(glasses, color = Color.White)
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Two-eye mirror", style = MaterialTheme.typography.bodyLarge, color = Color.White)
                OutlinedButton(onClick = { mirror = cycle(mirror, listOf("auto", "on", "off")) }) {
                    Text(mirror, color = Color.White)
                }
            }

            // Calls: his local voice lane (default) or Grok Realtime; eyes stream during local calls.
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Call voice", style = MaterialTheme.typography.bodyLarge, color = Color.White)
                OutlinedButton(onClick = { callLane = cycle(callLane, listOf("local", "grok")) }) {
                    Text(callLane, color = Color.White)
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("His eyes in local calls", style = MaterialTheme.typography.bodyLarge, color = Color.White)
                OutlinedButton(onClick = { eyes = cycle(eyes, listOf("on", "off")) }) {
                    Text(eyes, color = Color.White)
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("His camera memory in each look", style = MaterialTheme.typography.bodyLarge, color = Color.White)
                OutlinedButton(onClick = { eyesRecall = cycle(eyesRecall, listOf("on", "off")) }) {
                    Text(eyesRecall, color = Color.White)
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Motion tokens in each look", style = MaterialTheme.typography.bodyLarge, color = Color.White)
                OutlinedButton(onClick = { eyesMotion = cycle(eyesMotion, listOf("off", "on")) }) {
                    Text(eyesMotion, color = Color.White)
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("His voice plays on", style = MaterialTheme.typography.bodyLarge, color = Color.White)
                OutlinedButton(onClick = { voiceOut = cycle(voiceOut, listOf("bluetooth", "glasses")) }) {
                    Text(voiceOut, color = Color.White)
                }
            }
            OutlinedTextField(
                value = eyesUrl,
                onValueChange = { eyesUrl = it },
                label = { Text("Eyes relay URL (the Mac running his eyes)") },
                placeholder = { Text("http://100.x.y.z:8877") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                colors = velarisTextFieldColors(),
            )
            OutlinedTextField(
                value = eyesSecret,
                onValueChange = { eyesSecret = it },
                label = { Text("Eyes relay secret") },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                modifier = Modifier.fillMaxWidth(),
                colors = velarisTextFieldColors(),
            )

            Spacer(Modifier.height(16.dp))

            // Save button
            Button(
                onClick = {
                    scope.launch {
                        store.saveAll(
                            currentSettings.copy(
                                vintosUrl = vintosUrl.trim().ifBlank { SettingsStore.DEFAULT_URL },
                                vintosSecret = vintosSecret.trim(),
                                minimaxApiKey = minimaxKey.trim(),
                                minimaxVoice = minimaxVoice.trim().ifBlank { "Wise_Woman" },
                                continuousListen = continuousListen,
                                glasses = glasses,
                                binocularMirror = mirror,
                                callLane = callLane,
                                eyes = eyes,
                                eyesUrl = eyesUrl.trim(),
                                eyesSecret = eyesSecret.trim(),
                                eyesRecall = eyesRecall,
                                eyesMotion = eyesMotion,
                                voiceOut = voiceOut,
                            )
                        )
                        onDone()
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(8.dp),
                colors = ButtonDefaults.buttonColors(containerColor = VelarisPink),
            ) {
                Text("Save", color = Color.White)
            }
        }
    }
}

@Composable
private fun velarisTextFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedBorderColor = VelarisPink,
    unfocusedBorderColor = Color(0xFF333344),
    focusedLabelColor = VelarisPink,
    unfocusedLabelColor = Color(0xFF888899),
    cursorColor = VelarisPink,
    focusedTextColor = Color.White,
    unfocusedTextColor = Color(0xFFCCCCDD),
)

/** Next value in a small fixed list, wrapping; unknown values restart at the first. */
private fun cycle(current: String, options: List<String>): String =
    options[(options.indexOf(current) + 1) % options.size]
