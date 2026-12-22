package com.rokid.context.glasses

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.widget.Toast
import com.rokid.context.core.log.PcLog
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.annotation.VisibleForTesting
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.rokid.context.core.hud.DoubleTapExit
import com.rokid.context.core.hud.ExitGate
import com.rokid.context.core.hud.PageAction
import com.rokid.context.core.hud.render.HudCopy
import com.rokid.context.core.hud.render.HudModel
import com.rokid.context.core.hud.render.HudNav
import com.rokid.context.core.hud.render.HudPresenter
import com.rokid.context.core.hud.render.HudRoot
import com.rokid.context.core.hud.render.LocalOverlay
import com.rokid.context.core.hud.render.pagesFor
import com.rokid.context.core.model.Command
import com.rokid.context.core.model.GestureAction
import com.rokid.context.core.model.Overlay
import com.rokid.context.core.model.PlaceCardInfo
import com.rokid.context.glasses.capture.CaptureScheduler
import com.rokid.context.glasses.capture.CaptureService
import com.rokid.context.glasses.capture.diag.PopupGate
import com.rokid.context.glasses.hud.CaptureCueMark
import com.rokid.context.glasses.hud.MarkCueMark
import com.rokid.context.glasses.hud.CaptureStatusMarks
import com.rokid.context.glasses.hud.ConfirmInput
import com.rokid.context.glasses.hud.InputRouter
import com.rokid.context.glasses.hud.KeyGestures
import com.rokid.context.glasses.hud.KeyResult
import com.rokid.context.glasses.hud.PadInput
import com.rokid.context.glasses.hud.PhoneAskWatch
import com.rokid.context.glasses.hud.Routed
import com.rokid.context.glasses.link.HudController
import com.rokid.context.glasses.overlay.PopupOverlay
import com.rokid.context.core.model.popupMs
import com.rokid.context.glasses.pause.PauseToggle
import com.rokid.context.glasses.voice.PttProblem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Glasses HUD (spec §3.1), adapted from Live Fit `MainActivity`: one activity, screen kept on, [HudRoot] drawn from
 * the phone's StateFrame plus local state, touchpad keys routed through [KeyGestures] and [InputRouter]. Its lifetime
 * is the CXR session's: destroying it closes the phone's CUSTOM_APP session (spec §1.7).
 */
