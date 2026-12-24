import java.util.Base64
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Local persistent signing fallback: ~/.config/axonkey-mobile/signing.properties
// Environment variables always take precedence (used by CI).
val localSigningProps = Properties().apply {
    val propsFile = File(System.getProperty("user.home"), ".config/axonkey-mobile/signing.properties")
    if (propsFile.isFile) {
        propsFile.inputStream().use { load(it) }
    }
}

val envKeystorePath = System.getenv("ANDROID_KEYSTORE_PATH")?.trim().orEmpty()
val localKeystorePath = localSigningProps.getProperty("storeFile")?.trim().orEmpty()
val releaseKeystoreB64 = System.getenv("ANDROID_KEYSTORE_BASE64")?.trim().orEmpty()
val releaseKeystorePass = System.getenv("ANDROID_KEYSTORE_PASSWORD")?.trim().orEmpty()
    .ifEmpty { localSigningProps.getProperty("storePassword")?.trim().orEmpty() }
val releaseKeyAlias = System.getenv("ANDROID_KEY_ALIAS")?.trim().orEmpty()
    .ifEmpty { localSigningProps.getProperty("keyAlias")?.trim().orEmpty() }
val releaseKeyPass = System.getenv("ANDROID_KEY_PASSWORD")?.trim().orEmpty()
    .ifEmpty { localSigningProps.getProperty("keyPassword")?.trim().orEmpty() }

val resolvedKeystoreFile: File? = when {
    envKeystorePath.isNotEmpty() && File(envKeystorePath).isFile -> File(envKeystorePath)
    releaseKeystoreB64.isNotEmpty() -> {
        val decoded = Base64.getDecoder().decode(releaseKeystoreB64)
        val tmpFile = layout.buildDirectory.file("tmp/signing/release.jks").get().asFile
        tmpFile.parentFile.mkdirs()
        tmpFile.writeBytes(decoded)
        tmpFile
    }
    localKeystorePath.isNotEmpty() && File(localKeystorePath).isFile -> File(localKeystorePath)
    else -> null
}

val hasReleaseSigning =
    resolvedKeystoreFile != null &&
        releaseKeystorePass.isNotEmpty() &&
        releaseKeyAlias.isNotEmpty() &&
        releaseKeyPass.isNotEmpty()

android {
    namespace = "com.axonkey.mobile"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.axonkey.mobile"
        minSdk = 26
        targetSdk = 35
        versionCode = 6
        versionName = "0.2.4-rc.1"
    }

    buildFeatures {
        buildConfig = true
    }

    flavorDimensions += "edition"

    productFlavors {
        create("standard") {
            dimension = "edition"
            buildConfigField("String", "RELEASE_CHANNEL", "\"universal\"")
            buildConfigField("String", "EDITION_LABEL", "\"\"")
            buildConfigField("boolean", "REAR_DISPLAY_ENABLED", "false")
        }
        create("xiaomiRear") {
            dimension = "edition"
            buildConfigField("String", "RELEASE_CHANNEL", "\"xiaomi-rear\"")
            buildConfigField("String", "EDITION_LABEL", "\"小米背屏专版 (Root)\"")
            buildConfigField("boolean", "REAR_DISPLAY_ENABLED", "true")
            proguardFile("proguard-rules-xiaomi-rear.pro")
        }
    }

    androidResources {
        localeFilters += listOf("zh", "en")
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = resolvedKeystoreFile
                storePassword = releaseKeystorePass
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPass
            }
        }
    }

    buildTypes {
        debug {
            val debugSuffix = (project.findProperty("debugAppIdSuffix") as? String)?.trim().orEmpty()
            if (debugSuffix.isNotEmpty()) {
                applicationIdSuffix = debugSuffix
                versionNameSuffix = debugSuffix
            }
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = if (hasReleaseSigning) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
        }
    }

    packaging {
        resources {
            excludes += setOf(
                "DebugProbesKt.bin",
                "kotlin-tooling-metadata.json",
                "kotlin/**",
                "META-INF/*.version",
                "META-INF/androidx.*",
                "META-INF/com.google.android.material_*",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "META-INF/AL2.0",
                "META-INF/LGPL2.1",
                "okhttp3/internal/publicsuffix/*"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.webkit:webkit:1.12.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0") {
        isTransitive = false
    }
    implementation("com.google.zxing:core:3.5.3")
}
