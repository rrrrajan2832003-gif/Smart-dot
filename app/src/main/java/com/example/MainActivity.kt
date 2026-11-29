package com.example

// Clean refresh trigger comment to unlock preview emulator screen

import android.app.Activity
import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.content.ComponentName
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.TextUtils
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.foundation.Canvas
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.IntOffset
import kotlin.math.roundToInt
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.example.database.SmartDotDatabase
import com.example.ui.theme.MyApplicationTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {

    private var hasOverlayPermissionState = mutableStateOf(false)
    private var hasNotificationPermissionState = mutableStateOf(false)
    private var hasAccessibilityPermissionState = mutableStateOf(false)
    private var isServiceRunningState = mutableStateOf(false)
    private var activeTabState = mutableStateOf("settings")

    private fun isAccessibilityServiceEnabled(): Boolean {
        val expectedComponentName = ComponentName(this, SmartDotAccessibilityService::class.java)
        val enabledServicesSetting = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        val colonSplitter = TextUtils.SimpleStringSplitter(':')
        colonSplitter.setString(enabledServicesSetting)
        while (colonSplitter.hasNext()) {
            val componentNameString = colonSplitter.next()
            val enabledService = ComponentName.unflattenFromString(componentNameString)
            if (enabledService != null && enabledService == expectedComponentName) {
                return true
            }
        }
        return false
    }

    // Launcher for notification permission (Required for Android 13+)
    private val requestNotificationLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        hasNotificationPermissionState.value = isGranted
        if (isGranted) {
            Toast.makeText(this, "Notification permission granted", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "Notifications are recommended for the floating widget", Toast.LENGTH_LONG).show()
        }
    }

    private val requestMediaPermissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        // Runtime media permissions granted/declined; Floating Gallery/Music check live status
    }

    private fun requestMissingMediaPermissionsOnLaunch() {
        val missing = MediaPermissionActivity.requiredPermissionsForAllMedia().filter { perm ->
            ContextCompat.checkSelfPermission(this, perm) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            runCatching {
                requestMediaPermissionsLauncher.launch(missing.toTypedArray())
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        requestMissingMediaPermissionsOnLaunch()

        // Handle incoming tab selection (e.g. settings vs about_app shortcut)
        activeTabState.value = intent?.getStringExtra("open_tab") ?: "settings"

        setContent {
            MyApplicationTheme {
                val hasOverlay by hasOverlayPermissionState
                val hasNotification by hasNotificationPermissionState
                val hasAccessibility by hasAccessibilityPermissionState
                val isRunning by isServiceRunningState

                val context = LocalContext.current
                val prefs = remember { context.getSharedPreferences("smart_dot_prefs", Context.MODE_PRIVATE) }
                var currentTab by activeTabState
                
                var dotColor by remember { mutableStateOf(prefs.getString("dot_color", "#00E5FF") ?: "#00E5FF") }
                
                LaunchedEffect(currentTab) {
                    dotColor = prefs.getString("dot_color", "#00E5FF") ?: "#00E5FF"
                }

                Scaffold(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color(0xFF0F172A)),
                    contentWindowInsets = WindowInsets.safeDrawing,
                    bottomBar = {
                        val activeColor = remember(dotColor) { Color(android.graphics.Color.parseColor(dotColor)) }
                        NavigationBar(
                            containerColor = Color(0xFF1E293B),
                            tonalElevation = 8.dp,
                            modifier = Modifier.testTag("main_navigation_bar")
                        ) {
                            NavigationBarItem(
                                selected = currentTab == "settings",
                                onClick = { currentTab = "settings" },
                                icon = {
                                    Icon(
                                        imageVector = Icons.Default.Settings,
                                        contentDescription = "Settings"
                                    )
                                },
                                label = { Text("Settings") },
                                colors = NavigationBarItemDefaults.colors(
                                    selectedIconColor = Color.Black,
                                    selectedTextColor = activeColor,
                                    unselectedIconColor = Color(0xFF94A3B8),
                                    unselectedTextColor = Color(0xFF94A3B8),
                                    indicatorColor = activeColor
                                )
                            )
                            NavigationBarItem(
                                selected = currentTab == "gestures",
                                onClick = { currentTab = "gestures" },
                                icon = {
                                    Icon(
                                        imageVector = Icons.Default.Build,
                                        contentDescription = "Gestures"
                                    )
                                },
                                label = { Text("Gestures") },
                                modifier = Modifier.testTag("nav_tab_gestures"),
                                colors = NavigationBarItemDefaults.colors(
                                    selectedIconColor = Color.Black,
                                    selectedTextColor = activeColor,
                                    unselectedIconColor = Color(0xFF94A3B8),
                                    unselectedTextColor = Color(0xFF94A3B8),
                                    indicatorColor = activeColor
                                )
                            )
                            NavigationBarItem(
                                selected = currentTab == "about",
                                onClick = { currentTab = "about" },
                                icon = {
                                    Icon(
                                        imageVector = Icons.Default.Info,
                                        contentDescription = "About App"
                                    )
                                },
                                label = { Text("About App") },
                                colors = NavigationBarItemDefaults.colors(
                                    selectedIconColor = Color.Black,
                                    selectedTextColor = activeColor,
                                    unselectedIconColor = Color(0xFF94A3B8),
                                    unselectedTextColor = Color(0xFF94A3B8),
                                    indicatorColor = activeColor
                                )
                            )
                        }
                    }
                ) { innerPadding ->
                    when (currentTab) {
                        "settings" -> SmartDotScreen(
                            modifier = Modifier.padding(innerPadding),
                            hasOverlayPermission = hasOverlay,
                            hasNotificationPermission = hasNotification,
                            hasAccessibilityPermission = hasAccessibility,
                            isServiceRunning = isRunning,
                            onRequestOverlay = { requestOverlayPermission() },
                            onRequestNotification = { requestNotificationPermission() },
                            onRequestAccessibility = { triggerAccessibilityPermission() },
                            onToggleService = { toggleFloatingService() },
                            onSyncOverlayToggles = { dotOn, sidebarOn ->
                                syncOverlayToggles(dotOn, sidebarOn)
                            }
                        )
                        "gestures" -> GesturesScreen(
                            modifier = Modifier.padding(innerPadding),
                            dotColor = dotColor
                        )
                        else -> AboutAppScreen(
                            modifier = Modifier.padding(innerPadding),
                            dotColor = dotColor
                        )
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // Update states dynamically when user returns to the application
        hasOverlayPermissionState.value = Settings.canDrawOverlays(this)
        hasNotificationPermissionState.value = checkNotificationPermission()
        hasAccessibilityPermissionState.value = isAccessibilityServiceEnabled()
        isServiceRunningState.value = FloatingService.isRunning
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        activeTabState.value = intent.getStringExtra("open_tab") ?: "settings"
    }

    private fun triggerAccessibilityPermission() {
        try {
            val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            startActivity(intent)
            Toast.makeText(this, "Find 'Floating Shortcuts' inside the Accessibility services and toggle on.", Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            Toast.makeText(this, "Could not launch settings context", Toast.LENGTH_SHORT).show()
        }
    }

    private fun checkNotificationPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            requestNotificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun requestOverlayPermission() {
        if (!Settings.canDrawOverlays(this)) {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
            Toast.makeText(this, "Please enable display over other apps for Floating Shortcuts", Toast.LENGTH_LONG).show()
        }
    }

    private fun syncOverlayToggles(dotEnabled: Boolean, sidebarEnabled: Boolean) {
        val prefs = getSharedPreferences("smart_dot_prefs", Context.MODE_PRIVATE)
        prefs.edit()
            .putBoolean("floating_dot_enabled", dotEnabled)
            .putBoolean("sidebar_enabled", sidebarEnabled)
            .apply()

        val serviceIntent = Intent(this, FloatingService::class.java)
        if (!dotEnabled && !sidebarEnabled) {
            if (FloatingService.isRunning) {
                stopService(serviceIntent)
                Toast.makeText(this, "Floating Shortcuts service stopped.", Toast.LENGTH_SHORT).show()
            }
            isServiceRunningState.value = false
            return
        }

        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Overlay permission is required first!", Toast.LENGTH_LONG).show()
            requestOverlayPermission()
            return
        }

        if (FloatingService.isRunning) {
            val updateIntent = Intent(FloatingService.ACTION_UPDATE_SETTINGS).apply {
                setPackage(packageName)
            }
            sendBroadcast(updateIntent)
            isServiceRunningState.value = true
        } else {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !checkNotificationPermission()) {
                requestNotificationPermission()
            }
            ContextCompat.startForegroundService(this, serviceIntent)
            isServiceRunningState.value = true
            Toast.makeText(this, "Floating Shortcuts service active.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun toggleFloatingService() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Overlay permission is required first!", Toast.LENGTH_LONG).show()
            requestOverlayPermission()
            return
        }

        // Check if Android 13+ notification permission is granted
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !checkNotificationPermission()) {
            requestNotificationPermission()
        }

        val serviceIntent = Intent(this, FloatingService::class.java)
        if (FloatingService.isRunning) {
            stopService(serviceIntent)
            isServiceRunningState.value = false
            Toast.makeText(this, "Floating Shortcuts service stopped.", Toast.LENGTH_SHORT).show()
        } else {
            val prefs = getSharedPreferences("smart_dot_prefs", Context.MODE_PRIVATE)
            val dotEnabled = prefs.getBoolean("floating_dot_enabled", true)
            val sidebarEnabled = prefs.getBoolean("sidebar_enabled", true)
            if (!dotEnabled && !sidebarEnabled) {
                prefs.edit().putBoolean("floating_dot_enabled", true).apply()
            }
            ContextCompat.startForegroundService(this, serviceIntent)
            isServiceRunningState.value = true
            Toast.makeText(this, "Floating Shortcuts service active.", Toast.LENGTH_SHORT).show()
        }
    }
}

@Composable
fun SmartDotScreen(
    modifier: Modifier = Modifier,
    hasOverlayPermission: Boolean,
    hasNotificationPermission: Boolean,
    hasAccessibilityPermission: Boolean,
    isServiceRunning: Boolean,
    onRequestOverlay: () -> Unit,
    onRequestNotification: () -> Unit,
    onRequestAccessibility: () -> Unit,
    onToggleService: () -> Unit,
    onSyncOverlayToggles: (Boolean, Boolean) -> Unit = { _, _ -> }
) {
    val context = LocalContext.current
    val scrollState = rememberScrollState()

    // Retrieve customizable preferences
    val prefs = remember { context.getSharedPreferences("smart_dot_prefs", Context.MODE_PRIVATE) }
    var dotEnabled by remember { mutableStateOf(prefs.getBoolean("floating_dot_enabled", true)) }
    var sidebarEnabled by remember { mutableStateOf(prefs.getBoolean("sidebar_enabled", true)) }
    var dotColor by remember { mutableStateOf(prefs.getString("dot_color", "#00E5FF") ?: "#00E5FF") }
    var dotSize by remember { mutableStateOf(prefs.getInt("dot_size", 56)) }
    var dotOpacity by remember { mutableStateOf(prefs.getFloat("dot_transparency", 0.9f)) }
    
    var dotStyle by remember { mutableStateOf(prefs.getString("dot_style", "Normal Circle") ?: "Normal Circle") }
    var dotPositionLocked by remember { mutableStateOf(prefs.getBoolean("dot_position_locked", false)) }
    var a11yPaused by remember { mutableStateOf(prefs.getBoolean(SmartDotAccessibilityService.PREF_USER_PAUSED, false)) }
    
    var shortcutIconSize by remember { mutableStateOf(prefs.getInt("shortcut_icon_size", 28)) }
    var shortcutTextSize by remember { mutableStateOf(prefs.getInt("shortcut_text_size", 11)) }
    var shortcutSpacing by remember { mutableStateOf(prefs.getInt("shortcut_spacing", 4)) }

    var menuSizePreset by remember { mutableStateOf(prefs.getString("menu_size_preset", "Medium") ?: "Medium") }
    var menuWidth by remember { mutableStateOf(prefs.getInt("menu_width_dp", 280)) }
    var menuHeight by remember { mutableStateOf(prefs.getInt("menu_height_dp", 460)) }
    var menuGridRows by remember { mutableStateOf(prefs.getInt("menu_grid_rows", 4)) }
    var menuGridCols by remember { mutableStateOf(prefs.getInt("menu_grid_cols", 3)) }

    LaunchedEffect(isServiceRunning) {
        dotEnabled = prefs.getBoolean("floating_dot_enabled", true)
        sidebarEnabled = prefs.getBoolean("sidebar_enabled", true)
        dotPositionLocked = prefs.getBoolean("dot_position_locked", false)
        a11yPaused = prefs.getBoolean(SmartDotAccessibilityService.PREF_USER_PAUSED, false)
    }

    fun updateServiceStyle() {
        // Broadcaster action update
        if (FloatingService.isRunning) {
            val intent = Intent(FloatingService.ACTION_UPDATE_SETTINGS).apply {
                setPackage(context.packageName)
            }
            context.sendBroadcast(intent)
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // System Permissions Requirements Card
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .border(1.dp, Color(0xFF334155), RoundedCornerShape(16.dp)),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF1E293B)),
            shape = RoundedCornerShape(16.dp)
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = "System Requirements",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = Color(0xFFF8FAFC),
                    modifier = Modifier.padding(bottom = 12.dp)
                )

                // 1. Overlay Permission Status
                PermissionStatusRow(
                    title = "Display over other apps (Overlay)",
                    description = "Required to host and draw the floating dot button on top of your screen.",
                    isGranted = hasOverlayPermission,
                    onGrantClick = onRequestOverlay
                )

                HorizontalDivider(color = Color(0xFF334155), thickness = 1.dp, modifier = Modifier.padding(vertical = 12.dp))

                // 2. Notification Permission Status (Android 13+)
                PermissionStatusRow(
                    title = "Post Notifications",
                    description = "Required on modern Android to display the foreground controller notification.",
                    isGranted = hasNotificationPermission,
                    onGrantClick = onRequestNotification
                )

                HorizontalDivider(color = Color(0xFF334155), thickness = 1.dp, modifier = Modifier.padding(vertical = 12.dp))

                // 3. Accessibility Service Status (Required)
                PermissionStatusRow(
                    title = "Accessibility Service (Required)",
                    description = "Required for system shortcuts (Back, Home, Recents) and zero-screenshot Screen Text Copy & Screen Translate.",
                    isGranted = hasAccessibilityPermission,
                    onGrantClick = onRequestAccessibility
                )
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        // Service Controller Interaction Card
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .border(
                    1.dp,
                    if (isServiceRunning) Color(0xFF059669) else Color(0xFF334155),
                    RoundedCornerShape(16.dp)
                )
                .testTag("service_status_card"),
            colors = CardDefaults.cardColors(
                containerColor = if (isServiceRunning) Color(0xFF064E3B) else Color(0xFF1E293B)
            ),
            shape = RoundedCornerShape(16.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = if (isServiceRunning) "The floating assistant is currently active on your screen" else "Start the Floating Shortcuts assistant",
                    style = MaterialTheme.typography.bodyLarge,
                    color = Color(0xFFE2E8F0),
                    modifier = Modifier.padding(bottom = 14.dp)
                )

                val activeAccent = remember(dotColor) { Color(android.graphics.Color.parseColor(dotColor)) }
                Surface(
                    color = Color(0xFF0F172A).copy(alpha = 0.55f),
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, Color(0xFF334155).copy(alpha = 0.8f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 16.dp)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 10.dp)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .defaultMinSize(minHeight = 48.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                                Text(
                                    text = "Floating Dot",
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = Color(0xFFF8FAFC)
                                )
                                Text(
                                    text = "Show movable floating dot overlay",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Color(0xFF94A3B8)
                                )
                            }
                            Switch(
                                checked = dotEnabled,
                                onCheckedChange = { isChecked ->
                                    dotEnabled = isChecked
                                    prefs.edit().putBoolean("floating_dot_enabled", isChecked).apply()
                                    onSyncOverlayToggles(isChecked, sidebarEnabled)
                                },
                                colors = SwitchDefaults.colors(
                                    checkedThumbColor = Color.Black,
                                    checkedTrackColor = activeAccent
                                ),
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .testTag("switch_floating_dot")
                            )
                        }

                        HorizontalDivider(
                            color = Color(0xFF334155).copy(alpha = 0.7f),
                            thickness = 1.dp,
                            modifier = Modifier.padding(vertical = 6.dp)
                        )

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .defaultMinSize(minHeight = 48.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                                Text(
                                    text = "Edge Sidebar",
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = Color(0xFFF8FAFC)
                                )
                                Text(
                                    text = "Show swipeable edge sidebar handle",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Color(0xFF94A3B8)
                                )
                            }
                            Switch(
                                checked = sidebarEnabled,
                                onCheckedChange = { isChecked ->
                                    sidebarEnabled = isChecked
                                    prefs.edit().putBoolean("sidebar_enabled", isChecked).apply()
                                    onSyncOverlayToggles(dotEnabled, isChecked)
                                },
                                colors = SwitchDefaults.colors(
                                    checkedThumbColor = Color.Black,
                                    checkedTrackColor = activeAccent
                                ),
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .testTag("switch_edge_sidebar")
                            )
                        }

                        HorizontalDivider(
                            color = Color(0xFF334155).copy(alpha = 0.7f),
                            thickness = 1.dp,
                            modifier = Modifier.padding(vertical = 6.dp)
                        )

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .defaultMinSize(minHeight = 48.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                                Text(
                                    text = "Lock Position",
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = Color(0xFFF8FAFC)
                                )
                                Text(
                                    text = "Freeze Dot & Sidebar so dragging runs swipe gestures",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Color(0xFF94A3B8)
                                )
                            }
                            Switch(
                                checked = dotPositionLocked,
                                onCheckedChange = { isChecked ->
                                    dotPositionLocked = isChecked
                                    prefs.edit().putBoolean("dot_position_locked", isChecked).apply()
                                    updateServiceStyle()
                                },
                                colors = SwitchDefaults.colors(
                                    checkedThumbColor = Color.Black,
                                    checkedTrackColor = activeAccent
                                ),
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .testTag("switch_lock_position")
                            )
                        }

                        HorizontalDivider(
                            color = Color(0xFF334155).copy(alpha = 0.7f),
                            thickness = 1.dp,
                            modifier = Modifier.padding(vertical = 6.dp)
                        )

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .defaultMinSize(minHeight = 48.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                                Text(
                                    text = "Pause Accessibility",
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = Color(0xFFF8FAFC)
                                )
                                Text(
                                    text = "Pause accessibility features & auto-hiding without system settings",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Color(0xFF94A3B8)
                                )
                            }
                            Switch(
                                checked = a11yPaused,
                                onCheckedChange = { isChecked ->
                                    a11yPaused = isChecked
                                    SmartDotAccessibilityService.setUserPaused(context, isChecked)
                                    updateServiceStyle()
                                },
                                colors = SwitchDefaults.colors(
                                    checkedThumbColor = Color.Black,
                                    checkedTrackColor = activeAccent
                                ),
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .testTag("switch_pause_accessibility")
                            )
                        }
                    }
                }

                Button(
                    onClick = onToggleService,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (isServiceRunning) Color(0xFFE11D48) else Color(0xFF06B6D4),
                        contentColor = Color.White
                    ),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp)
                        .testTag("toggle_service_button")
                ) {
                    Icon(
                        imageVector = if (isServiceRunning) Icons.Default.Warning else Icons.Default.PlayArrow,
                        contentDescription = null
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = if (isServiceRunning) "STOP FLOATING SERVICE" else "ACTIVATE FLOATING SERVICE",
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 1.sp
                    )
                }

                if (isServiceRunning) {
                    Text(
                        text = "Tip: Both Floating Dot and Edge Sidebar open the exact same shortcuts, apps in floating windows, Screen Text Copy, and Screen Translate.",
                        style = MaterialTheme.typography.labelSmall,
                        color = Color(0xFFA7F3D0),
                        modifier = Modifier.padding(top = 10.dp)
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        // 1. Simplified Dot Settings Card
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .border(1.dp, Color(0xFF334155), RoundedCornerShape(16.dp)),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF1E293B)),
            shape = RoundedCornerShape(16.dp)
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = "Dot Settings",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = Color(0xFFF8FAFC)
                )
                Text(
                    text = "Customize physical accent color, shapes, and transparency.",
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFF64748B),
                    modifier = Modifier.padding(bottom = 12.dp)
                )

                Text(
                    text = "Vibrant Color Palette:",
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color(0xFF94A3B8),
                    modifier = Modifier.padding(bottom = 8.dp)
                )

                val colorsPalette = listOf(
                    Pair("#00E5FF", "Cyan"),
                    Pair("#A855F7", "Purple"),
                    Pair("#10B981", "Emerald"),
                    Pair("#F59E0B", "Amber"),
                    Pair("#EF4444", "Crimson"),
                    Pair("#EC4899", "Pink"),
                    Pair("#84CC16", "Lime"),
                    Pair("#F97316", "Orange"),
                    Pair("#FFFFFF", "White"),
                    Pair("#3B82F6", "Blue")
                )

                Column(
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    colorsPalette.chunked(5).forEach { rowColors ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            rowColors.forEach { (hex, shortName) ->
                                val isSelected = dotColor.equals(hex, ignoreCase = true)
                                val borderColor = if (isSelected) Color.White else Color.Transparent
                                Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    modifier = Modifier.clickable {
                                        dotColor = hex
                                        prefs.edit().putString("dot_color", hex).apply()
                                        updateServiceStyle()
                                    }
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(36.dp)
                                            .clip(CircleShape)
                                            .background(Color(android.graphics.Color.parseColor(hex)))
                                            .border(2.dp, borderColor, CircleShape)
                                    )
                                    Spacer(modifier = Modifier.height(3.dp))
                                    Text(
                                        text = shortName,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (isSelected) Color(android.graphics.Color.parseColor(hex)) else Color(0xFF64748B),
                                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal
                                    )
                                }
                            }
                        }
                    }
                }

                Divider(color = Color(0xFF334155), modifier = Modifier.padding(vertical = 12.dp))

                // Compact Dot Style Selector
                var styleMenuExpanded by remember { mutableStateOf(false) }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Dot Shape Style",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFFF8FAFC)
                        )
                        Text(
                            text = "Compact handle visual format.",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFF64748B)
                        )
                    }
                    Box {
                        Text(
                            text = dotStyle,
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(Color(0xFF334155))
                                .clickable { styleMenuExpanded = true }
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                            color = Color.White,
                            fontWeight = FontWeight.Bold,
                            style = MaterialTheme.typography.labelMedium
                        )
                        DropdownMenu(
                            expanded = styleMenuExpanded,
                            onDismissRequest = { styleMenuExpanded = false },
                            modifier = Modifier.background(Color(0xFF1E293B)).border(1.dp, Color(0xFF334155))
                        ) {
                            listOf("Normal Circle", "Vertical Line", "Three Dots", "Small Pill", "Rounded Bar").forEach { styleOption ->
                                DropdownMenuItem(
                                    text = { Text(styleOption, color = Color.White) },
                                    onClick = {
                                        dotStyle = styleOption
                                        prefs.edit().putString("dot_style", styleOption).apply()
                                        updateServiceStyle()
                                        styleMenuExpanded = false
                                    }
                                )
                            }
                        }
                    }
                }

                HorizontalDivider(color = Color(0xFF334155), thickness = 1.dp, modifier = Modifier.padding(vertical = 12.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(text = "Dot Size", style = MaterialTheme.typography.bodyMedium, color = Color(0xFF94A3B8))
                    Text(text = "${dotSize} dp", style = MaterialTheme.typography.bodyMedium, color = Color(android.graphics.Color.parseColor(dotColor)), fontWeight = FontWeight.Bold)
                }
                Slider(
                    value = dotSize.toFloat(),
                    onValueChange = { newValue ->
                        dotSize = newValue.roundToInt()
                    },
                    onValueChangeFinished = {
                        prefs.edit().putInt("dot_size", dotSize).apply()
                        updateServiceStyle()
                    },
                    valueRange = 32f..96f,
                    colors = SliderDefaults.colors(
                        thumbColor = Color(android.graphics.Color.parseColor(dotColor)),
                        activeTrackColor = Color(android.graphics.Color.parseColor(dotColor)),
                        inactiveTrackColor = Color(0xFF475569)
                    )
                )

                Spacer(modifier = Modifier.height(10.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(text = "Dot Idle Transparency", style = MaterialTheme.typography.bodyMedium, color = Color(0xFF94A3B8))
                    Text(text = "${(dotOpacity * 100).toInt()}%", style = MaterialTheme.typography.bodyMedium, color = Color(android.graphics.Color.parseColor(dotColor)), fontWeight = FontWeight.Bold)
                }
                Slider(
                    value = dotOpacity,
                    onValueChange = { newValue ->
                        dotOpacity = newValue
                    },
                    onValueChangeFinished = {
                        prefs.edit().putFloat("dot_transparency", dotOpacity).apply()
                        updateServiceStyle()
                    },
                    valueRange = 0.25f..1.0f,
                    colors = SliderDefaults.colors(
                        thumbColor = Color(android.graphics.Color.parseColor(dotColor)),
                        activeTrackColor = Color(android.graphics.Color.parseColor(dotColor)),
                        inactiveTrackColor = Color(0xFF475569)
                    )
                )
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        // 2. Sidebar Settings Card
        var sidebarEdge by remember { mutableStateOf(prefs.getString("sidebar_edge", "Right") ?: "Right") }
        var sidebarHeight by remember { mutableStateOf(prefs.getInt("sidebar_height", 130)) }
        var sidebarWidth by remember { mutableStateOf(prefs.getInt("sidebar_width", 14).coerceIn(3, 16)) }
        var sidebarOpacity by remember { mutableStateOf(prefs.getInt("sidebar_opacity", 70)) }
        var touchSensitivity by remember { mutableStateOf(prefs.getInt("sidebar_touch_sensitivity", 85)) }
        var menuAnimSpeedMs by remember { mutableStateOf(prefs.getInt("menu_anim_speed_ms", 160)) }
        var sidebarStyle by remember { mutableStateOf(prefs.getString("sidebar_style", "Capsule") ?: "Capsule") }
        var sidebarAutoHide by remember { mutableStateOf(prefs.getBoolean("sidebar_autohide", false)) }

        Card(
            modifier = Modifier
                .fillMaxWidth()
                .border(1.dp, Color(0xFF334155), RoundedCornerShape(16.dp)),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF1E293B)),
            shape = RoundedCornerShape(16.dp)
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = "Sidebar Utility",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = Color(0xFFF8FAFC)
                )
                Text(
                    text = "Access cleanly aligned sidebar shortcut panels by swiping or tapping its edge.",
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFF64748B),
                    modifier = Modifier.padding(bottom = 12.dp)
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Enable Sidebar Handle",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFFF8FAFC)
                        )
                        Text(
                            text = "Render edge handle to open utility shortcuts.",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFF64748B)
                        )
                    }
                    Switch(
                        checked = sidebarEnabled,
                        onCheckedChange = { isChecked ->
                            sidebarEnabled = isChecked
                            prefs.edit().putBoolean("sidebar_enabled", isChecked).apply()
                            onSyncOverlayToggles(dotEnabled, isChecked)
                        }
                    )
                }

                if (sidebarEnabled) {
                    Divider(color = Color(0xFF334155), modifier = Modifier.padding(vertical = 12.dp))

                    Text(
                        text = "Edge Placement Position",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Bold,
                        color = Color(0xFFF8FAFC),
                        modifier = Modifier.padding(bottom = 8.dp)
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        listOf("Left", "Right").forEach { edge ->
                            val isSelected = sidebarEdge == edge
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier
                                    .weight(1f)
                                    .height(38.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(if (isSelected) Color(android.graphics.Color.parseColor(dotColor)) else Color(0xFF334155))
                                    .clickable {
                                        sidebarEdge = edge
                                        prefs.edit().putString("sidebar_edge", edge).apply()
                                        updateServiceStyle()
                                    }
                            ) {
                                Text(
                                    text = "$edge Edge",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = if (isSelected) Color.Black else Color.White
                                )
                            }
                        }
                    }

                    Divider(color = Color(0xFF334155), modifier = Modifier.padding(vertical = 12.dp))

                    Text(
                        text = "Sidebar Style",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Bold,
                        color = Color(0xFFF8FAFC),
                        modifier = Modifier.padding(bottom = 8.dp)
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        listOf("Capsule", "Block", "Notch").forEach { styleOpt ->
                            val isSelected = sidebarStyle == styleOpt
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier
                                    .weight(1f)
                                    .height(38.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(if (isSelected) Color(android.graphics.Color.parseColor(dotColor)) else Color(0xFF334155))
                                    .clickable {
                                        sidebarStyle = styleOpt
                                        prefs.edit().putString("sidebar_style", styleOpt).apply()
                                        updateServiceStyle()
                                    }
                            ) {
                                Text(
                                    text = styleOpt,
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = if (isSelected) Color.Black else Color.White
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(16.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(text = "Sidebar Height", style = MaterialTheme.typography.bodyMedium, color = Color(0xFF94A3B8))
                        Text(text = "${sidebarHeight} dp", style = MaterialTheme.typography.bodyMedium, color = Color(android.graphics.Color.parseColor(dotColor)), fontWeight = FontWeight.Bold)
                    }
                    Slider(
                        value = sidebarHeight.toFloat(),
                        onValueChange = { sidebarHeight = it.roundToInt() },
                        onValueChangeFinished = {
                            prefs.edit().putInt("sidebar_height", sidebarHeight).apply()
                            updateServiceStyle()
                        },
                        valueRange = 50f..300f,
                        colors = SliderDefaults.colors(
                            thumbColor = Color(android.graphics.Color.parseColor(dotColor)),
                            activeTrackColor = Color(android.graphics.Color.parseColor(dotColor)),
                            inactiveTrackColor = Color(0xFF475569)
                        )
                    )

                    Spacer(modifier = Modifier.height(10.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(text = "Sidebar Width", style = MaterialTheme.typography.bodyMedium, color = Color(0xFF94A3B8))
                        Text(text = "${sidebarWidth} dp", style = MaterialTheme.typography.bodyMedium, color = Color(android.graphics.Color.parseColor(dotColor)), fontWeight = FontWeight.Bold)
                    }
                    Slider(
                        value = sidebarWidth.toFloat(),
                        onValueChange = { newVal ->
                            val newWidth = newVal.roundToInt().coerceIn(3, 16)
                            if (newWidth != sidebarWidth) {
                                sidebarWidth = newWidth
                                prefs.edit().putInt("sidebar_width", newWidth).apply()
                                updateServiceStyle()
                            }
                        },
                        onValueChangeFinished = {
                            prefs.edit().putInt("sidebar_width", sidebarWidth.coerceIn(3, 16)).apply()
                            updateServiceStyle()
                        },
                        valueRange = 3f..16f,
                        modifier = Modifier.testTag("slider_sidebar_width"),
                        colors = SliderDefaults.colors(
                            thumbColor = Color(android.graphics.Color.parseColor(dotColor)),
                            activeTrackColor = Color(android.graphics.Color.parseColor(dotColor)),
                            inactiveTrackColor = Color(0xFF475569)
                        )
                    )

                    Spacer(modifier = Modifier.height(10.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(text = "Sidebar Transparency", style = MaterialTheme.typography.bodyMedium, color = Color(0xFF94A3B8))
                        Text(
                            text = if (sidebarOpacity == 0) "0% (Invisible)" else "${sidebarOpacity}%",
                            style = MaterialTheme.typography.bodyMedium,
                            color = Color(android.graphics.Color.parseColor(dotColor)),
                            fontWeight = FontWeight.Bold
                        )
                    }
                    Slider(
                        value = sidebarOpacity.toFloat(),
                        onValueChange = { sidebarOpacity = it.roundToInt() },
                        onValueChangeFinished = {
                            prefs.edit().putInt("sidebar_opacity", sidebarOpacity).apply()
                            updateServiceStyle()
                        },
                        valueRange = 0f..100f,
                        modifier = Modifier.testTag("slider_sidebar_opacity"),
                        colors = SliderDefaults.colors(
                            thumbColor = Color(android.graphics.Color.parseColor(dotColor)),
                            activeTrackColor = Color(android.graphics.Color.parseColor(dotColor)),
                            inactiveTrackColor = Color(0xFF475569)
                        )
                    )

                    Spacer(modifier = Modifier.height(10.dp))

                    val sensitivityLabel = when {
                        touchSensitivity >= 80 -> "Ultra-High"
                        touchSensitivity >= 55 -> "High"
                        touchSensitivity >= 30 -> "Medium"
                        else -> "Low"
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(text = "Touch Sensitivity", style = MaterialTheme.typography.bodyMedium, color = Color(0xFF94A3B8))
                        Text(text = "$sensitivityLabel ($touchSensitivity%)", style = MaterialTheme.typography.bodyMedium, color = Color(android.graphics.Color.parseColor(dotColor)), fontWeight = FontWeight.Bold)
                    }
                    Slider(
                        value = touchSensitivity.toFloat(),
                        onValueChange = { touchSensitivity = it.roundToInt() },
                        onValueChangeFinished = {
                            val mappedLegacyDp = (22 + ((100 - touchSensitivity) * 0.25f)).roundToInt()
                            prefs.edit()
                                .putInt("sidebar_touch_sensitivity", touchSensitivity)
                                .putInt("sidebar_sensitivity", mappedLegacyDp)
                                .apply()
                            updateServiceStyle()
                        },
                        valueRange = 0f..100f,
                        modifier = Modifier.testTag("slider_touch_sensitivity"),
                        colors = SliderDefaults.colors(
                            thumbColor = Color(android.graphics.Color.parseColor(dotColor)),
                            activeTrackColor = Color(android.graphics.Color.parseColor(dotColor)),
                            inactiveTrackColor = Color(0xFF475569)
                        )
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(text = "Low", style = MaterialTheme.typography.labelSmall, color = Color(0xFF64748B))
                        Text(text = "Ultra-High", style = MaterialTheme.typography.labelSmall, color = Color(0xFF64748B))
                    }

                    Spacer(modifier = Modifier.height(12.dp))

                    val animLabel = when {
                        menuAnimSpeedMs <= 120 -> "Fast (${menuAnimSpeedMs}ms)"
                        menuAnimSpeedMs >= 260 -> "Slow (${menuAnimSpeedMs}ms)"
                        else -> "Smooth (${menuAnimSpeedMs}ms)"
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(text = "Menu Animation Speed", style = MaterialTheme.typography.bodyMedium, color = Color(0xFF94A3B8))
                        Text(text = animLabel, style = MaterialTheme.typography.bodyMedium, color = Color(android.graphics.Color.parseColor(dotColor)), fontWeight = FontWeight.Bold)
                    }
                    Slider(
                        value = menuAnimSpeedMs.toFloat(),
                        onValueChange = { menuAnimSpeedMs = it.roundToInt() },
                        onValueChangeFinished = {
                            prefs.edit().putInt("menu_anim_speed_ms", menuAnimSpeedMs).apply()
                            updateServiceStyle()
                        },
                        valueRange = 80f..350f,
                        modifier = Modifier.testTag("slider_menu_anim_speed"),
                        colors = SliderDefaults.colors(
                            thumbColor = Color(android.graphics.Color.parseColor(dotColor)),
                            activeTrackColor = Color(android.graphics.Color.parseColor(dotColor)),
                            inactiveTrackColor = Color(0xFF475569)
                        )
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(text = "Fast 80ms", style = MaterialTheme.typography.labelSmall, color = Color(0xFF64748B))
                        Text(text = "Slow 350ms", style = MaterialTheme.typography.labelSmall, color = Color(0xFF64748B))
                    }

                    Divider(color = Color(0xFF334155), modifier = Modifier.padding(vertical = 12.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Auto Hide Handle",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Bold,
                                color = Color(0xFFF8FAFC)
                            )
                            Text(
                                text = "Dim handle to 20% opacity when idle to save screen estate.",
                                style = MaterialTheme.typography.bodySmall,
                                color = Color(0xFF64748B)
                            )
                        }
                        Switch(
                            checked = sidebarAutoHide,
                            onCheckedChange = { isChecked ->
                                sidebarAutoHide = isChecked
                                prefs.edit().putBoolean("sidebar_autohide", isChecked).apply()
                                updateServiceStyle()
                            }
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        // 3. Simplified Popup Sizing Card
        val sizePresets = listOf("Small", "Medium", "Large", "Extra Large")
        var shortcutIconPreset by remember { mutableStateOf(prefs.getString("shortcut_icon_size_preset", "Medium") ?: "Medium") }
        var hideShortcutLabels by remember { mutableStateOf(prefs.getBoolean(FloatingService.PREF_HIDE_SHORTCUT_LABELS, false)) }

        Card(
            modifier = Modifier
                .fillMaxWidth()
                .border(1.dp, Color(0xFF334155), RoundedCornerShape(16.dp))
                .testTag("size_controls_card"),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF1E293B)),
            shape = RoundedCornerShape(16.dp)
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = "Popup HUD Dimensions",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = Color(0xFFF8FAFC)
                )
                Text(
                    text = "Configure square menu and shortcut icon visual scaling.",
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFF64748B),
                    modifier = Modifier.padding(bottom = 12.dp)
                )

                Text(
                    text = "Popup HUD Size Selection:",
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color(0xFF94A3B8),
                    modifier = Modifier.padding(bottom = 6.dp)
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    sizePresets.forEach { preset ->
                        val isSelected = menuSizePreset == preset
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .weight(1f)
                                .height(38.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (isSelected) Color(android.graphics.Color.parseColor(dotColor)) else Color(0xFF334155))
                                .clickable {
                                    menuSizePreset = preset
                                    val sizeDp = when (preset) {
                                        "Small" -> 250
                                        "Medium" -> 300
                                        "Large" -> 340
                                        "Extra Large" -> 380
                                        else -> 300
                                    }
                                    menuWidth = sizeDp
                                    menuHeight = sizeDp
                                    menuGridRows = 3
                                    prefs.edit().apply {
                                        putString("menu_size_preset", preset)
                                        putInt("menu_width_dp", sizeDp)
                                        putInt("menu_height_dp", sizeDp)
                                        putInt("menu_grid_rows", 3)
                                        putInt("menu_grid_cols", menuGridCols)
                                        apply()
                                    }
                                    val currentList = getShortcutsList(prefs)
                                    saveShortcutsList(prefs, currentList)
                                    updateServiceStyle()
                                }
                        ) {
                            Text(
                                text = preset,
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = if (isSelected) Color.Black else Color.White
                            )
                        }
                    }
                }

                Divider(color = Color(0xFF334155), modifier = Modifier.padding(vertical = 12.dp))

                Text(
                    text = "Menu Grid Columns (3, 4, or 5):",
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color(0xFF94A3B8),
                    modifier = Modifier.padding(bottom = 6.dp)
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    listOf(3, 4, 5).forEach { colsCount ->
                        val isSelected = menuGridCols == colsCount
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .weight(1f)
                                .height(38.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (isSelected) Color(android.graphics.Color.parseColor(dotColor)) else Color(0xFF334155))
                                .clickable {
                                    menuGridCols = colsCount
                                    prefs.edit().putInt("menu_grid_cols", colsCount).apply()
                                    val currentList = getShortcutsList(prefs)
                                    saveShortcutsList(prefs, currentList)
                                    updateServiceStyle()
                                }
                                .testTag("grid_cols_$colsCount")
                        ) {
                            Text(
                                text = "$colsCount Columns",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = if (isSelected) Color.Black else Color.White
                            )
                        }
                    }
                }

                Divider(color = Color(0xFF334155), modifier = Modifier.padding(vertical = 12.dp))

                Text(
                    text = "Shortcut Icon Size Option:",
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color(0xFF94A3B8),
                    modifier = Modifier.padding(bottom = 6.dp)
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf("Small", "Medium", "Large", "Extra Large").forEach { preset ->
                        val isSelected = shortcutIconPreset == preset
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .weight(1f)
                                .height(38.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (isSelected) Color(android.graphics.Color.parseColor(dotColor)) else Color(0xFF334155))
                                .clickable {
                                    shortcutIconPreset = preset
                                    prefs.edit().putString("shortcut_icon_size_preset", preset).apply()
                                    updateServiceStyle()
                                }
                        ) {
                            Text(
                                text = preset,
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = if (isSelected) Color.Black else Color.White
                            )
                        }
                    }
                }

                HorizontalDivider(color = Color(0xFF334155), thickness = 1.dp, modifier = Modifier.padding(vertical = 12.dp))

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = 48.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                        Text(
                            text = "Hide Shortcut Labels",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFFF8FAFC)
                        )
                        Text(
                            text = "Display clean icons only inside the floating shortcut grid",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFF94A3B8)
                        )
                    }
                    Switch(
                        checked = hideShortcutLabels,
                        onCheckedChange = { checked ->
                            hideShortcutLabels = checked
                            prefs.edit().putBoolean(FloatingService.PREF_HIDE_SHORTCUT_LABELS, checked).apply()
                            updateServiceStyle()
                        },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Color.Black,
                            checkedTrackColor = Color(android.graphics.Color.parseColor(dotColor))
                        ),
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("switch_hide_shortcut_labels")
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        // 4. Smart Hardware, AI Assistant Key & Persistence Card
        var shakeTorchEnabled by remember { mutableStateOf(prefs.getBoolean(FloatingService.PREF_SHAKE_TORCH_ENABLED, false)) }
        var shakeSensitivity by remember { mutableStateOf(prefs.getFloat(FloatingService.PREF_SHAKE_SENSITIVITY, 16f).coerceIn(12f, 36f)) }
        var backTapDoubleEnabled by remember { mutableStateOf(prefs.getBoolean(FloatingService.PREF_BACK_TAP_DOUBLE_ENABLED, false)) }
        var backTapDoubleAction by remember { mutableStateOf(prefs.getString(FloatingService.PREF_BACK_TAP_DOUBLE_ACTION, "screenshot") ?: "screenshot") }
        var backTapTripleEnabled by remember { mutableStateOf(prefs.getBoolean(FloatingService.PREF_BACK_TAP_TRIPLE_ENABLED, false)) }
        var backTapTripleAction by remember { mutableStateOf(prefs.getString(FloatingService.PREF_BACK_TAP_TRIPLE_ACTION, "flashlight") ?: "flashlight") }
        var activeBackTapPicker by remember { mutableStateOf<Int?>(null) } // 2 = double, 3 = triple
        var geminiApiKeyInput by remember { mutableStateOf(prefs.getString(AiAssistantHelper.PREF_GEMINI_API_KEY, "") ?: "") }
        val accentParseColor = Color(android.graphics.Color.parseColor(dotColor))

        Card(
            modifier = Modifier
                .fillMaxWidth()
                .border(1.dp, Color(0xFF334155), RoundedCornerShape(16.dp))
                .testTag("smart_features_card"),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF1E293B)),
            shape = RoundedCornerShape(16.dp)
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = "Smart Features & Persistence",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = Color(0xFFF8FAFC)
                )
                Text(
                    text = "Hardware triggers (locked-screen safe), AI assistant key, and background keep-alive.",
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFF64748B),
                    modifier = Modifier.padding(bottom = 12.dp)
                )

                // Shake-to-Torch Toggle
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = 48.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                        Text(
                            text = "Shake to Toggle Flashlight",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFFF8FAFC)
                        )
                        Text(
                            text = "Triple-shake phone firmly to toggle torch (zero vibration)",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFF94A3B8)
                        )
                    }
                    Switch(
                        checked = shakeTorchEnabled,
                        onCheckedChange = { checked ->
                            shakeTorchEnabled = checked
                            prefs.edit().putBoolean(FloatingService.PREF_SHAKE_TORCH_ENABLED, checked).apply()
                            updateServiceStyle()
                        },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Color.Black,
                            checkedTrackColor = accentParseColor
                        ),
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("switch_shake_torch")
                    )
                }

                Spacer(modifier = Modifier.height(10.dp))

                val shakeSensitivityLabel = when {
                    shakeSensitivity <= 18f -> "Gentle (${shakeSensitivity.roundToInt()})"
                    shakeSensitivity >= 28f -> "Hard (${shakeSensitivity.roundToInt()})"
                    else -> "Balanced (${shakeSensitivity.roundToInt()})"
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "Shake Sensitivity",
                        style = MaterialTheme.typography.bodyMedium,
                        color = Color(0xFF94A3B8)
                    )
                    Text(
                        text = shakeSensitivityLabel,
                        style = MaterialTheme.typography.bodyMedium,
                        color = accentParseColor,
                        fontWeight = FontWeight.Bold
                    )
                }
                Slider(
                    value = shakeSensitivity,
                    onValueChange = { shakeSensitivity = it.coerceIn(12f, 36f) },
                    onValueChangeFinished = {
                        prefs.edit().putFloat(FloatingService.PREF_SHAKE_SENSITIVITY, shakeSensitivity).apply()
                        updateServiceStyle()
                    },
                    valueRange = 12f..36f,
                    modifier = Modifier.testTag("slider_shake_sensitivity"),
                    colors = SliderDefaults.colors(
                        thumbColor = accentParseColor,
                        activeTrackColor = accentParseColor,
                        inactiveTrackColor = Color(0xFF475569)
                    )
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(text = "Gentle (12)", style = MaterialTheme.typography.labelSmall, color = Color(0xFF64748B))
                    Text(text = "Hard (36)", style = MaterialTheme.typography.labelSmall, color = Color(0xFF64748B))
                }

                HorizontalDivider(color = Color(0xFF334155), thickness = 1.dp, modifier = Modifier.padding(vertical = 12.dp))

                // Double-Tap Back Sensor Action
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = 48.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                        Text(
                            text = "Double-Tap Back",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFFF8FAFC)
                        )
                        Text(
                            text = "Tap the back of phone 2x (auto-disabled when locked)",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFF94A3B8)
                        )
                    }
                    Switch(
                        checked = backTapDoubleEnabled,
                        onCheckedChange = { checked ->
                            backTapDoubleEnabled = checked
                            prefs.edit().putBoolean(FloatingService.PREF_BACK_TAP_DOUBLE_ENABLED, checked).apply()
                            updateServiceStyle()
                        },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Color.Black,
                            checkedTrackColor = accentParseColor
                        ),
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("switch_back_tap_double")
                    )
                }
                OutlinedButton(
                    onClick = { activeBackTapPicker = 2 },
                    border = BorderStroke(1.dp, Color(0xFF334155)),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 6.dp)
                        .defaultMinSize(minHeight = 48.dp)
                        .testTag("btn_back_tap_double_action")
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("2x Tap Action:", style = MaterialTheme.typography.bodySmall, color = Color(0xFF94A3B8))
                        Text(
                            text = resolveShortcutShortLabel(backTapDoubleAction, prefs),
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Bold,
                            color = accentParseColor
                        )
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))

                // Triple-Tap Back Sensor Action
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = 48.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                        Text(
                            text = "Triple-Tap Back",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFFF8FAFC)
                        )
                        Text(
                            text = "Tap the back of phone 3x (auto-disabled when locked)",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFF94A3B8)
                        )
                    }
                    Switch(
                        checked = backTapTripleEnabled,
                        onCheckedChange = { checked ->
                            backTapTripleEnabled = checked
                            prefs.edit().putBoolean(FloatingService.PREF_BACK_TAP_TRIPLE_ENABLED, checked).apply()
                            updateServiceStyle()
                        },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Color.Black,
                            checkedTrackColor = accentParseColor
                        ),
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("switch_back_tap_triple")
                    )
                }
                OutlinedButton(
                    onClick = { activeBackTapPicker = 3 },
                    border = BorderStroke(1.dp, Color(0xFF334155)),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 6.dp)
                        .defaultMinSize(minHeight = 48.dp)
                        .testTag("btn_back_tap_triple_action")
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("3x Tap Action:", style = MaterialTheme.typography.bodySmall, color = Color(0xFF94A3B8))
                        Text(
                            text = resolveShortcutShortLabel(backTapTripleAction, prefs),
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Bold,
                            color = accentParseColor
                        )
                    }
                }

                if (activeBackTapPicker != null) {
                    val tapKind = activeBackTapPicker!!
                    val currentSelectedId = if (tapKind == 2) backTapDoubleAction else backTapTripleAction
                    val pickerActions = remember { getAllAvailableActions(prefs) }
                    AlertDialog(
                        onDismissRequest = { activeBackTapPicker = null },
                        containerColor = Color(0xFF1E293B),
                        title = {
                            Text(
                                text = if (tapKind == 2) "Select 2x Back-Tap Action" else "Select 3x Back-Tap Action",
                                color = Color.White,
                                fontWeight = FontWeight.Bold
                            )
                        },
                        text = {
                            Column(
                                modifier = Modifier
                                    .heightIn(max = 320.dp)
                                    .verticalScroll(rememberScrollState())
                            ) {
                                pickerActions.forEach { act ->
                                    val selected = act.id == currentSelectedId
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable {
                                                if (tapKind == 2) {
                                                    backTapDoubleAction = act.id
                                                    prefs.edit().putString(FloatingService.PREF_BACK_TAP_DOUBLE_ACTION, act.id).apply()
                                                } else {
                                                    backTapTripleAction = act.id
                                                    prefs.edit().putString(FloatingService.PREF_BACK_TAP_TRIPLE_ACTION, act.id).apply()
                                                }
                                                updateServiceStyle()
                                                activeBackTapPicker = null
                                            }
                                            .padding(vertical = 10.dp, horizontal = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(act.name, color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                                            Text(act.description, color = Color(0xFF94A3B8), fontSize = 11.sp)
                                        }
                                        if (selected) {
                                            Icon(Icons.Default.CheckCircle, contentDescription = null, tint = accentParseColor, modifier = Modifier.size(18.dp))
                                        }
                                    }
                                    HorizontalDivider(color = Color(0xFF334155), thickness = 0.5.dp)
                                }
                            }
                        },
                        confirmButton = {
                            TextButton(onClick = { activeBackTapPicker = null }) {
                                Text("CLOSE", color = accentParseColor)
                            }
                        }
                    )
                }

                HorizontalDivider(color = Color(0xFF334155), thickness = 1.dp, modifier = Modifier.padding(vertical = 12.dp))

                // AI Assistant Gemini API Key (Optional)
                Text(
                    text = "AI Assistant Gemini API Key (Optional)",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Bold,
                    color = Color(0xFFF8FAFC)
                )
                Text(
                    text = "Enter a free Google Gemini API key for built-in Ask AI & Screen Summary, or leave empty to open Gemini / ChatGPT web.",
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFF94A3B8),
                    modifier = Modifier.padding(top = 2.dp, bottom = 8.dp)
                )
                OutlinedTextField(
                    value = geminiApiKeyInput,
                    onValueChange = { geminiApiKeyInput = it },
                    placeholder = { Text("Paste free Gemini API key (optional)", color = Color(0xFF64748B), fontSize = 12.sp) },
                    singleLine = true,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = Color.White,
                        unfocusedTextColor = Color.White,
                        focusedBorderColor = accentParseColor,
                        unfocusedBorderColor = Color(0xFF475569),
                        focusedContainerColor = Color(0xFF0F172A),
                        unfocusedContainerColor = Color(0xFF0F172A)
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("input_gemini_api_key")
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = {
                            prefs.edit().putString(AiAssistantHelper.PREF_GEMINI_API_KEY, geminiApiKeyInput.trim()).apply()
                            Toast.makeText(context, "AI API key saved.", Toast.LENGTH_SHORT).show()
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = accentParseColor, contentColor = Color.Black),
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier
                            .weight(1f)
                            .height(42.dp)
                            .testTag("btn_save_gemini_key")
                    ) {
                        Text("Save AI Key", fontWeight = FontWeight.Bold, fontSize = 12.sp)
                    }
                    OutlinedButton(
                        onClick = {
                            geminiApiKeyInput = ""
                            prefs.edit().remove(AiAssistantHelper.PREF_GEMINI_API_KEY).apply()
                            Toast.makeText(context, "Cleared AI key (using web fallback).", Toast.LENGTH_SHORT).show()
                        },
                        border = BorderStroke(1.dp, Color(0xFF475569)),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFFCBD5E1)),
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier.height(42.dp)
                    ) {
                        Text("Clear", fontSize = 12.sp)
                    }
                }

                HorizontalDivider(color = Color(0xFF334155), thickness = 1.dp, modifier = Modifier.padding(vertical = 12.dp))

                // Battery Optimization & Realme Auto-Launch Persistence
                Text(
                    text = "Unkillable Background Persistence",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Bold,
                    color = Color(0xFFF8FAFC)
                )
                Text(
                    text = "Keep Edge Sidebar & Floating Dot alive after reboot and prevent Realme battery killing.",
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFF94A3B8),
                    modifier = Modifier.padding(top = 2.dp, bottom = 8.dp)
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = {
                            val batteryIntent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                                data = Uri.parse("package:${context.packageName}")
                            }
                            val launched = runCatching {
                                context.startActivity(batteryIntent)
                                true
                            }.getOrDefault(false)
                            if (!launched) {
                                runCatching {
                                    context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                                }.onFailure {
                                    Toast.makeText(context, "Open Battery settings to disable optimization.", Toast.LENGTH_SHORT).show()
                                }
                            }
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF0284C7), contentColor = Color.White),
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier
                            .weight(1f)
                            .defaultMinSize(minHeight = 48.dp)
                            .testTag("btn_ignore_battery_opt")
                    ) {
                        Text("Keep Alive / Battery", fontWeight = FontWeight.Bold, fontSize = 11.sp)
                    }

                    OutlinedButton(
                        onClick = {
                            val oemCandidates = listOf(
                                Intent().apply {
                                    setClassName("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity")
                                },
                                Intent().apply {
                                    setClassName("com.coloros.safecenter", "com.coloros.safecenter.startupapp.StartupAppListActivity")
                                },
                                Intent().apply {
                                    setClassName("com.oplus.battery", "com.oplus.powermanager.fuelgaue.PowerControlActivity")
                                },
                                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
                            )
                            var opened = false
                            for (candidate in oemCandidates) {
                                val ok = runCatching {
                                    context.startActivity(candidate)
                                    true
                                }.getOrDefault(false)
                                if (ok) {
                                    opened = true
                                    break
                                }
                            }
                            if (!opened) {
                                Toast.makeText(context, "Auto-Launch settings not found.", Toast.LENGTH_SHORT).show()
                            }
                        },
                        border = BorderStroke(1.dp, accentParseColor),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = accentParseColor),
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier
                            .weight(1f)
                            .defaultMinSize(minHeight = 48.dp)
                            .testTag("btn_realme_autolaunch")
                    ) {
                        Text("Realme Auto-Launch", fontWeight = FontWeight.Bold, fontSize = 11.sp)
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        // 4b. Notes Backup & Restore (Local JSON + Share / Google Drive / Gmail)
        val backupScope = rememberCoroutineScope()
        var isBackupBusy by remember { mutableStateOf(false) }
        var backupStatusText by remember { mutableStateOf<String?>(null) }
        val importJsonLauncher = rememberLauncherForActivityResult(
            contract = ActivityResultContracts.OpenDocument()
        ) { uri ->
            if (uri != null) {
                isBackupBusy = true
                backupScope.launch {
                    val res = withContext(Dispatchers.IO) {
                        val dao = SmartDotDatabase.getDatabase(context).smartDotDao()
                        NotesBackupManager.importNotesFromUri(context, uri, dao)
                    }
                    isBackupBusy = false
                    res.onSuccess { imp ->
                        val msg = "Imported ${imp.importedCount} new note(s) (${imp.totalInFile} in file)"
                        backupStatusText = msg
                        Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                    }.onFailure { err ->
                        Toast.makeText(context, "Import failed: ${err.localizedMessage}", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

        Card(
            modifier = Modifier
                .fillMaxWidth()
                .border(1.dp, Color(0xFF334155), RoundedCornerShape(16.dp))
                .testTag("notes_backup_card"),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF1E293B)),
            shape = RoundedCornerShape(16.dp)
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = "Notes Backup & Restore (JSON)",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = Color(0xFFF8FAFC)
                )
                Text(
                    text = backupStatusText
                        ?: "Export Floating Notes to Documents/${NotesBackupManager.BACKUP_FILE_NAME}, restore from JSON, or share directly to Google Drive or Gmail.",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (backupStatusText != null) Color(0xFF34D399) else Color(0xFF94A3B8),
                    modifier = Modifier.padding(top = 4.dp, bottom = 12.dp)
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = {
                            isBackupBusy = true
                            backupScope.launch {
                                val res = withContext(Dispatchers.IO) {
                                    val dao = SmartDotDatabase.getDatabase(context).smartDotDao()
                                    NotesBackupManager.exportNotesToDocuments(context, dao)
                                }
                                isBackupBusy = false
                                res.onSuccess { exp ->
                                    val msg = "Exported ${exp.count} note(s) to ${exp.locationLabel}"
                                    backupStatusText = msg
                                    Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                                }.onFailure { err ->
                                    Toast.makeText(context, "Export failed: ${err.localizedMessage}", Toast.LENGTH_SHORT).show()
                                }
                            }
                        },
                        enabled = !isBackupBusy,
                        colors = ButtonDefaults.buttonColors(containerColor = accentParseColor, contentColor = Color.Black),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier
                            .weight(1f)
                            .defaultMinSize(minHeight = 48.dp)
                            .testTag("btn_notes_export_json")
                    ) {
                        Text("Export JSON", fontWeight = FontWeight.Bold, fontSize = 12.sp)
                    }

                    OutlinedButton(
                        onClick = {
                            isBackupBusy = true
                            backupScope.launch {
                                val res = withContext(Dispatchers.IO) {
                                    val dao = SmartDotDatabase.getDatabase(context).smartDotDao()
                                    NotesBackupManager.importNotesFromDocuments(context, dao)
                                }
                                isBackupBusy = false
                                res.onSuccess { imp ->
                                    val msg = "Restored ${imp.importedCount} new note(s) from Documents"
                                    backupStatusText = msg
                                    Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                                }.onFailure { err ->
                                    Toast.makeText(context, err.localizedMessage ?: "Restore failed", Toast.LENGTH_SHORT).show()
                                }
                            }
                        },
                        enabled = !isBackupBusy,
                        border = BorderStroke(1.dp, accentParseColor),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = accentParseColor),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier
                            .weight(1f)
                            .defaultMinSize(minHeight = 48.dp)
                            .testTag("btn_notes_restore_docs")
                    ) {
                        Text("Restore Docs", fontWeight = FontWeight.Bold, fontSize = 12.sp)
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = {
                            importJsonLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
                        },
                        enabled = !isBackupBusy,
                        border = BorderStroke(1.dp, Color(0xFF475569)),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFFE2E8F0)),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier
                            .weight(1f)
                            .defaultMinSize(minHeight = 48.dp)
                            .testTag("btn_notes_import_file")
                    ) {
                        Text("Import File...", fontWeight = FontWeight.Bold, fontSize = 12.sp)
                    }

                    OutlinedButton(
                        onClick = {
                            isBackupBusy = true
                            backupScope.launch {
                                val res = withContext(Dispatchers.IO) {
                                    val dao = SmartDotDatabase.getDatabase(context).smartDotDao()
                                    NotesBackupManager.createShareBackupIntent(context, dao)
                                }
                                isBackupBusy = false
                                res.onSuccess { shareIntent ->
                                    runCatching { context.startActivity(shareIntent) }
                                        .onFailure {
                                            Toast.makeText(context, "No share app available.", Toast.LENGTH_SHORT).show()
                                        }
                                }.onFailure { err ->
                                    Toast.makeText(context, "Share failed: ${err.localizedMessage}", Toast.LENGTH_SHORT).show()
                                }
                            }
                        },
                        enabled = !isBackupBusy,
                        border = BorderStroke(1.dp, Color(0xFF34D399)),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFF34D399)),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier
                            .weight(1f)
                            .defaultMinSize(minHeight = 48.dp)
                            .testTag("btn_notes_share_backup")
                    ) {
                        Text("Share / Drive", fontWeight = FontWeight.Bold, fontSize = 12.sp)
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        // UNIFIED COMPACT CUSTOM SHORTCUTS CARD (Replaces old Customize Shortcuts card)
        var activeSlotIndex by remember { mutableStateOf(-1) }
        var showSelectorDialog by remember { mutableStateOf(false) }
        var selectedCategoryFilter by remember { mutableStateOf("All") }
        var customIntentUriInput by remember {
            mutableStateOf(prefs.getString(InAppShortcutLauncher.PREF_CUSTOM_INTENT_URI, "") ?: "")
        }

        val shortcutsList = remember {
            mutableStateListOf<String>().apply {
                addAll(getShortcutsList(prefs))
            }
        }

        val swapShortcuts: (Int, Int) -> Unit = { i1, i2 ->
            if (i1 in shortcutsList.indices && i2 in shortcutsList.indices) {
                val temp = shortcutsList[i1]
                shortcutsList[i1] = shortcutsList[i2]
                shortcutsList[i2] = temp
                saveShortcutsList(prefs, shortcutsList)
                updateServiceStyle()
            }
        }

        Card(
            modifier = Modifier
                .fillMaxWidth()
                .border(1.dp, Color(0xFF334155), RoundedCornerShape(16.dp))
                .testTag("shortcuts_config_card"),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF1E293B)),
            shape = RoundedCornerShape(16.dp)
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Custom Shortcuts",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = Color(0xFFF8FAFC)
                    )

                    val resetDefaults = {
                        val defaultList = listOf(
                            "home", "back", "recent_apps", "screenshot",
                            "flashlight", "wifi", "bluetooth", "open_app_drawer",
                            "settings", "calculator", "chrome"
                        )
                        shortcutsList.clear()
                        shortcutsList.addAll(defaultList)
                        saveShortcutsList(prefs, defaultList)
                        menuSizePreset = "Medium"
                        menuWidth = 300
                        menuHeight = 300
                        menuGridRows = 3
                        menuGridCols = 3
                        prefs.edit().apply {
                            putString("menu_size_preset", "Medium")
                            putInt("menu_width_dp", 300)
                            putInt("menu_height_dp", 300)
                            putInt("menu_grid_rows", 3)
                            putInt("menu_grid_cols", 3)
                            apply()
                        }
                        updateServiceStyle()
                        Toast.makeText(context, "Customizations reset to defaults", Toast.LENGTH_SHORT).show()
                    }

                    IconButton(
                        onClick = resetDefaults,
                        modifier = Modifier.size(32.dp).testTag("reset_to_default_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = "Reset to Default Layout",
                            tint = Color(android.graphics.Color.parseColor(dotColor))
                        )
                    }
                }

                Text(
                    text = "Tap any shortcut chip below to swap, reorder, or remove. Supports System, Apps, AI & In-App Deep Links.",
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFF94A3B8),
                    modifier = Modifier.padding(bottom = 12.dp)
                )

                // Compact 3-column pill grid (replaces bulky vertical list)
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    shortcutsList.withIndex().chunked(3).forEach { rowEntries ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            rowEntries.forEach { indexed ->
                                val idx = indexed.index
                                val shortcutId = indexed.value
                                val label = getActionName(shortcutId, prefs)
                                Surface(
                                    color = Color(0xFF0F172A),
                                    shape = RoundedCornerShape(10.dp),
                                    border = BorderStroke(1.dp, Color(0xFF334155)),
                                    modifier = Modifier
                                        .weight(1f)
                                        .defaultMinSize(minHeight = 48.dp)
                                        .clickable {
                                            activeSlotIndex = idx
                                            selectedCategoryFilter = "All"
                                            showSelectorDialog = true
                                        }
                                        .testTag("custom_shortcut_chip_$idx")
                                ) {
                                    Column(
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.Center,
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 8.dp)
                                    ) {
                                        Text(
                                            text = "${idx + 1}. $label",
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = FontWeight.Bold,
                                            color = Color(0xFFF8FAFC),
                                            maxLines = 1,
                                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = "Edit",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = Color(android.graphics.Color.parseColor(dotColor)),
                                            fontSize = 10.sp
                                        )
                                    }
                                }
                            }
                            repeat(3 - rowEntries.size) {
                                Spacer(modifier = Modifier.weight(1f))
                            }
                        }
                    }
                }

                // Inline Custom URL / Intent URI quick config for the "custom_url_intent" In-App Shortcut
                Spacer(modifier = Modifier.height(12.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedTextField(
                        value = customIntentUriInput,
                        onValueChange = { customIntentUriInput = it },
                        placeholder = { Text("Custom URL / Intent URI (https://...)", color = Color(0xFF64748B), fontSize = 11.sp) },
                        singleLine = true,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = Color.White,
                            unfocusedTextColor = Color.White,
                            focusedBorderColor = Color(android.graphics.Color.parseColor(dotColor)),
                            unfocusedBorderColor = Color(0xFF475569),
                            focusedContainerColor = Color(0xFF0F172A),
                            unfocusedContainerColor = Color(0xFF0F172A)
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .testTag("input_custom_intent_uri")
                    )
                    Button(
                        onClick = {
                            prefs.edit().putString(InAppShortcutLauncher.PREF_CUSTOM_INTENT_URI, customIntentUriInput.trim()).apply()
                            Toast.makeText(context, "Custom URL / Intent saved.", Toast.LENGTH_SHORT).show()
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color(0xFF334155),
                            contentColor = Color.White
                        ),
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("btn_save_custom_uri")
                    ) {
                        Text("Save", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                }

                // Direct WhatsApp Chat / Meta AI Shortcut Builder
                var customWaTitleInput by remember { mutableStateOf("") }
                var customWaPhoneInput by remember { mutableStateOf("") }
                val customWaShortcuts = remember {
                    mutableStateListOf<CustomWhatsAppShortcut>().apply {
                        addAll(getCustomWhatsAppShortcuts(prefs))
                    }
                }
                val builderAccent = Color(android.graphics.Color.parseColor(dotColor))

                Spacer(modifier = Modifier.height(14.dp))
                Surface(
                    color = Color(0xFF0F172A),
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, Color(0xFF334155)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("custom_wa_builder_card")
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text(
                            text = "Direct WhatsApp Chat / Meta AI",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            color = builderAccent
                        )
                        Text(
                            text = "Create 1-tap shortcuts to any WhatsApp chat or Meta AI inside Floating WhatsApp.",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFF94A3B8),
                            modifier = Modifier.padding(top = 2.dp, bottom = 8.dp)
                        )
                        OutlinedTextField(
                            value = customWaTitleInput,
                            onValueChange = { customWaTitleInput = it },
                            placeholder = { Text("Shortcut Title (e.g. Meta AI, Work Chat)", color = Color(0xFF64748B), fontSize = 11.sp) },
                            singleLine = true,
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedTextColor = Color.White,
                                unfocusedTextColor = Color.White,
                                focusedBorderColor = builderAccent,
                                unfocusedBorderColor = Color(0xFF475569),
                                focusedContainerColor = Color(0xFF1E293B),
                                unfocusedContainerColor = Color(0xFF1E293B)
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("input_custom_wa_title")
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            OutlinedTextField(
                                value = customWaPhoneInput,
                                onValueChange = { customWaPhoneInput = it },
                                placeholder = { Text("Phone + Country Code (e.g. 13135550002)", color = Color(0xFF64748B), fontSize = 11.sp) },
                                singleLine = true,
                                colors = OutlinedTextFieldDefaults.colors(
                                    focusedTextColor = Color.White,
                                    unfocusedTextColor = Color.White,
                                    focusedBorderColor = builderAccent,
                                    unfocusedBorderColor = Color(0xFF475569),
                                    focusedContainerColor = Color(0xFF1E293B),
                                    unfocusedContainerColor = Color(0xFF1E293B)
                                ),
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("input_custom_wa_phone")
                            )
                            Button(
                                onClick = {
                                    val saved = saveCustomWhatsAppShortcut(prefs, customWaTitleInput, customWaPhoneInput)
                                    if (saved == null) {
                                        Toast.makeText(context, "Enter both a title and valid phone number.", Toast.LENGTH_SHORT).show()
                                    } else {
                                        customWaShortcuts.clear()
                                        customWaShortcuts.addAll(getCustomWhatsAppShortcuts(prefs))
                                        if (!shortcutsList.contains(saved.id)) {
                                            shortcutsList.add(saved.id)
                                            saveShortcutsList(prefs, shortcutsList)
                                            updateServiceStyle()
                                        }
                                        customWaTitleInput = ""
                                        customWaPhoneInput = ""
                                        Toast.makeText(context, "Added ${saved.title} WhatsApp shortcut", Toast.LENGTH_SHORT).show()
                                    }
                                },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = builderAccent,
                                    contentColor = Color.Black
                                ),
                                shape = RoundedCornerShape(8.dp),
                                modifier = Modifier
                                    .height(48.dp)
                                    .testTag("btn_save_custom_wa")
                            ) {
                                Text("Save & Add", fontSize = 11.5.sp, fontWeight = FontWeight.Bold)
                            }
                        }

                        if (customWaShortcuts.isNotEmpty()) {
                            Spacer(modifier = Modifier.height(8.dp))
                            customWaShortcuts.forEach { item ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 3.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = item.title,
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.SemiBold,
                                            color = Color.White
                                        )
                                        Text(
                                            text = "+${item.phoneDigits}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = Color(0xFF94A3B8)
                                        )
                                    }
                                    if (!shortcutsList.contains(item.id)) {
                                        TextButton(
                                            onClick = {
                                                shortcutsList.add(item.id)
                                                saveShortcutsList(prefs, shortcutsList)
                                                updateServiceStyle()
                                            },
                                            modifier = Modifier.testTag("btn_add_custom_wa_${item.id}")
                                        ) {
                                            Text("Add", color = builderAccent, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                        }
                                    }
                                    IconButton(
                                        onClick = {
                                            deleteCustomWhatsAppShortcut(prefs, item.id)
                                            customWaShortcuts.clear()
                                            customWaShortcuts.addAll(getCustomWhatsAppShortcuts(prefs))
                                            if (shortcutsList.remove(item.id)) {
                                                saveShortcutsList(prefs, shortcutsList)
                                                updateServiceStyle()
                                            }
                                        },
                                        modifier = Modifier
                                            .size(40.dp)
                                            .testTag("btn_delete_custom_wa_${item.id}")
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Delete,
                                            contentDescription = "Delete ${item.title}",
                                            tint = Color(0xFFEF4444)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // Add button for appending new shortcuts
                Button(
                    onClick = {
                        activeSlotIndex = shortcutsList.size
                        selectedCategoryFilter = "All"
                        showSelectorDialog = true
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF0284C7)),
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 12.dp)
                        .testTag("add_shortcut_button")
                ) {
                    Icon(imageVector = Icons.Default.Add, contentDescription = "Add")
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "ADD NEW SHORTCUT",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        color = Color.White
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        // SELECTION TOOLBAR ORDER & VISIBILITY CUSTOMIZER (10 Unified Actions for Text Copy & Cutout Box)
        val toolbarOrderList = remember {
            mutableStateListOf<SelectionToolbarHelper.ToolbarAction>().apply {
                addAll(SelectionToolbarHelper.getToolbarOrder(prefs))
            }
        }
        val hiddenToolbarActions = remember {
            mutableStateListOf<SelectionToolbarHelper.ToolbarAction>().apply {
                addAll(SelectionToolbarHelper.getHiddenToolbarActions(prefs))
            }
        }
        val toggleToolbarVisibility: (SelectionToolbarHelper.ToolbarAction) -> Unit = { action ->
            if (action in hiddenToolbarActions) {
                hiddenToolbarActions.remove(action)
            } else {
                hiddenToolbarActions.add(action)
            }
            SelectionToolbarHelper.saveHiddenToolbarActions(prefs, hiddenToolbarActions.toSet())
        }
        val moveToolbarAction: (Int, Int) -> Unit = { fromIdx, toIdx ->
            if (fromIdx in toolbarOrderList.indices && toIdx in toolbarOrderList.indices) {
                val moved = toolbarOrderList.removeAt(fromIdx)
                toolbarOrderList.add(toIdx, moved)
                SelectionToolbarHelper.saveToolbarOrder(prefs, toolbarOrderList)
            }
        }
        val parsedAccentColor = remember(dotColor) {
            runCatching { Color(android.graphics.Color.parseColor(dotColor)) }
                .getOrDefault(Color(0xFF00E5FF))
        }

        Card(
            modifier = Modifier
                .fillMaxWidth()
                .border(1.dp, Color(0xFF334155), RoundedCornerShape(16.dp))
                .testTag("selection_toolbar_order_card"),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF1E293B)),
            shape = RoundedCornerShape(16.dp)
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Selection Toolbar Order",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFFF8FAFC)
                        )
                        Text(
                            text = "Reorder or hide the 12 icon buttons for Text Selection & Circle Cutout bars.",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFF94A3B8)
                        )
                    }

                    IconButton(
                        onClick = {
                            toolbarOrderList.clear()
                            toolbarOrderList.addAll(SelectionToolbarHelper.DEFAULT_ORDER)
                            hiddenToolbarActions.clear()
                            SelectionToolbarHelper.saveToolbarOrder(prefs, toolbarOrderList)
                            SelectionToolbarHelper.saveHiddenToolbarActions(prefs, emptySet())
                            Toast.makeText(context, "Selection toolbar order reset", Toast.LENGTH_SHORT).show()
                        },
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("btn_reset_toolbar_order")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = "Reset Selection Toolbar Order",
                            tint = parsedAccentColor
                        )
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))

                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    toolbarOrderList.forEachIndexed { idx, action ->
                        val isHidden = action in hiddenToolbarActions
                        Surface(
                            color = Color(0xFF0F172A),
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, Color(0xFF334155)),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("toolbar_order_row_${action.id}")
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 10.dp, vertical = 4.dp)
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier
                                        .weight(1f)
                                        .alpha(if (isHidden) 0.48f else 1f)
                                ) {
                                    Text(
                                        text = "${idx + 1}.",
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.Bold,
                                        color = parsedAccentColor,
                                        modifier = Modifier.width(26.dp)
                                    )
                                    Icon(
                                        painter = painterResource(id = action.iconRes),
                                        contentDescription = null,
                                        tint = Color(0xFFF8FAFC),
                                        modifier = Modifier.size(20.dp)
                                    )
                                    Spacer(modifier = Modifier.width(10.dp))
                                    Text(
                                        text = action.label,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        color = Color(0xFFF8FAFC),
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                                IconButton(
                                    onClick = { toggleToolbarVisibility(action) },
                                    modifier = Modifier
                                        .size(48.dp)
                                        .testTag("btn_toolbar_visibility_${action.id}")
                                ) {
                                    Icon(
                                        imageVector = if (isHidden) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                        contentDescription = if (isHidden) "Show ${action.label}" else "Hide ${action.label}",
                                        tint = if (isHidden) Color(0xFF64748B) else parsedAccentColor
                                    )
                                }
                                IconButton(
                                    onClick = { moveToolbarAction(idx, idx - 1) },
                                    enabled = idx > 0,
                                    modifier = Modifier
                                        .size(48.dp)
                                        .testTag("btn_toolbar_up_${action.id}")
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.KeyboardArrowUp,
                                        contentDescription = "Move ${action.label} Up",
                                        tint = if (idx > 0) Color(0xFFF8FAFC) else Color(0xFF475569)
                                    )
                                }
                                IconButton(
                                    onClick = { moveToolbarAction(idx, idx + 1) },
                                    enabled = idx < toolbarOrderList.lastIndex,
                                    modifier = Modifier
                                        .size(48.dp)
                                        .testTag("btn_toolbar_down_${action.id}")
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.KeyboardArrowDown,
                                        contentDescription = "Move ${action.label} Down",
                                        tint = if (idx < toolbarOrderList.lastIndex) Color(0xFFF8FAFC) else Color(0xFF475569)
                                    )
                                }
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))

                var showQuestionBox1 by remember {
                    mutableStateOf(SelectionToolbarHelper.isShowQuestionBox1Enabled(prefs))
                }
                var showQuestionBox2 by remember {
                    mutableStateOf(SelectionToolbarHelper.isShowQuestionBox2Enabled(prefs))
                }

                Text(
                    text = "Question Box Visibility",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = Color(0xFFF8FAFC)
                )
                Spacer(modifier = Modifier.height(6.dp))

                Surface(
                    color = Color(0xFF0F172A),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .defaultMinSize(minHeight = 48.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(end = 8.dp)
                                    .alpha(if (showQuestionBox1) 1f else 0.5f)
                            ) {
                                Text(
                                    text = "Question Box 1 (Ask AI / Search)",
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = Color(0xFFF8FAFC)
                                )
                                Text(
                                    text = "Show \"Ask about this text/image...\" bar",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Color(0xFF94A3B8)
                                )
                            }
                            IconButton(
                                onClick = {
                                    val updated = !showQuestionBox1
                                    showQuestionBox1 = updated
                                    SelectionToolbarHelper.setShowQuestionBox1Enabled(prefs, updated)
                                },
                                modifier = Modifier
                                    .size(48.dp)
                                    .testTag("btn_toggle_question_box_1")
                            ) {
                                Icon(
                                    imageVector = if (showQuestionBox1) Icons.Default.Visibility else Icons.Default.VisibilityOff,
                                    contentDescription = if (showQuestionBox1) "Hide Question Box 1" else "Show Question Box 1",
                                    tint = if (showQuestionBox1) parsedAccentColor else Color(0xFF64748B)
                                )
                            }
                        }

                        HorizontalDivider(color = Color(0xFF1E293B), thickness = 1.dp)

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .defaultMinSize(minHeight = 48.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(end = 8.dp)
                                    .alpha(if (showQuestionBox2) 1f else 0.5f)
                            ) {
                                Text(
                                    text = "Question Box 2 (Floating Google AI)",
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = Color(0xFFF8FAFC)
                                )
                                Text(
                                    text = "Show \"Ask directly in Floating Google AI...\" bar",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Color(0xFF94A3B8)
                                )
                            }
                            IconButton(
                                onClick = {
                                    val updated = !showQuestionBox2
                                    showQuestionBox2 = updated
                                    SelectionToolbarHelper.setShowQuestionBox2Enabled(prefs, updated)
                                },
                                modifier = Modifier
                                    .size(48.dp)
                                    .testTag("btn_toggle_question_box_2")
                            ) {
                                Icon(
                                    imageVector = if (showQuestionBox2) Icons.Default.Visibility else Icons.Default.VisibilityOff,
                                    contentDescription = if (showQuestionBox2) "Hide Question Box 2" else "Show Question Box 2",
                                    tint = if (showQuestionBox2) parsedAccentColor else Color(0xFF64748B)
                                )
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))

                var quickPrompt1 by remember {
                    mutableStateOf(SelectionToolbarHelper.getQuickPrompt1(prefs))
                }
                var quickPrompt2 by remember {
                    mutableStateOf(SelectionToolbarHelper.getQuickPrompt2(prefs))
                }
                var box2Preset1 by remember {
                    mutableStateOf(SelectionToolbarHelper.getBox2Preset1Text(prefs))
                }
                var box2Preset2 by remember {
                    mutableStateOf(SelectionToolbarHelper.getBox2Preset2Text(prefs))
                }
                var box1Preset1Icon by remember {
                    mutableStateOf(SelectionToolbarHelper.getBox1Preset1Icon(prefs))
                }
                var box1Preset2Icon by remember {
                    mutableStateOf(SelectionToolbarHelper.getBox1Preset2Icon(prefs))
                }
                var box2Preset1Icon by remember {
                    mutableStateOf(SelectionToolbarHelper.getBox2Preset1Icon(prefs))
                }
                var box2Preset2Icon by remember {
                    mutableStateOf(SelectionToolbarHelper.getBox2Preset2Icon(prefs))
                }

                Text(
                    text = "Quick Preset Question Buttons (4 Independent Icons & Prompts)",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = Color(0xFFF8FAFC)
                )
                Spacer(modifier = Modifier.height(8.dp))

                @Composable
                fun PresetButtonEditorCard(
                    title: String,
                    promptValue: String,
                    onPromptChange: (String) -> Unit,
                    inputTag: String,
                    selectedIcon: SelectionToolbarHelper.PresetIconOption,
                    onIconSelected: (SelectionToolbarHelper.PresetIconOption) -> Unit,
                    iconTagPrefix: String
                ) {
                    Surface(
                        color = Color(0xFF0F172A),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(10.dp)) {
                            OutlinedTextField(
                                value = promptValue,
                                onValueChange = onPromptChange,
                                label = { Text(title) },
                                singleLine = true,
                                colors = OutlinedTextFieldDefaults.colors(
                                    focusedBorderColor = parsedAccentColor,
                                    unfocusedBorderColor = Color(0xFF475569),
                                    focusedTextColor = Color(0xFFF8FAFC),
                                    unfocusedTextColor = Color(0xFFF8FAFC),
                                    focusedLabelColor = parsedAccentColor,
                                    unfocusedLabelColor = Color(0xFF94A3B8)
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag(inputTag)
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                SelectionToolbarHelper.PresetIconOption.entries.forEach { option ->
                                    val isSelected = selectedIcon == option
                                    Surface(
                                        color = if (isSelected) parsedAccentColor.copy(alpha = 0.22f) else Color(0xFF1E293B),
                                        shape = RoundedCornerShape(10.dp),
                                        border = BorderStroke(
                                            width = if (isSelected) 1.5.dp else 1.dp,
                                            color = if (isSelected) parsedAccentColor else Color(0xFF334155)
                                        ),
                                        modifier = Modifier
                                            .weight(1f)
                                            .defaultMinSize(minHeight = 48.dp)
                                            .clip(RoundedCornerShape(10.dp))
                                            .clickable { onIconSelected(option) }
                                            .testTag("${iconTagPrefix}_${option.id}")
                                    ) {
                                        Column(
                                            modifier = Modifier.padding(vertical = 6.dp, horizontal = 2.dp),
                                            horizontalAlignment = Alignment.CenterHorizontally,
                                            verticalArrangement = Arrangement.Center
                                        ) {
                                            Icon(
                                                painter = painterResource(id = option.iconRes),
                                                contentDescription = "$title icon ${option.label}",
                                                tint = if (isSelected) parsedAccentColor else Color(0xFFCBD5E1),
                                                modifier = Modifier.size(18.dp)
                                            )
                                            Spacer(modifier = Modifier.height(2.dp))
                                            Text(
                                                text = option.label,
                                                style = MaterialTheme.typography.labelSmall,
                                                fontSize = 9.sp,
                                                maxLines = 1,
                                                color = if (isSelected) parsedAccentColor else Color(0xFF94A3B8)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                PresetButtonEditorCard(
                    title = "Box 1 - Button 1",
                    promptValue = quickPrompt1,
                    onPromptChange = { updated ->
                        quickPrompt1 = updated
                        SelectionToolbarHelper.saveQuickPrompt1(prefs, updated)
                    },
                    inputTag = "input_quick_prompt_1",
                    selectedIcon = box1Preset1Icon,
                    onIconSelected = { option ->
                        box1Preset1Icon = option
                        SelectionToolbarHelper.saveBox1Preset1Icon(prefs, option)
                    },
                    iconTagPrefix = "btn_preset_icon_box1_1"
                )
                Spacer(modifier = Modifier.height(8.dp))

                PresetButtonEditorCard(
                    title = "Box 1 - Button 2",
                    promptValue = quickPrompt2,
                    onPromptChange = { updated ->
                        quickPrompt2 = updated
                        SelectionToolbarHelper.saveQuickPrompt2(prefs, updated)
                    },
                    inputTag = "input_quick_prompt_2",
                    selectedIcon = box1Preset2Icon,
                    onIconSelected = { option ->
                        box1Preset2Icon = option
                        SelectionToolbarHelper.saveBox1Preset2Icon(prefs, option)
                    },
                    iconTagPrefix = "btn_preset_icon_box1_2"
                )
                Spacer(modifier = Modifier.height(8.dp))

                PresetButtonEditorCard(
                    title = "Box 2 - Button 1",
                    promptValue = box2Preset1,
                    onPromptChange = { updated ->
                        box2Preset1 = updated
                        SelectionToolbarHelper.saveBox2Preset1Text(prefs, updated)
                    },
                    inputTag = "input_box2_preset_1",
                    selectedIcon = box2Preset1Icon,
                    onIconSelected = { option ->
                        box2Preset1Icon = option
                        SelectionToolbarHelper.saveBox2Preset1Icon(prefs, option)
                    },
                    iconTagPrefix = "btn_preset_icon_box2_1"
                )
                Spacer(modifier = Modifier.height(8.dp))

                PresetButtonEditorCard(
                    title = "Box 2 - Button 2",
                    promptValue = box2Preset2,
                    onPromptChange = { updated ->
                        box2Preset2 = updated
                        SelectionToolbarHelper.saveBox2Preset2Text(prefs, updated)
                    },
                    inputTag = "input_box2_preset_2",
                    selectedIcon = box2Preset2Icon,
                    onIconSelected = { option ->
                        box2Preset2Icon = option
                        SelectionToolbarHelper.saveBox2Preset2Icon(prefs, option)
                    },
                    iconTagPrefix = "btn_preset_icon_box2_2"
                )

                Spacer(modifier = Modifier.height(10.dp))

                Button(
                    onClick = {
                        SelectionToolbarHelper.saveQuickPrompt1(prefs, quickPrompt1)
                        SelectionToolbarHelper.saveQuickPrompt2(prefs, quickPrompt2)
                        SelectionToolbarHelper.saveBox2Preset1Text(prefs, box2Preset1)
                        SelectionToolbarHelper.saveBox2Preset2Text(prefs, box2Preset2)
                        SelectionToolbarHelper.saveBox1Preset1Icon(prefs, box1Preset1Icon)
                        SelectionToolbarHelper.saveBox1Preset2Icon(prefs, box1Preset2Icon)
                        SelectionToolbarHelper.saveBox2Preset1Icon(prefs, box2Preset1Icon)
                        SelectionToolbarHelper.saveBox2Preset2Icon(prefs, box2Preset2Icon)
                        Toast.makeText(
                            context,
                            context.getString(R.string.quick_prompts_saved),
                            Toast.LENGTH_SHORT
                        ).show()
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = parsedAccentColor,
                        contentColor = Color.Black
                    ),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = 48.dp)
                        .testTag("btn_save_quick_prompts")
                ) {
                    Text(
                        text = "Save All Preset Buttons",
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }

        if (showSelectorDialog && activeSlotIndex >= 0) {
            val isEditingExisting = activeSlotIndex in shortcutsList.indices
            val allAvailableActions = getAllAvailableActions(prefs)
            val categoriesList = listOf("All") + allAvailableActions.map { it.category }.distinct()
            val accentDialogColor = Color(android.graphics.Color.parseColor(dotColor))

            AlertDialog(
                onDismissRequest = { showSelectorDialog = false },
                title = {
                    Column {
                        val headerLabelText = if (!isEditingExisting) "Add New Shortcut" else "Edit Slot ${activeSlotIndex + 1}"
                        Text(
                            text = headerLabelText,
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFFF8FAFC)
                        )
                        if (isEditingExisting) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 8.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                OutlinedButton(
                                    onClick = {
                                        if (activeSlotIndex > 0) {
                                            swapShortcuts(activeSlotIndex, activeSlotIndex - 1)
                                            activeSlotIndex -= 1
                                        }
                                    },
                                    enabled = activeSlotIndex > 0,
                                    modifier = Modifier.weight(1f).height(38.dp),
                                    contentPadding = PaddingValues(horizontal = 6.dp)
                                ) {
                                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Move Left", modifier = Modifier.size(16.dp))
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text("Left", fontSize = 11.sp)
                                }
                                OutlinedButton(
                                    onClick = {
                                        if (activeSlotIndex < shortcutsList.lastIndex) {
                                            swapShortcuts(activeSlotIndex, activeSlotIndex + 1)
                                            activeSlotIndex += 1
                                        }
                                    },
                                    enabled = activeSlotIndex < shortcutsList.lastIndex,
                                    modifier = Modifier.weight(1f).height(38.dp),
                                    contentPadding = PaddingValues(horizontal = 6.dp)
                                ) {
                                    Text("Right", fontSize = 11.sp)
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Icon(Icons.AutoMirrored.Filled.ArrowForward, contentDescription = "Move Right", modifier = Modifier.size(16.dp))
                                }
                                OutlinedButton(
                                    onClick = {
                                        if (shortcutsList.size > 1) {
                                            shortcutsList.removeAt(activeSlotIndex)
                                            saveShortcutsList(prefs, shortcutsList)
                                            updateServiceStyle()
                                            showSelectorDialog = false
                                        } else {
                                            Toast.makeText(context, "Keep at least 1 shortcut", Toast.LENGTH_SHORT).show()
                                        }
                                    },
                                    colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFFEF4444)),
                                    border = BorderStroke(1.dp, Color(0xFFEF4444)),
                                    modifier = Modifier.height(38.dp),
                                    contentPadding = PaddingValues(horizontal = 8.dp)
                                ) {
                                    Icon(Icons.Default.Delete, contentDescription = "Delete shortcut", modifier = Modifier.size(16.dp))
                                }
                            }
                        }
                    }
                },
                text = {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        // Category Filter Strip
                        Column(
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.padding(bottom = 8.dp)
                        ) {
                            categoriesList.chunked(3).forEach { catRow ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    catRow.forEach { cat ->
                                        val isCatSelected = selectedCategoryFilter == cat
                                        Box(
                                            contentAlignment = Alignment.Center,
                                            modifier = Modifier
                                                .weight(1f)
                                                .clip(RoundedCornerShape(8.dp))
                                                .background(if (isCatSelected) accentDialogColor else Color(0xFF0F172A))
                                                .clickable { selectedCategoryFilter = cat }
                                                .padding(vertical = 6.dp, horizontal = 4.dp)
                                        ) {
                                            Text(
                                                text = cat.replace(" Shortcuts", "").replace(" Preferences", ""),
                                                fontSize = 10.sp,
                                                fontWeight = FontWeight.Bold,
                                                maxLines = 1,
                                                color = if (isCatSelected) Color.Black else Color(0xFFCBD5E1)
                                            )
                                        }
                                    }
                                    repeat(3 - catRow.size) {
                                        Spacer(modifier = Modifier.weight(1f))
                                    }
                                }
                            }
                        }

                        Box(
                            modifier = Modifier
                                .height(300.dp)
                                .fillMaxWidth()
                        ) {
                            val filteredActions = if (selectedCategoryFilter == "All") {
                                allAvailableActions
                            } else {
                                allAvailableActions.filter { it.category == selectedCategoryFilter }
                            }
                            val categories = filteredActions.groupBy { it.category }
                            val scrollStateDiag = rememberScrollState()

                            Column(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .verticalScroll(scrollStateDiag)
                            ) {
                                categories.forEach { (cat, actions) ->
                                    Text(
                                        text = cat.uppercase(),
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.Bold,
                                        color = accentDialogColor,
                                        modifier = Modifier.padding(top = 10.dp, bottom = 6.dp)
                                    )

                                    actions.forEach { action ->
                                        val isCurrentValueSelected = activeSlotIndex < shortcutsList.size && shortcutsList[activeSlotIndex] == action.id
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clickable {
                                                    if (activeSlotIndex >= shortcutsList.size) {
                                                        shortcutsList.add(action.id)
                                                        Toast.makeText(context, "Appended ${action.name} shortcut", Toast.LENGTH_SHORT).show()
                                                    } else {
                                                        shortcutsList[activeSlotIndex] = action.id
                                                        Toast.makeText(context, "Slot ${activeSlotIndex + 1} set to ${action.name}", Toast.LENGTH_SHORT).show()
                                                    }
                                                    saveShortcutsList(prefs, shortcutsList)
                                                    showSelectorDialog = false
                                                    updateServiceStyle()
                                                }
                                                .padding(vertical = 10.dp, horizontal = 4.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(
                                                    text = action.name,
                                                    style = MaterialTheme.typography.bodyLarge,
                                                    fontWeight = FontWeight.SemiBold,
                                                    color = Color.White
                                                )
                                                Text(
                                                    text = action.description,
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = Color(0xFF94A3B8)
                                                )
                                            }
                                            Icon(
                                                imageVector = Icons.Default.CheckCircle,
                                                contentDescription = null,
                                                tint = if (isCurrentValueSelected) accentDialogColor else Color.Transparent,
                                                modifier = Modifier.size(20.dp)
                                            )
                                        }
                                        HorizontalDivider(color = Color(0xFF334155), thickness = 0.5.dp)
                                    }
                                }
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { showSelectorDialog = false }) {
                        Text("CANCEL", color = accentDialogColor)
                    }
                },
                containerColor = Color(0xFF1E293B),
                shape = RoundedCornerShape(20.dp),
                modifier = Modifier.padding(horizontal = 8.dp)
            )
        }
    }
}

