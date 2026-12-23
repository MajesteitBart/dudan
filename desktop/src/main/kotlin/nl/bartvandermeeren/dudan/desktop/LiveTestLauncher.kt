package nl.bartvandermeeren.dudan.desktop

import java.io.File
import kotlin.system.exitProcess
import nl.bartvandermeeren.dudan.desktop.live.NativeHelperClient
import nl.bartvandermeeren.dudan.desktop.platform.AppDirs

/** Separate jpackage entry point. Never adopt an inherited stable or development profile. */
internal object LiveTestLauncher {
    private const val NAME = "Dudan Live Test"
    var home: File? = null
        private set
    val displayName get() = if (home == null) "dudan" else NAME
    val executable get() = File(requireNotNull(System.getProperty("jpackage.app-path")))

    @JvmStatic
    fun main(args: Array<String>) {
        if (args.isNotEmpty()) {
            System.setProperty("java.awt.headless", "true")
            if (args.size != 2 || args[0] != "--live-test-smoke") exitProcess(2)
            // GUI launchers can display an error dialog for an uncaught exception.
            exitProcess(runCatching { smoke(args[1]) }.fold({ 0 }, { 1 }))
        }
        // Fails without %LOCALAPPDATA%, so off Windows too: it must never open another profile.
        home = requireNotNull(profile())
        startDesktop()
    }

    private fun profile(): File? = AppDirs.current().localAppData?.let { local ->
        require(local.isAbsolute)
        File(local, "Dudan Live Test")
    }

    private fun smoke(expectedVersion: String) {
        home = checkNotNull(profile())
        check(executable.name == "$NAME.exe" && executable.isFile)
        check(expectedVersion.matches(Regex("""\d+\.\d+\.\d+""")) && DesktopInfo.version == expectedVersion)
        val root = File(System.getenv("LOCALAPPDATA"), NAME)
        check(DesktopSettings.defaultDir() == root)
        check(DesktopSettings.voicesDir() == File(root, "voices"))
        check(VoiceInbox.directory() == File(root, "voice-inbox"))
        val identity = SingleInstance.defaultIdentity()
        check(identity == SingleInstance.identityOf(System.getProperty("user.name"), root.path))
        check(SingleInstance.defaultPort(identity) in 49652 until 50652)

        // Compare the installed executable with the build's embedded copy without starting it.
        val helper = checkNotNull(NativeHelperClient.resolveHelperExe())
        check(helper == File(executable.parentFile, "app/dudan-live-helper.exe"))
        val embedded = checkNotNull(javaClass.getResourceAsStream("/native/dudan-live-helper.exe"))
        embedded.use {
            check(it.read() == 'M'.code && it.read() == 'Z'.code)
            helper.inputStream().use { file ->
                check(file.read() == 'M'.code && file.read() == 'Z'.code)
                check(it.readBytes().contentEquals(file.readBytes()))
            }
        }
    }
}
