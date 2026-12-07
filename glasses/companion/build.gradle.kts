import java.io.File
import java.net.URI
import java.security.MessageDigest
import java.util.Properties

plugins {
    id("com.android.library")
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

val local = Properties().apply {
    rootProject.file("local.properties").takeIf { it.isFile }?.inputStream()?.use { load(it) }
}
fun quoted(value: String) = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
val live = providers.gradleProperty("companionLive").orNull == "true"

android {
    sourceSets["main"].java.srcDir(rootProject.file("shared/src/main/kotlin"))
    namespace = "org.mochiapps.glasses.companion"
    compileSdk = 35
    defaultConfig {
        minSdk = 29
        targetSdk = 34
        testInstrumentationRunner = "android.test.InstrumentationTestRunner"
        buildConfigField("boolean", "LIVE_GUIDE", live.toString())
        buildConfigField("String", "SIGCHI_CLIENT", quoted(providers.gradleProperty("sigchiClientId").orNull ?: local.getProperty("sigchiClientId","")))
        buildConfigField("String", "SIGCHI_HOST", quoted(providers.gradleProperty("sigchiCallbackHost").orNull ?: local.getProperty("sigchiCallbackHost","")))
    }
    // Published builds start with the live Guide; development builds start with sample answers unless -PcompanionLive=true.
    buildTypes { release { buildConfigField("boolean", "LIVE_GUIDE", "true") } }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures {
        compose = true
        buildConfig = true
    }
}
dependencies {
    androidTestCompileOnly(files(android.sdkDirectory.resolve("platforms/android-35/optional/android.test.runner.jar"),
        android.sdkDirectory.resolve("platforms/android-35/optional/android.test.base.jar")))
    androidTestCompileOnly(libs.junit)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.alphacephei:vosk-android:0.3.75@aar")
    implementation("net.java.dev.jna:jna:5.18.1@aar")
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.core)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.kotlinx.coroutines.android)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.material3)
}

// Bundled at build time so first use at the venue needs no network.
// Source and license: https://alphacephei.com/vosk/models (small US English, Apache 2.0).
val modelArchive = providers.gradleProperty("voskModelZip").map { File(it) }.orElse(
    File(gradle.gradleUserHomeDir, "caches/conference-guide/vosk-model-small-en-us-0.15.zip"))
val prepareVoiceModel by tasks.registering {
    val assets = layout.buildDirectory.dir("generated/voiceAssets")
    outputs.dir(assets)
    inputs.property("sha256", "30f26242c4eb449f948e42cb302dd7a686cb29a3423a8367f99ff41780942498")
    doLast {
        fun verify(zip: File) {
            val digest = MessageDigest.getInstance("SHA-256")
            zip.inputStream().buffered().use { input ->
                val buf=ByteArray(65536)
                while(true) { val count=input.read(buf); if(count<0) break; digest.update(buf,0,count) }
            }
            check(digest.digest().joinToString("") { "%02x".format(it) } == inputs.properties["sha256"]) {
                "Incorrect Vosk model archive"
            }
        }
        val file = modelArchive.get()
        if (!file.exists()) {
            check(!gradle.startParameter.isOffline) { "Cache the Vosk model first or pass -PvoskModelZip=/path/to/zip." }
            file.parentFile.mkdirs()
            val temp = File.createTempFile("vosk-", ".zip", file.parentFile)
            try {
                URI("https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip").toURL().openStream().use { src ->
                    temp.outputStream().use { src.copyTo(it) }
                }
                verify(temp)
                check(temp.renameTo(file))
            } finally { temp.delete() }
        }
        verify(file)
        copy { from(zipTree(file)); into(assets) }
    }
}
android.sourceSets["main"].assets.srcDir(layout.buildDirectory.dir("generated/voiceAssets"))
tasks.named("preBuild") { dependsOn(prepareVoiceModel) }

tasks.withType<Test>().configureEach {
    // Transcripts of the practice runs, for reading through: -PwizardLog=<dir>
    project.findProperty("wizardLog")?.let { systemProperty("wizard.log", it.toString()) }
}

// The license and third-party notices ship inside the app, as the Apache 2.0 components require.
val licenseAssets by tasks.registering(Copy::class) {
    from(rootProject.file("LICENSE"), rootProject.file("THIRD_PARTY_NOTICES.md"))
    into(layout.buildDirectory.dir("generated/licenseAssets/licenses"))
}
android.sourceSets["main"].assets.srcDir(layout.buildDirectory.dir("generated/licenseAssets"))
tasks.named("preBuild") { dependsOn(licenseAssets) }
