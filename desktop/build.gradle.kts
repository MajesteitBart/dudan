import java.io.IOException
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import org.gradle.internal.os.OperatingSystem
import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// dudan for Windows: the same Hermes client and chat engine as the Android app (:core), with a
// Compose Desktop window, a tray icon and a global shortcut for quick questions.
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.compose.multiplatform)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    sourceSets["main"].kotlin.srcDir(rootProject.file("calls/src/main/kotlin"))
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

// The interface strings are the Android app's, so both apps say the same things in English and
// Dutch. src/main/composeResources adds what only the Windows app has.
val sharedResources by tasks.registering(Sync::class) {
    from(rootProject.file("app/src/main/res")) {
        include(
            "values/strings.xml", "values-nl/strings.xml",
            "values/agent_screen.xml", "values-nl/agent_screen.xml",
            "values/browse.xml", "values-nl/browse.xml",
            "values/browse_refresh.xml", "values-nl/browse_refresh.xml",
            "values/chat_refresh.xml", "values-nl/chat_refresh.xml",
            "values/inbox.xml", "values-nl/inbox.xml",
            "values/live.xml", "values-nl/live.xml",
            "values/media.xml", "values-nl/media.xml",
            "values/outbound_attachments.xml", "values-nl/outbound_attachments.xml",
            "values/skill_reader.xml", "values-nl/skill_reader.xml",
            "values/task_details.xml", "values-nl/task_details.xml",
            "values/today.xml", "values-nl/today.xml",
            "values/voice_refresh.xml", "values-nl/voice_refresh.xml",
        )
    }
    // Compose resources have no nodpi qualifier; these PNGs are drawn at their own size anyway.
    from(rootProject.file("app/src/main/res/drawable-nodpi")) {
        include("dudan_mark.png", "dudan_mark_halo.png")
        into("drawable")
    }
    // The app icon for the window, the taskbar and the tray.
    from(rootProject.file("assets")) {
        include("dudan-app-icon.png")
        rename { "dudan_app_icon.png" }
        into("drawable")
    }
    from("src/main/composeResources")
    // Android strings escape ' and " with a backslash; Compose resources would show the backslash.
    // Gradle can't see into the filter, so the property makes a change to it rerun the task.
    inputs.property("stringFilter", "unescape-quotes-1")
    filesMatching("**/*.xml") {
        filter { line -> line.replace("\\'", "'").replace("\\\"", "\"") }
    }
    into(layout.buildDirectory.dir("sharedResources"))
}

// The Android app's Google Sans files and Dudan Live's native Windows helper binary, on the classpath.
val liveHelperDir = layout.projectDirectory.dir("native/dudan-live-win")
val liveHelperBinary = liveHelperDir.file("target/release/dudan-live-helper.exe")
val buildLiveHelper by tasks.registering(Exec::class) {
    workingDir = liveHelperDir.asFile
    inputs.file(liveHelperDir.file("Cargo.toml"))
    inputs.file(liveHelperDir.file("Cargo.lock"))
    inputs.dir(liveHelperDir.dir("src"))
    outputs.file(liveHelperBinary)
    onlyIf { OperatingSystem.current().isWindows }
    commandLine("cargo", "build", "--release", "--locked")
    doLast {
        check(liveHelperBinary.asFile.isFile) {
            "Expected native helper at ${liveHelperBinary.asFile} after cargo build --release"
        }
    }
}
tasks.processResources {
    from(rootProject.file("app/src/main/res/font")) { into("fonts") }
    if (OperatingSystem.current().isWindows) {
        dependsOn(buildLiveHelper)
        from(liveHelperBinary) { into("native") }
    }
}

// sherpa-onnx reads replies aloud with the phone's voices (Kokoro, Supertonic). Its JVM jars are only
// published as GitHub release assets, as the phone's AAR is, so fetch the pinned version once. A native jar
// holds one system's libraries, which sherpa unpacks and loads at the first use.
val sherpaVersion = "1.13.8"
val sherpaSha256 = mapOf(
    "sherpa-onnx-jvm-$sherpaVersion.jar" to "77b7b047fade4eadada96b568eb92615049aaf1dc317c7244e46c1ea38b9a63b",
    "sherpa-onnx-native-lib-win-x64-$sherpaVersion.jar" to "33fbdbd5410e9ba9bdda94aa164ec8f7825bb49246420d8ce9bdd88219d97039",
    "sherpa-onnx-native-lib-osx-aarch64-$sherpaVersion.jar" to "42e272180c8836127f024f3335d7afcdfb30fe0164b78330d5d449034e34ce34",
    "sherpa-onnx-native-lib-osx-x64-$sherpaVersion.jar" to "9190c28951d85efdbd376bae6b6dff12993311ad605945289e8459bf9c886a96",
)

