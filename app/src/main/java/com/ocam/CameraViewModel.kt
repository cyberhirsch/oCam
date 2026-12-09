package com.ocam

import android.app.Application
import android.database.ContentObserver
import android.graphics.SurfaceTexture
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.hardware.camera2.CameraManager
import android.util.Size
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.ocam.camera.AppSettings
import com.ocam.camera.CameraController
import com.ocam.camera.formatChoices
import com.ocam.camera.Diagnostics
import com.ocam.camera.LensMemory
import com.ocam.camera.ToneProfile
import com.ocam.camera.CaptureFormat
import com.ocam.camera.CaptureSettings
import com.ocam.camera.Lens
import com.ocam.camera.LensCapabilities
import com.ocam.camera.ShootingAids
import com.ocam.camera.VolumeKeys
import com.ocam.camera.Subject
import com.ocam.lut.LutFile
import com.ocam.lut.LutPipeline
import com.ocam.lut.LutStore
import com.ocam.sequence.PanoramaKind
import com.ocam.sequence.SequenceMode
import com.ocam.sequence.SequenceOptions
import com.ocam.sequence.SequenceProgress
import com.ocam.sequence.angleExposureNs
import com.ocam.sequence.framePeriodNs
import com.ocam.camera.WhiteBalance
import com.ocam.io.PhotoLibrary
import com.ocam.io.ReviewShot
import com.ocam.qr.QrTracker
import com.ocam.update.InstallResult
import com.ocam.update.SelfUpdater
import com.ocam.update.UpdateInstallReceiver
import com.ocam.update.UpdateState
import com.ocam.update.Verdict
import com.ocam.update.automaticCheckWanted
import com.ocam.update.checkDue
import com.ocam.update.safeToInstall
import org.json.JSONException
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt

const val MIN_KELVIN = 2000
const val MAX_KELVIN = 10000
private const val KELVIN_SPAN = 6000f
/** The slowest shutter an automatic shutter will reach: an eighth of a second. */
private const val SLOWEST_AUTO_SHUTTER_NS = 125_000_000L

/** How long an install may stay unanswered before it is offered again. */
private const val INSTALL_PATIENCE_MILLIS = 120_000L

data class CameraUiState(
    val lenses: List<Lens> = emptyList(),
    val selectedLensId: String? = null,
    val capabilities: LensCapabilities = LensCapabilities.EMPTY,
    val settings: CaptureSettings = CaptureSettings(),
    /** The preview buffer, in the sensor's own landscape numbers. */
    val previewWidth: Int = 1440,
    val previewHeight: Int = 1080,
    val liveIso: Int? = null,
    val liveExposureNs: Long? = null,
    val liveFocusDiopters: Float? = null,
    val liveAperture: Float? = null,
    val busy: Boolean = false,
    val status: String? = null,
    val error: String? = null,
    /** What the open lens actually granted, for the diagnostics report. */
    val streamSummary: String = "",
    /** Non-null while the diagnostics sheet is open. */
    val diagnostics: String? = null,
    /** Lenses that failed or took the camera down on this device. */
    val troubled: Set<String> = emptySet(),
    /** Whether the owner has granted a position; without it only the heading can be written. */
    val locationAllowed: Boolean = false,
    /** The face focus is following, in preview coordinates, while eye focus is on. */
    val subject: Subject? = null,
    /** The point focus is following since it was tapped, and a count that tells one tap from the next. */
    val focusPoint: Pair<Float, Float>? = null,
    val focusTapId: Int = 0,
    /** The film simulations on this phone, and the one in use. */
    val luts: List<LutFile> = emptyList(),
    val lutName: String? = null,
    /** Lenses the owner has taken out of the picker, and the names they gave them. */
    val hiddenLenses: Set<String> = emptySet(),
    val lensNames: Map<String, String> = emptyMap(),
    /** While true, dragging on the frame sets white balance instead of focusing. */
    val whiteBalanceAdjust: Boolean = false,
    /** The file types the user allows at all, set in settings. */
    val saveJpeg: Boolean = true,
    val saveHeic: Boolean = false,
    val saveRaw: Boolean = true,
    val settingsOpen: Boolean = false,
    /** What is drawn over the frame, and how the shutter is released. */
    val aids: ShootingAids = ShootingAids(),
    /** Seconds left on the self-timer, while it is running. */
    val countdown: Int? = null,
    /** While true the frame is shown enlarged around [magnifyCenter], for judging focus. */
    val magnify: Boolean = false,
    val magnifyCenter: Pair<Float, Float> = 0.5f to 0.5f,
    /** What the shutter does: one photograph, or a run of frames made into one picture. */
    val sequenceMode: SequenceMode = SequenceMode.OFF,
    val sequenceOptions: SequenceOptions = SequenceOptions(),
    /** The run in progress, while there is one. */
    val sequence: SequenceProgress? = null,
    /** The shots in the album this app can see, newest first, and whether they are on screen. */
    val shots: List<ReviewShot> = emptyList(),
    val reviewOpen: Boolean = false,
    /** Whether the frame is being searched for QR codes, and the code it found, until dismissed. */
    val qrScan: Boolean = false,
    val qrCode: String? = null,
    /** How far an update has got, and whether the owner has waved it off the camera screen. */
    val update: UpdateState = UpdateState.Idle,
    val updateDismissed: Boolean = false,
) {
    /** Installing replaces the process, so nothing that is still being made may be running. */
    val safeToInstall: Boolean
        get() = safeToInstall(busy, sequence != null, countdown != null)

    /** What the shutter can be set to here: what is allowed, filtered by what this lens can do. */
    val formatChoices: List<CaptureFormat>
        get() = formatChoices(saveJpeg, saveHeic, saveRaw, capabilities)

    val selectedLens: Lens? get() = lenses.firstOrNull { it.id == selectedLensId }

    /**
     * What the picker offers. Hiding is the owner's own judgement about which of this phone's
     * cameras are cameras, so it wins over anything the app worked out - except that hiding the
     * lot would leave nothing to open, and then the list stands as it is.
     */
    val visibleLenses: List<Lens>
        get() = lenses.filter { it.id !in hiddenLenses }.ifEmpty { lenses }

    /** What to call a lens: the owner's name for it, or what the phone says it is. */
    fun lensLabel(lens: Lens): String = lensNames[lens.id] ?: lens.zoomLabel
}

