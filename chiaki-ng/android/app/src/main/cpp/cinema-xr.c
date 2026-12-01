// Quest Play – modo cine inmersivo con OpenXR.
//
// En lugar de pintar en la ventana 2D, el vídeo va a una «swapchain de superficie Android»
// (XR_KHR_android_surface_swapchain): el compositor de las Quest la muestra directamente como una
// pantalla curva (XR_KHR_composition_layer_cylinder), sin copias extra y con su mejor filtrado.
// Al ser una app VR, puede pedir la frecuencia de la pantalla (XR_FB_display_refresh_rate): 120 Hz.
// Debajo hay un panel (capa quad) para el contador y los avisos, que se dibuja desde Java con Canvas.

#define XR_USE_PLATFORM_ANDROID
#define XR_USE_GRAPHICS_API_OPENGL_ES

#include <jni.h>
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES3/gl3.h>
#include <openxr/openxr.h>
#include <openxr/openxr_platform.h>
#include <android/log.h>
#include <pthread.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <math.h>

#include "cinema-room.h"

#define TAG "QuestPlayXR"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

#define HUD_W 1024
#define HUD_H 512   // alto para el menú de fondos; lo que no se dibuja es transparente
// Pantalla sin entorno (o en un entorno sin pantalla propia): 4,6 m de ancho a 3,4 m, unos 77° (1:1, la más nítida).
// Los entornos con monitor usan ese mismo ángulo a su distancia. Luego se aplica el tamaño y la distancia elegidos.
#define BASE_ANGLE (4.6f / 3.4f)

// Lo que hay detrás de la pantalla: negro, tu sala (passthrough) o un entorno 3D de un paquete .qpenv (cinema-scene.c)
enum { BG_BLACK = 0, BG_PASSTHROUGH = 1, BG_SCENE = 4 };

// Forma de la pantalla
enum { CURVE_FULL = 0, CURVE_SOFT = 1, CURVE_FLAT = 2 };

enum { ST_STARTING = 0, ST_READY = 1, ST_ENDED = 2, ST_ERROR = -1 };

// Botones de los mandos Touch (bits del valor que recibe Kotlin). Los agarres van detrás: bits 7 y 8.
enum { TB_A, TB_B, TB_X, TB_Y, TB_MENU, TB_LSTICK, TB_RSTICK, TB_COUNT };

typedef struct
{
	JavaVM *vm;
	jobject activity;              // referencia global
	int video_w, video_h;
	pthread_t thread;
	volatile int quit;
	volatile int state;
	volatile float width_m, radius_m;
	volatile float adj_scale, adj_push;   // tamaño y distancia elegidos (1 = como viene)
	volatile float out_width, out_dist;   // la pantalla tal como se pinta (para mostrarlo)
	volatile int curve;            // CURVE_*
	volatile int hud_visible;
	volatile float refresh;
	jobject video_surface, hud_surface;   // referencias globales
	// Cambio de resolución de la pantalla de cine sin salir: se crea la swapchain nueva junto a la vieja,
	// Java pasa a pintar en ella (pendingSurface) y luego confirma (commitVideo) para soltar la vieja.
	volatile int resize_req, commit_req, next_ready;
	int next_w, next_h;
	XrSwapchain next_sc;
	jobject next_surface;
	pthread_mutex_t surf_lock;

	XrInstance instance;
	XrSystemId system;
	XrSession session;
	XrSpace space;
	XrSwapchain video_sc, hud_sc;
	int running, exit_requested, has_refresh_ext, has_layer_settings, has_perf_ext;
	XrPerfSettingsLevelEXT perf_cpu, perf_gpu; // últimos niveles aplicados (0 = ninguno aún)
	float wanted_refresh;          // la frecuencia que pedimos (p. ej. 120)
	int refresh_attempts, frame_count;

	EGLDisplay egl_display;
	EGLContext egl_context;
	EGLSurface egl_surface;

	PFN_xrCreateSwapchainAndroidSurfaceKHR create_surface_swapchain;
	PFN_xrEnumerateDisplayRefreshRatesFB enum_rates;
	PFN_xrRequestDisplayRefreshRateFB request_rate;
	PFN_xrGetDisplayRefreshRateFB get_rate;
	PFN_xrPerfSettingsSetPerformanceLevelEXT set_perf_level;

	// 3D: la swapchain lleva las dos vistas lado a lado (izquierda | derecha) y cada ojo ve su mitad
	int sbs;

	// Mandos Touch como mando de consola (acciones OpenXR -> CinemaActivity.onXrGamepad)
	volatile int touch_enabled;
	XrActionSet action_set;
	XrAction act_btn[TB_COUNT];
	XrAction act_trigger, act_grip, act_stick;
	XrPath hand[2];
	jmethodID gamepad_cb;
	int gamepad_cb_checked;
	uint32_t last_buttons;
	float last_axes[6];
	int last_sent_valid;

	// Vibración del juego en los mandos Touch (0..1 por mano; izq. = motor fuerte, der. = suave)
	XrAction act_haptic;
	volatile float rumble[2];
	float rumble_applied[2];
	int rumble_frames[2];

	// Fondo detrás de la pantalla (BG_*). Opcional: si falta la extensión, se queda en negro.
	volatile int bg_kind;
	volatile float bg_opacity;     // passthrough: 1 = sala tal cual, menos = más oscura
	int has_passthrough;
	XrPassthroughFB passthrough;
	XrPassthroughLayerFB pt_layer;
	int pt_running, pt_failed;
	float pt_opacity_applied;
	PFN_xrCreatePassthroughFB pt_create;
	PFN_xrDestroyPassthroughFB pt_destroy;
	PFN_xrPassthroughStartFB pt_start;
	PFN_xrPassthroughPauseFB pt_pause;
	PFN_xrCreatePassthroughLayerFB ptl_create;
	PFN_xrDestroyPassthroughLayerFB ptl_destroy;
	PFN_xrPassthroughLayerPauseFB ptl_pause;
	PFN_xrPassthroughLayerResumeFB ptl_resume;
	PFN_xrPassthroughLayerSetStyleFB ptl_style;

	// Capa 3D del entorno (cinema-room.c): se crea la primera vez que se elige uno
	CinemaRoom *room;
	int room_failed;
	volatile float light[9];       // color de la imagen (izq., centro, der.) para iluminar la sala
	pthread_mutex_t capture_lock;
	char *room_capture;            // ruta pedida desde Kotlin para guardar una vista (depuración)

	// Entorno 3D (BG_SCENE): Kotlin pide un paquete y el hilo de render lo abre (y cierra el anterior)
	char *scene_path;              // protegido por capture_lock
	int scene_gen, scene_loaded_gen;
	Scene *scene;
} Cinema;

static int ok(XrResult r, const char *what)
{
	if(XR_FAILED(r))
	{
		LOGE("%s falló: %d", what, (int)r);
		return 0;
	}
	return 1;
}

/**
 * Niveles de reloj (XR_EXT_performance_settings). Recibir y decodificar el vídeo carga la CPU
 * (red + hilos de chiaki) y componer a >90 Hz carga la GPU, así que se piden niveles altos
 * sostenidos y BOOST de GPU a 120 Hz. Solo se llama si cambian los niveles.
 */
static void apply_perf_levels(Cinema *c)
{
	if(!c->has_perf_ext || !c->set_perf_level || c->session == XR_NULL_HANDLE)
		return;
	float hz = c->refresh > 0.0f ? c->refresh : c->wanted_refresh;
	XrPerfSettingsLevelEXT cpu = XR_PERF_SETTINGS_LEVEL_SUSTAINED_HIGH_EXT;
	XrPerfSettingsLevelEXT gpu = hz > 90.5f ? XR_PERF_SETTINGS_LEVEL_BOOST_EXT : XR_PERF_SETTINGS_LEVEL_SUSTAINED_HIGH_EXT;
	if(cpu == c->perf_cpu && gpu == c->perf_gpu)
		return;
	XrResult rc = c->set_perf_level(c->session, XR_PERF_SETTINGS_DOMAIN_CPU_EXT, cpu);
	XrResult rg = c->set_perf_level(c->session, XR_PERF_SETTINGS_DOMAIN_GPU_EXT, gpu);
	LOGI("niveles de rendimiento CPU %d (resultado %d) · GPU %d (resultado %d) a %.1f Hz",
		(int)cpu, (int)rc, (int)gpu, (int)rg, hz);
	if(XR_SUCCEEDED(rc) && XR_SUCCEEDED(rg))
	{
		c->perf_cpu = cpu;
		c->perf_gpu = gpu;
	}
}

