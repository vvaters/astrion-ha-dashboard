package com.astrion.remote

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.ripple.RippleAlpha
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LocalRippleConfiguration
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RippleConfiguration
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.astrion.remote.config.ConfigRepository
import com.astrion.remote.config.ConfigResult
import com.astrion.remote.config.DashboardConfig
import com.astrion.remote.config.HotkeyConfig
import com.astrion.remote.config.watchedEntities
import com.astrion.remote.ha.ConnectionStatus
import com.astrion.remote.ha.HaClient
import com.astrion.remote.input.HardwareKeyRouter
import com.astrion.remote.ui.ChargingOverlay
import com.astrion.remote.ui.ConnectionBar
import com.astrion.remote.ui.DashboardPager
import com.astrion.remote.ui.LocalHaConnected
import com.astrion.remote.voice.AssistManager
import com.astrion.remote.voice.VoiceOverlay
import com.astrion.remote.voice.VoiceState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

private data class Session(val config: DashboardConfig, val client: HaClient)

@OptIn(ExperimentalMaterial3Api::class)
private val NormalRipple = RippleConfiguration()

@OptIn(ExperimentalMaterial3Api::class)
private val InvisibleRipple = RippleConfiguration(rippleAlpha = RippleAlpha(0f, 0f, 0f, 0f))

/** Navy/cyan palette modeled on the HA100 community look. */
private val AstrionColors = darkColorScheme(
    primary = androidx.compose.ui.graphics.Color(0xFF4FC3F7),
    onPrimary = androidx.compose.ui.graphics.Color(0xFF06222E),
    background = androidx.compose.ui.graphics.Color(0xFF0B141E),
    onBackground = androidx.compose.ui.graphics.Color(0xFFE4F1F8),
    surface = androidx.compose.ui.graphics.Color(0xFF0B141E),
    onSurface = androidx.compose.ui.graphics.Color(0xFFE4F1F8),
    surfaceVariant = androidx.compose.ui.graphics.Color(0xFF1B3448),
    onSurfaceVariant = androidx.compose.ui.graphics.Color(0xFF8FB4C6),
    surfaceContainerLowest = androidx.compose.ui.graphics.Color(0xFF10202E),
    surfaceContainerLow = androidx.compose.ui.graphics.Color(0xFF142838),
    surfaceContainer = androidx.compose.ui.graphics.Color(0xFF16222E),
    surfaceContainerHigh = androidx.compose.ui.graphics.Color(0xFF1B3448),
    surfaceContainerHighest = androidx.compose.ui.graphics.Color(0xFF204058),
    secondaryContainer = androidx.compose.ui.graphics.Color(0xFF1E3A50),
    onSecondaryContainer = androidx.compose.ui.graphics.Color(0xFFB8DCEC),
    outline = androidx.compose.ui.graphics.Color(0xFF3A5A70),
    outlineVariant = androidx.compose.ui.graphics.Color(0xFF24404F)
)

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class) // flatMapLatest
class MainActivity : ComponentActivity() {

    private val ioScope = CoroutineScope(SupervisorJob())
    private lateinit var configRepo: ConfigRepository
    private lateinit var assist: AssistManager

    private var session by mutableStateOf<Session?>(null)
    private var errorBanner by mutableStateOf<String?>(null)
    private var batteryReporter: com.astrion.remote.ha.BatteryReporter? = null

    // Charging overlay: shown when the remote is dropped on its base, then faded out
    // before the screen sleeps. Any touch or key cancels the auto-sleep.
    private var chargeVisible by mutableStateOf(false)
    private var chargeLevel by mutableStateOf(0)
    private var chargeIsCharging by mutableStateOf(true)
    private var chargeFade by mutableStateOf(1f)
    private var chargeJob: Job? = null

    // Connection problem bar. Wi-Fi state is pushed to us by the system, never polled.
    private var problemVisible by mutableStateOf(false)
    private var wifiNetwork by mutableStateOf<android.net.Network?>(null)

