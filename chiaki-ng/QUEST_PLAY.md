# Quest Play: juego remoto de PS5 y Xbox en las Meta Quest 3

App Android que se instala en las Quest 3 y se conecta **directamente** a la consola, sin PC de por medio. Puedes jugar en una **pantalla de cine curva en VR a 120 Hz** o en una ventana 2D normal de Horizon OS.

- **PlayStation 5 / PS4:** basada en la app Android de [chiaki-ng](https://github.com/chiaki-ng/chiaki-ng) 1.10.1 (AGPL‑3.0), la misma biblioteca que usa Veyra. Decodifica por hardware con MediaCodec y saca el audio con Oboe.
- **Xbox Series X|S / One:** juego remoto «xHome». El inicio de sesión, la API de sesión y el protocolo de los canales de datos están portados de Greenlight/xal-node (MIT), como en Veyra. Kotlin hace la señalización (`xbox/XboxApi.kt`). El WebRTC es **nativo**, con libdatachannel (`cpp/xbox-rtc.cpp`). El vídeo H.264 pasa por el mismo decodificador y el mismo procesado que la PS5, y el audio Opus por el de chiaki.

## Qué añade respecto a chiaki-ng

| | chiaki-ng en las Quest | Quest Play |
|---|---|---|
| Presentación | App de móvil en un panel 2D | **Modo cine OpenXR** (`cpp/cinema-xr.c`): el vídeo va a una swapchain de superficie Android y se muestra en una capa cilíndrica del compositor, sin copias extra. Debajo hay un panel para avisos y estadísticas. Sigue estando el modo ventana 2D |
| Frecuencia | La del sistema | Pide **120 Hz** (`XR_FB_display_refresh_rate`) |
| Consolas | PS5 / PS4 | PS5 / PS4 y **Xbox** |
| Imagen | Sin procesar | Procesado en la GPU de las Quest: nitidez (FSR 1 EASU + RCAS / CAS), limpieza de compresión, aclarado de sombras y modo de color. Se ajusta en caliente |
| Fluidez | — | **Fluidez 60 fps (experimental)**: interpola juegos a 30 fps con flujo óptico en la GPU (`session/FrameInterpolator.kt`). Añade ≈17 ms de latencia |
| Despertar la consola | Manual | Comprueba su estado y la despierta antes de conectar (`session/ConsoleWaker.kt`) |
| «¿Quién usa la PS5?» | Pantalla negra o error | Envía el **PIN de usuario** guardado y detecta `LOGIN_USER_SELECT`. Mientras eliges usuario en la tele, reintenta cada 5 s durante un máximo de 3 min. El plazo para el ctrl pasa de 10 s a 45 s |
| Registro | Siempre con PIN | Además puede importar una PS5 ya registrada en Veyra (`common/VeyraImport.kt`) |
| Valores por defecto | 720p y controles táctiles | 1080p y sin controles táctiles |
| **3D simulado** | — | En modo cine. La GPU estima la profundidad de cada fotograma (altura en la imagen, detalle, cielo, saturación; suavizada en el tiempo) y pinta una vista por ojo. Va en una swapchain lado a lado con una capa cilíndrica por ojo. Niveles suave (2,5 cm de separación máxima sobre la pantalla) e intenso (4,5 cm). Siempre por debajo de la distancia entre pupilas |
| **Emparejar por PSN, sin PIN** | Solo con Account ID + PIN | Inicias sesión en la web de Sony y la consola de tu cuenta se registra sola por los servidores de PSN (holepunch + RUDP de chiaki-ng, `cpp/psn-remote.c`, `psn/`) |
| **Mandos Touch** | No sirven | En modo cine se leen por OpenXR y se convierten en un DualSense (ver abajo) |
| **Vibración** | Vibra el «teléfono» (las Quest no tienen) | Vibra el mando Bluetooth (`session/GamepadRumble.kt`) y, en modo cine, los Touch: motor fuerte → izquierdo, suave → derecho (`apply_haptics` en `cpp/cinema-xr.c`) |
| **HDR** | No | Códec *H.265 HDR, 10 bits*. El decodificador informa de la curva (PQ/HLG, `cpp/video-decoder.c`) y la primera pasada de GPU la convierte a SDR con la precisión de 10 bits: nits, BT.2020 → BT.709 y hombro suave para las luces. Si la PS5 manda SDR (menús, juegos sin HDR), no se toca |

## Qué hace falta

- Unas Quest 3 en **modo desarrollador**, para poder instalar APKs.
- Un **mando por Bluetooth** (DualSense, DualShock 4 o mando Xbox) emparejado en *Ajustes → Dispositivos → Bluetooth* de las Quest. En modo cine con PS5/PS4 también sirven los **mandos Touch** (en la ventana 2D no, porque allí Horizon OS los usa como puntero).
- **PS5:** en la consola, *Ajustes → Sistema → Uso a distancia → Activar*. Después registra la consola desde la app con tu Account ID de PSN y el PIN que muestra la PS5 (es el flujo de chiaki-ng), o impórtala desde Veyra.
- **Xbox:** en la consola, *Configuración → Dispositivos y conexiones → Funciones remotas → Habilitar*, con el modo de energía en reposo/inicio instantáneo.

## Instalar en las Quest

1. Activa el modo desarrollador (app Meta Horizon del móvil → tus gafas → Modo desarrollador).
2. Conecta las Quest por USB al PC y acepta «Permitir depuración USB» dentro de las gafas.
3. Instala la APK:

```powershell
& "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe" install -r C:\dev\quest-play\QuestPlay.apk
```

4. En las Quest: *Biblioteca → Orígenes desconocidos → Quest Play*.
5. Opcional: si las gafas no pasan de 90 Hz, ejecuta `C:\dev\quest-play\Activar-120Hz.cmd` con las Quest conectadas. El ajuste se pierde al reiniciarlas.

## Uso

En la pantalla de inicio elige **PlayStation 5** o **Xbox**.

- **PlayStation 5:** aparece sola si está en la misma red, y la app la despierta si está en reposo. La primera vez pulsa la consola para registrarla (Account ID + PIN). Si tu usuario de la PS5 tiene PIN de inicio de sesión, guárdalo en *Ajustes*.
- **Xbox:** pulsa «Obtener código». En el móvil abre `microsoft.com/link`, escribe el código e inicia sesión. Después elige tu consola. Para salir: **Vista + Menú + LB + RB** a la vez, o el botón de volver del mando de las Quest.

### Ajustes propios

| Ajuste | Por defecto | Qué hace |
|---|---|---|
| Modo cine | Activado | Pantalla curva en VR a 120 Hz. Desactivado: ventana 2D |
| Forma de la pantalla (modo cine) | Curva | Curva, curva suave (la mitad de curvatura) o plana. Ocupan el mismo ángulo de visión; la plana es una capa rectangular del sistema |
| Fondo (modo cine) | Negro | Lo que se ve alrededor de la pantalla: negro, tu sala (passthrough, normal o en penumbra), sala de cine, espacio, atardecer, neón tropical o luz ambiente (las paredes toman el color de la imagen del juego). Los entornos 360° los pinta `cinema/CinemaBackground.kt` y van en una capa equirectangular a distancia infinita, debajo de la pantalla |
| Fluidez 60 fps (experimental) | Desactivado | Interpolación de fotogramas para juegos a 30 fps |
| Contador | Desactivado | Fotogramas, Hz y latencia |
| PIN de inicio de sesión | — | 4 dígitos. Se envía solo si la PS5 lo pide |

### Atajos con el mando

Mantén **Create** (Share en DualShock 4, Vista en Xbox) y pulsa otro botón. Esas pulsaciones no llegan al juego. Si pulsas Create solo, se envía normal a la consola al soltarlo.

| Create + | Acción |
|---|---|
| ↑ | Fluidez 60 fps sí/no (tiene que estar activada en Ajustes) |
| ↓ | Contador / estadísticas |
| → | Color: natural → vivo → muy vivo |
| ← | Sombras: +0 … +3 |
| △ / Y | Nitidez: no → media → alta |
| ✕ / A | Limpieza de compresión: no → suave → fuerte |
| L1 / R1 | Tamaño de la pantalla de cine (solo modo cine) |
| □ / X | Guardar 6 fotogramas para analizarlos en el PC (solo modo cine) |
| ○ / B | 3D: no → suave → intenso (solo modo cine) |
| L3 | Menú «Cine» (solo modo cine; también con Xbox): ↑↓ fondo (cambia en directo), ←→ en «Pantalla» curva/suave/plana, ✕ guardar, ○ cancelar |

### Mandos Touch (modo cine, PS5/PS4)

| Touch | PlayStation |
|---|---|
| A · B · X · Y | ✕ · ○ · □ · △ |
| Gatillos (analógicos) | L2 · R2 |
| Agarres | L1 · R1 |
| Sticks y su clic | Sticks · L3 · R3 |
| Menú (pulsar y soltar) | OPTIONS |
| Menú mantenido + stick izq. | Cruceta |
| Menú + A · B · Y | Panel táctil · Create · PS |
| Menú + gatillo der. · izq. | 3D · panel de estadísticas |
| Menú + X | Menú «Cine»: stick ↑↓ fondo, ←→ forma de la pantalla, A guardar, B cancelar |

Se puede desactivar en *Ajustes → Mandos Touch como mando de PlayStation*. Si hay un DualSense conectado, los dos funcionan a la vez. La vibración del juego llega a los Touch (y al mando Bluetooth) si está activada *Ajustes → Vibración*.

### HDR

*Ajustes → Códec de vídeo → H.265 HDR, 10 bits*. En la PS5 tiene que estar activado el HDR (*Ajustes → Pantalla y vídeo → Salida de vídeo → HDR*). Las Quest 3 no tienen pantalla HDR, así que el HDR se convierte a SDR. Lo que se gana son menos bandas en cielos y degradados, y luces que se comprimen suavemente en lugar de quemarse en blanco.

| Brillo (nits) | 5 | 50 | 100 | 203 (blanco) | 400 | 1000 | 4000 |
|---|---|---|---|---|---|---|---|
| Valor en pantalla (0–255) | 47 | 134 | 183 | 230 | 244 | 251 | 254 |

### Pruebas desde el PC, sin ponerse las gafas

```powershell
adb shell am broadcast -a com.oculus.vrpowermanager.prox_close          # que no se duerman sin nadie dentro
adb shell am start -S -n app.questplay/com.metallic.chiaki.home.HomeActivity --es auto_play cinema --es host <IP_DE_TU_PS5> --es codec h265_hdr --ei stereo 2
adb shell "run-as app.questplay touch files/capture_now"                # 4 fotogramas en files/captures/
adb shell "run-as app.questplay touch files/rumble_now"                 # vibración de 1,5 s (Touch + mando)
adb shell am broadcast -a com.oculus.vrpowermanager.automation_disable  # volver a lo normal
```

`auto_play` acepta `cinema` o `window`, y **cambia los ajustes guardados** de códec y 3D. Probado el 1-12-2026 con la PS5 y GTA V: llega HDR10 (transfer 6, BT.2020) y se convierte bien en ventana y en cine. En el 3D, el personaje y el HUD quedan en la pantalla y el fondo unos 19 px detrás. La vibración la aceptan OpenXR (resultado 0 en los dos Touch) y el DualSense (2 motores).

La app escribe en el registro `Formato de salida del vídeo: transfer 6` cuando le llega HDR10, y `QuestPlayFG: vídeo HDR10 (PQ)` cuando lo convierte. Prueba sin consola: `adb shell am start -S -n app.questplay/com.metallic.chiaki.home.HomeActivity --ez hdr_test true` (resultados en `adb logcat -s FsrTest`).

### Emparejar por PSN (sin PIN)

*Registrar consola → Emparejar con mi cuenta PSN*. Inicias sesión en la web de Sony (las credenciales las escribes tú, la app solo recibe el código de vuelta) y la app busca las PS5/PS4 de esa cuenta. Si hay varias, eliges una. La consola tiene que usar la **misma cuenta** y tener el uso a distancia activado, y estar encendida o en reposo con conexión a internet. El token queda guardado y se renueva solo.

Todos los ajustes se guardan.

## Compilar

Desde `android/`, con Android Studio instalado (su JDK), SDK 35, NDK 28.2.13676358 y CMake 3.22.1:

```powershell
$env:JAVA_HOME = 'C:\Program Files\Android\Android Studio\jbr'
.\gradlew.bat assembleDebug
```

Cambios respecto a chiaki-ng para que compile en Windows y funcione en las Quest:

- OpenSSL viene del paquete precompilado de Google `com.android.ndk.thirdparty:openssl` (opción CMake `CHIAKI_ANDROID_PREFAB_OPENSSL`), en vez de compilarlo con perl/make.
- `lib/protobuf/pregenerated/`: el código nanopb ya generado, así que no hace falta `protoc`.
- `third-party/libdatachannel/` para el WebRTC de Xbox.
- Código nuevo: `home/` (inicio PS5/Xbox), `cinema/` y `cpp/cinema-xr.c` (modo cine), `xbox/` y `cpp/xbox-rtc.cpp` (Xbox), `session/FrameInterpolator.kt` (fluidez y procesado de imagen), `session/ConsoleWaker.kt`, `common/VeyraImport.kt`, `psn/` y `cpp/psn-remote.c` (emparejado por PSN).
- Compilar con el **JDK 17** (`$env:JAVA_HOME = 'C:\Program Files\Microsoft\jdk-17.0.21.103-hotspot'`). El JBR 25 de Android Studio hace fallar a *prefab* («A restricted method in java.lang.System has been called») cada vez que CMake se reconfigura.
- Prueba del 3D sin consola: `adb shell am start -S -n app.questplay/com.metallic.chiaki.home.HomeActivity --ei stereo_test 2` deja la salida lado a lado en `files/stereo_test/`.
- Cambios en `lib/src/ctrl.c` y `lib/src/session.c` para manejar «¿Quién usa la PS5?» (ver la tabla de arriba).
- Manifest con `com.oculus.supportedDevices` y tamaños de panel; id `app.questplay` y solo `arm64-v8a`.

## Avisos

- La conexión con Xbox **no es oficial**: usa el mismo método que Greenlight, XStreaming y Veyra. Microsoft puede cambiarla o bloquearla.
- La fluidez 60 fps es experimental: puede crear artefactos en bordes y oclusiones, y añade latencia.
- Licencias: AGPL‑3.0, heredada de chiaki-ng. Si distribuyes la APK, debes ofrecer también el código fuente. AMD FidelityFX FSR 1 tiene licencia MIT (`LICENSES/AMD-FidelityFX-FSR1-MIT.txt`).
