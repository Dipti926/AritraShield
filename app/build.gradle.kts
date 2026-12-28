import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
}

val signingPropsFile = rootProject.file("app/signing/signing.properties")
val signingProps = Properties().apply {
    if (signingPropsFile.exists()) {
        signingPropsFile.inputStream().use { load(it) }
    }
}

val resolvedKeystorePath: String? =
    System.getenv("ARITRASHIELD_KEYSTORE_PATH")?.takeIf { it.isNotBlank() }
        ?: signingProps.getProperty("storeFile")
val resolvedKeystoreFile = resolvedKeystorePath?.let { path ->
    val f = file(path)
    if (f.exists()) f else rootProject.file(path)
}?.takeIf { it.exists() }
val resolvedStorePassword: String? =
    System.getenv("ARITRASHIELD_KEYSTORE_PASSWORD")?.takeIf { it.isNotBlank() }
        ?: signingProps.getProperty("storePassword")
val resolvedKeyAlias: String? =
    System.getenv("ARITRASHIELD_KEY_ALIAS")?.takeIf { it.isNotBlank() }
        ?: signingProps.getProperty("keyAlias")
val resolvedKeyPassword: String? =
    System.getenv("ARITRASHIELD_KEY_PASSWORD")?.takeIf { it.isNotBlank() }
        ?: signingProps.getProperty("keyPassword")

val hasPersistentSigning = resolvedKeystoreFile != null &&
    !resolvedStorePassword.isNullOrBlank() &&
    !resolvedKeyAlias.isNullOrBlank() &&
    !resolvedKeyPassword.isNullOrBlank()

android {
    namespace = "com.aritrashield.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.aritrashield.app"
        minSdk = 26
        targetSdk = 35
        versionCode = 5
        versionName = "2.2.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables {
            useSupportLibrary = true
        }

        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64")
        }
        externalNativeBuild {
            ndkBuild {
                targets += "hev-socks5-tunnel"
            }
        }
    }

    ndkVersion = "29.0.14206865"

    externalNativeBuild {
        ndkBuild {
            path = file("src/main/jni/Android.mk")
        }
    }

    signingConfigs {
        if (hasPersistentSigning) {
            create("aritrashield") {
                storeFile = resolvedKeystoreFile
                storePassword = resolvedStorePassword
                keyAlias = resolvedKeyAlias
                keyPassword = resolvedKeyPassword
                enableV1Signing = true
                enableV2Signing = true
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = if (hasPersistentSigning) {
                signingConfigs.getByName("aritrashield")
            } else {
                signingConfigs.getByName("debug")
            }
        }
        debug {
            applicationIdSuffix = ""
            isDebuggable = true
            if (hasPersistentSigning) {
                signingConfig = signingConfigs.getByName("aritrashield")
            }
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
        buildConfig = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
        jniLibs {
            useLegacyPackaging = true
        }
    }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.navigation.compose)

    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    implementation(libs.androidx.datastore.preferences)
    implementation(libs.coil.compose)

    implementation(libs.shizuku.api)
    implementation(libs.shizuku.provider)

    implementation(libs.kotlinx.coroutines.android)

    debugImplementation(libs.androidx.compose.ui.tooling)
}
