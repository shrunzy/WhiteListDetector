package ru.mail99.whitelistdetector

import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.StatFs
import android.os.SystemClock
import android.provider.Settings
import android.telephony.TelephonyManager
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.View
import android.view.ViewGroup
import android.view.animation.AlphaAnimation
import android.view.animation.Animation
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.slider.Slider
import com.scottyab.rootbeer.RootBeer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

class MainActivity : AppCompatActivity() {

    private lateinit var statusText: TextView
    private lateinit var sitesContainer: LinearLayout
    private lateinit var sitesContent: View
    private lateinit var modesContent: View
    private lateinit var mainSpacer: View
    private lateinit var toggleSitesButton: MaterialButton
    private lateinit var toggleModesButton: MaterialButton
    private lateinit var startButton: MaterialButton
    private lateinit var stopButton: MaterialButton
    private lateinit var darkThemeSwitch: CompoundButton
    private lateinit var extendedInfoSwitch: CompoundButton
    private lateinit var clickableNotificationsSwitch: CompoundButton
    private lateinit var clickableDotSwitch: CompoundButton
    private lateinit var dotSizeLabel: TextView
    private lateinit var dotSizeSlider: Slider
    private lateinit var diagnosticsScroll: ScrollView
    private lateinit var diagnosticsText: TextView
    private lateinit var modeRadioGroup: RadioGroup
    private lateinit var signalTower: ImageView
    private lateinit var prefs: SharedPreferences

