# Grabar Video 15s

App Android (Kotlin) que graba **video + audio en archivos MP4 consecutivos de 15 segundos**, en segundo plano
(servicio en primer plano) y sin parar entre un archivo y el siguiente. Además ofrece una vista en vivo por HTTP.

- `minSdk 21`, `targetSdk 28` (pensada para Android 9, probada en Motorola Moto E6 Play).
- Los videos se guardan en `/storage/emulated/0/GrabarVideo15s/` con nombre `VID_AAAAMMDD_HHMMSS.mp4`.
- Arranca sola al encender el teléfono (`BOOT_COMPLETED`).

## Tamaño de los videos (optimizado)

Antes los videos pesaban ~50 MB. Ahora, con los valores por defecto, pesan **~3 MB cada uno** (15 s con audio).

| Calidad (slider) | Bitrate de video | Tamaño aprox. por video de 15 s |
|------------------|------------------|---------------------------------|
| 1 %              | 0.36 Mbps        | ~0.8 MB                         |
| **25 % (defecto)** | **1.73 Mbps**  | **~3.2 MB**                     |
| 50 %             | 3.15 Mbps        | ~5.8 MB                         |
| 100 %            | 6.00 Mbps        | ~10.8 MB                        |

Qué se cambió para lograrlo:

- **Bitrate constante (CBR)**: el tamaño es predecible (antes el bitrate llegaba hasta 20 Mbps).
- **Rango de calidad nuevo**: 0.3 – 6 Mbps (antes 1.5 – 20 Mbps) y calidad por defecto 25 % (antes 50 %).
- **Los FPS configurados se respetan de verdad**: si la cámara entrega más cuadros (p. ej. 30) que los configurados (24),
  se descartan los sobrantes. Antes se codificaban todos y el archivo salía más grande.
- **Resolución por defecto 640x480** (antes 1280x720). Se puede subir desde la app.
- **Keyframe cada 2 s** (antes 1 s) más un keyframe forzado a los 15 s exactos: cada archivo dura 15 s justos.
- **Audio AAC mono 64 kbps** (antes 96 kbps).
- Tope de seguridad por archivo: 16 MB (antes 48 MB).

Si querés más calidad o menos peso, ajustá el slider **Calidad** en la app y tocá *Guardar y aplicar cambios*;
la etiqueta muestra el tamaño estimado por video.

## Novedades de la versión 1.2

- **Brillo automático día/noche** (casilla activada por defecto): la app mide el brillo de la imagen cada segundo y
  corrige la exposición poco a poco. De noche **se ilumina** (sube la compensación de exposición y se permite que la
  cámara baje los FPS para captar más luz); al amanecer **se oscurece** otra vez para no quemar la imagen.
  La pantalla muestra el brillo medido y el EV aplicado. Si activás ISO / exposición manual, este control se desactiva.
- **FPS guardados**: el selector de FPS ahora muestra siempre el valor guardado, también tras reiniciar la app
  (antes 15 FPS se mostraba como 24 FPS). Además, volver a la pantalla ya no pisa lo que estabas editando.
- **Vista previa en tiempo real** fija arriba de todo, con los ajustes desplazables debajo (~8 imágenes por segundo
  mientras la app está abierta; no consume recursos extra con la app cerrada).
- **Giro del video**: botón **GIRAR 90°**; cada toque suma 90° (0 → 90 → 180 → 270 → 0), se guarda y se aplica al
  instante. Si grabás con el teléfono parado y el video sale girado a la izquierda, tocá **una vez** (90° horario).
  La vista previa, el servidor HTTP y los videos salen ya girados.
  El giro se hace **dentro del mismo paso de conversión que ya existía** (no agrega una pasada extra), con
  bloques de 32x32 para aprovechar el caché. Con 0° el costo es idéntico al anterior.

## Novedades de la versión 1.6

- **WiFi y batería en el video**: una segunda línea bajo la fecha y hora, por ejemplo `W70% B100%+`
  (casilla "Mostrar WiFi (W) y batería (B)", activada por defecto; solo se muestra si la fecha y hora está activada).
  - `W` = señal WiFi en %, o `W--` si no hay WiFi conectado. Es una conversión aproximada de la señal en dBm
    (-100 dBm = 0 %, -50 dBm o mejor = 100 %): sirve para comparar lugares, no como medida exacta.
  - `B` = batería en %, con un `+` al final mientras carga.
  - Misma alineación (izquierda/derecha), mismo tamaño y mismo borde negro que la fecha.
  - Los datos se leen cada 3 segundos fuera del hilo del video, así que no afecta la fluidez.

## Novedades de la versión 1.5

- **Selector de micrófono** (sección "Micrófono de grabación"):
  - **Automático** (por defecto): usa el auricular con micrófono si está conectado; si no, el del teléfono.
  - **Solo micrófono del teléfono**: ignora el auricular aunque esté enchufado.
  - **Solo auricular / micrófono externo**: auricular por cable de 3.5 mm o micrófono USB (con cable OTG). Si no hay
    ninguno conectado, queda en automático y la pantalla lo avisa.
  La pantalla muestra siempre qué micrófono se está usando realmente ("Audio: auricular con micrófono (cable)").