static void request_best_refresh(Cinema *c)
{
	if(!c->has_refresh_ext || !c->enum_rates || !c->request_rate)
		return;
	uint32_t n = 0;
	if(!ok(c->enum_rates(c->session, 0, &n, NULL), "xrEnumerateDisplayRefreshRatesFB") || n == 0)
		return;
	float rates[64];
	if(n > 64) n = 64;
	c->enum_rates(c->session, n, &n, rates);
	float best = 0.0f;
	for(uint32_t i = 0; i < n; i++)
	{
		if(c->refresh_attempts == 0)
			LOGI("frecuencia disponible: %.1f Hz", rates[i]);
		// 120 Hz: múltiplo exacto de 60 y de 30. Si no existe, la más alta hasta 120.
		if(rates[i] <= 120.5f && rates[i] > best)
			best = rates[i];
	}
	c->refresh_attempts++;
	if(best > 0.0f)
	{
		c->wanted_refresh = best;
		XrResult rr = c->request_rate(c->session, best);
		LOGI("pedidos %.1f Hz (intento %d): resultado %d", best, c->refresh_attempts, (int)rr);
	}
	float cur = 0.0f;
	if(c->get_rate && XR_SUCCEEDED(c->get_rate(c->session, &cur)))
		c->refresh = cur;
	apply_perf_levels(c);
}

static int has_extension(XrExtensionProperties *props, uint32_t n, const char *name)
{
	for(uint32_t i = 0; i < n; i++)
		if(!strcmp(props[i].extensionName, name))
			return 1;
	return 0;
}

static void create_actions(Cinema *c);

static int egl_init(Cinema *c)
{
	c->egl_display = eglGetDisplay(EGL_DEFAULT_DISPLAY);
	if(!eglInitialize(c->egl_display, NULL, NULL))
		return 0;
	const EGLint cfg_attr[] = {
		EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8,
		EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT_KHR, EGL_SURFACE_TYPE, EGL_PBUFFER_BIT, EGL_NONE };
	EGLConfig cfg;
	EGLint num = 0;
	if(!eglChooseConfig(c->egl_display, cfg_attr, &cfg, 1, &num) || num < 1)
		return 0;
	const EGLint ctx_attr[] = { EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE };
	c->egl_context = eglCreateContext(c->egl_display, cfg, EGL_NO_CONTEXT, ctx_attr);
	if(c->egl_context == EGL_NO_CONTEXT)
		return 0;
	const EGLint pb_attr[] = { EGL_WIDTH, 16, EGL_HEIGHT, 16, EGL_NONE };
	c->egl_surface = eglCreatePbufferSurface(c->egl_display, cfg, pb_attr);
	if(!eglMakeCurrent(c->egl_display, c->egl_surface, c->egl_surface, c->egl_context))
		return 0;
	return 1;
}

static int xr_init(Cinema *c, JNIEnv *env)
{
	PFN_xrInitializeLoaderKHR init_loader = NULL;
	xrGetInstanceProcAddr(XR_NULL_HANDLE, "xrInitializeLoaderKHR", (PFN_xrVoidFunction *)&init_loader);
	if(init_loader)
	{
		XrLoaderInitInfoAndroidKHR li = { XR_TYPE_LOADER_INIT_INFO_ANDROID_KHR };
		li.applicationVM = c->vm;
		li.applicationContext = c->activity;
		init_loader((const XrLoaderInitInfoBaseHeaderKHR *)&li);
	}

	uint32_t n_ext = 0;
	xrEnumerateInstanceExtensionProperties(NULL, 0, &n_ext, NULL);
	XrExtensionProperties *props = calloc(n_ext ? n_ext : 1, sizeof(XrExtensionProperties));
	for(uint32_t i = 0; i < n_ext; i++)
		props[i].type = XR_TYPE_EXTENSION_PROPERTIES;
	xrEnumerateInstanceExtensionProperties(NULL, n_ext, &n_ext, props);

	const char *exts[12];
	uint32_t n = 0;
	exts[n++] = XR_KHR_ANDROID_CREATE_INSTANCE_EXTENSION_NAME;
	exts[n++] = XR_KHR_OPENGL_ES_ENABLE_EXTENSION_NAME;
	exts[n++] = XR_KHR_ANDROID_SURFACE_SWAPCHAIN_EXTENSION_NAME;
	exts[n++] = XR_KHR_COMPOSITION_LAYER_CYLINDER_EXTENSION_NAME;
	c->has_refresh_ext = has_extension(props, n_ext, XR_FB_DISPLAY_REFRESH_RATE_EXTENSION_NAME);
	if(c->has_refresh_ext)
		exts[n++] = XR_FB_DISPLAY_REFRESH_RATE_EXTENSION_NAME;
	c->has_layer_settings = has_extension(props, n_ext, XR_FB_COMPOSITION_LAYER_SETTINGS_EXTENSION_NAME);
	if(c->has_layer_settings)
		exts[n++] = XR_FB_COMPOSITION_LAYER_SETTINGS_EXTENSION_NAME;
	// Fondo: passthrough (opcional)
	c->has_passthrough = has_extension(props, n_ext, XR_FB_PASSTHROUGH_EXTENSION_NAME);
	if(c->has_passthrough)
		exts[n++] = XR_FB_PASSTHROUGH_EXTENSION_NAME;
	// Niveles de reloj CPU/GPU (para sostener 120 Hz)
	c->has_perf_ext = has_extension(props, n_ext, XR_EXT_PERFORMANCE_SETTINGS_EXTENSION_NAME);
	if(c->has_perf_ext)
		exts[n++] = XR_EXT_PERFORMANCE_SETTINGS_EXTENSION_NAME;
	LOGI("passthrough: %s", c->has_passthrough ? "sí" : "no");
	for(uint32_t i = 0; i < 4; i++)
		if(!has_extension(props, n_ext, exts[i]))
		{
			LOGE("falta la extensión %s", exts[i]);
			free(props);
			return 0;
		}
	free(props);

	XrInstanceCreateInfoAndroidKHR ai = { XR_TYPE_INSTANCE_CREATE_INFO_ANDROID_KHR };
	ai.applicationVM = c->vm;
	ai.applicationActivity = c->activity;
	XrInstanceCreateInfo ci = { XR_TYPE_INSTANCE_CREATE_INFO };
	ci.next = &ai;
	strncpy(ci.applicationInfo.applicationName, "Quest Play", XR_MAX_APPLICATION_NAME_SIZE - 1);
	strncpy(ci.applicationInfo.engineName, "Quest Play", XR_MAX_ENGINE_NAME_SIZE - 1);
	ci.applicationInfo.applicationVersion = 1;
	ci.applicationInfo.apiVersion = XR_API_VERSION_1_0;
	ci.enabledExtensionCount = n;
	ci.enabledExtensionNames = exts;
	if(!ok(xrCreateInstance(&ci, &c->instance), "xrCreateInstance"))
		return 0;

	XrSystemGetInfo sgi = { XR_TYPE_SYSTEM_GET_INFO };
	sgi.formFactor = XR_FORM_FACTOR_HEAD_MOUNTED_DISPLAY;
	if(!ok(xrGetSystem(c->instance, &sgi, &c->system), "xrGetSystem"))
		return 0;

	PFN_xrGetOpenGLESGraphicsRequirementsKHR gles_req = NULL;
	xrGetInstanceProcAddr(c->instance, "xrGetOpenGLESGraphicsRequirementsKHR", (PFN_xrVoidFunction *)&gles_req);
	XrGraphicsRequirementsOpenGLESKHR gr = { XR_TYPE_GRAPHICS_REQUIREMENTS_OPENGL_ES_KHR };
	if(!gles_req || !ok(gles_req(c->instance, c->system, &gr), "xrGetOpenGLESGraphicsRequirementsKHR"))
		return 0;

	if(!egl_init(c))
	{
		LOGE("EGL no disponible");
		return 0;
	}
	EGLConfig cfg;
	EGLint cfg_id = 0;
	eglQueryContext(c->egl_display, c->egl_context, EGL_CONFIG_ID, &cfg_id);
	const EGLint id_attr[] = { EGL_CONFIG_ID, cfg_id, EGL_NONE };
	EGLint num = 0;
	eglChooseConfig(c->egl_display, id_attr, &cfg, 1, &num);

	XrGraphicsBindingOpenGLESAndroidKHR gb = { XR_TYPE_GRAPHICS_BINDING_OPENGL_ES_ANDROID_KHR };
	gb.display = c->egl_display;
	gb.config = cfg;
	gb.context = c->egl_context;
	XrSessionCreateInfo sci = { XR_TYPE_SESSION_CREATE_INFO };
	sci.next = &gb;
	sci.systemId = c->system;
	if(!ok(xrCreateSession(c->instance, &sci, &c->session), "xrCreateSession"))
		return 0;

	XrReferenceSpaceCreateInfo rs = { XR_TYPE_REFERENCE_SPACE_CREATE_INFO };
	rs.referenceSpaceType = XR_REFERENCE_SPACE_TYPE_LOCAL;
	rs.poseInReferenceSpace.orientation.w = 1.0f;
	if(!ok(xrCreateReferenceSpace(c->session, &rs, &c->space), "xrCreateReferenceSpace"))
		return 0;

	create_actions(c);

	xrGetInstanceProcAddr(c->instance, "xrCreateSwapchainAndroidSurfaceKHR", (PFN_xrVoidFunction *)&c->create_surface_swapchain);
	if(c->has_refresh_ext)
	{
		xrGetInstanceProcAddr(c->instance, "xrEnumerateDisplayRefreshRatesFB", (PFN_xrVoidFunction *)&c->enum_rates);
		xrGetInstanceProcAddr(c->instance, "xrRequestDisplayRefreshRateFB", (PFN_xrVoidFunction *)&c->request_rate);
		xrGetInstanceProcAddr(c->instance, "xrGetDisplayRefreshRateFB", (PFN_xrVoidFunction *)&c->get_rate);
	}
	if(c->has_perf_ext)
		xrGetInstanceProcAddr(c->instance, "xrPerfSettingsSetPerformanceLevelEXT", (PFN_xrVoidFunction *)&c->set_perf_level);
	if(c->has_passthrough)
	{
		xrGetInstanceProcAddr(c->instance, "xrCreatePassthroughFB", (PFN_xrVoidFunction *)&c->pt_create);
		xrGetInstanceProcAddr(c->instance, "xrDestroyPassthroughFB", (PFN_xrVoidFunction *)&c->pt_destroy);
		xrGetInstanceProcAddr(c->instance, "xrPassthroughStartFB", (PFN_xrVoidFunction *)&c->pt_start);
		xrGetInstanceProcAddr(c->instance, "xrPassthroughPauseFB", (PFN_xrVoidFunction *)&c->pt_pause);
		xrGetInstanceProcAddr(c->instance, "xrCreatePassthroughLayerFB", (PFN_xrVoidFunction *)&c->ptl_create);
		xrGetInstanceProcAddr(c->instance, "xrDestroyPassthroughLayerFB", (PFN_xrVoidFunction *)&c->ptl_destroy);
		xrGetInstanceProcAddr(c->instance, "xrPassthroughLayerPauseFB", (PFN_xrVoidFunction *)&c->ptl_pause);
		xrGetInstanceProcAddr(c->instance, "xrPassthroughLayerResumeFB", (PFN_xrVoidFunction *)&c->ptl_resume);
		xrGetInstanceProcAddr(c->instance, "xrPassthroughLayerSetStyleFB", (PFN_xrVoidFunction *)&c->ptl_style);
		if(!c->pt_create || !c->pt_destroy || !c->pt_start || !c->pt_pause || !c->ptl_create || !c->ptl_destroy
			|| !c->ptl_pause || !c->ptl_resume || !c->ptl_style)
			c->has_passthrough = 0;
	}
	if(!c->create_surface_swapchain)
		return 0;
	LOGI("OpenXR iniciado: vídeo %dx%d", c->video_w, c->video_h);
	return 1;
}

