// The Truly media library's Android side (TrulyMediaPlugin.kt; the user asked,
// 2026-10-21). Laid out as share_plus 13 is: AGP 9 builds Kotlin itself
// unless the app opts out with android.builtInKotlin=false, as the Flutter
// template (and All In One) does.
group = "org.unifiedhub.truly_media"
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
    namespace = "org.unifiedhub.truly_media"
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
        // ContextCompat, ActivityCompat, NotificationCompat, ServiceCompat.
        implementation("androidx.core:core:1.13.1")
        implementation("androidx.annotation:annotation:1.9.1")
        // MediaSaveChannel's toH264: the phone's own encoder (Transformer).
        implementation("androidx.media3:media3-transformer:1.9.2")
        implementation("androidx.media3:media3-common:1.9.2")
        // shrinkVideo's smaller picture (Presentation).
        implementation("androidx.media3:media3-effect:1.9.2")
    }
}
