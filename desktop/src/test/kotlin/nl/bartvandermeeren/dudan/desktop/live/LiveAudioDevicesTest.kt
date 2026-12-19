package nl.bartvandermeeren.dudan.desktop.live

import java.io.File
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.LineUnavailableException
import javax.sound.sampled.TargetDataLine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import nl.bartvandermeeren.dudan.desktop.DesktopSettings
import nl.bartvandermeeren.dudan.desktop.FakeLiveHelper
import okhttp3.OkHttpClient
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class LiveAudioDevicesTest {

    private fun pcm16Le(vararg samples: Int): ByteArray {
        val out = ByteArray(samples.size * 2)
        for (i in samples.indices) {
            val s = samples[i].coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            out[i * 2] = (s and 0xFF).toByte()
            out[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
        }
        return out
    }

    @Test
    fun effectiveDeviceNameHonorsEnvOverrideOverSetting() {
        assertEquals(
            "Line 1 (Virtual Audio Cable)",
            LiveAudioDevices.effectiveDeviceName(
                preferredDevice = "Microfoon (2- USB Audio CODEC )",
                envOverride = "  Line 1 (Virtual Audio Cable)  ",
            ),
        )
        assertEquals(
            "Microfoon (2- USB Audio CODEC )",
            LiveAudioDevices.effectiveDeviceName(
                preferredDevice = "  Microfoon (2- USB Audio CODEC )  ",
                envOverride = "   ",
            ),
        )
        assertEquals(
            "",
            LiveAudioDevices.effectiveDeviceName(
                preferredDevice = " ",
                envOverride = null,
            ),
        )
    }

    @Test
    fun filterDisplayDeviceNamesExcludesPrimaryWrappersPortMixersAndDuplicates() {
        assertTrue(LiveAudioDevices.isPortMixer("Port Line 1 (Virtual Audio Cable)", "Port Mixer"))
        assertTrue(LiveAudioDevices.isPortMixer("Anything", "Port Mixer"))
        assertFalse(LiveAudioDevices.isPortMixer("Line 1 (Virtual Audio Cable)", "Direct Audio Device: DirectSound Capture"))

        val filtered = LiveAudioDevices.filterDisplayDeviceNames(
            listOf(
                "Primary Sound Capture Driver",
                "Primair stuurprogramma voor opnemen van geluid",
                "Microfoon (2- USB Audio CODEC )",
                "Digital Audio Interface (Cam Link 4K)",
                "Line 1 (Virtual Audio Cable)",
                "line 1 (virtual audio cable)",
                "   ",
            ),
        )
        assertEquals(
            listOf(
                "Microfoon (2- USB Audio CODEC )",
                "Digital Audio Interface (Cam Link 4K)",
                "Line 1 (Virtual Audio Cable)",
            ),
            filtered,
        )
    }

    @Test
    fun selectMixerPrefersExactCaseInsensitiveMatchThenSubstringAndFormatSupport() {
        val candidates = listOf(
            LiveAudioDevices.MixerCandidate("Line 1 (Virtual Audio Cable)", supportsFormat = true, value = "vac"),
            LiveAudioDevices.MixerCandidate("Line 1", supportsFormat = false, value = "exact-no-fmt"),
            LiveAudioDevices.MixerCandidate("Line 1", supportsFormat = true, value = "exact-with-fmt"),
            LiveAudioDevices.MixerCandidate("Microfoon (2- USB Audio CODEC )", supportsFormat = true, value = "usb"),
        )
        assertEquals("exact-with-fmt", LiveAudioDevices.selectMixer(candidates, "line 1"))
        assertEquals("vac", LiveAudioDevices.selectMixer(candidates, "Virtual Audio Cable"))
        assertEquals("usb", LiveAudioDevices.selectMixer(candidates, "USB Audio CODEC"))
        assertNull(LiveAudioDevices.selectMixer(candidates, "Nonexistent Mic"))
    }

    @Test
    fun downsampleToMonoPcm16Handles48kMono48kStereoAnd48kTo16k() {
        // 48 kHz mono -> 24 kHz mono (2:1 box average)
        val mono48 = pcm16Le(1000, 3000, -1000, -3000, 32767, 32767, -32768, -32768)
        val out24FromMono = ByteArray(8)
        val writtenMono = downsampleToMonoPcm16(mono48, mono48.size, decimation = 2, channels = 1, out = out24FromMono)
        assertEquals(8, writtenMono)
        assertArrayEquals(pcm16Le(2000, -2000, 32767, -32768), out24FromMono)

        // 48 kHz stereo -> 24 kHz mono (stereo-to-mono + 2:1 box average)
        val stereo48 = pcm16Le(1000, 2000, 3000, 4000, -4000, -2000, -1000, -1000)
        val out24FromStereo = ByteArray(4)
        val writtenStereo = downsampleToMonoPcm16(stereo48, stereo48.size, decimation = 2, channels = 2, out = out24FromStereo)
        assertEquals(4, writtenStereo)
        assertArrayEquals(pcm16Le(2500, -2000), out24FromStereo)

        // 48 kHz stereo -> 16 kHz mono (stereo-to-mono + 3:1 box average)
        val stereo48For16k = pcm16Le(600, 600, 1200, 1200, 1800, 1800)
        val out16 = ByteArray(2)
        val written16 = downsampleToMonoPcm16(stereo48For16k, stereo48For16k.size, decimation = 3, channels = 2, out = out16)
        assertEquals(2, written16)
        assertArrayEquals(pcm16Le(1200), out16)
    }

    @Test
    fun realtimeJavaSoundFallsBackTo48kStereoAndStreams960Byte24kMonoFrames() {
        val rawSamples = IntArray(480 * 2 * 2) { idx ->
            val outIdx = idx / 4
            when (idx % 4) {
                0 -> outIdx * 10
                1 -> outIdx * 10 + 20
                2 -> outIdx * 10 + 40
                else -> outIdx * 10 + 60
            }
        }
        val rawFrame = pcm16Le(*rawSamples) // 3840 bytes = 20 ms at 48 kHz stereo
        val expected24k = pcm16Le(*IntArray(480) { it * 10 + 30 }) // 960 bytes = 20 ms at 24 kHz mono

        var openedFormat: AudioFormat? = null
        var closed = false
        var reads = 0
        val line = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(TargetDataLine::class.java)) { _, method, args ->
            when (method.name) {
                "open" -> {
                    val fmt = args[0] as AudioFormat
                    if (fmt.sampleRate != 48_000f || fmt.channels != 2) {
                        throw LineUnavailableException("Only 48 kHz stereo supported")
                    }
                    assertEquals(2 * rawFrame.size, args[1])
                    openedFormat = fmt
                    null
                }
                "start" -> null
                "read" -> {
                    val buf = args[0] as ByteArray
                    val off = args[1] as Int
                    val len = args[2] as Int
                    if (reads++ == 0) {
                        assertEquals(3840, len)
                        rawFrame.copyInto(buf, destinationOffset = off, startIndex = 0, endIndex = len)
                        len
                    } else {
                        0
                    }
                }
                "close" -> {
                    closed = true
                    null
                }
                else -> error(method.name)
            }
        } as TargetDataLine

        val frames = LinkedBlockingQueue<ByteArray>()
        RealtimeJavaSound(line).use { audio ->
            audio.start({ frames.add(it.copyOf()) }, { frames.add(ByteArray(0)) })
            val actualFrame = frames.poll(2, TimeUnit.SECONDS)
            assertArrayEquals(expected24k, actualFrame)
            assertEquals(0, frames.poll(2, TimeUnit.SECONDS)?.size)
            val fmt = checkNotNull(openedFormat)
            assertEquals(48_000f, fmt.sampleRate, 0.01f)
            assertEquals(2, fmt.channels)
        }
        assertTrue(closed)
    }

    @Test
    fun realtimeJavaSoundFallsBackTo48kMonoAndStreams960Byte24kMonoFrames() {
        val rawSamples = IntArray(480 * 2) { idx -> if (idx % 2 == 0) 1000 else 3000 }
        val rawFrame = pcm16Le(*rawSamples) // 1920 bytes = 20 ms at 48 kHz mono
        val expected24k = pcm16Le(*IntArray(480) { 2000 })

        var openedFormat: AudioFormat? = null
        var reads = 0
        val line = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(TargetDataLine::class.java)) { _, method, args ->
            when (method.name) {
                "open" -> {
                    val fmt = args[0] as AudioFormat
                    if (fmt.sampleRate != 48_000f || fmt.channels != 1) {
                        throw LineUnavailableException("Only 48 kHz mono supported")
                    }
                    openedFormat = fmt
                    null
                }
                "start" -> null
                "read" -> {
                    val buf = args[0] as ByteArray
                    val off = args[1] as Int
                    val len = args[2] as Int
                    if (reads++ == 0) {
                        assertEquals(1920, len)
                        rawFrame.copyInto(buf, destinationOffset = off, startIndex = 0, endIndex = len)
                        len
                    } else {
                        0
                    }
                }
                "close" -> null
                else -> error(method.name)
            }
        } as TargetDataLine

        val frames = LinkedBlockingQueue<ByteArray>()
        RealtimeJavaSound(line).use { audio ->
            audio.start({ frames.add(it.copyOf()) }, { frames.add(ByteArray(0)) })
            assertArrayEquals(expected24k, frames.poll(2, TimeUnit.SECONDS))
            val fmt = checkNotNull(openedFormat)
            assertEquals(48_000f, fmt.sampleRate, 0.01f)
            assertEquals(1, fmt.channels)
        }
    }

    @Test
    fun changingMicrophoneRestartsLiveSpeechCleanlyAndSettingsPersistsDevice() = runBlocking {
        // 1. DesktopSettings persistence + legacy JSON backward compatibility
        val dir = Files.createTempDirectory("dudan-live-mic-settings").toFile()
        try {
            val store = DesktopSettings(dir)
            assertEquals("", store.prefs.value.live.microphoneDevice)

            store.setLivePrefs { it.copy(microphoneDevice = "Line 1 (Virtual Audio Cable)") }
            assertEquals("Line 1 (Virtual Audio Cable)", DesktopSettings(dir).prefs.value.live.microphoneDevice)

            val jsonFile = File(dir, "settings.json")
            val legacyJson = jsonFile.readText().replace(Regex(""""microphoneDevice"\s*:\s*"[^"]*",?\s*"""), "")
            jsonFile.writeText(legacyJson)
            assertEquals("", DesktopSettings(dir).prefs.value.live.microphoneDevice)
        } finally {
            dir.deleteRecursively()
        }

        // 2. LiveConversation.matches + LiveSessionController.applyPrefs restart speech on mic change
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val helper = FakeLiveHelper().apply { start() }
        val http = OkHttpClient()
        var currentPrefs = LivePrefs(enabled = true, openAiApiKey = "fake-key", microphoneDevice = "")
        val openedMics = mutableListOf<String>()
        val closedCount = AtomicInteger(0)

        val controller = LiveSessionController(
            scope = scope,
            helper = helper,
            decisionGate = LocalHeuristicDecisionBackend(),
            planner = StreamingPlanner(http),
            transcriber = SpeechTranscriber(http),
            prefsProvider = { currentPrefs },
            speechFactory = { _, onEvent ->
                openedMics.add(currentPrefs.microphoneDevice)
                object : RealtimeSpeech {
                    override fun start() = onEvent(SpeechEvent.Ready)
                    override fun close() {
                        closedCount.incrementAndGet()
                    }
                }
            },
        )
        try {
            controller.startConversation(allowApiPlanning = true, shareImmediately = true)
            withTimeout(2_000) {
                while (!controller.conversation.state.value.connected || !controller.conversation.state.value.sharing) {
                    delay(10)
                }
            }
            assertEquals(listOf(""), openedMics)
            assertTrue(controller.conversation.matches(currentPrefs))

            val switched = currentPrefs.copy(microphoneDevice = "Line 1 (Virtual Audio Cable)")
            assertFalse("Changing microphoneDevice must invalidate matches()", controller.conversation.matches(switched))

            currentPrefs = switched
            controller.applyPrefs(switched)
            withTimeout(2_000) {
                while (openedMics.size < 2 || !controller.conversation.state.value.connected) {
                    delay(10)
                }
            }
            assertEquals(listOf("", "Line 1 (Virtual Audio Cable)"), openedMics)
            assertTrue("Old RealtimeSpeech must be closed on mic switch", closedCount.get() >= 1)
            assertTrue("Live conversation should remain sharing after mic switch", controller.conversation.state.value.sharing)
        } finally {
            controller.stopService()
            scope.cancel()
        }
    }

    @Test
    fun realWindowsHardwareDiscoversDevicesAndStreamsLine1VirtualAudioCable() {
        val devices = LiveAudioDevices.listInputDevices()
        println("[LiveAudioDevicesTest] Discovered Windows input devices (${devices.size}): $devices")

        for (device in devices) {
            assertFalse("Port mixers must be excluded: $device", device.startsWith("Port ", ignoreCase = true))
            assertFalse("Primary wrapper must be excluded: $device", device.equals("Primary Sound Capture Driver", ignoreCase = true))
            assertFalse(
                "Dutch primary wrapper must be excluded: $device",
                device.equals("Primair stuurprogramma voor opnemen van geluid", ignoreCase = true),
            )
        }

        if (System.getenv(LiveAudioDevices.MIC_ENV_VAR).isNullOrBlank()) {
            var threwNotFound = false
            try {
                LiveAudioDevices.resolveTargetDataLine(
                    preferredDevice = "Nonexistent Virtual Mic XYZ 99999",
                    format = AudioFormat(REALTIME_RATE.toFloat(), 16, 1, true, false),
                )
            } catch (err: IllegalArgumentException) {
                threwNotFound = err.message?.contains("Nonexistent Virtual Mic XYZ 99999") == true
            }
            assertTrue("Missing device should fail with descriptive IllegalArgumentException", threwNotFound)
        }

        val vacDevice = devices.firstOrNull { it.equals("Line 1 (Virtual Audio Cable)", ignoreCase = true) }
        assumeTrue("Line 1 (Virtual Audio Cable) not installed on this host", vacDevice != null)

        val frames = LinkedBlockingQueue<ByteArray>()
        val failed = AtomicInteger(0)
        RealtimeJavaSound(preferredDevice = vacDevice!!).use { audio ->
            audio.start(
                capture = { frame -> frames.offer(frame.copyOf()) },
                failed = { failed.incrementAndGet() },
            )
            val frame = frames.poll(3, TimeUnit.SECONDS)
            assertTrue("Expected a real 24 kHz mono frame from $vacDevice", frame != null)
            assertEquals(FRAME_BYTES, frame!!.size)
            assertEquals(0, failed.get())
        }
        println("[LiveAudioDevicesTest] Verified RealtimeJavaSound 24kHz mono capture on '$vacDevice' (${FRAME_BYTES}B frame, 0 errors)")

        val pcmSource = openAlwaysOnPcmSource(vacDevice)
        try {
            val buf = ByteArray(1280)
            val read = pcmSource.read(buf)
            assertTrue("Expected > 0 PCM bytes from 16 kHz capture on $vacDevice, got $read", read > 0)
            println("[LiveAudioDevicesTest] Verified openAlwaysOnPcmSource 16kHz mono capture on '$vacDevice' ($read bytes)")
        } finally {
            pcmSource.close()
        }
    }
}
