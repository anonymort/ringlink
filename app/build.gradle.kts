plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
}

android {
    namespace = "io.github.ringlink"
    compileSdk = 36

    defaultConfig {
        applicationId = "uk.co.mattkneale.ringlink"
        minSdk = 26
        targetSdk = 35
        versionCode = 203
        versionName = "0.2.0-alpha04"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    val signingPath = providers.environmentVariable("RINGLINK_KEYSTORE").orNull
    val secret = providers.environmentVariable("RINGLINK_PASSWORD").orNull
    signingConfigs {
        create("personal") {
            storeFile = file(signingPath ?: "no-release-key-configured")
            storePassword = secret
            keyAlias = "ringlink"
            keyPassword = secret
        }
    }

    buildTypes {
        debug { applicationIdSuffix = ".debug" }
        release {
            vcsInfo.include = false // The release page records the exact source and APK SHA-256.
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.getByName("personal")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-service:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")

    val composeBom = platform("androidx.compose:compose-bom:2024.10.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    debugImplementation("androidx.compose.ui:ui-tooling")

    // Local storage — the ring's history is destructive-read, so it must land here durably.
    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    ksp("androidx.room:room-compiler:2.6.1")

    // "Google Health format" = Health Connect.
    implementation("androidx.health.connect:connect-client:1.1.0")

    implementation("androidx.work:work-runtime-ktx:2.9.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    testImplementation("junit:junit:4.13.2")
    // The real org.json on the test classpath, so backup encoding is tested against the same
    // library Android ships rather than against android.jar's empty stubs.
    testImplementation("org.json:json:20240303")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.8.1")
}
