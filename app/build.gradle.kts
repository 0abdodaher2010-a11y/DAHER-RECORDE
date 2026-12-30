plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.daher.recorder"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.daher.recorder"
        minSdk = 23
        targetSdk = 35
        versionCode = 6
        versionName = "1.5"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
}

dependencies {
    implementation("com.google.android.gms:play-services-ads:24.9.0")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test.uiautomator:uiautomator:2.3.0")
}

// An APK without MainActivity still builds, installs, and then crashes on launch.
// This happened when the source file did not end in ".kt", so fail the build instead.
val checkSources by tasks.registering {
    val sources = layout.projectDirectory.dir("src/main/java").asFile
    doLast {
        check(sources.resolve("com/daher/recorder/MainActivity.kt").isFile) {
            "MainActivity.kt is missing from its package folder"
        }
        val bad = sources.walkTopDown().filter { it.isFile && it.extension !in setOf("kt", "java") }.toList()
        check(bad.isEmpty()) { "Files the compiler would silently ignore: $bad" }
    }
}
tasks.named("preBuild") { dependsOn(checkSources) }
