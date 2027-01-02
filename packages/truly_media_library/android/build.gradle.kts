// The phone's photo, video and audio library, Android side
// (TrulyMediaLibraryPlugin.kt; out of truly_media, the user asked,
// 2026-10-26). Laid out as truly_media's: AGP 9 builds Kotlin itself
// unless the app opts out with android.builtInKotlin=false, as the Flutter
// template (and All In One) does.
group = "org.unifiedhub.truly_media_library"
version = "1.0"

buildscript {
    val kotlinVersion = "2.2.0"

    repositories {
        google()
        mavenCentral()
    }

    dependencies {
        classpath("com.android.tools.build:gradle:8.12.1")
        classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:$kotlinVersion")
    }
}

allprojects {
    repositories {
        google()
        mavenCentral()
    }
}

plugins {
    id("com.android.library")
}

val agpMajor = com.android.Version.ANDROID_GRADLE_PLUGIN_VERSION.substringBefore('.').toInt()

val builtInKotlinEnabled =
    agpMajor >= 9 &&
        (providers.gradleProperty("android.builtInKotlin").orNull?.toBoolean() ?: true)

if (!builtInKotlinEnabled) {
    apply(plugin = "org.jetbrains.kotlin.android")
}

project.extensions.configure(org.jetbrains.kotlin.gradle.dsl.KotlinAndroidProjectExtension::class.java) {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
    }
}

android {
    namespace = "org.unifiedhub.truly_media_library"
    // As All In One (client/android/app/build.gradle.kts).
    compileSdk = 37

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    defaultConfig {
        minSdk = 24
    }

    lint {
        disable.add("InvalidPackage")
    }

    dependencies {
        // ContextCompat, ActivityCompat.
        implementation("androidx.core:core:1.13.1")
        implementation("androidx.annotation:annotation:1.9.1")
    }
}