- **Corrección**: antes se grababa con la fuente de audio `CAMCORDER`, que ignora el auricular y usa siempre el
  micrófono del teléfono. Ahora se usa la fuente `MIC`, que Android enruta correctamente al dispositivo conectado.
  El nivel de volumen puede cambiar respecto a la versión anterior.
- No se admiten auriculares Bluetooth como micrófono (requieren un manejo aparte).

## Novedades de la versión 1.4

- **Fecha y hora dentro del video** (`AAAA-MM-DD HH:MM:SS`), siempre en la parte de **arriba**. Se configura en la app:
  casilla para activarla, **alineación Izquierda/Derecha** y **tamaño de la fuente** (1 a 6). Se aplica con
  *GUARDAR Y APLICAR CAMBIOS*. También aparece en la vista previa y en el stream HTTP.
  - Sin Canvas ni Bitmap: se escribe directo en el plano de brillo del cuadro, con borde negro para leerse sobre
    cualquier fondo. El texto se genera 1 vez por segundo y por cuadro solo se copian unos miles de bytes
    (medido: menos de 10 microsegundos por cuadro), así que no resta fluidez.
  - Sale siempre derecho con cualquier giro de 0°, 90°, 180° o 270°.
  - Si el tamaño elegido no entra en el ancho del video, se reduce solo (por ejemplo, tamaño 6 en 640 px).

## Novedades de la versión 1.3

- **Modo noche con ISO fijo al máximo**: cuando el brillo automático ya llegó al tope de compensación y la
  imagen sigue oscura durante 3 s, la app pasa a exposición manual con el **ISO al máximo del sensor (6400 en el
  Moto E6 Play)** y el tiempo de exposición de un cuadro a los FPS elegidos (bajá los FPS para más luz).
  Al amanecer (imagen clara con el ISO al máximo durante 2 s) vuelve al modo automático. La pantalla muestra
  "NOCHE: ISO 6400 fijo". Requiere sensor con control manual (Camera2); en el respaldo Camera1 no se aplica.
  Para otro ISO nocturno, cambiar `NIGHT_ISO_TARGET` en `CameraRecorderService.kt`.

## Correcciones incluidas

- El audio podía quedar fuera del archivo si el codificador de video arrancaba antes que el de audio. Ahora el MP4
  siempre espera la pista de audio (con un tiempo límite de 1.5 s por si el micrófono falla).
- Cada archivo empieza siempre en un keyframe y con los tiempos en 0 (duración correcta en cualquier reproductor).
- Copia de imagen más rápida (menos CPU en el teléfono) y liberación segura de buffers del codificador.
- Si el codificador no admite CBR, se reintenta automáticamente con la configuración básica.

## Compilar el APK en GitHub

1. Subí **todo** el contenido de este proyecto a un repositorio de GitHub, rama `main`
   (incluyendo la carpeta oculta `.github`, `gradlew`, `gradle/wrapper/gradle-wrapper.jar` y `app/debug.keystore`).
2. Entrá a la pestaña **Actions** → **Build Android APK**. Se ejecuta solo al hacer push a `main`
   (o manualmente con **Run workflow**).
3. Al terminar, abrí la ejecución y descargá el artefacto **GrabarVideo15s-debug** (es un `.zip` con `app-debug.apk`).

El APK se firma con el `app/debug.keystore` incluido en el repositorio, así que **todos los APK futuros tienen la misma
firma** y se pueden instalar encima del anterior sin desinstalar (conservando los ajustes).

> **Importante, solo esta vez:** si ya tenés instalada una versión anterior (compilada antes con otra firma),
> **desinstalala primero**; si no, Android dirá "App no instalada".

## Uso en el teléfono (Android 9)

1. Instalá el APK y abrí la app.
2. Aceptá los permisos de cámara, micrófono y almacenamiento.
3. Aceptá la exclusión de optimización de batería para que no se detenga en segundo plano.
4. La grabación inicia sola. Podés cambiar resolución, FPS, calidad, ISO y exposición y tocar
   **GUARDAR Y APLICAR CAMBIOS**.

Vista en vivo (desde otro dispositivo en la misma red Wi-Fi): `http://IP_DEL_TELEFONO:8080/`
(también `/shot.jpg` y `/video` para MJPEG). La IP aparece en la pantalla de la app.

## Estructura

```
app/src/main/java/com/ahugovelez/grabarvideo15s/
  MainActivity.kt            Interfaz y ajustes
  CameraRecorderService.kt   Servicio: cámara (Camera2, con respaldo Camera1)
  SeamlessMp4Segmenter.kt    Codificación H.264/AAC y corte en archivos de 15 s
  PrefsManager.kt            Ajustes guardados y cálculo de bitrate
  MjpegHttpServer.kt         Servidor HTTP de vista en vivo
  BootReceiver.kt            Inicio automático al encender
  NetworkUtils.kt            Obtener IP local
```
