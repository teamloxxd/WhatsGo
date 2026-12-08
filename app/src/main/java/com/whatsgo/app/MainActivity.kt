package com.whatsgo.app

import com.whatsgo.app.core.problemMessage
import kotlinx.coroutines.withContext
import com.whatsgo.app.core.crash.shareCrashLog
import com.whatsgo.app.core.crash.CrashLog
import com.whatsgo.app.core.ChatSession
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.Alignment
import androidx.compose.runtime.Composable
import androidx.compose.material3.Text
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.fillMaxWidth
import com.whatsgo.app.di.appContainer
import androidx.compose.runtime.setValue

import androidx.compose.runtime.getValue

import androidx.lifecycle.compose.collectAsStateWithLifecycle

import androidx.compose.runtime.saveable.rememberSaveable

import androidx.compose.runtime.produceState

import com.whatsgo.app.ui.setup.SetupCompleteScreen

import com.whatsgo.app.ui.setup.HistorySyncScreen
import com.whatsgo.app.ui.setup.SetupStep
import com.whatsgo.app.ui.setup.SetupWizard

import com.whatsgo.app.di.appViewModel

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.captionBar
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import com.whatsgo.app.core.LoginEvent
import com.whatsgo.app.session.getSession
import com.whatsgo.app.core.call.CallManager
import com.whatsgo.app.core.call.CallNotifications
import com.whatsgo.app.core.call.CallStage
import com.whatsgo.app.ui.navigation.AppNavGraph
import com.whatsgo.app.ui.login.LoginScreen
import com.whatsgo.app.ui.theme.ChatAppTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import com.whatsgo.app.core.HistorySyncService
import android.content.Intent
import com.whatsgo.app.core.update.UpdateDownloadService
import com.whatsgo.app.core.update.Updater
import java.io.File
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.ViewModelProvider
import kotlinx.coroutines.flow.first
import com.whatsgo.app.core.PhoneFormatter
import com.whatsgo.app.ui.updates.UpdateDialogs
import com.whatsgo.app.ui.updates.UpdateViewModel
import com.whatsgo.app.ui.theme.ThemeViewModel
class MainActivity : ComponentActivity() {
    private var presenceJob: kotlinx.coroutines.Job? = null
    @Volatile private var themeReady = false

    override fun onStart() {
        super.onStart()
        updatePresence(available = true)
        lifecycleScope.launch { com.whatsgo.app.core.background.ConnectionService.startIfEnabled(applicationContext) }
    }

    override fun onStop() {
        updatePresence(available = false)
        // nothing plays on once the app is hidden; turning the phone doesn't count
        if (!isChangingConfigurations) appContainer(this).voicePlayer.stop()
        super.onStop()
    }

    private fun updatePresence(available: Boolean) {
        presenceJob?.cancel()
        presenceJob = lifecycleScope.launch(Dispatchers.IO) {
            // a failure to open the engine is reported by openSession
            runCatching { getSession(applicationContext) }.getOrNull()?.setAppForeground(available)
        }
    }

