package com.example.meta

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import com.meta.wearable.dat.camera.Camera
import com.meta.wearable.dat.camera.addCamera
import com.meta.wearable.dat.camera.removeCamera
import com.meta.wearable.dat.camera.types.PhotoData
import com.meta.wearable.dat.camera.types.StreamConfiguration
import com.meta.wearable.dat.camera.types.StreamState
import com.meta.wearable.dat.camera.types.VideoQuality
import com.meta.wearable.dat.core.Wearables
import com.meta.wearable.dat.core.registration.RegistrationRequest
import com.meta.wearable.dat.core.selectors.AutoDeviceSelector
import com.meta.wearable.dat.core.session.DeviceSession
import com.meta.wearable.dat.core.session.DeviceSessionState
import com.meta.wearable.dat.core.types.DatError
import com.meta.wearable.dat.core.types.DatResult
import com.meta.wearable.dat.core.types.Device
import com.meta.wearable.dat.core.types.DeviceCompatibility
import com.meta.wearable.dat.core.types.DeviceSessionError
import com.meta.wearable.dat.core.types.LinkState
import com.meta.wearable.dat.core.types.Permission
import com.meta.wearable.dat.core.types.PermissionStatus
import com.meta.wearable.dat.core.types.RegistrationState
import com.meta.wearable.dat.core.types.WearablesError
import com.meta.wearable.dat.core.voiceinvocations.VoiceInvocationsStream
import com.meta.wearable.dat.core.voiceinvocations.isVoiceInvocationsIntent
import com.meta.wearable.dat.core.voiceinvocations.startVoiceInvocationsStream
import com.meta.wearable.dat.core.voiceinvocations.types.actions.LaunchApp
import com.meta.wearable.dat.speech.Speech
import com.meta.wearable.dat.speech.addSpeech
import com.meta.wearable.dat.speech.types.SpeechState
import java.io.File
import java.nio.channels.Channels
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

class GlassesApplication : Application() {
    internal val glasses by lazy { GlassesController(this) }
}

internal data class GlassesState(
    val initialized: Boolean = false,
    val registered: Boolean = false,
    val registering: Boolean = false,
    val microphone: Boolean = false,
    val camera: Boolean = false,
    val connected: Boolean = false,
    val firmwareUpdateRequired: Boolean = false,
    val listening: Boolean = false,
    val handsFree: Boolean = true,
    val recording: Boolean = false,
    val busy: Boolean = false,
    val weatherPermissionPending: Boolean = false,
    val partial: String = "",
    val error: String? = null,
)

