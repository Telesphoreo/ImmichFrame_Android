import java.util.Properties
import java.io.FileInputStream
plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    signingConfigs {
        create("Release") {
            val propertiesFile = rootProject.file("signing.properties")
            if (propertiesFile.exists()) {
                val properties = Properties()
                properties.load(FileInputStream(propertiesFile))

                storeFile = file(properties["KEYSTORE_FILE"] as String)
                storePassword = properties["KEYSTORE_PASSWORD"] as String
                keyAlias = properties["KEY_ALIAS"] as String
                keyPassword = properties["KEY_PASSWORD"] as String
            } else {
                println("signing.properties not found: release builds will be unsigned")
            }
        }
    }
    namespace = "com.immichframe.immichframe"
    compileSdk {
        version = release(37) {
            minorApiLevel = 1
        }
    }

    defaultConfig {
        applicationId = "com.immichframe.immichframe"
        minSdk = 23
        targetSdk = 37
        // CI sets VERSION_CODE from its run number, so every build is newer than the last and
        // the in-app updater can compare releases (tagged build-<versionCode>) by number.
        versionCode = (System.getenv("VERSION_CODE") ?: "52").toInt()
        versionName = System.getenv("VERSION_NAME") ?: "1.0.$versionCode"
        // Where the in-app updater looks for new builds (GitHub "owner/repo")
        buildConfigField("String", "UPDATE_REPO", "\"Telesphoreo/ImmichFrame_Android\"")
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // Without signing.properties (e.g. CI's build job, which never sees the key) this
            // produces app-release-unsigned.apk, signed later by a separate job
            if (rootProject.file("signing.properties").exists()) {
                signingConfig = signingConfigs.getByName("Release")
            }
        }
    }
    compileOptions {
        // java.time (for the web client's date formats) on Android 6
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        buildConfig = true
        compose = true
    }
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    coreLibraryDesugaring(libs.desugar.jdk.libs)
    implementation(libs.androidx.core.ktx)
    // Pinned for minSdk 23: newer emoji2 (pulled in by appcompat) requires API 24
    constraints {
        implementation(libs.androidx.emoji2) { version { strictly(libs.versions.emoji2.get()) } }
        implementation(libs.androidx.emoji2.views.helper) { version { strictly(libs.versions.emoji2.get()) } }
    }
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    debugImplementation(libs.androidx.ui.tooling)
    implementation(libs.androidx.foundation)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.okhttp)
    implementation(libs.androidx.exifinterface)
    implementation(libs.zxing.core)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.swiperefreshlayout)
    implementation(libs.retrofit)
    implementation(libs.retrofitgson)
    implementation(libs.nanohttpd)
    implementation(libs.androidx.preference)
}