// ------------------------------------------------------------------ mandos Touch
// Se leen con el sistema de acciones de OpenXR (en una app VR inmersiva no llegan como eventos de
// Android). CinemaActivity los convierte en un DualSense virtual.
static XrPath path(Cinema *c, const char *s)
{
	XrPath p = XR_NULL_PATH;
	xrStringToPath(c->instance, s, &p);
	return p;
}

static XrAction make_action(Cinema *c, XrActionType type, const char *name, int both_hands)
{
	XrActionCreateInfo ai = { XR_TYPE_ACTION_CREATE_INFO };
	ai.actionType = type;
	strncpy(ai.actionName, name, XR_MAX_ACTION_NAME_SIZE - 1);
	strncpy(ai.localizedActionName, name, XR_MAX_LOCALIZED_ACTION_NAME_SIZE - 1);
	if(both_hands)
	{
		ai.countSubactionPaths = 2;
		ai.subactionPaths = c->hand;
	}
	XrAction a = XR_NULL_HANDLE;
	ok(xrCreateAction(c->action_set, &ai, &a), name);
	return a;
}

static void create_actions(Cinema *c)
{
	XrActionSetCreateInfo si = { XR_TYPE_ACTION_SET_CREATE_INFO };
	strcpy(si.actionSetName, "gamepad");
	strcpy(si.localizedActionSetName, "Mando");
	if(!ok(xrCreateActionSet(c->instance, &si, &c->action_set), "xrCreateActionSet"))
		return;
	c->hand[0] = path(c, "/user/hand/left");
	c->hand[1] = path(c, "/user/hand/right");
	static const char *names[TB_COUNT] = { "a", "b", "x", "y", "menu", "lstick", "rstick" };
	for(int i = 0; i < TB_COUNT; i++)
		c->act_btn[i] = make_action(c, XR_ACTION_TYPE_BOOLEAN_INPUT, names[i], 0);
	c->act_trigger = make_action(c, XR_ACTION_TYPE_FLOAT_INPUT, "trigger", 1);
	c->act_grip = make_action(c, XR_ACTION_TYPE_FLOAT_INPUT, "grip", 1);
	c->act_stick = make_action(c, XR_ACTION_TYPE_VECTOR2F_INPUT, "stick", 1);
	c->act_haptic = make_action(c, XR_ACTION_TYPE_VIBRATION_OUTPUT, "haptic", 1);

	XrActionSuggestedBinding b[] = {
		{ c->act_btn[TB_A], path(c, "/user/hand/right/input/a/click") },
		{ c->act_btn[TB_B], path(c, "/user/hand/right/input/b/click") },
		{ c->act_btn[TB_X], path(c, "/user/hand/left/input/x/click") },
		{ c->act_btn[TB_Y], path(c, "/user/hand/left/input/y/click") },
		{ c->act_btn[TB_MENU], path(c, "/user/hand/left/input/menu/click") },
		{ c->act_btn[TB_LSTICK], path(c, "/user/hand/left/input/thumbstick/click") },
		{ c->act_btn[TB_RSTICK], path(c, "/user/hand/right/input/thumbstick/click") },
		{ c->act_trigger, path(c, "/user/hand/left/input/trigger/value") },
		{ c->act_trigger, path(c, "/user/hand/right/input/trigger/value") },
		{ c->act_grip, path(c, "/user/hand/left/input/squeeze/value") },
		{ c->act_grip, path(c, "/user/hand/right/input/squeeze/value") },
		{ c->act_stick, path(c, "/user/hand/left/input/thumbstick") },
		{ c->act_stick, path(c, "/user/hand/right/input/thumbstick") },
		{ c->act_haptic, path(c, "/user/hand/left/output/haptic") },
		{ c->act_haptic, path(c, "/user/hand/right/output/haptic") },
	};
	XrInteractionProfileSuggestedBinding sb = { XR_TYPE_INTERACTION_PROFILE_SUGGESTED_BINDING };
	sb.interactionProfile = path(c, "/interaction_profiles/oculus/touch_controller");
	sb.suggestedBindings = b;
	sb.countSuggestedBindings = sizeof(b) / sizeof(b[0]);
	ok(xrSuggestInteractionProfileBindings(c->instance, &sb), "xrSuggestInteractionProfileBindings");

	XrSessionActionSetsAttachInfo at = { XR_TYPE_SESSION_ACTION_SETS_ATTACH_INFO };
	at.countActionSets = 1;
	at.actionSets = &c->action_set;
	ok(xrAttachSessionActionSets(c->session, &at), "xrAttachSessionActionSets");
}

