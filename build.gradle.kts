import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import com.xuncorp.spw.workshop.gradle.PluginPermission

plugins {
    kotlin("jvm") version "2.4.20"
    kotlin("plugin.serialization") version "2.4.20"
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.20"
    id("org.jetbrains.compose") version "1.13.0"
    id("com.xuncorp.spw.workshop") version "0.1.0-dev25"
}

group = "dev.gaboron.spwlyrics"
version = "5.0.1"

java {
    sourceCompatibility = JavaVersion.VERSION_25
    targetCompatibility = JavaVersion.VERSION_25
}

kotlin {
    jvmToolchain(25)

    compilerOptions {
        jvmTarget = JvmTarget.JVM_25
        freeCompilerArgs.add("-jvm-default=no-compatibility")
    }
}

// The upstream JAR also includes symbols and native libraries for unrelated platforms.
// Keep the JVM binding, notices and just the two desktop targets supported by the decoder.
// The DirectML native distribution and Java binding share the 1.24 C API.
// NuGet supplies the DirectML build, Maven Central supplies the JVM binding.
val onnxVersion = "1.24.3"
val directMlVersion = "1.24.4"
val directMlDistribution = configurations.create("directMlDistribution") { isCanBeConsumed = false }
val onnxDistribution = configurations.create("onnxDistribution") { isCanBeConsumed = false }
val desktopOnnx = tasks.register<Jar>("desktopOnnx") {
    archiveFileName.set("onnxruntime-$onnxVersion-desktop.jar")
    destinationDirectory.set(layout.buildDirectory.dir("onnx"))
    from(onnxDistribution.elements.map { zipTree(it.single().asFile) }) {
        includeEmptyDirs = false
        include(
            "ai/onnxruntime/**/*.class", "ai/onnxruntime/native/win-x64/onnxruntime4j_jni.dll",
            "ai/onnxruntime/native/linux-x64/*.so", "META-INF/maven/**",
            "GIT_COMMIT_ID", "Privacy.md", "ThirdPartyNotices.txt",
        )
    }
    from(directMlDistribution.elements.map { zipTree(it.single().asFile) }) {
        includeEmptyDirs = false
        include("runtimes/win-x64/native/*.dll", "LICENSE", "ThirdPartyNotices.txt")
        eachFile {
            path = if (name.endsWith(".dll")) "ai/onnxruntime/native/win-x64/$name"
                else "META-INF/directml/$name"
        }
    }
}

// Vocal separation only uses a one-dimensional float FFT. Preserve upstream metadata
// and licenses while excluding the unrelated transform and numerical packages.
fun slimRuntime(name: String, coordinate: String, vararg patterns: String) {
    val distribution = configurations.create("${name}Distribution") {
        isCanBeConsumed = false
        isTransitive = false
    }
    dependencies.add(distribution.name, coordinate)
    val archive = tasks.register<Jar>("desktop$name") {
        val (_, module, revision) = coordinate.split(':')
        archiveFileName.set("$module-$revision.jar")
        destinationDirectory.set(layout.buildDirectory.dir("inference"))
        from(distribution.elements.map { zipTree(it.single().asFile) }) {
            includeEmptyDirs = false
            include("META-INF/**", *patterns)
        }
    }
    dependencies.add("implementation", files(archive))
}

slimRuntime("Fft", "com.github.wendykierp:JTransforms:3.1",
    "org/jtransforms/fft/FloatFFT_1D*.class", "org/jtransforms/utils/**")
slimRuntime("FastMath", "org.apache.commons:commons-math3:3.5",
    "org/apache/commons/math3/util/**", "org/apache/commons/math3/exception/**",
    "assets/org/apache/commons/math3/exception/**")

dependencies {
    directMlDistribution("nuget:microsoft.ml.onnxruntime.directml:$directMlVersion@nupkg")
    onnxDistribution("com.microsoft.onnxruntime:onnxruntime:$onnxVersion")
    implementation(files(desktopOnnx))
    implementation("pl.edu.icm:JLargeArrays:1.5") { isTransitive = false }
    compileOnly(kotlin("stdlib"))
    compileOnly("com.github.Moriafly.spw-workshop-api:spw-workshop-api:0.1.0-dev25") {
        isTransitive = false
    }
    compileOnly("org.pf4j:pf4j:3.12.0")

    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
    implementation("org.eclipse.jetty:jetty-server:12.1.16")
    implementation("org.slf4j:slf4j-nop:2.0.20")
    implementation("com.github.houbb:opencc4j:1.14.0")
    implementation("net.jthink:jaudiotagger:3.0.1")
    implementation("com.atilika.kuromoji:kuromoji-ipadic:0.9.0")
    // Share Compose, Skiko and Salt UI types and theme state with the host.
    compileOnly("org.jetbrains.compose.desktop:desktop:1.13.0")
    compileOnly("io.github.moriafly:salt-ui:3.1.0")
}

