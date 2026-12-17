plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "dev.yglasses.app"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    defaultConfig {
        applicationId = "dev.yglasses"
        minSdk = 27 // Glass EE2: Android 8.1
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
        // Servidor por defecto: el host del emulador (10.0.2.2). En las gafas se cambia en tiempo de ejecución.
        buildConfigField("String", "DEFAULT_SERVER_URL", "\"ws://10.0.2.2:8000/ws\"")
    }
    buildFeatures {
        buildConfig = true
        viewBinding = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    // Los tests JVM tocan android.util.Log (vía AndroidSpeaker no, pero por si acaso): stubs que devuelven 0.
    testOptions { unitTests.isReturnDefaultValues = true }
}

dependencies {
    implementation(project(":core"))
    implementation(project(":client"))
    implementation(project(":capture"))
    implementation(project(":scanner"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.kotlinx.coroutines.android)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}
