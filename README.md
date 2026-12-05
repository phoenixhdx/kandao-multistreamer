# Kandao MultiStreamer (`com.kandao.multistreamer`)

Aplicación Android (API 28–29) diseñada para **Kandao Meeting Pro** que expone simultáneamente las **3 cámaras** del dispositivo (cámara lógica `0` + lentes fisheye físicos `2` y `3`), junto con interfaz web de control, descubrimiento en red local, servidor **RTSP + ONVIF Profile S/PTZ**, y una **API de control + eventos SSE de dirección de voz (DOA)** pensada para integrarse con [phoenixhdx/obs-network-device](https://github.com/phoenixhdx/obs-network-device).

## Funcionalidades

- **3 streams simultáneos (`LOGICAL_MULTI_CAMERA`):** usa `SessionConfiguration` + `OutputConfiguration.setPhysicalCameraId("2"/"3")` para capturar la cámara compuesta (`0`) y ambos fisheye crudos (`2`, `3`) a 1080p sin conflictos de recursos.
- **Auto-arranque en boot:** `BootReceiver` levanta el `ForegroundService` automáticamente al encender la Kandao.
- **Interfaz Web integrada (`:8088`):**
  - Vista en vivo de cada cámara (`/watch/<id>`, fMP4 MSE `/stream/<id>.mp4` y MJPEG) + snapshots reales JPEG (`/snapshot/<id>.jpg`).
  - Configuración persistente (`SharedPreferences`), presets guardados y estado de audio/sensores.
- **Descubrimiento en red:**
  - **mDNS / Bonjour** (`_http._tcp`).
  - **UPnP / SSDP** (`/upnp/device.xml` con `presentationURL` para abrir la Web UI desde Red de Windows).
  - **ONVIF WS-Discovery** (UDP `:3702`).
- **ONVIF Profile S + PTZ + RTSP (`:8554`):**
  - Endpoints `/onvif/device_service`, `/onvif/media_service`, `/onvif/ptz_service`.
  - Streams RTSP en `rtsp://<IP>:8554/cam<id>`.
- **API de control Kandao + SSE DOA:**
  - `/api/kandao/*` para consultar estado, presets, control de vista y puente HIDL (`KandaoHidlSensorBridge`).
  - `/api/kandao/events/stream` (Server-Sent Events) con el ángulo de dirección de voz (DOA) en tiempo real para automatización PTZ en OBS.

## Estructura del proyecto

```text
.
├── AndroidManifest.xml
├── build_apk.sh                  # Compila y firma el APK usando Android SDK (aapt2, javac, d8, zipalign, apksigner)
├── install.sh                    # Instala y arranca el servicio vía ADB
├── res/values/strings.xml
└── src/com/kandao/multistreamer/
    ├── BootReceiver.java         # Arranque automático tras BOOT_COMPLETED
    ├── Fmp4Muxer.java            # Muxer fMP4 en vivo para reproducción MSE en navegador
    ├── KandaoHidlSensorBridge.java # Puente HIDL para audio DOA y comandos CV de Kandao
    ├── MainActivity.java         # Actividad mínima para iniciar el servicio
    ├── MultiStreamService.java   # ForegroundService multi-cámara (Camera2 + MediaCodec)
    ├── OnvifServer.java          # Servidor ONVIF Profile S + PTZ + WS-Discovery
    ├── PresetStore.java          # Persistencia JSON de presets
    ├── RtspServer.java           # Servidor RTSP H.264 (:8554)
    ├── SnapshotGenerator.java    # Captura/codificación JPEG bajo demanda
    ├── SsdpResponder.java        # Anuncio UPnP/SSDP en red local
    ├── StreamerConfig.java       # Configuración persistente
    └── WebServer.java            # Servidor HTTP (:8088), Web UI, SSE y API REST
```

## Requisitos de compilación

- JDK 8+ (probado con JDK 17 / 21 usando `javac --release 8`).
- Android SDK con `build-tools` y `platforms/android-*` (variable `ANDROID_SDK_ROOT` o `ANDROID_HOME`, o ruta estándar `~/Library/Android/sdk` en macOS / `~/Android/Sdk` en Linux).

## Compilar e instalar

```bash
# Compilar y firmar kandao-multistreamer.apk
./build_apk.sh

# Instalar y levantar el servicio por ADB (USB o TCP)
./install.sh
# o indicando un dispositivo específico:
./install.sh 192.168.1.100:5555
```

Luego abrí `http://<IP-DE-LA-KANDAO>:8088/` en tu navegador.
