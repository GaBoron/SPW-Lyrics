import com.xuncorp.spw.workshop.gradle.PluginPermission
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.internal.KaptGenerateStubsTask
import java.security.MessageDigest
import java.util.HexFormat

plugins {
    id("java-library")
    id("org.jetbrains.kotlin.kapt")
    alias(libs.plugins.jetbrains.kotlin.jvm)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.spw.workshop)
}

val pluginVersion = "0.2.0-alpha.13"

group = "com.spw.lyrics.timing"
version = pluginVersion

java {
    sourceCompatibility = JavaVersion.VERSION_25
    targetCompatibility = JavaVersion.VERSION_25
}

val buildInfoDir = layout.buildDirectory.dir("generated/source/buildInfo/kotlin")

val generateBuildInfo = tasks.register("generateBuildInfo") {
    inputs.property("pluginVersion", pluginVersion)
    outputs.dir(buildInfoDir)
    doLast {
        val outFile = buildInfoDir.get().file("com/spw/lyrics/timing/BuildInfo.kt").asFile
        outFile.parentFile.mkdirs()
        outFile.writeText(
            """
            package com.spw.lyrics.timing

            internal object BuildInfo {
                const val VERSION: String = "$pluginVersion"
                const val USER_AGENT: String = "SPW-Lyrics-Timing/$pluginVersion"
            }
            """.trimIndent() + "\n",
            Charsets.UTF_8
        )
    }
}

// Reuse the main plugin's verified extractor, not the rest of its runtime.
val lyricsRoot = layout.projectDirectory.dir("../..")
val stageDecoderSource = tasks.register<Sync>("stageDecoderSource") {
    from(lyricsRoot.dir("src/main/kotlin")) {
        include("dev/gaboron/spwlyrics/integration/BundledFfmpeg.kt")
    }
    into(layout.buildDirectory.dir("generated/source/decoder/kotlin"))
}

sourceSets {
    main {
        kotlin.srcDir(generateBuildInfo)
        kotlin.srcDir(stageDecoderSource)
    }
}

val workerManifestDir = layout.buildDirectory.dir("generated/resources/worker")

val generateWorkerManifest = tasks.register("generateWorkerManifest") {
    val workerDir = layout.projectDirectory.dir("worker")
    inputs.property("pluginVersion", pluginVersion)
    inputs.files(fileTree(workerDir) {
        include("pyproject.toml", "uv.lock", "src/spw_lyrics_worker/*.py")
    })
    outputs.dir(workerManifestDir)
    doLast {
        val outFile = workerManifestDir.get().file("worker/manifest.txt").asFile
        outFile.parentFile.mkdirs()
        val relPaths = fileTree(workerDir) {
            include("pyproject.toml", "uv.lock", "src/spw_lyrics_worker/*.py")
        }.files.map { file ->
            workerDir.asFile.toPath().relativize(file.toPath()).toString().replace('\\', '/')
        }.sorted()
        // A rebuilt PR can ship new Python code without changing the plugin version.
        val digest = MessageDigest.getInstance("SHA-256")
        relPaths.forEach { path ->
            digest.update(path.toByteArray(Charsets.UTF_8))
            digest.update(workerDir.file(path).asFile.readBytes())
        }
        val revision = HexFormat.of().formatHex(digest.digest())
        outFile.writeText(
            (listOf("version=$pluginVersion+$revision") + relPaths).joinToString("\n") + "\n",
            Charsets.UTF_8
        )
    }
}

tasks.processResources {
    from(lyricsRoot.dir("src/main/resources")) {
        include("native/ffmpeg/windows-x64/ffmpeg.exe", "native/ffmpeg/linux-x64/ffmpeg")
    }
    from(lyricsRoot.dir("licenses")) {
        include("LGPL-2.1.txt", "ffmpeg/**")
        into("licenses")
    }
    from(lyricsRoot.dir("native/ffmpeg")) {
        include("build.sh", "windows-zig.patch")
        into("licenses/ffmpeg/build")
    }
    from(projectDir) {
        include("LICENSE", "THIRD_PARTY_NOTICES.md")
        into("META-INF")
    }
    from(projectDir) {
        include("worker/pyproject.toml", "worker/uv.lock", "worker/src/spw_lyrics_worker/*.py")
    }
    from(generateWorkerManifest)
    inputs.property("pluginVersion", pluginVersion)
    filesMatching("preference_config.json") {
        filter { line -> line.replace("__PLUGIN_VERSION__", pluginVersion) }
    }
}

kotlin {
    jvmToolchain(25)

    compilerOptions {
        jvmTarget = JvmTarget.JVM_25
        freeCompilerArgs.add("-jvm-default=no-compatibility")
    }
}

tasks.withType<KaptGenerateStubsTask>().configureEach {
    compilerOptions.freeCompilerArgs.set(listOf("-jvm-default=no-compatibility"))
}

dependencies {
    compileOnly(kotlin("stdlib"))

    compileOnly(libs.spw.workshop.api)
    kapt(libs.spw.workshop.api)

    // 复用 SPW 宿主的 Compose 与 SaltUI 运行时，严禁打进插件 lib/
    compileOnly(libs.compose.runtime)
    compileOnly(libs.compose.foundation)
    compileOnly(libs.compose.ui)
    compileOnly(libs.salt.ui)

    implementation(libs.org.json)

    testImplementation(kotlin("test"))
    testImplementation(libs.spw.workshop.api)
    testImplementation(libs.compose.runtime)
    testImplementation(libs.compose.foundation)
    testImplementation(libs.compose.ui)
    testImplementation(libs.salt.ui)
}

tasks.test {
    useJUnitPlatform()
    systemProperty("spw.lt.test.workspace", layout.projectDirectory.dir(".tmp/test-data").asFile.absolutePath)
}

spmod {
    PluginClass = "com.spw.lyrics.timing.LyricsTimingPlugin"
    PluginId = "com.spw.lyrics.timing"
    PluginName = "SPW Lyrics Timing"
    PluginDescription = "扫描曲库中的非逐字歌词（SPL/LRC/内嵌），自动批量生成逐字时间轴并安全写回热重载"
    PluginVersion = pluginVersion
    PluginProvider = "Justmeowmeow"
    PluginHasConfig = true
    PluginOpenSourceUrl = "https://github.com/Justmeowmeow/spw-lyrics-timing"
    PluginPermissions = listOf(
        PluginPermission.LIBRARY_READ,
        PluginPermission.CLASS_TRANSFORM
    )
}
