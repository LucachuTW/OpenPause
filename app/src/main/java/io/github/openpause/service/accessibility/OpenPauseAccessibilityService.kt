package io.github.openpause.service.accessibility

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import androidx.core.content.ContextCompat
import dagger.hilt.android.AndroidEntryPoint
import io.github.openpause.R
import io.github.openpause.domain.model.AppRule
import io.github.openpause.domain.repository.AppRuleRepository
import io.github.openpause.service.overlay.CountdownOverlayController
import io.github.openpause.service.overlay.CountdownResult
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.retry
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

@AndroidEntryPoint
class OpenPauseAccessibilityService : AccessibilityService() {
    @Inject lateinit var repository: AppRuleRepository
    @Inject lateinit var overlayController: CountdownOverlayController

    // An uncaught failure in one task would kill the process; Android then restarts the
    // service with a backoff and gives up after repeated crashes, so blocking stops for good.
    private val serviceScope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main.immediate +
            CoroutineExceptionHandler { _, error -> Log.e(LogTag, "Service task failed", error) },
    )
    private var enabledRules: Map<String, AppRule> = emptyMap()
    private val sessionTracker = ForegroundSessionTracker()
    private val usageTracker = SessionUsageTracker(UsageCarryOverMillis)
    private var activeDelayJob: Job? = null
    private var activeUsageLimitJob: Job? = null
    private var pendingCheckJob: Job? = null
    private var earlyStartJob: Job? = null

    /** A locked screen ends the session, so unlocking into a blocked app counts as a fresh open. */
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    pendingCheckJob?.cancel()
                    earlyStartJob?.cancel()
                    clearActiveSession()
                }
                // With no lock screen USER_PRESENT never arrives, so SCREEN_ON is the unlock;
                // the check itself skips while the keyguard is still up.
                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> scheduleForegroundCheck()
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        ContextCompat.registerReceiver(
            this,
            screenReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        serviceScope.launch {
            repository.observeEnabledRules()
                // Keep the last known rules and try again; giving up would silently stop blocking.
                .retry {
                    delay(RulesRetryMillis)
                    true
                }
                .collect { rules ->
                    val previousRules = enabledRules
                    enabledRules = rules.associateBy { it.packageName }
                    cancelSessionIfCurrentRuleWasDisabled()
                    applyChangedUsageLimit(previousRules)
                }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val eventPackage = event.packageName?.toString()
        if (eventPackage == applicationContext.packageName) return

        startEarlyIfBlockedAppOpens(eventPackage)
        // The event only says "something changed". It fires for the keyboard, heads-up
        // notifications, dialogs and launch animations too, so the decision is made from the
        // window stack once the burst has settled, never from the event's package.
        scheduleForegroundCheck()
    }

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        runCatching { unregisterReceiver(screenReceiver) }
        activeDelayJob?.cancel()
        activeUsageLimitJob?.cancel()
        pendingCheckJob?.cancel()
        earlyStartJob?.cancel()
        serviceScope.cancel()
        super.onDestroy()
    }

    /**
     * Waiting for the stack to settle leaves the blocked app visible for a moment before the
     * countdown covers it. When the event comes from a blocked app and the stack does not show
     * another app in front, start right away; the settled check that follows still ends the
     * session if the app turns out not to be in front.
     */
    private fun startEarlyIfBlockedAppOpens(packageName: String?) {
        if (!mayStartEarly(packageName)) return
        earlyStartJob?.cancel()
        earlyStartJob = serviceScope.launch {
            val snapshots = readWindowSnapshots() ?: return@launch
            // Reading can take a while; the state may have moved on in the meantime.
            if (!mayStartEarly(packageName)) return@launch
            val rule = enabledRules[packageName] ?: return@launch
            // Mid-launch the new window may not be readable yet; only another app in front says no.
            val top = topApplicationPackage(snapshots, ignoredPackages())
            if (top != null && top != rule.packageName) return@launch
            if (sessionTracker.onBlockedPackage(rule.packageName) == ForegroundSessionDecision.StartDelay) {
                startDelayForRule(rule)
            }
        }
    }

    private fun mayStartEarly(packageName: String?): Boolean {
        val rule = enabledRules[packageName] ?: return false
        return sessionTracker.activeBlockedPackageName != rule.packageName &&
            !sessionTracker.isSuppressing(rule.packageName) &&
            !isKeyguardLocked()
    }

    /** Replaces any pending check, so a burst of events leads to one read of the settled stack. */
    private fun scheduleForegroundCheck(
        delayMillis: Long = SettleMillis,
        retriesLeft: Int = ConfirmRetries,
    ) {
        pendingCheckJob?.cancel()
        pendingCheckJob = serviceScope.launch {
            delay(delayMillis)
            if (isKeyguardLocked()) return@launch
            val snapshots = readWindowSnapshots() ?: return@launch
            evaluateForeground(snapshots, retriesLeft)
        }
    }

    private fun evaluateForeground(snapshots: List<WindowSnapshot>, retriesLeft: Int) {
        val top = topApplicationPackage(snapshots, ignoredPackages())
        if (top == null) {
            // Mid-transition every app window can briefly report no content.
            retryForegroundCheck(retriesLeft)
            return
        }

        val rule = enabledRules[top]
        if (rule != null) {
            when (sessionTracker.onBlockedPackage(top)) {
                ForegroundSessionDecision.StartDelay -> startDelayForRule(rule)
                ForegroundSessionDecision.ContinueCurrentSession,
                ForegroundSessionDecision.IgnoreForcedCloseEcho,
                -> Unit
            }
            return
        }

        sessionTracker.clearSuppression()
        val active = sessionTracker.activeBlockedPackageName ?: return
        // A window of another app over the still-visible blocked app (a sheet, dialog or
        // sign-in popup) rides on its session. A replaced app drops out of the window list
        // once covered, but it can still be animating out, so look again before ending.
        if (mayStillBeOnScreen(snapshots, active)) {
            retryForegroundCheck(retriesLeft)
            return
        }
        // The user really is somewhere else; coming back counts as a fresh open.
        clearActiveSession()
    }

    /** Growing delays so a slow exit animation cannot outlast the retries. */
    private fun retryForegroundCheck(retriesLeft: Int) {
        if (retriesLeft <= 0) return
        val attempt = ConfirmRetries - retriesLeft + 1
        scheduleForegroundCheck(SettleMillis shl attempt, retriesLeft - 1)
    }

    /**
     * Reading a window's root is a blocking call into that app's UI thread, which waits up to
     * 5 s when the app is busy. The main thread also runs the full-screen countdown, which sits
     * above the lock screen and "app not responding" dialogs, so a stalled main thread would
     * leave the phone looking frozen. Reads run one at a time on a background thread instead.
     */
    private suspend fun readWindowSnapshots(): List<WindowSnapshot>? = withContext(WindowReader) {
        runCatching {
            windows.map {
                WindowSnapshot(
                    type = it.type,
                    layer = it.layer,
                    packageName = it.applicationPackageName(),
                    pictureInPicture = it.isInPictureInPictureMode,
                )
            }
        }.getOrNull()
    }

    /** Only application windows are ever matched by package, so the rest are not queried; nor
     *  are the up to 50 nodes [AccessibilityWindowInfo.getRoot] prefetches by default. */
    private fun AccessibilityWindowInfo.applicationPackageName(): String? {
        if (type != AccessibilityWindowInfo.TYPE_APPLICATION) return null
        val root = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) getRoot(0) else root
        return root?.packageName?.toString()
    }

    /** Packages that are never "the app the user switched to": our own windows, System UI, the
     *  keyboard, and system screens an app opens on its own behalf (share sheet, permission
     *  dialog, photo/file picker), so attaching a photo from a chat keeps the session. */
    private fun ignoredPackages(): Set<String> {
        val ime = Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
            ?.substringBefore('/')
        return SystemHelperPackages + listOfNotNull(applicationContext.packageName, ime)
    }

    private fun isKeyguardLocked(): Boolean =
        getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true

    private fun startDelayForRule(rule: AppRule) {
        activeDelayJob?.cancel()
        activeUsageLimitJob?.cancel()
        usageTracker.pause(SystemClock.elapsedRealtime())
        activeDelayJob = serviceScope.launch {
            val result = overlayController.showCountdown(
                windowContext = this@OpenPauseAccessibilityService,
                appLabel = rule.appLabel,
                waitSeconds = rule.waitTimeSeconds,
            )
            if (sessionTracker.activeBlockedPackageName != rule.packageName) return@launch
            when (result) {
                // NotShown: the overlay could not be added, but the usage limit is still enforced.
                CountdownResult.Completed, CountdownResult.NotShown -> startUsageLimitForRule(rule)
                CountdownResult.Dismissed -> closeBlockedApp(rule)
            }
        }
    }

    private fun startUsageLimitForRule(rule: AppRule) {
        activeUsageLimitJob?.cancel()
        val remainingMillis = usageTracker.start(
            packageName = rule.packageName,
            limitMillis = rule.usageLimitMinutes * 60_000L,
            now = SystemClock.elapsedRealtime(),
        )
        activeUsageLimitJob = serviceScope.launch {
            if (remainingMillis > UsageWarningMillis) {
                delay(remainingMillis - UsageWarningMillis)
                launch {
                    overlayController.showNotice(
                        windowContext = this@OpenPauseAccessibilityService,
                        text = getString(R.string.usage_limit_warning, rule.appLabel),
                    )
                }
                delay(UsageWarningMillis)
            } else {
                delay(remainingMillis)
            }
            if (sessionTracker.activeBlockedPackageName == rule.packageName) {
                usageTracker.reset(rule.packageName)
                closeBlockedApp(rule)
            }
        }
    }

    private fun closeBlockedApp(rule: AppRule) {
        sessionTracker.suppressForcedCloseEcho(
            packageName = rule.packageName,
            nowEpochMillis = System.currentTimeMillis(),
            durationMillis = ForcedCloseEchoSuppressionMillis,
        )
        performGlobalAction(GLOBAL_ACTION_HOME)
        clearActiveSession()
    }

    private fun clearActiveSession() {
        activeDelayJob?.cancel()
        activeDelayJob = null
        activeUsageLimitJob?.cancel()
        activeUsageLimitJob = null
        usageTracker.pause(SystemClock.elapsedRealtime())
        sessionTracker.endSession()
    }

    private fun cancelSessionIfCurrentRuleWasDisabled() {
        val activePackage = sessionTracker.activeBlockedPackageName ?: return
        if (activePackage !in enabledRules) {
            clearActiveSession()
        }
    }

    /** An edited limit applies to the session already running, not just the next one. */
    private fun applyChangedUsageLimit(previousRules: Map<String, AppRule>) {
        val activePackage = sessionTracker.activeBlockedPackageName ?: return
        val rule = enabledRules[activePackage] ?: return
        val limitChanged = previousRules[rule.packageName]?.usageLimitMinutes != rule.usageLimitMinutes
        if (limitChanged && activeUsageLimitJob?.isActive == true) {
            startUsageLimitForRule(rule)
        }
    }

    private companion object {
        private val WindowReader = Dispatchers.Default.limitedParallelism(1)
        private val SystemHelperPackages = setOf(
            "android", // resolver / share sheet up to Android 13
            "com.android.intentresolver", // share sheet on Android 14+
            "com.android.systemui", // shade, heads-up notifications, toasts
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "com.android.providers.media.module", // photo picker
            "com.google.android.providers.media.module",
            "com.android.documentsui",
            "com.google.android.documentsui",
        )
        private const val LogTag = "OpenPause"
        private const val SettleMillis = 250L
        private const val ConfirmRetries = 2
        private const val ForcedCloseEchoSuppressionMillis = 5_000L
        private const val RulesRetryMillis = 1_000L
        private const val UsageWarningMillis = 60_000L
        private const val UsageCarryOverMillis = 5 * 60_000L
    }
}