// -------------------------------------------------------------
// Package level model for mesh sizes mapping
// -------------------------------------------------------------
private data class MeshSize(val w: Int, val h: Int, val r: Int, val c: Int)

// -------------------------------------------------------------
// Package Level Utilities for Customizable Floating Assistant
// -------------------------------------------------------------
private fun getShortcutsList(prefs: android.content.SharedPreferences): List<String> {
    val defaultString = "home,back,recent_apps,screenshot,flashlight,wifi,bluetooth,open_app_drawer,settings,calculator,chrome"
    val saved = prefs.getString("shortcuts_list", defaultString) ?: defaultString
    if (saved.isEmpty()) return emptyList()
    return saved.split(",")
}

private fun saveShortcutsList(prefs: android.content.SharedPreferences, list: List<String>) {
    val editor = prefs.edit()
    val listStr = list.joinToString(",")
    editor.putString("shortcuts_list", listStr)
    // Backward compatibility for legacy indexes
    for (i in list.indices) {
        editor.putString("shortcut_$i", list[i])
    }
    editor.putInt("shortcuts_count", list.size)

    // Auto-partition into pages based on current rows and columns
    val cols = prefs.getInt("menu_grid_cols", 3)
    val rows = prefs.getInt("menu_grid_rows", 4)
    val pageSize = (cols * rows).coerceAtLeast(1)

    if (list.isEmpty()) {
        editor.putString("shortcuts_list_pages", "")
    } else {
        val chunked = list.chunked(pageSize)
        val pagesStr = chunked.map { it.joinToString(",") }.joinToString("|")
        editor.putString("shortcuts_list_pages", pagesStr)
    }
    editor.apply()
}

