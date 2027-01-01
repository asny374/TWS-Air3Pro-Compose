plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val releaseKeystorePath = System.getenv("KEYSTORE_FILE").orEmpty()
val releaseKeystorePass = System.getenv("KEYSTORE_PASS").orEmpty()
val releaseKeyAlias = System.getenv("KEYSTORE_ALIAS").takeUnless { it.isNullOrBlank() } ?: "twsair3pro"
val releaseKeyPass = System.getenv("KEY_PASS").takeUnless { it.isNullOrBlank() } ?: releaseKeystorePass
val releaseKeystoreFile = if (releaseKeystorePath.isNotBlank()) file(releaseKeystorePath) else null
val hasValidReleaseSigning = releaseKeystoreFile != null &&
    releaseKeystoreFile.exists() &&
    releaseKeystorePass.isNotBlank() &&
    releaseKeyAlias.isNotBlank() &&
    releaseKeyPass.isNotBlank()

android {
    namespace = "com.asny374.twsair3pro"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.asny374.twsair3pro"
        minSdk = 31
        targetSdk = 35
        versionCode = System.getenv("VERSION_CODE")?.toIntOrNull() ?: 11
        versionName = System.getenv("VERSION_NAME") ?: "1.1.8"
    }

    signingConfigs {
        create("release") {
            if (hasValidReleaseSigning) {
                storeFile = releaseKeystoreFile
                storePassword = releaseKeystorePass
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPass
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            if (hasValidReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        debug {
            isMinifyEnabled = false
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

    lint {
        abortOnError = true
        checkReleaseBuilds = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

// 条目 13：执行任何 Release 打包任务或显式开启 REQUIRE_RELEASE_SIGNING 时，缺失有效签名配置直接报错失败，禁止静默产出未签名 APK
gradle.taskGraph.whenReady {
    val buildingRelease = allTasks.any {
        it.name.equals("assembleRelease", ignoreCase = true) ||
            it.name.equals("packageRelease", ignoreCase = true) ||
            it.name.equals("bundleRelease", ignoreCase = true)
    }
    if ((buildingRelease || System.getenv("REQUIRE_RELEASE_SIGNING") == "true") && !hasValidReleaseSigning) {
        throw GradleException(
            "Release build requires valid signing configuration (KEYSTORE_FILE / KEYSTORE_PASS / KEYSTORE_ALIAS); refusing to produce app-release-unsigned.apk"
        )
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.10.01")
    implementation(composeBom)

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.material3:material3")

    testImplementation("junit:junit:4.13.2")
}
