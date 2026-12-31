package com.budscontrol

import android.Manifest
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Headphones
import androidx.compose.material.icons.filled.PersonOutline
import androidx.compose.material.icons.filled.Hearing
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Settings
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.whenResumed
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
class MainActivity : ComponentActivity() {
    private var status by mutableStateOf("Looking for your paired T310…")
    private var paired by mutableStateOf<List<BluetoothDevice>>(emptyList())
    private var deviceLabel by mutableStateOf("No device connected")
    private var battery by mutableStateOf("Battery: checking…")
    private var busy by mutableStateOf(false)
    private var connected by mutableStateOf(false)
    private var displayName by mutableStateOf("User")
    private var nameDialogOpen by mutableStateOf(false)
    private var detailPage by mutableStateOf("")
    private fun setFindEarbuds(scope: CoroutineScope, ringing: Boolean) {
        val c = client ?: return
        scope.launch {
            busy = true
            val result = withContext(Dispatchers.IO) {
                runCatching { c.setFindMyEarbuds(ringing) }
            }
            result.onSuccess {
                findEarbudsRinging = ringing
                findEarbudsStatus = if (ringing) {
                    "Command accepted. Listen for the locating sound."
                } else {
                    "Stop command accepted."
                }
            }.onFailure {
                reportOperationFailure(c, "Find My Earbuds failed: ${it.message}")
                findEarbudsStatus = status
            }
            busy = false
        }
    }

    private fun fitLabel(value: Int): String = when (value) {
        1 -> "Good fit"
        0 -> "Average fit"
        6 -> "Poor fit"
        else -> "Unknown ($value)"
    }

    private fun startFitTest(scope: CoroutineScope) {
        val c = client ?: return
        scope.launch {
            busy = true
            fitTestStopRequested = false
            fitTestRunning = true
            fitTestResult = null
            fitTestStatus = "Starting fit test…"
            val started = withContext(Dispatchers.IO) { runCatching { c.startFitTest() } }
            if (started.isFailure) {
                fitTestRunning = false
                val message = "Could not start test: ${started.exceptionOrNull()?.message}"
                reportOperationFailure(c, message)
                fitTestStatus = status
                busy = false
                return@launch
            }
            fitTestStatus = "Testing seal… keep both earbuds in place."
            var result: T310Controller.FitResult? = null
            for (attempt in 0 until 20) {
                delay(500)
                if (fitTestStopRequested) break
                val read = withContext(Dispatchers.IO) { runCatching { c.pollFitTest() } }
                if (read.isFailure) {
                    reportOperationFailure(c, "Fit-test polling failed: ${read.exceptionOrNull()?.message}")
                    fitTestStatus = status
                    break
                }
                result = read.getOrNull()
                if (result != null) break
            }
            val stopped = withContext(Dispatchers.IO) { runCatching { c.stopFitTest() } }
            stopped.onFailure { reportOperationFailure(c, "Could not stop fit test: ${it.message}") }
            fitTestRunning = false
            fitTestResult = result
            fitTestStatus = if (fitTestStopRequested) {
                "Fit test stopped."
            } else if (result == null) {
                "No fit-test result received. T310 may send this result only to realme Link."
            } else {
                "Fit test complete."
            }
            busy = false
        }
    }

    private fun stopFitTest(scope: CoroutineScope) {
        // The running fit-test coroutine owns the command loop and will send
        // the stop command itself after observing this request.
        fitTestStopRequested = true
        fitTestStatus = "Stopping fit test…"
    }

    private fun refreshGestures(scope: CoroutineScope) {
        scope.launch {
            val c = client ?: run { gestureStatus = "Connect earbuds first."; return@launch }
            busy = true
            gestureStatus = "Reading touch assignments…"
            val result = withContext(Dispatchers.IO) { runCatching { c.readGestureTable() } }
            result.onSuccess { gestureBindings = it; gestureStatus = "Touch assignments synced from the earbuds." }
                .onFailure { reportOperationFailure(c, "Could not read touch assignments: ${it.message}"); gestureStatus = status }
            busy = false
        }
    }

    private fun updateGesture(scope: CoroutineScope, dev: Int, act: Int, func: Int) {
        scope.launch {
            val c = client ?: run { gestureStatus = "Connect earbuds first."; return@launch }
            busy = true
            gestureStatus = "Updating touch assignment…"
            val result = withContext(Dispatchers.IO) { runCatching { c.setGestureFunction(dev, act, func) } }
            result.onSuccess { gestureBindings = it; gestureStatus = "Assignment saved and read back from the earbuds." }
                .onFailure { reportOperationFailure(c, "Touch assignment update failed: ${it.message}"); gestureStatus = status }
            busy = false
        }
    }