    /** Opens the engine off the main thread, then shows the app, or what went wrong. */
    private fun openSession(themeViewModel: ThemeViewModel) {
        val open = appContainer(this).sessionManager.opened()
        // already open, as after a rotation: show at once so saved state is restored
        if (open != null) return showApp(themeViewModel, open)
        lifecycleScope.launch {
            CrashLog.writeMarker(applicationContext, "whatsgo-marker-4-engine-start.txt",
                "opening Go engine, ${java.util.Date()}")
            val result = withContext(Dispatchers.IO) { runCatching { getSession(applicationContext) } }
            result.fold(
                onSuccess = {
                    CrashLog.writeMarker(applicationContext, "whatsgo-marker-5-engine-ok.txt",
                        "engine opened, ${java.util.Date()}")
                    showApp(themeViewModel, it)
                },
                onFailure = { error ->
                    CrashLog.writeMarker(applicationContext, "whatsgo-marker-6-engine-failed.txt",
                        "engine failed: ${error.message}, ${java.util.Date()}")
                    CrashLog.logUncaught(applicationContext, "startup", error)
                    setContent {
                        ChatAppTheme(themeViewModel = themeViewModel) {
                            Surface(Modifier.fillMaxSize()) {
                                StartupFailedScreen(
                                    onRetry = { openSession(themeViewModel) },
                                    onShareLog = { shareCrashLog(this@MainActivity) }
                                )
                            }
                        }
                    }
                }
            )
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        val splash = installSplashScreen()
        splash.setKeepOnScreenCondition { !themeReady }
        super.onCreate(savedInstanceState)
        // arm32 diagnostic: markers in Downloads show how far startup got.
        CrashLog.writeMarker(this, "whatsgo-marker-3-activity.txt",
            "MainActivity onCreate, Android ${android.os.Build.VERSION.SDK_INT}, ${java.util.Date()}")
        val themeViewModel = ViewModelProvider(this, com.whatsgo.app.di.AppViewModelFactory)[ThemeViewModel::class.java]
        lifecycleScope.launch {
            themeViewModel.ready.first { it }
            themeReady = true
        }
        enableEdgeToEdge()
        lifecycleScope.launch {
            CallManager.state.collect { call ->
                // a call has the speaker to itself
                if (call != null && !call.isTerminal) appContainer(applicationContext).voicePlayer.pause()
                val incoming = call?.stage == CallStage.INCOMING
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                    setShowWhenLocked(incoming)
                    setTurnScreenOn(incoming)
                } else {
                    val flags = WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                        WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
                    if (incoming) window.addFlags(flags) else window.clearFlags(flags)
                }
            }
        }
        handleCallIntent(intent)
        handleInstallIntent(intent)
        lifecycleScope.launch(Dispatchers.Default) { PhoneFormatter.warmUp(applicationContext) }
        openSession(themeViewModel)
    }

