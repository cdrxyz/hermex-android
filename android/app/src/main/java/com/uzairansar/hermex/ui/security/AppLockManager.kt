package com.uzairansar.hermex.ui.security

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.view.WindowManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.uzairansar.hermex.R
import com.uzairansar.hermex.ui.localization.localizedString

/**
 * Pure policy for deciding whether the Android App Lock screen must cover the app
 * after returning from background.
 */
object AppLockPolicy {
    const val DEFAULT_RELOCK_TIMEOUT_SECONDS = 60

    fun shouldRelock(
        enabled: Boolean,
        backgroundedAtMillis: Long?,
        nowMillis: Long,
        timeoutSeconds: Int = DEFAULT_RELOCK_TIMEOUT_SECONDS,
    ): Boolean {
        if (!enabled) return false
        val bg = backgroundedAtMillis ?: return false
        val elapsedMs = (nowMillis - bg).coerceAtLeast(0L)
        return elapsedMs >= timeoutSeconds.coerceAtLeast(0) * 1000L
    }
}

/**
 * Wraps the root UI with Android device-credential App Lock (`KeyguardManager`),
 * sets `FLAG_SECURE` when enabled so recent-apps screenshots are shielded, and
 * enforces the 60-second background re-lock timer.
 */
@Composable
fun AppLockGate(
    enabled: Boolean,
    timeoutSeconds: Int = AppLockPolicy.DEFAULT_RELOCK_TIMEOUT_SECONDS,
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val activity = context as? Activity
    val lifecycleOwner = LocalLifecycleOwner.current
    val keyguard = remember(context) { context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager }

    var isLocked by remember(enabled) { mutableStateOf(enabled && keyguard?.isDeviceSecure == true) }
    var backgroundedAt by remember { mutableLongStateOf(0L) }

    // Apply or clear FLAG_SECURE when App Lock toggles
    DisposableEffect(activity, enabled) {
        if (activity != null) {
            if (enabled) {
                activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            } else {
                activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
        }
        onDispose { }
    }

    // Track background/foreground transitions for re-lock timer
    DisposableEffect(lifecycleOwner, enabled, timeoutSeconds) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_STOP -> {
                    if (enabled) {
                        backgroundedAt = System.currentTimeMillis()
                    }
                }
                Lifecycle.Event.ON_START -> {
                    if (enabled && keyguard?.isDeviceSecure == true) {
                        val bg = backgroundedAt.takeIf { it > 0L }
                        if (AppLockPolicy.shouldRelock(enabled, bg, System.currentTimeMillis(), timeoutSeconds)) {
                            isLocked = true
                        }
                    }
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val unlockLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            isLocked = false
            backgroundedAt = 0L
        }
    }

    fun launchSystemUnlock() {
        @Suppress("DEPRECATION")
        val intent = keyguard?.createConfirmDeviceCredentialIntent(
            "Unlock Hermex",
            "Verify your identity to access your Hermes agents and sessions.",
        )
        if (intent != null) {
            unlockLauncher.launch(intent)
        } else {
            isLocked = false
        }
    }

    LaunchedEffect(isLocked) {
        if (isLocked) {
            launchSystemUnlock()
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        if (!isLocked) {
            content()
        } else {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.background)
                    .padding(32.dp),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_hermex_lock),
                        contentDescription = "Locked",
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(48.dp),
                    )
                    Text(
                        localizedString("Hermex is Locked"),
                        style = MaterialTheme.typography.headlineSmall,
                    )
                    Text(
                        localizedString("Authenticate with your device screen lock to continue."),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Button(onClick = { launchSystemUnlock() }) {
                        Text(localizedString("Unlock"))
                    }
                }
            }
        }
    }
}
