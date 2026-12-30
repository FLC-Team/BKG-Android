plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
}

val splitApks = providers.gradleProperty("bkSplitApks").orNull.toBoolean()
val devRelease = providers.gradleProperty("bkDevRelease").orNull.toBoolean()

android {
    namespace = "cn.flc.bk"
    compileSdk = 35
    ndkVersion = "27.2.12479018"
    defaultConfig {
        applicationId = "cn.flc.betterkugou"
        minSdk = 26
        targetSdk = 35
        versionCode = 90
        versionName = "0.90.1-pre1"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        if (!splitApks) ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
    }
    if (splitApks) {
        splits.abi {
            isEnable = true
            reset()
            include("arm64-v8a", "x86_64")
            isUniversalApk = true
        }
    }
    // The universal split also picks up ABIs from JNA that have no Rust core.
    packaging.jniLibs.excludes += listOf("armeabi", "armeabi-v7a", "x86", "mips", "mips64")
        .map { "**/$it/*.so" }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Only opt-in development builds may upgrade an existing debug installation.
            if (devRelease) signingConfig = signingConfigs.getByName("debug")
        }
    }
    sourceSets["main"].apply {
        java.srcDir(layout.buildDirectory.dir("native/kotlin"))
        jniLibs.srcDir(layout.buildDirectory.dir("native/jniLibs"))
    }
    buildFeatures { compose = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.window:window:1.3.0")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.room:room-ktx:2.6.1")
    ksp("androidx.room:room-compiler:2.6.1")
    implementation("androidx.media3:media3-exoplayer:1.5.0")
    implementation("androidx.media3:media3-session:1.5.0")
    implementation("io.coil-kt:coil-compose:2.7.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("net.java.dev.jna:jna:5.16.0@aar")
    implementation("com.google.zxing:core:3.5.3")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
}