    private fun gestureFunctionLabel(func: Int): String = when (func) {
        0 -> "Off"; 1 -> "Play / pause"; 3 -> "Voice assistant"; 5 -> "Previous track"
        6 -> "Next track"; 11 -> "Volume up"; 12 -> "Volume down"; 17 -> "Game Mode"
        else -> "Unknown (0x%02X)".format(func)
    }

    @Composable
    private fun GesturePicker(title: String, current: Int, options: List<Int>, enabled: Boolean, onSelect: (Int) -> Unit) {
        var expanded by remember { mutableStateOf(false) }
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Box {
                OutlinedButton(onClick = { expanded = true }, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(gestureFunctionLabel(current)); Text("▾")
                    }
                }
                DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                    options.forEach { option ->
                        DropdownMenuItem(text = { Text(gestureFunctionLabel(option)) },
                            onClick = { expanded = false; if (option != current) onSelect(option) })
                    }
                }
            }
        }
    }

    private fun reportOperationFailure(c: T310Controller, message: String) {
        val connectionLost = !c.isConnected()
        if (connectionLost) {
            c.close()
            if (client === c) client = null
            connected = false
            battery = "Battery: unavailable"
            status = "$message. Bluetooth connection lost; tap Reconnect."
        } else {
            status = message
        }
    }

    private fun refreshAllSettings(scope: CoroutineScope) {
        scope.launch {
            val c = client ?: return@launch
            busy = true
            status = "Reading ANC, EQ, game mode and feature settings…"
            val reads = withContext(Dispatchers.IO) {
                Triple(
                    runCatching { c.getNoise() },
                    Pair(
                        runCatching { c.readCurrentEq() },
                        runCatching { c.readFeatureStates() }
                    ),
                    runCatching { c.readBattery() }
                )
            }
            val noise = reads.first
            val eq = reads.second.first
            val features = reads.second.second
            val batteryRead = reads.third
            noise.onSuccess { reportedNoise ->
                selectedNoise = if (reportedNoise == 0x04 || reportedNoise == 0x08 || reportedNoise == 0x10) T310Protocol.ANC else reportedNoise
                selectedAncLevel = when (reportedNoise) {
                    0x04 -> "Mild"
                    0x08 -> "Max"
                    0x10 -> "Moderate"
                    else -> selectedAncLevel
                }
            }
            eq.onSuccess { actual ->
                selectedEq = when (actual) { 103 -> 0; 101 -> 1; 104 -> 2; 102 -> 3; else -> null }
            }
            features.onSuccess { featureStates = it; spatialMode = if (it[0x1B] == true) 1 else 0 }
            batteryRead.onSuccess { battery = it }.onFailure { battery = "Battery: unavailable" }
            val failures = listOfNotNull(
                noise.exceptionOrNull()?.let { "Noise" },
                eq.exceptionOrNull()?.let { "EQ" },
                features.exceptionOrNull()?.let { "features" },
                batteryRead.exceptionOrNull()?.let { "battery" }
            )
            if (!c.isConnected()) {
                if (client === c) client = null
                connected = false
                battery = "Battery: unavailable"
                status = "Bluetooth session ended while syncing. Tap Reconnect."
            } else {
                status = if (failures.isEmpty()) "Connected • Earbud settings synced"
                    else "Connected • Some settings unavailable: " + failures.joinToString(", ")
            }
            busy = false
        }
    }

    private var selectedNoise by mutableStateOf<Int?>(null)
    private var selectedEq by mutableStateOf<Int?>(null)
    private var spatialMode by mutableStateOf<Int?>(null)
    private var selectedAncLevel by mutableStateOf("Not synced")
    private var ancSheetOpen by mutableStateOf(false)
    private var featureStates by mutableStateOf<Map<Int, Boolean>>(emptyMap())
    private var dualDevices by mutableStateOf<List<T310Controller.LinkedDevice>>(emptyList())
    private var findEarbudsRinging by mutableStateOf(false)
    private var findEarbudsStatus by mutableStateOf("Use this to make the earbuds play a locating sound.")
    private var fitTestRunning by mutableStateOf(false)
    private var fitTestStopRequested = false
    private var fitTestStatus by mutableStateOf("Wear both earbuds securely, then start the test.")
    private var fitTestResult by mutableStateOf<T310Controller.FitResult?>(null)
    private var gestureBindings by mutableStateOf<List<T310Controller.GestureBinding>>(emptyList())
    private var gestureStatus by mutableStateOf("Read the current touch assignments from the earbuds.")

    private var client: T310Controller? = null
    private var autoConnectPending = false

    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it) connectPairedDevice() else status = "Bluetooth permission required."
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        displayName = getPreferences(MODE_PRIVATE).getString("display_name", "User") ?: "User"
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(
                primary = Color(0xFF2196F3),
                background = Color(0xFF000000),
                surface = Color(0xFF101010),
                surfaceVariant = Color(0xFF191919),
                onBackground = Color(0xFFFFFFFF),
                onSurface = Color(0xFFFFFFFF),
                onSurfaceVariant = Color(0xFFBDBDBD)
            )) {
                val scope = rememberCoroutineScope()
                Surface(Modifier.fillMaxSize(), color = Color(0xFF000000)) {
                    Column(
                        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(18.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Column {
                                Text("Welcome, $displayName", style = MaterialTheme.typography.headlineMedium)
                                Text("BudsControl • realme Buds T310", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            IconButton(onClick = { detailPage = "settings" }) { Icon(Icons.Default.Settings, contentDescription = "Settings") }
                        }
                        ElevatedCard(Modifier.fillMaxWidth(), colors = CardDefaults.elevatedCardColors(containerColor = Color(0xFF101010))) {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(deviceLabel, style = MaterialTheme.typography.titleLarge)
                                Text(status, style = MaterialTheme.typography.bodyMedium)
                                Text(battery, style = MaterialTheme.typography.titleMedium)
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OutlinedButton(onClick = { connectPairedDevice(scope, forceNewSocket = true) }, enabled = !busy) { Text("Reconnect") }
                                    OutlinedButton(onClick = { readBattery(scope) }, enabled = connected) { Text("Refresh battery") }
                                }
                            }
                        }

                        FeatureCard("Noise control", "Choose your listening mode") {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                NoiseModeTile("Noise cancellation", Icons.Default.Headphones, selectedNoise == T310Protocol.ANC, connected && !busy, Modifier.weight(1f)) { if (selectedNoise != T310Protocol.ANC) applyNoiseMode(scope, T310Protocol.ANC) }
                                NoiseModeTile("Off", Icons.Default.PersonOutline, selectedNoise == T310Protocol.NORMAL, connected && !busy, Modifier.weight(1f)) { if (selectedNoise != T310Protocol.NORMAL) applyNoiseMode(scope, T310Protocol.NORMAL) }
                                NoiseModeTile("Transparency", Icons.Default.Hearing, selectedNoise == T310Protocol.TRANSPARENCY, connected && !busy, Modifier.weight(1f)) { if (selectedNoise != T310Protocol.TRANSPARENCY) applyNoiseMode(scope, T310Protocol.TRANSPARENCY) }
                            }
                            AnimatedVisibility(visible = selectedNoise == T310Protocol.ANC, enter = fadeIn() + expandVertically(), exit = fadeOut() + shrinkVertically()) {
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    HorizontalDivider()
                                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                        Column(Modifier.weight(1f)) { Text("Noise cancellation", style = MaterialTheme.typography.titleMedium); Text(selectedAncLevel, color = MaterialTheme.colorScheme.primary) }
                                        TextButton(onClick = { ancSheetOpen = true }, enabled = connected && !busy) { Icon(Icons.Default.Tune, contentDescription = null); Spacer(Modifier.width(6.dp)); Text("Change") }
                                    }
                                    FeatureSwitchRow("Wind noise reduction", featureStates[0x1A] == true, connected && !busy) { toggleTransparencyFeature(scope, 0x1A, it, "Wind noise reduction") }
                                }
                            }
                            AnimatedVisibility(visible = selectedNoise == T310Protocol.TRANSPARENCY, enter = fadeIn() + expandVertically(), exit = fadeOut() + shrinkVertically()) {
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { HorizontalDivider(); Text("Transparency settings", style = MaterialTheme.typography.titleMedium); FeatureSwitchRow("Enhance voices", featureStates[0x09] == true, connected && !busy) { toggleTransparencyFeature(scope, 0x09, it, "Enhance voices") }
                                    FeatureSwitchRow("Wind noise reduction", featureStates[0x1A] == true, connected && !busy) { toggleTransparencyFeature(scope, 0x1A, it, "Wind noise reduction") }
                                }
                            }
                        }
                        FeatureCard("Sound effects", "Open a feature to view its controls") {
                            FeatureNavRow("EQ presets", "Choose an equalizer profile", selectedEq?.let { listOf("Nature Balance", "Bass Boost", "Clear Vocals", "Clear Bass").getOrNull(it) } ?: "Not synced") { detailPage = "eq" }
                            FeatureSwitchRow("Dynamic Audio", featureStates[0x1D] == true, connected && !busy) { toggleTransparencyFeature(scope, 0x1D, it, "Dynamic Audio") }
                            FeatureNavRow("Spatial Audio", "Fixed 3D sound from the earbuds", if (spatialMode == 1) "On" else if (spatialMode == 0) "Off" else "Not synced") { detailPage = "spatial" }
                        }

                        FeatureCard("More features", "Tap to open feature details") {
                            FeatureSwitchRow("Game Mode", featureStates[0x06] == true, connected && !busy) { toggleTransparencyFeature(scope, 0x06, it, "Game Mode") }
                            FeatureNavRow("Dual Device", "Manage two connected source devices", if (featureStates[0x11] == true) "On" else "Off") { detailPage = "dual" }
                            FeatureNavRow("Earbud fit test", "Check left and right ear-tip seal", "Open") { detailPage = "fit" }
                            FeatureNavRow("Find My Earbuds", "Play a locating sound from the earbuds", "Open") { detailPage = "find" }
                            FeatureNavRow("Button settings", "Customize double-tap and triple-tap actions", "Open") { detailPage = "gestures"; refreshGestures(scope) }
                        }

                        Text(
                            "MindFlow Mode is intentionally excluded. Features marked pending are not presented as working controls until their T310 commands are implemented and verified.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            "Community alpha • Close realme Link before connecting.",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                if (detailPage.isNotEmpty()) {
                    Dialog(
                        onDismissRequest = { detailPage = "" },
                        properties = DialogProperties(usePlatformDefaultWidth = false)
                    ) {
                        Surface(Modifier.fillMaxSize(), color = Color(0xFF080808), contentColor = Color.White) {
                            Column(
                                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
                                verticalArrangement = Arrangement.spacedBy(18.dp)
                            ) {
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                    IconButton(onClick = { detailPage = "" }) { Text("‹", style = MaterialTheme.typography.headlineLarge) }
                                    Text(
                                        when (detailPage) {
                                            "eq" -> "EQ presets"
                                            "game" -> "Game Mode"
                                            "spatial" -> "Spatial Audio"
                                            "dual" -> "Dual Device"
                                            "gestures" -> "Button settings"
                                            "settings" -> "Settings"
                                            else -> "Feature information"
                                        },
                                        style = MaterialTheme.typography.headlineSmall
                                    )
                                }
                                when (detailPage) {
                                    "eq" -> {
                                        Text("Choose the sound profile you prefer. The selected preset is sent to the earbuds and read back for verification.")
                                        listOf("Nature Balance", "Bass Boost", "Clear Vocals", "Clear Bass").forEachIndexed { i, label ->
                                            OutlinedButton(onClick = { applyEq(scope, i, label) }, enabled = connected && !busy, modifier = Modifier.fillMaxWidth()) {
                                                Text(if (selectedEq == i) "✓ $label" else label)
                                            }
                                        }
                                    }
                                    "game" -> {
                                        Text("Game Mode reduces audio latency for gaming. The earbuds' reported state is read back after the change.")
                                        FeatureSwitchRow("Game Mode", featureStates[0x06] == true, connected && !busy) { toggleTransparencyFeature(scope, 0x06, it, "Game Mode") }
                                    }
                                    "spatial" -> {
                                        Text("Fixed 3D audio is rendered by the earbuds. This control uses the T310 feature switch and checks the mode reported back by the earbuds.")
                                        FeatureSwitchRow("Spatial Audio", spatialMode == 1, connected && !busy) { setSpatialAudio(scope, it) }
                                        Text(if (spatialMode == null) "Current mode has not been read yet." else if (spatialMode == 1) "Earbuds report: Fixed 3D audio ON" else "Earbuds report: OFF", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                                    }
                                    "find" -> {
                                        Text("Make your realme Buds T310 play a sound so you can locate them nearby.")
                                        Text("Keep Bluetooth connected. The locating sound is played by the earbuds; this is not a map or last-known-location tracker.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        ElevatedCard(Modifier.fillMaxWidth()) {
                                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                                Text(if (findEarbudsRinging) "Locating sound is ON" else "Locating sound is OFF", style = MaterialTheme.typography.titleMedium)
                                                Text(findEarbudsStatus, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                            }
                                        }
                                        Button(
                                            onClick = { setFindEarbuds(scope, true) },
                                            enabled = connected && !busy && !findEarbudsRinging,
                                            modifier = Modifier.fillMaxWidth()
                                        ) { Text("Ring my earbuds") }
                                        OutlinedButton(
                                            onClick = { setFindEarbuds(scope, false) },
                                            enabled = connected && !busy && findEarbudsRinging,
                                            modifier = Modifier.fillMaxWidth()
                                        ) { Text("Stop sound") }
                                        Text("The protocol command controls both earbuds together. If one earbud is inside the closed case or out of Bluetooth range, it may not make a sound.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                    "fit" -> {
                                        Text("The earbuds play their own fit-check tone. Keep both earbuds in your ears and stay still while the test runs.")
                                        Text("Results are reported separately for the left and right earbuds.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        if (fitTestRunning) {
                                            LinearProgressIndicator(Modifier.fillMaxWidth())
                                            Text(fitTestStatus)
                                            OutlinedButton(
                                                onClick = { stopFitTest(scope) },
                                                enabled = connected,
                                                modifier = Modifier.fillMaxWidth()
                                            ) { Text("Stop test") }
                                        } else {
                                            fitTestResult?.let { result ->
                                                val left = fitLabel(result.left)
                                                val right = fitLabel(result.right)
                                                ElevatedCard(Modifier.fillMaxWidth()) {
                                                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                                        Text("Left earbud: $left", style = MaterialTheme.typography.titleMedium)
                                                        Text("Right earbud: $right", style = MaterialTheme.typography.titleMedium)
                                                        Text(if (result.left == 1 && result.right == 1) "Both earbuds have a good seal." else "Try adjusting the earbuds or changing the ear-tip size, then test again.")
                                                    }
                                                }
                                            }
                                            Text(fitTestStatus, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                            Button(
                                                onClick = { startFitTest(scope) },
                                                enabled = connected && !busy,
                                                modifier = Modifier.fillMaxWidth()
                                            ) { Text(if (fitTestResult == null) "Start fit test" else "Test again") }
                                        }
                                        Text("Note: T310 fit-test results may be delivered only through the realme Link notification channel. If no result arrives here, the app will report a timeout rather than inventing a pass/fail result.", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                                    }
                                    "gestures" -> {
                                        Text("Customize the left and right earbuds separately. Each change writes the existing gesture table, then reads it back.")
                                        Text(gestureStatus, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        OutlinedButton(onClick = { refreshGestures(scope) }, enabled = connected && !busy, modifier = Modifier.fillMaxWidth()) { Text("Refresh touch assignments") }
                                        val doubleOptions = listOf(0, 1, 3, 6)
                                        val tripleOptions = listOf(0, 3, 5, 6, 11, 12, 17)
                                        listOf(1 to "Left earbud", 2 to "Right earbud").forEach { (dev, side) ->
                                            ElevatedCard(Modifier.fillMaxWidth()) {
                                                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                                    Text(side, style = MaterialTheme.typography.titleLarge)
                                                    val double = gestureBindings.firstOrNull { it.dev == dev && it.button == 1 && it.act == 2 }?.func ?: 0
                                                    val triple = gestureBindings.firstOrNull { it.dev == dev && it.button == 1 && it.act == 3 }?.func ?: 0
                                                    GesturePicker("Double tap", double, doubleOptions, connected && !busy) { updateGesture(scope, dev, 2, it) }
                                                    GesturePicker("Triple tap", triple, tripleOptions, connected && !busy) { updateGesture(scope, dev, 3, it) }
                                                }
                                            }
                                        }
                                        ElevatedCard(Modifier.fillMaxWidth()) {
                                            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                                Text("Press and hold", style = MaterialTheme.typography.titleMedium)
                                                Text("T310's long-press noise-control cycle is kept unchanged. Only documented customizable gestures are exposed here.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                                            }
                                        }
                                    }
                                    "dual" -> {
                                        Text("Connect two source devices to the earbuds. Device actions below use the T310 device manager protocol.")
                                        FeatureSwitchRow("Dual Device", featureStates[0x11] == true, connected && !busy) { setDualDevice(scope, it) }
                                        OutlinedButton(onClick = { refreshDualDevices(scope) }, enabled = connected && !busy, modifier = Modifier.fillMaxWidth()) { Text("Refresh device list") }
                                        if (dualDevices.isEmpty()) Text("No paired-device entries received yet.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        dualDevices.forEach { item ->
                                            ElevatedCard(Modifier.fillMaxWidth()) {
                                                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                                    Text(item.name, style = MaterialTheme.typography.titleMedium)
                                                    Text(item.mac + if (item.connected) " • Connected" else " • Not connected", style = MaterialTheme.typography.bodySmall)
                                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                        OutlinedButton(onClick = { deviceAction(scope, item.mac, if (item.connected) 0 else 1) }, enabled = connected && !busy) { Text(if (item.connected) "Disconnect" else "Connect") }
                                                        TextButton(onClick = { deviceAction(scope, item.mac, 2) }, enabled = connected && !busy) { Text("Forget") }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                    "settings" -> {
                                        Text("Personalize the name shown on the home screen.")
                                        OutlinedButton(onClick = { nameDialogOpen = true }, modifier = Modifier.fillMaxWidth()) { Text("Edit display name • $displayName") }
                                        HorizontalDivider()
                                        Text("About BudsControl", style = MaterialTheme.typography.titleLarge)
                                        Text("Version 0.1.0 • Community alpha")
                                        Text("An independent companion app project for realme Buds T310. Not affiliated with or endorsed by realme.")
                                        Text("Developer: Shailesh")
                                        Text("Experimental controls require testing with physical earbuds.")
                                    }
                                }
                                Spacer(Modifier.height(24.dp))
                            }
                        }
                    }
                }
                if (nameDialogOpen) {
                    var editedName by remember { mutableStateOf(displayName) }
                    AlertDialog(
                        onDismissRequest = { nameDialogOpen = false },
                        title = { Text("Display name") },
                        text = { OutlinedTextField(value = editedName, onValueChange = { editedName = it.take(24) }, singleLine = true, label = { Text("Your name") }) },
                        confirmButton = {
                            TextButton(onClick = {
                                val clean = editedName.trim().ifBlank { "User" }
                                displayName = clean
                                getPreferences(MODE_PRIVATE).edit().putString("display_name", clean).apply()
                                nameDialogOpen = false
                            }) { Text("Save") }
                        },
                        dismissButton = { TextButton(onClick = { nameDialogOpen = false }) { Text("Cancel") } }
                    )
                }
                if (ancSheetOpen) {
                    ModalBottomSheet(onDismissRequest = { ancSheetOpen = false }, containerColor = Color(0xFF171717)) {
                        Column(Modifier.fillMaxWidth().padding(horizontal = 22.dp).padding(bottom = 28.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("Noise cancellation", style = MaterialTheme.typography.titleLarge)
                            Text("Choose the strength that suits your surroundings.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            listOf("Max" to "Best for very noisy places, such as trains and aircraft.", "Moderate" to "Best for streets, malls and everyday noise.", "Mild" to "Best for quieter places, such as home and office.").forEach { (level, description) ->
                                Surface(onClick = { ancSheetOpen = false; applyAncLevel(scope, level) }, enabled = connected && !busy, color = if (selectedAncLevel == level) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.32f) else Color.Transparent, shape = MaterialTheme.shapes.large) {
                                    Row(Modifier.fillMaxWidth().padding(vertical = 16.dp, horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                                        Column(Modifier.weight(1f)) { Text(level, style = MaterialTheme.typography.titleMedium); Text(description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                                        RadioButton(selected = selectedAncLevel == level, onClick = null)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        // Wait until the Activity is RESUMED before launching the permission
        // contract. Posting to decorView alone does not guarantee lifecycle state.
        lifecycleScope.launch {
            lifecycle.whenResumed {
                askPermission()
            }
        }
    }

    @Composable
    private fun NoiseModeTile(label: String, icon: ImageVector, selected: Boolean, enabled: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
        Surface(onClick = onClick, enabled = enabled, modifier = modifier.height(104.dp), shape = MaterialTheme.shapes.large, color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant, contentColor = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant) {
            Column(Modifier.fillMaxSize().padding(4.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                Icon(icon, contentDescription = null, modifier = Modifier.size(27.dp))
                Spacer(Modifier.height(8.dp))
                Text(label, style = MaterialTheme.typography.labelSmall, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
            }
        }
    }

    private fun setSpatialAudio(scope: CoroutineScope, enabled: Boolean) {
        scope.launch {
            val c = client ?: run { status = "Connect earbuds first."; return@launch }
            busy = true
            status = "Updating Spatial Audio…"
            val result = withContext(Dispatchers.IO) { runCatching { c.setSpatialAudio(enabled) } }
            result.onSuccess {
                spatialMode = it
                status = "Earbuds confirmed Spatial Audio " + if (enabled) "ON" else "OFF"
            }.onFailure {
                // T310Controller closes its RFCOMM socket after a failed command.
                // Clear the stale client too, otherwise Reconnect only tries to reuse it.
                c.close()
                if (client === c) client = null
                connected = false
                battery = "Battery: unavailable"
                status = "Spatial Audio update failed: ${it.message}. Reconnect to continue."
            }
            busy = false
        }
    }

    private fun setDualDevice(scope: CoroutineScope, enabled: Boolean) {
        scope.launch {
            val c = client ?: return@launch
            busy = true
            status = "Updating Dual Device…"
            val result = withContext(Dispatchers.IO) { runCatching { val states = c.setDualDevice(enabled); states to c.readLinkedDevices() } }
            result.onSuccess { featureStates = it.first; dualDevices = it.second; status = "Dual Device " + if (enabled) "enabled" else "disabled" }
                .onFailure { reportOperationFailure(c, "Dual Device update failed: " + it.message) }
            busy = false
        }
    }

    private fun refreshDualDevices(scope: CoroutineScope) {
        scope.launch {
            val c = client ?: return@launch
            busy = true
            val result = withContext(Dispatchers.IO) { runCatching { c.readLinkedDevices() } }
            result.onSuccess { dualDevices = it; status = "Device list refreshed" }
                .onFailure { reportOperationFailure(c, "Device list failed: " + it.message) }
            busy = false
        }
    }

    private fun deviceAction(scope: CoroutineScope, mac: String, action: Int) {
        scope.launch {
            val c = client ?: return@launch
            busy = true
            status = when (action) { 0 -> "Disconnecting device…"; 1 -> "Connecting device…"; else -> "Forgetting device…" }
            val result = withContext(Dispatchers.IO) { runCatching { c.actOnLinkedDevice(mac, action) } }
            result.onSuccess { dualDevices = it; status = "Device list updated" }
                .onFailure { reportOperationFailure(c, "Device action failed: " + it.message) }
            busy = false
        }
    }

    private fun applyAncLevel(scope: CoroutineScope, level: String) {
        scope.launch {
            val c = client ?: return@launch
            busy = true
            status = "Changing ANC strength…"
            val result = withContext(Dispatchers.IO) { runCatching { c.setAncLevel(level) } }
            result.onSuccess { selectedAncLevel = it; status = "ANC strength set to " + it }
                .onFailure { reportOperationFailure(c, "ANC strength change failed: " + it.message) }
            busy = false
        }
    }
    @Composable
    private fun FeatureCard(title: String, subtitle: String, content: @Composable ColumnScope.() -> Unit) {
        ElevatedCard(Modifier.fillMaxWidth(), colors = CardDefaults.elevatedCardColors(containerColor = Color(0xFF101010))) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(title, style = MaterialTheme.typography.titleLarge)
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                content()
            }
        }
    }


    @Composable
    private fun FeatureNavRow(title: String, subtitle: String, value: String, onClick: () -> Unit) {
        Surface(onClick = onClick, modifier = Modifier.fillMaxWidth(), color = Color(0xFF191919), shape = MaterialTheme.shapes.large) {
            Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(title, style = MaterialTheme.typography.bodyLarge)
                    Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Column(horizontalAlignment = Alignment.End) {
                    Text(value, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                    Text("›", style = MaterialTheme.typography.titleLarge)
                }
            }
        }
    }

    @Composable
    private fun FeatureStatusRow(title: String, detail: String) {
        Column(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }

    private fun applyNoiseMode(scope: CoroutineScope, mode: Int) {
        scope.launch {
            val c = client ?: return@launch
            busy = true
            status = "Changing noise control…"
            val result = withContext(Dispatchers.IO) { runCatching { c.setNoise(mode) } }
            result.onSuccess {
                selectedNoise = mode
                if (mode == T310Protocol.ANC) selectedAncLevel = "Max"
                status = "Earbuds confirmed: " + it
                if (mode == T310Protocol.TRANSPARENCY) {
                    val read = withContext(Dispatchers.IO) { runCatching { c.readFeatureStates() } }
                    read.onSuccess { featureStates = it }
                        .onFailure { reportOperationFailure(c, "Transparency selected; option read failed: " + it.message) }
                }
            }.onFailure { reportOperationFailure(c, "Noise-control change failed: " + it.message) }
            busy = false
        }
    }

    private fun applyEq(scope: CoroutineScope, id: Int, label: String) {
        scope.launch {
            val c = client ?: return@launch
            busy = true
            val result = withContext(Dispatchers.IO) { runCatching { c.setEq(id); c.readCurrentEq() } }
            result.onSuccess { selectedEq = id; status = label + " selected and verified" }
                .onFailure { reportOperationFailure(c, "EQ change failed: " + it.message) }
            busy = false
        }
    }

    private fun toggleTransparencyFeature(scope: CoroutineScope, id: Int, enabled: Boolean, label: String) {
        scope.launch {
            val c = client ?: return@launch
            busy = true
            val result = withContext(Dispatchers.IO) { runCatching { c.setFeature(id, enabled) } }
            result.onSuccess { featureStates = it; status = label + if (enabled) " enabled" else " disabled" }
                .onFailure { reportOperationFailure(c, label + " update failed: " + it.message) }
            busy = false
        }
    }

    @Composable
    private fun FeatureSwitchRow(title: String, checked: Boolean, enabled: Boolean, onCheckedChange: (Boolean) -> Unit) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            color = Color(0xFF191919),
            shape = MaterialTheme.shapes.large
        ) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(title, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                Switch(checked = checked, onCheckedChange = onCheckedChange, enabled = enabled)
            }
        }
    }

    private fun send(scope: CoroutineScope, label: String, action: T310Controller.() -> Unit) {
        scope.launch {
            val c = client ?: run { status = "Connect earbuds first."; return@launch }
            busy = true
            status = "Sending $label…"
            val result = withContext(Dispatchers.IO) { runCatching { c.action() } }
            result.onSuccess {
                status = "$label command acknowledged"
            }.onFailure {
                reportOperationFailure(c, "Command $label failed: ${it.message}")
            }
            busy = false
        }
    }

    private fun readBattery(scope: CoroutineScope) {
        scope.launch {
            val c = client ?: return@launch
            busy = true
            battery = "Battery: refreshing…"
            val result = withContext(Dispatchers.IO) { runCatching { c.readBattery() } }
            result.onSuccess { battery = it }.onFailure {
                reportOperationFailure(c, "Battery read failed: ${it.message}")
            }
            busy = false
        }
    }

    private fun askPermission() {
        if (Build.VERSION.SDK_INT >= 31 && ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            permission.launch(Manifest.permission.BLUETOOTH_CONNECT)
        } else connectPairedDevice()
    }

    private fun connectPairedDevice(scope: CoroutineScope? = null, forceNewSocket: Boolean = false) {
        val jobScope = scope ?: kotlinx.coroutines.CoroutineScope(Dispatchers.Main)
        paired = runCatching {
            getSystemService(BluetoothManager::class.java).adapter?.bondedDevices?.filter {
                (it.name ?: "").contains("T310", true)
            } ?: emptyList()
        }.getOrElse { status = "Bluetooth error: ${it.message}"; emptyList() }

        val d = paired.firstOrNull()
        if (d == null) {
            status = "No paired T310 found. Pair it in Android Bluetooth settings."
            battery = "Battery: unavailable"
            return
        }
        // A BluetoothSocket can keep isConnected=true after the earbuds have
        // dropped the remote link. An explicit Reconnect must always create a new socket.
        if (!forceNewSocket && client?.isConnected() == true) {
            if (scope != null) refreshAllSettings(scope)
            return
        }
        client?.close()
        client = null
        connected = false
        if (busy) return
        busy = true
        status = "Connecting to ${d.name ?: "T310"}…"
        battery = "Battery: checking…"
        jobScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    T310Controller(d).also { it.connect() }
                }
            }
            result.onSuccess {
                client = it
                connected = true
                deviceLabel = d.name ?: "realme Buds T310"
                status = "Connected • Syncing settings…"
                refreshAllSettings(jobScope)
            }.onFailure {
                connected = false
                status = "Connection failed: ${it.message}"
                battery = "Battery: unavailable"
            }
            busy = false
        }
    }

    override fun onResume() {
        super.onResume()
        if (client?.isConnected() == true &&
            (Build.VERSION.SDK_INT < 31 ||
                ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED)) {
            refreshAllSettings(kotlinx.coroutines.CoroutineScope(Dispatchers.Main))
        }
    }

    override fun onDestroy() {
        client?.close()
        super.onDestroy()
    }
}
