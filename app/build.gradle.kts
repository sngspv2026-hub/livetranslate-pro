plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt)
}

android {
    namespace = "com.livetranslate.pro"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.livetranslate.pro"
        minSdk = 26
        targetSdk = 35
        versionCode = 5
        versionName = "2.2.0"

        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // Models in assets/models/ are unpacked via assets.open() to filesDir/models/ (never openFd),
    // so ZIP DEFLATE compression saves ~300 MB of APK download size while unpacked flash files stay full-speed mmap!
    androidResources {
        noCompress += listOf("wav")
    }

    flavorDimensions += "network"
    productFlavors {
        create("standard") {
            dimension = "network"
            isDefault = true
        }
        create("offlineOnly") {
            dimension = "network"
            applicationIdSuffix = ".offline"
            versionNameSuffix = "-offline"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.getByName("debug")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        create("benchmark") {
            initWith(buildTypes.getByName("release"))
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += listOf("release")
            isDebuggable = false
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
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
        jniLibs {
            pickFirsts += "**/libonnxruntime.so"
            pickFirsts += "**/libc++_shared.so"
        }
    }
}

dependencies {
    implementation(project(":core-common"))
    implementation(project(":core-designsystem"))
    implementation(project(":core-audio"))
    implementation(project(":core-glossary"))
    implementation(project(":core-packs"))
    implementation(project(":core-asr"))
    implementation(project(":core-mt"))
    implementation(project(":core-tts"))
    implementation(project(":core-pipeline"))
    implementation(project(":feature-live"))
    implementation(project(":feature-history"))
    implementation(project(":feature-glossary"))
    implementation(project(":feature-packs"))
    implementation(project(":feature-settings"))
    implementation(project(":feature-diagnostics"))
    implementation(project(":feature-onboarding"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.hilt.navigation.compose)
    implementation(libs.androidx.profileinstaller)
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.espresso.core)
}
