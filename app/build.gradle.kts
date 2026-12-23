import java.io.File
import java.util.Properties
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

fun resolveAndroidSdkDir(rootDir: File): File {
    val localProps = File(rootDir, "local.properties")
    if (localProps.isFile) {
        val props = Properties()
        localProps.inputStream().use { props.load(it) }
        props.getProperty("sdk.dir")?.takeIf { it.isNotBlank() }?.let { path ->
            val f = File(path)
            if (f.isDirectory) return f
        }
    }
    val envSdk = System.getenv("ANDROID_SDK_ROOT") ?: System.getenv("ANDROID_HOME")
    if (!envSdk.isNullOrBlank()) {
        val f = File(envSdk)
        if (f.isDirectory) return f
    }
    error("Android SDK directory not found via local.properties or ANDROID_SDK_ROOT / ANDROID_HOME")
}

fun compileShellHelperJar(
    sdkDir: File,
    sourceFile: File,
    workDir: File,
    outputJar: File,
) {
    val classesDir = File(workDir, "classes")
    val dexDir = File(workDir, "dex")
    classesDir.deleteRecursively()
    dexDir.deleteRecursively()
    classesDir.mkdirs()
    dexDir.mkdirs()

    val androidJar = File(sdkDir, "platforms/android-34/android.jar").takeIf { it.isFile }
        ?: File(sdkDir, "platforms").listFiles()
            ?.filter { it.isDirectory && File(it, "android.jar").isFile }
            ?.sortedByDescending { it.name }
            ?.firstOrNull()
            ?.let { File(it, "android.jar") }
        ?: error("No platforms/android-*/android.jar found under ${sdkDir.absolutePath}")

    val isWin = System.getProperty("os.name").lowercase().contains("win")
    val javaHome = File(System.getProperty("java.home"))
    val javacName = if (isWin) "javac.exe" else "javac"
    val javaName = if (isWin) "java.exe" else "java"
    val javacExe = File(javaHome, "bin/$javacName").takeIf { it.isFile }?.absolutePath ?: javacName
    val javaExe = File(javaHome, "bin/$javaName").takeIf { it.isFile }?.absolutePath ?: javaName

    val javacCmd = listOf(
        javacExe,
        "--release", "11",
        "-encoding", "UTF-8",
        "-nowarn",
        "-cp", androidJar.absolutePath,
        "-d", classesDir.absolutePath,
        sourceFile.absolutePath,
    )
    val javacProc = ProcessBuilder(javacCmd).redirectErrorStream(true).start()
    val javacOut = javacProc.inputStream.bufferedReader().readText()
    if (javacProc.waitFor() != 0) {
        error("javac failed for ${sourceFile.name}:\n$javacOut")
    }

    val classFiles = classesDir.walkTopDown()
        .filter { it.isFile && it.extension == "class" }
        .map { it.absolutePath }
        .toList()
    check(classFiles.isNotEmpty()) { "No .class files emitted for ${sourceFile.name}" }

    val buildToolsDirs = File(sdkDir, "build-tools").listFiles()
        ?.filter { it.isDirectory }
        ?.sortedByDescending { it.name }
        .orEmpty()
    val d8Jar = buildToolsDirs.map { File(it, "lib/d8.jar") }.firstOrNull { it.isFile }
    val d8Cmd: List<String> = if (d8Jar != null) {
        listOf(
            javaExe,
            "-cp", d8Jar.absolutePath,
            "com.android.tools.r8.D8",
            "--release",
            "--min-api", "30",
            "--lib", androidJar.absolutePath,
            "--output", dexDir.absolutePath,
        ) + classFiles
    } else {
        val d8BinName = if (isWin) "d8.bat" else "d8"
        val d8Bin = buildToolsDirs.map { File(it, d8BinName) }.firstOrNull { it.isFile }
            ?: error("d8 not found under ${sdkDir.absolutePath}/build-tools")
        val prefix = if (isWin) listOf("cmd.exe", "/c", d8Bin.absolutePath) else listOf(d8Bin.absolutePath)
        prefix + listOf(
            "--release",
            "--min-api", "30",
            "--lib", androidJar.absolutePath,
            "--output", dexDir.absolutePath,
        ) + classFiles
    }

    val d8Proc = ProcessBuilder(d8Cmd).redirectErrorStream(true).start()
    val d8Out = d8Proc.inputStream.bufferedReader().readText()
    if (d8Proc.waitFor() != 0) {
        error("d8 failed for ${sourceFile.name}:\n$d8Out")
    }

    val classesDex = File(dexDir, "classes.dex")
    check(classesDex.isFile) { "classes.dex missing after d8 for ${sourceFile.name}" }

    outputJar.parentFile?.mkdirs()
    ZipOutputStream(outputJar.outputStream().buffered()).use { zos ->
        val entry = ZipEntry("classes.dex")
        entry.time = 0L
        zos.putNextEntry(entry)
        classesDex.inputStream().use { it.copyTo(zos) }
        zos.closeEntry()
    }
}

