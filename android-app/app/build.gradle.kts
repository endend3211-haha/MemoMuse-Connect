import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val localSigning = Properties().apply {
    val propFile = rootProject.file("signing/local-signing.properties")
    if (propFile.exists()) {
        propFile.inputStream().use { load(it) }
    } else {
        setProperty("localStorePassword", "glasseslocal")
    }
}

android {
    namespace = "com.mcnext.museglasses"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.mcnext.museglasses"
        minSdk = 33
        targetSdk = 36
        versionCode = 1
        versionName = "1.0.0"
    }

    signingConfigs {
        create("release") {
            storeFile = rootProject.file("signing/glasses-local.jks")
            storePassword = localSigning.getProperty("localStorePassword", "glasseslocal")
            keyAlias = "glasseslocal"
            keyPassword = localSigning.getProperty("localStorePassword", "glasseslocal")
        }
    }

    buildTypes {
        getByName("release") {
            isDebuggable = false
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
        }
        getByName("debug") {
            isDebuggable = true
            signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.json:json:20240303")

    testImplementation("junit:junit:4.13.2")
}