private fun getShortcutAction(index: Int, prefs: android.content.SharedPreferences): String {
    val defaults = listOf(
        "home", "back", "recent_apps", "screenshot", 
        "flashlight", "wifi", "bluetooth", "open_app_drawer", 
        "settings", "calculator", "chrome"
    )
    return prefs.getString("shortcut_$index", defaults.getOrElse(index) { "settings" }) ?: "settings"
}

private fun getActionName(actionId: String, prefs: android.content.SharedPreferences? = null): String =
    resolveShortcutShortLabel(actionId, prefs)

@Composable
fun PermissionStatusRow(
    title: String,
    description: String,
    isGranted: Boolean,
    onGrantClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.Top
    ) {
        Icon(
            imageVector = if (isGranted) Icons.Default.CheckCircle else Icons.Default.Info,
            contentDescription = null,
            tint = if (isGranted) Color(0xFF10B981) else Color(0xFFF59E0B),
            modifier = Modifier.size(24.dp)
        )

        Spacer(modifier = Modifier.width(12.dp))

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.SemiBold,
                color = Color(0xFFF8FAFC)
            )
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = Color(0xFF94A3B8),
                modifier = Modifier.padding(bottom = 6.dp)
            )

            if (!isGranted) {
                Button(
                    onClick = onGrantClick,
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2563EB)),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 4.dp),
                    shape = RoundedCornerShape(6.dp),
                    modifier = Modifier.height(32.dp)
                ) {
                    Text(
                        text = "Grant Permission",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        color = Color.White
                    )
                }
            } else {
                Text(
                    text = "Permission Configured",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold,
                    color = Color(0xFF10B981)
                )
            }
        }
    }
}