// The classpath also decides what the installer holds, so it gets one native jar: a Mac's own, by the same
// properties Compose's currentOs reads, and the Windows one on every other system.
fun sherpaNative(osName: String, osArch: String) = when {
    !osName.startsWith("Mac", ignoreCase = true) -> "win-x64"
    osArch == "aarch64" -> "osx-aarch64"
    else -> "osx-x64"
}
val sherpaNative = sherpaNative(System.getProperty("os.name"), System.getProperty("os.arch"))
val sherpaJars = sherpaSha256.filterKeys { "-jvm-" in it || "-$sherpaNative-" in it }
val sherpaDir = layout.projectDirectory.dir("libs")

val fetchSherpa by tasks.registering {
    // Only locals in the actions: the configuration cache can't serialize references to the build script.
    val targets = sherpaJars.map { (name, sha) -> Triple(sherpaDir.file(name).asFile, sha, "https://github.com/k2-fsa/sherpa-onnx/releases/download/v$sherpaVersion/$name") }
    val offline = gradle.startParameter.isOffline
    outputs.files(targets.map { it.first })
    // Hash the jars on every build: Gradle takes a damaged file of the same size and time for unchanged.
    outputs.upToDateWhen { false }
    doLast {
        fun sha256(file: File) = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }
        targets.forEach { (target, expected, url) ->
            val damaged = target.exists()
            if (damaged && sha256(target) == expected) return@forEach
            val problem = if (damaged) "doesn't match its SHA-256" else "is missing"
            check(!offline) { "$target $problem and Gradle is offline. Build once without --offline to download it." }
            // It stays until the new one takes its place: removing it here could hit the good jar of another build.
            if (damaged) logger.warn("$target $problem, so it's downloaded again.")
            target.parentFile.mkdirs()
            // Checked beside its place and then moved there, so a download that breaks off never looks like a jar.
            val temp = File.createTempFile("${target.name}.", ".part", target.parentFile)
            try {
                URI(url).toURL().openStream().use { Files.copy(it, temp.toPath(), StandardCopyOption.REPLACE_EXISTING) }
                val digest = sha256(temp)
                check(digest == expected) { "Checksum mismatch for ${target.name}: $digest" }
                try {
                    Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                } catch (e: IOException) {
                    // Fine if another build put the same jar there first. On Windows it can't be replaced while it's open.
                    if (!target.exists() || sha256(target) != expected) throw GradleException("Can't move the download to $target. If something uses it, close that and build again. ($e)", e)
                }
            } finally {
                temp.delete()
            }
        }
    }
}

compose.resources {
    packageOfResClass = "nl.bartvandermeeren.dudan.desktop.res"
    generateResClass = always
    customDirectory("main", layout.dir(sharedResources.map { it.destinationDir }))
}

dependencies {
    implementation(project(":core"))
    implementation(compose.desktop.currentOs)
    implementation(libs.desktop.material3)
    implementation(libs.desktop.icons.extended)
    implementation(libs.desktop.resources)
    implementation(libs.kotlinx.coroutines.swing)
    implementation(libs.haze)
    implementation(libs.jna.platform)
    val rtc = "dev.onvoid.webrtc:webrtc-java:1.0.2"
    implementation(rtc) { isTransitive = false }
    if (OperatingSystem.current().isWindows) {
        runtimeOnly("$rtc:windows-x86_64") { isTransitive = false }
    }
    implementation("org.jsoup:jsoup:1.24.1")
    implementation(libs.commonmark)
    implementation(libs.commonmark.ext.gfm.tables)
    implementation(libs.commonmark.ext.gfm.strikethrough)
    implementation(libs.commonmark.ext.autolink)
    implementation(libs.commons.compress)
    implementation(files(sherpaJars.keys.map { sherpaDir.file(it) }).builtBy(fetchSherpa))

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.desktop.ui.test)
}

tasks.test {
    // DesktopJourneyTest walks through the app against tools/mock-hermes and only runs when it's given:
    //   MOCK_LANG=en node tools/mock-hermes/server.mjs 8650
    //   ./gradlew :desktop:test -Pdudan.mock=http://127.0.0.1:8650
    providers.gradleProperty("dudan.mock").orNull?.let { systemProperty("dudan.mock", it) }
    providers.gradleProperty("dudan.uploadMock").orNull?.let { systemProperty("dudan.uploadMock", it) }
    // LiveServerTest asks a real server one question through a saved profile; see its comment.
    providers.gradleProperty("dudan.live").orNull?.let { systemProperty("dudan.live", it) }
    // VoiceLiveTest downloads the voices into this folder and reads aloud through the sound output.
    providers.gradleProperty("dudan.voices").orNull?.let { systemProperty("dudan.voices", it) }
    // LoginKeychainTest makes one item in the real macOS login keychain under this service name and deletes it.
    providers.gradleProperty("dudan.keychain").orNull?.let { systemProperty("dudan.keychain", it) }
    systemProperty("dudan.shots", layout.buildDirectory.dir("ui-shots").get().asFile.path)
    // MacIconsTest opens this file itself; without this, Gradle would reuse the old result after a change to it.
    inputs.file("packaging/dudan.icns")
    // Off Windows, keep what a test opens without a profile of its own, such as the voices, out of the real one.
    if (!OperatingSystem.current().isWindows) environment("DUDAN_HOME", layout.buildDirectory.dir("test-profile").get().asFile.path)
    // Tests bring their own store for secrets. Should one ever reach the login keychain, it stays off the app's own item.
    environment("DUDAN_KEYCHAIN_SERVICE", "nl.bvdm.dudan.test")
}

