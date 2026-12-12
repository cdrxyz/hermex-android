package com.uzairansar.hermex.ui.bots

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.uzairansar.hermex.core.network.bots.BotScreenPhase
import com.uzairansar.hermex.core.network.hermes.HermesServerSession
import com.uzairansar.hermex.ui.localization.localizedString
import kotlinx.coroutines.launch

/**
 * Live Bot Screen viewer & interactive takeover screen (RFB 3.8 canvas + touch/trackpad + keyboard + idle warning).
 * Mirrors iOS `ScreenView.swift` and `ScreenCanvas.swift`.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BotScreenRoute(
    hermesSession: HermesServerSession,
    profile: String,
    takeOverOnOpen: Boolean = false,
    onBack: () -> Unit,
) {
    val client = remember(hermesSession, profile) { hermesSession.createScreenClient(profile) }
    val state by client.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var trackpadMode by remember { mutableStateOf(false) }
    var keyboardDraft by remember { mutableStateOf("") }
    var cursorX by remember { mutableFloatStateOf(0f) }
    var cursorY by remember { mutableFloatStateOf(0f) }
    var canvasSize by remember { mutableStateOf(IntSize.Zero) }

    LaunchedEffect(client, takeOverOnOpen) {
        runCatching { client.connect(takeOverWhenLive = takeOverOnOpen) }
    }

    DisposableEffect(client) {
        onDispose { client.close() }
    }

    val bitmap = remember(state.frame?.frameSequence) {
        val f = state.frame ?: return@remember null
        Bitmap.createBitmap(f.argbPixels, f.width, f.height, Bitmap.Config.ARGB_8888).asImageBitmap()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = "Screen · $profile",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        val subtitle = when (state.phase) {
                            BotScreenPhase.CONTROLLING -> "You have control"
                            BotScreenPhase.WATCHING -> "Watching live"
                            BotScreenPhase.STARTING -> "Starting display…"
                            BotScreenPhase.PROBING -> "Connecting…"
                            else -> state.statusMessage.orEmpty()
                        }
                        if (subtitle.isNotBlank()) {
                            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                },
                navigationIcon = {
                    TextButton(onClick = onBack) { Text(localizedString("Back")) }
                },
                actions = {
                    if (state.isHoldingControl) {
                        TextButton(onClick = { trackpadMode = !trackpadMode }) {
                            Text(if (trackpadMode) "Touch" else "Trackpad")
                        }
                        Button(onClick = { scope.launch { runCatching { client.handBack() } } }) {
                            Text(localizedString("Hand Back"))
                        }
                    } else if (state.phase == BotScreenPhase.WATCHING) {
                        Button(onClick = { scope.launch { runCatching { client.takeOver() } } }) {
                            Text(localizedString("Take Over"))
                        }
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .imePadding(),
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .background(Color.Black)
                    .onSizeChanged { canvasSize = it },
                contentAlignment = Alignment.Center,
            ) {
                when {
                    bitmap != null -> {
                        val frameW = state.frame?.width ?: 1
                        val frameH = state.frame?.height ?: 1
                        Canvas(
                            modifier = Modifier
                                .fillMaxSize()
                                .pointerInput(state.isHoldingControl, trackpadMode, frameW, frameH, canvasSize) {
                                    detectTapGestures { offset ->
                                        if (!state.isHoldingControl || canvasSize.width <= 0 || canvasSize.height <= 0) return@detectTapGestures
                                        val rx = if (trackpadMode) cursorX.toInt() else (offset.x / canvasSize.width * frameW).toInt()
                                        val ry = if (trackpadMode) cursorY.toInt() else (offset.y / canvasSize.height * frameH).toInt()
                                        client.sendPointer(1, rx, ry)
                                        client.sendPointer(0, rx, ry)
                                    }
                                }
                                .pointerInput(state.isHoldingControl, trackpadMode, frameW, frameH, canvasSize) {
                                    detectDragGestures { change, dragAmount ->
                                        if (!state.isHoldingControl || canvasSize.width <= 0 || canvasSize.height <= 0) return@detectDragGestures
                                        change.consume()
                                        if (trackpadMode) {
                                            cursorX = (cursorX + dragAmount.x).coerceIn(0f, frameW.toFloat())
                                            cursorY = (cursorY + dragAmount.y).coerceIn(0f, frameH.toFloat())
                                            client.sendPointer(0, cursorX.toInt(), cursorY.toInt())
                                        } else {
                                            val rx = (change.position.x / canvasSize.width * frameW).toInt()
                                            val ry = (change.position.y / canvasSize.height * frameH).toInt()
                                            client.sendPointer(1, rx, ry)
                                        }
                                    }
                                },
                        ) {
                            drawImage(
                                image = bitmap,
                                dstOffset = IntOffset.Zero,
                                dstSize = IntSize(size.width.toInt(), size.height.toInt()),
                            )
                        }
                    }

                    state.phase == BotScreenPhase.PROBING || state.phase == BotScreenPhase.STARTING -> {
                        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            CircularProgressIndicator()
                            Text(
                                text = if (state.phase == BotScreenPhase.STARTING) "Starting virtual display…" else "Connecting to Bot Screen…",
                                color = Color.White,
                            )
                        }
                    }

                    state.phase == BotScreenPhase.PLUGIN_NOT_INSTALLED -> {
                        Card(modifier = Modifier.padding(24.dp)) {
                            Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                Text(localizedString("Host Desktop Plugin Required"), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                                Text(state.statusMessage ?: "Install hermex-screen to view this host's desktop.")
                                Button(onClick = { scope.launch { runCatching { client.installScreenPlugin() } } }) {
                                    Text(localizedString("Install hermex-screen"))
                                }
                            }
                        }
                    }

                    else -> {
                        Column(
                            modifier = Modifier.padding(24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Text(
                                text = state.statusMessage ?: "Screen unavailable.",
                                color = Color.White,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            OutlinedButton(onClick = { scope.launch { runCatching { client.connect(takeOverOnOpen) } } }) {
                                Text(localizedString("Retry"))
                            }
                        }
                    }
                }

                if (state.showIdleWarning) {
                    Card(
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .padding(16.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(localizedString("Still there? Control hands back in 1 minute."), modifier = Modifier.weight(1f))
                            Button(onClick = { client.keepControl() }) {
                                Text(localizedString("Keep Control"))
                            }
                        }
                    }
                }
            }

            if (state.isHoldingControl) {
                Surface(tonalElevation = 3.dp, modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedTextField(
                            value = keyboardDraft,
                            onValueChange = { keyboardDraft = it },
                            placeholder = { Text(localizedString("Type text to send…")) },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(12.dp),
                        )
                        Button(
                            onClick = {
                                if (keyboardDraft.isNotEmpty()) {
                                    client.sendText(keyboardDraft)
                                    keyboardDraft = ""
                                } else {
                                    // Send Return key (X11 keysym 0xFF0D)
                                    client.sendKey(0xFF0D, down = true)
                                    client.sendKey(0xFF0D, down = false)
                                }
                            },
                        ) {
                            Text(if (keyboardDraft.isEmpty()) "Enter" else localizedString("Send"))
                        }
                    }
                }
            }
        }
    }
}