@Composable
fun AboutAppScreen(
    modifier: Modifier = Modifier,
    dotColor: String
) {
    val context = LocalContext.current
    val scrollState = rememberScrollState()
    
    val activeColor = remember(dotColor) { Color(android.graphics.Color.parseColor(dotColor)) }
    
    val versionName = remember {
        try {
            val pInfo = context.packageManager.getPackageInfo(context.packageName, 0)
            pInfo.versionName ?: "1.0"
        } catch (e: Exception) {
            "1.0"
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // App Identity Card with Gradient Overlay
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 12.dp)
                .background(
                    Brush.radialGradient(
                        colors = listOf(Color(0xFF1E293B), Color(0xFF0F172A)),
                        radius = 1200f
                    ),
                    shape = RoundedCornerShape(24.dp)
                )
                .border(2.dp, activeColor.copy(alpha = 0.5f), RoundedCornerShape(24.dp))
                .padding(24.dp)
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                // Interactive Canvas drawing for Logo
                Box(
                    modifier = Modifier
                        .size(80.dp)
                        .background(activeColor.copy(alpha = 0.15f), CircleShape)
                        .border(2.dp, activeColor, CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    // Concentric floating assistance circles
                    Canvas(modifier = Modifier.size(48.dp)) {
                        drawCircle(
                            color = activeColor,
                            radius = 12.dp.toPx()
                        )
                        drawCircle(
                            color = activeColor.copy(alpha = 0.40f),
                            radius = 20.dp.toPx(),
                            style = androidx.compose.ui.graphics.drawscope.Stroke(width = 2.dp.toPx())
                        )
                    }
                }
                
                Spacer(modifier = Modifier.height(16.dp))
                
                Text(
                    text = "Floating Shortcuts",
                    style = MaterialTheme.typography.headlineLarge,
                    fontWeight = FontWeight.Bold,
                    color = Color.White
                )
                
                Spacer(modifier = Modifier.height(4.dp))
                
                Surface(
                    color = Color(0xFF0F172A),
                    shape = RoundedCornerShape(8.dp),
                    border = BorderStroke(1.dp, Color(0xFF334155))
                ) {
                    Text(
                        text = "VERSION $versionName",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = activeColor,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                    )
                }
                
                Spacer(modifier = Modifier.height(8.dp))
                
                Text(
                    text = "Developed by Suraj Kumar",
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color(0xFF94A3B8)
                )
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        // Professional Description Card
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .border(1.dp, Color(0xFF334155), RoundedCornerShape(16.dp)),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF1E293B)),
            shape = RoundedCornerShape(16.dp)
        ) {
            Column(modifier = Modifier.padding(20.dp)) {
                Text(
                    text = "About Floating Assistant",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = Color.White,
                    modifier = Modifier.padding(bottom = 8.dp)
                )
                Text(
                    text = "Floating Shortcuts is a customizable floating assistant that provides quick access to apps, shortcuts, accessibility actions, quick settings, screenshots, and productivity tools through a floating dot and sidebar.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color(0xFFCBD5E1),
                    lineHeight = 22.sp
                )
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        // Changelog Section Card
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .border(1.dp, Color(0xFF334155), RoundedCornerShape(16.dp)),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF1E293B)),
            shape = RoundedCornerShape(16.dp)
        ) {
            Column(modifier = Modifier.padding(20.dp)) {
                Text(
                    text = "Changelog",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = Color.White,
                    modifier = Modifier.padding(bottom = 4.dp)
                )
                Text(
                    text = "Version 1.0 (Initial Release Support)",
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.SemiBold,
                    color = activeColor,
                    modifier = Modifier.padding(bottom = 12.dp)
                )

                val changelogItems = listOf(
                    "Floating Dot" to "Multi-touch, customizable transparency and custom gestures.",
                    "Sidebar" to "Swipe inward trigger widget that can rest on either edge.",
                    "Custom Shortcuts" to "Configure multi-action grid triggers tailored for you.",
                    "Multi Page Menu" to "Paginate actions comfortably into custom grid patterns.",
                    "Accessibility Actions" to "Back, Home, and Recents integration.",
                    "Popup Customization" to "Alter active grid colors and alignments dynamically.",
                    "Icon Size Controls" to "Modify tool button sizes inside floating sub-menus.",
                    "Menu Size Controls" to "Re-scale width, height, and coordinates parameters."
                )

                changelogItems.forEach { (title, subtitle) ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 6.dp),
                        verticalAlignment = Alignment.Top
                    ) {
                        Box(
                            modifier = Modifier
                                .padding(top = 4.dp)
                                .size(6.dp)
                                .background(activeColor, CircleShape)
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Column {
                            Text(
                                text = title,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Bold,
                                color = Color.White
                            )
                            Text(
                                text = subtitle,
                                style = MaterialTheme.typography.bodySmall,
                                color = Color(0xFF94A3B8)
                            )
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        // Developer Actions Card
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .border(1.dp, Color(0xFF334155), RoundedCornerShape(16.dp)),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF1E293B)),
            shape = RoundedCornerShape(16.dp)
        ) {
            Column(
                modifier = Modifier.padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = "Developer Connections",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = Color.White,
                    modifier = Modifier
                        .align(Alignment.Start)
                        .padding(bottom = 16.dp)
                )

                // 1. Send Feedback Button (Primary Accent Color)
                Button(
                    onClick = {
                        val feedbackEmail = "surajk59011@gmail.com"
                        val intent = Intent(Intent.ACTION_SENDTO).apply {
                            data = Uri.parse("mailto:")
                            putExtra(Intent.EXTRA_EMAIL, arrayOf(feedbackEmail))
                            putExtra(Intent.EXTRA_SUBJECT, "Floating Shortcuts Feedback")
                            putExtra(
                                Intent.EXTRA_TEXT,
                                "Device: ${Build.MANUFACTURER} ${Build.MODEL}\nAndroid Version: ${Build.VERSION.RELEASE}\nFeedback:\n"
                            )
                        }
                        try {
                            context.startActivity(intent)
                        } catch (e: Exception) {
                            try {
                                val chooserIntent = Intent(Intent.ACTION_SEND).apply {
                                    type = "message/rfc822"
                                    putExtra(Intent.EXTRA_EMAIL, arrayOf(feedbackEmail))
                                    putExtra(Intent.EXTRA_SUBJECT, "Floating Shortcuts Feedback")
                                    putExtra(
                                        Intent.EXTRA_TEXT,
                                        "Device: ${Build.MANUFACTURER} ${Build.MODEL}\nAndroid Version: ${Build.VERSION.RELEASE}\nFeedback:\n"
                                    )
                                }
                                context.startActivity(Intent.createChooser(chooserIntent, "Send Feedback via"))
                            } catch (ex: Exception) {
                                Toast.makeText(context, "No email client found", Toast.LENGTH_SHORT).show()
                            }
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = activeColor, contentColor = Color.Black),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("send_feedback_button")
                ) {
                    Text(text = "SEND FEEDBACK", fontWeight = FontWeight.Bold)
                }

                Spacer(modifier = Modifier.height(12.dp))

                // 2. Outlined Button Row (Privacy policy & Contact Developer)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedButton(
                        onClick = {
                            val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com/privacy"))
                            try {
                                context.startActivity(intent)
                            } catch (e: Exception) {
                                Toast.makeText(context, "No web browser found", Toast.LENGTH_SHORT).show()
                            }
                        },
                        border = BorderStroke(1.dp, Color(0xFF475569)),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = Color.White),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("privacy_policy_button")
                    ) {
                        Text(text = "Privacy Policy", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    }

                    OutlinedButton(
                        onClick = {
                            val devEmail = "surajk59011@gmail.com"
                            val intent = Intent(Intent.ACTION_SENDTO).apply {
                                data = Uri.parse("mailto:")
                                putExtra(Intent.EXTRA_EMAIL, arrayOf(devEmail))
                                putExtra(Intent.EXTRA_SUBJECT, "Contact - Floating Shortcuts Developer")
                            }
                            try {
                                context.startActivity(intent)
                            } catch (e: Exception) {
                                try {
                                    val chooserIntent = Intent(Intent.ACTION_SEND).apply {
                                        type = "message/rfc822"
                                        putExtra(Intent.EXTRA_EMAIL, arrayOf(devEmail))
                                        putExtra(Intent.EXTRA_SUBJECT, "Contact - Floating Shortcuts Developer")
                                    }
                                    context.startActivity(Intent.createChooser(chooserIntent, "Contact Developer"))
                                } catch (ex: Exception) {
                                    Toast.makeText(context, "No email client found", Toast.LENGTH_SHORT).show()
                                }
                            }
                        },
                        border = BorderStroke(1.dp, Color(0xFF475569)),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = Color.White),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("contact_developer_button")
                    ) {
                        Text(text = "Contact Dev", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))

                // 3. Outlined Button Row (Share App & Rate App)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedButton(
                        onClick = {
                            val shareMessage = "Check out Floating Shortcuts - Floating Assistant"
                            val intent = Intent(Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                putExtra(Intent.EXTRA_TEXT, shareMessage)
                            }
                            try {
                                context.startActivity(Intent.createChooser(intent, "Share Floating Shortcuts"))
                            } catch (e: Exception) {
                                Toast.makeText(context, "No sharing app found", Toast.LENGTH_SHORT).show()
                            }
                        },
                        border = BorderStroke(1.dp, Color(0xFF475569)),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = Color.White),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("share_app_button")
                    ) {
                        Icon(imageVector = Icons.Default.Share, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(text = "Share App", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    }

                    OutlinedButton(
                        onClick = {
                            val pName = context.packageName
                            val intent = Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$pName"))
                            var success = false
                            try {
                                context.startActivity(intent)
                                success = true
                            } catch (e: Exception) {
                                try {
                                    val webIntent = Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=$pName"))
                                    context.startActivity(webIntent)
                                    success = true
                                } catch (ex: Exception) {
                                    // Handle failure cleanly
                                }
                            }
                            if (!success) {
                                Toast.makeText(context, "Coming Soon! Under Review on the Google Play Store.", Toast.LENGTH_LONG).show()
                            }
                        },
                        border = BorderStroke(1.dp, Color(0xFF475569)),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = Color.White),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("rate_app_button")
                    ) {
                        Text(text = "Rate App", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(24.dp))
    }
}
