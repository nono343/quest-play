# Veyra Quest Stream

Lleva la imagen mejorada por **Veyra** (super‑resolución, reducción de ruido, HDR→SDR, interpolación…) a unas **Meta Quest 3**, en una pantalla de cine virtual (VR) o flotando en tu habitación (MR con passthrough).

```
PS5 / Xbox / PC / captura / vídeo ──► Veyra (PC, GPU NVIDIA/AMD)
                                          │  ventana  ó  «Veyra Virtual Camera»
                                          ▼
                                 sender.html (Chrome/Edge en el PC)
                                          │  WebRTC (H.264/HEVC/AV1/VP9, red local)
                                          ▼
                              player.html en el navegador del Quest 3
                              (WebXR + three.js: pantalla curva, 3D SBS/TB)
```

## Por qué así y no «portar Veyra al Quest»

Veyra es C++/DirectX 12 para Windows y sus efectos usan GPU de escritorio (NVIDIA NGX/RTX, AMD FSR/AMF). El Quest 3 es Android con un Snapdragon XR2 Gen 2, así que esos procesos no pueden ejecutarse allí. Lo que sí funciona: Veyra sigue procesando en el PC y el Quest solo decodifica y muestra el resultado. Veyra ya tiene una salida limpia para esto, **Veyra Virtual Camera**, que entrega el fotograma procesado sin depender de la ventana. Por eso no hace falta tocar el código de Veyra (GPL‑3.0).

## Requisitos

- PC con Windows 10/11, Veyra y Chrome o Edge. No hay que instalar nada más: el servidor es un script de PowerShell.
- Quest 3 en la misma red. Lo ideal es el PC por cable y el Quest por Wi‑Fi 6/6E.
- La primera vez, el navegador del Quest necesita internet para cargar three.js desde jsDelivr.

## Uso

1. Ejecuta **`start.cmd`**. Si Windows pregunta, permite el acceso a **redes privadas**. La consola muestra las direcciones.
2. En el PC abre `http://localhost:8080/sender.html` y elige una fuente:
   - **Cámara (recomendado):** en Veyra activa *Veyra Virtual Camera* (Pro → junto a Grabar). Después pulsa «Usar cámara», que la selecciona sola, y luego «Iniciar cámara». Para el audio, elige una entrada como «Mezcla estéreo» o un cable virtual.
   - **Ventana/pantalla:** elige la ventana de Veyra y marca «Compartir audio del sistema».
   - **Patrón de prueba:** sirve para comprobar la conexión sin Veyra.
3. En el Quest abre en el navegador `https://<IP-del-PC>:8443/player.html`. La IP exacta sale en la consola. La primera vez aparece un aviso de certificado: pulsa *Avanzado → Continuar*.
4. Pulsa **Entrar en VR · cine** o **Entrar en MR · passthrough**.

### Controles en VR

| Mando | Acción |
|---|---|
| Stick derecho ↑↓ / ←→ | Tamaño / curvatura |
| Stick izquierdo ↑↓ / ←→ | Distancia / altura |
| A | Recentrar |
| B | Mostrar u ocultar estadísticas |
| X | Cambiar entre 2D, SBS y TB (3D) |
| Y | Silenciar |
| Manos: doble pellizco | Recentrar |

La configuración se guarda en el Quest.

### Por cable (sin certificado y con menos latencia de red)

```powershell
adb reverse tcp:8080 tcp:8080
```

Después abre `http://localhost:8080/player.html` en el Quest.

## Ajustes recomendados

- **Juegos (PS5/Xbox/PC por Veyra):** prioridad «Fluidez», H.264 o HEVC, 60 fps y 40–80 Mbps.
- **Películas 4K:** prioridad «Nitidez», HEVC o AV1 y 60–100 Mbps. El visor activa mipmaps automáticamente con vídeo de más de 2200 px de ancho para evitar el centelleo.
- La tabla «Visores» del emisor indica qué limita la calidad (ancho de banda o CPU/codificador) y si el codificador es por hardware.

## Detalles técnicos

- `server.ps1` usa `TcpListener` y un pool de runspaces para HTTP y HTTPS. Crea un certificado autofirmado en el almacén del usuario, sin pedir permisos de administrador. La señalización WebRTC funciona por buzones con sondeo cada 250 ms. Además sustituye los candidatos ICE mDNS (`*.local`) por la IP real del equipo que los envía, porque esa resolución falla a menudo entre el PC y el Quest.
- Baja latencia: `jitterBufferTarget = 0` en el visor, arranque rápido del bitrate (`x-google-start-bitrate`), `degradationPreference` y `contentHint`. Sin servidores STUN/TURN: todo queda en la red local.
- 3D: en modo SBS/TB cada ojo ve su mitad, usando las capas 1 y 2 de las cámaras XR de three.js.

## Posibles siguientes pasos

- Enviar los mandos del Quest al PS5/Xbox/PC remoto mediante un `RTCDataChannel` hacia el módulo de mando de Veyra (`src/remoteplay/ControllerInput.cpp`).
- Un sink nativo en Veyra (NVENC → WebRTC/RTP) para evitar el paso por la cámara virtual. Al ser código de Veyra, sería GPL‑3.0.
- Una app nativa OpenXR (APK) con decodificación por MediaCodec y capas de composición (*quad/cylinder layers*), para conseguir la máxima nitidez.
