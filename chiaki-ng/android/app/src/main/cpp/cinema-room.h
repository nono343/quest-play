// Quest Play – sala de cine en 3D alrededor de la pantalla (capa de proyección OpenXR).
#pragma once

#ifndef XR_USE_PLATFORM_ANDROID
#define XR_USE_PLATFORM_ANDROID
#endif
#ifndef XR_USE_GRAPHICS_API_OPENGL_ES
#define XR_USE_GRAPHICS_API_OPENGL_ES
#endif

#include <jni.h>
#include <EGL/egl.h>
#include <GLES3/gl3.h>
#include <openxr/openxr.h>
#include <openxr/openxr_platform.h>

#include "cinema-scene.h"

typedef struct CinemaRoom CinemaRoom;

/** Crea las swapchains y el sombreador. Necesita el contexto GL de la sesión activo en este hilo. */
CinemaRoom *room_create(XrInstance instance, XrSystemId system, XrSession session);

/**
 * Pinta la sala para los dos ojos y rellena la capa de proyección (debe ir debajo de la pantalla).
 * @param light color de la imagen (sRGB 0..1) del tercio izquierdo, el centro y el tercio derecho: 9 valores
 * @param width,radius,height la pantalla (metros), centrada delante a la altura de los ojos: un cilindro de ese
 *        radio con el eje vertical en (0, z = cz). Curva: cz = 0. Plana: radio enorme.
 * @param scene si no es NULL, se pinta ese entorno (cinema-scene.c) en vez de la sala generada; negro mientras carga
 * @param capture_path si no es NULL, guarda la vista del ojo izquierdo en ese fichero (RGBA crudo con cabecera «w h\n»)
 * @return 1 si la capa es válida
 */
int room_render(CinemaRoom *r, XrSpace space, XrTime time, const float light[9], float width, float radius, float cz, float height,
	Scene *scene, const char *capture_path, XrCompositionLayerProjection *layer);

void room_destroy(CinemaRoom *r);
