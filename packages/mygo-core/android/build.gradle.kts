// The mygocore package's Kotlin for Android: a library module the Asuka CLI
// builds into the apps that import the package. Its Kotlin is in its
// namespace; its dependencies (Maven's) go here, its permissions and
// services in src/main/AndroidManifest.xml.
//
// compileSdk (36), minSdk (24), Java 17 and core library desugaring are set
// by the Asuka host's settings.gradle.kts for every native package module, so
// they are deliberately not repeated here.
plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "mygo_core"

    // The NDK the Asuka CLI builds the app's Go libraries with, when it says.
    providers.gradleProperty("asukaNdkVersion").orNull?.let { ndkVersion = it }

    defaultConfig {
        consumerProguardFiles("consumer-rules.pro")
        externalNativeBuild {
            cmake {
                // libmygojni.so: the thin JNI shim over libmygoplugin.so (Go c-shared),
                // which ships for all three ABIs under src/main/jniLibs/<abi>/.
                abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64")
                arguments += listOf("-DANDROID_STL=none")
            }
        }
    }

    testOptions {
        // Match production compileSdk/targetSdk so androidTest runs in the real
        // Android 16 untrusted_app SELinux domain (not legacy untrusted_app_25).
        targetSdk = 36
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/jni/CMakeLists.txt")
            // The SDK's CMake when installed, else any newer one on PATH.
            version = "3.22.1+"
        }
    }
}

dependencies {
    // Media3, at Asuka 0.3.3's own version (its Video element's).
    implementation("androidx.media3:media3-exoplayer:1.11.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.11.1")
    implementation("androidx.media3:media3-exoplayer-dash:1.11.1")
    implementation("androidx.media3:media3-datasource-okhttp:1.11.1")
    implementation("androidx.media3:media3-session:1.11.1")

    implementation("com.squareup.okhttp3:okhttp:5.4.0")
    implementation("androidx.webkit:webkit:1.14.0")
    implementation("androidx.browser:browser:1.8.0")
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.appcompat:appcompat:1.7.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-guava:1.10.2")

    // Native Material 3 Expressive UI modules (src/main/kotlin/mygo_core/ui), at
    // Asuka 0.3.3's own Material / RecyclerView versions.
    implementation("com.google.android.material:material:1.14.0")
    implementation("androidx.dynamicanimation:dynamicanimation:1.1.0")
    implementation("androidx.recyclerview:recyclerview:1.4.0")

    // JVM unit tests (src/test): Android's stubs answer defaults, so org.json
    // (part of android.jar) comes from its reference implementation.
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
}
