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
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private var status by mutableStateOf("Pair your T310 in Android Bluetooth settings.")
    private var paired by mutableStateOf<List<BluetoothDevice>>(emptyList())
    private var deviceLabel by mutableStateOf("No device connected")
    private var battery by mutableStateOf("Battery: —")
    private var client: T310Controller? = null

    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it) findPaired() else status = "Bluetooth permission required."
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                val scope = rememberCoroutineScope()
                Surface(Modifier.fillMaxSize()) {
                    Column(Modifier.fillMaxSize().padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text("BudsControl", style = MaterialTheme.typography.headlineLarge)
                        Text("Realme Buds T310 • Community alpha")
                        ElevatedCard(Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(deviceLabel, style = MaterialTheme.typography.titleLarge)
                                Text(status)
                                Text(battery)
                            }
                        }
                        Button(onClick = { askPermission() }, modifier = Modifier.fillMaxWidth()) { Text("Find paired T310") }
                        paired.forEach { d ->
                            OutlinedButton(onClick = {
                                scope.launch {
                                    status = "Connecting…"
                                    val result = withContext(Dispatchers.IO) {
                                        runCatching {
                                            client?.close()
                                            client = null
                                            T310Controller(d).also { it.connect() }
                                        }
                                    }
                                    result.onSuccess {
                                        client = it
                                        deviceLabel = d.name ?: "Realme Buds T310"
                                        status = "Connected"
                                        readBattery(scope)
                                    }.onFailure {
                                        status = "Connection failed: \${it.message}"
                                    }
                                }
                            }, modifier = Modifier.fillMaxWidth()) { Text("Connect: \${d.name ?: "T310"}") }
                        }
                        HorizontalDivider()
                        Text("Noise control", style = MaterialTheme.typography.titleMedium)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { send(scope, "ANC") { setNoise(T310Protocol.ANC) } }) { Text("ANC") }
                            Button(onClick = { send(scope, "Transparency") { setNoise(T310Protocol.TRANSPARENCY) } }) { Text("Transparency") }
                        }
                        OutlinedButton(onClick = { send(scope, "Normal") { setNoise(T310Protocol.NORMAL) } }, modifier = Modifier.fillMaxWidth()) { Text("Normal / Off") }
                        Text("EQ presets", style = MaterialTheme.typography.titleMedium)
                        listOf("Nature Balance", "Bass Boost", "Clear Vocals", "Clear Bass").forEachIndexed { i, name ->
                            OutlinedButton(onClick = { send(scope, name) { setEq(i) } }, modifier = Modifier.fillMaxWidth()) { Text(name) }
                        }
                        OutlinedButton(onClick = { readBattery(scope) }, modifier = Modifier.fillMaxWidth()) { Text("Refresh battery") }
                        Text("ALPHA: community reverse-engineered protocol; Android device behaviour still requires hardware testing. Close realme Link before connecting.", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
        askPermission()
    }

    private fun send(scope: kotlinx.coroutines.CoroutineScope, label: String, action: T310Controller.() -> Unit) {
        scope.launch {
            val c = client ?: run { status = "Connect earbuds first."; return@launch }
            status = "Sending $label…"
            val result = withContext(Dispatchers.IO) { runCatching { c.action() } }
            result.onSuccess {
                status = if (label in listOf("ANC", "Transparency", "Normal")) {
                    "$label command acknowledged"
                } else {
                    "$label selected and verified by earbuds"
                }
            }.onFailure {
                client?.close()
                client = null
                status = "Connection lost: \${it.message}. Tap Connect again."
            }
        }
    }

    private fun readBattery(scope: kotlinx.coroutines.CoroutineScope) {
        scope.launch {
            val c = client ?: return@launch
            val result = withContext(Dispatchers.IO) { runCatching { c.readBattery() } }
            result.onSuccess { battery = it }.onFailure {
                client?.close()
                client = null
                status = "Battery read failed; connection closed: \${it.message}"
            }
        }
    }

    private fun askPermission() {
        if (Build.VERSION.SDK_INT >= 31 && ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            permission.launch(Manifest.permission.BLUETOOTH_CONNECT)
        } else findPaired()
    }

    private fun findPaired() {
        paired = runCatching {
            getSystemService(BluetoothManager::class.java).adapter?.bondedDevices?.filter {
                (it.name ?: "").contains("T310", true)
            } ?: emptyList()
        }.getOrElse { status = "Bluetooth error: \${it.message}"; emptyList() }
        if (paired.isEmpty()) status = "No paired T310 found. Pair it in Bluetooth settings."
    }

    override fun onDestroy() { client?.close(); super.onDestroy() }
}