val liveTestVersion = providers.gradleProperty("dudan.liveTestVersion").orNull
val liveTest = liveTestVersion != null
val productVersion = liveTestVersion ?: "0.2.26"
val isMac = OperatingSystem.current().isMacOsX

// macOS packaging refuses a version that starts with 0, so a Mac bundle counts one major higher: 0.2.26 is 1.2.26,
// and 1.0.0 will be 2.0.0. The plugin checks for three numbers itself, because an MSI needs them.
fun macBundleVersion(version: String) = version.replace(Regex("""^\d{1,9}""")) { "${it.value.toInt() + 1}" }

compose.desktop {
    application {
        mainClass = "nl.bartvandermeeren.dudan.desktop." + if (liveTest) "LiveTestLauncher" else "MainKt"
        // Settings shows this one instead of the bundle's.
        if (isMac) jvmArgs("-Ddudan.version=$productVersion")

        nativeDistributions {
            // No Dmg: its packageDmg task controls Finder through osascript. macDmg below makes the Mac's DMG.
            targetFormats(TargetFormat.Msi)
            packageName = if (liveTest) "Dudan Live Test" else "dudan"
            packageVersion = productVersion
            description = "Your Hermes agent, one shortcut away"
            vendor = "Bart van der Meeren"
            copyright = "MIT License"
            licenseFile.set(rootProject.file("LICENSE"))
            // What suggestRuntimeModules finds, plus jdk.crypto.ec (TLS EC certs) and jdk.httpserver (OAuth loopback).
            modules("java.instrument", "jdk.unsupported", "jdk.crypto.ec", "jdk.httpserver")

            windows {
                // Made from assets/dudan-app-icon.png at 16 to 256 px.
                iconFile.set(project.file("packaging/dudan.ico"))
                menuGroup = if (liveTest) "Dudan Live Test" else "dudan"
                shortcut = true
                perUserInstall = true
                // Keep it: Windows Installer recognizes updates by this id.
                upgradeUuid = if (liveTest) "649ea46a-b1c6-40b3-a13a-9236a2896e52" else "6f0d3f4e-2a51-4c3b-9d38-7b1e5a9c2d14"
            }

            macOS {
                // Keep it: macOS remembers permissions by this id, and dudan's keychain items have the same name.
                bundleID = "nl.bvdm.dudan"
                packageVersion = macBundleVersion(productVersion)
                iconFile.set(project.file("packaging/dudan.icns"))
                appCategory = "public.app-category.productivity"
                minimumSystemVersion = "13.0"
                infoPlist {
                    // macOS shows it when dudan first connects to a server on the home network.
                    extraKeysRawXml = "<key>NSLocalNetworkUsageDescription</key><string>dudan connects to your agent's server on your own network.</string>"
                }
            }
        }
    }
}

// dudan.app and a link to Applications in a compressed image. The app has no developer's signature.
if (isMac && !liveTest) {
    tasks.register<Exec>("macDmg") {
        group = "compose desktop"
        description = "Builds dudan.app and puts it in a DMG."
        dependsOn("createDistributable")
        val app = layout.buildDirectory.dir("compose/binaries/main/app/dudan.app")
        val arch = if (System.getProperty("os.arch") == "aarch64") "arm64" else "x64"
        val dmg = layout.buildDirectory.file("dmg/dudan-$productVersion-macos-$arch.dmg")
        inputs.dir(app)
        outputs.file(dmg)
        // The staging folder doesn't outlive the script, so nothing that empties build/ can follow its link to the real
        // Applications. Each run makes the image in a folder of its own and names it when it is complete, so a script
        // that fails leaves none under that name. A kill -9, or a failure before the script starts, can leave things behind.
        val script = $$"""
            set -e
            out=$(dirname "$2")
            rm -f "$2"
            mkdir -p "$out" "$3"
            part=$(mktemp -d "$out/.part.XXXXXX")
            trap 'rm -rf "$part"' EXIT
            stage=$(mktemp -d "$3/stage.XXXXXX")
            trap 'rm -rf "$part" "$stage"' EXIT
            chmod 755 "$stage"
            ditto "$1" "$stage/dudan.app"
            ln -s /Applications "$stage/Applications"
            hdiutil create -volname dudan -srcfolder "$stage" -fs HFS+ -format UDZO "$part/image.dmg"
            mv "$part/image.dmg" "$2"
        """.trimIndent()
        commandLine("/bin/sh", "-c", script, "macDmg", app.get().asFile.path, dmg.get().asFile.path, temporaryDir.path)
    }
}