    private var pulseAnimation: AlphaAnimation? = null
    private var sitesExpanded = false
    private var modesExpanded = false
    private var currentStatus = "UNKNOWN"
    private var actionInProgress = false
    @Volatile
    private var cachedSystemInfo: String? = null
    private var systemInfoRefreshInProgress = false
    private var pendingRuntimePermission: String? = null
    private val diagnosticLines = ArrayDeque<String>()
    private val overlayPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        checkPermissions()
    }
    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        pendingRuntimePermission?.let { permission ->
            prefs.edit().putBoolean(permissionPromptedKey(permission), true).apply()
        }
        pendingRuntimePermission = null
        refreshCachedSystemInfo()
        checkPermissions()
    }
    private val ipClient = OkHttpClient.Builder()
        .callTimeout(IP_LOOKUP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .connectTimeout(IP_LOOKUP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .readTimeout(IP_LOOKUP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .build()

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val status = intent?.getStringExtra(WhitelistDetectorService.EXTRA_STATUS) ?: "UNKNOWN"
            intent?.getStringExtra(WhitelistDetectorService.EXTRA_DIAGNOSTIC)?.let { appendDiagnostic(it) }
            if (intent?.hasExtra(WhitelistDetectorService.EXTRA_STATUS) == true) {
                currentStatus = status
                updateStatusText(status)
                updateTowerStatus(status)
                updateActionButtonText()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        initializeDefaultSitesIfNeeded()
        applySavedTheme()

        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        setupSystemInsets()

        statusText = findViewById(R.id.statusText)
        sitesContainer = findViewById(R.id.sitesContainer)
        sitesContent = findViewById(R.id.sitesContent)
        modesContent = findViewById(R.id.modesContent)
        mainSpacer = findViewById(R.id.mainSpacer)
        toggleSitesButton = findViewById(R.id.btnToggleSites)
        toggleModesButton = findViewById(R.id.btnToggleModes)
        startButton = findViewById(R.id.btnStart)
        stopButton = findViewById(R.id.btnStop)
        darkThemeSwitch = findViewById(R.id.switchDarkTheme)
        extendedInfoSwitch = findViewById(R.id.switchExtendedInfo)
        clickableNotificationsSwitch = findViewById(R.id.switchClickableNotifications)
        clickableDotSwitch = findViewById(R.id.switchClickableDot)
        dotSizeLabel = findViewById(R.id.dotSizeLabel)
        dotSizeSlider = findViewById(R.id.sliderDotSize)
        diagnosticsScroll = findViewById(R.id.diagnosticsScroll)
        diagnosticsText = findViewById(R.id.diagnosticsText)
        modeRadioGroup = findViewById(R.id.modeRadioGroup)
        signalTower = findViewById(R.id.signalTower)
        signalTower.setOnClickListener { showSystemDiagnosticsDialog() }

        ensureProbeDefaultsUpdated()
        setupSitesList()
        loadLastMode()
        setupListeners()
        setupMaterialButtons()
        updateExpandableBlocks()

        ContextCompat.registerReceiver(
            this,
            statusReceiver,
            IntentFilter(WhitelistDetectorService.ACTION_STATUS_UPDATE),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        checkPermissions()
        restoreLastStatus()
        updateActionButtonText()
        scheduleSystemInfoRefresh()
    }

    private fun restoreLastStatus() {
        val serviceVisible = isServiceVisibleToSystem(WhitelistDetectorService::class.java)
        currentStatus = if (serviceVisible) {
            val statusAt = prefs.getLong(KEY_LAST_STATUS_AT_MS, 0L)
            val statusFresh = System.currentTimeMillis() - statusAt <= LAST_STATUS_STALE_MS
            if (statusFresh) {
                prefs.getString(KEY_LAST_STATUS, "UNKNOWN") ?: "UNKNOWN"
            } else {
                "UNKNOWN"
            }
        } else if (isServiceHeartbeatFresh()) {
            "UNKNOWN"
        } else {
            "STOPPED"
        }
        updateStatusText(currentStatus)
        updateTowerStatus(currentStatus)
    }

    private fun applySavedTheme() {
        AppCompatDelegate.setDefaultNightMode(
            if (prefs.getBoolean(KEY_DARK_THEME, true)) {
                AppCompatDelegate.MODE_NIGHT_YES
            } else {
                AppCompatDelegate.MODE_NIGHT_NO
            }
        )
    }

    private fun setupSystemInsets() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        updateSystemBarAppearance()
        val root = findViewById<View>(R.id.rootContainer)
        val initialLeft = root.paddingLeft
        val initialTop = root.paddingTop
        val initialRight = root.paddingRight
        val initialBottom = root.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val displayCutout = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
            view.setPadding(
                initialLeft + maxOf(systemBars.left, displayCutout.left),
                initialTop + maxOf(systemBars.top, displayCutout.top),
                initialRight + maxOf(systemBars.right, displayCutout.right),
                initialBottom + maxOf(systemBars.bottom, displayCutout.bottom)
            )
            insets
        }
        ViewCompat.requestApplyInsets(root)
    }

    private fun updateSystemBarAppearance() {
        val nightMode = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        val isDarkTheme = nightMode == Configuration.UI_MODE_NIGHT_YES
        window.statusBarColor = colorResource(R.color.surface)
        window.navigationBarColor = colorResource(R.color.surface)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = !isDarkTheme
            isAppearanceLightNavigationBars = !isDarkTheme
        }
    }

    private fun setupListeners() {
        modeRadioGroup.setOnCheckedChangeListener { _, _ ->
            if (isServiceRunning(WhitelistDetectorService::class.java)) {
                startServiceWithMode()
            } else {
                saveSelectedMode()
            }
        }

        startButton.setOnClickListener { handleStartButtonClick() }
        stopButton.setOnClickListener { handleStopButtonClick() }
        findViewById<MaterialButton>(R.id.btnAddWhitelist).setOnClickListener { addSite(SiteGroup.WHITELIST) }
        findViewById<MaterialButton>(R.id.btnAddFull).setOnClickListener { addSite(SiteGroup.FULL_ACCESS) }
        findViewById<MaterialButton>(R.id.btnResetDefault).setOnClickListener { resetToDefaultSites() }

        toggleSitesButton.setOnClickListener {
            sitesExpanded = !sitesExpanded
            if (sitesExpanded) modesExpanded = false
            updateExpandableBlocks()
        }
        toggleModesButton.setOnClickListener {
            modesExpanded = !modesExpanded
            if (modesExpanded) sitesExpanded = false
            updateExpandableBlocks()
        }

        darkThemeSwitch.isChecked = prefs.getBoolean(KEY_DARK_THEME, true)
        darkThemeSwitch.setOnCheckedChangeListener { _, isChecked ->
            prefs.edit().putBoolean(KEY_DARK_THEME, isChecked).apply()
            AppCompatDelegate.setDefaultNightMode(
                if (isChecked) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO
            )
        }

        extendedInfoSwitch.isChecked = prefs.getBoolean(KEY_EXTENDED_INFO, false)
        extendedInfoSwitch.setOnCheckedChangeListener { _, isChecked ->
            prefs.edit()
                .putBoolean(KEY_EXTENDED_INFO, isChecked)
                .remove(permissionPromptedKey(android.Manifest.permission.ACCESS_FINE_LOCATION))
                .remove(permissionPromptedKey(android.Manifest.permission.READ_PHONE_STATE))
                .apply()
            cachedSystemInfo = null
            if (isChecked) {
                checkPermissions()
            }
            refreshCachedSystemInfo()
        }

        clickableNotificationsSwitch.isChecked = prefs.getBoolean(KEY_CLICKABLE_NOTIFICATIONS, false)
        clickableNotificationsSwitch.setOnCheckedChangeListener { _, isChecked ->
            prefs.edit().putBoolean(KEY_CLICKABLE_NOTIFICATIONS, isChecked).apply()
            refreshRunningServiceConfiguration()
        }

        clickableDotSwitch.isChecked = prefs.getBoolean(KEY_CLICKABLE_DOT, false)
        clickableDotSwitch.setOnCheckedChangeListener { _, isChecked ->
            prefs.edit().putBoolean(KEY_CLICKABLE_DOT, isChecked).apply()
            refreshRunningServiceConfiguration()
        }

        val savedDotSize = prefs.getInt(KEY_DOT_SIZE_PX, DEFAULT_DOT_SIZE_PX)
            .coerceIn(MIN_DOT_SIZE_PX, MAX_DOT_SIZE_PX)
        dotSizeSlider.valueFrom = MIN_DOT_SIZE_PX.toFloat()
        dotSizeSlider.valueTo = MAX_DOT_SIZE_PX.toFloat()
        dotSizeSlider.stepSize = 1f
        dotSizeSlider.value = savedDotSize.toFloat()
        updateDotSizeLabel(savedDotSize)
        dotSizeSlider.addOnChangeListener { _, value, fromUser ->
            if (!fromUser) return@addOnChangeListener
            val size = value.toInt().coerceIn(MIN_DOT_SIZE_PX, MAX_DOT_SIZE_PX)
            prefs.edit().putInt(KEY_DOT_SIZE_PX, size).apply()
            updateDotSizeLabel(size)
        }
        dotSizeSlider.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: Slider) = Unit
            override fun onStopTrackingTouch(slider: Slider) {
                refreshRunningServiceConfiguration()
            }
        })
    }

    private fun updateDotSizeLabel(sizePx: Int) {
        dotSizeLabel.text = getString(R.string.dot_size, sizePx)
    }

    private fun refreshRunningServiceConfiguration() {
        if (isServiceRunning(WhitelistDetectorService::class.java)) {
            startServiceWithMode(guardClick = false)
        }
    }

    private fun setupMaterialButtons() {
        styleOutlinedActionButton(findViewById(R.id.btnAddWhitelist), COLOR_WHITELIST)
        styleOutlinedActionButton(findViewById(R.id.btnAddFull), COLOR_FULL_ACCESS)
    }

    private fun initializeDefaultSitesIfNeeded() {
        if (!prefs.getBoolean(KEY_FIRST_LAUNCH, true)) return

        prefs.edit()
            .putStringSet(KEY_WHITELIST_SITES, DEFAULT_WHITELIST)
            .putStringSet(KEY_FULL_ACCESS_SITES, DEFAULT_FULL_ACCESS)
            .putString(KEY_LAST_MODE, MODE_BOTH)
            .putBoolean(KEY_DARK_THEME, true)
            .putBoolean(KEY_FIRST_LAUNCH, false)
            .putInt(KEY_DEFAULTS_VERSION, DEFAULTS_VERSION)
            .apply()
    }

    private fun ensureProbeDefaultsUpdated() {
        if (prefs.getInt(KEY_DEFAULTS_VERSION, 0) >= DEFAULTS_VERSION) return

        val currentFullAccess = prefs.getStringSet(KEY_FULL_ACCESS_SITES, emptySet()).orEmpty()
        prefs.edit()
            .putStringSet(KEY_FULL_ACCESS_SITES, currentFullAccess + DEFAULT_FULL_ACCESS)
            .putInt(KEY_DEFAULTS_VERSION, DEFAULTS_VERSION)
            .apply()
    }

    private fun resetToDefaultSites() {
        prefs.edit()
            .putStringSet(KEY_WHITELIST_SITES, DEFAULT_WHITELIST)
            .putStringSet(KEY_FULL_ACCESS_SITES, DEFAULT_FULL_ACCESS)
            .apply()

        setupSitesList()
        Toast.makeText(this, "Сайты восстановлены по умолчанию", Toast.LENGTH_SHORT).show()
    }

    private fun setupSitesList() {
        sitesContainer.removeAllViews()

        val whitelistSites = prefs.getStringSet(KEY_WHITELIST_SITES, emptySet()).orEmpty().sorted()
        val fullSites = prefs.getStringSet(KEY_FULL_ACCESS_SITES, emptySet()).orEmpty().sorted()

        whitelistSites.forEach { url -> addSiteRow(url, SiteGroup.WHITELIST) }
        fullSites.forEach { url -> addSiteRow(url, SiteGroup.FULL_ACCESS) }
        updateExpandableBlocks()
    }

    private fun addSiteRow(url: String, group: SiteGroup) {
        val accent = if (group == SiteGroup.WHITELIST) COLOR_WHITELIST else COLOR_FULL_ACCESS
        val card = MaterialCardView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(10)
            }
            radius = dp(8).toFloat()
            cardElevation = dp(1).toFloat()
            setCardBackgroundColor(colorResource(R.color.surface_elevated))
            strokeWidth = dp(1)
            strokeColor = accent
        }

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(14), dp(10), dp(10), dp(10))
        }

        val urlText = TextView(this).apply {
            text = url
            textSize = 15f
            setTextColor(colorResource(R.color.text_primary))
            setSingleLine(false)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val deleteBtn = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = getString(R.string.delete)
            minWidth = 0
            minHeight = dp(40)
            strokeWidth = dp(1)
            strokeColor = ColorStateList.valueOf(colorResource(R.color.danger))
            setTextColor(colorResource(R.color.danger))
            setOnClickListener { removeSite(url, group) }
        }

        row.addView(urlText)
        row.addView(deleteBtn)
        card.addView(row)
        sitesContainer.addView(card)
    }

    private fun addSite(group: SiteGroup) {
        val input = EditText(this).apply {
            hint = "https://example.com"
            inputType = InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine(true)
        }

        themedDialogBuilder()
            .setTitle(if (group == SiteGroup.WHITELIST) "Добавить в белый список" else "Добавить полный доступ")
            .setView(input)
            .setPositiveButton("Добавить") { _, _ ->
                val normalizedUrl = normalizeUrl(input.text.toString())
                if (normalizedUrl == null) {
                    Toast.makeText(this, "Введите корректный адрес сайта", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }

                val key = group.preferenceKey
                val currentSet = prefs.getStringSet(key, emptySet()).orEmpty().toMutableSet()
                currentSet.add(normalizedUrl)
                prefs.edit().putStringSet(key, currentSet).apply()
                setupSitesList()
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun removeSite(url: String, group: SiteGroup) {
        val currentSet = prefs.getStringSet(group.preferenceKey, emptySet()).orEmpty().toMutableSet()
        currentSet.remove(url)
        prefs.edit().putStringSet(group.preferenceKey, currentSet).apply()
        setupSitesList()
    }

    private fun loadLastMode() {
        when (prefs.getString(KEY_LAST_MODE, MODE_BOTH)) {
            MODE_OVERLAY -> modeRadioGroup.check(R.id.radioOverlay)
            MODE_NOTIFICATION -> modeRadioGroup.check(R.id.radioNotification)
            else -> modeRadioGroup.check(R.id.radioBoth)
        }
    }

    private fun saveSelectedMode(): String {
        val mode = when (modeRadioGroup.checkedRadioButtonId) {
            R.id.radioOverlay -> MODE_OVERLAY
            R.id.radioNotification -> MODE_NOTIFICATION
            else -> MODE_BOTH
        }
        prefs.edit().putString(KEY_LAST_MODE, mode).apply()
        return mode
    }

    private fun handleStartButtonClick() {
        if (actionInProgress) return
        if (isServiceReadyForIpLookup()) {
            showCurrentIpDialog()
        } else if (isServiceRunning(WhitelistDetectorService::class.java)) {
            appendDiagnostic("service already running")
        } else {
            startServiceWithMode()
        }
    }

    private fun isServiceReadyForIpLookup(): Boolean {
        return currentStatus == "FULL_ACCESS" && isServiceRunning(WhitelistDetectorService::class.java)
    }

    private fun handleStopButtonClick() {
        if (actionInProgress) return
        if (isServiceRunning(WhitelistDetectorService::class.java)) {
            stopDetectorService()
        } else {
            showCurrentIpDialog()
        }
    }

    private fun startServiceWithMode(guardClick: Boolean = true) {
        if (guardClick && actionInProgress) return
        if (guardClick) {
            actionInProgress = true
            setActionButtonsEnabled(false)
        }
        val intent = Intent(this, WhitelistDetectorService::class.java).apply {
            putExtra(WhitelistDetectorService.EXTRA_MODE, saveSelectedMode())
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        if (guardClick) {
            startButton.postDelayed({
                actionInProgress = false
                setActionButtonsEnabled(true)
                updateActionButtonText()
            }, CLICK_GUARD_MS)
        }
        updateActionButtonText()
    }

    private fun stopDetectorService() {
        if (actionInProgress) return
        actionInProgress = true
        setActionButtonsEnabled(false)
        stopService(Intent(this, WhitelistDetectorService::class.java))
        appendDiagnostic("service stopped")
        currentStatus = "STOPPED"
        prefs.edit()
            .putString(KEY_LAST_STATUS, currentStatus)
            .putLong(KEY_LAST_STATUS_AT_MS, System.currentTimeMillis())
            .putBoolean(KEY_SERVICE_RUNNING, false)
            .putLong(KEY_SERVICE_HEARTBEAT_MS, 0L)
            .apply()
        updateStatusText("STOPPED")
        updateTowerStatus("UNKNOWN")
        stopButton.postDelayed({
            actionInProgress = false
            setActionButtonsEnabled(true)
            updateActionButtonText()
        }, CLICK_GUARD_MS)
    }

    private fun updateActionButtonText() {
        val serviceRunning = isServiceRunning(WhitelistDetectorService::class.java)
        startButton.text = when {
            isServiceReadyForIpLookup() -> getString(R.string.my_ip)
            serviceRunning -> getString(R.string.running)
            else -> getString(R.string.start)
        }
        stopButton.text = if (serviceRunning) {
            getString(R.string.stop)
        } else {
            getString(R.string.my_ip)
        }
    }

    private fun showCurrentIpDialog() {
        if (actionInProgress) return
        lifecycleScope.launch {
            actionInProgress = true
            setActionButtonsEnabled(false)
            startButton.text = "..."
            val vpnActive = isVpnActive()
            val ipInfo = try {
                Pair(
                    fetchPublicIpByHttp(),
                    fetchPublicIpByWebRtc()
                )
            } catch (error: Throwable) {
                "недоступно" to "недоступно"
            } finally {
                actionInProgress = false
                setActionButtonsEnabled(true)
                updateActionButtonText()
            }

            val messageView = TextView(this@MainActivity).apply {
                text = buildString {
                    append("HTTP: ${ipInfo.first}")

                    append("\nWebRTC: ${ipInfo.second}")
                    if (vpnActive) append("\nВы подключены через VPN")
                }
                setTextColor(dialogTextColor())
                textSize = 16f
                setPadding(dp(24), dp(8), dp(24), 0)
            }
            themedDialogBuilder()
                .setTitle(getString(R.string.ip_dialog_title))
                .setView(messageView)
                .setPositiveButton("OK", null)
                .show()
        }
    }

    private fun updateVpnState() {
        prefs.edit().putBoolean(KEY_VPN_ACTIVE, isVpnActive()).apply()
    }

    private fun isVpnActive(): Boolean {
        return runCatching {
            val connectivity = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
            connectivity.allNetworks.any { network ->
                connectivity.getNetworkCapabilities(network)
                    ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            }
        }.getOrElse {
            prefs.getBoolean(KEY_VPN_ACTIVE, false)
        }
    }
    private fun showSystemDiagnosticsDialog() {
        if (actionInProgress) return
        lifecycleScope.launch {
            val messageView = TextView(this@MainActivity).apply {
                text = cachedSystemInfo ?: "Обновляю диагностику..."
                setTextColor(dialogTextColor())
                textSize = 15f
                setPadding(dp(24), dp(8), dp(24), 0)
            }
            val scrollView = ScrollView(this@MainActivity).apply {
                setBackgroundColor(dialogSurfaceColor())
                addView(messageView)
            }
            themedDialogBuilder()
                .setTitle("Диагностика")
                .setView(scrollView)
                .setPositiveButton("OK", null)
                .show()

            if (cachedSystemInfo == null) {
                cachedSystemInfo = withContext(Dispatchers.Default) { buildSystemInfo() }
                messageView.text = cachedSystemInfo
            }
        }
    }

    private fun setActionButtonsEnabled(enabled: Boolean) {
        startButton.isEnabled = enabled
        stopButton.isEnabled = enabled
        signalTower.isEnabled = enabled
    }

    private fun scheduleSystemInfoRefresh() {
        if (systemInfoRefreshInProgress) return
        signalTower.postDelayed({
            refreshCachedSystemInfo()
        }, SYSTEM_INFO_REFRESH_DELAY_MS)
    }

    private fun refreshCachedSystemInfo() {
        lifecycleScope.launch {
            if (systemInfoRefreshInProgress) return@launch
            systemInfoRefreshInProgress = true
            try {
                cachedSystemInfo = withContext(Dispatchers.Default) { buildSystemInfo() }
            } finally {
                systemInfoRefreshInProgress = false
            }
        }
    }

    private fun buildSystemInfo(): String {
        val networkInfo = runCatching {
            val connectivity = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
            val network = connectivity.activeNetwork
            val caps = connectivity.getNetworkCapabilities(network)
            val transports = buildList {
                if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) add("Wi-Fi")
                if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true) add("Cellular")
                if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) add("VPN")
                if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true) add("Ethernet")
            }.ifEmpty { listOf("unknown") }.joinToString()
            transports
        }.getOrElse { error ->
            "unknown (${error.javaClass.simpleName})"
        }

        return buildString {
            appendLine("Система:")
            appendLine("Устройство: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE})")
            appendLine("Android: ${Build.VERSION.RELEASE} API ${Build.VERSION.SDK_INT}")
            appendLine("Патч безопасности: ${securityPatch()}")
            appendLine("Процессор: ${cpuName()}")
            appendLine("Архитектура: ${Build.SUPPORTED_ABIS.joinToString()}")
            appendLine("RAM: ${ramInfo()}")
            appendLine("Хранилище: ${storageInfo()}")
            appendLine("Экран: ${screenInfo()}")
            appendLine(rootSecurityInfo())
            appendLine("Uptime: ${uptimeInfo()}")
            if (prefs.getBoolean(KEY_EXTENDED_INFO, false)) {
                appendLine("Wi-Fi: ${wifiInfo()}")
                appendLine("Мобильная сеть: ${mobileInfo()}")
            }
            append("Активная сеть: $networkInfo")
        }
    }

    private fun securityPatch(): String {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Build.VERSION.SECURITY_PATCH.ifBlank { "недоступно" }
        } else {
            "недоступно"
        }
    }

    private fun cpuName(): String {
        val soc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            listOf(Build.SOC_MANUFACTURER, Build.SOC_MODEL)
                .filter { it.isNotBlank() }
                .joinToString(" ")
        } else {
            ""
        }
        if (soc.isNotBlank()) return soc

        return runCatching {
            File("/proc/cpuinfo")
                .readLines()
                .firstOrNull { it.startsWith("Hardware", ignoreCase = true) || it.startsWith("model name", ignoreCase = true) }
                ?.substringAfter(":")
                ?.trim()
                ?.takeIf { it.isNotBlank() }
        }.getOrNull() ?: "недоступно"
    }

    private fun ramInfo(): String {
        return runCatching {
            val activityManager = getSystemService(ACTIVITY_SERVICE) as ActivityManager
            val info = ActivityManager.MemoryInfo()
            activityManager.getMemoryInfo(info)
            "${formatBytes(info.availMem)} свободно / ${formatBytes(info.totalMem)} всего"
        }.getOrElse { "недоступно (${it.javaClass.simpleName})" }
    }

    private fun storageInfo(): String {
        return runCatching {
            val stat = StatFs(Environment.getDataDirectory().absolutePath)
            val free = stat.availableBytes
            val total = stat.totalBytes
            "${formatBytes(free)} свободно / ${formatBytes(total)} всего"
        }.getOrElse { "недоступно (${it.javaClass.simpleName})" }
    }

    private fun screenInfo(): String {
        return runCatching {
            val metrics = resources.displayMetrics
            "${metrics.widthPixels}x${metrics.heightPixels}, ${metrics.densityDpi} dpi"
        }.getOrElse { "недоступно (${it.javaClass.simpleName})" }
    }

    private fun rootStatus(): String {
        val magiskPaths = listOf(
            "/sbin/.magisk",
            "/data/adb/magisk",
            "/cache/magisk.log"
        )
        if (magiskPaths.any { File(it).exists() }) return "Magisk"

        val suPaths = listOf(
            "/system/bin/su",
            "/system/xbin/su",
            "/sbin/su",
            "/su/bin/su",
            "/vendor/bin/su"
        )
        return if (suPaths.any { File(it).exists() }) "Root" else "Нет"
    }

    private fun rootSecurityInfo(): String {
        val rootBeerStatus = runCatching {
            val rootBeer = RootBeer(this)
            RootCheckResult(
                rooted = rootBeer.isRooted,
                magisk = rootBeer.checkForMagiskBinary(),
                rootManagementApps = rootBeer.detectRootManagementApps(),
                dangerousApps = rootBeer.detectPotentiallyDangerousApps(),
                suBinary = rootBeer.checkForBinary("su"),
                dangerousProps = rootBeer.checkForDangerousProps()
            )
        }.getOrNull()

        val rooted = when {
            rootBeerStatus?.rooted == true -> "Да"
            rootStatus() != "Нет" -> "Да"
            else -> "Нет"
        }
        val magisk = when {
            rootBeerStatus?.magisk == true -> "Да"
            rootStatus() == "Magisk" -> "Да"
            else -> "Нет"
        }

        return buildString {
            appendLine("Root: $rooted")
            appendLine("Magisk: $magisk")
            appendLine("Bootloader: ${bootloaderStatus()}")
            appendLine("Custom recovery: ${customRecoveryStatus()}")
            appendLine("SafetyNet / Play Integrity: ${playIntegrityStatus()}")
            if (rootBeerStatus != null) {
                appendLine("Root apps: ${yesNo(rootBeerStatus.rootManagementApps)}")
                appendLine("Dangerous apps: ${yesNo(rootBeerStatus.dangerousApps)}")
                appendLine("su binary: ${yesNo(rootBeerStatus.suBinary)}")
                append("Dangerous props: ${yesNo(rootBeerStatus.dangerousProps)}")
            } else {
                append("RootBeer: недоступно")
            }
        }
    }

    private fun bootloaderStatus(): String {
        val verifiedBootState = getProp("ro.boot.verifiedbootstate")
        val flashLocked = getProp("ro.boot.flash.locked")
        val vbmetaDeviceState = getProp("ro.boot.vbmeta.device_state")
        val bootState = getProp("ro.boot.bootloader")

        return when {
            verifiedBootState in setOf("orange", "unlocked") -> "разблокирован"
            flashLocked == "0" -> "разблокирован"
            vbmetaDeviceState == "unlocked" -> "разблокирован"
            verifiedBootState == "green" || flashLocked == "1" || vbmetaDeviceState == "locked" -> "заблокирован"
            bootState.isNotBlank() -> "не определено ($bootState)"
            else -> "не определено"
        }
    }

    private fun customRecoveryStatus(): String {
        val recoveryProps = listOf(
            getProp("ro.twrp.boot"),
            getProp("ro.orangefox.build"),
            getProp("ro.pitchblack.version"),
            getProp("ro.shrp.version")
        )
        val recoveryFiles = listOf(
            "/system/bin/twrp",
            "/sbin/twrp",
            "/cache/recovery/last_log"
        )
        return if (recoveryProps.any { it.isNotBlank() } || recoveryFiles.any { File(it).exists() }) {
            "возможно установлено"
        } else {
            "не обнаружено"
        }
    }

    private fun playIntegrityStatus(): String {
        return "не проверено локально (нужен Play Integrity API)"
    }

    private fun getProp(name: String): String {
        return runCatching {
            val process = Runtime.getRuntime().exec(arrayOf("getprop", name))
            if (!process.waitFor(GETPROP_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                process.destroy()
                return@runCatching ""
            }
            process.inputStream.bufferedReader().readText().trim()
        }.getOrDefault("")
    }

    private fun yesNo(value: Boolean): String = if (value) "да" else "нет"

    private fun selinuxStatus(): String {
        return runCatching {
            when (File("/sys/fs/selinux/enforce").readText().trim()) {
                "1" -> "Enforcing"
                "0" -> "Permissive"
                else -> "недоступно"
            }
        }.getOrElse { "недоступно (${it.javaClass.simpleName})" }
    }

    private fun uptimeInfo(): String {
        val seconds = SystemClock.elapsedRealtime() / 1000
        val days = seconds / 86_400
        val hours = (seconds % 86_400) / 3_600
        val minutes = (seconds % 3_600) / 60
        return "${days}д ${hours}ч ${minutes}м"
    }

    private fun wifiInfo(): String {
        if (!hasPermission(android.Manifest.permission.ACCESS_FINE_LOCATION)) {
            return "нет разрешения геолокации"
        }
        return runCatching {
            val wifiManager = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
            val info = wifiManager.connectionInfo ?: return@runCatching "недоступно"
            val ssid = info.ssid
                ?.removePrefix("\"")
                ?.removeSuffix("\"")
                ?.takeIf { it.isNotBlank() && it != WifiManager.UNKNOWN_SSID }
                ?: "недоступно"
            "$ssid, ${info.rssi} dBm"
        }.getOrElse { "недоступно (${it.javaClass.simpleName})" }
    }

    private fun mobileInfo(): String {
        if (!hasPermission(android.Manifest.permission.READ_PHONE_STATE)) {
            return "нет разрешения телефона"
        }
        return runCatching {
            val telephonyManager = getSystemService(TELEPHONY_SERVICE) as TelephonyManager
            val operator = telephonyManager.networkOperatorName.takeIf { it.isNotBlank() } ?: "недоступно"
            val signal = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                runCatching {
                    val strengths = telephonyManager.signalStrength?.cellSignalStrengths.orEmpty()
                    strengths.firstOrNull()?.dbm?.let { "$it dBm" }
                }.getOrNull()
            } else {
                null
            } ?: "недоступно"
            "$operator, $signal"
        }.getOrElse { "недоступно (${it.javaClass.simpleName})" }
    }

    private fun hasPermission(permission: String): Boolean {
        return ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
    }

    private fun formatBytes(bytes: Long): String {
        val gib = bytes / 1024.0 / 1024.0 / 1024.0
        return String.format(java.util.Locale.US, "%.1f GB", gib)
    }

    private suspend fun fetchPublicIpByHttp(): String = withContext(Dispatchers.IO) {
        val endpoints = listOf(
            "https://api.ipify.org",
            "https://ifconfig.me/ip"
        )

        endpoints.firstNotNullOfOrNull { endpoint ->
            runCatching {
                val request = Request.Builder()
                    .url(endpoint)
                    .header("User-Agent", "WhiteListDetector/1.0")
                    .build()
                ipClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@use null
                    response.body?.string()?.trim()?.takeIf { it.matches(IP_ADDRESS_REGEX) }
                }
            }.getOrNull()
        } ?: "недоступно"
    }

    private suspend fun fetchPublicIpByWebRtc(): String {
        return withTimeoutOrNull(WEBRTC_LOOKUP_TIMEOUT_MS) {
            suspendCancellableCoroutine { continuation ->
                val webView = WebView(this@MainActivity)

                fun finish(value: String) {
                    if (continuation.isActive) {
                        continuation.resume(value.ifBlank { "недоступно" })
                    }
                    webView.stopLoading()
                    webView.destroy()
                }

                webView.settings.javaScriptEnabled = true
                webView.webChromeClient = WebChromeClient()
                webView.addJavascriptInterface(
                    object {
                        @JavascriptInterface
                        fun onResult(value: String) {
                            runOnUiThread { finish(value) }
                        }

                        @JavascriptInterface
                        fun onError(value: String) {
                            runOnUiThread { finish("недоступно") }
                        }
                    },
                    "AndroidBridge"
                )

                continuation.invokeOnCancellation {
                    runOnUiThread {
                        webView.stopLoading()
                        webView.destroy()
                    }
                }

                webView.loadDataWithBaseURL(
                    "https://localhost/",
                    WEBRTC_IP_HTML,
                    "text/html",
                    "UTF-8",
                    null
                )
            }
        } ?: "недоступно"
    }

    private fun isServiceRunning(serviceClass: Class<*>): Boolean {
        return isServiceVisibleToSystem(serviceClass)
    }

    private fun isServiceHeartbeatFresh(): Boolean {
        val heartbeatAt = prefs.getLong(KEY_SERVICE_HEARTBEAT_MS, 0L)
        return prefs.getBoolean(KEY_SERVICE_RUNNING, false) &&
            System.currentTimeMillis() - heartbeatAt <= SERVICE_HEARTBEAT_STALE_MS
    }

    @Suppress("DEPRECATION")
    private fun isServiceVisibleToSystem(serviceClass: Class<*>): Boolean {
        val manager = getSystemService(ACTIVITY_SERVICE) as ActivityManager
        return manager.getRunningServices(Int.MAX_VALUE).any { it.service.className == serviceClass.name }
    }

    private fun updateStatusText(status: String) {
        statusText.text = when (status) {
            "FULL_ACCESS" -> "Полный доступ к интернету"
            "WHITELIST" -> "Доступен только белый список"
            "NO_INTERNET" -> "Нет доступа к интернету"
            "STOPPED" -> "Сервис остановлен"
            "UNKNOWN" -> "Подождите обновления статистики"
            else -> getString(R.string.status_stopped)
        }
        statusText.setBackgroundColor(statusColor(status))
    }

    private fun updateTowerStatus(status: String) {
        val color = statusColor(status)
        signalTower.setColorFilter(color)
        pulseAnimation?.cancel()

        if (status == "UNKNOWN" || status == "STOPPED") {
            signalTower.clearAnimation()
            return
        }

        pulseAnimation = AlphaAnimation(0.45f, 1.0f).apply {
            duration = 800
            repeatMode = Animation.REVERSE
            repeatCount = Animation.INFINITE
        }
        signalTower.startAnimation(pulseAnimation)
    }

    private fun checkPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
            !Settings.canDrawOverlays(this) &&
            !prefs.getBoolean(KEY_OVERLAY_PERMISSION_PROMPTED, false)
        ) {
            showPermissionDialog(
                title = "Нужно разрешение",
                message = "Для плавающей точки разрешите показ поверх других окон.",
                positiveText = "Открыть настройки",
                action = {
                    prefs.edit().putBoolean(KEY_OVERLAY_PERMISSION_PROMPTED, true).apply()
                    overlayPermissionLauncher.launch(
                        Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION).apply {
                            data = Uri.parse("package:$packageName")
                        }
                    )
                },
                onSkip = {
                    prefs.edit().putBoolean(KEY_OVERLAY_PERMISSION_PROMPTED, true).apply()
                    checkPermissions()
                }
            )
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            shouldRequestRuntimePermission(android.Manifest.permission.POST_NOTIFICATIONS)
        ) {
            showPermissionDialog(
                title = "Нужно разрешение на уведомления",
                message = "Для предупреждений о доступе к интернету разрешите уведомления.",
                positiveText = "Разрешить",
                action = {
                    requestRuntimePermission(android.Manifest.permission.POST_NOTIFICATIONS)
                },
                onSkip = {
                    markRuntimePermissionPrompted(android.Manifest.permission.POST_NOTIFICATIONS)
                    checkPermissions()
                }
            )
            return
        }

        if (prefs.getBoolean(KEY_EXTENDED_INFO, false) &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
            shouldRequestRuntimePermission(android.Manifest.permission.ACCESS_FINE_LOCATION)
        ) {
            showPermissionDialog(
                title = "Нужно разрешение на геолокацию",
                message = "Для диагностики SSID Wi-Fi и уровня сигнала разрешите доступ к местоположению.",
                positiveText = "Разрешить",
                action = {
                    requestRuntimePermission(android.Manifest.permission.ACCESS_FINE_LOCATION)
                },
                onSkip = {
                    markRuntimePermissionPrompted(android.Manifest.permission.ACCESS_FINE_LOCATION)
                    checkPermissions()
                }
            )
            return
        }

        if (prefs.getBoolean(KEY_EXTENDED_INFO, false) &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
            shouldRequestRuntimePermission(android.Manifest.permission.READ_PHONE_STATE)
        ) {
            showPermissionDialog(
                title = "Нужно разрешение телефона",
                message = "Для диагностики оператора и параметров мобильной сети разрешите доступ к состоянию телефона.",
                positiveText = "Разрешить",
                action = {
                    requestRuntimePermission(android.Manifest.permission.READ_PHONE_STATE)
                },
                onSkip = {
                    markRuntimePermissionPrompted(android.Manifest.permission.READ_PHONE_STATE)
                    checkPermissions()
                }
            )
        }
    }

    private fun shouldRequestRuntimePermission(permission: String): Boolean {
        return ContextCompat.checkSelfPermission(this, permission) != PackageManager.PERMISSION_GRANTED &&
            !prefs.getBoolean(permissionPromptedKey(permission), false)
    }

    private fun requestRuntimePermission(permission: String) {
        pendingRuntimePermission = permission
        notificationPermissionLauncher.launch(permission)
    }

    private fun markRuntimePermissionPrompted(permission: String) {
        prefs.edit().putBoolean(permissionPromptedKey(permission), true).apply()
    }

    private fun permissionPromptedKey(permission: String): String {
        return "permission_prompted_$permission"
    }

    private fun isDarkThemeEnabled(): Boolean = prefs.getBoolean(KEY_DARK_THEME, true)

    private fun dialogSurfaceColor(): Int {
        return if (isDarkThemeEnabled()) Color.rgb(29, 35, 43) else Color.WHITE
    }

    private fun dialogTextColor(): Int {
        return if (isDarkThemeEnabled()) Color.rgb(243, 246, 250) else Color.rgb(23, 32, 42)
    }

    private fun themedDialogBuilder(): MaterialAlertDialogBuilder {
        delegate.applyDayNight()
        return MaterialAlertDialogBuilder(this, R.style.ThemeOverlay_WhiteListDetector_MaterialAlertDialog)
            .setBackground(ColorDrawable(dialogSurfaceColor()))
    }
    private fun showPermissionDialog(
        title: String,
        message: String,
        positiveText: String = "Продолжить",
        action: () -> Unit,
        onSkip: (() -> Unit)? = null
    ) {
        themedDialogBuilder()
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(positiveText) { _, _ -> action() }
            .setNegativeButton("Позже") { _, _ -> onSkip?.invoke() }
            .show()
    }

    private fun normalizeUrl(rawUrl: String): String? {
        val trimmed = rawUrl.trim()
        if (trimmed.isBlank()) return null

        val withScheme = if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            trimmed
        } else {
            "https://$trimmed"
        }

        val uri = Uri.parse(withScheme)
        return if (!uri.host.isNullOrBlank()) withScheme else null
    }

    private fun updateExpandableBlocks() {
        sitesContent.visibility = if (sitesExpanded) View.VISIBLE else View.GONE
        modesContent.visibility = if (modesExpanded) View.VISIBLE else View.GONE
        mainSpacer.visibility = if (sitesExpanded || modesExpanded) View.GONE else View.VISIBLE

        toggleSitesButton.text = if (sitesExpanded) {
            getString(R.string.sites_collapse)
        } else {
            "${getString(R.string.sites_expand)} (${sitesContainer.childCount})"
        }
        toggleModesButton.text = if (modesExpanded) getString(R.string.modes_collapse) else getString(R.string.modes_expand)
    }

    private fun appendDiagnostic(line: String) {
        if (diagnosticLines.size >= MAX_DIAGNOSTIC_LINES) {
            diagnosticLines.removeFirst()
        }
        diagnosticLines.addLast(line)
        diagnosticsText.text = buildDiagnosticsText()
        diagnosticsScroll.post { diagnosticsScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun buildDiagnosticsText(): SpannableStringBuilder {
        val builder = SpannableStringBuilder()
        diagnosticLines.forEachIndexed { index, line ->
            val start = builder.length
            builder.append(line)
            if (line.contains(PROBE_WARNING_MARKER)) {
                builder.setSpan(
                    ForegroundColorSpan(colorResource(R.color.danger)),
                    start,
                    builder.length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
            if (index < diagnosticLines.lastIndex) {
                builder.append('\n')
            }
        }
        return builder
    }

    private fun statusColor(status: String): Int {
        return when (status) {
            "FULL_ACCESS" -> COLOR_FULL_ACCESS
            "WHITELIST" -> COLOR_WHITELIST
            "NO_INTERNET" -> COLOR_NO_INTERNET
            else -> Color.GRAY
        }
    }

    private fun styleOutlinedActionButton(button: MaterialButton, strokeColor: Int) {
        button.backgroundTintList = ColorStateList.valueOf(colorResource(R.color.surface_elevated))
        button.strokeWidth = dp(2)
        button.strokeColor = ColorStateList.valueOf(strokeColor)
        button.setTextColor(strokeColor)
        button.cornerRadius = dp(8)
    }

    private fun colorResource(resourceId: Int): Int = ContextCompat.getColor(this, resourceId)

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        pulseAnimation?.cancel()
        signalTower.clearAnimation()
        runCatching { unregisterReceiver(statusReceiver) }
        super.onDestroy()
    }

    private enum class SiteGroup(val preferenceKey: String) {
        WHITELIST(KEY_WHITELIST_SITES),
        FULL_ACCESS(KEY_FULL_ACCESS_SITES)
    }

    private data class RootCheckResult(
        val rooted: Boolean,
        val magisk: Boolean,
        val rootManagementApps: Boolean,
        val dangerousApps: Boolean,
        val suBinary: Boolean,
        val dangerousProps: Boolean
    )

    companion object {
        private const val PREFS_NAME = "detector_prefs"
        private const val KEY_FIRST_LAUNCH = "first_launch"
        private const val KEY_DEFAULTS_VERSION = "defaults_version"
        private const val KEY_WHITELIST_SITES = "whitelist_sites"
        private const val KEY_FULL_ACCESS_SITES = "full_access_sites"
        private const val KEY_LAST_MODE = "last_mode"
        private const val KEY_DARK_THEME = "dark_theme"
        private const val KEY_EXTENDED_INFO = "extended_info"
        private const val KEY_CLICKABLE_NOTIFICATIONS = "clickable_notifications"
        private const val KEY_CLICKABLE_DOT = "clickable_dot"
        private const val KEY_DOT_SIZE_PX = "dot_size_px"
        private const val KEY_VPN_ACTIVE = "vpn_active"
        private const val KEY_SERVICE_RUNNING = "service_running"
        private const val KEY_SERVICE_HEARTBEAT_MS = "service_heartbeat_ms"
        private const val KEY_LAST_STATUS = "last_status"
        private const val KEY_LAST_STATUS_AT_MS = "last_status_at_ms"
        private const val KEY_OVERLAY_PERMISSION_PROMPTED = "overlay_permission_prompted"
        private const val MODE_OVERLAY = "overlay"
        private const val MODE_NOTIFICATION = "notification"
        private const val MODE_BOTH = "both"
        private const val DEFAULTS_VERSION = 2
        private const val MAX_DIAGNOSTIC_LINES = 120
        private const val IP_LOOKUP_TIMEOUT_MS = 5_000L
        private const val WEBRTC_LOOKUP_TIMEOUT_MS = 7_000L
        private const val CLICK_GUARD_MS = 900L
        private const val SERVICE_HEARTBEAT_STALE_MS = 45_000L
        private const val LAST_STATUS_STALE_MS = 45_000L
        private const val DEFAULT_DOT_SIZE_PX = 52
        private const val MIN_DOT_SIZE_PX = DEFAULT_DOT_SIZE_PX / 2
        private const val MAX_DOT_SIZE_PX = DEFAULT_DOT_SIZE_PX * 2
        private const val SYSTEM_INFO_REFRESH_DELAY_MS = 250L
        private const val GETPROP_TIMEOUT_MS = 150L
        private const val PROBE_WARNING_MARKER = "UNRELIABLE_PROBE"
        private val IP_ADDRESS_REGEX = Regex(
            """^(([0-9]{1,3}\.){3}[0-9]{1,3}|[0-9a-fA-F:]{2,})$"""
        )

        private val COLOR_FULL_ACCESS = Color.rgb(46, 125, 50)
        private val COLOR_WHITELIST = Color.rgb(239, 143, 0)
        private val COLOR_NO_INTERNET = Color.rgb(198, 40, 40)
        private val DEFAULT_WHITELIST = setOf("https://ya.ru", "https://vk.ru")
        private val DEFAULT_FULL_ACCESS = setOf(
            "https://www.gstatic.com/generate_204",
            "https://connectivitycheck.gstatic.com/generate_204",
            "https://www.cloudflare.com/cdn-cgi/trace",
            "https://www.wikipedia.org",
            "https://example.com",
            "https://www.google.com",
            "https://amazon.com"
        )
        private const val WEBRTC_IP_HTML = """
            <!doctype html>
            <html>
            <body>
            <script>
            (function () {
                const found = new Set();
                let finished = false;

                function publish(value) {
                    if (finished) return;
                    finished = true;
                    AndroidBridge.onResult(value || "недоступно");
                }

                function parseCandidate(candidate) {
                    const parts = candidate.split(" ");
                    const typIndex = parts.indexOf("typ");
                    if (typIndex < 0 || typIndex + 1 >= parts.length) return;

                    const type = parts[typIndex + 1];
                    const address = parts[4] || "";
                    const ipv4 = /^([0-9]{1,3}\.){3}[0-9]{1,3}$/.test(address);
                    const ipv6 = /^[0-9a-fA-F:]{2,}$/.test(address);
                    const isMdns = address.endsWith(".local");

                    if ((type === "srflx" || type === "relay") && (ipv4 || ipv6) && !isMdns) {
                        found.add(address);
                    }
                }

                try {
                    const pc = new RTCPeerConnection({
                        iceServers: [{ urls: "stun:stun.l.google.com:19302" }]
                    });

                    pc.createDataChannel("ip");
                    pc.onicecandidate = function (event) {
                        if (event && event.candidate && event.candidate.candidate) {
                            parseCandidate(event.candidate.candidate);
                            if (found.size > 0) publish(Array.from(found).join(", "));
                            return;
                        }
                        publish(Array.from(found).join(", "));
                    };

                    pc.createOffer()
                        .then(function (offer) { return pc.setLocalDescription(offer); })
                        .catch(function () { publish("недоступно"); });

                    setTimeout(function () {
                        publish(Array.from(found).join(", "));
                        try { pc.close(); } catch (ignored) {}
                    }, 5500);
                } catch (error) {
                    AndroidBridge.onError(String(error));
                }
            })();
            </script>
            </body>
            </html>
        """
    }
}
