import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.serialization) // ficha del inventario (inventory/)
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

    // Firma de release: glass/keystore.properties (gitignored) o variables de entorno YG_KEYSTORE_*.
    // Cómo crear el keystore: docs/glass-ee2-setup.md, sección "Firma de release".
    // Sin keystore, la release se firma con la clave debug y Gradle lo avisa (tarea warnReleaseSigning).
    signingConfigs {
        val props = Properties()
        providers.fileContents(rootProject.layout.projectDirectory.file("keystore.properties"))
            .asText.orNull?.let { props.load(it.reader()) }
        fun setting(key: String, env: String): String? =
            props.getProperty(key)?.takeIf { it.isNotBlank() }
                ?: providers.environmentVariable(env).orNull?.takeIf { it.isNotBlank() }

        val storePath = setting("storeFile", "YG_KEYSTORE_FILE")
        if (storePath != null) {
            create("release") {
                storeFile = rootProject.file(storePath) // relativa a glass/ o absoluta
                storePassword = setting("storePassword", "YG_KEYSTORE_PASSWORD")
                keyAlias = setting("keyAlias", "YG_KEY_ALIAS")
                keyPassword = setting("keyPassword", "YG_KEY_PASSWORD")
                    ?: setting("storePassword", "YG_KEYSTORE_PASSWORD") // PKCS12: la misma
            }
        }
    }

    buildTypes {
        release {
            // R8: reduce y ofusca código y quita recursos no usados. Reglas en proguard-rules.pro.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }
}

// Aviso visible en cada assembleRelease (también con la caché de configuración) si se firma con la clave debug.
val releaseSigningWarning: String? = if (android.signingConfigs.findByName("release") == null) {
    """
    |AVISO: la APK release está firmada con la clave DEBUG (no hay glass/keystore.properties ni YG_KEYSTORE_FILE).
    |  Vale para probar en tus gafas, pero no para distribuirla: otra máquina tendrá otra clave debug y
    |  no podrá actualizarla sin desinstalar. Ver docs/glass-ee2-setup.md, "Firma de release".
    """.trimMargin()
} else null
val warnReleaseSigning = tasks.register("warnReleaseSigning") {
    group = "verification"
    description = "Avisa si la release se firma con la clave debug."
    val message = releaseSigningWarning
    onlyIf { message != null }
    doLast { logger.warn(message) }
}
tasks.matching { it.name == "assembleRelease" || it.name == "bundleRelease" }.configureEach {
    finalizedBy(warnReleaseSigning)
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
    implementation(libs.okhttp) // API REST del inventario
    implementation(libs.kotlinx.serialization.json)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
}
