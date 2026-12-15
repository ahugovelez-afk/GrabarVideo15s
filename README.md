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
