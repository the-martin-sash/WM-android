import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val appVersionName = "0.5.0"
val appVersionCode = 5

// Made by CI from the repository secrets; without it the APK gets the debug key
val signing = rootProject.file("keystore.properties").takeIf { it.exists() }?.let { f ->
    Properties().apply { f.inputStream().use { load(it) } }
}

android {
    namespace = "app.wm.android"
    compileSdk = 36
    ndkVersion = "29.0.14206865"

    defaultConfig {
        applicationId = "app.wm.android"
        minSdk = 24
        targetSdk = 35
        versionCode = appVersionCode
        versionName = appVersionName
        // number of the CI run for a test build, 0 for a release
        buildConfigField("int", "TEST_BUILD", System.getenv("WM_TEST_BUILD")?.toIntOrNull()?.toString() ?: "0")
    }

    signingConfigs {
        if (signing != null) create("release") {
            storeFile = rootProject.file(signing.getProperty("storeFile"))
            storePassword = signing.getProperty("storePassword")
            keyAlias = signing.getProperty("keyAlias")
            keyPassword = signing.getProperty("keyPassword")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    androidResources { localeFilters += listOf("en", "ru") }

    sourceSets["main"].assets.srcDir(rootProject.file("licenses"))
    externalNativeBuild { ndkBuild { path = file("src/main/cpp/Android.mk") } }
    packaging {
        jniLibs {
            // usque and opera-proxy are programs: they have to be files on disk
            useLegacyPackaging = true
            // a 32-bit x86 phone would get the app without its programs
            excludes += "lib/x86/**"
            keepDebugSymbols += setOf("**/libusque.so", "**/libopera.so", "**/libawg.so")
        }
    }
    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a", "x86_64")
            isUniversalApk = true
        }
    }
    applicationVariants.all {
        outputs.all {
            val o = this as com.android.build.gradle.internal.api.BaseVariantOutputImpl
            o.outputFileName = "WM-v$appVersionName-${o.getFilter("ABI") ?: "universal"}.apk"
        }
    }
}

kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_17) } }

dependencies {
    implementation(project(":engine"))
    implementation(platform("androidx.compose:compose-bom:2026.01.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.12.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
}
