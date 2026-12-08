import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Release signing is optional: drop a keystore.properties next to this module
// (see keystore.properties.example) and `assembleRelease` produces a signed APK.
// Without it, use `assembleDebug` for a locally installable build.
val keystorePropsFile = rootProject.file("keystore.properties")
val keystoreProps = Properties().apply {
    if (keystorePropsFile.exists()) keystorePropsFile.inputStream().use { load(it) }
}

android {
    namespace = "app.e2ee.chat"
    compileSdk = 36
    buildToolsVersion = "36.1.0"
    ndkVersion = "27.2.12479018"

    defaultConfig {
        applicationId = "app.e2ee.chat"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"

        // Empty by default: the setup screen asks the user for the relay URL.
        buildConfigField("String", "RELAY_URL", "\"${project.findProperty("relayUrl") ?: ""}\"")

        // Client-side ceiling for attachments. 60 MiB keeps a single upload
        // comfortably under Cloudflare's 100 MB per-request limit, which only
        // applies when the relay is behind Cloudflare. On a public VPS with a
        // direct TLS terminator, raise it and match ATTACHMENT_MAX_BYTES:
        //   gradle :app:assembleRelease -PmaxUploadMb=500
        buildConfigField(
            "int",
            "MAX_UPLOAD_MB",
            (project.findProperty("maxUploadMb") as String? ?: "60"),
        )

        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
    }

    signingConfigs {
        if (keystoreProps.isNotEmpty()) {
            create("release") {
                storeFile = file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            if (keystoreProps.isNotEmpty()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true
    }

    kotlin {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        }
    }

    packaging {
        resources.excludes += setOf(
            "/META-INF/{AL2.0,LGPL2.1}",
            "/META-INF/DEPENDENCIES",
            // libsignal-client ships desktop natives inside its jar resources.
            // They are useless on Android and would add ~290 MB to the APK.
            "**/*.dylib",
            "**/*.dll",
            "libsignal_jni_*.so",
        )
        // The testing .so doubles the payload and is never used at runtime.
        jniLibs.excludes += "**/libsignal_jni_testing.so"
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

dependencies {
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")

    implementation("org.signal:libsignal-android:0.86.5")

    implementation(platform("androidx.compose:compose-bom:2025.04.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.0")
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.work:work-runtime-ktx:2.9.1")

    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.squareup.okhttp3:okhttp-sse:4.12.0")

    // QR: pure Java, no Google services dependency.
    implementation("com.google.zxing:core:3.5.3")
    val cameraX = "1.4.2"
    implementation("androidx.camera:camera-core:$cameraX")
    implementation("androidx.camera:camera-camera2:$cameraX")
    implementation("androidx.camera:camera-lifecycle:$cameraX")
    implementation("androidx.camera:camera-view:$cameraX")
}
