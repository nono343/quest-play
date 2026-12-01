// Quest Play – entornos 3D para el modo cine (paquetes .qpenv de scripts/quest-environments.py).
#pragma once

#include <GLES3/gl3.h>

typedef struct Scene Scene;

enum { SCENE_SCREEN_NONE = 0, SCENE_SCREEN_CINEMA = 1, SCENE_SCREEN_ANCHOR = 2 };

/** Dónde va la pantalla del juego en esta sala (espacio LOCAL: el espectador en el origen mirando a -Z). */
typedef struct SceneScreen
{
	int kind;           // SCENE_SCREEN_*
	float width, height;
	float center_y;     // altura del centro respecto a los ojos
	float distance;     // hasta el centro de la pantalla
	float radius;       // curva de la pantalla de la sala (0 = plana)
} SceneScreen;

/**
 * Abre un paquete: lee la cabecera ya (para saber dónde va la pantalla) y el resto en otro hilo.
 * @return NULL si el archivo no existe o no es un .qpenv
 */
Scene *scene_open(const char *path);

const SceneScreen *scene_screen(const Scene *s);

/**
 * Con el contexto GL activo, una vez por fotograma: sube a la GPU lo que ya se haya leído (una textura cada vez,
 * para no parar el fotograma). @return 1 lista para pintar, 0 todavía cargando, -1 error
 */
int scene_prepare(Scene *s);

/**
 * Pinta la sala con la matriz de proyección y la de vista del ojo (columna mayor).
 * @param light color de la imagen del juego en lineal: izquierda, centro y derecha (9 valores)
 * @param srgb 1 si el destino guarda en sRGB (si no, se corrige aquí)
 */
void scene_draw(Scene *s, const float proj[16], const float view[16], const float light[9], int srgb);

/** Libera la sala (con el contexto GL activo). Espera al hilo de lectura si sigue en marcha. */
void scene_destroy(Scene *s);