    private fun showApp(themeViewModel: ThemeViewModel, session: ChatSession) {
        CallManager.attach(applicationContext, session)
        setContent {
            val context = LocalContext.current
            val updateViewModel: UpdateViewModel = appViewModel()
            var loggedIn by remember { mutableStateOf(session.isLoggedIn()) }
            val scope = rememberCoroutineScope()
            val settings = remember { com.whatsgo.app.data.SettingsRepository(context.applicationContext) }
            // null until read; someone already linked never sees the setup
            val setupDone by produceState<Boolean?>(null) {
                value = loggedIn || settings.getBoolean(SETUP_COMPLETE_KEY)
                if (loggedIn) settings.setBoolean(SETUP_COMPLETE_KEY, true)
            }
            var wizardFinished by rememberSaveable { mutableStateOf(false) }
            // kept here, so that Back from linking returns to the step it was reached from
            var setupStep by rememberSaveable { mutableStateOf(SetupStep.WELCOME) }
            var showAllSet by rememberSaveable { mutableStateOf(false) }
            var awaitingHistory by rememberSaveable { mutableStateOf(false) }
            // linking can be reported twice, by the login screen and by the session
            fun onLinked() {
                if (loggedIn) return
                if (setupDone == false) {
                    showAllSet = true
                    scope.launch { settings.setBoolean(SETUP_COMPLETE_KEY, true) }
                }
                awaitingHistory = true
                loggedIn = true
            }
            var historyRange by remember { mutableStateOf(session.historyRange) }

            val notificationPermissionLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.RequestPermission()
            ) { /* Result ignored: service still runs if denied, notification just hidden. */ }

            // the setup asks for notifications itself
            LaunchedEffect(setupDone) {
                if (setupDone == true && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    ContextCompat.checkSelfPermission(
                        context,
                        Manifest.permission.POST_NOTIFICATIONS
                    ) != PackageManager.PERMISSION_GRANTED
                ) {
                    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
            }

            LaunchedEffect(loggedIn) {
                if (loggedIn) {
                    scope.launch(Dispatchers.IO) { session.reconnectIfNeeded() }
                }
            }

            LaunchedEffect(session) {
                session.authState.collect { event ->
                    when (event) {
                        is LoginEvent.LoggedOut -> {
                            appContainer(context).voicePlayer.stop()
                            // setup starts again from its first page; saved state would skip it
                            wizardFinished = false
                            setupStep = SetupStep.WELCOME
                            showAllSet = false
                            awaitingHistory = false
                            // view models outlive recreate() and still hold the old session
                            viewModelStore.clear()
                            recreate()
                        }
                        is LoginEvent.Connected -> {
                            onLinked()
                        }
                        else -> {}
                    }
                }
            }

            ChatAppTheme(themeViewModel = themeViewModel) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    // a floating window draws its buttons in a caption bar over the top of the app
                    Box(Modifier.windowInsetsPadding(WindowInsets.captionBar), propagateMinConstraints = true) {
                        val themeSettings by themeViewModel.settings.collectAsStateWithLifecycle()
                        androidx.compose.runtime.CompositionLocalProvider(
                            com.whatsgo.app.ui.theme.LocalAvatarStyle provides themeSettings.avatarStyle
                        ) {
                        when {
                            loggedIn && awaitingHistory -> {
                                val percent by session.historyProgress.collectAsStateWithLifecycle()
                                val saved by session.historyImport.collectAsStateWithLifecycle()
                                val connection by session.connectionState.collectAsStateWithLifecycle()
                                HistorySyncScreen(
                                    percent = percent,
                                    saved = saved,
                                    connected = connection.state == "connected",
                                    onReady = { awaitingHistory = false }
                                )
                            }
                            loggedIn && showAllSet -> SetupCompleteScreen(onStart = { showAllSet = false })
                            loggedIn -> AppNavGraph(themeViewModel)
                            setupDone == null -> Unit
                            setupDone == false && !wizardFinished -> SetupWizard(
                                step = setupStep,
                                onStepChange = { setupStep = it },
                                theme = themeSettings,
                                onDarkModeChange = themeViewModel::setDarkModeOption,
                                onPaletteChange = themeViewModel::setPalette,
                                onPureBlackChange = themeViewModel::setPureBlack,
                                historyRange = historyRange,
                                onHistoryRangeChange = { historyRange = it; session.historyRange = it },
                                onFinish = { wizardFinished = true }
                            )
                            else -> {
                                LoginScreen(
                                    onLoginSuccess = ::onLinked,
                                    onBack = if (setupDone == false) ({ wizardFinished = false }) else null
                                )
                                UpdateDialogs(updateViewModel)
                            }
                        }
                        }
                        val storageBlocked by session.storageBlocked.collectAsStateWithLifecycle()
                        val link by session.connectionState.collectAsStateWithLifecycle()
                        val problem = if (loggedIn) link.problemMessage() else null
                        if (storageBlocked) WarningBanner(R.string.storage_blocked)
                        else if (problem != null) WarningBanner(problem)
                    }
                }
            }
        }
    }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleInstallIntent(intent)
        handleCallIntent(intent)
    }

    /** Tapping the call notification brings the full call UI back. */
    private fun handleCallIntent(i: Intent?) {
        if (i?.action == CallNotifications.ACTION_OPEN_CALL) CallManager.expand()
    }

    private fun handleInstallIntent(i: Intent?) {
        if (i?.action != UpdateDownloadService.ACTION_INSTALL) return
        val path = i.getStringExtra(UpdateDownloadService.EXTRA_PATH) ?: return
        i.action = null   // don't re-trigger on rotation
        val file = runCatching { File(path).canonicalFile }.getOrNull() ?: return
        if (file.parentFile == File(cacheDir, "updates").canonicalFile) Updater.install(this, file)
    }
}

@Composable
private fun WarningBanner(message: Int) {
    Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.TopCenter) {
        Surface(color = MaterialTheme.colorScheme.errorContainer, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(message), Modifier.padding(16.dp))
        }
    }
}

/** Set once the first-run setup has been finished, or skipped because a phone was already linked. */
private const val SETUP_COMPLETE_KEY = "setup_complete"