class MainActivity : ComponentActivity() {
    private val runtime by lazy { GlassesRuntime.get(this) }
    internal lateinit var controller: HudController
        private set
    private val keys = KeyGestures()
    private val swipeTimer = Handler(Looper.getMainLooper())
    private val closeSwipe = Runnable { handle(keys.onTimer(SystemClock.uptimeMillis())); scheduleSwipeClose() }
    private val presenter = HudPresenter()
    private val confirm = ConfirmInput()
    private val askWatch = PhoneAskWatch()
    private var nav by mutableStateOf(HudNav())
    private var highlightYes by mutableStateOf(true)
    private var local by mutableStateOf<LocalOverlay?>(null)
    /** The double-tap exit gate (spec 2026-10-14 §2), on the uptime clock; [gateTick] runs while it is armed. */
    private var exitGate: ExitGate = ExitGate.Idle
    private val gateTick = Runnable { tickGate() }
    /** Spec 2026-10-14 §4: the HUD was opened for a Confirm and goes back to the background after it. */
    private var returnToMinimised = false
    private var autoOpenedAtMs = 0L
    /** The newest intent delivered by onNewIntent. Not setIntent(): androidx ActivityScenario matches its activity by getIntent() and never reaches DESTROYED if it changes. */
    private var startIntent: Intent? = null
    private val minimisedHello = Runnable { if (minimised) controller.sendHello() }
    /** The proposal the HUD was opened for (and the last one launched, so a repeat frame never opens it twice). */
    private var autoConfirmId: String? = null
    private var launchedConfirmId: String? = null
    private val confirmTimeout = Runnable { afterConfirm() }
    /** The last phone overlay seen, so a heartbeat repeat never re-pops. */
    private var lastOverlay: Overlay? = null
    private var shownPlaceCard: PlaceCardInfo? = null
    /** D23 P2-5: why a place card left and how long it was up (monotonic), sent with the dismissal so the phone hides a place only for a quick wearer gesture. */
    private val placeDismiss = com.rokid.context.glasses.overlay.PlaceDismissTracker(android.os.SystemClock::elapsedRealtime)
    /** The place card the minimised pop-up shows (so it can be withdrawn before its timer). */
    private val placePopup = com.rokid.context.glasses.overlay.PlacePopupTracker()
    private val cardWaker by lazy { com.rokid.context.glasses.overlay.CardWaker(getSystemService(PowerManager::class.java), android.os.SystemClock::elapsedRealtime) }
    /** Minimised when this start began, until the next intent decides why we came forward. */
    private var wasMinimised = false
    private var sessionReopenedAtMs = Long.MIN_VALUE / 2
    /** A permission request is on screen: Android drops a second one, so none is launched until it answers. */
    private var permissionPending = false
    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        permissionPending = false
        if (result[Manifest.permission.CAMERA] == true) { ensureCaptureScheduled(); CaptureService.startKeepAlive(this) }
        else if (!granted(Manifest.permission.CAMERA)) PcLog.w(TAG, "camera permission denied: capture stays off")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        controller = HudController(
            lifecycleScope, runtime.bridge, runtime.settingsCache, // the one cache, so the capture service sees each push at once
            hello = { runtime.hello(nextCaptureAt()) },
        )
        runtime.attach(controller)
        runtime.motionListener = { m ->
            val now = System.currentTimeMillis()
            presenter.onMotion(m, now)
            placePopup.onMotion(m, now)?.let { w -> runOnUiThread { withdrawPlacePopup(w) } } // the same motion rule as the HUD card
        }
        runtime.ptt.onProblem = { p -> runOnUiThread { local = LocalOverlay.Toast(pttText(p), System.currentTimeMillis()) } }
        controller.onActivityStart()
        controller.start()
        // A launcher-looking start that was really the phone's automatic reopen: back to icon mode (never the HUD over a call).
        controller.onAutoOpen = { runOnUiThread { if (runtime.startGate.onAutoOpenMarker() && !minimised) { PcLog.i(TAG, "automatic reopen: icon mode"); minimise() } } }
        lifecycleScope.launch { runtime.pauses.ensureLoaded() }
        // Final review I2: a phone toast during our recording means the phone refused or ended the ask. Stop recording
        // (no Cancel: the phone already dropped it) so the wearer sees the toast instead of "tap to send".
        lifecycleScope.launch {
            combine(controller.frame, runtime.listening) { f, r -> f?.overlay to r }.collect { (o, r) ->
                if (askWatch.shouldEnd(r, o)) runtime.ptt.cancel()
            }
        }
        // While minimised the composition is stopped: overlays go to the pop-up, a Confirm opens the HUD (spec 2026-10-14 §4).
        lifecycleScope.launch { controller.frame.collect { onPhoneOverlay(it?.overlay) } }
        // A zone activating (settings with zoneApproach / zoneEnforce, or a zone record) takes an already visible place pop-up down at once.
        lifecycleScope.launch { controller.settings.collect { placePopup.zoneActive(runtime.pauses.zoneActive())?.let { withdrawPlacePopup(it) } } }
        lifecycleScope.launch { runtime.pauses.records.collect { placePopup.zoneActive(runtime.pauses.zoneActive())?.let { withdrawPlacePopup(it) } } }
        lifecycleScope.launch {
            controller.sessionOpen.collect { open -> if (open && minimised) sessionReopenedAtMs = SystemClock.uptimeMillis() }
        }
        if (granted(Manifest.permission.CAMERA)) ensureCaptureScheduled()
        val missing = listOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO).filterNot(::granted)
        if (missing.isNotEmpty()) requestPermissions(missing)
        if (savedInstanceState == null) handleIntent(intent) // a recreated activity must not capture again
        setContent { Hud(hidden = hudHidden.value) }
    }

    /** True from a start that is about to minimise until the next start that shows the HUD: [Hud] then draws only black (UI1). */
    @VisibleForTesting internal val hudHidden = androidx.compose.runtime.mutableStateOf(false)

    /** (Re)started: phone messages may open the CXR session again (spec §1.7 send gate). */
    override fun onStart() {
        super.onStart()
        controller.onActivityStart()
        runtime.hudPresence.onStarted()
        wasMinimised = minimised
        minimised = false
        runtime.minimisedIcon.hide() // the full HUD is back
        runtime.popup.hide()
        placePopup.gone()
        // In front now: start the keep-alive camera service so captures keep working after the wearer leaves the HUD.
        runtime.uiMode.set(UiModeStore.FULL)
        runtime.iconBlocked = false
        runtime.restarts.heartbeat() // alive and meant to be running (the stamp is not written while closed)
        if (granted(Manifest.permission.CAMERA)) CaptureService.startKeepAlive(this)
        // Fix wave I: back after a kill (or an explicit extra, consumed once): straight to icon mode, no HUD, unless the wearer opened it from the launcher.
        val si = startIntent ?: intent
        val extra = si?.getBooleanExtra(EXTRA_START_MINIMISED, false) == true
        if (extra) si?.removeExtra(EXTRA_START_MINIMISED)
        val source = StartSources.classify(si?.action, si?.categories, referrer?.host)
        if (source == StartSource.LAUNCHER) runtime.restarts.clearUserExit() // the wearer opened it: an earlier exit is over
        val decision = runtime.startGate.decide(source, extra, fromMinimised = wasMinimised)
        com.rokid.context.glasses.capture.diag.DiagLog.i(GlassesRuntime.CAPTURE_TAG, decision.line(StartSources.refClass(referrer?.host)))
        if (decision.minimise) {
            hudHidden.value = true // before the first frame: no HUD flash ahead of the minimise
            PcLog.i(TAG, "starting minimised (icon mode) source=$source")
            swipeTimer.post { minimise() }
        } else hudHidden.value = false
        if (!decision.minimise && source == StartSource.LAUNCHER) PcLog.i(TAG, "opened from the launcher: showing the HUD")
    }

    /** Finishing closes the session at once; [onDestroy] may come late. */
    override fun onStop() {
        cancelGate() // leaving the HUD with the gate armed must never pause later (review focus 1)
        if (isFinishing) { runtime.uiMode.set(UiModeStore.HOME); runtime.restarts.onExit(); cancelAsk(); controller.onActivityExit(); CaptureService.stopKeepAlive(this) }
        runtime.hudPresence.onStopped(finishing = isFinishing)
        super.onStop()
    }

    public override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        startIntent = intent // onStart classifies the start that brought us forward, not the first one of the process
        val cameBack = wasMinimised
        wasMinimised = false
        when {
            intent.getStringExtra(EXTRA_RETURN_TO) == RETURN_TO_MINIMISED -> {
                returnToMinimised = true
                autoOpenedAtMs = SystemClock.uptimeMillis()
                autoConfirmId = launchedConfirmId
                swipeTimer.removeCallbacks(confirmTimeout)
                swipeTimer.postDelayed(confirmTimeout, HudPresenter.CONFIRM_MS)
            }
            intent.action == ACTION_CAPTURE_NOW -> handleIntent(intent)
            // Spec §1.7 exception kept narrow: the phone's "Open on glasses" (a relaunch as the session reopens) never
            // pulls a minimised HUD over the front app; it goes straight back with a pop-up.
            cameBack && SystemClock.uptimeMillis() - sessionReopenedAtMs < OPEN_ON_GLASS_GRACE_MS -> {
                minimise()
                if (Settings.canDrawOverlays(this)) { runtime.screenWakes.onOurUi(); runtime.popup.show(OPENED_FROM_PHONE_POPUP, controller.settings.value.popupMs()) }
            }
            else -> { // the wearer opened the app themselves: the HUD stays in front after any Confirm
                runtime.restarts.clearUserExit()
                returnToMinimised = false
                autoConfirmId = null
                swipeTimer.removeCallbacks(confirmTimeout)
            }
        }
    }

    /** A phone overlay while minimised: pop-up text, or open the HUD for a Confirm (with the overlay permission). */
    private fun onPhoneOverlay(o: Overlay?) {
        val auto = autoConfirmId
        if (returnToMinimised && auto != null && (o as? Overlay.Confirm)?.proposalId != auto) afterConfirm() // answered or withdrawn on the phone
        if (o == lastOverlay) return
        val prev = lastOverlay
        lastOverlay = o
        // rc1 fix: the phone ended the Answer (hold over, withdrawn by a Forget, cancelled): a pop-up still showing it goes now, not at its own timeout.
        if (prev is Overlay.Answer && o !is Overlay.Answer) PopupOverlay.textFor(prev, controller.settings.value.verbosity)?.let { t -> if (runtime.popup.text == t) runtime.popup.hide() }
        // The phone withdrew the place card (overlay null: expired, Forget, Delete all, a zone) or replaced it with anything else: its pop-up goes now, whatever the card, not only for an Answer.
        placePopup.overlayChanged(o)?.let { withdrawPlacePopup(it) }
        if (!minimised || !Settings.canDrawOverlays(this)) return
        if (o is Overlay.Confirm) {
            if (o.proposalId == launchedConfirmId) return
            launchedConfirmId = o.proposalId
            runtime.screenWakes.onOurUi()
            runCatching { applicationContext.startActivity(confirmIntent()) }.onFailure { PcLog.w(TAG, "confirm open refused: ${it.javaClass.simpleName}") }
            return
        }
        // Place Guide PG3: a place card shows at Medium and Max only, and never while a pause zone is active (fail closed when the pauses are not loaded).
        if (o is Overlay.Nudge && o.place != null && (controller.settings.value.verbosity == com.rokid.context.core.model.Verbosity.SILENT || runtime.pauses.zoneActive())) return
        // v3.1 r6 P1-1/2: a place card lives for what is left of its cap and absolute deadline AT THIS DRAW (not 12 s flat); nothing is drawn when that is 0 or less (the same rule as the HudPresenter).
        val isPlace = o is Overlay.Nudge && o.place != null
        val popMs = PopupOverlay.showMs(o, System.currentTimeMillis(), controller.settings.value.popupMs())
        if (isPlace && popMs <= 0L) return
        val pm = getSystemService(PowerManager::class.java)
        val nudgesAllowed = com.rokid.context.core.model.context.ContextPolicies.of(runtime.contextApplied()).nudges
        var interactive = pm?.isInteractive ?: true
        // Card wake-up: only the phone's own place card (never a wearer's open), screen off, switch on, rate limited. A brief timed wake lock; nothing is held after the card goes.
        if (!interactive && isPlace && nudgesAllowed && cardWaker.wake(controller.settings.value.wakeForCards)) interactive = true
        if (!PopupGate.show(o, interactive, nudgesAllowed)) { runtime.screenWakes.onNudgeSkipped(); return }
        PopupOverlay.textFor(o, controller.settings.value.verbosity)?.let {
            runtime.screenWakes.onOurUi()
            runtime.popup.show(it, popMs)
            if (o is Overlay.Nudge && o.place != null) { placePopup.show(o.place!!, it, System.currentTimeMillis()); placeDismiss.shown(o.place!!, popMs) } else placePopup.gone()
        }
    }

    /** Takes the place pop-up down (only while it still shows that card's text) and tells the phone which card instance is gone, so it drops its copy. */
    private fun withdrawPlacePopup(w: com.rokid.context.glasses.overlay.PlacePopupTracker.Shown) {
        cardWaker.release() // the card is gone: do not hold the screen for it
        if (runtime.popup.text == w.text) runtime.popup.hide()
        placeDismiss.left(w.card)?.let { controller.send(it) } // never USER: a pop-up is taken down by the phone, a zone or motion, not by a wearer gesture (the gesture itself is sent at gesture time, see [dismiss])
    }

    private fun confirmIntent() = Intent(this, MainActivity::class.java).putExtra(EXTRA_RETURN_TO, RETURN_TO_MINIMISED)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)

    /** The vote went out, the window ended, or the phone cleared it: back where the wearer was. */
    private fun afterConfirm() {
        swipeTimer.removeCallbacks(confirmTimeout)
        autoConfirmId = null
        if (!returnToMinimised) return
        returnToMinimised = false
        minimise()
    }

    /** Review focus 2: right after an auto-open, a tap meant for the other app must not vote. */
    private fun voteBlocked(): Boolean = returnToMinimised && SystemClock.uptimeMillis() - autoOpenedAtMs < VOTE_GUARD_MS

    @Composable
    private fun Hud(hidden: Boolean) {
        if (hidden) Box(Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color.Black).testTag("hud_hidden")) else HudContent()
    }

    @Composable
    private fun HudContent() {
        val frame by controller.frame.collectAsStateWithLifecycle()
        val settings by controller.settings.collectAsStateWithLifecycle()
        val connection by controller.connection.collectAsStateWithLifecycle()
        val pauses by runtime.pauses.records.collectAsStateWithLifecycle()
        val recording by runtime.listening.collectAsStateWithLifecycle()
        val photoCue by runtime.photoCue.active.collectAsStateWithLifecycle()
        val capture by runtime.captureStatus.collectAsStateWithLifecycle()
        val blink by runtime.captureBlink.active.collectAsStateWithLifecycle()
        val markCue by runtime.markCue.text.collectAsStateWithLifecycle()
        var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
        var battery by remember { mutableStateOf(runtime.batteryPct()) }
        LaunchedEffect(Unit) {
            var ticks = 0
            while (true) {
                delay(1_000)
                now = System.currentTimeMillis()
                nav = nav.tick(now)
                if (++ticks % 30 == 0) battery = runtime.batteryPct()
            }
        }
        val todayRows = frame?.today?.size ?: 0
        LaunchedEffect(settings.verbosity, todayRows) { nav = nav.reconcile(pagesFor(settings.verbosity), todayRows) }
        val view = presenter.present(frame, settings.verbosity, nav, local, now, recording, zoneActive = runtime.pauses.zoneActive(), wallMs = System.currentTimeMillis())
        // Place Guide PG3: a card that leaves the screen (12 s, motion, zone, level) tells the phone, which then drops its copy; a replacing card is untouched (the phone matches the card instance id, the title for an older phone).
        val placeCard = (view.overlay as? Overlay.Nudge)?.place
        LaunchedEffect(placeCard) {
            val prev = shownPlaceCard
            shownPlaceCard = placeCard
            if (placeCard != null) placeDismiss.shown(placeCard, placeCard.remainingMs(System.currentTimeMillis())) // the allowed time AFTER the card's own deadline cut, fixed at the first draw
            // R2-5: a gesture was already sent at gesture time (left then returns null); a card whose own deadline passed ended by TIMEOUT even when that cut it short of 12 s
            if (placeCard == null && prev != null) placeDismiss.left(prev, timedOut = prev.hideAtMs?.let { System.currentTimeMillis() >= it } == true)?.let { controller.send(it) }
        }
        // Votes follow the presented overlay: an expired, hidden or dismissed Confirm can never be answered unseen.
        val shownConfirm = view.overlay as? Overlay.Confirm
        LaunchedEffect(shownConfirm?.proposalId) { confirm.onConfirm(shownConfirm); highlightYes = confirm.highlightYes }
        Box(Modifier.fillMaxSize().testTag("hud_root")) {
            HudRoot(
                HudModel(
                    view = view, frame = frame, settings = settings,
                    connection = connection, batteryPct = battery, paused = pauses.any { it.isActiveAt(now) },
                    nextCaptureAtMs = nextCaptureAt(), nowMs = now, nav = nav, confirmHighlightYes = highlightYes, recording = recording,
                    photoCue = photoCue,
                ),
            )
            // Heat stop and a capture that fell back to Fixed (spec P1.5, P1.6): small marks over the HUD, nothing when fine.
            CaptureStatusMarks(cooling = capture.cooling, degraded = capture.degraded, modifier = Modifier.align(Alignment.TopStart))
            CaptureCueMark(active = blink, modifier = Modifier.align(Alignment.TopEnd))
            MarkCueMark(text = markCue, modifier = Modifier.align(Alignment.BottomEnd))
        }
    }

    /** Touchpad keys are ours: KEYCODE_NOTIFICATION must never reach the system, or it moves our task to the back. */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) runtime.wear.onInteraction() // v1.0 wear fallback: a touch on the pad is the wearer (ends "not worn (estimated)")
        if (hudHidden.value) return super.dispatchKeyEvent(event) // M3: nothing is visible, so no key may answer a Confirm
        val r = when (event.action) {
            KeyEvent.ACTION_DOWN -> keys.onKeyDown(event.keyCode, event.repeatCount, event.eventTime, System.currentTimeMillis(), exitGate !is ExitGate.Idle)
            KeyEvent.ACTION_UP -> keys.onKeyUp(event.keyCode, event.eventTime)
            else -> KeyResult(consumed = false)
        }
        if (!r.consumed) return super.dispatchKeyEvent(event)
        handle(r.inputs)
        scheduleSwipeClose()
        return true
    }

    /** BACK is a double-tap on some firmware (Live Fit); never page navigation, never "exit". */
    @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION")
    override fun onBackPressed() { runtime.wear.onInteraction(); handle(keys.onBack(System.currentTimeMillis(), exitGate !is ExitGate.Idle)) }

    private fun scheduleSwipeClose() {
        swipeTimer.removeCallbacks(closeSwipe)
        keys.deadlineMs?.let { swipeTimer.postAtTime(closeSwipe, it) } // KeyEvent.eventTime and postAtTime share the uptime clock
    }

    private fun handle(inputs: List<PadInput>) {
        for (input in inputs) {
            val now = System.currentTimeMillis()
            val recording = runtime.listening.value
            val view = presenter.present(controller.frame.value, controller.settings.value.verbosity, nav, local, now, recording, zoneActive = runtime.pauses.zoneActive(), wallMs = System.currentTimeMillis())
            val shown = view.overlay
            confirm.onConfirm(shown as? Overlay.Confirm)
            highlightYes = confirm.highlightYes
            val r = InputRouter.route(input, shown, controller.settings.value.gestureMap(), recording, gate = view.page != null)
            if (r != Routed.ExitGate) cancelGate()
            when (r) {
                Routed.ExitGate -> onGateDoubleTap()
                Routed.ConfirmToggle -> if (!voteBlocked()) { confirm.onSwipe(); highlightYes = confirm.highlightYes }
                Routed.ConfirmChoose -> if (!voteBlocked()) confirm.onTap()?.let { controller.send(it); presenter.dismiss(shown); afterConfirm() }
                Routed.ConfirmNo -> if (!voteBlocked()) confirm.onNo()?.let { controller.send(it); presenter.dismiss(shown); afterConfirm() }
                Routed.FinishListening -> { runtime.ptt.stop(); runtime.markTap.onListenFinished() }
                Routed.CancelListening -> { val ours = runtime.listening.value; runtime.ptt.cancel(); controller.send(Command.Cancel); if (ours) runtime.markTap.onUndo() else runtime.markTap.onListenFinished() }
                Routed.DismissOverlay -> dismiss(shown)
                // An Answer that carried the undo stays up (the phone drops the undo line); a toast goes.
                is Routed.Undo -> { controller.send(Command.Undo(r.proposalId)); if (shown is Overlay.Toast) presenter.dismiss(shown) }
                is Routed.Mapped -> onAction(r, shown, now)
            }
            nav = nav.touched(now)
        }
    }

    /** A page double-tap: arm the gate (countdown shown), or minimise when it was already armed. */
    private fun onGateDoubleTap() {
        val (g, a) = DoubleTapExit.onDoubleTap(exitGate, SystemClock.uptimeMillis())
        exitGate = g
        swipeTimer.removeCallbacks(gateTick)
        if (a == PageAction.EXIT) { clearCountdown(); exitApp(); return }
        showCountdown()
        swipeTimer.postDelayed(gateTick, GATE_TICK_MS)
    }

    private fun tickGate() {
        // Never armed under an overlay with its own double-tap: one arriving now ends the gate with no pause.
        val phone = controller.frame.value?.overlay
        // A Confirm/Answer in the 1.5 s "Minimising" window must not cancel the minimise the wearer asked for (fix wave I).
        val phoneBusy = phone is Overlay.Confirm || phone is Overlay.Listening || phone is Overlay.Answer
        if (DoubleTapExit.cancelsFor(exitGate, runtime.listening.value, phoneBusy)) { cancelGate(); return }
        val (g, a) = DoubleTapExit.onTick(exitGate, SystemClock.uptimeMillis())
        exitGate = g
        if (a == PageAction.MINIMISE) { clearCountdown(); minimise(); return }
        if (a == PageAction.TOGGLE_PAUSE) {
            clearCountdown()
            onAction(Routed.Mapped(GestureAction.PAUSE_RESUME), null, System.currentTimeMillis())
            return
        }
        if (g !is ExitGate.Idle) { showCountdown(); swipeTimer.postDelayed(gateTick, GATE_TICK_MS) }
    }

    private fun showCountdown() {
        DoubleTapExit.countdownText(exitGate, SystemClock.uptimeMillis())?.let { local = LocalOverlay.Toast(it, System.currentTimeMillis()) }
    }

    /** A tap, swipe or minimise while armed: no pause; the countdown goes. */
    private fun cancelGate() {
        if (exitGate == ExitGate.Idle) return
        exitGate = DoubleTapExit.onOtherInput(exitGate)
        swipeTimer.removeCallbacks(gateTick)
        clearCountdown()
    }

    private fun clearCountdown() {
        if (DoubleTapExit.isGateText((local as? LocalOverlay.Toast)?.text)) local = null
    }

    /**
     * The third page double-tap (fix wave H): leave completely. Tell the phone first (`pc_user_exit`, so it does not reopen the
     * app), then finish: onStop/onDestroy stop the keep-alive service, and with it the sampling session and the icon.
     */
    internal fun exitApp() {
        cancelGate()
        exitedByUser = true
        runtime.restarts.onUserExit(System.currentTimeMillis()) // repeated in every hello, in case this message is lost with the session
        // Finishing closes the CXR session at once and drops a message still in flight: wait for the hand-over (or ~300 ms) first.
        var tries = 0
        val sendAndFinish = object : Runnable {
            override fun run() {
                val handedOver = controller.sendUserExit()
                tries++
                if (handedOver || tries * EXIT_RETRY_MS >= EXIT_WAIT_MS) swipeTimer.postDelayed({ finish() }, EXIT_FLUSH_MS)
                else swipeTimer.postDelayed(this, EXIT_RETRY_MS)
            }
        }
        sendAndFinish.run()
    }

    /** Tests: the wearer exited with the third double-tap. */
    @VisibleForTesting internal var exitedByUser = false
        private set

    /** The exit window after the second page double-tap ended: our task goes to the back; capture keeps running in the keep-alive service. */
    internal fun minimise() {
        cancelGate()
        tasksMovedBack++
        runtime.uiMode.set(UiModeStore.ICON)
        if (!moveToBack(this)) { // M4: never leave the app in front and black
            hudHidden.value = false
            runtime.uiMode.set(UiModeStore.FULL)
            return
        }
        minimised = true
        runtime.hudPresence.onMinimised()
        // The phone only hears a minimised app when it speaks: say hello at once so it never takes the quiet for a closed app.
        swipeTimer.removeCallbacks(minimisedHello); swipeTimer.postDelayed(minimisedHello, MINIMISED_HELLO_MS)
        if (!Settings.canDrawOverlays(this)) {
            // Capture runs but nothing shows it: count-only warning here, a Diagnostics row on the phone (via the hello).
            PcLog.w(TAG, "minimised without the overlay permission: no icon")
            runtime.iconBlocked = true; controller.sendHello()
            Toast.makeText(this, NO_OVERLAY_TOAST, Toast.LENGTH_SHORT).show(); return
        }
        runtime.iconBlocked = false
        // The icon means "capture is running": only while the keep-alive service holds the camera.
        if (CaptureService.liveInstance != null) runtime.minimisedIcon.show(controller.settings.value.iconCorner)
    }

    /** Our task is in the back after [minimise], until the activity starts again. */
    @VisibleForTesting internal var minimised = false
        private set

    /** Tests: how many times our task was sent to the back. */
    @VisibleForTesting internal var tasksMovedBack = 0
        private set

    /** A dismissed Answer also tells the phone, which stops speaking it (spec §5.1 step 5). */
    private fun dismiss(shown: Overlay?) {
        (shown as? Overlay.Nudge)?.place?.let { c -> placeDismiss.userDismissed(c)?.let { controller.send(it) } } // R2-5: the wearer's own gesture, sent ONCE at gesture time on the monotonic clock: the only reason a place card is sent as USER
        presenter.dismiss(shown)
        if (shown is Overlay.Answer) controller.send(Command.Cancel)
    }

    private fun onAction(r: Routed.Mapped, shown: Overlay?, now: Long) {
        val settings = controller.settings.value
        when (r.action) {
            GestureAction.NEXT_PAGE, GestureAction.PREV_PAGE -> {
                val next = nav.onSwipeAction(r.action, r.long, pagesFor(settings.verbosity), controller.frame.value?.today?.size ?: 0, now)
                if (next.page != nav.page) controller.send(Command.PageChanged(next.page))
                nav = next
            }
            GestureAction.ASK -> onAsk(now)
            GestureAction.MARK -> runtime.markTap.onMark() // a mark and its photo at once; the microphone stays closed
            GestureAction.UNDO_MARK -> runtime.markTap.onUndoLast() // the last mark taken on these glasses, within 5 minutes
            GestureAction.PAUSE_RESUME -> lifecycleScope.launch {
                val t = try {
                    runtime.togglePause()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    PcLog.w(TAG, "pause toggle failed: ${e.javaClass.simpleName}")
                    return@launch
                }
                onPauseToggle(t, now)
            }
            GestureAction.DISMISS -> { dismiss(shown); local = null }
            GestureAction.NONE -> Unit
        }
    }

    /**
     * Tap = Ask (spec §5.1): starts push-to-talk; a tap while recording, or just after an auto-end, sends. Not while the
     * phone is offline, still connecting or outdated, or says voice can't work (spec §3.6, §5.1.1). Capture pauses don't
     * matter: Ask is a user action.
     */
    private fun onAsk(now: Long) {
        if (runtime.listening.value) { runtime.ptt.stop(); runtime.markTap.onListenFinished(); return }
        // BUG-R3-3: the VAD ended the listen a beat before this tap; the tap was the send, the ask is already on its way.
        if (runtime.ptt.takeLateTap()) { PcLog.i(TAG, "ptt: tap after auto-end taken as send"); return }
        // P3: tap = mark + listen. The mark is taken first and never waits for the checks below (design §4.3); it never changes capture.
        val askBlocked = HudCopy.askUnavailable(controller.connection.value, controller.settings.value.askBlockedReason)
        runtime.markTap.onTap(listen = askBlocked == null && granted(Manifest.permission.RECORD_AUDIO))
        askBlocked?.let { local = LocalOverlay.Toast(it, now); return }
        if (!granted(Manifest.permission.RECORD_AUDIO)) {
            local = LocalOverlay.Toast(MIC_PERMISSION, now)
            requestPermissions(listOf(Manifest.permission.RECORD_AUDIO))
            return
        }
        local = null
        askWatch.onStart(controller.frame.value?.overlay)
        runtime.ptt.start()
    }

    private fun pttText(p: PttProblem): String = when (p) {
        PttProblem.NO_PERMISSION -> MIC_PERMISSION
        PttProblem.MIC_UNAVAILABLE -> "Microphone unavailable"
        PttProblem.LINK_DOWN -> HudCopy.OFFLINE
    }

    /**
     * Applied on the glasses first (spec §5.5); the phone hears it now, or from `pc_hello` after a reconnect: a Resume
     * stays in every hello's `resumedAtMs` until the phone stops listing the ids, since a send result of 0 is not delivery.
     */
    private fun onPauseToggle(t: PauseToggle, now: Long) {
        when (t) {
            is PauseToggle.Paused -> {
                controller.send(Command.Pause(t.record))
                local = LocalOverlay.Splash(now)
                PcLog.i(TAG, "paused locally")
            }
            is PauseToggle.Resumed -> {
                controller.send(Command.Resume(t.clears))
                local = LocalOverlay.Toast(if (t.zoneHeld) ZONE_LOCKED else "Capture resumed", now)
                PcLog.i(TAG, "resumed ${t.clears.size} pause(s)")
            }
            is PauseToggle.ZoneLocked -> {
                local = LocalOverlay.Toast(ZONE_LOCKED, now)
                PcLog.i(TAG, "pause tap refused: zone")
            }
        }
    }

    private fun requestPermissions(missing: List<String>) {
        if (permissionPending) return
        permissionPending = true
        permissions.launch(missing.toTypedArray())
    }

    /** Ruling (fix round 1): leaving mid-recording tells the phone to drop the ask, or it would answer what it heard. */
    private fun cancelAsk() {
        if (runtime.controller !== controller) return // a newer activity owns push-to-talk now
        if (runtime.ptt.cancel()) controller.send(Command.Cancel)
    }

    private fun granted(permission: String) = checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    // CaptureService is the only capture path (spec §3.1); its scheduler drives the Glance countdown.
    // Smart mode samples on motion, with only a watchdog alarm: there is no next capture to count down to.
    private fun nextCaptureAt(): Long? = if (runtime.smartCapture.value) null else CaptureScheduler(this).nextTriggerAtMs()

    private fun ensureCaptureScheduled() { if (CaptureScheduler(this).ensureScheduled() == com.rokid.context.glasses.capture.Rearm.MISSED) local = LocalOverlay.Toast(CAPTURE_RESUMED_AFTER_STOP, System.currentTimeMillis()) }

    private fun handleIntent(i: Intent?) {
        if (i == null || i.action != ACTION_CAPTURE_NOW) return
        CaptureService.captureNow(this, skipDedupe = i.getBooleanExtra(CaptureService.EXTRA_SKIP_DEDUPE, false))
    }

    override fun onDestroy() {
        swipeTimer.removeCallbacks(closeSwipe)
        swipeTimer.removeCallbacks(gateTick)
        swipeTimer.removeCallbacks(confirmTimeout)
        cancelAsk()
        controller.onActivityExit()
        if (isFinishing) { runtime.hudPresence.onExited(); CaptureService.stopKeepAlive(this); runtime.minimisedIcon.hide(); runtime.popup.hide() }
        cardWaker.release()
        runtime.motionListener = null
        runtime.detach(controller)
        super.onDestroy()
    }

    companion object {
        /** Tests only: lets a test make the task move fail. */
        @VisibleForTesting internal var moveToBack: (MainActivity) -> Boolean = { it.moveTaskToBack(true) }
        const val TAG = "PcGlasses"
        /** Start straight into icon mode (no HUD, no focus taken); also what a restart after a force-stop in icon mode does. */
        const val EXTRA_START_MINIMISED = "com.rokid.context.glasses.START_MINIMISED"
        private const val GATE_TICK_MS = 250L
        /** The exit message gets this long to leave before the activity finishes (retried every [EXIT_RETRY_MS] while CXR refuses it). */
        private const val EXIT_WAIT_MS = 300L
        private const val EXIT_RETRY_MS = 60L
        private const val EXIT_FLUSH_MS = 120L
        const val MIC_PERMISSION = "Allow the microphone on the glasses"
        /** Pause zones: shown when a double-tap cannot resume capture. */
        const val ZONE_LOCKED = "Pause zone: capture off"
        /** Minimised without SYSTEM_ALERT_WINDOW: plain moveTaskToBack, no icon (spec 2026-10-14 §3). */
        const val NO_OVERLAY_TOAST = "Allow 'display over other apps' for the icon"
        const val EXTRA_RETURN_TO = "com.rokid.context.glasses.extra.RETURN_TO"
        const val RETURN_TO_MINIMISED = "MINIMISED"
        /** After an auto-open, votes wait this long (the Confirm must have been on screen). */
        const val VOTE_GUARD_MS = 600L
        const val MINIMISED_HELLO_MS = 700L
        /** A relaunch this soon after the session reopened while minimised is the phone's "Open on glasses". */
        const val OPEN_ON_GLASS_GRACE_MS = 5_000L
        const val OPENED_FROM_PHONE_POPUP = "Proactive Context is running"
        /** Phase 8 C3: shown once when reopening finds the capture alarm lost to a force-stop. */
        const val CAPTURE_RESUMED_AFTER_STOP = "Capture resumed \u2014 it stops while the app is closed"
        /** adb and foreground-fallback entry: capture one frame now. */
        const val ACTION_CAPTURE_NOW = "com.rokid.context.glasses.action.CAPTURE_NOW"
    }
}