static int get_bool(Cinema *c, XrAction a)
{
	XrActionStateGetInfo gi = { XR_TYPE_ACTION_STATE_GET_INFO };
	gi.action = a;
	XrActionStateBoolean st = { XR_TYPE_ACTION_STATE_BOOLEAN };
	return XR_SUCCEEDED(xrGetActionStateBoolean(c->session, &gi, &st)) && st.isActive && st.currentState;
}

static float get_float(Cinema *c, XrAction a, int hand)
{
	XrActionStateGetInfo gi = { XR_TYPE_ACTION_STATE_GET_INFO };
	gi.action = a;
	gi.subactionPath = c->hand[hand];
	XrActionStateFloat st = { XR_TYPE_ACTION_STATE_FLOAT };
	return (XR_SUCCEEDED(xrGetActionStateFloat(c->session, &gi, &st)) && st.isActive) ? st.currentState : 0.0f;
}

static XrVector2f get_stick(Cinema *c, int hand)
{
	XrActionStateGetInfo gi = { XR_TYPE_ACTION_STATE_GET_INFO };
	gi.action = c->act_stick;
	gi.subactionPath = c->hand[hand];
	XrActionStateVector2f st = { XR_TYPE_ACTION_STATE_VECTOR2F };
	XrVector2f zero = { 0.0f, 0.0f };
	return (XR_SUCCEEDED(xrGetActionStateVector2f(c->session, &gi, &st)) && st.isActive) ? st.currentState : zero;
}

/**
 * Vibración: la PS5 manda la intensidad de cada motor solo cuando cambia. Se aplica en pulsos cortos que
 * se renuevan mientras dure (así, si se pierde el «0» final, se apaga sola en 0,2 s) y se para al llegar a 0.
 */
static void apply_haptics(Cinema *c)
{
	if(c->action_set == XR_NULL_HANDLE || c->act_haptic == XR_NULL_HANDLE)
		return;
	for(int h = 0; h < 2; h++)
	{
		float want = c->touch_enabled ? c->rumble[h] : 0.0f;
		XrHapticActionInfo hi = { XR_TYPE_HAPTIC_ACTION_INFO };
		hi.action = c->act_haptic;
		hi.subactionPath = c->hand[h];
		if(want <= 0.01f)
		{
			if(c->rumble_applied[h] > 0.0f)
				xrStopHapticFeedback(c->session, &hi);
			c->rumble_applied[h] = 0.0f;
			continue;
		}
		// renovar al cambiar o cada ~12 fotogramas (100 ms a 120 Hz)
		if(fabsf(want - c->rumble_applied[h]) < 0.02f && ++c->rumble_frames[h] < 12)
			continue;
		c->rumble_frames[h] = 0;
		XrHapticVibration v = { XR_TYPE_HAPTIC_VIBRATION };
		v.amplitude = want > 1.0f ? 1.0f : want;
		v.duration = 200000000;   // 200 ms
		v.frequency = XR_FREQUENCY_UNSPECIFIED;
		int changed = fabsf(want - c->rumble_applied[h]) >= 0.02f;
		XrResult hr = xrApplyHapticFeedback(c->session, &hi, (const XrHapticBaseHeader *)&v);
		if(changed)
			LOGI("vibración mando %s: %.2f (resultado %d)", h ? "derecho" : "izquierdo", want, (int)hr);
		if(XR_SUCCEEDED(hr))
			c->rumble_applied[h] = want;
	}
}

/** Lee los mandos Touch y, si algo cambió, lo pasa a CinemaActivity.onXrGamepad (botones + 6 ejes). */
static void poll_touch(Cinema *c, JNIEnv *env)
{
	if(c->action_set == XR_NULL_HANDLE)
		return;
	XrActiveActionSet as = { c->action_set, XR_NULL_PATH };
	XrActionsSyncInfo sy = { XR_TYPE_ACTIONS_SYNC_INFO };
	sy.countActiveActionSets = 1;
	sy.activeActionSets = &as;
	if(XR_FAILED(xrSyncActions(c->session, &sy)))
		return;
	if(!c->gamepad_cb_checked)
	{
		c->gamepad_cb_checked = 1;
		jclass cls = (*env)->GetObjectClass(env, c->activity);
		c->gamepad_cb = (*env)->GetMethodID(env, cls, "onXrGamepad", "(IFFFFFF)V");
		if((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); c->gamepad_cb = NULL; }
		(*env)->DeleteLocalRef(env, cls);
	}
	if(!c->gamepad_cb)
		return;
	uint32_t buttons = 0;
	float axes[6] = { 0 };   // izq. x/y, der. x/y, gatillo izq., gatillo der.
	if(c->touch_enabled)
	{
		for(int i = 0; i < TB_COUNT; i++)
			if(get_bool(c, c->act_btn[i]))
				buttons |= 1u << i;
		axes[4] = get_float(c, c->act_trigger, 0);
		axes[5] = get_float(c, c->act_trigger, 1);
		for(int h = 0; h < 2; h++)
		{
			// agarres como botón, con histéresis para que no tiemblen
			float g = get_float(c, c->act_grip, h);
			int was = (c->last_buttons >> (TB_COUNT + h)) & 1;
			if(g > (was ? 0.35f : 0.6f))
				buttons |= 1u << (TB_COUNT + h);
			XrVector2f st = get_stick(c, h);
			axes[h * 2] = st.x;
			axes[h * 2 + 1] = st.y;
		}
	}
	int changed = !c->last_sent_valid || buttons != c->last_buttons;
	for(int i = 0; i < 6 && !changed; i++)
		if(fabsf(axes[i] - c->last_axes[i]) > 0.004f)
			changed = 1;
	if(!changed)
		return;
	c->last_sent_valid = 1;
	c->last_buttons = buttons;
	memcpy(c->last_axes, axes, sizeof(axes));
	(*env)->CallVoidMethod(env, c->activity, c->gamepad_cb, (jint)buttons, axes[0], axes[1], axes[2], axes[3], axes[4], axes[5]);
	if((*env)->ExceptionCheck(env))
		(*env)->ExceptionClear(env);
}

// Swapchains de superficie Android. Como en el ejemplo XrCompositor de Meta: formato, muestras,
// caras, capas y mipmaps a 0 (los decide el sistema). Se crean con la sesión ya iniciada.
static int create_surface_sc(Cinema *c, JNIEnv *env, int w, int h, XrSwapchain *out_sc, jobject *out_surf)
{
	XrSwapchainCreateInfo sc = { XR_TYPE_SWAPCHAIN_CREATE_INFO };
	sc.createFlags = 0;
	sc.usageFlags = XR_SWAPCHAIN_USAGE_SAMPLED_BIT | XR_SWAPCHAIN_USAGE_COLOR_ATTACHMENT_BIT;
	sc.format = 0;
	sc.sampleCount = 0;
	sc.faceCount = 0;
	sc.arraySize = 0;
	sc.mipCount = 0;
	sc.width = (uint32_t)w;
	sc.height = (uint32_t)h;
	jobject surf = NULL;
	if(!ok(c->create_surface_swapchain(c->session, &sc, out_sc, &surf), "swapchain de superficie") || !surf)
		return 0;
	*out_surf = (*env)->NewGlobalRef(env, surf);
	return 1;
}

