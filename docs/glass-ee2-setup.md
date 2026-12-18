# Puesta en marcha de unas Google Glass EE2 con Y-Glasses

Guía para el día en que lleguen las gafas: qué comprobar al comprarlas, cómo prepararlas, instalar la
app y conectarla al servidor. Revisada el **17-dic-2026** contra la documentación oficial de Google.

**Cómo leer esta guía.** Cada paso cita su fuente oficial entre corchetes. Lo que no aparece en
ninguna fuente oficial lleva la marca **(no verificado)**: es conocimiento general de Android o de la
comunidad, y hay que confirmarlo con las gafas en la mano.

Fuentes (abreviaturas):

| Abreviatura | Página |
|---|---|
| **[FAQ-fin]** | [Glass Enterprise Edition announcement FAQ](https://support.google.com/glass-enterprise/customer/answer/13417888) |
| **[Specs]** | [Tech specs](https://support.google.com/glass-enterprise/customer/answer/9220200) |
| **[Empezar]** | [Get started with Glass Enterprise Edition 2](https://support.google.com/glass-enterprise/customer/answer/9220199) |
| **[Seguridad]** | [Safety and regulatory](https://support.google.com/glass-enterprise/customer/answer/9324122) |
| **[Launcher]** | [Use the Glass launcher](https://support.google.com/glass-enterprise/customer/answer/10427908) |
| **[QR-prov]** | [Provision the device using a QR code](https://support.google.com/glass-enterprise/customer/answer/10427910) |
| **[Ajustes]** | [Manage settings](https://support.google.com/glass-enterprise/customer/answer/10012453) |
| **[Wi-Fi]** | [Connect to Wi-Fi networks](https://support.google.com/glass-enterprise/customer/answer/10012742) |
| **[Apps]** | [Add apps](https://support.google.com/glass-enterprise/customer/answer/10426551) |
| **[OTA-HC]** | [Update the system software](https://support.google.com/glass-enterprise/customer/answer/10427100) |
| **[Reset]** | [Factory reset](https://support.google.com/glass-enterprise/customer/answer/9879873) |
| **[FFBM]** | [Exit Factory Boot Mode](https://support.google.com/glass-enterprise/customer/answer/10114429) |
| **[Dev-inicio]** | [Get started (desarrolladores)](https://developers.google.com/glass-enterprise/guides/get-started) |
| **[Integración]** | [Application integration](https://developers.google.com/glass-enterprise/guides/application-integration) |
| **[Dedicado]** | [Dedicated devices](https://developers.google.com/glass-enterprise/guides/dedicated-devices) |
| **[Provisión]** | [Provisioning and configuration](https://developers.google.com/glass-enterprise/guides/provisioning-and-configuration) |
| **[Entradas]** | [Inputs and sensors](https://developers.google.com/glass-enterprise/guides/inputs-sensors) |
| **[Conectividad]** | [Connectivity](https://developers.google.com/glass-enterprise/guides/connectivity) |
| **[Consejos]** | [Development tips](https://developers.google.com/glass-enterprise/guides/development-tips) |
| **[Imágenes]** | [System images](https://developers.google.com/glass-enterprise/downloads/system-images) |
| **[Notas]** | [Release notes](https://developers.google.com/glass-enterprise/downloads/release-notes) |
| **[OTA-dev]** | [OTA updates](https://developers.google.com/glass-enterprise/guides/ota-updates) |

---

## 0. Antes de nada: la EE2 ya no tiene soporte

- Google dejó de vender la Glass Enterprise Edition el 15-mar-2023 y dejó de darle soporte el
  15-sep-2023. No planea más actualizaciones de software. Prometió mantener las imágenes del sistema
  y las OTA "hasta al menos el 1-abr-2024" [FAQ-fin].
- Las páginas para desarrolladores siguen publicadas [Imágenes]. Sin embargo, el 17-dic-2026 las
  descargas de las imágenes (`storage.googleapis.com/ee2/...`) respondían **HTTP 403**. Así que
  **Android Flash Tool puede no funcionar ya (no verificado)**; ver la sección 11.
- La última imagen oficial es **`OPM1.221111.001`**, del 18-nov-2022 [Imágenes] [Notas]. El nombre
  del dispositivo para fastboot es `glass_v3` [Notas].
- Plataforma: Android 8.1 (API 27) basado en AOSP, sin Google Mobile Services ni Play Services
  [Dev-inicio]. Hardware: Snapdragon XR1, 3 GB de RAM, 32 GB de almacenamiento, pantalla de 640×360,
  cámara de 8 MP, Wi-Fi a/b/g/n/ac, Bluetooth 5.0, IP53, 46 g y batería de 800 mAh no reemplazable
  [Specs].

**Consecuencia práctica.** Si la Glass llega con una imagen modificada o con MDM, puede que no haya
forma oficial de devolverla al estado de fábrica. Por eso la checklist de compra es lo más importante
de esta guía.

---

## 1. Checklist de compra (Fase 5 del plan, ampliada)

### Lo que hay que pedir al vendedor antes de pagar

1. **Fotos del HUD en estos puntos de Ajustes:**
   - **About device**, con el *build ID* (en las versiones nuevas está dentro de *System*) [Ajustes].
   - Lo ideal es `OPM1.221111.001`. Si tiene otra build `OPM1.*`, es oficial pero antigua; desde
     `OPM1.210124.001` se puede actualizar por OTA [OTA-HC], si los servidores de Google siguen
     respondiendo **(no verificado en 2026)**.
   - Una build que no empiece por `OPM1` o `EE2-` indica una imagen no oficial.
2. **Pregunta directa: "¿Está dada de baja de su MDM y restablecida de fábrica?"**
   - Muchas unidades de segunda mano vienen de flotas con Proceedix, TeamViewer Frontline (antes
     Ubimax) o Augmentir.
   - Un *device owner* puede bloquear la depuración USB (`DISALLOW_DEBUGGING_FEATURES`) y el
     restablecimiento de fábrica (`DISALLOW_FACTORY_RESET`) [Integración].
   - Las vías oficiales para quitar la gestión son el borrado remoto desde el MDM, el restablecimiento
     desde Ajustes o reflashear [Reset].
   - Si el vendedor no tiene acceso a la consola del MDM y Ajustes está bloqueado, solo queda
     reflashear, que hoy puede no ser posible (sección 0).
3. **¿Al arrancar sale la pantalla de bienvenida ("Tap and hold to provision")?** Es la señal de que
   está restablecida de fábrica: el asistente solo aparece hasta que alguien lo completa o lo salta
   [Provisión].
4. **¿Arranca en el launcher normal de la Glass (el reloj) o en una app de empresa?** Si arranca en
   una app de empresa a pantalla completa (modo kiosco), casi seguro tiene MDM [Dedicado].
5. **¿Se ha abierto alguna vez? ¿Tiene reparaciones?**
   - Google no publica guías de desmontaje y pide no desmontarla [Seguridad].
   - El plan del proyecto indica tornillos **Torx T4** **(no verificado; no es una fuente oficial)**.
     Tornillos con marcas o sin cabeza indican que alguien la ha abierto.
6. **Bisagra:**
   - Debe abrir y cerrar con firmeza, sin holgura ni chasquidos.
   - El **botón de cámara está en la bisagra** [Specs]: pide un vídeo pulsándolo.
   - Plegada y sin cargar, la Glass se apaga sola a las 4 h; es normal [Integración].
7. **Accesorios:**
   - El cable USB-C original. La carga rápida necesita el cable incluido, y un cable de terceros debe
     transmitir datos, no solo cargar [Consejos] [Seguridad].
   - La montura o los lentes.
8. **Batería:** pide que la carguen y la dejen encendida un rato. La batería no se puede cambiar
   [Specs].
9. **Si puedes probarla en persona**, conecta tu portátil y ejecuta `tools/glass-doctor.sh`
   (sección 5). En un minuto te dice la build, el MDM, el estado del bootloader, la batería y la
   temperatura.

### Señales de alarma: no comprar, o negociar sabiendo el riesgo

- "No sé la contraseña" o "pide un PIN al arrancar". El *keyguard* con PIN existe en la EE2 [Notas].
- Arranca directamente en una app de empresa y no deja salir.
- La build no es `OPM1.*` y el vendedor no sabe de dónde sale.
- "Necesita reflashear" (sección 0).

---

## 2. Primer arranque

1. **Encender.** El botón de encendido está en la cara interior de la carcasa, hacia atrás, y hay que
   pulsarlo con firmeza. El LED blanco trasero se enciende al arrancar [Specs] [Empezar]. Si se
   cuelga, mantén pulsado el botón **15 s** para forzar el apagado [Specs].
2. **Pantalla de bienvenida (asistente de provisión)** [Provisión] [QR-prov]:
   - Con firmware `OPM1.210124.001` o posterior: **mantener pulsado** el touchpad *provisiona*, es
     decir, pide un QR de un MDM. **Un toque** lo *salta*.
   - En firmware más antiguo: un toque provisiona y deslizar hacia abajo lo salta.
   - **Para Y-Glasses, sáltalo.** Después vienen el idioma (solo en firmware reciente), los términos
     y la elección de actualizaciones automáticas de Google, y al final aparece el launcher de la
     Glass [QR-prov].
   - El asistente **solo sale una vez**: para repetirlo hay que restablecer de fábrica o reflashear
     [Provisión].
3. **Gestos del touchpad** (lado derecho, junto a la patilla) [Specs] [Entradas] [Notas]:

   | Gesto | Acción |
   |---|---|
   | Toque | Seleccionar o despertar la pantalla |
   | Deslizar adelante o atrás | Navegar |
   | Deslizar hacia abajo | Atrás o cancelar |
   | Deslizar hacia arriba con un dedo | Inicio (en el launcher y en Ajustes) |

---

## 3. Modo desarrollador y adb

Según la documentación oficial, la EE2 tiene una tarjeta **Developer options** en Ajustes, que en las
versiones recientes está dentro de **System**. En ella se activa la depuración USB y se puede pulsar
*Revoke USB debugging authorization* [Ajustes].

1. En la pantalla de inicio (el reloj), desliza **hacia atrás** hasta el resumen de Ajustes y toca
   [Launcher] [Dedicado].
2. Abre **System → Developer options** y activa **USB debugging** [Ajustes].
   - Si no ves *Developer options*: en otros Android se desbloquea tocando 7 veces el número de
     compilación. En la EE2 eso solo lo cuenta una guía de terceros, no Google **(no verificado)**.
   - Si la Glass tiene MDM, la depuración puede estar bloqueada [Integración].
3. Conecta el cable USB-C de datos al Mac. Necesitas `adb`; en este repo:

   ```bash
   cd glass && source tools/env.sh
   ```

4. Ejecuta `adb devices`.
   - Sale un aviso en el HUD: **toca para permitir la depuración USB** [Integración] [Notas].
   - Mientras no lo aceptes, `adb devices` muestra el dispositivo como `unauthorized` [Notas].
5. Con adb ya funcionando, puedes abrir Ajustes desde el Mac [Integración]:

   ```bash
   adb shell am start -n com.google.android.glass.settings/.MainActivity -a android.settings.DEVELOPMENT_SETTINGS
   ```

6. Para **ver y manejar el HUD desde el Mac**, Google recomienda [scrcpy](https://github.com/Genymobile/scrcpy)
   o Vysor [Dev-inicio]. Con Homebrew:

   ```bash
   brew install scrcpy
   ```

---

## 4. Conectar a la Wi-Fi

Proceso oficial [Wi-Fi]:

1. Ajustes → tarjeta **Wi-Fi** → toca para activarla.
2. **Red abierta:** *Join network* → elige la red → toca.
3. **Red WPA/WPA2 personal (lo normal en casa):** la contraseña **se introduce con un código QR**.
   - Genera el código en [qifi.org](https://qifi.org/), que es el generador que propone Google
     [Wi-Fi] [Integración].
   - Pulsa *Scan QR code* (o *Join network*) y centra el código en el visor.
4. **WPA2 Enterprise** solo se puede configurar durante la provisión [Wi-Fi].
5. La búsqueda de redes Wi-Fi necesita la **ubicación activada** (la EE2 no tiene GPS)
   [Conectividad] [Entradas].

Desde el Mac también puedes abrir directamente la pantalla de Wi-Fi [Integración]:

```bash
adb shell am start -n com.google.android.glass.settings/.MainActivity -a android.settings.WIFI_SETTINGS
```

El texto del QR sigue el formato estándar `WIFI:T:WPA;S:<red>;P:<clave>;;`, que es el que genera
qifi.org **(no verificado: Google no publica el formato)**. Tampoco hay un comando oficial para unirse
a una red por adb.

La Glass y el Mac tienen que estar **en la misma red**. `glass-doctor.sh` muestra la IP de la Glass y
`glass-install.sh` avisa si están en redes distintas.

---

## 5. Diagnóstico: `tools/glass-doctor.sh`

```bash
cd glass && source tools/env.sh
tools/glass-doctor.sh            # o: tools/glass-doctor.sh -s <serie>
```

**Solo lee; no cambia nada en el dispositivo.** Revisa:

| Bloque | Qué mira | Qué es lo esperado |
|---|---|---|
| adb | Si el dispositivo está autorizado (`device`, `unauthorized` u `offline`) | `device` |
| Sistema | Modelo, Android, build, tipo y claves, parche de seguridad | Glass, API 27, `OPM1.221111.001`, `user`/`release-keys` |
| MDM | *Device owner*, *profile owner* y administradores activos (`dumpsys device_policy`); paquetes conocidos de MDM | Ninguno. Si hay un *device owner*, aviso rojo |
| Arranque | `ro.boot.verifiedbootstate`, `flash.locked`, `vbmeta.device_state` y si hay `su` | `green` (bloqueado y firmado por Google) |
| Batería | Nivel, estado, salud y temperatura; zonas térmicas si se pueden leer | Avisa por debajo del 20 % y por encima de 45 °C |
| Almacenamiento | Espacio libre en `/data` | Más de 200 MB |
| Red y hora | Wi-Fi, IP de `wlan0` y desfase horario con el Mac | Con más de 5 min de desfase falla `wss://` |
| Y-Glasses | Si está instalada, versión, permisos, alias de launcher y HOME actual | — |

Significado de `verifiedbootstate` (comportamiento estándar de Android; **no está documentado para
la EE2**):

| Valor | Significado |
|---|---|
| `green` | Bootloader bloqueado e imagen firmada por Google |
| `yellow` | Bloqueado, pero con otra clave |
| `orange` | Bootloader desbloqueado |
| `red` | Imagen corrupta |

---

## 6. Compilar: debug y release

```bash
cd glass && source tools/env.sh
./gradlew :app:assembleDebug      # app/build/outputs/apk/debug/app-debug.apk
./gradlew :app:assembleRelease    # app/build/outputs/apk/release/app-release.apk
```

Diferencias entre las dos variantes:

| | APK debug | APK release |
|---|---|---|
| Tamaño medido el 17-dic-2026 | 5,08 MB | 0,98 MB |
| Tamaño de descarga | 4,77 MB | 0,79 MB |
| Referencias a métodos en el dex | 58 194 | 9 811 |
| Código | Sin reducir y depurable | Reducido y ofuscado con R8; recursos no usados eliminados (`isMinifyEnabled` + `isShrinkResources`) |

Las reglas de R8 están en [`glass/app/proguard-rules.pro`](../glass/app/proguard-rules.pro). Para
desofuscar una traza de error de la Glass:

```bash
retrace app/build/outputs/mapping/release/mapping.txt traza.txt
```

`retrace` está en `cmdline-tools/latest/bin`. **Guarda el `mapping.txt` de cada release que
instales**: sin él no hay forma de desofuscar sus trazas.

### Firma de release

Gradle busca la clave en este orden:

1. **`glass/keystore.properties`**. Está en `.gitignore`; **nunca se sube al repositorio**.

   ```properties
   # glass/keystore.properties — NO commitear
   storeFile=/Users/<tú>/claves/yglasses-release.jks
   storePassword=<contraseña>
   keyAlias=yglasses
   # keyPassword=<solo si es distinta; con PKCS12 es la misma>
   ```

2. **Variables de entorno**, útiles en CI: `YG_KEYSTORE_FILE`, `YG_KEYSTORE_PASSWORD`,
   `YG_KEY_ALIAS` y, si hace falta, `YG_KEY_PASSWORD`.
3. **Si no hay ninguna de las dos**, la release se firma con la **clave debug** y Gradle muestra al
   final un `AVISO: la APK release está firmada con la clave DEBUG…`. Sirve para probar en tus
   gafas, pero si cambias de ordenador cambia la clave debug y tendrás que desinstalar para
   actualizar.

**Crear el keystore**, una sola vez y **fuera del repositorio**:

```bash
mkdir -p ~/claves && chmod 700 ~/claves
keytool -genkeypair -v \
  -keystore ~/claves/yglasses-release.jks -storetype PKCS12 \
  -alias yglasses -keyalg RSA -keysize 4096 -validity 10000 \
  -dname "CN=Y-Glasses"
```

- `keytool` pide la contraseña de forma interactiva, así que no queda en el historial del shell.
- `keytool` viene con el JDK: `source tools/env.sh` lo pone en `$JAVA_HOME/bin`.
- **Haz copia de seguridad** del `.jks` y de su contraseña en un gestor de contraseñas. Si la
  pierdes, no podrás actualizar la app instalada sin desinstalarla, y al desinstalar se borran sus
  ajustes.

Para comprobar la firma:

```bash
$ANDROID_HOME/build-tools/36.1.0/apksigner verify --print-certs app/build/outputs/apk/release/app-release.apk
```

Con `minSdk 27` firma con el esquema v2, que Android 8.1 admite.

> **Debug y release no conviven.** Las dos usan el paquete `dev.yglasses` con firmas distintas.
> Para cambiar de una a otra hay que desinstalar antes: `glass-install.sh --reinstall`.

### Comprobar la release con apkanalyzer

`apkanalyzer` viene en `cmdline-tools`. La comprobación es estática: no hace falta instalar la APK.

```bash
R=app/build/outputs/apk/release/app-release.apk
M=app/build/outputs/mapping/release/mapping.txt
apkanalyzer apk file-size $R
apkanalyzer dex packages --defined-only --proguard-mappings $M $R | grep -E 'Wire|serializer|OkHttpGlassLink'
apkanalyzer dex code --class "$(grep -E '^dev.yglasses.capture.CameraFrameSource\$openDevice' $M | sed -E 's/.* -> (.*):/\1/')" $R | grep '^.super'
apkanalyzer manifest print $R | grep -E 'networkSecurityConfig|HomeLauncher|TouchEnabled|DIRECTORY'
```

Resultado del 17-dic-2026:

| Qué se comprueba | Resultado |
|---|---|
| Clases `@Serializable` del protocolo | Las 9 están (`BareWire`, `HudWire`, `HelloWire`, `ListenStartWire`, `AskWire`, `ReadyWire`, `TextWire`, `AnswerWire`, `ErrorWire`) con su `$$serializer` completo y su `Companion.serializer()`, sin ofuscar |
| `dev.yglasses.client.OkHttpGlassLink` | Conserva su nombre, así que el tag de logcat sigue siendo `OkHttpGlassLink` (desde la instrumentación para medir en hardware la app le pasa un `log` con el tag `YG.Link`; la regla queda por si algún uso nuevo no lo pasa) |
| Camera2 | Están las subclases de `CameraDevice$StateCallback` y `CameraCaptureSession$StateCallback`, y las llamadas a `openCamera`, `createCaptureSession`, `setRepeatingRequest` e `ImageReader.setOnImageAvailableListener` |
| AudioRecord | `startRecording` sigue en el código de `MicAudioSource.record()`. R8 fusionó la clase `MicAudioSource` con otra, cosa normal en él |
| Manifiesto | `networkSecurityConfig` enlazado, alias `HomeLauncher` con `enabled="false"`, `TouchEnabledApplication` y categoría `DIRECTORY` presentes |

---

## 7. Instalar: `tools/glass-install.sh`

```bash
cd glass && source tools/env.sh
# Arranca antes el servidor en la LAN, con token (sección 8), y luego:
tools/glass-install.sh --token "$YGLASS_TOKEN"                    # APK debug, URL autodetectada
tools/glass-install.sh --release --build --token "$YGLASS_TOKEN"  # compila y pone la release
tools/glass-install.sh --server wss://192.168.1.50:8000/ws?token=abc --launcher
tools/glass-install.sh --help
```

Qué hace, por orden:

1. **Elige el dispositivo** y comprueba que está autorizado. Por seguridad **se niega a instalar en
   un emulador** salvo con `--allow-emulator`: el emulador de desarrollo es compartido.
2. **Instala** con `adb install -r -g`, que es el método oficial [Integración] más `-g` para conceder
   los permisos.
   - Después concede explícitamente `CAMERA` y `RECORD_AUDIO` con `pm grant`. Así la app no muestra
     el diálogo de permisos, que es incómodo con el touchpad.
   - Si falla, explica el motivo: firma distinta (usa `--reinstall`), falta de espacio o bloqueo por
     MDM.
3. **Servidor:**
   - Con `--server auto`, que es la opción por defecto, detecta la IP del Mac en la LAN mirando la
     interfaz de la ruta por defecto, y compone `ws://IP:8000/ws?token=…`. Con `--wss` usa
     `wss://` y con `--port` cambia el puerto.
   - Avisa si la Glass no tiene Wi-Fi o si está en otra red.
   - Comprueba desde el Mac que `http(s)://IP:puerto/health` responde.
   - La URL se pasa a la app con el extra `server_url`, y la app la guarda.
4. **Launcher** (opcional): `--launcher` o `--no-launcher` (sección 10).
5. **Lanza** la app.
6. **Logcat filtrado.** Muestra los tags `YG.*`, `OkHttpGlassLink` y `AndroidSpeaker`, y los errores
   de `AndroidRuntime` (los cuelgues). Sal con Ctrl+C, o desactívalo con `--no-logcat`.

Si prefieres no usar adb, Google ofrece un instalador de APK en el navegador,
[Android Flash Station](https://flash.android.com/tools/glass_apk_install) [Apps]
**(no verificado que siga funcionando)**.

Para probar sin micrófono:

```bash
adb shell "am start -n dev.yglasses/.MainActivity --es ask '¿Qué estoy viendo?'"
```

La app aparece en la lista de apps del launcher de la Glass gracias a la categoría
`com.google.android.glass.category.DIRECTORY` [Integración]. Además declara
`com.google.android.glass.TouchEnabledApplication`, de modo que los gestos del touchpad llegan a la
app sin que el sistema convierta el deslizamiento hacia abajo en "Atrás" [Entradas].

---

## 8. Configurar el servidor

Detalles completos en [`server/README.md`](../server/README.md).

### LAN con token (modo normal)

```bash
cd server
export YGLASS_TOKEN=$(openssl rand -hex 16)     # guárdalo: también lo necesita la Glass
YGLASS_HOST=0.0.0.0 uv run yglass-server
```

Y desde `glass/`:

```bash
tools/glass-install.sh --token "$YGLASS_TOKEN"
```

- Por defecto el servidor solo escucha en `127.0.0.1`: sin `YGLASS_HOST=0.0.0.0` la Glass no llega.
- El Firewall de macOS puede pedir permiso para que Python acepte conexiones entrantes.
- Para cambiar solo la URL sin reinstalar:

  ```bash
  adb shell "am start -n dev.yglasses/.MainActivity --es server_url 'ws://IP:8000/ws?token=…'"
  ```

### `wss://` con certificado autofirmado

El servidor añade TLS con `YGLASS_SSL_CERTFILE` y `YGLASS_SSL_KEYFILE` (rama `server-v2`, pendiente
de integrar). Sirve para que el token y el audio no viajen en claro por la Wi-Fi.

1. **Crea una CA propia y un certificado de servidor con la IP del Mac en el SAN.**
   - OkHttp comprueba el nombre del host con el SAN, no con el CN, y con la IP exacta de la URL.
   - Hazlo fuera del repo y **no subas las claves**.

   ```bash
   mkdir -p ~/claves/yglasses-tls && cd ~/claves/yglasses-tls
   IP=192.168.1.50   # la IP del Mac en la LAN (la que detecta glass-install.sh)
   openssl req -x509 -newkey rsa:2048 -nodes -days 825 -keyout ca.key -out ca.crt \
     -subj "/CN=Y-Glasses CA" -addext "basicConstraints=critical,CA:TRUE" \
     -addext "keyUsage=critical,keyCertSign,cRLSign"
   openssl req -newkey rsa:2048 -nodes -keyout server.key -out server.csr -subj "/CN=yglasses-server"
   printf 'subjectAltName=IP:%s\nextendedKeyUsage=serverAuth\nbasicConstraints=CA:FALSE\n' "$IP" > san.ext
   openssl x509 -req -in server.csr -CA ca.crt -CAkey ca.key -CAcreateserial -days 825 \
     -out server.crt -extfile san.ext
   ```

2. **Arranca el servidor con TLS:**

   ```bash
   YGLASS_HOST=0.0.0.0 YGLASS_TOKEN=… \
   YGLASS_SSL_CERTFILE=~/claves/yglasses-tls/server.crt \
   YGLASS_SSL_KEYFILE=~/claves/yglasses-tls/server.key \
   uv run yglass-server
   ```

3. **Haz que la Glass confíe en `ca.crt`.** Hay dos maneras:

   **a) Empaquetar la CA en la APK (recomendado para la Glass).** No hay que instalar nada en las
   gafas.
   1. Copia `ca.crt` a `glass/app/src/main/res/raw/yglasses_server.pem`.
   2. Descomenta el bloque `domain-config` de
      [`network_security_config.xml`](../glass/app/src/main/res/xml/network_security_config.xml)
      con tu IP.
   3. Recompila.

   Funciona porque Android aplica Network Security Config a la app ([documentación de
   Android](https://developer.android.com/privacy-and-security/security-config)). Es un certificado
   público, no una clave, pero **decide tú si lo subes al repositorio**: identifica tu red.

   **b) Instalarla como CA de usuario en la Glass.** La app ya confía en las CAs de usuario. Sin
   embargo, **la documentación de la EE2 no explica cómo instalar certificados** y los Ajustes de la
   Glass no muestran esa opción **(no verificado)**. Lo estándar en Android 8.1 sería:

   ```bash
   adb push ca.crt /sdcard/Download/yglasses-ca.crt
   adb shell am start -n com.android.certinstaller/.CertInstallerMain \
     -a android.intent.action.VIEW -t application/x-x509-ca-cert -d file:///sdcard/Download/yglasses-ca.crt
   ```

   Android exige un bloqueo de pantalla (PIN) para instalar credenciales de usuario. La EE2 admite
   un *keyguard* con PIN [Notas], pero no hemos comprobado este flujo.

4. **Instala con `wss`:**

   ```bash
   tools/glass-install.sh --wss --token "$YGLASS_TOKEN"
   ```

   El script comprueba `https://IP:8000/health` con `curl -k`. Si la hora de la Glass está mal, TLS
   falla con certificados "no válidos todavía": `glass-doctor.sh` muestra el desfase.

---

## 9. Seguridad de red: qué permite la app y cómo endurecerla

Archivo: [`glass/app/src/main/res/xml/network_security_config.xml`](../glass/app/src/main/res/xml/network_security_config.xml),
enlazado desde el manifiesto con `android:networkSecurityConfig`. Sustituye a
`usesCleartextTraffic`, que Android ignora cuando hay una configuración de seguridad de red.

**Modo por defecto:**

- **Tráfico en claro permitido** (`cleartextTrafficPermitted="true"`) para cualquier host. `ws://`
  en la LAN es el modo normal.
- **Confía en las CAs del sistema y en las de usuario.** Desde Android 7, una app no confía en las
  CAs de usuario salvo que lo declare, como hace esta.

**Riesgos:**

| Situación | Riesgo |
|---|---|
| `ws://` en claro | Cualquiera en la misma Wi-Fi puede leer el token, el audio, las fotos de la cámara y las respuestas, y suplantar al servidor. Aceptable en casa; **no** en redes públicas, de hotel o de empresa. |
| Confiar en CAs de usuario | Si alguien consigue instalar una CA en la Glass (por ejemplo, un MDM o alguien con acceso adb), puede interceptar también el `wss://` de la app. |
| El token | Viaja en la URL. Con `ws://` se ve en claro; en el dispositivo queda en las preferencias de la app. Cámbialo si sospechas que se ha filtrado. |

**Cómo restringirlo** cuando el servidor tenga una IP o un nombre fijos:

1. En `base-config`: `cleartextTrafficPermitted="false"` y quita `<certificates src="user" />`.
2. Añade un `domain-config` solo para tu servidor, con la CA empaquetada (sección 8, opción a):

   ```xml
   <domain-config cleartextTrafficPermitted="false">
       <domain includeSubdomains="false">192.168.1.50</domain>
       <trust-anchors>
           <certificates src="@raw/yglasses_server" />
       </trust-anchors>
   </domain-config>
   ```

3. **Variante intermedia:** si quieres seguir con `ws://` pero solo hacia tu servidor, deja
   `base-config` en `false` y pon `cleartextTrafficPermitted="true"` únicamente en el `domain-config`
   de tu IP.
4. Recompila. Si la URL no coincide con el dominio o la IP declarados, OkHttp falla con
   `CLEARTEXT communication … not permitted` o con un error de certificado. Lo verás en el logcat
   como `OkHttpGlassLink`.

Una IP es un "dominio" válido en `domain-config`, pero tiene que coincidir exactamente con el host de
la URL **(comportamiento estándar de Android; no probado aún en la EE2)**.

---

## 10. Y-Glasses como pantalla principal (launcher)

El manifiesto declara un alias `dev.yglasses.app.HomeLauncher` con categoría `HOME`, **desactivado
por defecto**. El otro alias, `dev.yglasses.MainActivity`, es solo para la orden corta de `am start`
y no tiene nada que ver con esto.

**Activarlo:**

```bash
tools/glass-install.sh --no-server --no-logcat --launcher
```

Equivale a:

```bash
adb shell pm enable dev.yglasses/dev.yglasses.app.HomeLauncher
adb shell cmd package set-home-activity dev.yglasses/dev.yglasses.app.HomeLauncher
```

- `cmd package set-home-activity` existe en AOSP desde Android 7 **(no verificado en la EE2)**.
- **Método oficial de Google** [Dedicado]:

  ```bash
  adb shell am start -a android.intent.action.MAIN -c android.intent.category.HOME
  ```

  En el selector del HUD, desliza hasta Y-Glasses, toca y luego elige **"Always"** con el mismo
  gesto. Si la Glass está provisionada con un MDM, es el DPC quien fija el launcher, con
  `addPersistentPreferredActivity()` [Dedicado].

**Revertirlo** (vuelve el launcher de la Glass):

```bash
tools/glass-install.sh --no-server --no-logcat --no-launcher
# o:
adb shell pm disable dev.yglasses/dev.yglasses.app.HomeLauncher
```

Al desactivar el componente, Android deja de tenerlo en cuenta como HOME y vuelve al otro launcher
**(comportamiento estándar de Android; no verificado en la EE2)**. Desinstalar la app también lo
revierte.

**Cuidado:**

- Como launcher, "salir" de la app (doble ↓) no te lleva a ningún sitio: Android vuelve a abrir el
  HOME, que es la propia app. Para llegar a Ajustes usa el comando de adb de la sección 3.
- Si la app se cuelga en bucle, adb sigue funcionando: `pm disable` desde el Mac la saca.
- Para un modo kiosco de verdad (*lock task*) hace falta ser *device owner* [Dedicado]. Este proyecto
  no lo usa.

---

## 11. Flashear la imagen oficial (si viene modificada)

> **Aviso.** Reflashear **borra todo** [Reset] y, según el estado de los servidores de Google
> (sección 0), **puede que hoy no sea posible**. Ejecuta `glass-doctor.sh` antes y guarda su salida.

Proceso oficial [Imágenes]:

1. Carga la Glass por encima del 50 %.
   - El 50 % es una recomendación nuestra, no de Google.
   - Usa el cable original; en Windows hacen falta el Google USB Driver y los drivers OEM
     [Dev-inicio].
2. **Android Flash Tool**, el método preferido.
   - Abre [flash.android.com](https://flash.android.com/) con la build más reciente, con el destino
     `glass_v3-user&signed&lock`:
     [OPM1.221111.001](https://flash.android.com/build/E1426166?target=glass_v3-user&signed&lock)
     [Imágenes].
   - El proceso requiere tener activadas la **depuración USB** y el **OEM unlocking** [Imágenes].
   - No toques la Glass salvo que la herramienta lo pida. Si te pide volver a seleccionar el
     dispositivo, recarga la página y reinicia el proceso [Imágenes].
   - El `&lock` del destino sugiere que la herramienta vuelve a bloquear el bootloader al terminar.
     **Es una deducción nuestra; no está documentado.**
3. **Modo bootloader (fastboot)**, si hace falta [Imágenes]:
   - Con adb: `adb reboot-bootloader`.
   - Con botones: apaga la Glass y mantén **cámara + encendido ~3 s**, hasta que aparezca el texto
     de selección con volumen y encendido. En el bootloader, el botón de cámara hace de "volumen
     abajo" y el de encendido acepta.
   - Comprueba la conexión con `fastboot devices`.
4. **Flasheo manual.** Google lo documenta "solo como referencia": hay que seguir el `README.txt` del
   zip de la imagen [Imágenes].
   - Los pasos para desbloquear y volver a bloquear (`fastboot flashing unlock/lock`) **no están
     documentados oficialmente**.
   - La comunidad describe `fastboot oem unlock`, que borra el dispositivo **(no verificado; ver
     [`recursos-comunidad.md`](recursos-comunidad.md))**.
5. **Si las descargas oficiales dan 403** (así estaban el 17-dic-2026):
   - Existen copias en la Wayback Machine (2-jun-2024) de
     [la imagen completa](http://web.archive.org/web/20240602092013/https://storage.googleapis.com/ee2/Releases/OPM1.221111.001_user_signed.zip)
     y de [la OTA](http://web.archive.org/web/20240602092323/https://storage.googleapis.com/ee2/Releases/OPM1.221111.001_user_signed-ota_update.zip).
   - **No son un canal oficial y Google no publica sumas de verificación** para contrastarlas.
     Úsalas bajo tu responsabilidad.
6. **Alternativa por OTA**, sin borrar nada: si la build es `OPM1.210124.001` o posterior, ve a
   Ajustes → System → System update → *Perform System Update* [OTA-HC]. Depende de los servidores de
   Google **(no verificado en 2026)**. Google también documenta cómo apuntar la Glass a un servidor
   de OTA propio [OTA-dev].

---

## 12. Restablecimiento de fábrica y MDM

Vías oficiales [Reset]:

1. Borrado remoto desde el MDM.
2. **Ajustes → System → Factory Reset**: toca para empezar y toca otra vez para confirmar [Ajustes].
   Desde adb puedes abrir esa pantalla [Integración]:

   ```bash
   adb shell am start -n com.google.android.glass.settings/.MainActivity -a android.settings.FACTORY_RESET_SETTINGS
   ```

3. Reflashear (sección 11).

Un *device owner* puede bloquear el restablecimiento (`DISALLOW_FACTORY_RESET`) [Integración]. Google
no documenta ningún otro modo de quitar un MDM; tampoco el comportamiento de la protección de
restablecimiento de fábrica (FRP) en la EE2 **(no verificado)**.

---

## 13. Resolución de problemas

| Síntoma | Qué hacer |
|---|---|
| `adb devices` no muestra nada | Usa un cable USB-C **de datos**; el original es lo más seguro [Consejos]. Comprueba la depuración USB (sección 3). Prueba `adb kill-server && adb devices`. Si hay varios dispositivos, usa `-s <serie>` [Imágenes]. |
| `unauthorized` | Acepta el aviso en el HUD. Si no sale: Developer options → *Revoke USB debugging authorization*, desconecta y vuelve a conectar [Ajustes] [Notas]. |
| Depuración USB gris o desaparece | Hay un MDM con `DISALLOW_DEBUGGING_FEATURES` [Integración]. `glass-doctor.sh` lo confirma, si adb llega a funcionar. |
| `INSTALL_FAILED_UPDATE_INCOMPATIBLE` | Hay instalada una APK firmada con otra clave (debug frente a release): `glass-install.sh --reinstall`. |
| La app no conecta (en el HUD o en el logcat de `OkHttpGlassLink`) | ¿Servidor con `YGLASS_HOST=0.0.0.0`? ¿Mismo token? ¿Firewall del Mac? ¿Misma red? Mira la salida de `glass-install.sh`. Con `wss://`: SAN con la IP correcta, CA de confianza (sección 8) y hora correcta. |
| `CLEARTEXT communication not permitted` | Endureciste `network_security_config.xml` y la URL es `ws://` hacia un host no permitido (sección 9). |
| No hay voz (TTS) | La EE2 es AOSP sin servicios de Google: puede no tener un motor de TTS en español. La app sigue sin voz y lo registra (`AndroidSpeaker`) **(no verificado en la EE2)**. |
| Se calienta | Algo de calor es normal. Si es incómodo, apágala y deja que se enfríe; si se repite, deja de usarla [Seguridad]. Temperaturas (ver tabla siguiente). Cámara, micro y Wi-Fi continuos calientan: la app los suelta al salir de primer plano. |
| Se cuelga | Mantén pulsado el botón de encendido 15 s [Specs]. |
| Arranca en "Factory Boot Mode" (FFBM) | Cárgala más de 30 min y desenchúfala. Apágala con el botón de encendido. Entra en el bootloader con cámara + encendido. Pulsa cámara hasta *Recovery mode* y confirma con encendido. Espera a que el logo dé paso a la pantalla negra. Mantén encendido ~10 s y vuelve a encenderla [FFBM]. |
| Se apaga sola plegada | Plegada y sin carga se apaga a las 4 h. Es configurable con `HINGE_SHUTDOWN_TIMEOUT_ACTION` [Integración]. |

Temperaturas de referencia (las páginas de Google no coinciden del todo):

| Situación | Rango | Fuente |
|---|---|---|
| Uso | 0–35 °C | [Specs] |
| Almacenamiento | −20–45 °C | [Specs] |
| Carga: evitar fuera de | 0–45 °C | [Seguridad] |

---

## 14. Qué solo se podrá comprobar con las gafas

Todo esto se ha preparado con el emulador y la documentación; queda pendiente de probar en la Glass:

- [ ] El flujo real de primer arranque, y cómo se activa *Developer options* en la build que traiga.
- [ ] `glass-doctor.sh` contra la Glass: valores reales de `verifiedbootstate`, si `dumpsys
      device_policy` y las zonas térmicas se pueden leer sin root, y el nombre de la interfaz Wi-Fi
      (`wlan0`).
- [ ] `glass-install.sh` de principio a fin: instalación, `pm grant`, `set-home-activity` y logcat.
- [ ] Touchpad con `TouchEnabledApplication`: que toque, deslizar adelante/atrás y deslizar abajo
      lleguen a `GlassGestureDetector` como en el emulador, y qué pasa con deslizar arriba.
- [ ] Botón de cámara (`KEYCODE_CAMERA`) [Entradas] dentro de la app.
- [ ] Camera2 real (resolución, orientación, latencia) y AudioRecord con NS, AGC y AEC por hardware.
- [ ] TTS: si hay motor y si habla español.
- [ ] La release reducida con R8 funcionando de verdad: conexión, serialización y cámara. El análisis
      estático no sustituye a ejecutarla.
- [ ] `wss://` con la CA empaquetada y con una CA de usuario (y si la Glass permite instalarla).
- [ ] El launcher propio: activarlo, reiniciar, revertirlo.
- [ ] Temperatura y consumo de batería en sesiones largas.
- [ ] Si Android Flash Tool y las OTA siguen funcionando.
