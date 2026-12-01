@echo off
rem Quest Play: activa 120 Hz en las Meta Quest 3 (ajuste temporal de desarrollador).
rem Se pierde al reiniciar las gafas: vuelve a ejecutar este archivo con las Quest conectadas por USB.
set ADB=%LOCALAPPDATA%\Android\Sdk\platform-tools\adb.exe
"%ADB%" wait-for-device
"%ADB%" shell setprop debug.oculus.refreshRate 120
for /f %%i in ('"%ADB%" shell getprop debug.oculus.refreshRate') do set HZ=%%i
if "%HZ%"=="120" (
  echo 120 Hz activados. Entra en Quest Play ^> PlayStation 5 para jugar en modo cine.
) else (
  echo No se pudo activar. Comprueba que las Quest estan conectadas y con la depuracion USB permitida.
)
pause