/** Hilo de OpenXR: atiende un cambio de resolución pedido desde Java (crear la nueva / soltar la vieja). */
static void handle_video_resize(Cinema *c, JNIEnv *env)
{
	if(c->resize_req && c->running)
	{
		c->resize_req = 0;
		if(c->next_sc == XR_NULL_HANDLE && create_surface_sc(c, env, c->next_w, c->next_h, &c->next_sc, &c->next_surface))
		{
			c->next_ready = 1;
			LOGI("pantalla de cine nueva: %dx%d", c->next_w, c->next_h);
		}
		else
			LOGE("no se pudo crear la pantalla de cine de %dx%d", c->next_w, c->next_h);
	}
	if(c->commit_req)
	{
		c->commit_req = 0;
		if(c->next_sc == XR_NULL_HANDLE)
			return;
		XrSwapchain old_sc = c->video_sc;
		pthread_mutex_lock(&c->surf_lock);
		jobject old_surf = c->video_surface;
		c->video_sc = c->next_sc;
		c->video_surface = c->next_surface;
		c->video_w = c->next_w;
		c->video_h = c->next_h;
		c->next_sc = XR_NULL_HANDLE;
		c->next_surface = NULL;
		c->next_ready = 0;
		pthread_mutex_unlock(&c->surf_lock);
		xrDestroySwapchain(old_sc);
		if(old_surf) (*env)->DeleteGlobalRef(env, old_surf);
	}
}

static int create_swapchains(Cinema *c, JNIEnv *env)
{
	jobject vs = NULL;
	if(!create_surface_sc(c, env, c->video_w, c->video_h, &c->video_sc, &vs))
		return 0;
	pthread_mutex_lock(&c->surf_lock);
	c->video_surface = vs;
	pthread_mutex_unlock(&c->surf_lock);

	XrSwapchainCreateInfo sc = { XR_TYPE_SWAPCHAIN_CREATE_INFO };
	sc.usageFlags = XR_SWAPCHAIN_USAGE_SAMPLED_BIT | XR_SWAPCHAIN_USAGE_COLOR_ATTACHMENT_BIT;
	jobject surf;

	sc.width = HUD_W;
	sc.height = HUD_H;
	surf = NULL;
	if(ok(c->create_surface_swapchain(c->session, &sc, &c->hud_sc, &surf), "swapchain del panel") && surf)
		c->hud_surface = (*env)->NewGlobalRef(env, surf);

	LOGI("pantalla de cine creada");
	return 1;
}

static void poll_events(Cinema *c, JNIEnv *env)
{
	XrEventDataBuffer ev = { XR_TYPE_EVENT_DATA_BUFFER };
	while(xrPollEvent(c->instance, &ev) == XR_SUCCESS)
	{
		if(ev.type == XR_TYPE_EVENT_DATA_SESSION_STATE_CHANGED)
		{
			const XrEventDataSessionStateChanged *s = (const XrEventDataSessionStateChanged *)&ev;
			LOGI("estado de sesión XR: %d", (int)s->state);
			switch(s->state)
			{
				case XR_SESSION_STATE_READY:
				{
					XrSessionBeginInfo bi = { XR_TYPE_SESSION_BEGIN_INFO };
					bi.primaryViewConfigurationType = XR_VIEW_CONFIGURATION_TYPE_PRIMARY_STEREO;
					if(ok(xrBeginSession(c->session, &bi), "xrBeginSession"))
					{
						c->running = 1;
						request_best_refresh(c);
						if(c->video_sc == XR_NULL_HANDLE)
							c->state = create_swapchains(c, env) ? ST_READY : ST_ERROR;
					}
					break;
				}
				case XR_SESSION_STATE_FOCUSED:
					request_best_refresh(c);
					break;
				case XR_SESSION_STATE_STOPPING:
					xrEndSession(c->session);
					c->running = 0;
					c->perf_cpu = c->perf_gpu = 0; // al volver se aplican de nuevo
					break;
				case XR_SESSION_STATE_EXITING:
				case XR_SESSION_STATE_LOSS_PENDING:
					c->quit = 1;
					break;
				default:
					break;
			}
		}
		else if(ev.type == XR_TYPE_EVENT_DATA_DISPLAY_REFRESH_RATE_CHANGED_FB)
		{
			const XrEventDataDisplayRefreshRateChangedFB *r = (const XrEventDataDisplayRefreshRateChangedFB *)&ev;
			c->refresh = r->toDisplayRefreshRate;
			LOGI("frecuencia de pantalla: %.1f Hz", r->toDisplayRefreshRate);
			apply_perf_levels(c);
		}
		else if(ev.type == XR_TYPE_EVENT_DATA_PERF_SETTINGS_EXT)
		{
			// Aviso del sistema: CPU/GPU cerca del límite (térmico o de carga)
			const XrEventDataPerfSettingsEXT *p = (const XrEventDataPerfSettingsEXT *)&ev;
			LOGI("aviso de rendimiento: dominio %d subdominio %d nivel %d -> %d",
				(int)p->domain, (int)p->subDomain, (int)p->fromLevel, (int)p->toLevel);
		}
		ev.type = XR_TYPE_EVENT_DATA_BUFFER;
		ev.next = NULL;
	}
}

/**
 * Passthrough (ver tu sala con las cámaras): se crea la primera vez que se elige y luego solo se pausa o
 * reanuda, así cambiar de fondo es instantáneo. La opacidad oscurece la sala (debajo hay negro).
 */
static void update_passthrough(Cinema *c)
{
	if(!c->has_passthrough || c->pt_failed)
		return;
	int want = c->bg_kind == BG_PASSTHROUGH;
	if(want && c->pt_layer == XR_NULL_HANDLE)
	{
		XrPassthroughCreateInfoFB pci = { XR_TYPE_PASSTHROUGH_CREATE_INFO_FB };
		pci.flags = XR_PASSTHROUGH_IS_RUNNING_AT_CREATION_BIT_FB;
		if(!ok(c->pt_create(c->session, &pci, &c->passthrough), "xrCreatePassthroughFB"))
		{
			c->passthrough = XR_NULL_HANDLE;
			c->pt_failed = 1;
			return;
		}
		XrPassthroughLayerCreateInfoFB lci = { XR_TYPE_PASSTHROUGH_LAYER_CREATE_INFO_FB };
		lci.passthrough = c->passthrough;
		lci.flags = XR_PASSTHROUGH_IS_RUNNING_AT_CREATION_BIT_FB;
		lci.purpose = XR_PASSTHROUGH_LAYER_PURPOSE_RECONSTRUCTION_FB;
		if(!ok(c->ptl_create(c->session, &lci, &c->pt_layer), "xrCreatePassthroughLayerFB"))
		{
			c->pt_layer = XR_NULL_HANDLE;
			c->pt_failed = 1;
			return;
		}
		c->pt_running = 1;
		c->pt_opacity_applied = -1.0f;
		LOGI("passthrough activado");
	}
	else if(want && !c->pt_running)
	{
		c->pt_start(c->passthrough);
		c->ptl_resume(c->pt_layer);
		c->pt_running = 1;
	}
	else if(!want && c->pt_running)
	{
		c->ptl_pause(c->pt_layer);
		c->pt_pause(c->passthrough);
		c->pt_running = 0;
	}
	if(c->pt_running && fabsf(c->bg_opacity - c->pt_opacity_applied) > 0.001f)
	{
		XrPassthroughStyleFB st = { XR_TYPE_PASSTHROUGH_STYLE_FB };
		st.textureOpacityFactor = c->bg_opacity;
		st.edgeColor.r = st.edgeColor.g = st.edgeColor.b = st.edgeColor.a = 0.0f;
		if(ok(c->ptl_style(c->pt_layer, &st), "xrPassthroughLayerSetStyleFB"))
			c->pt_opacity_applied = c->bg_opacity;
	}
}

