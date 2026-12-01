# Quest Play

Juego remoto de PlayStation/Xbox en Meta Quest, basado en una versión modificada de [chiaki-ng](https://github.com/chiaki-ng/chiaki-ng).

## Estructura

| Carpeta / archivo | Qué es |
|---|---|
| `chiaki-ng/` | Código de chiaki-ng con las modificaciones para Quest (ver `chiaki-ng/QUEST_PLAY.md`) |
| `veyra-quest/` | Veyra Quest Stream: envía la imagen mejorada por Veyra (PC) a las Quest 3 (ver `veyra-quest/README.md`) |
| `docs-rediseno/` | Propuestas de rediseño de la interfaz |
| `Activar-120Hz.cmd` | Script para activar 120 Hz en las Quest |

## Compilar

La app Android está en `chiaki-ng/android`. Ver `chiaki-ng/QUEST_PLAY.md` para los requisitos y pasos de compilación.

El APK compilado no se guarda en el repositorio: se publica en la sección *Releases* de GitHub.

## Licencia

chiaki-ng se distribuye bajo AGPL-3.0 (ver `chiaki-ng/COPYING` y `chiaki-ng/LICENSES/`). Este proyecto, como obra derivada, también se distribuye bajo AGPL-3.0.
