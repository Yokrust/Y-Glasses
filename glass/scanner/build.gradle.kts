plugins {
    alias(libs.plugins.kotlin.jvm)
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    // ZXing core (Apache-2.0): Java puro, funciona igual en la JVM y en Android 8.1.
    implementation(libs.zxing.core)
    testImplementation(libs.kotlin.test)
}

tasks.test {
    // Los tests de rendimiento imprimen los tiempos de decodificación.
    testLogging { showStandardStreams = true }
}