static void render_frame(Cinema *c)
{
	update_passthrough(c);

	XrFrameWaitInfo wi = { XR_TYPE_FRAME_WAIT_INFO };
	XrFrameState fs = { XR_TYPE_FRAME_STATE };
	if(!ok(xrWaitFrame(c->session, &wi, &fs), "xrWaitFrame"))
		return;
	XrFrameBeginInfo bi = { XR_TYPE_FRAME_BEGIN_INFO };
	if(XR_FAILED(xrBeginFrame(c->session, &bi)))
		return;

	const int eye_w = c->sbs ? c->video_w / 2 : c->video_w;
	const float aspect = (float)eye_w / (float)c->video_h;
	float radius = c->radius_m;
	float width = c->width_m;

	// Entorno 3D: abrir el paquete pedido (y cerrar el anterior) aquí, que es donde está el contexto GL
	if(c->bg_kind == BG_SCENE)
	{
		pthread_mutex_lock(&c->capture_lock);
		const int gen = c->scene_gen;
		char *path = gen != c->scene_loaded_gen && c->scene_path ? strdup(c->scene_path) : NULL;
		pthread_mutex_unlock(&c->capture_lock);
		if(gen != c->scene_loaded_gen)
		{
			scene_destroy(c->scene);
			c->scene = path ? scene_open(path) : NULL;
			c->scene_loaded_gen = gen;
			free(path);
		}
	}
	else if(c->scene)
	{
		scene_destroy(c->scene);   // libera la memoria de la GPU (cientos de MB)
		c->scene = NULL;
		c->scene_loaded_gen = -1;
	}
	// Dónde va la pantalla: encima de la pantalla de cine del entorno, en el sitio de su monitor (con el ángulo de
	// la pantalla sin entorno) o, sin entorno, donde diga Kotlin. Sobre eso, el tamaño y la distancia elegidos:
	// al acercar o alejar se conserva el ancho en metros y el ángulo de altura del centro.
	const SceneScreen *ss = c->scene ? scene_screen(c->scene) : NULL;
	const float scale = c->adj_scale, push = c->adj_push;
	float cy = 0.0f;
	if(ss && ss->kind == SCENE_SCREEN_ANCHOR)
	{
		width = ss->distance * BASE_ANGLE;
		radius = ss->distance;
		cy = ss->center_y;
	}
	else if(ss && ss->kind == SCENE_SCREEN_CINEMA)
	{
		width = fminf(ss->width, ss->height * aspect);
		radius = ss->distance;
		cy = ss->center_y;
	}
	width *= scale;
	radius *= push;
	cy *= push;
	const float height = width / aspect;

	// Pantalla curva centrada a la altura de los ojos, delante (eje -Z del espacio LOCAL)
	XrCompositionLayerCylinderKHR cyl = { XR_TYPE_COMPOSITION_LAYER_CYLINDER_KHR };
	cyl.space = c->space;
	cyl.eyeVisibility = XR_EYE_VISIBILITY_BOTH;
	cyl.subImage.swapchain = c->video_sc;
	cyl.subImage.imageRect.offset.x = 0;
	cyl.subImage.imageRect.offset.y = 0;
	cyl.subImage.imageRect.extent.width = eye_w;
	cyl.subImage.imageRect.extent.height = c->video_h;
	// Forma de la pantalla. «radius» es la distancia de la pantalla curva (el ancho ocupa width/radius rad).
	//   curva: cilindro centrado en el usuario · suave: cilindro del doble de radio con el eje detrás de él
	//   plana: rectángulo a la distancia en que ocupa el mismo ángulo. rc/cz describen la superficie para la sala 3D.
	int curve = c->curve;
	float rc, cz, dist;
	if(curve == CURVE_FLAT)
	{
		dist = width / (2.0f * tanf(width / radius / 2.0f));
		rc = 2000.0f;               // un cilindro enorme es un plano a efectos de la sala
		cz = rc - dist;
	}
	else if(curve == CURVE_SOFT)
	{
		dist = radius;
		rc = radius * 2.0f;
		cz = rc - dist;
	}
	else
	{
		dist = radius;
		rc = radius;
		cz = 0.0f;
	}
	if(ss && ss->kind == SCENE_SCREEN_CINEMA)
	{
		// la forma de la pantalla de la sala, no la de Ajustes
		dist = ss->distance * push;
		if(ss->radius > 0.0f) { curve = CURVE_FULL; rc = ss->radius * push; }
		else { curve = CURVE_FLAT; rc = 2000.0f; }
		cz = rc - dist;
	}
	c->out_width = width;
	c->out_dist = dist;
	cyl.pose.orientation.w = 1.0f;
	cyl.pose.position.y = cy;
	cyl.pose.position.z = cz;
	cyl.radius = rc;
	cyl.centralAngle = width / rc;
	cyl.aspectRatio = aspect;
	// Filtro del compositor de Meta: supermuestreo de calidad (filtra sin realzar). Su enfoque NO se usa:
	// sumado a nuestro CAS creaba halos claros en los bordes que parpadeaban con el movimiento.
	XrCompositionLayerSettingsFB settings = { XR_TYPE_COMPOSITION_LAYER_SETTINGS_FB };
	settings.layerFlags = XR_COMPOSITION_LAYER_SETTINGS_QUALITY_SUPER_SAMPLING_BIT_FB;
	if(c->has_layer_settings)
		cyl.next = &settings;

	// Pantalla plana: un rectángulo con la misma imagen y el mismo filtrado
	XrCompositionLayerQuad flat = { XR_TYPE_COMPOSITION_LAYER_QUAD };
	flat.space = c->space;
	flat.eyeVisibility = XR_EYE_VISIBILITY_BOTH;
	flat.subImage = cyl.subImage;
	flat.pose.orientation.w = 1.0f;
	flat.pose.position.y = cy;
	flat.pose.position.z = -dist;
	flat.size.width = width;
	flat.size.height = height;
	if(c->has_layer_settings)
		flat.next = &settings;

	// Panel del contador: dentro de la pantalla, en la esquina superior izquierda, un poco por delante
	// de ella y girado para mirar al usuario. Su tamaño va en proporción a la pantalla.
	XrCompositionLayerQuad quad = { XR_TYPE_COMPOSITION_LAYER_QUAD };
	quad.layerFlags = XR_COMPOSITION_LAYER_BLEND_TEXTURE_SOURCE_ALPHA_BIT | XR_COMPOSITION_LAYER_UNPREMULTIPLIED_ALPHA_BIT;
	quad.space = c->space;
	quad.eyeVisibility = XR_EYE_VISIBILITY_BOTH;
	quad.subImage.swapchain = c->hud_sc;
	quad.subImage.imageRect.extent.width = HUD_W;
	quad.subImage.imageRect.extent.height = HUD_H;
	const float hud_w = width * 0.34f;
	const float hud_h = hud_w * HUD_H / HUD_W;
	// sobre la superficie de la pantalla (cilindro de radio rc con el eje en z = cz), un 3 % por delante
	const float r = rc - dist * 0.03f;
	// ángulo (desde el frente, hacia la izquierda) del centro del panel
	const float a = width / (2.0f * rc) - (hud_w / 2.0f) / r - 0.02f * dist / rc;
	quad.size.width = hud_w;
	quad.size.height = hud_h;
	quad.pose.position.x = -r * sinf(a);
	quad.pose.position.z = cz - r * cosf(a);
	quad.pose.position.y = cy + height / 2.0f - hud_h / 2.0f - height * 0.03f;
	quad.pose.orientation.y = sinf(a / 2.0f);
	quad.pose.orientation.w = cosf(a / 2.0f);

	// 3D: una capa por ojo, cada una con su mitad de la imagen lado a lado
	XrCompositionLayerCylinderKHR cyl_r = cyl;
	XrCompositionLayerQuad flat_r = flat;
	if(c->sbs)
	{
		cyl.eyeVisibility = flat.eyeVisibility = XR_EYE_VISIBILITY_LEFT;
		cyl_r.eyeVisibility = flat_r.eyeVisibility = XR_EYE_VISIBILITY_RIGHT;
		cyl_r.subImage.imageRect.offset.x = eye_w;
		flat_r.subImage.imageRect.offset.x = eye_w;
	}

	// Fondo, debajo de todo: tu sala (passthrough) o el entorno 3D
	XrCompositionLayerPassthroughFB pt = { XR_TYPE_COMPOSITION_LAYER_PASSTHROUGH_FB };
	pt.flags = XR_COMPOSITION_LAYER_BLEND_TEXTURE_SOURCE_ALPHA_BIT;
	pt.space = XR_NULL_HANDLE;
	pt.layerHandle = c->pt_layer;
	// Entorno 3D: se pinta aquí mismo, para los dos ojos, en una capa de proyección
	XrCompositionLayerProjection room_layer;
	int room_ok = 0;
	if(fs.shouldRender && c->bg_kind == BG_SCENE && c->scene && !c->room_failed)
	{
		if(!c->room)
		{
			c->room = room_create(c->instance, c->system, c->session);
			if(!c->room) c->room_failed = 1;
		}
		if(c->room)
		{
			float light[9];
			for(int i = 0; i < 9; i++) light[i] = c->light[i];
			pthread_mutex_lock(&c->capture_lock);
			char *cap = c->room_capture;
			c->room_capture = NULL;
			pthread_mutex_unlock(&c->capture_lock);
			room_ok = room_render(c->room, c->space, fs.predictedDisplayTime, light, c->scene, cap, &room_layer);
			free(cap);
		}
	}

	const XrCompositionLayerBaseHeader *layers[5];
	uint32_t count = 0;
	if(fs.shouldRender)
	{
		if(room_ok)
			layers[count++] = (const XrCompositionLayerBaseHeader *)&room_layer;
		else if(c->bg_kind == BG_PASSTHROUGH && c->pt_running)
			layers[count++] = (const XrCompositionLayerBaseHeader *)&pt;
		if(curve == CURVE_FLAT)
		{
			layers[count++] = (const XrCompositionLayerBaseHeader *)&flat;
			if(c->sbs)
				layers[count++] = (const XrCompositionLayerBaseHeader *)&flat_r;
		}
		else
		{
			layers[count++] = (const XrCompositionLayerBaseHeader *)&cyl;
			if(c->sbs)
				layers[count++] = (const XrCompositionLayerBaseHeader *)&cyl_r;
		}
		if(c->hud_visible && c->hud_sc != XR_NULL_HANDLE)
			layers[count++] = (const XrCompositionLayerBaseHeader *)&quad;
	}
	XrFrameEndInfo ei = { XR_TYPE_FRAME_END_INFO };
	ei.displayTime = fs.predictedDisplayTime;
	ei.environmentBlendMode = XR_ENVIRONMENT_BLEND_MODE_OPAQUE;
	ei.layerCount = count;
	ei.layers = layers;
	ok(xrEndFrame(c->session, &ei), "xrEndFrame");

	// Cada ~1 s: leer la frecuencia real y, si no es la pedida, volver a pedirla (máx. 10 veces)
	if(++c->frame_count % 72 == 0 && c->get_rate)
	{
		float cur = 0.0f;
		if(XR_SUCCEEDED(c->get_rate(c->session, &cur)))
		{
			if(cur != c->refresh)
				LOGI("frecuencia actual: %.1f Hz", cur);
			c->refresh = cur;
			if(c->wanted_refresh > 0.0f && cur < c->wanted_refresh - 1.0f && c->refresh_attempts < 10)
				request_best_refresh(c);
		}
	}
}

