import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val localProps = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.exists()) file.inputStream().use { load(it) }
}

/** A local.properties value as a Java string literal for BuildConfig. */
fun cfg(name: String, default: String = ""): String {
    val value = localProps.getProperty(name)?.trim().orEmpty().ifEmpty { default }
    return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
}

android {
    namespace = "uz.ovoz.yordamchi"
    compileSdk = 35

    defaultConfig {
        applicationId = "uz.ovoz.yordamchi"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "0.1"

        buildConfigField("String", "BRIDGE_URL", cfg("BRIDGE_URL"))
        buildConfigField("String", "BRIDGE_TOKEN", cfg("BRIDGE_TOKEN"))
        buildConfigField("String", "AZURE_SPEECH_KEY", cfg("AZURE_SPEECH_KEY"))
        buildConfigField("String", "AZURE_SPEECH_REGION", cfg("AZURE_SPEECH_REGION"))
        buildConfigField("String", "AZURE_TTS_VOICE", cfg("AZURE_TTS_VOICE", "uz-UZ-MadinaNeural"))
        buildConfigField("String", "YOUTUBE_API_KEY", cfg("YOUTUBE_API_KEY"))
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

}

dependencies {
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    // Android's org.json is only a stub on the JVM; tests need the real one.
    testImplementation("org.json:json:20240303")
}
