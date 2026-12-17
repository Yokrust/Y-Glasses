pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "yglasses"

include(":core")     // Kotlin puro: contratos, modelos del protocolo y controlador
include(":client")   // Kotlin puro: WebSocket (OkHttp) que implementa el protocolo v1
include(":capture")  // Android: cámara (Camera2) y micrófono (AudioRecord)
include(":app")      // Android: HUD, gestos, TTS e integración
include(":scanner")  // Kotlin puro: lectura de QR / códigos de barras (ZXing) y clasificación