static void cleanup(Cinema *c, JNIEnv *env)
{
	if(c->video_sc) xrDestroySwapchain(c->video_sc);
	if(c->next_sc) xrDestroySwapchain(c->next_sc);
	c->next_sc = XR_NULL_HANDLE;
	c->next_ready = 0;
	if(c->hud_sc) xrDestroySwapchain(c->hud_sc);
	scene_destroy(c->scene);
	c->scene = NULL;
	room_destroy(c->room);
	c->room = NULL;
	if(c->pt_layer) c->ptl_destroy(c->pt_layer);
	if(c->passthrough) c->pt_destroy(c->passthrough);
	c->pt_layer = XR_NULL_HANDLE;
	c->passthrough = XR_NULL_HANDLE;
	if(c->action_set) xrDestroyActionSet(c->action_set);
	c->action_set = XR_NULL_HANDLE;
	if(c->space) xrDestroySpace(c->space);
	if(c->session) xrDestroySession(c->session);
	if(c->instance) xrDestroyInstance(c->instance);
	c->video_sc = c->hud_sc = XR_NULL_HANDLE;
	c->space = XR_NULL_HANDLE;
	c->session = XR_NULL_HANDLE;
	c->instance = XR_NULL_HANDLE;
	if(c->egl_display != EGL_NO_DISPLAY && c->egl_display)
	{
		eglMakeCurrent(c->egl_display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
		if(c->egl_surface) eglDestroySurface(c->egl_display, c->egl_surface);
		if(c->egl_context) eglDestroyContext(c->egl_display, c->egl_context);
		eglTerminate(c->egl_display);
	}
}

static void *cinema_thread(void *user)
{
	Cinema *c = user;
	JNIEnv *env = NULL;
	(*c->vm)->AttachCurrentThread(c->vm, &env, NULL);

	if(!xr_init(c, env))
	{
		c->state = ST_ERROR;
	}
	else
	{
		int exit_wait = 0;
		while(1)
		{
			poll_events(c, env);
			if(c->state == ST_ERROR)
				c->quit = 1;
			if(c->quit)
			{
				// Pedir al sistema que cierre la sesión y esperar a que lo confirme (máx. ~1 s)
				if(c->running && !c->exit_requested)
				{
					xrRequestExitSession(c->session);
					c->exit_requested = 1;
				}
				if(!c->running || ++exit_wait > 100)
					break;
			}
			if(c->running && c->video_sc != XR_NULL_HANDLE)
			{
				handle_video_resize(c, env);
				render_frame(c);
				poll_touch(c, env);
				apply_haptics(c);
			}
			else
				usleep(10000);
		}
		if(c->state != ST_ERROR)
			c->state = ST_ENDED;
	}

	cleanup(c, env);
	(*c->vm)->DetachCurrentThread(c->vm);
	return NULL;
}

// ------------------------------------------------------------------- JNI

#define CINEMA_FCN(name) Java_com_metallic_chiaki_cinema_CinemaNative_##name

JNIEXPORT jlong JNICALL CINEMA_FCN(create)(JNIEnv *env, jobject obj, jobject activity, jint video_w, jint video_h, jboolean sbs)
{
	Cinema *c = calloc(1, sizeof(Cinema));
	(*env)->GetJavaVM(env, &c->vm);
	c->activity = (*env)->NewGlobalRef(env, activity);
	c->video_w = video_w > 0 ? video_w : 1920;
	c->video_h = video_h > 0 ? video_h : 1080;
	c->sbs = sbs ? 1 : 0;
	c->touch_enabled = 1;
	c->width_m = 4.6f;
	c->radius_m = 3.4f;
	c->adj_scale = c->adj_push = 1.0f;
	c->hud_visible = 1;
	c->state = ST_STARTING;
	pthread_mutex_init(&c->capture_lock, NULL);
	pthread_mutex_init(&c->surf_lock, NULL);
	// luz por defecto (sin partida): blanco cálido tenue
	for(int i = 0; i < 3; i++) { c->light[i * 3] = 0.55f; c->light[i * 3 + 1] = 0.5f; c->light[i * 3 + 2] = 0.45f; }
	if(pthread_create(&c->thread, NULL, cinema_thread, c) != 0)
	{
		(*env)->DeleteGlobalRef(env, c->activity);
		free(c);
		return 0;
	}
	return (jlong)(intptr_t)c;
}

JNIEXPORT jint JNICALL CINEMA_FCN(state)(JNIEnv *env, jobject obj, jlong ptr)
{
	Cinema *c = (Cinema *)(intptr_t)ptr;
	if(!c) return ST_ERROR;
	if(c->state == ST_READY && c->quit) return ST_ENDED;
	return c->state;
}

JNIEXPORT jobject JNICALL CINEMA_FCN(videoSurface)(JNIEnv *env, jobject obj, jlong ptr)
{
	Cinema *c = (Cinema *)(intptr_t)ptr;
	if(!c || c->state != ST_READY) return NULL;
	pthread_mutex_lock(&c->surf_lock);
	jobject r = c->video_surface ? (*env)->NewLocalRef(env, c->video_surface) : NULL;
	pthread_mutex_unlock(&c->surf_lock);
	return r;
}

/** Pedir una pantalla de cine de otro tamaño (en píxeles, lado a lado). Llega por [pendingVideoSurface]. */
JNIEXPORT void JNICALL CINEMA_FCN(resizeVideo)(JNIEnv *env, jobject obj, jlong ptr, jint w, jint h)
{
	Cinema *c = (Cinema *)(intptr_t)ptr;
	if(!c || c->next_ready || c->next_sc) return;
	c->next_w = w;
	c->next_h = h;
	c->resize_req = 1;
}

/** La superficie nueva, cuando ya existe (NULL mientras tanto). */
JNIEXPORT jobject JNICALL CINEMA_FCN(pendingVideoSurface)(JNIEnv *env, jobject obj, jlong ptr)
{
	Cinema *c = (Cinema *)(intptr_t)ptr;
	if(!c || !c->next_ready) return NULL;
	pthread_mutex_lock(&c->surf_lock);
	jobject r = c->next_surface ? (*env)->NewLocalRef(env, c->next_surface) : NULL;
	pthread_mutex_unlock(&c->surf_lock);
	return r;
}

/** Java ya pinta en la superficie nueva: mostrarla y soltar la vieja. */
JNIEXPORT void JNICALL CINEMA_FCN(commitVideo)(JNIEnv *env, jobject obj, jlong ptr)
{
	Cinema *c = (Cinema *)(intptr_t)ptr;
	if(c && c->next_ready) c->commit_req = 1;
}

JNIEXPORT jobject JNICALL CINEMA_FCN(hudSurface)(JNIEnv *env, jobject obj, jlong ptr)
{
	Cinema *c = (Cinema *)(intptr_t)ptr;
	return (c && c->state == ST_READY) ? c->hud_surface : NULL;
}

JNIEXPORT jfloat JNICALL CINEMA_FCN(refreshRate)(JNIEnv *env, jobject obj, jlong ptr)
{
	Cinema *c = (Cinema *)(intptr_t)ptr;
	return c ? c->refresh : 0.0f;
}

JNIEXPORT void JNICALL CINEMA_FCN(setScreen)(JNIEnv *env, jobject obj, jlong ptr, jfloat width_m, jfloat radius_m)
{
	Cinema *c = (Cinema *)(intptr_t)ptr;
	if(!c) return;
	c->width_m = width_m;
	c->radius_m = radius_m;
}

/** Forma de la pantalla: 0 curva, 1 suave, 2 plana. */
JNIEXPORT void JNICALL CINEMA_FCN(setCurve)(JNIEnv *env, jobject obj, jlong ptr, jint curve)
{
	Cinema *c = (Cinema *)(intptr_t)ptr;
	if(c) c->curve = curve < CURVE_FULL ? CURVE_FULL : (curve > CURVE_FLAT ? CURVE_FLAT : curve);
}

JNIEXPORT void JNICALL CINEMA_FCN(setHudVisible)(JNIEnv *env, jobject obj, jlong ptr, jboolean visible)
{
	Cinema *c = (Cinema *)(intptr_t)ptr;
	if(c) c->hud_visible = visible ? 1 : 0;
}

JNIEXPORT void JNICALL CINEMA_FCN(setTouchGamepad)(JNIEnv *env, jobject obj, jlong ptr, jboolean enabled)
{
	Cinema *c = (Cinema *)(intptr_t)ptr;
	if(c) c->touch_enabled = enabled ? 1 : 0;
}

JNIEXPORT void JNICALL CINEMA_FCN(setRumble)(JNIEnv *env, jobject obj, jlong ptr, jfloat left, jfloat right)
{
	Cinema *c = (Cinema *)(intptr_t)ptr;
	if(!c) return;
	c->rumble[0] = left;
	c->rumble[1] = right;
}

/** Fondos posibles en estas gafas: bit 0 = passthrough, bit 3 = entornos 3D. Válido con el estado READY. */
JNIEXPORT jint JNICALL CINEMA_FCN(backgroundSupport)(JNIEnv *env, jobject obj, jlong ptr)
{
	Cinema *c = (Cinema *)(intptr_t)ptr;
	if(!c || c->state != ST_READY) return 0;
	return (c->has_passthrough && !c->pt_failed ? 1 : 0) | (c->room_failed ? 0 : 8);
}

/** Tamaño y distancia elegidos por el usuario, como factores sobre la colocación de cada fondo (1 = como viene). */
JNIEXPORT void JNICALL CINEMA_FCN(setScreenAdjust)(JNIEnv *env, jobject obj, jlong ptr, jfloat scale, jfloat push)
{
	Cinema *c = (Cinema *)(intptr_t)ptr;
	if(!c) return;
	c->adj_scale = scale < 0.2f ? 0.2f : (scale > 5.0f ? 5.0f : scale);
	c->adj_push = push < 0.2f ? 0.2f : (push > 5.0f ? 5.0f : push);
}

/** La pantalla tal como se está pintando: ancho y distancia al centro, en metros (0 antes del primer fotograma). */
JNIEXPORT jfloatArray JNICALL CINEMA_FCN(screenGeometry)(JNIEnv *env, jobject obj, jlong ptr)
{
	Cinema *c = (Cinema *)(intptr_t)ptr;
	jfloat v[2] = { c ? c->out_width : 0.0f, c ? c->out_dist : 0.0f };
	jfloatArray a = (*env)->NewFloatArray(env, 2);
	if(a) (*env)->SetFloatArrayRegion(env, a, 0, 2, v);
	return a;
}

/** Color de la imagen (sRGB 0..1: izquierda, centro, derecha) con el que la pantalla ilumina el entorno 3D. */
JNIEXPORT void JNICALL CINEMA_FCN(setScreenLight)(JNIEnv *env, jobject obj, jlong ptr, jfloatArray rgb)
{
	Cinema *c = (Cinema *)(intptr_t)ptr;
	if(!c || !rgb || (*env)->GetArrayLength(env, rgb) < 9) return;
	jfloat v[9];
	(*env)->GetFloatArrayRegion(env, rgb, 0, 9, v);
	for(int i = 0; i < 9; i++) c->light[i] = v[i];
}

/** Depuración: guardar la vista del ojo izquierdo de la sala 3D en `path` (RGBA crudo, cabecera «ancho alto\n»). */
JNIEXPORT void JNICALL CINEMA_FCN(captureRoom)(JNIEnv *env, jobject obj, jlong ptr, jstring path)
{
	Cinema *c = (Cinema *)(intptr_t)ptr;
	if(!c || !path) return;
	const char *p = (*env)->GetStringUTFChars(env, path, NULL);
	pthread_mutex_lock(&c->capture_lock);
	free(c->room_capture);
	c->room_capture = strdup(p);
	pthread_mutex_unlock(&c->capture_lock);
	(*env)->ReleaseStringUTFChars(env, path, p);
}

/** Paquete .qpenv para el fondo BG_SCENE (null = ninguno). Se abre en el hilo de render al elegir ese fondo. */
JNIEXPORT void JNICALL CINEMA_FCN(setScene)(JNIEnv *env, jobject obj, jlong ptr, jstring path)
{
	Cinema *c = (Cinema *)(intptr_t)ptr;
	if(!c) return;
	const char *p = path ? (*env)->GetStringUTFChars(env, path, NULL) : NULL;
	pthread_mutex_lock(&c->capture_lock);
	if(!(p && c->scene_path && !strcmp(p, c->scene_path)) && !(!p && !c->scene_path))
	{
		free(c->scene_path);
		c->scene_path = p ? strdup(p) : NULL;
		c->scene_gen++;
	}
	pthread_mutex_unlock(&c->capture_lock);
	if(p) (*env)->ReleaseStringUTFChars(env, path, p);
}

JNIEXPORT void JNICALL CINEMA_FCN(setBackground)(JNIEnv *env, jobject obj, jlong ptr, jint kind, jfloat opacity)
{
	Cinema *c = (Cinema *)(intptr_t)ptr;
	if(!c) return;
	c->bg_opacity = opacity < 0.0f ? 0.0f : (opacity > 1.0f ? 1.0f : opacity);
	c->bg_kind = kind;
}

JNIEXPORT void JNICALL CINEMA_FCN(destroy)(JNIEnv *env, jobject obj, jlong ptr)
{
	Cinema *c = (Cinema *)(intptr_t)ptr;
	if(!c) return;
	c->quit = 1;
	pthread_join(c->thread, NULL);
	if(c->video_surface) (*env)->DeleteGlobalRef(env, c->video_surface);
	if(c->hud_surface) (*env)->DeleteGlobalRef(env, c->hud_surface);
	if(c->next_surface) (*env)->DeleteGlobalRef(env, c->next_surface);
	free(c->room_capture);
	free(c->scene_path);
	pthread_mutex_destroy(&c->capture_lock);
	pthread_mutex_destroy(&c->surf_lock);
	(*env)->DeleteGlobalRef(env, c->activity);
	free(c);
}
