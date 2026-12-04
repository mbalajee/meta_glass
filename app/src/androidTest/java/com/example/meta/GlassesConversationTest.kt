package com.example.meta

import android.Manifest
import android.graphics.Bitmap
import android.media.MediaExtractor
import android.net.Uri
import android.os.Build
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.meta.wearable.dat.mockdevice.MockDeviceKit
import com.meta.wearable.dat.mockdevice.api.GlassesModel
import com.meta.wearable.dat.mockdevice.api.MockDeviceKitConfig
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class GlassesConversationTest {
    @Test
    fun glassesSpeechDrivesCaptureAndSavesMediaInTheConversation() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as GlassesApplication
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            instrumentation.uiAutomation.grantRuntimePermission(app.packageName, Manifest.permission.BLUETOOTH_CONNECT)
        }
        val mock = MockDeviceKit.getInstance(app)
        mock.enable(
            MockDeviceKitConfig(
                initiallyRegistered = true,
                initialPermissionsGranted = true,
                isDevMode = false,
            ),
        )
        val glasses = mock.pairGlasses(GlassesModel.RAYBAN_META).getOrThrow()
        val photoFile = File.createTempFile("mock-photo", ".png", app.cacheDir)
        val videoFile = File.createTempFile("mock-video", ".mp4", app.cacheDir)
        try {
            Bitmap.createBitmap(24, 18, Bitmap.Config.ARGB_8888).apply {
                eraseColor(0xff246e93.toInt())
                photoFile.outputStream().use { compress(Bitmap.CompressFormat.PNG, 100, it) }
                recycle()
            }
            instrumentation.context.assets.open("glasses-feed.mp4").use { input ->
                videoFile.outputStream().use { input.copyTo(it) }
            }
            glasses.services.camera.setCapturedImage(Uri.fromFile(photoFile))
            glasses.services.camera.setCameraFeed(Uri.fromFile(videoFile))
            glasses.powerOn()
            glasses.unfold()
            glasses.don()
            glasses.services.setDATAppUpdateRequirementEnabled(false)

            val controller = app.glasses
            val startedAt = System.currentTimeMillis()
            ActivityScenario.launch(MainActivity::class.java).use {
                suspend fun waitForListening() {
                    val ready = withTimeoutOrNull(25_000) {
                        while (!controller.state.value.listening || controller.state.value.busy ||
                            !glasses.services.speech.isListening
                        ) {
                            delay(50)
                        }
                        true
                    }
                    check(ready == true) { "Listening failed: ${controller.state.value}" }
                }

                suspend fun awaitEntry(match: (ConversationEntry) -> Boolean): ConversationEntry =
                    withTimeout(25_000) {
                        controller.timeline.first { rows -> rows.any { it.time >= startedAt && match(it) } }
                            .first { it.time >= startedAt && match(it) }
                    }

                val voiceLaunch = glasses.services.voiceInvocation
                withTimeout(10_000) {
                    while (!voiceLaunch.hasConnectedApps) delay(50)
                }
                voiceLaunch.simulateLaunchAppAction()
                awaitEntry { it.direction == Direction.GLASSES_TO_APP && it.text == "Open app" }
                awaitEntry { it.direction == Direction.APP_TO_GLASSES && it.text == "App launch acknowledged" }

                waitForListening()
                val speech = glasses.services.speech
                speech.simulateTranscription("Don’t take a picture.", isFinal = true)
                awaitEntry { it.type == EntryType.TRANSCRIPT && it.text == "Don’t take a picture." }
                waitForListening()

                speech.simulateTranscription("Take a picture.", isFinal = true)
                val photo = awaitEntry { it.type == EntryType.PHOTO }
                assertTrue(checkNotNull(photo.media).length() > 0)
                assertEquals(Direction.GLASSES_TO_APP, photo.direction)
                awaitEntry { it.type == EntryType.COMMAND && it.direction == Direction.APP_TO_GLASSES && it.text == "Capture photo" }

                waitForListening()
                speech.simulateTranscription("Start recording.", isFinal = true)
                withTimeout(25_000) { controller.state.first { it.recording } }
                waitForListening()
                speech.simulateTranscription("Stop recording.", isFinal = true)
                val recorded = awaitEntry { it.type == EntryType.VIDEO }
                val extractor = MediaExtractor()
                try {
                    extractor.setDataSource(checkNotNull(recorded.media).path)
                    assertTrue(extractor.trackCount > 0)
                    extractor.selectTrack(0)
                    assertTrue(extractor.sampleSize > 0)
                } finally {
                    extractor.release()
                }
            }
        } finally {
            mock.unpairDevice(glasses)
            mock.disable()
            photoFile.delete()
            videoFile.delete()
        }
    }
}
