import java.security.MessageDigest
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import java.util.zip.ZipEntry

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.kapt")
}

val releaseKeystorePath = providers.environmentVariable("WHISPERBOOK_KEYSTORE_PATH").orNull
val releaseKeystorePassword = providers.environmentVariable("WHISPERBOOK_KEYSTORE_PASSWORD").orNull
val releaseKeyAlias = providers.environmentVariable("WHISPERBOOK_KEY_ALIAS").orNull
val releaseKeyPassword = providers.environmentVariable("WHISPERBOOK_KEY_PASSWORD").orNull
val releaseArtifactBuild = providers.gradleProperty("whisperbookReleaseArtifact")
    .map(String::toBoolean)
    .orElse(false)
val whisperbookVersionName = providers.gradleProperty("whisperbookVersionName").get().also { value ->
    require(value.matches(Regex("""\d+\.\d+(?:\.\d+)?"""))) {
        "whisperbookVersionName must use major.minor or major.minor.patch format"
    }
}
val whisperbookVersionCode = providers.gradleProperty("whisperbookVersionCode")
    .map { value ->
        value.toIntOrNull()?.takeIf { it > 0 }
            ?: error("whisperbookVersionCode must be a positive integer")
    }
    .get()

fun gitValue(vararg arguments: String): String = runCatching {
    providers.exec {
        commandLine("git", *arguments)
        workingDir(rootProject.projectDir)
        isIgnoreExitValue = true
    }.standardOutput.asText.get().trim()
}.getOrDefault("")

val gitCommit = gitValue("rev-parse", "--short=12", "HEAD").ifBlank { "unknown" }
val gitDirty = gitValue("status", "--porcelain").isNotBlank()

// Isolate sherpa's ORT C runtime (1.27.0) from the app's ORT Java runtime (1.28.0).
// The equal-length SONAME/DT_NEEDED substitution preserves ELF offsets and code sections.
abstract class PrepareSpeechRuntimeAar : DefaultTask() {
    @get:InputFile abstract val inputAar: RegularFileProperty
    @get:OutputFile abstract val outputAar: RegularFileProperty

    @TaskAction fun prepare() {
        val input = inputAar.get().asFile
        val digest = MessageDigest.getInstance("SHA-256").digest(input.readBytes())
            .joinToString("") { "%02x".format(it) }
        check(digest == "03f9c4df965f21c71269365a7951a7f23b5696fddd093fa318c80d65550ab780") {
            "Review the speech runtime transformation when updating the source AAR."
        }
        val oldName = "libonnxruntime.so".toByteArray() + byteArrayOf(0)
        val newName = "libwb_sherpa__.so".toByteArray() + byteArrayOf(0)
        check(oldName.size == newName.size)
        val output = outputAar.get().asFile
        output.parentFile.mkdirs()
        ZipInputStream(input.inputStream()).use { archive ->
            ZipOutputStream(output.outputStream()).use { target ->
                while (true) {
                    val entry = archive.nextEntry ?: break
                    val name = entry.name.replace("/libonnxruntime.so", "/libwb_sherpa__.so")
                    val bytes = archive.readBytes()
                    if (entry.name.endsWith(".so")) {
                        for (offset in 0..(bytes.size - oldName.size)) {
                            if (oldName.indices.all { bytes[offset + it] == oldName[it] }) {
                                newName.copyInto(bytes, offset)
                            }
                        }
                    }
                    target.putNextEntry(ZipEntry(name).apply { time = 0L })
                    target.write(bytes)
                    target.closeEntry()
                }
            }
        }
    }
}
val speechRuntimeAar = tasks.register<PrepareSpeechRuntimeAar>("prepareSpeechRuntimeAar") {
    inputAar.set(layout.projectDirectory.file("libs/sherpa-onnx-1.13.4.aar"))
    outputAar.set(layout.buildDirectory.file("speech-runtime/sherpa-onnx-1.13.4-isolated.aar"))
}