val buildShellHelpers by tasks.registering {
    group = "build"
    description = "Compiles tf.Helper and com.magicdex.MouseReader into APK asset DEX jars."

    val helperSrc = rootProject.file("helper/tf/Helper.java")
    val mouseSrc = rootProject.file("mousehelper/com/magicdex/MouseReader.java")
    val helperOut = project.file("src/main/assets/magicdex-helper.jar")
    val mouseOut = project.file("src/main/assets/magicdex-mouse.jar")

    inputs.files(helperSrc, mouseSrc)
    outputs.files(helperOut, mouseOut)

    doLast {
        val sdkDir = resolveAndroidSdkDir(rootProject.projectDir)
        val workBase = layout.buildDirectory.dir("intermediates/shellHelpers").get().asFile
        compileShellHelperJar(sdkDir, helperSrc, File(workBase, "helper"), helperOut)
        compileShellHelperJar(sdkDir, mouseSrc, File(workBase, "mouse"), mouseOut)
        logger.lifecycle(
            "Built shell helpers: ${helperOut.name} (${helperOut.length()} B), " +
                "${mouseOut.name} (${mouseOut.length()} B)"
        )
    }
}

tasks.matching {
    it.name == "preBuild" || it.name.startsWith("merge") && it.name.endsWith("Assets")
}.configureEach {
    dependsOn(buildShellHelpers)
}

android {
    namespace = "com.magicdex"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.magicdex"
        // Android 11 - Required for Wireless Debugging
        minSdk = 30
        // Sideloaded app: staying at 30 keeps pairing and DeX foreground services off
        // the API 34 typed-FGS restrictions.
        targetSdk = 30
        versionCode = 74
        versionName = "0.0.74"

        resourceConfigurations += listOf("en")
    }

    signingConfigs {
        val envStoreFile = System.getenv("SIGNING_STORE_FILE")
        if (!envStoreFile.isNullOrBlank() && File(envStoreFile).isFile) {
            create("release") {
                storeFile = File(envStoreFile)
                storePassword = System.getenv("SIGNING_STORE_PASSWORD") ?: "android"
                keyAlias = System.getenv("SIGNING_KEY_ALIAS") ?: "androiddebugkey"
                keyPassword = System.getenv("SIGNING_KEY_PASSWORD") ?: "android"
            }
        }
    }

    buildTypes {
        release {
            // Prefer dedicated secret keystore from CI (SIGNING_STORE_FILE); fall back to
            // standard debug signing locally so sideload builds work out of the box.
            signingConfig = signingConfigs.findByName("release")
                ?: signingConfigs.getByName("debug")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    lint {
        disable += "ExpiredTargetSdkVersion"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }

    kotlinOptions {
        jvmTarget = "1.8"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("com.google.android.material:material:1.11.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.7.0")

    // LibADB Android — app-to-own-device ADB over wireless debugging
    implementation("com.github.MuntashirAkon:libadb-android:3.1.0")

    // Custom Conscrypt. Required for pairing: PairingConnectionCtx derives the SPAKE2
    // secret from the TLS exporter, and only this Conscrypt exposes it to apps.
    implementation("org.conscrypt:conscrypt-android:2.5.3")

    // For ADB key/certificate generation
    implementation("com.github.MuntashirAkon:sun-security-android:1.1")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
}
