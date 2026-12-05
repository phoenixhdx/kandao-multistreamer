<p align="center">
  <img src="banner.svg" alt="PhoenixHDX · Kandao MultiStreamer" width="820">
</p>

<p align="center">
  <img alt="Kandao Meeting Pro: supported" src="https://img.shields.io/badge/Kandao_Meeting_Pro-supported-2ea44f">
  <img alt="Android API 28–29" src="https://img.shields.io/badge/Android-API_28--29-f46036">
  <img alt="3× 1080p simultaneous" src="https://img.shields.io/badge/cameras-3%C3%97_1080p_simultaneous-ffb627">
  <img alt="Protocols: RTSP | ONVIF | HTTP | SSE" src="https://img.shields.io/badge/protocols-RTSP_%7C_ONVIF_%7C_SSE-57606a">
</p>

<p align="center"><b>English</b> · <a href="#es">Español</a></p>

**Kandao MultiStreamer turns a Kandao Meeting Pro into a standards-based, multi-camera 360° network appliance.** Running natively as a lightweight Android foreground service (`com.kandao.multistreamer`), it opens the logical multi-camera alongside both raw fisheye lenses simultaneously and exposes them over **RTSP**, **ONVIF Profile S + PTZ**, **HTTP fMP4/MJPEG**, and a real-time **Audio DOA (Direction of Arrival) SSE stream** built to pair with [`phoenixhdx/obs-network-device`](https://github.com/phoenixhdx/obs-network-device).

## What it does

| | |
|---|---|
| 🎥 **3 simultaneous 1080p cameras** | Uses Camera2 `LOGICAL_MULTI_CAMERA` (`SessionConfiguration` + `OutputConfiguration.setPhysicalCameraId`) to stream the composed view (`0`) and both raw 180° fisheye sensors (`2`, `3`) at the same time with zero resource contention. |
| 📡 **RTSP + ONVIF Profile S & PTZ** | Built-in RTSP H.264 server (`:8554`), ONVIF device/media/PTZ SOAP services, WS-Discovery (UDP `:3702`), and live JPEG snapshots — ready for OBS, NVRs, and any ONVIF client. |
| 🌐 **Zero-config Web Console (`:8088`)** | Browser UI with live `<video>` playback (fMP4 MSE + MJPEG), real JPEG snapshots, persistent settings, saved presets, and live audio/sensor telemetry. |
| 🔍 **Automatic LAN discovery** | Announces itself via **mDNS / Bonjour** (`_http._tcp` and `_kandao._tcp`, which obs-network-device looks for), **UPnP / SSDP** (double-click in Windows Network opens the Web UI), and **ONVIF WS-Discovery**. |
| 🎙️ **Audio DOA + OBS PTZ automation** | Bridges Kandao HIDL audio direction-of-arrival (`0–360°`) over **Server-Sent Events** (`/api/kandao/events/stream`) so `obs-network-device` can stitch the 360° panorama and steer external PTZ cameras toward active speakers. |
| ⏱️ **NTP clock sync & RTCP SR** | Built-in RFC 4330 SNTP client (`NtpClockSync`) keeps a monotonic NTP-corrected UTC timeline, emits **RTCP Sender Reports (RFC 3550)** on RTSP streams, answers ONVIF `GetNTP`/`SetNTP`/`GetSystemDateAndTime`, and exposes `/api/clock` for multi-camera sync. |
| 🔄 **Hands-free appliance boot** | `BootReceiver` starts `MultiStreamService` automatically after every reboot — no manual interaction on the unit. |

## Camera channels & endpoints

| Channel / Service | Endpoint | Description |
|---|---|---|
| Web Console | `http://<IP>:8088/` | Live monitor, settings, presets & diagnostics |
| Live player (tab) | `http://<IP>:8088/watch/<id>` | Dedicated `<video>` viewer (`0`, `2`, `3`) |
| fMP4 stream (MSE) | `http://<IP>:8088/stream/<id>.mp4` | Low-latency fragmented MP4 H.264 stream |
| JPEG snapshot | `http://<IP>:8088/snapshot/<id>.jpg` | On-demand live JPEG frame (used by ONVIF & OBS stitcher) |
| RTSP H.264 | `rtsp://<IP>:8554/cam<id>` | Standard RTSP stream for OBS / VLC / NVR |
| ONVIF SOAP | `http://<IP>:8088/onvif/device_service` | Profile S (`media_service`) + PTZ (`ptz_service`) |
| UPnP / SSDP | `http://<IP>:8088/upnp/device.xml` | Device description with `presentationURL` |
| Kandao Control API | `http://<IP>:8088/api/kandao/*` | Status, presets, CV commands & HIDL bridge |
| Audio DOA stream | `http://<IP>:8088/api/kandao/events/stream` | Real-time SSE feed with speaker angle (`0–360°`) & `ntpTsMs` |
| NTP Clock API | `http://<IP>:8088/api/clock` | NTP offset, RTT, 64-bit NTP timestamp & `POST /api/clock/sync` |

## Build & install

Requires **JDK 8+** (tested with JDK 17/21 using `javac --release 8`) and the **Android SDK** (`build-tools` + `platforms/android-*`, detected automatically from `ANDROID_SDK_ROOT`, `ANDROID_HOME`, `~/Library/Android/sdk`, or `~/Android/Sdk`).

```bash
# Build and sign kandao-multistreamer.apk (~76 KB, no Gradle required)
./build_apk.sh

# Install and start the foreground service over ADB (USB or TCP)
./install.sh
# Or target a specific device:
./install.sh 192.168.1.100:5555
```

Then open `http://<KANDAO-IP>:8088/` in your browser.

## Project layout

```text
.
├── AndroidManifest.xml
├── build_apk.sh                        # Standalone SDK build (aapt2, javac, d8, zipalign, apksigner)
├── install.sh                          # ADB install & service launcher
├── res/values/strings.xml
└── src/com/kandao/multistreamer/
    ├── BootReceiver.java               # Auto-start after BOOT_COMPLETED
    ├── Fmp4Muxer.java                  # Live fMP4 muxer for browser MSE playback
    ├── KandaoHidlSensorBridge.java     # HIDL bridge for Kandao audio DOA & CV commands
    ├── MainActivity.java               # Minimal launcher activity
    ├── MultiStreamService.java         # Multi-camera Camera2 + MediaCodec foreground service
    ├── OnvifServer.java                # ONVIF Profile S + PTZ + WS-Discovery server
    ├── PresetStore.java                # Persistent JSON preset storage
    ├── RtspServer.java                 # H.264 RTSP server (:8554)
    ├── SnapshotGenerator.java          # On-demand JPEG frame encoder
    ├── SsdpResponder.java              # UPnP / SSDP LAN discovery responder
    ├── StreamerConfig.java             # SharedPreferences configuration store
    └── WebServer.java                  # HTTP server (:8088), Web UI, REST API & SSE
```

## PhoenixHDX ecosystem

Designed to work seamlessly with [`phoenixhdx/obs-network-device`](https://github.com/phoenixhdx/obs-network-device), which dewarps and stitches both raw fisheye feeds into a live 360° panorama inside OBS Studio and maps Kandao audio DOA zones to ONVIF PTZ presets.

---

<a id="es"></a>

<p align="center"><a href="#">English</a> · <b>Español</b></p>

**Kandao MultiStreamer convierte una Kandao Meeting Pro en un dispositivo de red multicámara 360° basado en estándares.** Corre de forma nativa como un servicio Android liviano en primer plano (`com.kandao.multistreamer`), abre simultáneamente la cámara lógica y ambos lentes fisheye crudos, y los expone por **RTSP**, **ONVIF Profile S + PTZ**, **HTTP fMP4/MJPEG** y un stream **SSE de dirección de voz (DOA)** pensado para trabajar en conjunto con [`phoenixhdx/obs-network-device`](https://github.com/phoenixhdx/obs-network-device).

## Qué hace

| | |
|---|---|
| 🎥 **3 cámaras 1080p simultáneas** | Usa Camera2 `LOGICAL_MULTI_CAMERA` (`SessionConfiguration` + `OutputConfiguration.setPhysicalCameraId`) para transmitir la vista compuesta (`0`) y ambos sensores fisheye crudos (`2`, `3`) al mismo tiempo sin conflictos de recursos. |
| 📡 **RTSP + ONVIF Profile S y PTZ** | Servidor RTSP H.264 integrado (`:8554`), servicios SOAP ONVIF de dispositivo/media/PTZ, WS-Discovery (UDP `:3702`) y snapshots JPEG reales — listo para OBS, NVRs y cualquier cliente ONVIF. |
| 🌐 **Consola Web integrada (`:8088`)** | Interfaz web con reproducción `<video>` en vivo (fMP4 MSE + MJPEG), snapshots JPEG, configuración persistente, presets guardados y telemetría de audio/sensores. |
| 🔍 **Descubrimiento automático en LAN** | Se anuncia por **mDNS / Bonjour** (`_http._tcp` y `_kandao._tcp`, que es el que busca obs-network-device), **UPnP / SSDP** (doble clic en Red de Windows abre la Web UI) y **ONVIF WS-Discovery**. |
| 🎙️ **Audio DOA + automatización PTZ en OBS** | Expone la dirección de llegada de voz (DOA `0–360°`) vía puente HIDL por **Server-Sent Events** (`/api/kandao/events/stream`) para que `obs-network-device` arme la panorámica 360° y apunte cámaras PTZ externas hacia quien habla. |
| ⏱️ **Reloj NTP y RTCP SR** | Cliente SNTP (RFC 4330) integrado en espacio de usuario (`NtpClockSync`) que emite **RTCP Sender Reports (RFC 3550)** con timestamp NTP de 64 bits en RTSP, responde ONVIF `GetNTP`/`SetNTP`/`GetSystemDateAndTime` y expone `/api/clock` para sincronizar múltiples cámaras. |
| 🔄 **Arranque autónomo al encender** | `BootReceiver` levanta `MultiStreamService` automáticamente tras cada reinicio, sin intervención manual. |

## Canales y endpoints

| Canal / Servicio | Endpoint | Descripción |
|---|---|---|
| Consola Web | `http://<IP>:8088/` | Monitor en vivo, configuración, presets y diagnóstico |
| Visor en pestaña | `http://<IP>:8088/watch/<id>` | Reproductor `<video>` dedicado (`0`, `2`, `3`) |
| Stream fMP4 (MSE) | `http://<IP>:8088/stream/<id>.mp4` | Stream H.264 fragmentado de baja latencia |
| Snapshot JPEG | `http://<IP>:8088/snapshot/<id>.jpg` | Captura JPEG en vivo (usada por ONVIF y el stitcher de OBS) |
| RTSP H.264 | `rtsp://<IP>:8554/cam<id>` | Stream RTSP estándar para OBS / VLC / NVR |
| ONVIF SOAP | `http://<IP>:8088/onvif/device_service` | Profile S (`media_service`) + PTZ (`ptz_service`) |
| UPnP / SSDP | `http://<IP>:8088/upnp/device.xml` | Descriptor de dispositivo con `presentationURL` |
| API de control Kandao | `http://<IP>:8088/api/kandao/*` | Estado, presets, comandos CV y puente HIDL |
| Eventos Audio DOA | `http://<IP>:8088/api/kandao/events/stream` | Feed SSE en tiempo real con el ángulo de voz (`0–360°`) y `ntpTsMs` |
| API Reloj NTP | `http://<IP>:8088/api/clock` | Offset NTP, RTT, timestamp NTP 64-bit y `POST /api/clock/sync` |

## Compilación e instalación

Requiere **JDK 8+** (probado con JDK 17/21 usando `javac --release 8`) y **Android SDK** (`build-tools` + `platforms/android-*`, detectado automáticamente desde `ANDROID_SDK_ROOT`, `ANDROID_HOME`, `~/Library/Android/sdk` o `~/Android/Sdk`).

```bash
# Compilar y firmar kandao-multistreamer.apk (~76 KB, sin Gradle)
./build_apk.sh

# Instalar y arrancar el servicio por ADB (USB o TCP)
./install.sh
# O indicando un dispositivo puntual:
./install.sh 192.168.1.100:5555
```

Luego abrí `http://<IP-KANDAO>:8088/` en el navegador.
