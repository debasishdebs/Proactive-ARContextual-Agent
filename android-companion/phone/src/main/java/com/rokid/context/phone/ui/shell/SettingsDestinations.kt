package com.rokid.context.phone.ui.shell

import kotlinx.coroutines.launch
import com.rokid.context.core.model.carriesData
import com.rokid.context.core.model.normalized
import com.rokid.context.ai.local.LocalModels
import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import androidx.core.app.ActivityCompat
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.produceState
import androidx.compose.runtime.setValue
import com.rokid.context.phone.ui.settings.ai.AskPhotosUi
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.composable
import androidx.navigation.navArgument
import com.rokid.context.phone.canvas.CanvasGraph
import com.rokid.context.phone.canvas.CanvasService
import com.rokid.context.phone.canvas.DeveloperModeStore
import com.rokid.context.phone.canvas.ui.CanvasHomeRoute
import com.rokid.context.phone.canvas.ui.CanvasPipelineRoute
import com.rokid.context.phone.canvas.ui.CanvasWebRoute
import com.rokid.context.phone.ui.settings.DiagnosticsScreen
import com.rokid.context.phone.ui.settings.diagnostics.PhotoDimEval
import com.rokid.context.phone.ui.settings.diagnostics.PhotoDimEvalFactory
import com.rokid.context.phone.ui.settings.diagnostics.PhotoDimEvalGate
import com.rokid.context.phone.ui.settings.diagnostics.PhotoDimEvalScreen
import com.rokid.context.phone.ui.settings.diagnostics.PhotoDimEvalViewModel
import com.rokid.context.phone.ui.settings.DiagnosticsViewModel
import com.rokid.context.phone.ui.settings.LogsScreen
import com.rokid.context.phone.ui.settings.LogsViewModel
import com.rokid.context.phone.ui.settings.PersonaScreen
import com.rokid.context.phone.ui.settings.PersonaViewModel
import com.rokid.context.phone.ui.settings.SettingsRootScreen
import com.rokid.context.phone.ui.settings.SettingsRootViewModel
import com.rokid.context.phone.ui.settings.ai.EndpointEditorScreen
import com.rokid.context.phone.ui.settings.ai.EndpointEditorViewModel
import com.rokid.context.phone.ui.settings.ai.EndpointsListScreen
import com.rokid.context.phone.ui.settings.ai.EndpointsListViewModel
import com.rokid.context.phone.ui.settings.ai.LocalModelsRoute
import com.rokid.context.phone.ui.settings.ai.LocalModelsSource
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.runtime.remember
import kotlinx.coroutines.delay
import com.rokid.context.phone.ui.settings.ai.RolesScreen
import com.rokid.context.phone.ui.settings.ai.RolesViewModel
import com.rokid.context.phone.ui.settings.capture.CaptureSettingsScreen
import com.rokid.context.phone.ui.settings.flows.AgentFlowSummaries
import com.rokid.context.phone.ui.settings.flows.FlowViewModel
import com.rokid.context.phone.ui.settings.flows.FlowViewRoute
import com.rokid.context.phone.ui.settings.flows.FlowsListRoute
import com.rokid.context.phone.ui.settings.connectors.ActionsRoute
import com.rokid.context.phone.ui.settings.connectors.NotesRoute
import com.rokid.context.phone.ui.settings.connectors.ShoppingRoute
import com.rokid.context.phone.ui.settings.connectors.SourcesRoute
import com.rokid.context.phone.ui.settings.capture.CaptureSettingsViewModel
import kotlinx.coroutines.flow.map
import com.rokid.context.phone.ui.settings.capture.ContextSourcesRoute
import com.rokid.context.phone.ui.settings.capture.ContextSourcesViewModel
import com.rokid.context.phone.ui.settings.glasses.GlassesSettingsScreen
import com.rokid.context.phone.ui.settings.glasses.GlassesSettingsViewModel
import com.rokid.context.phone.ui.settings.inputs.PhoneInputsScreen
import com.rokid.context.phone.ui.settings.inputs.PhoneInputsViewModel
import com.rokid.context.phone.ui.settings.memory.MemorySettingsScreen
import com.rokid.context.phone.ui.settings.memory.MemorySettingsViewModel
import com.rokid.context.phone.ui.settings.memory.ReviewQueueScreen
import com.rokid.context.phone.ui.settings.memory.ReviewQueueViewModel
import com.rokid.context.phone.ui.settings.privacy.PrivacyRoute
import com.rokid.context.phone.ui.settings.privacy.zones.ZonesRoute
import com.rokid.context.phone.ui.settings.prompts.PromptEditorScreen
import com.rokid.context.phone.ui.settings.prompts.PromptEditorViewModel
import com.rokid.context.phone.ui.settings.prompts.PromptHistoryScreen
import com.rokid.context.phone.ui.settings.prompts.PromptHistoryViewModel
import com.rokid.context.phone.ui.settings.prompts.PromptsListScreen
import com.rokid.context.phone.ui.settings.prompts.PromptsListViewModel
import com.rokid.context.phone.ui.settings.retrieval.RetrievalSettingsScreen
import com.rokid.context.phone.ui.settings.retrieval.RetrievalViewModel

/** Re-checks every 30 s whether the wear signal has been missing long enough to warn. */
private val wearTicker: kotlinx.coroutines.flow.Flow<Unit> = kotlinx.coroutines.flow.flow { while (true) { emit(Unit); kotlinx.coroutines.delay(30_000L) } }