class CameraViewModel(application: Application) : AndroidViewModel(application),
    CameraController.Listener {

    private val controller = CameraController(application, this)

    private val _state = MutableStateFlow(CameraUiState())
    val state: StateFlow<CameraUiState> = _state.asStateFlow()

    private var surface: SurfaceTexture? = null
    private var resumed = false
    private var openedLensId: String? = null
    private var statusJob: Job? = null
    private val memory = LensMemory(application)
    private val appSettings = AppSettings(application)
    private var armedLensId: String? = null
    private var timerJob: Job? = null
    /** Where the frame was last tapped, which is where the magnifier looks. */
    private var lastTap: Pair<Float, Float>? = null

    /** The lens last used on each side of the phone, which is the one the switch goes back to. */
    private val lastLensByFacing = mutableMapOf<Int, String>()

    private val lutStore = LutStore(application)
    /** Alive only while a simulation is chosen; the camera draws through it when it is. */
    private var film: LutPipeline? = null
    private var filmTexture: SurfaceTexture? = null

    private var shotsJob: Job? = null
    private val qrTracker = QrTracker()

    /**
     * Every way a file gets written lands here, and so do files deleted from another app, without
     * the camera having to know anyone is looking.
     */
    private val albumObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) = refreshShots()
    }
    private val updater = SelfUpdater(application)
    /** The check or the download in progress. */
    private var updateJob: Job? = null

    init {
        // Before touching a camera: if a lens was mid-open when the app last went away, that is
        // the one that took it down. Some firmware needs a reboot after this, so it must not be
        // opened again by accident.
        memory.takeUnfinishedOpen()?.let { crashed ->
            memory.markTroubled(crashed)
            showError("Lens $crashed did not come back last time - handle with care")
        }

        _state.update {
            it.copy(
                saveJpeg = appSettings.saveJpeg,
                saveHeic = appSettings.saveHeic,
                saveRaw = appSettings.saveRaw,
                hiddenLenses = appSettings.hiddenLenses,
                lensNames = appSettings.lensNames(),
                aids = appSettings.aids,
                sequenceOptions = appSettings.sequenceOptions,
                locationAllowed = controller.pose.locationAllowed,
                luts = lutStore.list(),
                lutName = appSettings.lutName?.takeIf { name ->
                    // A simulation whose file has been deleted is no longer a choice.
                    lutStore.find(name) != null
                },
                settings = it.settings.copy(
                    undistort = appSettings.undistort,
                    toneProfile = appSettings.toneProfile,
                    recordPose = appSettings.recordPose,
                ),
            )
        }

        application.contentResolver.registerContentObserver(PhotoLibrary.collection, true, albumObserver)
        application.contentResolver.registerContentObserver(PhotoLibrary.videoCollection, true, albumObserver)
        refreshShots()

        viewModelScope.launch {
            // Enumerating lenses touches every camera's characteristics; keep it off the main thread.
            val lenses = withContext(Dispatchers.Default) { controller.lenses }
            _state.update { current ->
                current.copy(
                    lenses = lenses,
                    troubled = memory.troubled(),
                    // Never start on a lens known to misbehave, or on one that has been hidden.
                    selectedLensId = current.selectedLensId
                        ?: lenses.firstOrNull {
                            it.warning == null &&
                                it.id !in memory.troubled() &&
                                it.id !in current.hiddenLenses
                        }?.id
                        ?: lenses.firstOrNull { it.id !in current.hiddenLenses }?.id
                        ?: lenses.firstOrNull()?.id,
                )
            }
            openIfReady()
        }

        viewModelScope.launch { UpdateInstallReceiver.results.collect(::onInstallResult) }
        viewModelScope.launch(Dispatchers.IO) { updater.clearDownloads() }
        val installed = updater.installedVersionCode
        if (automaticCheckWanted(installed) && checkDue(System.currentTimeMillis(), appSettings.lastUpdateCheck)) {
            runUpdateCheck(quiet = true)
        }
    }

    // region updates

    /** The button in settings. */
    fun checkForUpdate() {
        when (_state.value.update) {
            UpdateState.Idle, UpdateState.UpToDate, is UpdateState.Failed -> Unit
            else -> return
        }
        _state.update { it.copy(update = UpdateState.Checking, updateDismissed = false) }
        runUpdateCheck(quiet = false)
    }

    /** A quiet check is the one at launch: it may offer an update but never complains. */
    private fun runUpdateCheck(quiet: Boolean) {
        updateJob = viewModelScope.launch {
            val next = try {
                val offer = withContext(Dispatchers.IO) { updater.fetchOffer() }
                appSettings.lastUpdateCheck = System.currentTimeMillis()
                if (offer != null) UpdateState.Available(offer) else UpdateState.UpToDate
            } catch (e: IOException) {
                if (quiet) UpdateState.Idle else UpdateState.Failed(e.message ?: "Cannot reach GitHub")
            } catch (e: JSONException) {
                if (quiet) UpdateState.Idle else UpdateState.Failed("GitHub's answer could not be read")
            }
            _state.update { it.copy(update = next) }
        }
    }

    /** Only ever from a button. Shooting carries on meanwhile. */
    fun downloadUpdate() {
        val offer = (_state.value.update as? UpdateState.Available)?.offer ?: return
        _state.update { it.copy(update = UpdateState.Downloading(offer, 0), updateDismissed = false) }
        updateJob = viewModelScope.launch {
            val next = try {
                withContext(Dispatchers.IO) {
                    val file = updater.download(offer) { percent ->
                        _state.update { current ->
                            // A late report must not undo a cancel.
                            if (current.update is UpdateState.Downloading) {
                                current.copy(update = UpdateState.Downloading(offer, percent))
                            } else {
                                current
                            }
                        }
                    }
                    val verdict = updater.verify(file)
                    if (verdict == Verdict.OK) {
                        UpdateState.Ready(offer, file)
                    } else {
                        updater.clearDownloads()
                        UpdateState.Failed(verdict.message)
                    }
                }
            } catch (e: IOException) {
                updater.clearDownloads()
                // What the connection says at this point means nothing to a photographer.
                android.util.Log.w("oCamUpdate", "Download failed", e)
                UpdateState.Failed("The download broke off. Nothing was installed. Try again.")
            }
            _state.update { it.copy(update = next) }
        }
    }

    fun cancelUpdateDownload() {
        val offer = (_state.value.update as? UpdateState.Downloading)?.offer ?: return
        updateJob?.cancel()
        _state.update { it.copy(update = UpdateState.Available(offer)) }
        viewModelScope.launch(Dispatchers.IO) { updater.clearDownloads() }
    }

    fun dismissUpdate() {
        _state.update { current ->
            current.copy(
                updateDismissed = current.update !is UpdateState.Failed,
                update = if (current.update is UpdateState.Failed) UpdateState.Idle else current.update,
            )
        }
    }

    /**
     * From the INSTALL button only. From here the shutter stays shut, and anything a closed lens
     * left behind on the writing threads gets to finish, because the system may stop this process
     * the moment the session is committed.
     */
    fun installUpdate() {
        val state = _state.value
        val ready = state.update as? UpdateState.Ready ?: return
        if (!state.safeToInstall) return
        if (!updater.canInstall()) {
            updater.openInstallPermission()
            return
        }
        _state.update { it.copy(update = UpdateState.Installing(ready)) }
        controller.afterPendingWrites {
            viewModelScope.launch {
                try {
                    withContext(Dispatchers.IO) { updater.install(ready.file) }
                } catch (e: IOException) {
                    _state.update { it.copy(update = UpdateState.Failed(e.message ?: "The install failed")) }
                    return@launch
                }
                // Nothing may come back if a phone drops the prompt, and a shutter that stayed
                // shut for that would be far worse than offering the install again.
                delay(INSTALL_PATIENCE_MILLIS)
                _state.update { current ->
                    if (current.update is UpdateState.Installing) current.copy(update = ready) else current
                }
            }
        }
    }

    private fun onInstallResult(result: InstallResult) {
        _state.update { current ->
            val installing = current.update as? UpdateState.Installing ?: return@update current
            current.copy(
                update = when (result) {
                    // Normally this process is gone before it hears, so this is the phone that
                    // did not stop it.
                    InstallResult.Installed -> UpdateState.Failed("Installed. Close oCam and open it again.")
                    InstallResult.Cancelled -> installing.ready
                    is InstallResult.Refused -> UpdateState.Failed(result.message)
                },
            )
        }
    }

    // endregion

    // region lifecycle plumbing

    fun onSurfaceAvailable(texture: SurfaceTexture) {
        // Turning the phone lays the screen out anew, and the new view can arrive before the old
        // one has gone. Whatever is still drawing into the old one has to start again in this one.
        val replaces = surface != null && surface !== texture
        surface = texture
        if (replaces || film != null) restartPreview() else openIfReady()
    }

    /** The view changed size and took its texture's buffer with it; a look draws at the frame's. */
    fun onSurfaceSizeChanged(texture: SurfaceTexture) {
        if (texture === surface) film?.holdSize()
    }

    fun onSurfaceDestroyed(texture: SurfaceTexture) {
        // A view that has already been replaced takes nothing with it.
        if (texture !== surface) return
        surface = null
        openedLensId = null
        controller.close {
            viewModelScope.launch { if (surface == null) releaseFilm() }
        }
    }

    fun onResume() {
        resumed = true
        // Position and heading are listened to only while the camera is on screen.
        if (_state.value.settings.recordPose) controller.pose.start()
        refreshShots()
        openIfReady()
    }

    fun onPause() {
        resumed = false
        openedLensId = null
        cancelTimer()
        controller.pose.stop()
        // The GL context belongs to this screen; holding it in the background would keep the
        // camera's texture alive for nothing. It goes after the lens, not before.
        controller.close {
            viewModelScope.launch { releaseFilm() }
        }
    }

    override fun onCleared() {
        super.onCleared()
        getApplication<Application>().contentResolver.unregisterContentObserver(albumObserver)
        releaseFilm()
        controller.release()
    }

    /** Opening is driven by three independent events, so make it idempotent. */
    private fun openIfReady() {
        val view = surface ?: return
        val lensId = _state.value.selectedLensId ?: return
        if (!resumed || openedLensId == lensId) return
        openedLensId = lensId
        controller.open(lensId, cameraTexture(view))
    }

    /**
     * What the camera should draw into: the view itself, or the film simulation that draws into
     * the view. Without a simulation nothing of this app is between the camera and the screen,
     * which is why the pipeline is built and torn down rather than left running empty.
     */
    private fun cameraTexture(view: SurfaceTexture): SurfaceTexture {
        val name = _state.value.lutName ?: return view
        film?.let { return filmTexture ?: view }

        val lut = lutStore.load(name) ?: run {
            showError("Cannot read $name")
            return view
        }
        val pipeline = LutPipeline(lut)
        val texture = pipeline.start(
            view,
            _state.value.previewWidth,
            _state.value.previewHeight,
        )
        if (texture == null) {
            pipeline.release()
            showError("This phone cannot run the film simulation")
            return view
        }
        film = pipeline
        filmTexture = texture
        controller.film = pipeline
        return texture
    }

    /** Let go of the simulation, so the camera can go back to drawing into the view directly. */
    private fun releaseFilm() {
        controller.film = null
        film?.release()
        film = null
        filmTexture = null
    }

    /**
     * Reopen the lens, which is what changing the surface the camera draws into needs. The old
     * simulation is not let go of until the lens is really shut: releasing a texture the camera
     * is still writing into is a crash waiting for a slow phone.
     */
    private fun restartPreview() {
        openedLensId = null
        controller.close {
            viewModelScope.launch {
                releaseFilm()
                openIfReady()
            }
        }
    }

    // endregion

    // region user actions

    fun selectLens(lensId: String) {
        if (_state.value.selectedLensId == lensId || runLocked) return
        val lens = _state.value.lenses.firstOrNull { it.id == lensId } ?: return

        // A lens that looks like a helper sensor, or that already went wrong here, takes two
        // taps. The first one explains what is about to happen.
        val risk = riskReason(lens)
        if (risk != null && armedLensId != lensId) {
            armedLensId = lensId
            showError("$risk - tap again to open it anyway")
            return
        }

        armedLensId = null
        lastLensByFacing[lens.facing] = lensId
        _state.update { it.copy(selectedLensId = lensId) }
        openIfReady()
    }

    /** Turn the phone's other side: the lens last used there, or the first one it has. */
    fun flipCamera() {
        val state = _state.value
        if (state.busy || state.sequence != null || state.countdown != null) return
        val current = state.selectedLens ?: return
        lastLensByFacing[current.facing] = current.id
        val others = state.visibleLenses.filter { it.facing != current.facing }
        if (others.isEmpty()) {
            onStatus("There is no lens on the other side")
            return
        }
        val target = others.firstOrNull { it.id == lastLensByFacing[it.facing] }
            ?: others.firstOrNull { riskReason(it) == null }
            ?: others.first()
        selectLens(target.id)
    }

    /** The lamp beside the lens, on or off. */
    fun toggleTorch() {
        if (!_state.value.capabilities.hasFlash) {
            onStatus("This lens has no lamp")
            return
        }
        updateSettings { it.copy(torch = !it.torch) }
    }

    private fun riskReason(lens: Lens): String? = when {
        lens.id in memory.troubled() -> "Lens ${lens.id} went wrong on this phone before"
        lens.warning != null -> "Lens ${lens.id} ${lens.warning}"
        else -> null
    }

    /** Step to the next combination this lens and these settings allow. */
    fun cycleFormat() {
        val choices = _state.value.formatChoices
        val next = choices[(choices.indexOf(_state.value.settings.format) + 1) % choices.size]
        updateSettings { it.copy(format = next) }
    }

    fun openSettings() = _state.update { it.copy(settingsOpen = true) }

    fun closeSettings() = _state.update { it.copy(settingsOpen = false) }

    fun setSaveJpeg(enabled: Boolean) {
        appSettings.saveJpeg = enabled
        _state.update { it.copy(saveJpeg = enabled) }
        ensureFormatAllowed()
    }

    fun setSaveHeic(enabled: Boolean) {
        appSettings.saveHeic = enabled
        _state.update { it.copy(saveHeic = enabled) }
        ensureFormatAllowed()
    }

    fun setSaveRaw(enabled: Boolean) {
        appSettings.saveRaw = enabled
        _state.update { it.copy(saveRaw = enabled) }
        ensureFormatAllowed()
    }

    /**
     * Whether the camera straightens its own lens on the rendered image. The DNG is not affected
     * either way - it is the sensor's own pixels, with the coefficients written alongside.
     */
    fun setUndistort(enabled: Boolean) {
        appSettings.undistort = enabled
        updateSettings { it.copy(undistort = enabled) }
    }

    /**
     * Which curve the camera develops JPEG and HEIC with, and the preview to match. A lens that
     * takes no curve keeps the phone's own, and the choice waits for one that does.
     */
    fun setToneProfile(profile: ToneProfile) {
        appSettings.toneProfile = profile
        val usable = if (_state.value.capabilities.supportsToneCurve) profile else ToneProfile.STANDARD
        updateSettings { it.copy(toneProfile = usable) }
    }

    /**
     * Whether photographs carry where they were taken and which way the camera pointed. Switching
     * it off stops the listening as well as the writing - there is no reason to hold a position
     * the files will not be given.
     */
    fun setRecordPose(enabled: Boolean) {
        appSettings.recordPose = enabled
        updateSettings { it.copy(recordPose = enabled) }
        if (enabled && resumed) controller.pose.start() else if (!enabled) controller.pose.stop()
        _state.update { it.copy(locationAllowed = controller.pose.locationAllowed) }
    }

    /** The owner answered the location prompt; a yes means there is a position to be had now. */
    fun onLocationPermissionResult() {
        if (_state.value.settings.recordPose && resumed) controller.pose.start()
        _state.update { it.copy(locationAllowed = controller.pose.locationAllowed) }
    }

    /**
     * Take a lens out of the picker, or put it back. This is how a phone's depth and assist
     * sensors get out of the way for good: no rule the app applies can be right on every phone,
     * but the person holding this one knows which buttons show a picture.
     */
    fun setLensHidden(id: String, hidden: Boolean) {
        val current = _state.value
        if (hidden && current.lenses.count { it.id !in current.hiddenLenses } <= 1) {
            showError("That is the last lens left; hide another one first")
            return
        }
        val updated = if (hidden) current.hiddenLenses + id else current.hiddenLenses - id
        appSettings.hiddenLenses = updated
        _state.update { it.copy(hiddenLenses = updated) }

        // Hiding the lens that is open would leave the picker with nothing marked; move first.
        if (hidden && current.selectedLensId == id) {
            _state.value.visibleLenses.firstOrNull()?.let { next ->
                armedLensId = next.id
                selectLens(next.id)
            }
        }
    }

    /** Name a lens something that means something here. Blank restores what the phone calls it. */
    fun setLensName(id: String, name: String) {
        appSettings.setLensName(id, name)
        _state.update { it.copy(lensNames = appSettings.lensNames()) }
    }

    /** Switching a file type off must not leave the shutter set to something it may not write. */
    private fun ensureFormatAllowed() {
        val choices = _state.value.formatChoices
        if (_state.value.settings.format !in choices) {
            updateSettings { it.copy(format = choices.first()) }
        }
    }

    fun setDeviceRotation(degrees: Int) {
        if (_state.value.settings.deviceRotation == degrees) return
        updateSettings(evenLocked = true) { it.copy(deviceRotation = degrees) }
    }

    /**
     * While the camera's own meter runs, the two values in the settings are not what it is using.
     * Anything that takes a value back starts from what the meter had found.
     */
    private fun withLive(settings: CaptureSettings): CaptureSettings {
        if (!settings.autoExposure) return settings
        val state = _state.value
        return settings.copy(
            iso = state.liveIso ?: settings.iso,
            exposureTimeNs = state.liveExposureNs ?: settings.exposureTimeNs,
        )
    }

    fun setIso(iso: Int) = updateSettings { withLive(it).copy(iso = iso, autoIso = false) }

    fun setExposureTime(nanos: Long) =
        updateSettings { withLive(it).copy(exposureTimeNs = nanos, autoShutter = false) }

    fun setAutoIso() {
        if (!_state.value.capabilities.supportsManualIso) return
        updateSettings { it.copy(autoIso = true) }
    }

    fun setAutoShutter() {
        if (!_state.value.capabilities.supportsManualShutter) return
        updateSettings { it.copy(autoShutter = true) }
    }

    private var meterTicks = 0

    /**
     * With one of the two values handed over and the other held, the camera's own meter cannot
     * help: it sets both or neither. So the one that was handed over is walked towards the light
     * by this app's meter, half the error at a time, which settles without swinging.
     */
    fun onMeter(offset: Float?) {
        val state = _state.value
        val settings = state.settings
        if (offset == null || settings.autoIso == settings.autoShutter) return
        // A video goes on following the light while it runs; frames being merged must not.
        val merging = state.sequence != null && !state.sequenceMode.video
        if (!state.capabilities.supportsManualSensor || state.busy || merging) return
        if (++meterTicks % 2 != 0 || abs(offset) < 0.3f) return
        val factor = 2.0.pow(-offset * 0.5)
        if (settings.autoIso) {
            val range = state.capabilities.isoRange ?: return
            val iso = (settings.iso * factor).roundToInt().coerceIn(range.lower, range.upper)
            if (iso != settings.iso) updateSettings { it.copy(iso = iso) }
        } else {
            val range = state.capabilities.exposureTimeRange ?: return
            // Slower than this and the preview itself stutters; in video, a frame is the limit.
            val longest = settings.frameDurationNs.takeIf { it > 0L } ?: SLOWEST_AUTO_SHUTTER_NS
            val slowest = minOf(range.upper, longest).coerceAtLeast(range.lower)
            val exposure = (settings.exposureTimeNs * factor).toLong().coerceIn(range.lower, slowest)
            if (exposure != settings.exposureTimeNs) updateSettings { it.copy(exposureTimeNs = exposure) }
        }
    }

    /** A distance set by hand, which takes focus back from whatever was following. */
    fun setFocusDiopters(diopters: Float) {
        _state.update { it.copy(subject = null, focusPoint = null) }
        updateSettings { it.copy(focusDiopters = diopters, eyeFocus = false, focusTrack = false) }
    }

    /** Hand focus to the camera: a face's eye where there is one, the frame where there is not. */
    fun setFocusAuto() {
        val state = _state.value
        if (!state.capabilities.hasAutoFocus) {
            showError("This lens cannot search for focus")
            return
        }
        _state.update { it.copy(focusPoint = null) }
        updateSettings { it.copy(eyeFocus = true, focusTrack = false) }
        controller.clearFocusPoint()
        onStatus(
            when {
                state.capabilities.reportsEyes -> "Following the eye"
                state.capabilities.supportsFaceFocus -> "Following the face - this lens does not report eyes"
                else -> "Focusing by itself - this lens does not look for faces"
            }
        )
    }

    /** Stop following and stay at the distance that had been found. */
    private fun holdFocus() {
        val live = _state.value.liveFocusDiopters
        _state.update { it.copy(subject = null, focusPoint = null) }
        updateSettings {
            it.copy(eyeFocus = false, focusTrack = false, focusDiopters = live ?: it.focusDiopters)
        }
    }

    override fun onExposureLocked(iso: Int, exposureTimeNs: Long) {
        updateSettings {
            it.copy(iso = iso, exposureTimeNs = exposureTimeNs, autoIso = false, autoShutter = false)
        }
        onStatus("Exposure locked there - AUTO lets it go")
    }

    /**
     * The one reading taken from the camera's own meter, as the lens opens. It lands in the same
     * two values the sliders write, so from here on there is nothing to tell them apart - and
     * nothing that will move them again except the user.
     */
    override fun onMeteredExposure(iso: Int, exposureTimeNs: Long) {
        updateSettings { it.copy(iso = iso, exposureTimeNs = exposureTimeNs) }
    }

    /**
     * Choose a film simulation, or none. The camera has to be reopened either way: with one the
     * camera draws into the simulation, without one it draws into the view, and that is a
     * different surface rather than a different setting.
     */
    fun setLut(name: String?) {
        // Changing the look opens the lens again, which would end a run.
        if (runLocked) return
        appSettings.lutName = name
        _state.update { it.copy(lutName = name, luts = lutStore.list()) }
        restartPreview()
    }

    /** Copy a picked .cube in and use it. */
    fun importLut(uri: Uri) {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { lutStore.import(uri) } }
            result
                .onSuccess { name ->
                    _state.update { it.copy(luts = lutStore.list()) }
                    onStatus("Added $name")
                    setLut(name)
                }
                .onFailure { showError(it.message ?: "That file is not a .cube") }
        }
    }

    fun deleteLut(name: String) {
        lutStore.delete(name)
        if (_state.value.lutName == name) setLut(null)
        else _state.update { it.copy(luts = lutStore.list()) }
    }

    /** A look was written into the folder from review. */
    fun refreshLuts() = _state.update { it.copy(luts = lutStore.list()) }

    val lutFolderFile: java.io.File get() = lutStore.folder

    /** Where to drop .cube files by hand, shown in settings so the folder can be found. */
    fun lutFolder(): String = lutStore.folder.absolutePath

    /** One of the camera's own fixed lights. Picking one drops any fine tuning done by hand. */
    fun setWhiteBalance(preset: WhiteBalance) {
        _state.update { it.copy(whiteBalanceAdjust = false) }
        updateSettings { it.copy(whiteBalance = preset, tint = 0f) }
    }

    /**
     * Hand white balance to the frame itself: while this is on, dragging across the preview sets
     * temperature sideways and tint up and down, which is quicker than any slider and lets you
     * watch the image instead of a number.
     */
    fun toggleWhiteBalanceAdjust() {
        if (!_state.value.capabilities.supportsManualWhiteBalance) {
            showError("This lens only offers its own fixed lights")
            return
        }
        val turningOn = !_state.value.whiteBalanceAdjust
        _state.update { it.copy(whiteBalanceAdjust = turningOn) }
        if (turningOn) {
            // Start from where the current light already is, so nothing jumps on the first drag.
            updateSettings {
                it.copy(
                    kelvin = if (it.whiteBalance == WhiteBalance.CUSTOM) it.kelvin
                    else it.whiteBalance.kelvin,
                    whiteBalance = WhiteBalance.CUSTOM,
                )
            }
            onStatus("Drag the frame: sideways for warmth, up and down for tint")
        }
    }

    /** Drag deltas as a fraction of the preview size. */
    fun dragWhiteBalance(horizontal: Float, vertical: Float) {
        updateSettings { current ->
            current.copy(
                whiteBalance = WhiteBalance.CUSTOM,
                kelvin = (current.kelvin + horizontal * KELVIN_SPAN).roundToInt()
                    .coerceIn(MIN_KELVIN, MAX_KELVIN),
                tint = (current.tint + vertical * 2f).coerceIn(-1f, 1f),
            )
        }
    }

    /**
     * A tap on the frame means "that, there". Focus leaves the face and stays on what was tapped:
     * the screen follows the patch as the camera moves, and the lens keeps searching on it.
     */
    fun tapPreview(normalizedX: Float, normalizedY: Float) {
        val state = _state.value
        if (state.whiteBalanceAdjust || state.sequence != null) return
        lastTap = normalizedX to normalizedY
        if (!state.capabilities.hasAutoFocus) {
            onStatus("This lens cannot search for focus")
            return
        }
        _state.update {
            it.copy(subject = null, focusPoint = normalizedX to normalizedY, focusTapId = it.focusTapId + 1)
        }
        updateSettings { it.copy(eyeFocus = false, focusTrack = true) }
        controller.trackFocusAt(normalizedX, normalizedY, moved = false)
    }

    /** The tapped patch was found somewhere else in the frame. */
    fun trackMoved(normalizedX: Float, normalizedY: Float) {
        if (!_state.value.settings.focusTrack) return
        _state.update { it.copy(focusPoint = normalizedX to normalizedY) }
        controller.trackFocusAt(normalizedX, normalizedY, moved = true)
    }

    /** A finger held on the frame: meter there, and keep that exposure. */
    fun holdPreview(normalizedX: Float, normalizedY: Float) {
        val state = _state.value
        if (state.whiteBalanceAdjust || state.sequence != null || state.busy) return
        onStatus("Metering there")
        controller.lockExposureAt(normalizedX, normalizedY)
    }

    /**
     * Enlarge the frame around the last place focus was aimed, or centre if it never was. The
     * point is fixed while the magnifier is on: a view that moved with every tap could not be
     * aimed at all.
     */
    fun toggleMagnify() {
        _state.update {
            it.copy(magnify = !it.magnify, magnifyCenter = lastTap ?: (0.5f to 0.5f))
        }
    }

    fun updateAids(transform: (ShootingAids) -> ShootingAids) {
        val updated = transform(_state.value.aids)
        appSettings.aids = updated
        _state.update { it.copy(aids = updated) }
    }

    /**
     * What every shutter control does - the button on screen and the volume keys alike. With the
     * self-timer set it counts down first, and a second press while it counts calls it off.
     */
    fun shutter() {
        val state = _state.value
        // As on any camera: whatever is being looked at, the shutter means back to shooting.
        if (state.reviewOpen) {
            closeReview()
            return
        }
        if (state.sequence != null) {
            controller.stopSequence()
            return
        }
        if (state.countdown != null) {
            cancelTimer()
            onStatus("Timer cancelled")
            return
        }
        if (state.busy || state.update is UpdateState.Installing) return
        val seconds = state.aids.timer.seconds
        if (seconds <= 0) {
            release()
            return
        }
        timerJob = viewModelScope.launch {
            for (left in seconds downTo 1) {
                _state.update { it.copy(countdown = left) }
                delay(1_000)
            }
            _state.update { it.copy(countdown = null) }
            release()
        }
    }

    private fun release() {
        val state = _state.value
        if (state.sequenceMode == SequenceMode.OFF) {
            capture()
            return
        }
        // A video is not frames adding up: focus and exposure go on as they are.
        if (state.sequenceMode.video) {
            controller.startSequence(state.sequenceOptions)
            return
        }
        // What the meter chose may be chosen again to suit the run; what was set by hand is kept.
        val free = state.settings.autoIso && state.settings.autoShutter
        // Focus and exposure have to stay where they are while frames add up, so whatever was
        // following stops first and keeps what it had found. Exposure is handed back afterwards.
        if (state.settings.autoFocus) holdFocus()
        if (state.settings.autoIso || state.settings.autoShutter) {
            autoBeforeRun = state.settings.autoIso to state.settings.autoShutter
            updateSettings { withLive(it).copy(autoIso = false, autoShutter = false) }
        }
        controller.startSequence(state.sequenceOptions, free)
    }

    /** Which of sensitivity and shutter were the camera's before a run took them. */
    private var autoBeforeRun: Pair<Boolean, Boolean>? = null

    /** Choose what the shutter does. Not while it is doing something. */
    fun selectSequenceMode(mode: SequenceMode) {
        val state = _state.value
        if (state.busy || state.sequence != null || state.countdown != null) return
        if (mode == state.sequenceMode) return
        if (mode != SequenceMode.OFF) lastRunMode = mode
        _state.update { it.copy(sequenceMode = mode) }
        // The settings go first: the session a video needs is sized by its frame rate.
        if (mode.video) {
            photoShutterNs = state.settings.exposureTimeNs
            applyVideoTiming()
        } else if (state.sequenceMode.video) {
            updateSettings {
                it.copy(frameDurationNs = 0L, exposureTimeNs = photoShutterNs ?: it.exposureTimeNs)
            }
        }
        controller.setSequenceMode(mode)
        onStatus(mode.hint)
    }

    /** The shutter a photograph had before video took it over, to give back afterwards. */
    private var photoShutterNs: Long? = null

    /** In video the shutter is not a time of its own: it follows from the frame rate and the angle. */
    private fun applyVideoTiming() {
        val options = _state.value.sequenceOptions
        val period = framePeriodNs(options.videoFps)
        updateSettings {
            it.copy(
                frameDurationNs = period,
                exposureTimeNs = if (it.autoShutter) minOf(it.exposureTimeNs, period)
                else angleExposureNs(options.videoAngle, period),
            )
        }
    }

    fun setVideoFps(fps: Int) {
        val state = _state.value
        if (state.sequence != null || state.busy) return
        updateSequenceOptions { it.copy(videoFps = fps) }
        if (state.sequenceMode.video) applyVideoTiming()
    }

    /**
     * The shutter as an angle. In video it is part of each frame, and sets the sensor. In a
     * timelapse it is part of each interval: how long light is gathered for one picture.
     */
    fun setShutterAngle(angle: Float) {
        val state = _state.value
        if (state.sequenceMode.timelapse) {
            if (state.sequence == null) updateSequenceOptions { it.copy(lapseAngle = angle) }
            return
        }
        updateSequenceOptions { it.copy(videoAngle = angle) }
        if (state.sequenceMode.video) {
            val period = framePeriodNs(state.sequenceOptions.videoFps)
            updateSettings {
                withLive(it).copy(exposureTimeNs = angleExposureNs(angle, period), autoShutter = false)
            }
        }
    }

    fun setLapseSeconds(seconds: Int) {
        if (_state.value.sequence != null) return
        updateSequenceOptions { it.copy(lapseSeconds = seconds) }
    }

    /** Whether a panorama is one row along the horizon or a whole sphere. Not while one is being taken. */
    fun setPanoramaKind(kind: PanoramaKind) {
        if (_state.value.sequence != null) return
        updateSequenceOptions { it.copy(panoKind = kind) }
    }

    /** The motion sensor's rotation matrix, for the guide a panorama draws over the picture. */
    fun panoramaAttitude(out: FloatArray): Boolean = controller.pose.attitude(out)

    fun setVolumeKeys(target: VolumeKeys) = updateAids { it.copy(volumeKeys = target) }

    /** The mode the record key goes back to from Photo. */
    private var lastRunMode = SequenceMode.VIDEO

    /**
     * One press of a volume key. Set to photo and record, up takes a photo and down starts and stops
     * the run. A photo cannot be taken while a run's mode is chosen - its session has no still stream -
     * so each key first moves to its own kind of mode and the next press shoots.
     */
    fun volumeKey(up: Boolean) {
        val state = _state.value
        when (state.aids.volumeKeys) {
            VolumeKeys.OFF -> Unit
            VolumeKeys.SHUTTER -> shutter()
            VolumeKeys.SPLIT -> {
                val photo = state.sequenceMode == SequenceMode.OFF
                val record = !up
                when {
                    // Whatever is open, either key means back to shooting first.
                    state.reviewOpen -> closeReview()
                    record && !photo -> shutter()
                    record -> selectSequenceMode(lastRunMode)
                    state.sequence != null -> onStatus("Recording: the record key stops it")
                    photo -> shutter()
                    else -> selectSequenceMode(SequenceMode.OFF)
                }
            }
        }
    }

    /** A temperature of its own, which only a lens that takes gains can do. */
    fun setKelvin(kelvin: Int) {
        if (!_state.value.capabilities.supportsManualWhiteBalance) return
        updateSettings {
            it.copy(whiteBalance = WhiteBalance.CUSTOM, kelvin = kelvin.coerceIn(MIN_KELVIN, MAX_KELVIN))
        }
    }

    /** Hold the run while someone walks through the frame, or carry on. */
    fun toggleSequenceHold() {
        val run = _state.value.sequence ?: return
        controller.pauseSequence(!run.paused)
    }

    fun updateSequenceOptions(transform: (SequenceOptions) -> SequenceOptions) {
        if (runLocked) return
        val updated = transform(_state.value.sequenceOptions)
        appSettings.sequenceOptions = updated
        _state.update { it.copy(sequenceOptions = updated) }
    }

    override fun onSequence(progress: SequenceProgress?) {
        _state.update { it.copy(sequence = progress) }
        // The values the run chose for itself are the ones in force, so they are the ones shown.
        progress?.goal?.let { goal ->
            val settings = _state.value.settings
            if (settings.iso != goal.iso || settings.exposureTimeNs != goal.exposureNs) {
                updateSettings(evenLocked = true) { it.copy(iso = goal.iso, exposureTimeNs = goal.exposureNs) }
            }
        }
        if (progress == null) {
            autoBeforeRun?.let { (iso, shutter) ->
                autoBeforeRun = null
                updateSettings { it.copy(autoIso = iso, autoShutter = shutter) }
            }
        }
    }

    /** A file arrives in several steps, so this waits for them to finish before looking. */
    private fun refreshShots() {
        shotsJob?.cancel()
        shotsJob = viewModelScope.launch {
            delay(250)
            val application = getApplication<Application>()
            val shots = withContext(Dispatchers.IO) { PhotoLibrary.shots(application) }
            _state.update {
                it.copy(shots = shots, reviewOpen = it.reviewOpen && shots.isNotEmpty())
            }
        }
    }

    fun openReview() {
        if (_state.value.shots.isNotEmpty()) _state.update { it.copy(reviewOpen = true) }
    }

    fun closeReview() = _state.update { it.copy(reviewOpen = false) }

    fun deleteShot(shot: ReviewShot) {
        viewModelScope.launch {
            val application = getApplication<Application>()
            val gone = withContext(Dispatchers.IO) { PhotoLibrary.delete(application, shot) }
            if (gone < shot.rows.size) onStatus("Could not delete all of ${shot.baseName}")
            refreshShots()
        }
    }

    /** Focus is manual here, so turning this on takes one look at whatever is in the middle. */
    fun toggleQrScan() {
        val on = !_state.value.qrScan
        qrTracker.reset()
        _state.update { it.copy(qrScan = on, qrCode = null) }
        if (on) {
            controller.rackFocusAt(0.5f, 0.5f)
            onStatus("Point at a QR code. Tap it if it stays soft")
        }
    }

    fun onQrReading(text: String?) {
        val news = qrTracker.offer(text, SystemClock.uptimeMillis()) ?: return
        _state.update { it.copy(qrCode = news) }
    }

    fun dismissQrCode() = _state.update { it.copy(qrCode = null) }

    private fun cancelTimer() {
        timerJob?.cancel()
        timerJob = null
        _state.update { it.copy(countdown = null) }
    }

    override fun onFocusRacked(diopters: Float) {
        updateSettings { it.copy(focusDiopters = diopters) }
    }

    override fun onSubject(subject: Subject?) {
        _state.update { if (it.subject === subject) it else it.copy(subject = subject) }
    }

    /**
     * Hand focus to the subject's eye, or take it back.
     *
     * This is the one thing in the app that keeps moving by itself, which is why it is a switch
     * rather than a mode the camera can fall into: while it is on the lens follows the face, and
     * when it goes off the distance it had found is kept, so turning it off holds the focus it
     * was on rather than jumping back to where the slider was.
     */
    fun toggleEyeFocus() {
        if (_state.value.settings.eyeFocus) holdFocus() else setFocusAuto()
    }

    fun capture() = controller.capture()

    /**
     * Collect what this device reports about its cameras. Probing every id takes a moment, so it
     * happens off the main thread and the sheet fills in when it is ready.
     */
    fun openDiagnostics() {
        _state.update { it.copy(diagnostics = "Collecting…") }
        viewModelScope.launch {
            val text = withContext(Dispatchers.Default) { buildDiagnostics() }
            _state.update { if (it.diagnostics != null) it.copy(diagnostics = text) else it }
        }
    }

    fun closeDiagnostics() {
        _state.update { it.copy(diagnostics = null) }
    }

    /** Copying closes the sheet, so there is visible proof the button did something. */
    fun copiedDiagnostics() {
        closeDiagnostics()
        onStatus("Report copied to clipboard")
    }

    private fun buildDiagnostics(): String {
        val current = _state.value
        val application = getApplication<Application>()
        val manager = application.getSystemService(CameraManager::class.java)
        val openState = buildString {
            val lens = current.selectedLens
            if (lens == null) {
                appendLine("OPEN: none")
            } else {
                appendLine("OPEN: id ${lens.id} (${lens.facingLabel} ${lens.zoomLabel}, ${lens.origin})")
                appendLine("  ${current.streamSummary}")
                appendLine(
                    "  raw=${current.capabilities.supportsRaw}" +
                        " sensor=${current.capabilities.supportsManualSensor}" +
                        " focus=${current.capabilities.supportsManualFocus}" +
                        " wb=${current.capabilities.supportsManualWhiteBalance}"
                )
            }
            appendLine("OFFERED: ${current.lenses.size} lenses - " +
                current.lenses.joinToString(", ") { "${it.id}:${it.facingLabel}" })
            val flagged = current.lenses.filter { it.warning != null }
            if (flagged.isNotEmpty()) {
                appendLine("FLAGGED:")
                flagged.forEach { appendLine("  id ${it.id}: ${it.warning}") }
            }
            if (current.troubled.isNotEmpty()) {
                appendLine("WENT WRONG HERE: ${current.troubled.sorted().joinToString(", ")}")
            }
            current.error?.let { appendLine("LAST ERROR: $it") }
        }
        return Diagnostics.report(application, manager, openState.trimEnd())
    }

    /**
     * Whether a run is going that has fixed everything it was started with. A video is not one:
     * its exposure and focus may be changed while it records.
     */
    private val runLocked: Boolean
        get() = _state.value.sequence?.let { !it.mode.video } == true

    /**
     * @param evenLocked for what is not a choice of whoever is holding the phone: which way up it
     *   is, and the values a run chose for itself, which the screen should show.
     */
    private fun updateSettings(evenLocked: Boolean = false, transform: (CaptureSettings) -> CaptureSettings) {
        if (runLocked && !evenLocked) {
            onStatus("Locked until the run ends")
            return
        }
        val updated = transform(_state.value.settings)
        _state.update { it.copy(settings = updated) }
        controller.updateSettings(updated)
    }

    // endregion

    // region controller callbacks

    override fun onLensOpened(
        lens: Lens,
        capabilities: LensCapabilities,
        previewSize: Size,
        streams: String,
    ) {
        // A point followed on one lens is somewhere else, or nowhere, on the next.
        val settings = clampToCapabilities(_state.value.settings, capabilities).copy(focusTrack = false)
        _state.update {
            it.copy(
                focusPoint = null,
                capabilities = capabilities,
                settings = settings,
                streamSummary = streams,
                previewWidth = previewSize.width,
                previewHeight = previewSize.height,
                liveIso = null,
                liveExposureNs = null,
                liveFocusDiopters = null,
                liveAperture = null,
                error = null,
            )
        }
        controller.updateSettings(settings)
        // The lens picks its own preview size, so the simulation only learns the real one here.
        film?.resize(previewSize.width, previewSize.height)
    }

    override fun onLiveValues(
        iso: Int?,
        exposureTimeNs: Long?,
        focusDiopters: Float?,
        aperture: Float?,
    ) {
        // A key the camera omits for one frame must not blank the readout: keep the last value
        // it actually reported.
        _state.update {
            it.copy(
                liveIso = iso ?: it.liveIso,
                liveExposureNs = exposureTimeNs ?: it.liveExposureNs,
                liveFocusDiopters = focusDiopters ?: it.liveFocusDiopters,
                liveAperture = aperture ?: it.liveAperture,
            )
        }
    }

    override fun onCaptureBusy(busy: Boolean) {
        _state.update { it.copy(busy = busy) }
    }

    override fun onStatus(message: String) {
        _state.update { it.copy(status = message, error = null) }
        statusJob?.cancel()
        statusJob = viewModelScope.launch {
            delay(2_500)
            _state.update { if (it.status == message) it.copy(status = null) else it }
        }
    }

    override fun onError(message: String) = showError(message)

    private fun showError(message: String) {
        // A camera the system hides can refuse to open. Forget what we thought was open so
        // picking the same lens again actually retries instead of doing nothing.
        openedLensId = null
        _state.update { it.copy(error = message, busy = false, troubled = memory.troubled()) }
        statusJob?.cancel()
        statusJob = viewModelScope.launch {
            delay(4_000)
            _state.update { if (it.error == message) it.copy(error = null) else it }
        }
    }

    // endregion

    /** A lens the app switches to may not reach as far, as fast or as high as the last one. */
    private fun clampToCapabilities(
        settings: CaptureSettings,
        capabilities: LensCapabilities,
    ): CaptureSettings {
        val allowed = formatChoices(
            _state.value.saveJpeg,
            _state.value.saveHeic,
            _state.value.saveRaw,
            capabilities,
        )
        val format = if (settings.format in allowed) settings.format else allowed.first()
        // A light the last lens offered may not be one this lens has.
        val presets = capabilities.whiteBalancePresets
        val whiteBalance = when {
            settings.whiteBalance == WhiteBalance.CUSTOM &&
                capabilities.supportsManualWhiteBalance -> settings.whiteBalance
            settings.whiteBalance == WhiteBalance.AUTO &&
                capabilities.supportsAutoWhiteBalance -> settings.whiteBalance
            settings.whiteBalance in presets -> settings.whiteBalance
            else -> presets.firstOrNull() ?: WhiteBalance.DAYLIGHT
        }
        return settings.copy(
            eyeFocus = settings.eyeFocus && capabilities.hasAutoFocus,
            autoIso = settings.autoIso && capabilities.supportsManualIso,
            autoShutter = settings.autoShutter && capabilities.supportsManualShutter,
            torch = settings.torch && capabilities.hasFlash,
            // Asked for again on every lens: one that takes no curve must not forget the choice.
            toneProfile = if (capabilities.supportsToneCurve) appSettings.toneProfile
            else ToneProfile.STANDARD,
            iso = capabilities.isoRange?.clamp(settings.iso) ?: settings.iso,
            exposureTimeNs = capabilities.exposureTimeRange?.clamp(settings.exposureTimeNs)
                ?: settings.exposureTimeNs,
            focusDiopters = settings.focusDiopters.coerceIn(0f, capabilities.minFocusDistance),
            whiteBalance = whiteBalance,
            format = format,
        )
    }
}