    private var keyRouter: HardwareKeyRouter? = null

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        startClient()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        configRepo = ConfigRepository(applicationContext)
        assist = AssistManager(applicationContext, ioScope)
        // Pickup-to-wake: arms motion/proximity sensors whenever the screen sleeps.
        startForegroundService(
            android.content.Intent(this, com.astrion.remote.input.PickupWakeService::class.java)
        )
        ensureStockIrBridge()
        ensureAccessibilityBound()
        registerReceiver(powerReceiver, android.content.IntentFilter().apply {
            addAction(android.content.Intent.ACTION_POWER_CONNECTED)
            addAction(android.content.Intent.ACTION_POWER_DISCONNECTED)
        })
        getSystemService(android.net.ConnectivityManager::class.java).registerNetworkCallback(
            android.net.NetworkRequest.Builder()
                .addTransportType(android.net.NetworkCapabilities.TRANSPORT_WIFI)
                .build(),
            wifiCallback
        )
        watchConnection()
        ensurePermissionsThenStart()

        setContent {
            MaterialTheme(colorScheme = AstrionColors) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    AppRoot()
                }
            }
        }
        // Physical d-pad presses flip Android into keyboard-navigation mode, which makes
        // Compose focus the first card and scroll the pager to it — even though we consume
        // the key. All key handling here is custom, so block view focus entirely.
        (window.decorView as? android.view.ViewGroup)?.descendantFocusability =
            android.view.ViewGroup.FOCUS_BLOCK_DESCENDANTS
    }

    /**
     * Fires for touches and key presses. If the charging overlay is counting down, the user
     * has picked the remote up to use it — drop the animation and keep the screen on.
     */
    override fun onUserInteraction() {
        super.onUserInteraction()
        if (chargeVisible) cancelChargingOverlay(sleep = false)
    }

    @Composable
    private fun AppRoot() {
        if (chargeVisible) {
            ChargingOverlay(levelPct = chargeLevel, charging = chargeIsCharging, fade = chargeFade)
            return
        }
        val s = session
        val voiceState by assist.state.collectAsStateWithLifecycle()
        if (voiceState !is VoiceState.Idle) {
            VoiceOverlay(state = voiceState, onDismiss = { assist.dismiss() })
        }
        Box(Modifier.fillMaxSize()) {
            DashboardRoot(s)
            if (problemVisible && s != null) {
                val status by s.client.status.collectAsStateWithLifecycle()
                ConnectionBar(
                    when {
                        wifiNetwork == null -> "No Wi-Fi"
                        status is ConnectionStatus.AuthRejected -> "Home Assistant login failed"
                        else -> "Can't reach Home Assistant"
                    }
                )
            }
        }
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun DashboardRoot(s: Session?) {
        Column(Modifier.fillMaxSize()) {
            errorBanner?.let {
                Text(
                    "Config warning: $it",
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(8.dp)
                )
            }
            if (s == null) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("Starting…")
                }
            } else {
                val status by s.client.status.collectAsStateWithLifecycle()
                val connected = status is ConnectionStatus.AuthOk
                val entities by s.client.entities.collectAsStateWithLifecycle()

                val pageCount = s.config.pages.size
                if (pageCount == 0) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text("No pages configured in dashboard.json")
                    }
                } else {
                    val startIndex = s.config.startPage.coerceIn(0, pageCount - 1)
                    val pagerState = rememberPagerState(initialPage = startIndex) { pageCount }
                    // Hardware page buttons jump instantly (no slide: this chip drops frames).
                    // Pager scrolling must still run on the composition-aware scope — never
                    // ioScope (animations there crash: "MonotonicFrameClock is not available").
                    val uiScope = androidx.compose.runtime.rememberCoroutineScope()

                    LaunchedEffect(s.config, s.client, pagerState) {
                        keyRouter = HardwareKeyRouter(
                            scope = ioScope,
                            config = s.config,
                            onNavigate = { pageName ->
                                val idx = s.config.pages.indexOfFirst { it.name == pageName }
                                if (idx >= 0) uiScope.launch { pagerState.scrollToPage(idx) }
                            },
                            onService = { hotkey -> fireHotkeyService(hotkey, s.client) }
                        )
                    }

                    CompositionLocalProvider(
                        LocalHaConnected provides connected,
                        // No touch highlight while disconnected: a press must not look like it worked.
                        // Transparent rather than null: switching to null at runtime crashes
                        // material3 1.3.0 ("Could not find delegate").
                        LocalRippleConfiguration provides if (connected) NormalRipple else InvisibleRipple
                    ) {
                        DashboardPager(
                            config = s.config,
                            entities = entities,
                            haClient = s.client,
                            pagerState = pagerState,
                            hideTitle = problemVisible
                        )
                    }
                }
            }
        }
    }

    private val wifiCallback = object : android.net.ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: android.net.Network) = runOnUiThread {
            wifiNetwork = network
            session?.client?.recheck()
        }

        override fun onLost(network: android.net.Network) = runOnUiThread {
            if (wifiNetwork == network) {
                wifiNetwork = null
                session?.client?.onNetworkLost()
            }
        }
    }

    /**
     * Shows the bar once the connection has been down for [PROBLEM_DELAY_MS] with the screen
     * on, and hides it the moment HA accepts us again. Only listens to HaClient's own status;
     * the countdown restarts on every wake so a normal reconnect never flashes the bar.
     */
    private fun watchConnection() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                snapshotFlow { session?.client }
                    .flatMapLatest { it?.status ?: emptyFlow() }
                    .map { it is ConnectionStatus.AuthOk }
                    .distinctUntilChanged()
                    .collectLatest { connected ->
                        problemVisible = false
                        if (!connected) {
                            assist.onConnectionLost()
                            kotlinx.coroutines.delay(PROBLEM_DELAY_MS)
                            problemVisible = true
                        }
                    }
            }
        }
    }

    // Stopped means the screen is off or another app covers us: nothing to keep up to date.
    override fun onStart() {
        super.onStart()
        session?.client?.setPaused(false)
    }

    override fun onStop() {
        super.onStop()
        session?.client?.setPaused(true)
    }

    override fun onPause() {
        super.onPause()
        problemVisible = false
    }

    private fun fireHotkeyService(hotkey: HotkeyConfig, client: HaClient) {
        if (hotkey.device == "sleep") {
            sleepScreen()
            return
        }
        val service = hotkey.service ?: return
        val parts = service.split(".", limit = 2)
        if (parts.size != 2) return
        client.callService(parts[0], parts[1], hotkey.entityId, hotkey.data)
    }

    private val powerReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: android.content.Context?, i: android.content.Intent?) {
            when (i?.action) {
                android.content.Intent.ACTION_POWER_CONNECTED -> showChargingThenSleep()
                android.content.Intent.ACTION_POWER_DISCONNECTED -> cancelChargingOverlay(sleep = false)
            }
        }
    }

    /**
     * Placed on the base: wake the screen, show the charging animation for
     * [CHARGE_VISIBLE_MS], fade it out, then sleep. Touching the screen or pressing any
     * key during the window cancels the sleep and drops you on the dashboard, so putting
     * it down never traps you in the animation.
     */
    @Suppress("DEPRECATION") // FULL_WAKE_LOCK is the only pre-API-27 way to light the screen
    private fun showChargingThenSleep() {
        chargeJob?.cancel()
        chargeLevel = readBatteryPct()
        chargeIsCharging = true
        chargeFade = 1f
        chargeVisible = true

        val pm = getSystemService(POWER_SERVICE) as android.os.PowerManager
        if (!pm.isInteractive) {
            pm.newWakeLock(
                android.os.PowerManager.FULL_WAKE_LOCK or
                    android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP or
                    android.os.PowerManager.ON_AFTER_RELEASE,
                "astrion:chargeWake"
            ).acquire(1500)
        }

        chargeJob = ioScope.launch(kotlinx.coroutines.Dispatchers.Main) {
            kotlinx.coroutines.delay(CHARGE_VISIBLE_MS)
            // Fade the overlay to black before cutting the backlight, so it reads as a
            // deliberate dim rather than the screen snapping off.
            val steps = 12
            repeat(steps) {
                chargeFade = 1f - (it + 1f) / steps
                kotlinx.coroutines.delay(CHARGE_FADE_MS / steps)
            }
            chargeVisible = false
            chargeFade = 1f
            sleepScreen()
        }
    }

    /** Cancels the pending auto-sleep; [sleep] only when the caller still wants the screen off. */
    private fun cancelChargingOverlay(sleep: Boolean) {
        chargeJob?.cancel()
        chargeJob = null
        chargeVisible = false
        chargeFade = 1f
        if (sleep) sleepScreen()
    }

    private fun readBatteryPct(): Int {
        val b = registerReceiver(
            null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED)
        ) ?: return 0
        val level = b.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1)
        val scale = b.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, -1)
        return if (level >= 0 && scale > 0) level * 100 / scale else 0
    }

    private fun sleepScreen() {
        val dpm = getSystemService(DEVICE_POLICY_SERVICE) as android.app.admin.DevicePolicyManager
        val admin = android.content.ComponentName(this, com.astrion.remote.input.SleepAdminReceiver::class.java)
        if (dpm.isAdminActive(admin)) {
            dpm.lockNow()
        } else {
            android.util.Log.w("AstrionKey", "Sleep requested but device admin not active — run: adb shell dpm set-active-admin com.astrion.remote/.input.SleepAdminReceiver")
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // Tap-to-talk: this remote's mic button emits an instant press+release, so a tap
        // starts listening (auto-stops on silence) and a second tap stops it manually.
        if (event.keyCode == voiceKeyCode()) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                if (assist.state.value is VoiceState.Listening) {
                    assist.stopListening()
                } else {
                    assist.startListening(session?.config?.assist?.pipeline)
                }
            }
            return true
        }
        val router = keyRouter
        val consumed = when (event.action) {
            KeyEvent.ACTION_DOWN -> router?.onKeyDown(event) ?: false
            KeyEvent.ACTION_UP -> router?.onKeyUp(event) ?: false
            else -> false
        }
        return if (consumed) true else super.dispatchKeyEvent(event)
    }

    override fun onResume() {
        super.onResume()
        // Skip the very first onResume: it fires before permissions are granted and
        // startClient() (triggered by the permission callback) hasn't run yet.
        if (session != null) {
            reloadConfig()
            // The connection may have died while asleep; find out now, not at the next heartbeat.
            session?.client?.recheck()
        }
    }

    /**
     * The stock HaRemote app is the bridge between HA and the IR blaster hardware: HA's
     * remote.sanytron_* entity only works while it runs. As the firmware launcher it
     * auto-started at boot; since our app took over as home, nothing starts it anymore
     * and IR silently dies after a reboot. So once per boot, launch it in the background
     * and bring ourselves back to the front.
     */
    private fun ensureStockIrBridge() {
        val prefs = getSharedPreferences("astrion", MODE_PRIVATE)
        val bootCount = try {
            android.provider.Settings.Global.getInt(contentResolver, android.provider.Settings.Global.BOOT_COUNT)
        } catch (e: Exception) {
            -1
        }
        if (bootCount != -1 && prefs.getInt("ir_bridge_kicked_boot", -2) == bootCount) return
        try {
            val intent = packageManager.getLaunchIntentForPackage(STOCK_APP)
                ?: android.content.Intent().setClassName(STOCK_APP, "$STOCK_APP.ui.index.HomeActivity")
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            com.astrion.remote.input.StockGate.allow(this, 9_000)
            startActivity(intent)
            prefs.edit().putInt("ir_bridge_kicked_boot", bootCount).apply()
            android.util.Log.i("AstrionBridge", "Kicked stock HaRemote for IR bridge (boot $bootCount)")
            // Reclaim the foreground with several attempts — the stock app re-fronts
            // itself during its boot init, so a single attempt can lose the race.
            val handler = android.os.Handler(mainLooper)
            for (delayMs in longArrayOf(4_000, 10_000, 16_000)) {
                handler.postDelayed({
                    startActivity(
                        android.content.Intent(this, MainActivity::class.java)
                            .addFlags(
                                android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                                    android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                            )
                    )
                }, delayMs)
            }
        } catch (e: Exception) {
            android.util.Log.w("AstrionBridge", "Could not start stock HaRemote: ${e.message}")
        }
    }

    /**
     * This firmware fails to rebind our accessibility service after app updates and some
     * reboots even though the secure setting is intact (same quirk the community hit with
     * KeyMapper). With WRITE_SECURE_SETTINGS granted once over adb, the app can heal the
     * binding itself by toggling the setting off and on.
     */
    private fun ensureAccessibilityBound() {
        android.os.Handler(mainLooper).postDelayed({
            com.astrion.remote.input.KeyRescueService.ensureBound(this)
        }, 5_000)
    }

    private fun ensurePermissionsThenStart() {
        val needed = listOf(
            Manifest.permission.READ_EXTERNAL_STORAGE,
            Manifest.permission.WRITE_EXTERNAL_STORAGE,
            Manifest.permission.RECORD_AUDIO
        ).filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }

        if (needed.isEmpty()) {
            startClient()
        } else {
            permissionLauncher.launch(needed.toTypedArray())
        }
    }

    private fun startClient() {
        if (session != null) return
        val config = loadConfig()
        val client = HaClient(config.ha.host, config.ha.token, ioScope)
        client.watch(config.watchedEntities())
        client.connect()
        assist.client = client
        session = Session(config, client)
        startBatteryReporter(config)
    }

    private fun startBatteryReporter(config: DashboardConfig) {
        batteryReporter?.stop()
        batteryReporter = com.astrion.remote.ha.BatteryReporter(
            applicationContext, config.ha.host, config.ha.token, ioScope
        ).also { it.start() }
    }

    private fun reloadConfig() {
        val newConfig = loadConfig()
        val current = session
        session = if (current == null || newConfig.ha != current.config.ha) {
            current?.client?.close()
            val client = HaClient(newConfig.ha.host, newConfig.ha.token, ioScope)
            client.watch(newConfig.watchedEntities())
            client.connect()
            assist.client = client
            startBatteryReporter(newConfig)
            Session(newConfig, client)
        } else {
            current.client.watch(newConfig.watchedEntities())
            current.copy(config = newConfig)
        }
    }

    private companion object {
        const val STOCK_APP = "com.aiks.HaRemote"
        const val CHARGE_VISIBLE_MS = 10_000L
        const val CHARGE_FADE_MS = 900L
        const val PROBLEM_DELAY_MS = 5_000L
    }

    /** Keycode bound to VOICE in the config keymap (this remote: 133 / F3). */
    private fun voiceKeyCode(): Int =
        session?.config?.keymap?.entries?.firstOrNull { it.value == "VOICE" }?.key?.toIntOrNull() ?: 133

    private fun loadConfig(): DashboardConfig = when (val result = configRepo.load()) {
        is ConfigResult.Success -> {
            errorBanner = null
            result.config
        }
        is ConfigResult.Failure -> {
            errorBanner = result.error
            result.fallback
        }
    }

    override fun onDestroy() {
        chargeJob?.cancel()
        runCatching { unregisterReceiver(powerReceiver) }
        runCatching {
            getSystemService(android.net.ConnectivityManager::class.java).unregisterNetworkCallback(wifiCallback)
        }
        super.onDestroy()
        session?.client?.close()
    }
}