internal class GlassesController(private val application: Application) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val store = ConversationStore(application)
    private val weather = WeatherClient(application)
    private val spokenReply = lazy { SpokenReply(application) }
    private val speaker by spokenReply
    private val stateFlow = MutableStateFlow(GlassesState())
    val state = stateFlow.asStateFlow()
    val timeline = store.timeline

    private var foreground = false
    private var operation: Job? = null
    private var session: DeviceSession? = null
    private var sessionJob: Job? = null
    private var speech: Speech? = null
    private var speechJob: Job? = null
    private var listenIdle: Job? = null
    private var camera: Camera? = null
    private var recording: Recording? = null
    private var invocationStream: VoiceInvocationsStream? = null
    private var invocationJob: Job? = null
    private var lastLaunch: Pair<Boolean, Long>? = null
    private var registrationRequest: RegistrationRequest? = null
    private var weatherPermissionOutcome: Boolean? = null
    val externalRegistration = MutableStateFlow(false)

    init {
        scope.launch {
            try {
                store.load()
            } catch (error: Exception) {
                report("Couldn’t open the conversation history.", error)
            }
        }
    }

    fun initialize() {
        if (state.value.initialized) return
        val result = Wearables.initialize(application)
        if (result.isFailure && result.errorOrNull() != WearablesError.ALREADY_INITIALIZED) {
            report("Meta SDK: ${result.errorOrNull()?.description.orEmpty()}")
            return
        }

        stateFlow.update { it.copy(initialized = true, error = null) }
        scope.launch {
            Wearables.registrationState.collect { registration ->
                val registered = registration == RegistrationState.REGISTERED
                stateFlow.update {
                    it.copy(
                        registered = registered,
                        registering = registration == RegistrationState.REGISTERING,
                        microphone = registered && it.microphone,
                        camera = registered && it.camera,
                    )
                }
                if (registered) {
                    ensureVoiceInvocations()
                    if (foreground) refreshPermissions()
                } else {
                    invocationJob?.cancel()
                    invocationStream?.close()
                    invocationJob = null
                    invocationStream = null
                    if (operation == null) closeSession()
                }
            }
        }
        scope.launch {
            Wearables.registrationErrorStream.collect { error ->
                report("Couldn’t connect the app. ${error.description}")
            }
        }
        scope.launch {
            Wearables.devices.collectLatest { ids ->
                val devices = ids.mapNotNull { Wearables.devicesMetadata[it] }
                if (devices.isEmpty()) {
                    updateFirmwareStatus(emptyList())
                } else {
                    combine(devices) { it.toList() }.collect(::updateFirmwareStatus)
                }
            }
        }
    }

    fun connect(activity: Activity) {
        initialize()
        if (state.value.initialized) {
            try {
                Wearables.startRegistration(activity)
            } catch (error: Exception) {
                report("Open the Meta AI app and pair your glasses, then try again.", error)
            }
        }
    }

    fun openFirmwareUpdate(activity: Activity) {
        Wearables.openFirmwareUpdate(activity).onFailure { error, _ ->
            report("Couldn’t open glasses updates in Meta AI. ${error.description}")
        }
    }

    private fun updateFirmwareStatus(devices: List<Device>) {
        val connected = devices.filter { it.linkState == LinkState.CONNECTED }
        val hasCompatibleDevice = connected.any { it.compatibility == DeviceCompatibility.COMPATIBLE }
        val requiresUpdate = !hasCompatibleDevice &&
            connected.any { it.compatibility == DeviceCompatibility.DEVICE_UPDATE_REQUIRED }
        val previouslyRequired = state.value.firmwareUpdateRequired
        stateFlow.update { it.copy(firmwareUpdateRequired = requiresUpdate) }
        if (previouslyRequired && hasCompatibleDevice) reconcileListening()
    }

    fun handleIntent(intent: Intent) {
        if (isVoiceInvocationsIntent(intent)) {
            noteVoiceLaunch(fromIntent = true)
            return
        }
        if (intent.data?.scheme != "glassconversation" || !state.value.initialized) return
        Wearables.handleIntent(intent, onRegistrationRequest = { request ->
            registrationRequest = request
            externalRegistration.value = true
        }).onFailure { error, _ ->
            report("Couldn’t finish the Meta registration request. ${error.description}")
        }
    }

    fun answerRegistration(activity: Activity, accept: Boolean) {
        val request = registrationRequest ?: return
        registrationRequest = null
        externalRegistration.value = false
        scope.launch {
            if (accept) {
                request.continueRegistration(activity).onFailure { error, _ ->
                    report("Couldn’t register with Meta. ${error.description}")
                }
            } else {
                request.cancelRegistration()
            }
        }
    }

    fun foreground(visible: Boolean) {
        foreground = visible
        if (visible) {
            continueWeatherRequest()
            if (state.value.registered) scope.launch { refreshPermissions() }
        } else {
            cancelIdleTimer()
            speech?.stop()
            if (spokenReply.isInitialized()) speaker.stop()
            stateFlow.update { it.copy(listening = false, partial = "") }
            scope.launch {
                operation?.join()
                if (!foreground) closeSession()
            }
        }
    }

    fun permissionResult(permission: Permission, result: DatResult<PermissionStatus, *>) {
        val granted = result.getOrNull() == PermissionStatus.Granted
        stateFlow.update {
            when (permission) {
                Permission.MICROPHONE -> it.copy(microphone = granted)
                Permission.CAMERA -> it.copy(camera = granted)
            }
        }
        if (granted) {
            clearError()
            if (permission == Permission.MICROPHONE) setHandsFree(true)
        } else {
            report(result.errorOrNull()?.description ?: "Access was not granted in Meta AI.")
        }
    }

    fun clearError() {
        stateFlow.update { it.copy(error = null) }
    }

    fun report(message: String, error: Throwable? = null) {
        if (error != null) Log.w("GlassesConversation", message, error)
        stateFlow.update { it.copy(error = message) }
    }

    fun setHandsFree(enabled: Boolean) {
        stateFlow.update { it.copy(handsFree = enabled, partial = "") }
        if (enabled) {
            reconcileListening()
        } else {
            cancelIdleTimer()
            speech?.stop()
            stateFlow.update { it.copy(listening = false) }
        }
    }

    fun command(command: VoiceCommand) = perform(command, transcript = null)

    fun weatherLocationPermissionResult(granted: Boolean) {
        if (!state.value.weatherPermissionPending) return
        weatherPermissionOutcome = granted
        continueWeatherRequest()
    }

    private fun continueWeatherRequest() {
        if (!foreground) return
        val granted = weatherPermissionOutcome ?: return
        weatherPermissionOutcome = null
        scope.launch {
            operation?.join()
            stateFlow.update { it.copy(weatherPermissionPending = false) }
            if (granted) {
                command(VoiceCommand.WEATHER)
            } else {
                runOperation("Couldn’t get the weather") {
                    reply("Allow location access to get your local weather.")
                }
            }
        }
    }

    private suspend fun refreshPermissions() {
        val cameraGranted = permissionGranted(Permission.CAMERA)
        val micGranted = permissionGranted(Permission.MICROPHONE)
        if (!state.value.registered) return
        stateFlow.update { it.copy(camera = cameraGranted, microphone = micGranted) }
        reconcileListening()
    }

    private suspend fun permissionGranted(permission: Permission): Boolean =
        Wearables.checkPermissionStatus(permission).getOrNull() == PermissionStatus.Granted

    private fun ensureVoiceInvocations() {
        if (invocationStream != null || Wearables.isDevMode) return
        val invocation = Wearables.startVoiceInvocationsStream(AutoDeviceSelector())
        invocationStream = invocation
        invocationJob = scope.launch {
            coroutineScope {
                launch {
                    invocation.errors.collect { error -> Log.i("GlassesConversation", "Voice launch: $error") }
                }
                invocation.invocations.collect { action ->
                    if (action is LaunchApp) {
                        val acknowledged = action.responseHandle.sendSuccess(actionOutput = null)
                        noteVoiceLaunch(fromIntent = false)
                        log(
                            Direction.APP_TO_GLASSES, EntryType.REPLY,
                            if (acknowledged) "App launch acknowledged" else "Launch acknowledgement could not be delivered",
                        )
                    }
                }
            }
        }
    }

    private fun noteVoiceLaunch(fromIntent: Boolean) {
        val now = SystemClock.elapsedRealtime()
        val previous = lastLaunch
        if (previous?.first != fromIntent && previous != null && now - previous.second < 2_000) {
            lastLaunch = null
        } else {
            lastLaunch = fromIntent to now
            scope.launch { log(Direction.GLASSES_TO_APP, EntryType.COMMAND, "Open app") }
        }
        setHandsFree(true)
    }

    private suspend fun requireSession(): DeviceSession {
        session?.takeIf { it.state.value == DeviceSessionState.STARTED }?.let { return it }
        check(state.value.registered) { "Connect the app in Meta AI first." }
        closeSession()
        val result = Wearables.createSession(AutoDeviceSelector())
        if (result.errorOrNull() == DeviceSessionError.NO_ELIGIBLE_DEVICE) {
            updateFirmwareStatus(Wearables.devices.value.mapNotNull { Wearables.devicesMetadata[it]?.value })
            check(!state.value.firmwareUpdateRequired) { "Update your glasses in Meta AI." }
        }
        val current = result.value("Couldn’t connect to the glasses")
        session = current
        sessionJob = scope.launch {
            coroutineScope {
                launch {
                    current.errors.collect { error ->
                        report("Glasses connection: ${error.description}")
                    }
                }
                current.state.collect { sdkState ->
                    if (session !== current) return@collect
                    stateFlow.update { it.copy(connected = sdkState == DeviceSessionState.STARTED) }
                    if (sdkState == DeviceSessionState.STOPPED && operation == null) {
                        launch { closeSession() }
                    }
                }
            }
        }

        current.start()
        val terminal = withTimeoutOrNull(15_000) {
            current.state.first { it == DeviceSessionState.STARTED || it == DeviceSessionState.STOPPED }
        }
        if (terminal != DeviceSessionState.STARTED) {
            closeSession()
            error("Glasses are unavailable. Check that they’re on, unfolded and in range.")
        }
        return current
    }

    private fun reconcileListening() {
        val current = state.value
        if (!foreground || !current.registered || !current.microphone || !current.handsFree ||
            current.firmwareUpdateRequired || current.weatherPermissionPending ||
            operation != null || speech?.state?.value == SpeechState.STARTED ||
            speech?.state?.value == SpeechState.STARTING ||
            speech?.state?.value == SpeechState.STOPPING
        ) return
        runOperation("Couldn’t start listening", resumeSpeech = false) {
            try {
                val active = speech ?: attachSpeech(requireSession())
                if (!foreground || !state.value.handsFree) return@runOperation
                log(Direction.APP_TO_GLASSES, EntryType.COMMAND, "Start listening")
                active.start().value("Couldn’t start speech recognition")
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                if (!state.value.firmwareUpdateRequired) setHandsFree(false)
                throw error
            }
        }
    }

    private fun attachSpeech(current: DeviceSession): Speech {
        val active = current.addSpeech().value("Couldn’t enable glasses speech recognition")
        speech = active
        speechJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            coroutineScope {
                launch(start = CoroutineStart.UNDISPATCHED) {
                    active.transcriptions.collect { result ->
                        if (result == null || !foreground || !state.value.handsFree || operation != null) {
                            return@collect
                        }
                        val text = result.text.trim()
                        if (text.isEmpty()) return@collect
                        scheduleIdleTimer(reset = true)
                        if (result.isFinal) {
                            stateFlow.update { it.copy(partial = "") }
                            perform(VoiceCommand.fromTranscript(text), text)
                        } else {
                            stateFlow.update { it.copy(partial = text) }
                        }
                    }
                }
                launch {
                    active.errors.collect { error ->
                        if (error != null && speech === active && foreground && state.value.handsFree) {
                            report("Glasses speech: ${error.description}")
                            setHandsFree(false)
                        }
                    }
                }
                active.state.collect { sdkState ->
                    if (speech !== active) return@collect
                    stateFlow.update {
                        it.copy(
                            listening = sdkState == SpeechState.STARTED && foreground && it.handsFree,
                            partial = if (sdkState == SpeechState.STARTED) it.partial else "",
                        )
                    }
                    if (sdkState == SpeechState.STARTED) scheduleIdleTimer()
                    if (sdkState == SpeechState.STOPPED && operation == null) {
                        delay(350)
                        reconcileListening()
                    }
                }
            }
        }
        return active
    }

    private fun scheduleIdleTimer(reset: Boolean = false) {
        if (reset) cancelIdleTimer()
        if (recording != null || listenIdle != null) return
        listenIdle = scope.launch {
            delay(90_000)
            listenIdle = null
            setHandsFree(false)
            log(Direction.APP_TO_GLASSES, EntryType.COMMAND, "Stop listening")
            log(Direction.APP, EntryType.STATUS, "Listening ended after inactivity.")
        }
    }

    private fun cancelIdleTimer() {
        listenIdle?.cancel()
        listenIdle = null
    }

    private suspend fun pauseSpeech() {
        val active = speech ?: return
        if (active.state.value == SpeechState.STOPPED) return
        active.stop()
        stateFlow.update { it.copy(listening = false, partial = "") }
        log(Direction.APP_TO_GLASSES, EntryType.COMMAND, "Pause listening")
        withTimeoutOrNull(2_000) { active.state.first { it == SpeechState.STOPPED } }
    }

    private fun perform(command: VoiceCommand?, transcript: String?) {
        if (state.value.weatherPermissionPending) return
        runOperation("Couldn’t complete the command") {
            if (transcript != null) {
                log(
                    Direction.GLASSES_TO_APP,
                    if (command == null) EntryType.TRANSCRIPT else EntryType.COMMAND,
                    transcript,
                )
            }
            if (command == null) return@runOperation
            pauseSpeech()
            when (command) {
                VoiceCommand.PHOTO -> {
                    log(Direction.APP_TO_GLASSES, EntryType.COMMAND, "Capture photo")
                    capturePhoto()
                    reply("Photo saved", speak = recording == null)
                }
                VoiceCommand.START_VIDEO -> {
                    log(Direction.APP_TO_GLASSES, EntryType.COMMAND, "Start camera recording")
                    startRecording()
                    log(Direction.APP, EntryType.STATUS, "Recording started")
                }
                VoiceCommand.STOP_VIDEO -> {
                    log(Direction.APP_TO_GLASSES, EntryType.COMMAND, "Stop camera recording")
                    finishRecording()
                    reply("Video saved")
                }
                VoiceCommand.WEATHER -> answerWeather()
                VoiceCommand.STOP_LISTENING -> {
                    log(Direction.APP_TO_GLASSES, EntryType.COMMAND, "Stop listening")
                    setHandsFree(false)
                    reply("Listening stopped")
                }
            }
        }
    }

    private suspend fun answerWeather() {
        if (!foreground) return
        if (!weather.hasLocationPermission()) {
            stateFlow.update { it.copy(weatherPermissionPending = true) }
            return
        }
        try {
            reply(weather.getLocalWeather().spokenText(), type = EntryType.WEATHER)
        } catch (error: WeatherUnavailable) {
            reply(error.message ?: "I couldn’t get the weather. Try again in a moment.")
        }
    }

    private suspend fun attachCamera(compressed: Boolean): Camera {
        check(state.value.camera) { "Allow glasses camera access first." }
        val current = requireSession()
        return current.addCamera(
            StreamConfiguration(
                videoQuality = VideoQuality.HIGH, frameRate = 24, compressVideo = compressed,
            ),
        ).value("Couldn’t open the glasses camera").also { camera = it }
    }

    private suspend fun awaitCamera(active: Camera) {
        val ready = withTimeoutOrNull(15_000) {
            active.stream.state.first { it == StreamState.STREAMING || it == StreamState.CLOSED }
        }
        check(ready == StreamState.STREAMING) { "The glasses camera did not start streaming." }
    }

    private suspend fun capturePhoto() {
        val ownsCamera = recording == null
        try {
            val active = camera ?: attachCamera(compressed = false).also {
                it.stream.start().value("Couldn’t start the glasses camera")
            }
            awaitCamera(active)
            val data = withTimeoutOrNull(15_000) {
                active.stream.capturePhoto().value("The glasses couldn’t take a photo")
            } ?: error("The glasses didn’t return a photo.")
            val file = withContext(Dispatchers.IO) {
                val target = store.newMedia(if (data is PhotoData.HEIC) "heic" else "jpg")
                try {
                    target.outputStream().use { output ->
                        when (data) {
                            is PhotoData.Bitmap -> check(data.bitmap.compress(Bitmap.CompressFormat.JPEG, 94, output))
                            is PhotoData.HEIC -> {
                                val buffer = data.data.duplicate()
                                val channel = Channels.newChannel(output)
                                while (buffer.hasRemaining()) channel.write(buffer)
                            }
                        }
                    }
                    target
                } catch (error: Exception) {
                    target.delete()
                    throw error
                }
            }
            try {
                store.append(Direction.GLASSES_TO_APP, EntryType.PHOTO, "Photo", file)
            } catch (error: Exception) {
                file.delete()
                throw error
            }
        } finally {
            if (ownsCamera) closeCamera()
        }
    }

    private data class Recording(val file: File, val writer: HevcRecording, val collector: Job)

    private suspend fun startRecording() {
        check(recording == null) { "A video is already recording." }
        val file = withContext(Dispatchers.IO) { store.newMedia("mp4") }
        val active = attachCamera(compressed = true)
        val writer = HevcRecording(file)
        val collector = scope.launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
            try {
                active.stream.videoStream.collect(writer::consume)
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                if (!writer.firstFrame.completeExceptionally(error)) {
                    scope.launch {
                        runOperation("Video recording stopped") { finishRecording(interrupted = true) }
                    }
                }
            }
        }

        recording = Recording(file, writer, collector)
        try {
            active.stream.start().value("Couldn’t start recording")
            awaitCamera(active)
            val frameReady = withTimeoutOrNull(10_000) { writer.firstFrame.await() }
            check(frameReady != null) { "The glasses didn’t send a playable video frame." }
            cancelIdleTimer()
            stateFlow.update { it.copy(recording = true) }
            scope.launch {
                active.stream.state.first { it == StreamState.STOPPED || it == StreamState.CLOSED }
                if (recording?.writer === writer) {
                    operation?.join()
                    if (recording?.writer === writer) {
                        runOperation("Video recording stopped") { finishRecording(interrupted = true) }
                    }
                }
            }
        } catch (error: Exception) {
            discardRecording()
            throw error
        }
    }

    private suspend fun finishRecording(interrupted: Boolean = false) {
        val current = checkNotNull(recording) { "There’s no recording in progress." }
        recording = null
        stateFlow.update { it.copy(recording = false) }
        try {
            current.collector.cancelAndJoin()
            withContext(Dispatchers.IO) { current.writer.finish() }
            store.append(
                Direction.GLASSES_TO_APP, EntryType.VIDEO,
                if (interrupted) "Video · recording ended" else "Video", current.file,
            )
        } catch (error: Exception) {
            current.file.delete()
            throw error
        } finally {
            closeCamera()
        }
    }

    private suspend fun discardRecording() {
        val failed = recording
        recording = null
        stateFlow.update { it.copy(recording = false) }
        if (failed != null) {
            failed.collector.cancelAndJoin()
            withContext(Dispatchers.IO) {
                runCatching { failed.writer.finish() }
                failed.file.delete()
            }
        }
        closeCamera()
    }

    private fun closeCamera() {
        val attached = camera ?: return
        camera = null
        attached.stop()
        session?.removeCamera()
    }

    private suspend fun closeSession() {
        cancelIdleTimer()
        if (recording != null) {
            try {
                finishRecording(interrupted = true)
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                report("Couldn’t save the interrupted video.", error)
            }
        }
        speechJob?.cancel()
        speechJob = null
        speech?.stop()
        speech = null
        closeCamera()
        sessionJob?.cancel()
        sessionJob = null
        val previous = session
        session = null
        previous?.stop()
        stateFlow.update { it.copy(connected = false, listening = false, partial = "") }
    }

    private suspend fun reply(text: String, speak: Boolean = true, type: EntryType = EntryType.REPLY) {
        if (foreground && speak) {
            log(Direction.APP_TO_GLASSES, type, text)
            speaker.say(text)
        } else {
            log(Direction.APP, type, text)
        }
    }

    private suspend fun log(direction: Direction, type: EntryType, text: String) {
        try {
            store.append(direction, type, text)
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            report("Couldn’t save a conversation entry.", error)
        }
    }

    private fun runOperation(message: String, resumeSpeech: Boolean = true, action: suspend () -> Unit) {
        if (operation != null) return
        val work = scope.launch(start = CoroutineStart.LAZY) {
            stateFlow.update { it.copy(busy = true, error = null) }
            try {
                action()
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                val detail = error.message?.takeIf(String::isNotBlank)
                val status = if (detail == null) message else "$message. $detail"
                report(status, error)
                log(Direction.APP, EntryType.STATUS, status)
            } finally {
                operation = null
                stateFlow.update { it.copy(busy = false) }
                if (resumeSpeech) reconcileListening()
            }
        }
        operation = work
        work.start()
    }
}

private fun <T, E : DatError> DatResult<T, E>.value(action: String): T =
    fold({ it }, { error, cause -> throw IllegalStateException("$action. ${error.description}", cause) })
