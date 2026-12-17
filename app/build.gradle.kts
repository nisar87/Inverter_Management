plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
}

val buildNumber = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()

android {
    namespace = "pk.nisar.solarmaster"
    compileSdk = 35

    defaultConfig {
        applicationId = "pk.nisar.solarmaster"
        testInstrumentationRunner = "pk.nisar.solarmaster.IsolatedTestRunner"
        minSdk = 26
        targetSdk = 35
        versionCode = buildNumber
        versionName = "1.0.$buildNumber"
        // M02: the maintenance intake's PUBLIC key (GitHub variable DIAG_PUBLIC_KEY). Public by nature; without it uploads stay off.
        resValue("string", "diag_public_key", (System.getenv("DIAG_PUBLIC_KEY") ?: "").trim())
    }
    signingConfigs {
        create("app") {
            // The release key is only used by a local build that sets these variables; CI signs in its separate signing job.
            // There is no fallback key.
            val ksPath = System.getenv("KEYSTORE_FILE")
            if (ksPath != null && file(ksPath).exists()) {
                storeFile = file(ksPath)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
            }
        }
    }
    buildTypes {
        // Debug and instrumentation use the Android debug key.
        release {
            isMinifyEnabled = false
            // Audit item 1: CI builds and tests the release UNSIGNED; only the separate signing job (protected "release" environment,
            // main and the integration branch only) signs exactly that tested file. A local build with the keystore variables signs.
            if (System.getenv("KEYSTORE_FILE") != null) signingConfig = signingConfigs.getByName("app")
        }
        // LAI-FINAL-07: the release configuration (not debuggable, same code and options) signed with the debug key, only for
        // measuring performance on the emulator. Never distributed: the installable artifact is the signed release build.
        create("benchmark") {
            initWith(getByName("release"))
            signingConfig = signingConfigs.getByName("debug")
            isDebuggable = false
            matchingFallbacks += listOf("release")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true }
    lint { abortOnError = false; checkReleaseBuilds = false }
    testOptions { unitTests.isReturnDefaultValues = true }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.work:work-runtime-ktx:2.9.1")
    implementation("androidx.security:security-crypto:1.0.0")
    implementation("androidx.biometric:biometric:1.1.0")
    // biometric 1.1.0 pulls in an old Fragment (1.2.5) that crashes with the current Activity library when permissions are requested
    implementation("androidx.fragment:fragment-ktx:1.8.5")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    ksp("androidx.room:room-compiler:2.6.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.google.zxing:core:3.5.3") // Local QR encoding
    // Google's ready-made QR scanner screen: no camera permission, nothing uploaded. Used to scan the QR on the electricity bill.
    implementation("com.google.android.gms:play-services-code-scanner:16.1.0")
    // Bundled on-device Latin text recognition: no paid service or model download at first scan.
    implementation("com.google.mlkit:text-recognition:16.0.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    // LAI-08: Google authorisation (drive.file only) for the optional encrypted archive. No Drive SDK: the REST calls are ours.
    implementation("com.google.android.gms:play-services-auth:21.2.0")
    testImplementation("org.xerial:sqlite-jdbc:3.46.1.3")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")   // the Android stub returns nothing on the JVM, so parsing tests need the real library
    androidTestImplementation(platform("androidx.compose:compose-bom:2024.12.01"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
