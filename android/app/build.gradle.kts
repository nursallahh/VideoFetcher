plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "io.github.nursallahh.videofetcher"
    compileSdk = 35

    defaultConfig {
        applicationId = "io.github.nursallahh.videofetcher"
        minSdk = 26
        targetSdk = 35
        versionCode = 19
        versionName = "0.13.0-android"
    }

    // "full" (varsayılan): youtubedl-android (yt-dlp, GPL-3.0) ile YouTube, Instagram, X, TikTok… sayfalarından
    // indirme. GitHub'da dağıtılır (Google Play hedeflenmiyor). "lite" yt-dlp içermez (ayrı uygulama olarak kurulur).
    flavorDimensions += "extractor"
    productFlavors {
        create("lite") { dimension = "extractor"; applicationIdSuffix = ".lite"; versionNameSuffix = "-lite" }
        create("full") {
            dimension = "extractor"
            isDefault = true
            ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64") }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
        }
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true; buildConfig = true }
    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
        jniLibs.useLegacyPackaging = true // youtubedl-android (full) yerel ikilileri dosya sistemine açılmalı
    }
    lint {
        abortOnError = true
        warningsAsErrors = false
    }
}

dependencies {
    implementation(project(":core"))
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.service)
    implementation(libs.androidx.webkit)
    implementation(libs.androidx.work.runtime)
    implementation(libs.androidx.biometric)
    implementation(libs.okhttp)
    implementation(libs.media3.transformer)
    implementation(libs.media3.effect)
    implementation(libs.media3.common)
    // Uygulama içi oynatıcı
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.ui)
    // Kalite önizleme (sayfadaki HLS / DASH akışını indirmeden oynatma)
    implementation(libs.media3.exoplayer.hls)
    implementation(libs.media3.exoplayer.dash)
    // TV'ye yansıtma (Chromecast / Google TV)
    implementation(libs.cast.framework)
    implementation(libs.androidx.mediarouter)
    "fullImplementation"(libs.youtubedl.library)
    "fullImplementation"(libs.youtubedl.ffmpeg)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.material3)
    debugImplementation(libs.compose.ui.tooling)
    testImplementation(libs.junit)
}