// Shared runtimes and the native dispatcher belong to SPW.
configurations.runtimeClasspath {
    exclude(group = "org.jetbrains.kotlin")
    exclude(group = "org.jetbrains.skiko")
    // JNA's native resource cache keeps a plugin-owned JAR locked after unload on Windows.
    exclude(group = "net.java.dev.jna")
    exclude(group = "androidx.lifecycle")
    exclude(group = "org.jetbrains.androidx.lifecycle")
    exclude(group = "org.jetbrains.kotlinx", module = "kotlinx-coroutines-core")
    exclude(group = "org.jetbrains.kotlinx", module = "kotlinx-coroutines-core-jvm")
    listOf("animation", "foundation", "material", "material3", "runtime", "ui", "desktop", "components")
        .forEach { exclude(group = "org.jetbrains.compose.$it") }
    listOf("animation", "foundation", "material", "material3", "runtime", "ui")
        .forEach { exclude(group = "androidx.compose.$it") }
}

tasks.processResources {
    from("LICENSE", "THIRD_PARTY_NOTICES.md")
    from("licenses") { into("licenses") }
    from("native/ffmpeg") {
        include("build.sh", "windows-zig.patch")
        into("licenses/ffmpeg/build")
    }
}

tasks.jar {
    // Ignore Windows-only resources left in the output directory by earlier builds.
    exclude("native/compose/**")
}

spmod {
    PluginClass = "dev.gaboron.spwlyrics.integration.SpwLyricsPlugin"
    PluginId = "spw-lyrics"
    PluginName = "SPW Lyrics"
    PluginProvider = "GaBoron"
    PluginVersion = project.version.toString()
    PluginDescription = "为 Salt Player for Windows 自动搜索、匹配并加载多来源歌词。"
    PluginOpenSourceUrl = "https://github.com/GaBoron/SPW-Lyrics"
    PluginHasConfig = true
    PluginPermissions = listOf(PluginPermission.LIBRARY_READ, PluginPermission.CLASS_TRANSFORM)
}
tasks.named<Zip>("plugin") {
    archiveFileName.set("spw-lyrics-${project.version}.spmod")
    // SPW provides these; avoid bundling an older transitive Kotlin runtime.
    exclude("**/kotlin-stdlib-*.jar", "**/annotations-*.jar")
}

apply(from = "gradle/lrcshare-access.gradle.kts")

// Keep regression checks independent of a host process and a test framework.
kotlin.sourceSets.named("test") { kotlin.setSrcDirs(listOf("test")) }
// Exercise the public playback helper without including it in the plugin.
val testPlaybackApi = tasks.register<JavaCompile>("testPlaybackApi") {
    source("api/ExternalPlayback.java")
    classpath = files()
    destinationDirectory.set(layout.buildDirectory.dir("classes/testPlaybackApi"))
}
dependencies {
    testImplementation(kotlin("stdlib"))
    testImplementation(files(testPlaybackApi))
}
configurations.testCompileOnly { extendsFrom(configurations.compileOnly.get()) }
val regressionTest = tasks.register<JavaExec>("regressionTest") {
    group = "verification"
    description = "Run deterministic regression checks without SPW or network access"
    dependsOn(tasks.testClasses)
    classpath = sourceSets["test"].runtimeClasspath + sourceSets["main"].compileClasspath
    mainClass.set("dev.gaboron.spwlyrics.regression.RegressionChecks")
}
tasks.test {
    dependsOn(regressionTest)
    // Assertions execute above; there are no JUnit tests to discover.
    enabled = false
}

tasks.register<JavaExec>("localAlignment") {
    group = "verification"
    description = "Benchmark HubertFA against private embedded TTML references"
    dependsOn(tasks.testClasses)
    classpath = sourceSets["test"].runtimeClasspath + sourceSets["main"].compileClasspath
    mainClass.set("dev.gaboron.spwlyrics.regression.LocalAlignmentBenchmark")
    maxHeapSize = "4g"
}

val hookVersion = providers.gradleProperty("spwHookHelperVersion").orNull?.trim()
    ?.takeIf { it.isNotEmpty() }
    ?: error("Missing spwHookHelperVersion in gradle.properties")
val embeddedHooks = configurations.create("embeddedHooks") {
    isCanBeConsumed = false
    isTransitive = false
}
dependencies.add(embeddedHooks.name, "io.github.gaboron:spw-hook-helper:$hookVersion")
configurations.compileOnly { extendsFrom(embeddedHooks) }
configurations.testImplementation { extendsFrom(embeddedHooks) }

val verifyEmbeddedHooks = tasks.register("verifyEmbeddedHooks") {
    val expected = "spw-hook-helper-$hookVersion.jar"
    val jars = embeddedHooks.elements
    inputs.files(jars)
    doLast {
        val jar = jars.get().single().asFile
        check(jar.name == expected) {
            "SPW Hook Helper version mismatch: expected $expected from gradle.properties, got ${jar.name} ($jar)"
        }
    }
}
tasks.named("compileKotlin") { dependsOn(verifyEmbeddedHooks) }

tasks.named<Zip>("plugin") {
    into("classes") {
        from(embeddedHooks.elements.map { files ->
            val jar = files.single().asFile
            check(jar.name == "spw-hook-helper-$hookVersion.jar") { "Unexpected SPW Hook Helper: $jar" }
            zipTree(jar)
        })
        include("io/github/gaboron/spwhooks/**", "META-INF/spw-hook-helper.kotlin_module")
    }
}
