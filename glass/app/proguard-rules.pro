# Reglas de R8 para la build de release de Y-Glasses (glass/app).
#
# Contexto: OkHttp 5, Okio, kotlinx.serialization, kotlinx.coroutines y AndroidX ya traen sus
# propias reglas dentro del AAR/JAR (META-INF/proguard y META-INF/com.android.tools/r8), y R8 las
# aplica solas. Aquí solo va lo que esas reglas no cubren o lo que queremos dejar explícito para
# que un cambio de versión no nos rompa la app sin avisar. Verificación: docs/glass-ee2-setup.md,
# sección "Comprobar la release con apkanalyzer".

# ---- Trazas legibles -----------------------------------------------------------------------------
# Mantiene números de línea; el nombre del fichero se oculta. Para desofuscar una traza de la Glass:
#   retrace app/build/outputs/mapping/release/mapping.txt traza.txt
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# ---- kotlinx.serialization (ProtocolCodec en :client) --------------------------------------------
# El plugin del compilador genera los serializers; las reglas que trae la librería ya los conservan.
# Las repetimos para nuestro paquete, según la guía oficial
# (https://github.com/Kotlin/kotlinx.serialization#android), por si alguien llama a
# serializer<T>() de forma no intrínseca o por reflexión (Class.serializer()).
-keepattributes RuntimeVisibleAnnotations,AnnotationDefault,InnerClasses,Signature

# Ojo: en "class dev.yglasses.**" el comodín <1> es solo lo que va detrás de "dev.yglasses.".
-if @kotlinx.serialization.Serializable class dev.yglasses.**
-keepclassmembers class dev.yglasses.<1> {
    static dev.yglasses.<1>$Companion Companion;
}
-if @kotlinx.serialization.Serializable class dev.yglasses.** {
    static **$* *;
}
-keepclassmembers class <2>$<3> {
    kotlinx.serialization.KSerializer serializer(...);
}
-if @kotlinx.serialization.Serializable class dev.yglasses.** {
    public static ** INSTANCE;
}
-keepclassmembers class dev.yglasses.<1> {
    public static dev.yglasses.<1> INSTANCE;
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class dev.yglasses.**$$serializer { *; }

# ---- OkHttp / Okio -------------------------------------------------------------------------------
# OkHttp 5 y Okio 3 traen sus reglas. OkHttp busca por reflexión plataformas TLS opcionales
# (Conscrypt, BouncyCastle, OpenJSSE) que no incluimos: silenciamos esos avisos, como recomienda
# https://square.github.io/okhttp/features/r8_proguard/
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-dontwarn okhttp3.internal.platform.**

# ---- Nombres que se ven en el log ----------------------------------------------------------------
# La app pasa a OkHttpGlassLink un `log` que escribe con el tag YG.Link (todos los tags son YG.*).
# Por defecto, sin ese parámetro, registra con java.util.logging:
# Logger.getLogger(OkHttpGlassLink::class.java.name), y en Android el tag sale del nombre del logger;
# si R8 renombrase la clase, ese tag pasaría a ser algo como "a.b". Se conserva por si algún uso nuevo
# se olvida de pasar `log`.
-keepnames class dev.yglasses.client.OkHttpGlassLink

# ---- Clases que Android instancia por reflexión --------------------------------------------------
# Actividades y alias van en el manifiesto (AAPT2 genera sus reglas). ViewModel: la factoría por
# defecto de viewModels() usa el constructor por reflexión; lifecycle trae la regla, la dejamos
# explícita para nuestras clases.
-keepclassmembers class dev.yglasses.** extends androidx.lifecycle.ViewModel {
    <init>(...);
}

# ---- Camera2 / AudioRecord (:capture) ------------------------------------------------------------
# Son APIs del framework (no se reducen) y nuestras subclases de CameraDevice.StateCallback,
# CameraCaptureSession.StateCallback e ImageReader.OnImageAvailableListener se referencian
# directamente, así que R8 las conserva (renombradas). No hace falta ninguna regla: se comprueba
# con apkanalyzer tras cada cambio importante.
