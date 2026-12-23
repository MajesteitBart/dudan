package nl.bartvandermeeren.dudan.desktop

import nl.bartvandermeeren.dudan.desktop.platform.HostOs
import org.junit.Assert.assertEquals
import org.junit.Test

/** The build script picks sherpa-onnx's native jar, so its choice only shows on the classpath. Nothing is loaded here. */
class SpeechLibraryTest {
    @Test
    fun theClasspathHasThisSystemsLibraryAndNoOther() {
        val own = when {
            HostOs.current != HostOs.MacOS -> "win-x64/sherpa-onnx-jni.dll"
            System.getProperty("os.arch") == "aarch64" -> "osx-aarch64/libsherpa-onnx-jni.dylib"
            else -> "osx-x64/libsherpa-onnx-jni.dylib"
        }
        val found = listOf("win-x64/sherpa-onnx-jni.dll", "osx-aarch64/libsherpa-onnx-jni.dylib", "osx-x64/libsherpa-onnx-jni.dylib")
            .filter { javaClass.classLoader.getResource("sherpa-onnx/native/$it") != null }
        assertEquals(listOf(own), found)
    }
}