android {
    namespace = "com.whisperbook.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.whisperbook.app"
        minSdk = 26
        targetSdk = 36
        versionCode = whisperbookVersionCode
        versionName = whisperbookVersionName

        buildConfigField("String", "GIT_COMMIT", "\"$gitCommit\"")
        buildConfigField("boolean", "GIT_DIRTY", gitDirty.toString())

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables.useSupportLibrary = true
        ndk.abiFilters += "arm64-v8a"

        javaCompileOptions {
            annotationProcessorOptions {
                arguments += mapOf("room.schemaLocation" to "$projectDir/schemas")
            }
        }
    }

    signingConfigs {
        if (
            releaseKeystorePath != null &&
            releaseKeystorePassword != null &&
            releaseKeyAlias != null &&
            releaseKeyPassword != null
        ) {
            create("release") {
                storeFile = file(releaseKeystorePath)
                storePassword = releaseKeystorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
                enableV4Signing = true
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = if (releaseArtifactBuild.get()) "" else "-debug"
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.findByName("release")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
        freeCompilerArgs += listOf("-Xjvm-default=all")
    }

    packaging {
        resources.excludes += setOf(
            "/META-INF/{AL2.0,LGPL2.1}",
            "META-INF/DEPENDENCIES",
            "META-INF/LICENSE*",
            "META-INF/NOTICE*",
        )
    }

    androidResources {
        // ONNX Runtime memory-maps the bundled Supertonic graphs directly from the APK. Keeping
        // them uncompressed avoids a second 138 MB private-file copy and reduces peak memory.
        noCompress += "onnx"
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
    }

    sourceSets.getByName("androidTest").assets.srcDir("$projectDir/schemas")
}

tasks.register("printVersionName") {
    group = "versioning"
    description = "Prints the canonical Whisperbook version name."
    inputs.property("canonicalVersionName", whisperbookVersionName)
    doLast {
        logger.quiet(inputs.properties.getValue("canonicalVersionName").toString())
    }
}

tasks.register("printVersionCode") {
    group = "versioning"
    description = "Prints the canonical Android version code."
    inputs.property("canonicalVersionCode", whisperbookVersionCode)
    doLast {
        logger.quiet(inputs.properties.getValue("canonicalVersionCode").toString())
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2026.06.00")
    val serializationBom = platform("org.jetbrains.kotlinx:kotlinx-serialization-bom:1.8.1")

    implementation(composeBom)
    implementation(serializationBom)
    androidTestImplementation(composeBom)
    androidTestImplementation(serializationBom)

    implementation("androidx.core:core-ktx:1.18.0")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.9.4")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.4")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.4")
    implementation("androidx.navigation:navigation-compose:2.9.7")

    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-text-google-fonts")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material3:material3-adaptive-navigation-suite")
    implementation("androidx.compose.material:material-icons-extended")
    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")

    implementation("androidx.room:room-runtime:2.8.4")
    implementation("androidx.room:room-ktx:2.8.4")
    kapt("androidx.room:room-compiler:2.8.4")
    testImplementation("androidx.room:room-testing:2.8.4")

    implementation("androidx.datastore:datastore-preferences:1.2.1")
    implementation("androidx.work:work-runtime-ktx:2.11.2")

    implementation("androidx.media3:media3-exoplayer:1.9.3")
    implementation("androidx.media3:media3-session:1.9.3")
    implementation("androidx.media3:media3-ui-compose-material3:1.9.3")

    implementation("dev.ffmpegkit-maintained:ffmpeg-kit-audio:8.1.7")
    // The maintained FFmpegKit AAR currently omits this runtime dependency from its POM.
    implementation("com.arthenica:smart-exception-java:0.2.1")

    implementation("androidx.documentfile:documentfile:1.1.0")
    implementation("org.jsoup:jsoup:1.21.2")
    implementation("com.tom-roush:pdfbox-android:2.0.27.0")
    implementation("com.google.mlkit:text-recognition:16.0.1")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-collections-immutable:0.4.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json")

    implementation(files(speechRuntimeAar.flatMap { it.outputAar }).builtBy(speechRuntimeAar))
    implementation("org.apache.commons:commons-compress:1.28.0")

    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.28.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
    testImplementation("app.cash.turbine:turbine:1.2.1")

    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.7.0")
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.work:work-testing:2.11.2")
    androidTestImplementation("androidx.room:room-testing:2.8.4")
}

kapt {
    correctErrorTypes = true
}
