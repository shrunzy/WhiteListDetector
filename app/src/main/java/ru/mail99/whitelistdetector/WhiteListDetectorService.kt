package ru.mail99.whitelistdetector

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.ShapeDrawable
import android.graphics.drawable.shapes.OvalShape
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.IBinder
import android.util.Log
import android.view.Gravity
import android.view.WindowManager
import android.widget.ImageView
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.TimeUnit
import java.util.Locale

class WhitelistDetectorService : Service() {

    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val client = OkHttpClient.Builder()
        .dns(CachingDns(DNS_CACHE_TTL_MS))
        .connectTimeout(PROBE_CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .readTimeout(PROBE_READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .callTimeout(PROBE_CALL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .followRedirects(true)
        .build()

    private var monitorJob: Job? = null
    private var networkChangeJob: Job? = null
    private var overlayView: ImageView? = null
    private var windowManager: WindowManager? = null
    private var currentMode = MODE_BOTH
    private var alertShownForCurrentOutage = false
    private var networkCallbackRegistered = false
    private var networkCallbackRegisteredAtMs = 0L
    private var lastNetworkSignature: String? = null
    private val checkMutex = Mutex()
    private val probeStats = ConcurrentHashMap<String, ProbeStats>()

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            scheduleNetworkChangedCheck("available", signature = null, force = true)
        }

        override fun onLost(network: Network) {
            scheduleNetworkChangedCheck("lost", signature = null, force = true)
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            scheduleNetworkChangedCheck(
                reason = "capabilities",
                signature = networkCapabilities.signature(),
                force = false
            )
        }
    }

    private enum class Status { FULL_ACCESS, WHITELIST, NO_INTERNET }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        currentMode = intent?.getStringExtra(EXTRA_MODE) ?: currentMode
        Log.i(TAG, "Service started. Mode: $currentMode")
        markServiceRunning()

        createNotificationChannels()
        startForeground(FOREGROUND_ID, createForegroundNotification())
        ensureProbeDefaultsUpdated()
        configureOverlay()
        registerNetworkCallback()
        startMonitoring()

        return START_STICKY
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return

        val notificationManager = getSystemService(NotificationManager::class.java)
        notificationManager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_SERVICE,
                "Детектор ограничений",
                NotificationManager.IMPORTANCE_MIN
            )
        )
        notificationManager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ALERTS,
                "Проблемы с интернетом",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Уведомления об ограничении или отсутствии интернета"
                enableLights(true)
                lightColor = Color.RED
            }
        )
    }

    private fun createForegroundNotification(): Notification {
        return NotificationCompat.Builder(this, CHANNEL_SERVICE)
            .setContentTitle("Детектор работает")
            .setContentText("Проверяет доступность сайтов")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setOngoing(true)
            .apply {
                if (isClickableNotificationsEnabled()) {
                    setContentIntent(openAppPendingIntent(REQUEST_OPEN_FROM_SERVICE_NOTIFICATION))
                }
            }
            .build()
    }

    private fun configureOverlay() {
        removeFloatingDot()

        if (currentMode == MODE_NOTIFICATION) return

        runCatching {
            windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
            overlayView = ImageView(this).apply {
                background = ShapeDrawable(OvalShape()).apply {
                    paint.color = Color.GRAY
                }
                if (isClickableDotEnabled()) {
                    isClickable = true
                    setOnClickListener { openMainActivity() }
                }
            }

            val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            }

            val overlayFlags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                if (isClickableDotEnabled()) 0 else WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE

            val params = WindowManager.LayoutParams(
                getDotSizePx(),
                getDotSizePx(),
                overlayType,
                overlayFlags,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.END
                x = 8
                y = -10
            }

            windowManager?.addView(overlayView, params)
        }.onFailure {
            Log.e(TAG, "Failed to show floating status dot", it)
        }
    }

    private fun getDotSizePx(): Int {
        return getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .getInt(KEY_DOT_SIZE_PX, DEFAULT_DOT_SIZE_PX)
            .coerceIn(MIN_DOT_SIZE_PX, MAX_DOT_SIZE_PX)
    }
    private fun removeFloatingDot() {
        runCatching {
            overlayView?.let { windowManager?.removeView(it) }
        }
        overlayView = null
    }

    private fun startMonitoring() {
        monitorJob?.cancel()
        monitorJob = serviceScope.launch {
            while (isActive) {
                runCheckCycle("interval")
                delay(CHECK_INTERVAL_MS)
            }
        }
    }

    private fun scheduleNetworkChangedCheck(reason: String, signature: String?, force: Boolean) {
        if (System.currentTimeMillis() - networkCallbackRegisteredAtMs < NETWORK_CALLBACK_WARMUP_MS) {
            signature?.let { lastNetworkSignature = it }
            sendDiagnostic("NETWORK", "$reason ignored during startup")
            return
        }

        if (!force && signature != null && signature == lastNetworkSignature) {
            return
        }

        signature?.let { lastNetworkSignature = it }
        sendDiagnostic("NETWORK", "$reason; check in 1s")
        networkChangeJob?.cancel()
        networkChangeJob = serviceScope.launch {
            delay(NETWORK_CHANGE_CHECK_DELAY_MS)
            runCheckCycle("network:$reason")
        }
    }

    private suspend fun runCheckCycle(reason: String) {
        checkMutex.withLock {
            markServiceRunning()
            sendDiagnostic("CHECK", "start ($reason)")
            val result = checkInternetStatus()
            sendDiagnostic("CHECK", "done -> ${result.status.name}")
            updateDot(result.status)
            showAlertIfNeeded(result.status)
            saveLastStatus(result.status)
            sendStatusBroadcast(result.status, result.details)
        }
    }

    private fun registerNetworkCallback() {
        if (networkCallbackRegistered) return

        runCatching {
            val connectivityManager = getSystemService(ConnectivityManager::class.java)
            connectivityManager.registerDefaultNetworkCallback(networkCallback)
            networkCallbackRegistered = true
            networkCallbackRegisteredAtMs = System.currentTimeMillis()
        }.onFailure {
            Log.w(TAG, "Failed to register network callback", it)
        }
    }

    private fun unregisterNetworkCallback() {
        if (!networkCallbackRegistered) return

        runCatching {
            val connectivityManager = getSystemService(ConnectivityManager::class.java)
            connectivityManager.unregisterNetworkCallback(networkCallback)
        }
        networkCallbackRegistered = false
    }

    private fun NetworkCapabilities.signature(): String {
        val transports = buildList {
            if (hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) add("wifi")
            if (hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) add("cellular")
            if (hasTransport(NetworkCapabilities.TRANSPORT_VPN)) add("vpn")
            if (hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) add("ethernet")
        }.sorted().joinToString(separator = "+")
        val internet = hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        val validated = hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        val notMetered = hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        return "$transports|internet=$internet|validated=$validated|notMetered=$notMetered"
    }

    private suspend fun checkInternetStatus(): CheckResult {
        val whitelistSites = getSites(KEY_WHITELIST_SITES)
        val fullAccessSites = getSites(KEY_FULL_ACCESS_SITES)
        val earlyFullAccessSent = AtomicBoolean(false)
        val fullAccessResults = probeGroup(fullAccessSites) { partialResults ->
            if (earlyFullAccessSent.compareAndSet(false, true)) {
                val details = linkedMapOf<String, ProbeResult>().apply {
                    putAll(partialResults)
                }
                updateDot(Status.FULL_ACCESS)
                showAlertIfNeeded(Status.FULL_ACCESS)
                saveLastStatus(Status.FULL_ACCESS)
                sendStatusBroadcast(Status.FULL_ACCESS, details)
            }
        }
        val fullAccessOk = fullAccessResults.values.any { it.accessible }

        val whitelistResults = probeGroup(whitelistSites)

        val details = linkedMapOf<String, ProbeResult>().apply {
            putAll(fullAccessResults)
            putAll(whitelistResults)
        }
        val whitelistOk = whitelistResults.values.any { it.accessible }

        val status = when {
            fullAccessOk -> Status.FULL_ACCESS
            whitelistOk -> Status.WHITELIST
            else -> Status.NO_INTERNET
        }

        return CheckResult(status, details)
    }

    private fun getSites(key: String): List<String> {
        return getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .getStringSet(key, emptySet())
            .orEmpty()
            .sorted()
    }

    private suspend fun probeGroup(
        urls: List<String>,
        onFirstAccessible: ((Map<String, ProbeResult>) -> Unit)? = null
    ): Map<String, ProbeResult> {
        if (urls.isEmpty()) return emptyMap()

        return supervisorScope {
            urls.chunked(MAX_PARALLEL_PROBES).fold(linkedMapOf<String, ProbeResult>()) { acc, chunk ->
                val chunkResults = chunk
                    .map { url ->
                        async {
                            val result = probe(url)
                            if (result.accessible) {
                                onFirstAccessible?.invoke(mapOf(url to result))
                            }
                            url to result
                        }
                    }
                    .awaitAll()
                acc.apply { putAll(chunkResults) }
            }
        }
    }

    private fun probe(url: String): ProbeResult {
        val headResult = executeProbe(
            Request.Builder()
                .url(url)
                .head()
                .header("Cache-Control", "no-cache")
                .build()
        )

        if (headResult.accessible || !headResult.shouldRetryWithGet) return headResult

        return executeProbe(
            Request.Builder()
                .url(url)
                .get()
                .header("Cache-Control", "no-cache")
                .header("Range", "bytes=0-0")
                .build()
        )
    }

    private fun executeProbe(request: Request): ProbeResult {
        val startedAt = System.nanoTime()
        val host = request.url.host
        val method = request.method
        sendDiagnostic(method, "$host start")

        return runCatching {
            client.newCall(request).execute().use { response ->
                val elapsedMs = elapsedMs(startedAt)
                recordProbeStats(host, method, response.code in 200..399)
                sendDiagnostic(method, "$host HTTP ${response.code} ${elapsedMs}ms")
                ProbeResult(
                    accessible = response.code in 200..599,
                    code = response.code,
                    method = method
                )
            }
        }.getOrElse { error ->
            val elapsedMs = elapsedMs(startedAt)
            val errorName = error.javaClass.simpleName
            recordProbeStats(host, method, positive = false)
            sendDiagnostic(method, "$host $errorName ${elapsedMs}ms")
            Log.d(TAG, "$method ${request.url} is not accessible: $errorName")
            ProbeResult(accessible = false, error = error.javaClass.simpleName, method = method)
        }
    }

    private fun recordProbeStats(host: String, method: String, positive: Boolean) {
        val now = System.currentTimeMillis()
        val key = "$method|$host"
        val stats = probeStats.compute(key) { _, current ->
            val next = current ?: ProbeStats(firstSeenAtMs = now)
            next.attempts += 1
            next.lastSeenAtMs = now
            if (positive) {
                next.positiveResponses += 1
            }
            next
        } ?: return

        val observedLongEnough = now - stats.firstSeenAtMs >= PROBE_WARNING_AFTER_MS
        val warningCooldownPassed = now - stats.lastWarningAtMs >= PROBE_WARNING_REPEAT_MS
        if (observedLongEnough && stats.positiveResponses == 0 && warningCooldownPassed) {
            stats.lastWarningAtMs = now
            sendDiagnostic(
                PROBE_WARNING_MARKER,
                "$method $host: no positive HTTP response for ${stats.attempts} attempts over >=1h"
            )
        }
    }

    private fun updateVpnState(vpnActive: Boolean = isVpnActive()): Boolean {
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_VPN_ACTIVE, vpnActive)
            .apply()
        return vpnActive
    }

    private fun isVpnActive(): Boolean {
        return runCatching {
            val connectivityManager = getSystemService(ConnectivityManager::class.java)
            connectivityManager.allNetworks.any { network ->
                connectivityManager.getNetworkCapabilities(network)
                    ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            }
        }.getOrDefault(false)
    }
    private fun sendDiagnostic(method: String, message: String) {
        sendBroadcast(Intent(ACTION_STATUS_UPDATE).apply {
            setPackage(packageName)
            putExtra(EXTRA_DIAGNOSTIC, "${timestamp()} $method $message")
        })
    }

    private fun elapsedMs(startedAt: Long): Long = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)

    private fun timestamp(): String {
        val now = System.currentTimeMillis()
        val totalSeconds = (now / 1000) % 86_400
        val hours = totalSeconds / 3_600
        val minutes = (totalSeconds % 3_600) / 60
        val seconds = totalSeconds % 60
        val millis = now % 1000
        return String.format(Locale.US, "%02d:%02d:%02d.%03d", hours, minutes, seconds, millis)
    }

    private fun markServiceRunning() {
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_SERVICE_RUNNING, true)
            .putLong(KEY_SERVICE_HEARTBEAT_MS, System.currentTimeMillis())
            .apply()
    }

    private fun markServiceStopped() {
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_SERVICE_RUNNING, false)
            .putLong(KEY_SERVICE_HEARTBEAT_MS, 0L)
            .apply()
    }
    private fun ensureProbeDefaultsUpdated() {
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        if (prefs.getInt(KEY_DEFAULTS_VERSION, 0) >= DEFAULTS_VERSION) return

        val currentFullAccess = prefs.getStringSet(KEY_FULL_ACCESS_SITES, emptySet()).orEmpty()
        prefs.edit()
            .putStringSet(KEY_FULL_ACCESS_SITES, currentFullAccess + DEFAULT_FULL_ACCESS_SITES)
            .putInt(KEY_DEFAULTS_VERSION, DEFAULTS_VERSION)
            .apply()
    }

    private fun updateDot(status: Status) {
        val color = when (status) {
            Status.FULL_ACCESS -> Color.rgb(46, 125, 50)
            Status.WHITELIST -> Color.rgb(239, 143, 0)
            Status.NO_INTERNET -> Color.rgb(198, 40, 40)
        }
        setDotColor(color)
    }

    private fun setDotColor(color: Int) {
        overlayView?.post {
            overlayView?.background?.mutate()?.setTint(color)
        }
    }

    private fun showAlertIfNeeded(status: Status) {
        if (currentMode == MODE_OVERLAY) return

        if (status == Status.FULL_ACCESS) {
            cancelAlert()
            alertShownForCurrentOutage = false
            return
        }

        if (alertShownForCurrentOutage) return

        val (title, text) = when (status) {
            Status.NO_INTERNET -> "Нет интернета" to "Проверьте подключение"
            Status.WHITELIST -> "Интернет ограничен" to "Доступна только часть сайтов"
            Status.FULL_ACCESS -> return
        }

        val notification = NotificationCompat.Builder(this, CHANNEL_ALERTS)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle(title)
            .setContentText(text)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setOngoing(true)
            .apply {
                if (isClickableNotificationsEnabled()) {
                    setContentIntent(openAppPendingIntent(REQUEST_OPEN_FROM_ALERT_NOTIFICATION))
                }
            }
            .build()

        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(ALERT_ID, notification)
        alertShownForCurrentOutage = true
    }

    private fun cancelAlert() {
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).cancel(ALERT_ID)
    }

    private fun openAppPendingIntent(requestCode: Int): PendingIntent {
        return PendingIntent.getActivity(
            this,
            requestCode,
            openAppIntent(),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun openMainActivity() {
        startActivity(openAppIntent())
    }

    private fun openAppIntent(): Intent {
        return Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
    }

    private fun isClickableNotificationsEnabled(): Boolean {
        return getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .getBoolean(KEY_CLICKABLE_NOTIFICATIONS, false)
    }

    private fun isClickableDotEnabled(): Boolean {
        return getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .getBoolean(KEY_CLICKABLE_DOT, false)
    }

    private fun sendStatusBroadcast(status: Status, details: Map<String, ProbeResult>) {
        sendBroadcast(Intent(ACTION_STATUS_UPDATE).apply {
            setPackage(packageName)
            putExtra(EXTRA_STATUS, status.name)
            putExtra(EXTRA_RESULTS, buildResultsString(details))
        })
    }

    private fun saveLastStatus(status: Status) {
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .edit()
            .putString(KEY_LAST_STATUS, status.name)
            .putLong(KEY_LAST_STATUS_AT_MS, System.currentTimeMillis())
            .apply()
    }

    private fun buildResultsString(details: Map<String, ProbeResult>): String {
        if (details.isEmpty()) return "Нет сайтов для проверки"

        return buildString {
            appendLine("Результаты проверки")
            appendLine()
            details.forEach { (url, result) ->
                val state = when {
                    result.code != null -> "HTTP ${result.code}"
                    result.error != null -> result.error
                    else -> "ERROR"
                }
                appendLine("$url -> $state")
            }
        }.trim()
    }

    override fun onDestroy() {
        monitorJob?.cancel()
        networkChangeJob?.cancel()
        unregisterNetworkCallback()
        serviceScope.cancel()
        markServiceStopped()
        cancelAlert()
        removeFloatingDot()
        super.onDestroy()
    }

    private class CachingDns(private val ttlMs: Long) : Dns {
        private val cache = ConcurrentHashMap<String, CacheEntry>()

        override fun lookup(hostname: String): List<InetAddress> {
            val now = System.currentTimeMillis()
            val cached = cache[hostname]
            if (cached != null && now - cached.savedAtMs <= ttlMs) {
                return cached.addresses
            }

            return try {
                Dns.SYSTEM.lookup(hostname).also { addresses ->
                    if (addresses.isNotEmpty()) {
                        cache[hostname] = CacheEntry(addresses, now)
                    }
                }
            } catch (error: UnknownHostException) {
                if (cached != null && now - cached.savedAtMs <= DNS_STALE_ON_FAILURE_MS) {
                    cached.addresses
                } else {
                    throw error
                }
            }
        }

        private data class CacheEntry(
            val addresses: List<InetAddress>,
            val savedAtMs: Long
        )
    }

    private data class CheckResult(
        val status: Status,
        val details: Map<String, ProbeResult>
    )

    private data class ProbeResult(
        val accessible: Boolean,
        val code: Int? = null,
        val error: String? = null,
        val method: String? = null
    ) {
        val shouldRetryWithGet: Boolean
            get() = !accessible && (code == null || code == 403 || code == 405 || code == 501)
    }

    private data class ProbeStats(
        val firstSeenAtMs: Long,
        var lastSeenAtMs: Long = firstSeenAtMs,
        var attempts: Int = 0,
        var positiveResponses: Int = 0,
        var lastWarningAtMs: Long = 0L
    )

    companion object {
        const val ACTION_STATUS_UPDATE = "ru.mail99.whitelistdetector.STATUS_UPDATE"
        const val EXTRA_MODE = "MODE"
        const val EXTRA_STATUS = "STATUS"
        const val EXTRA_RESULTS = "RESULTS"
        const val EXTRA_DIAGNOSTIC = "DIAGNOSTIC"

        private const val TAG = "WhitelistDetector"
        private const val PREFS_NAME = "detector_prefs"
        private const val KEY_LAST_STATUS = "last_status"
        private const val KEY_LAST_STATUS_AT_MS = "last_status_at_ms"
        private const val KEY_DEFAULTS_VERSION = "defaults_version"
        private const val KEY_WHITELIST_SITES = "whitelist_sites"
        private const val KEY_FULL_ACCESS_SITES = "full_access_sites"
        private const val KEY_CLICKABLE_NOTIFICATIONS = "clickable_notifications"
        private const val KEY_CLICKABLE_DOT = "clickable_dot"
        private const val KEY_DOT_SIZE_PX = "dot_size_px"
        private const val KEY_VPN_ACTIVE = "vpn_active"
        private const val KEY_SERVICE_RUNNING = "service_running"
        private const val KEY_SERVICE_HEARTBEAT_MS = "service_heartbeat_ms"
        private const val MODE_OVERLAY = "overlay"
        private const val MODE_NOTIFICATION = "notification"
        private const val MODE_BOTH = "both"
        private const val CHANNEL_SERVICE = "detector_service"
        private const val CHANNEL_ALERTS = "internet_alert_v2"
        private const val FOREGROUND_ID = 1
        private const val ALERT_ID = 1001
        private const val REQUEST_OPEN_FROM_SERVICE_NOTIFICATION = 2001
        private const val REQUEST_OPEN_FROM_ALERT_NOTIFICATION = 2002
        private const val CHECK_INTERVAL_MS = 30_000L
        private const val NETWORK_CHANGE_CHECK_DELAY_MS = 1_000L
        private const val NETWORK_CALLBACK_WARMUP_MS = 2_000L
        private const val DEFAULT_DOT_SIZE_PX = 52
        private const val MIN_DOT_SIZE_PX = DEFAULT_DOT_SIZE_PX / 2
        private const val MAX_DOT_SIZE_PX = DEFAULT_DOT_SIZE_PX * 2
        private const val PROBE_CONNECT_TIMEOUT_MS = 1_500L
        private const val PROBE_READ_TIMEOUT_MS = 1_500L
        private const val PROBE_CALL_TIMEOUT_MS = 2_500L
        private const val MAX_PARALLEL_PROBES = 4
        private const val DNS_CACHE_TTL_MS = 10 * 60 * 1000L
        private const val DNS_STALE_ON_FAILURE_MS = 30 * 60 * 1000L
        private const val PROBE_WARNING_AFTER_MS = 60 * 60 * 1000L
        private const val PROBE_WARNING_REPEAT_MS = 10 * 60 * 1000L
        private const val PROBE_WARNING_MARKER = "UNRELIABLE_PROBE"
        private const val DEFAULTS_VERSION = 2

        private val DEFAULT_FULL_ACCESS_SITES = setOf(
            "https://www.gstatic.com/generate_204",
            "https://connectivitycheck.gstatic.com/generate_204",
            "https://www.cloudflare.com/cdn-cgi/trace",
            "https://www.wikipedia.org",
            "https://example.com"
        )
    }
}
