import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val signingEnvironment = mapOf(
    "storeFile" to providers.environmentVariable("CONDUIT_ANDROID_KEYSTORE").orNull,
    "storePassword" to providers.environmentVariable("CONDUIT_ANDROID_STORE_PASSWORD").orNull,
    "keyAlias" to providers.environmentVariable("CONDUIT_ANDROID_KEY_ALIAS").orNull,
    "keyPassword" to providers.environmentVariable("CONDUIT_ANDROID_KEY_PASSWORD").orNull,
)
val releaseSigning = if (signingEnvironment.values.any { it != null }) {
    signingEnvironment
} else {
    val signingFile = rootProject.layout.projectDirectory.file("keystore.properties")
    val localSigning = Properties().apply {
        providers.fileContents(signingFile).asText.orNull?.reader()?.use { load(it) }
    }
    signingEnvironment.keys.associateWith { localSigning.getProperty(it) }
}
val releaseKeystore = releaseSigning["storeFile"]?.takeIf { it.isNotEmpty() }?.let { rootProject.file(it) }
val releaseSigningConfigured = releaseSigning.values.all { !it.isNullOrEmpty() } && releaseKeystore?.isFile == true

android {
    namespace = "io.conduit"
    compileSdk = 35

    defaultConfig {
        applicationId = "io.conduit"
        minSdk = 26
        targetSdk = 34
        versionCode = 6
        versionName = "1.3.4"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }


    if (releaseSigningConfigured) {
        signingConfigs.create("release") {
            storeFile = releaseKeystore
            storePassword = releaseSigning.getValue("storePassword")
            keyAlias = releaseSigning.getValue("keyAlias")
            keyPassword = releaseSigning.getValue("keyPassword")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        compose = true
    }
}

val checkReleaseSigning = tasks.register("checkConduitReleaseSigning") {
    val configured = releaseSigningConfigured
    doLast {
        check(configured) {
            "Release signing requires the existing keystore and all four CONDUIT_ANDROID_* settings " +
                "or android/keystore.properties. See android/README.md."
        }
    }
}
tasks.matching { it.name == "preReleaseBuild" }.configureEach { dependsOn(checkReleaseSigning) }

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.10.01")
    implementation(composeBom)

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.6")
    implementation("androidx.lifecycle:lifecycle-service:2.8.6")
    implementation("androidx.activity:activity-compose:1.9.3")

    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.jakewharton.timber:timber:5.0.1")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    androidTestImplementation("androidx.test:runner:1.6.1")
    androidTestImplementation("junit:junit:4.13.2")
}