/** Settings tree routes (spec §2.1). Same rule as Destinations.kt: the only place these ViewModels are created. */
fun NavGraphBuilder.settingsDestinations(deps: PhoneDeps, nav: NavHostController, back: () -> Unit) {
    val s = deps.settings

    composable(Routes.SETTINGS) {
        val vm = viewModel { SettingsRootViewModel(deps.glasses, s.hud, s.voice.capabilities) }
        val state by vm.state.collectAsStateWithLifecycle()
        val devOn by DeveloperModeStore.get(LocalContext.current.applicationContext).enabled.collectAsStateWithLifecycle()
        val dataSaver by com.rokid.context.ai.datasaver.DataSaverGraph.get(LocalContext.current.applicationContext).settings.collectAsStateWithLifecycle()
        val modelPrivacy by com.rokid.context.ai.resolve.ModelPrivacyStore.get(LocalContext.current.applicationContext).mode.collectAsStateWithLifecycle()
        SettingsRootScreen(state.copy(dataSaver = com.rokid.context.phone.ui.settings.datasaver.DataSaverModel.rowSubtitle(dataSaver), modelPrivacy = com.rokid.context.phone.ui.settings.modelprivacy.ModelPrivacyModel.rowSubtitle(modelPrivacy)), live = Routes.LIVE_SETTINGS, onOpen = { nav.navigate(it) }, developerMode = devOn)
    }

    composable(Routes.SETTINGS_GLASSES) {
        val vm = viewModel { GlassesSettingsViewModel(deps.glasses, s.hud, voice = s.voice.capabilities, reauthorizeAction = s.reauthorize) }
        val state by vm.state.collectAsStateWithLifecycle()
        GlassesSettingsScreen(state, onBack = back, onVerbosity = vm::setVerbosity, onScale = vm::setScale, onPosition = vm::setPosition,
            onGesture = vm::setGesture, onReauthorize = vm::reauthorize, onResetGestures = vm::resetGestures, onIconCorner = vm::setIconCorner, onPopupSeconds = vm::setPopupSeconds, onWakeForCards = vm::setWakeForCards,
            onOpenNearby = { nav.navigate(Routes.SETTINGS_NEARBY) })
    }

    composable(Routes.SETTINGS_NEARBY) {
        val app = LocalContext.current.applicationContext
        val source = remember {
            com.rokid.context.phone.ui.settings.glasses.NearbyDevicesSource(
                paired = { com.rokid.context.link.CxrGlassesLink.isPaired(app) }, link = { deps.glasses.status.value.link },
                keepRunning = com.rokid.context.phone.hub.KeepRunningNearby.of(app), openGlassesSettings = back,
                closedByUser = { com.rokid.context.phone.hub.HubGraph.get(app).state.value.closedByUser },
                onEnabled = { com.rokid.context.phone.hub.HubGraph.get(app).positiveSignal() },
            )
        }
        com.rokid.context.phone.ui.settings.glasses.NearbyDevicesRoute(source, onBack = back)
    }

    composable(Routes.SETTINGS_DEVICE_CAPABILITIES) {
        val app = LocalContext.current.applicationContext
        val vm = viewModel { com.rokid.context.phone.ui.settings.devices.DeviceCapabilitiesViewModel(com.rokid.context.phone.ui.settings.capture.DeviceCapabilityStore.get(app)) }
        val state by vm.state.collectAsStateWithLifecycle()
        com.rokid.context.phone.ui.settings.devices.DeviceCapabilitiesScreen(state, onBack = back, onChange = vm::set)
    }

    composable(Routes.SETTINGS_PHONE_INPUTS) {
        val appCtx = LocalContext.current.applicationContext
        val vm = viewModel { PhoneInputsViewModel(s.voice, s.capture, callStateGranted = { androidx.core.content.ContextCompat.checkSelfPermission(appCtx, Manifest.permission.READ_PHONE_STATE) == android.content.pm.PackageManager.PERMISSION_GRANTED }) }
        val state by vm.state.collectAsStateWithLifecycle()
        val activity = LocalContext.current.findActivity()
        val callState = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            vm.onCallStateResult(granted, activity?.let { ActivityCompat.shouldShowRequestPermissionRationale(it, Manifest.permission.READ_PHONE_STATE) } ?: true)
        }
        val mic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            // After a denial, no rationale means "don't ask again" (or a dialog the system no longer shows).
            val canAskAgain = activity?.let { ActivityCompat.shouldShowRequestPermissionRationale(it, Manifest.permission.RECORD_AUDIO) } ?: true
            vm.onMicResult(granted, canAskAgain)
        }
        PhoneInputsScreen(
            state, onBack = back, onAllowMic = { mic.launch(Manifest.permission.RECORD_AUDIO) }, onDownload = vm::download,
            onOpenSettings = vm::openSettings, onRecheck = vm::recheck, onLanguage = vm::setLanguage, onPhoneMic = vm::setPhoneMic,
            onOpenAppSettings = s.openAppSettings, onAllowCallState = { callState.launch(Manifest.permission.READ_PHONE_STATE) }, onResume = vm::onResume,
            onCaptureNow = vm::captureNow, onPictureTaken = vm::onPictureTaken,
        )
    }

    composable(Routes.SETTINGS_CAPTURE) {
        val vm = viewModel { CaptureSettingsViewModel(s.hud, s.aiCallPace, s.keyframes.stats, s.contextSources.decision.map { it.state }, s.hud.wearUnknownSince, ticker = wearTicker, plan = s.capturePlan, tolerance = s.windowTolerance, timing = s.captureTiming, sceneRebuilds = s.sceneRebuilds) }
        val state by vm.state.collectAsStateWithLifecycle()
        val ctx = androidx.compose.ui.platform.LocalContext.current
        val saverVm = s.contextSources.settings?.let { cs -> viewModel { com.rokid.context.phone.ui.settings.capture.BatterySaverViewModel(s.hud, com.rokid.context.phone.ui.settings.capture.FusionSettingsStore.get(ctx.applicationContext), cs) } }
        val saverLevel = saverVm?.level?.collectAsStateWithLifecycle()?.value
        val saverCustom = saverVm?.custom?.collectAsStateWithLifecycle()?.value
        val saverPhotos = saverVm?.photosPerHour?.collectAsStateWithLifecycle()?.value ?: 0
        val hiRokid = remember(ctx) { com.rokid.context.phone.ui.settings.capture.WearGuide.launchIntent(ctx) }
        var batteryExempt by remember { mutableStateOf(com.rokid.context.phone.hub.AutoStopWake.exempt(ctx)) }
        val indexBattery = remember(ctx) { com.rokid.context.phone.ui.settings.capture.IndexBatteryStore.get(ctx) }
        val indexBatteryPct by indexBattery.pct.collectAsStateWithLifecycle()
        val pauseBattery = remember(ctx) { com.rokid.context.phone.ui.settings.capture.PauseBatteryStore.get(ctx) }
        val pausePhonePct by pauseBattery.phonePct.collectAsStateWithLifecycle()
        val pauseGlassesPct by pauseBattery.glassesPct.collectAsStateWithLifecycle()
        val placeInSaver by pauseBattery.placeInSaver.collectAsStateWithLifecycle()
        val headUpTip by s.headUpTip.collectAsStateWithLifecycle()
        val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
        androidx.compose.runtime.DisposableEffect(lifecycleOwner) {
            val o = androidx.lifecycle.LifecycleEventObserver { _, e -> if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME) batteryExempt = com.rokid.context.phone.hub.AutoStopWake.exempt(ctx) }
            lifecycleOwner.lifecycle.addObserver(o); onDispose { lifecycleOwner.lifecycle.removeObserver(o) }
        }
        CaptureSettingsScreen(state, onBack = back, saverLevel = saverLevel?.ordinal, saverCustom = saverCustom?.let { com.rokid.context.phone.ui.settings.capture.BatterySaverViewModel.LABELS[it.ordinal] }, onSaverLevel = { i -> saverVm?.select(com.rokid.context.core.model.SaverLevel.entries[i]) }, photosPerHourIndex = com.rokid.context.core.model.PHOTOS_PER_HOUR_ALLOWED.indexOf(saverPhotos).coerceAtLeast(0), onPhotosPerHour = { i -> saverVm?.setPhotosPerHour(com.rokid.context.core.model.PHOTOS_PER_HOUR_ALLOWED[i]) }, headUpTip = headUpTip, onHeadUpTipAck = s.ackHeadUpTip, pausePhonePct = pausePhonePct, onPausePhone = pauseBattery::setPhone, pauseGlassesPct = pauseGlassesPct, onPauseGlasses = pauseBattery::setGlasses, placeInSaver = placeInSaver, onPlaceInSaver = pauseBattery::setPlaceInSaver, indexBatteryPct = indexBatteryPct, onIndexBattery = { pct -> indexBattery.set(pct); kotlin.concurrent.thread(name = "index-recheck") { runCatching { com.rokid.context.orchestration.EmbeddingWorker.recheckBatteryNow(ctx) } } }, onModeChoice = vm::setModeChoice, onBatteryTarget = vm::setBatteryTarget, onPauseWhenPhoneInUse = vm::setPauseWhenPhoneInUse, onInterval = vm::setInterval, onQuickLook = vm::setQuickLook, onMarkPhotoHold = vm::setMarkPhotoHold, onRestStill = vm::setRestStill, onImuBatch = vm::setImuBatch, onWalkingHint = vm::setWalkingHint, onPauseStopsSensors = vm::setPauseStopsSensors, healthLabels = { com.rokid.context.phone.health.HealthLabelsCard() }, onBacklogRest = vm::setBacklogRest, onBacklogVehicle = vm::setBacklogVehicle,
            onPauseWhenNotWorn = vm::setPauseWhenNotWorn, onCaptureCue = vm::setCaptureCue, onWork = vm::setWork, onRest = vm::setRest, onPace = vm::setPace, onWindowTolerance = vm::setWindowTolerance,
            onWatchdogSilent = vm::setWatchdogSilentMin, onWatchdogTick = vm::setWatchdogTickSec, onAutoStop = vm::setAutoStopMin, onForgetRadius = vm::setForgetRadiusSec, onForgetScope = vm::setForgetScope, onSceneRebuilds = vm::setSceneRebuilds,
            onWorkRestEnabled = vm::setWorkRestEnabled, onMotionLabel = vm::setMotionLabel, onOpenContext = { nav.navigate(Routes.SETTINGS_CONTEXT) }, onUseSettings = vm::useSettings, onOpenSignals = { nav.navigate(Routes.SETTINGS_SIGNALS) },
            onWearParkEnabled = vm::setWearParkEnabled, onWearParkUnknown = vm::setWearParkUnknownSec, onWearParkWorn = vm::setWearParkWornSec,
            onOpenHiRokid = hiRokid?.let { i -> { runCatching { ctx.startActivity(i) } } },
            batteryExempt = batteryExempt,
            onRequestBattery = { runCatching { ctx.startActivity(com.rokid.context.phone.ui.settings.capture.BackgroundRunModel.requestIntent(ctx.packageName).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) } })
    }

    composable(Routes.SETTINGS_SIGNALS) {
        val app = LocalContext.current.applicationContext
        val vm = viewModel { com.rokid.context.phone.ui.settings.capture.SignalSettingsViewModel(s.hud, com.rokid.context.phone.ui.settings.capture.SignalConfigStore.get(app), com.rokid.context.phone.context.GlassesClassifierStatus.reported, com.rokid.context.phone.ui.settings.capture.FusionSettingsStore.get(app)) }
        val state by vm.state.collectAsStateWithLifecycle()
        val editor by vm.editor.collectAsStateWithLifecycle()
        com.rokid.context.phone.ui.settings.capture.SignalSettingsScreen(state, onBack = back, editor = editor, editorActions = vm.editorActions(), onFusion = vm::setFusion, onFusionReset = vm::resetFusion, onThreshold = vm::setThreshold, onReset = vm::resetThresholds, onSignal = vm::setSignalEnabled, onDeleteDerived = vm::deleteDerived)
    }

    composable(Routes.SETTINGS_CONTEXT) {
        val c = s.contextSources
        val settings = c.settings
        if (settings != null) {
            val app = LocalContext.current.applicationContext
            val vm = viewModel {
                ContextSourcesViewModel(
                    settings, c.decision, c.status, c.stats,
                    granted = { androidx.core.content.ContextCompat.checkSelfPermission(app, it) == android.content.pm.PackageManager.PERMISSION_GRANTED },
                    bonded = { com.rokid.context.phone.context.CarSource.bondedDevicesForPicker(app) },
                    tick = kotlinx.coroutines.flow.flow { while (true) { emit(Unit); kotlinx.coroutines.delay(5_000) } },
                    bluetoothOn = { (app.getSystemService(android.content.Context.BLUETOOTH_SERVICE) as? android.bluetooth.BluetoothManager)?.adapter?.isEnabled != false },
                    probe = com.rokid.context.phone.context.WearWatchNodeProbe(app),
                )
            }
            ContextSourcesRoute(vm, onBack = back, onOpenAppSettings = s.openAppSettings)
        }
    }

    composable(Routes.SETTINGS_ENDPOINTS) {
        val vm = viewModel { EndpointsListViewModel(s.ai) }
        val state by vm.state.collectAsStateWithLifecycle()
        EndpointsListScreen(state, onBack = back, onOpen = { nav.navigate(Routes.endpoint(it)) })
    }

    composable(Routes.SETTINGS_ENDPOINT, arguments = listOf(navArgument("id") { type = NavType.StringType })) { entry ->
        val id = entry.arguments?.getString("id").orEmpty()
        val vm = viewModel { EndpointEditorViewModel(id, s.ai, onEmbedChanged = s.onEmbedBindingChanged) }
        val state by vm.state.collectAsStateWithLifecycle()
        LaunchedEffect(state.deleted) { if (state.deleted) back() }
        EndpointEditorScreen(
            state, onBack = back, onName = vm::onName, onKind = vm::onKind, onBaseUrl = vm::onBaseUrl, onApiVersion = vm::onApiVersion, onModels = vm::onModels,
            onCapability = vm::onCapability, onKey = vm::onKey, onClearKey = vm::clearKey, onTestModel = vm::onTestModel, onSave = vm::save, onTest = vm::test, onDelete = vm::delete,
        )
    }

    composable(Routes.SETTINGS_ROLES) {
        val vm = viewModel { RolesViewModel(s.ai, s.onEmbedBindingChanged) }
        val state by vm.state.collectAsStateWithLifecycle()
        // "Send matching photos with questions": off by default; names the Answer endpoint the photos would go to.
        val appCtx = androidx.compose.ui.platform.LocalContext.current.applicationContext
        var sendPhotos by remember { mutableStateOf<Boolean?>(null) }
        androidx.compose.runtime.LaunchedEffect(Unit) { sendPhotos = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { com.rokid.context.orchestration.AskPhotoPolicy.enabled(appCtx) } } // prefs read off Main
        val answerEndpointId = state.rows.firstOrNull { it.role == com.rokid.context.ai.Role.ANSWER }?.endpointId
        val answerEndpoint by produceState<com.rokid.context.ai.Endpoint?>(null, answerEndpointId) { value = answerEndpointId?.let { s.ai.endpoints.byId(it) } }
        RolesScreen(state, onBack = back, onEndpoint = vm::setEndpoint, onModel = vm::setModel, onFallback = vm::setFallback,
            onTemperature = vm::setTemperature, onMaxTokens = vm::setMaxTokens, onClear = { vm.clear(it) },
            askPhotos = sendPhotos?.let { AskPhotosUi(it, answerEndpoint?.name, answerEndpoint?.capabilities?.contains(com.rokid.context.ai.Capability.VISION) == true) },
            onAskPhotos = { on -> sendPhotos = on; com.rokid.context.orchestration.AskPhotoPolicy.set(appCtx, on) })
    }

    composable(Routes.SETTINGS_FLOWS) {
        FlowsListRoute(AgentFlowSummaries, models = { s.ai.bindings.get(it)?.model }, onBack = back, navigate = { nav.navigate(it) })
    }

    composable(Routes.SETTINGS_LOCAL_MODELS) {
        val source = remember {
            LocalModelsSource(
                LocalModels.all, s.localModels, s.ai, s.onEmbedBindingChanged, s.localModelsMobileData,
                abiSupported = "arm64-v8a" in android.os.Build.SUPPORTED_ABIS, loadFailures = s.localModelLoadFailures,
                swap = com.rokid.context.phone.ui.settings.ai.SpacesSwapRollback(s.spaces, com.rokid.context.phone.ui.settings.ai.AiEmbedRebinder(s.ai), s.onEmbedBindingChanged),
                textEngine = s.textEngineMigration,
                photoSearch = s.photoSearch,
            )
        }
        val app = LocalContext.current.applicationContext
        // the photo index grows in the background, so this page re-reads its progress every few seconds while it is shown (the effect ends when the page leaves)
        androidx.compose.runtime.LaunchedEffect(source) { while (true) { kotlinx.coroutines.delay(com.rokid.context.phone.ui.settings.ai.LocalModelsSource.PHOTO_INDEX_REFRESH_MS); if (source.header.value.photoSearch.available) source.refreshPhotoSearch() } }
        LocalModelsRoute(source, onBack = back, selfTest = {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {   // memory sampling and model loading never run on the main thread
                val t = com.rokid.context.work.frames.detect.ModelSelfTest({ com.rokid.context.orchestration.forget.OnDeviceModels.enabled(app) }, { android.os.Debug.getPss().toInt() / 1024 }, android.os.SystemClock::elapsedRealtime)
                val caption = com.rokid.context.work.frames.detect.Probe("Captions (SmolVLM2)", { com.rokid.context.phone.vision.OfflineCaptionerHolder.modelFiles(app) != null }) {
                    val f = java.io.File(app.cacheDir, "selftest.jpg")
                    android.graphics.Bitmap.createBitmap(480, 640, android.graphics.Bitmap.Config.ARGB_8888).also { b -> b.eraseColor(0xFF808080.toInt()); f.outputStream().use { o -> b.compress(android.graphics.Bitmap.CompressFormat.JPEG, 80, o) }; b.recycle() }
                    try { com.rokid.context.phone.vision.OfflineCaptionerHolder.get(app).caption(f.path).getOrThrow() } finally { f.delete() }
                }
                val lines = t.run(com.rokid.context.work.frames.detect.ModelSelfTest.probes(app) + caption)
                lines.map { it.text() } + t.verdict(lines)
            }
        })
    }

    composable(Routes.SETTINGS_FLOWS_VIEW, arguments = listOf(navArgument("ids") { type = NavType.StringType; defaultValue = "" })) { entry ->
        val ids = entry.arguments?.getString("ids").orEmpty().split(",")
        val vm = viewModel { FlowViewModel(ids, s.ai, s.retrieval) }
        // The sheet's tabs build these as their own destinations do, so a save goes through the same write path and validation.
        FlowViewRoute(
            vm,
            roles = { viewModel { RolesViewModel(s.ai, s.onEmbedBindingChanged) } },
            retrieval = { viewModel { RetrievalViewModel(s.retrieval, s.ai.retriever, s.spaces, s.ai, s.rebuildIndex, rebuildLine = s.textEngineMigration.progressLine) } },
            onBack = back, navigate = { nav.navigate(it) },
        )
    }

    composable(Routes.SETTINGS_PROMPTS) {
        val vm = viewModel { PromptsListViewModel(s.ai) }
        val state by vm.state.collectAsStateWithLifecycle()
        PromptsListScreen(state, onBack = back, onKeepVersions = vm::setKeepVersions, onOpen = { nav.navigate(Routes.prompt(it)) })
    }

    composable(Routes.SETTINGS_PROMPT, arguments = listOf(navArgument("id") { type = NavType.StringType })) { entry ->
        val id = entry.arguments?.getString("id").orEmpty()
        val vm = viewModel { PromptEditorViewModel(id, s.ai, s.testInputs) }
        val state by vm.state.collectAsStateWithLifecycle()
        PromptEditorScreen(
            state, onBack = back, onTemplate = vm::onTemplate, onSchema = vm::onSchema, onResetSchema = vm::resetSchema, onInputKind = vm::onInputKind,
            onInputText = vm::onInputText, onFrame = vm::onFrame, onEndpoint = vm::onEndpoint, onModel = vm::onModel, onRun = vm::run, onSave = vm::save,
            onDiscard = vm::discard, onToggleWire = vm::toggleWire, onOpenHistory = { nav.navigate(Routes.promptHistory(id)) },
        )
    }

    composable(Routes.SETTINGS_PROMPT_HISTORY, arguments = listOf(navArgument("id") { type = NavType.StringType })) { entry ->
        val id = entry.arguments?.getString("id").orEmpty()
        val vm = viewModel { PromptHistoryViewModel(id, s.ai) }
        val state by vm.state.collectAsStateWithLifecycle()
        PromptHistoryScreen(state, onBack = back, onSelect = vm::select, onRestore = vm::restore)
    }

    composable(Routes.SETTINGS_RETRIEVAL) {
        val vm = viewModel { RetrievalViewModel(s.retrieval, s.ai.retriever, s.spaces, s.ai, s.rebuildIndex, rebuildLine = s.textEngineMigration.progressLine) }
        val state by vm.state.collectAsStateWithLifecycle()
        RetrievalSettingsScreen(
            state, onBack = back, onMode = vm::setMode, onFusion = vm::setFusion, onWeight = vm::setWeight, onRrfK = vm::setRrfK, onTopK = vm::setTopK,
            onRecency = vm::setRecency, onHalfLife = vm::setHalfLife, onMinConfidence = vm::setMinConfidence, onQuery = vm::onQuery, onTryIt = vm::tryIt,
            onRebuild = vm::rebuild, onOpenRoles = { nav.navigate(Routes.SETTINGS_ROLES) },
        )
    }

    composable(Routes.SETTINGS_MEMORY) {
        val pinsApp = LocalContext.current.applicationContext
        val vm = viewModel {
            MemorySettingsViewModel({ s.memorySettings }, s.encryption, s.usedBytes, s.wipe, s.export, s.share, deps.memory.memoryEdits.needsReviewCount(), pinsGoing = { com.rokid.context.work.frames.place.PinMomentLinks.pinsGoing(pinsApp) }, retentionPreview = { com.rokid.context.orchestration.forget.RetentionPreview.compute(pinsApp)?.lines() })
        }
        val state by vm.state.collectAsStateWithLifecycle()
        val watchList by s.watchList.items.collectAsStateWithLifecycle()
        MemorySettingsScreen(
            state, onBack = back, onRecall = vm::setRecall, onQuota = vm::setQuota,
            onEncryption = { vm.setEncryption(it) }, onExport = vm::export, onAskDeleteAll = vm::askDeleteAll, onConfirmDeleteAll = vm::confirmDeleteAll,
            onCancelDeleteAll = vm::cancelDeleteAll, onKeepPinsDeleteAll = vm::keepPinsAndDelete, onOpenReview = { nav.navigate(Routes.SETTINGS_MEMORY_REVIEW) },
            onPhotoDays = vm::setPhotoDays, onSkippedPhotoDays = vm::setSkippedPhotoDays, onCaptionDays = vm::setCaptionDays,
            onClusterSummaryDays = vm::setClusterSummaryDays, onImageVectorDays = vm::setImageVectorDays,
            watchList = watchList, onWatchListSave = s.watchList::set, onWatchListReset = s.watchList::reset,
        )
    }

    composable(Routes.SETTINGS_MEMORY_REVIEW) {
        val vm = viewModel { ReviewQueueViewModel(deps.memory.memoryEdits, deps.zone) }
        val state by vm.state.collectAsStateWithLifecycle()
        ReviewQueueScreen(state, onBack = back, onKeep = { vm.keep(it) })
    }

    composable(Routes.SETTINGS_DIAGNOSTICS) {
        val vm = viewModel { DiagnosticsViewModel(deps.diagnostics, deps.pipeline, s.exportDiagnostics, { f -> s.share(f) }, { s.hud.update { it } },
            glassesConnected = { deps.glasses.status.value.link.carriesData }, exportSettings = s.exportSettings, keyframes = s.keyframes) }
        val state by vm.state.collectAsStateWithLifecycle()
        val keyframes by vm.keyframeRows.collectAsStateWithLifecycle()
        val glassesRestarts by s.glassesRestarts.collectAsStateWithLifecycle()
        val app = LocalContext.current.applicationContext
        val dev = remember { DeveloperModeStore.get(app) }
        val devOn by dev.enabled.collectAsStateWithLifecycle()
        val devSessionHours by dev.sessionHours.collectAsStateWithLifecycle()
        var askZoneFenceOn by remember { androidx.compose.runtime.mutableStateOf(com.rokid.context.orchestration.AskZoneFence.isEnabled(app)) }
        var pauseRetentionOn by remember { androidx.compose.runtime.mutableStateOf(com.rokid.context.orchestration.forget.DeveloperFlags.pauseRetention(app)) }
        var retentionP2On by remember { androidx.compose.runtime.mutableStateOf(com.rokid.context.orchestration.forget.DeveloperFlags.retentionP2(app)) }
        var mapZonesV2On by remember { androidx.compose.runtime.mutableStateOf(com.rokid.context.orchestration.forget.DeveloperFlags.mapZonesV2(app)) }
        var mapZonesP23On by remember { androidx.compose.runtime.mutableStateOf(com.rokid.context.orchestration.forget.DeveloperFlags.mapZonesP23(app)) }
        var devImportOn by remember { androidx.compose.runtime.mutableStateOf(com.rokid.context.orchestration.forget.DeveloperFlags.devImport(app)) }
        var bulkSeedOn by remember { androidx.compose.runtime.mutableStateOf(com.rokid.context.orchestration.forget.DeveloperFlags.bulkSeed(app)) }
        var packMomentsOn by remember { androidx.compose.runtime.mutableStateOf(com.rokid.context.orchestration.forget.DeveloperFlags.packMoments(app)) }
        var offlineCaptionOn by remember { androidx.compose.runtime.mutableStateOf(com.rokid.context.orchestration.forget.DeveloperFlags.offlineCaptionRaw(app)) }
        var offlineTierOn by remember { androidx.compose.runtime.mutableStateOf(com.rokid.context.orchestration.forget.DeveloperFlags.offlineTierRaw(app)) }
        var canvasModelNodesOn by remember { androidx.compose.runtime.mutableStateOf(com.rokid.context.orchestration.forget.DeveloperFlags.canvasModelNodes(app)) }
        var canvasTestRunOn by remember { androidx.compose.runtime.mutableStateOf(com.rokid.context.orchestration.forget.DeveloperFlags.canvasTestRun(app)) }
        val glassesLink = deps.glasses.status.collectAsStateWithLifecycle().value.link
        var testCardResult by remember { androidx.compose.runtime.mutableStateOf<String?>(null) }
        val ctxDecision by s.contextSources.decision.collectAsStateWithLifecycle()
        val ctxStats = s.contextSources.stats
        var ctxTick by remember { androidx.compose.runtime.mutableIntStateOf(0) }
        val ctxLifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
        LaunchedEffect(ctxLifecycle) { ctxLifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) { while (true) { delay(5_000); ctxTick += 1 } } }
        val contextHub = ctxStats?.let { remember(ctxDecision.state, ctxTick) { com.rokid.context.phone.ui.settings.ContextHubCardData(ctxDecision.state, it.snapshot()) } }
        DiagnosticsScreen(
            state, onBack = back, onOpenQueues = { nav.navigate(Routes.DIAGNOSTICS_QUEUES) }, onOpenTracker = { nav.navigate(Routes.DIAGNOSTICS_TRACKER) },
            onSummarizeNow = vm::summarizeNow, onCaptureNow = vm::captureNow, onReprocess = vm::reprocess,
            onOpenLogs = { nav.navigate(Routes.DIAGNOSTICS_LOGS) }, onExport = vm::exportDiagnostics, onPushSettings = vm::pushSettings,
            onExportSettings = vm::exportSettings, keyframes = keyframes, onRetryAll = vm::retryAll,
            onMarkSuspect = vm::markSuspect, onMarkAllSuspects = vm::markAllSuspects, onUndoMark = vm::undoMark,
            onOpenPrompts = { nav.navigate(Routes.SETTINGS_PROMPTS) }, glassesRestarts = glassesRestarts,
            developerMode = devOn,
            detailedLog = dev.detailedLog.collectAsStateWithLifecycle().value, onDetailedLog = dev::setDetailedLog,
            devSessionHours = devSessionHours,
            onDevSessionHours = { h -> dev.setSessionHours(h); CanvasGraph.get(app).revokeAll() }, // the new rule starts clean: every current pairing ends
            askZoneFence = askZoneFenceOn, onAskZoneFence = { on -> com.rokid.context.orchestration.AskZoneFence.setEnabled(app, on); askZoneFenceOn = on },
            pauseRetention = pauseRetentionOn, onPauseRetention = { on -> com.rokid.context.orchestration.forget.DeveloperFlags.setPauseRetention(app, on); pauseRetentionOn = on },
            testPlace = if (devOn) remember(app) {
                com.rokid.context.phone.place.AndroidPlaceGuideControl(app) { com.rokid.context.phone.hub.ContextHubService.refreshLocationType(it) }.pinning
                    ?.let { p -> com.rokid.context.phone.devtest.DevTestImport.create(app, p) }
                    ?.let { c -> @androidx.compose.runtime.Composable { com.rokid.context.phone.devtest.DevTestPlaceSection(c) } }
            } else null,
            glassesConnected = glassesLink.carriesData, onSendTestCard = { testCardResult = com.rokid.context.phone.devtest.DevTestCardGraph.get(app, deps.glasses).sendNow() }, testCardResult = testCardResult,
            retentionP2 = retentionP2On, onRetentionP2 = { on -> com.rokid.context.orchestration.forget.DeveloperFlags.setRetentionP2(app, on); retentionP2On = on },
            mapZonesV2 = mapZonesV2On, onMapZonesV2 = { on -> com.rokid.context.orchestration.forget.DeveloperFlags.setMapZonesV2(app, on); mapZonesV2On = on },
            mapZonesP23 = mapZonesP23On, onMapZonesP23 = { on -> com.rokid.context.orchestration.forget.DeveloperFlags.setMapZonesP23(app, on); mapZonesP23On = on },
            devImport = devImportOn, onDevImport = { on -> com.rokid.context.orchestration.forget.DeveloperFlags.setDevImport(app, on); devImportOn = on },
            bulkSeed = bulkSeedOn, onBulkSeed = { on -> com.rokid.context.orchestration.forget.DeveloperFlags.setBulkSeed(app, on); bulkSeedOn = on },
            packMoments = packMomentsOn, onPackMoments = { on -> com.rokid.context.orchestration.forget.DeveloperFlags.setPackMoments(app, on); packMomentsOn = on },
            packMomentsCount = if (packMomentsOn) com.rokid.context.work.frames.place.PackMomentStats.summary() else "",
            offlineCaption = offlineCaptionOn,
            onOfflineCaption = { on -> com.rokid.context.orchestration.forget.DeveloperFlags.setOfflineCaption(app, on); offlineCaptionOn = on; if (!on) com.rokid.context.phone.vision.OfflineCaptionerHolder.releaseIfCreated() },
            offlineCaptionTest = { com.rokid.context.phone.vision.OfflineCaptionTestSection(app) },
            offlineTier = offlineTierOn, onOfflineTier = { on -> com.rokid.context.orchestration.forget.DeveloperFlags.setOfflineTier(app, on); offlineTierOn = on },
            canvasModelNodes = canvasModelNodesOn, onCanvasModelNodes = { on -> com.rokid.context.orchestration.forget.DeveloperFlags.setCanvasModelNodes(app, on); canvasModelNodesOn = on },
            canvasTestRun = canvasTestRunOn, onCanvasTestRun = { on -> com.rokid.context.orchestration.forget.DeveloperFlags.setCanvasTestRun(app, on); canvasTestRunOn = on },
            sensorRecHz = s.hud.settings.collectAsStateWithLifecycle().value.sensorRecHz,
            onSensorRecHz = { hz -> s.hud.update { it.copy(sensorRecHz = hz).normalized() } },
            contextHub = contextHub,
            onOpenPhotoDimTest = if (PhotoDimEval.rowVisible(com.rokid.context.BuildConfig.DEBUG, devOn)) ({ nav.navigate(Routes.DIAGNOSTICS_PHOTO_DIM) }) else null,
            onDeveloperMode = { on ->
                dev.set(on)
                if (!on) s.hud.update { it.copy(sensorRecHz = 0) } // the developer sensor recording goes back to Off with Developer mode (it is also never sent while that is off)
                if (!on) { // off: the server stops and every browser session ends, now
                    CanvasGraph.get(app).let { it.terminateSession(com.rokid.context.phone.canvas.helper.SessionEnd.DEVELOPER_MODE_OFF); it.revokeAll() }
                    CanvasService.stop(app)
                }
            },
        )
    }

    composable(Routes.SETTINGS_CANVAS) {
        CanvasDeveloperGate(back) { host ->
            CanvasHomeRoute(host, onBack = back, onOpenEditor = { nav.navigate(Routes.SETTINGS_CANVAS_WEB) }, onOpenPipeline = { nav.navigate(Routes.canvasPipeline(it)) })
        }
    }

    composable(Routes.SETTINGS_CANVAS_WEB) { CanvasDeveloperGate(back) { host -> CanvasWebRoute(host, onBack = back) } }

    composable(Routes.SETTINGS_CANVAS_PIPELINE, arguments = listOf(navArgument("id") { type = NavType.StringType; defaultValue = "" })) { entry ->
        val id = entry.arguments?.getString("id").orEmpty()
        CanvasDeveloperGate(back) { host -> CanvasPipelineRoute(id, host, s.ai, s.retrieval, onBack = back) }
    }

    composable(Routes.DIAGNOSTICS_PHOTO_DIM) {
        val app = LocalContext.current.applicationContext
        val devOn by remember { DeveloperModeStore.get(app) }.enabled.collectAsStateWithLifecycle()
        // Same gate as the row: a release build or Developer mode off never shows the screen (a deep link or a stale back stack falls back).
        PhotoDimEvalGate(com.rokid.context.BuildConfig.DEBUG, devOn, back) {
            val vm = viewModel { PhotoDimEvalViewModel(PhotoDimEvalFactory.create(app), PhotoDimEvalFactory.labels(app), bundleReady = { PhotoDimEvalFactory.bundleReady(app) }) }
            val state by vm.state.collectAsStateWithLifecycle()
            PhotoDimEvalScreen(state, onBack = back, onRun = vm::start, onCancel = vm::cancel, onClear = vm::clearLabels)
        }
    }

    composable(Routes.DIAGNOSTICS_LOGS) {
        val vm = viewModel { LogsViewModel(s.logs) }
        val state by vm.state.collectAsStateWithLifecycle()
        LogsScreen(state, onBack = back, onRefresh = vm::refresh)
    }

    composable(Routes.SETTINGS_PRIVACY) { PrivacyRoute(s, back, openZones = { nav.navigate(Routes.SETTINGS_PRIVACY_ZONES) }) }
    composable(Routes.SETTINGS_PRIVACY_ZONES) {
        val app = LocalContext.current.applicationContext
        val seedControl = remember { com.rokid.context.phone.place.AndroidSeedMapControl(app, com.rokid.context.phone.place.AndroidPlaceGuideControl(app) { com.rokid.context.phone.hub.ContextHubService.refreshLocationType(it) }) }
        if (remember { com.rokid.context.orchestration.forget.DeveloperFlags.mapZonesV2(app) }) com.rokid.context.phone.ui.settings.mapzones.MapZonesRoute(s, back, seed = seedControl, p23On = com.rokid.context.orchestration.forget.DeveloperFlags.mapZonesP23(app), density = com.rokid.context.phone.ui.settings.mapzones.AppMomentDensity(app)) // Developer flag mapZonesV2, default OFF
        else ZonesRoute(s, back, seed = seedControl)
    }
    composable(Routes.SETTINGS_MAP_SEED) {
        val app = LocalContext.current.applicationContext
        val seedControl = remember { com.rokid.context.phone.place.AndroidSeedMapControl(app, com.rokid.context.phone.place.AndroidPlaceGuideControl(app) { com.rokid.context.phone.hub.ContextHubService.refreshLocationType(it) }) }
        if (remember { com.rokid.context.orchestration.forget.DeveloperFlags.mapZonesV2(app) }) com.rokid.context.phone.ui.settings.mapzones.MapZonesRoute(s, back, seed = seedControl, seedMode = true, p23On = com.rokid.context.orchestration.forget.DeveloperFlags.mapZonesP23(app), density = com.rokid.context.phone.ui.settings.mapzones.AppMomentDensity(app))
        else ZonesRoute(s, back, seed = seedControl, seedMode = true)
    }
    composable(Routes.SETTINGS_PLACE_CARDS) {
        val app = LocalContext.current.applicationContext
        com.rokid.context.phone.ui.settings.place.PlaceCardsRoute(remember { com.rokid.context.phone.place.AndroidPlaceGuideControl(app) { com.rokid.context.phone.hub.ContextHubService.refreshLocationType(it) } }, back,
            openFrame = { id -> nav.navigate(com.rokid.context.phone.ui.preview.previewMoment(listOf(com.rokid.context.phone.ui.preview.PreviewRef.of(com.rokid.context.phone.ui.preview.RefKind.FRAME, id))).route) })
    }
    composable(Routes.SETTINGS_PLACE_GUIDE) {
        val app = LocalContext.current.applicationContext
        com.rokid.context.phone.ui.settings.place.PlaceGuideRoute(remember { com.rokid.context.phone.place.AndroidPlaceGuideControl(app) { com.rokid.context.phone.hub.ContextHubService.refreshLocationType(it) } }, back, changingConfigurations = rememberIsChangingConfigurations(), developerMode = com.rokid.context.phone.canvas.DeveloperModeStore.get(app).enabled.collectAsStateWithLifecycle().value, pickOnMap = { nav.navigate(Routes.SETTINGS_MAP_SEED) },
            restoreText = if (com.rokid.context.phone.hub.ContextHubService.restoreNeeded.collectAsStateWithLifecycle().value) com.rokid.context.phone.hub.ContextHubService.RESTORE_PLACE_TEXT else null, onRestore = { com.rokid.context.phone.hub.ContextHubService.refreshForegroundTypes(app) },
            openFrame = { id -> nav.navigate(com.rokid.context.phone.ui.preview.previewMoment(listOf(com.rokid.context.phone.ui.preview.PreviewRef.of(com.rokid.context.phone.ui.preview.RefKind.FRAME, id))).route) })
    }
    composable(Routes.SETTINGS_DATA_SAVER) {
        val app = LocalContext.current.applicationContext
        com.rokid.context.phone.ui.settings.datasaver.DataSaverRoute(remember { com.rokid.context.phone.datasaver.AndroidDataSaverControl(app) }, back)
    }
    composable(Routes.SETTINGS_MODEL_PRIVACY) {
        val app = LocalContext.current.applicationContext
        var vehicleRows by remember { mutableStateOf(emptyList<com.rokid.context.phone.ui.settings.modelprivacy.VehicleRow>()) }
        val vehicleScope = androidx.compose.runtime.rememberCoroutineScope()
        // the vehicles are read and changed off the main thread, one change at a time (the store blocks): the card fills in a moment after the screen opens
        val vehicleChanges = remember {
            com.rokid.context.phone.ui.settings.modelprivacy.VehicleChanges(
                vehicleScope, kotlinx.coroutines.Dispatchers.IO, { reloadVehicles(app) }, { v -> com.rokid.context.work.frames.detect.OwnedVehiclesStore(app).add(v) },
                { i -> com.rokid.context.work.frames.detect.OwnedVehiclesStore(app).remove(i) }, { vehicleRows }, { vehicleRows = it },
            )
        }
        var vehiclesLoaded by remember { mutableStateOf(false) }   // Add stays disabled until the first read ended, however it ended
        androidx.compose.runtime.LaunchedEffect(Unit) { vehicleChanges.load { vehiclesLoaded = true } }
        val scan = rememberScanProgress(app)
        com.rokid.context.phone.ui.settings.modelprivacy.ModelPrivacyRoute(
            remember { com.rokid.context.phone.ui.settings.modelprivacy.AndroidModelPrivacyControl(app) }, back,
            onDeviceModels = remember { com.rokid.context.orchestration.forget.OnDeviceModels.enabled(app) },
            vehicles = vehicleRows, onAddVehicle = vehicleChanges::add,
            onRemoveVehicle = vehicleChanges::remove,
            vehiclesLoaded = vehiclesLoaded,
            scan = scan,
            onOnDeviceModels = { on ->
                com.rokid.context.orchestration.forget.OnDeviceModels.setEnabled(app, on)
                if (on) runCatching { com.rokid.context.work.frames.detect.DetectionWorker.ensureScheduled(app) }
                if (!on) {
                    com.rokid.context.phone.vision.OfflineCaptionerHolder.releaseIfCreated() // a resident model goes now; work in flight finishes first
                    kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).launch { runCatching { com.rokid.context.ai.budget.ModelBudgets.shared.trim() } } // detectors, OCR and the rest unload too (a model in use unloads when its call ends)
                }
            },
        )
    }
    composable(Routes.SETTINGS_MY_DETAILS) {
        val app = LocalContext.current.applicationContext
        val control = remember { com.rokid.context.phone.ui.settings.mydetails.AndroidMyDetailsControl(app) }
        val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) control.importPack { app.contentResolver.openInputStream(uri) } }
        com.rokid.context.phone.ui.settings.mydetails.MyDetailsRoute(control, back, { picker.launch(arrayOf("application/zip")) }, openPeople = { nav.navigate(Routes.SETTINGS_PEOPLE) }, openVehicles = { nav.navigate(Routes.SETTINGS_MODEL_PRIVACY) })
    }

    composable(Routes.SETTINGS_LIBRARY) {
        val app = LocalContext.current.applicationContext
        val control = remember { com.rokid.context.phone.ui.settings.library.AndroidLibraryControl(app) }
        var target by rememberSaveable { mutableStateOf("") }   // "<opaque id>|1" (looks like this) or "|0" (not this) while the picker is open
        val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris ->
            val t = target.split('|'); target = ""
            if (uris.isNotEmpty() && t.size == 2) control.addPhotos(t[0], t[1] == "1", uris.map { uri -> { app.contentResolver.openInputStream(uri) } })
        }
        com.rokid.context.phone.ui.settings.library.LibraryRoute(
            control, back, openPeople = { nav.navigate(Routes.SETTINGS_PEOPLE) }, openVehicles = { nav.navigate(Routes.SETTINGS_MODEL_PRIVACY) }, openPlaceGuide = { nav.navigate(Routes.SETTINGS_PLACE_GUIDE) },
            pickPhotos = { id, positive -> target = "$id|${if (positive) 1 else 0}"; try { picker.launch("image/*") } catch (_: android.content.ActivityNotFoundException) { target = ""; control.pickerUnavailable() } },
        )
    }

    composable(Routes.SETTINGS_PEOPLE) {
        val app = LocalContext.current.applicationContext
        com.rokid.context.phone.ui.settings.people.PeopleRoute(remember { com.rokid.context.phone.ui.settings.people.AndroidPeopleControl(app) }, back, rememberScanProgress(app), openPhotos = { personId -> nav.navigate(com.rokid.context.phone.ui.list.listView(com.rokid.context.phone.ui.list.ListKind.PERSON_PHOTOS, listOf(com.rokid.context.work.frames.detect.PersonPhotoIds.of(personId)))) })
    }
    composable(Routes.SETTINGS_NEXUS) {
        val app = LocalContext.current.applicationContext
        com.rokid.context.phone.ui.settings.nexus.NexusRoute(remember { com.rokid.context.phone.ui.settings.nexus.AndroidNexusControl(app) }, back)
    }
    composable(Routes.SETTINGS_SUGGESTIONS) {
        val app = LocalContext.current.applicationContext
        com.rokid.context.phone.ui.settings.suggestions.SuggestionsRoute(remember { com.rokid.context.phone.ui.settings.suggestions.AndroidSuggestionsControl(app) }, back)
    }
    composable(Routes.SETTINGS_SOURCES) {
        val activity = LocalContext.current.findActivity()
        SourcesRoute(s, back) { p -> activity?.let { ActivityCompat.shouldShowRequestPermissionRationale(it, p) } ?: true }
    }
    composable(Routes.SETTINGS_ACTIONS) {
        ActionsRoute(s, back, openShopping = { nav.navigate(Routes.SETTINGS_SHOPPING) }, openNotes = { nav.navigate(Routes.SETTINGS_NOTES) })
    }
    composable(Routes.SETTINGS_SHOPPING) { ShoppingRoute(s, back) }
    composable(Routes.SETTINGS_NOTES) { NotesRoute(back) }

    composable(Routes.SETTINGS_PERSONA) {
        val vm = viewModel { PersonaViewModel(s.ai.persona) }
        val state by vm.state.collectAsStateWithLifecycle()
        PersonaScreen(state, onBack = back, onText = vm::onText, onLanguage = vm::onLanguage, onSave = vm::save)
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/** The canvas screens exist only while Developer mode is on; with it off they close at once. */
@androidx.compose.runtime.Composable
private fun CanvasDeveloperGate(back: () -> Unit, content: @androidx.compose.runtime.Composable (com.rokid.context.phone.canvas.CanvasHost) -> Unit) {
    val app = LocalContext.current.applicationContext
    val devOn by DeveloperModeStore.get(app).enabled.collectAsStateWithLifecycle()
    if (devOn) content(remember { CanvasGraph.host(app) }) else LaunchedEffect(Unit) { back() }
}

/** True while the host activity is being recreated (rotation): a disposal then is not "leaving the screen". */
@androidx.compose.runtime.Composable
private fun rememberIsChangingConfigurations(): () -> Boolean {
    var ctx: android.content.Context = androidx.compose.ui.platform.LocalContext.current
    while (ctx is android.content.ContextWrapper && ctx !is android.app.Activity) ctx = ctx.baseContext
    val activity = ctx as? android.app.Activity
    return { activity?.isChangingConfigurations == true }
}

/** Reads the owned vehicles (an off-main call). A legacy store is migrated on first read, so that read may touch the store twice; that is intended and left as is. */
private fun reloadVehicles(app: android.content.Context): List<com.rokid.context.phone.ui.settings.modelprivacy.VehicleRow> =
    com.rokid.context.work.frames.detect.OwnedVehiclesStore(app).all().map { com.rokid.context.phone.ui.settings.modelprivacy.VehicleRow(it.label, it.type, it.registration) }

/** How often a progress screen re-reads the detection progress while it is shown (the detectors work in the background). The loop lives here: settings files must not delay. */
private const val SCAN_REFRESH_MS = 5_000L

/** The detection progress ("N of M photos analysed"), read off the main thread now and every few seconds while the destination is shown; null until the first read. */
@androidx.compose.runtime.Composable
private fun rememberScanProgress(app: android.content.Context): com.rokid.context.work.frames.detect.DetectionProgress? =
    produceState<com.rokid.context.work.frames.detect.DetectionProgress?>(null, app) {
        while (true) {
            value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { runCatching { com.rokid.context.work.frames.detect.DetectionProgressReader.read(app) }.getOrNull() } ?: value
            kotlinx.coroutines.delay(SCAN_REFRESH_MS)
        }
    }.value
