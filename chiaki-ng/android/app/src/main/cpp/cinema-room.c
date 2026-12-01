// Quest Play – capa 3D alrededor de la pantalla, donde se pinta el entorno (cinema-scene.c).
//
// Se pinta cada fotograma para cada ojo en una capa de proyección OpenXR que va DEBAJO de la pantalla del juego
// (esa la sigue componiendo el sistema, sin pasar por aquí: no cuesta calidad al vídeo). Al ser 3D de verdad hay
// paralaje al mover la cabeza.
//
// Unidades: metros, espacio LOCAL (los ojos en el origen, mirando a -Z).

#include "cinema-room.h"

#include <android/log.h>
#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define TAG "QuestPlayRoom"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

#define MAX_IMAGES 8
#define RES_SCALE 0.65f    // resolución respecto a la recomendada: es el fondo, no hace falta más
#define MSAA 4

typedef void (*PFN_FBTex2DMS)(GLenum, GLenum, GLenum, GLuint, GLint, GLsizei);
typedef void (*PFN_RBStorageMS)(GLenum, GLsizei, GLenum, GLsizei, GLsizei);

struct CinemaRoom
{
	XrSession session;
	int w, h, srgb;
	XrSwapchain sc[2];
	uint32_t n_img[2];
	GLuint fbo[2][MAX_IMAGES];
	GLuint depth[2];
	XrCompositionLayerProjectionView views[2];
};

// ---------------------------------------------------------------- creación
static int ok(XrResult r, const char *what)
{
	if(XR_FAILED(r)) { LOGE("%s falló: %d", what, (int)r); return 0; }
	return 1;
}

CinemaRoom *room_create(XrInstance instance, XrSystemId system, XrSession session)
{
	CinemaRoom *r = calloc(1, sizeof(CinemaRoom));
	r->session = session;

	XrViewConfigurationView vcv[2] = { { XR_TYPE_VIEW_CONFIGURATION_VIEW }, { XR_TYPE_VIEW_CONFIGURATION_VIEW } };
	uint32_t nv = 0;
	if(!ok(xrEnumerateViewConfigurationViews(instance, system, XR_VIEW_CONFIGURATION_TYPE_PRIMARY_STEREO, 2, &nv, vcv), "vistas") || nv != 2)
		goto fail;
	r->w = (int)(vcv[0].recommendedImageRectWidth * RES_SCALE) & ~1;
	r->h = (int)(vcv[0].recommendedImageRectHeight * RES_SCALE) & ~1;

	// Formato: sRGB si se puede (la luz se calcula en lineal)
	uint32_t nf = 0;
	xrEnumerateSwapchainFormats(session, 0, &nf, NULL);
	int64_t *fmts = calloc(nf ? nf : 1, sizeof(int64_t));
	if(XR_FAILED(xrEnumerateSwapchainFormats(session, nf, &nf, fmts))) nf = 0;
	int64_t fmt = 0;
	for(uint32_t i = 0; i < nf; i++)
		if(fmts[i] == GL_SRGB8_ALPHA8) fmt = GL_SRGB8_ALPHA8;
	if(!fmt)
		for(uint32_t i = 0; i < nf; i++)
			if(fmts[i] == GL_RGBA8) fmt = GL_RGBA8;
	if(!fmt)
	{
		LOGE("sin formato de color (%u formatos)", nf);
		for(uint32_t i = 0; i < nf && i < 40; i++) LOGE("  formato 0x%llx", (unsigned long long)fmts[i]);
	}
	free(fmts);
	if(!fmt) goto fail;
	r->srgb = fmt == GL_SRGB8_ALPHA8;

	PFN_FBTex2DMS fb_ms = (PFN_FBTex2DMS)eglGetProcAddress("glFramebufferTexture2DMultisampleEXT");
	PFN_RBStorageMS rb_ms = (PFN_RBStorageMS)eglGetProcAddress("glRenderbufferStorageMultisampleEXT");
	const int msaa = fb_ms && rb_ms;

	for(int e = 0; e < 2; e++)
	{
		XrSwapchainCreateInfo ci = { XR_TYPE_SWAPCHAIN_CREATE_INFO };
		ci.usageFlags = XR_SWAPCHAIN_USAGE_COLOR_ATTACHMENT_BIT | XR_SWAPCHAIN_USAGE_SAMPLED_BIT;
		ci.format = fmt;
		ci.sampleCount = 1;
		ci.width = (uint32_t)r->w;
		ci.height = (uint32_t)r->h;
		ci.faceCount = 1;
		ci.arraySize = 1;
		ci.mipCount = 1;
		if(!ok(xrCreateSwapchain(session, &ci, &r->sc[e]), "swapchain del entorno"))
			goto fail;
		XrSwapchainImageOpenGLESKHR imgs[MAX_IMAGES];
		for(int i = 0; i < MAX_IMAGES; i++) { memset(&imgs[i], 0, sizeof(imgs[i])); imgs[i].type = XR_TYPE_SWAPCHAIN_IMAGE_OPENGL_ES_KHR; }
		if(!ok(xrEnumerateSwapchainImages(r->sc[e], MAX_IMAGES, &r->n_img[e], (XrSwapchainImageBaseHeader *)imgs), "imágenes del entorno"))
			goto fail;
		glGenRenderbuffers(1, &r->depth[e]);
		glBindRenderbuffer(GL_RENDERBUFFER, r->depth[e]);
		if(msaa) rb_ms(GL_RENDERBUFFER, MSAA, GL_DEPTH_COMPONENT24, r->w, r->h);
		else glRenderbufferStorage(GL_RENDERBUFFER, GL_DEPTH_COMPONENT24, r->w, r->h);
		glGenFramebuffers((GLsizei)r->n_img[e], r->fbo[e]);
		for(uint32_t i = 0; i < r->n_img[e]; i++)
		{
			glBindFramebuffer(GL_FRAMEBUFFER, r->fbo[e][i]);
			if(msaa) fb_ms(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, imgs[i].image, 0, MSAA);
			else glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, imgs[i].image, 0);
			glFramebufferRenderbuffer(GL_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_RENDERBUFFER, r->depth[e]);
			if(glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE) { LOGE("FBO del entorno incompleto"); goto fail; }
		}
	}
	glBindFramebuffer(GL_FRAMEBUFFER, 0);

	LOGI("capa 3D lista: %dx%d por ojo, %s, MSAA %s", r->w, r->h, r->srgb ? "sRGB" : "RGBA8", msaa ? "4x" : "no");
	return r;
fail:
	room_destroy(r);
	return NULL;
}

void room_destroy(CinemaRoom *r)
{
	if(!r) return;
	for(int e = 0; e < 2; e++)
	{
		if(r->n_img[e]) glDeleteFramebuffers((GLsizei)r->n_img[e], r->fbo[e]);
		if(r->depth[e]) glDeleteRenderbuffers(1, &r->depth[e]);
		if(r->sc[e]) xrDestroySwapchain(r->sc[e]);
	}
	free(r);
}

// ---------------------------------------------------------------- matrices (columna mayor)
static void mat_proj(float *m, XrFovf f, float nearz, float farz)
{
	float l = tanf(f.angleLeft), rr = tanf(f.angleRight), u = tanf(f.angleUp), d = tanf(f.angleDown);
	float w = rr - l, h = u - d;
	memset(m, 0, 16 * sizeof(float));
	m[0] = 2.0f / w;
	m[5] = 2.0f / h;
	m[8] = (rr + l) / w;
	m[9] = (u + d) / h;
	m[10] = -(farz + nearz) / (farz - nearz);
	m[11] = -1.0f;
	m[14] = -2.0f * farz * nearz / (farz - nearz);
}

/** Matriz de vista: la inversa de la pose del ojo. */
static void mat_view(float *m, XrPosef p)
{
	float x = p.orientation.x, y = p.orientation.y, z = p.orientation.z, w = p.orientation.w;
	float r00 = 1 - 2 * (y * y + z * z), r01 = 2 * (x * y - w * z), r02 = 2 * (x * z + w * y);
	float r10 = 2 * (x * y + w * z), r11 = 1 - 2 * (x * x + z * z), r12 = 2 * (y * z - w * x);
	float r20 = 2 * (x * z - w * y), r21 = 2 * (y * z + w * x), r22 = 1 - 2 * (x * x + y * y);
	float tx = p.position.x, ty = p.position.y, tz = p.position.z;
	// Rᵀ en las columnas
	m[0] = r00; m[4] = r10; m[8] = r20;
	m[1] = r01; m[5] = r11; m[9] = r21;
	m[2] = r02; m[6] = r12; m[10] = r22;
	m[3] = 0; m[7] = 0; m[11] = 0;
	m[12] = -(r00 * tx + r10 * ty + r20 * tz);
	m[13] = -(r01 * tx + r11 * ty + r21 * tz);
	m[14] = -(r02 * tx + r12 * ty + r22 * tz);
	m[15] = 1;
}

static float to_linear(float v) { v = v < 0 ? 0 : (v > 1 ? 1 : v); return powf(v, 2.2f); }

// ---------------------------------------------------------------- dibujo
int room_render(CinemaRoom *r, XrSpace space, XrTime time, const float light[9], Scene *scene,
	const char *capture_path, XrCompositionLayerProjection *layer)
{
	// El entorno se sube a la GPU poco a poco; mientras, la capa sale negra
	const int scene_ready = scene && scene_prepare(scene) == 1;
	float scene_light[9];
	for(int i = 0; i < 9; i++) scene_light[i] = to_linear(light[i]);

	XrViewLocateInfo li = { XR_TYPE_VIEW_LOCATE_INFO };
	li.viewConfigurationType = XR_VIEW_CONFIGURATION_TYPE_PRIMARY_STEREO;
	li.displayTime = time;
	li.space = space;
	XrViewState vs = { XR_TYPE_VIEW_STATE };
	XrView views[2] = { { XR_TYPE_VIEW }, { XR_TYPE_VIEW } };
	uint32_t nv = 0;
	if(XR_FAILED(xrLocateViews(r->session, &li, &vs, 2, &nv, views)) || nv != 2)
		return 0;
	if(!(vs.viewStateFlags & XR_VIEW_STATE_POSITION_VALID_BIT) || !(vs.viewStateFlags & XR_VIEW_STATE_ORIENTATION_VALID_BIT))
		return 0;

	glEnable(GL_DEPTH_TEST);
	glDepthFunc(GL_LEQUAL);
	glDisable(GL_CULL_FACE);
	glDisable(GL_BLEND);

	for(int e = 0; e < 2; e++)
	{
		uint32_t idx = 0;
		XrSwapchainImageAcquireInfo ai = { XR_TYPE_SWAPCHAIN_IMAGE_ACQUIRE_INFO };
		if(XR_FAILED(xrAcquireSwapchainImage(r->sc[e], &ai, &idx)))
			return 0;
		XrSwapchainImageWaitInfo wi = { XR_TYPE_SWAPCHAIN_IMAGE_WAIT_INFO };
		wi.timeout = XR_INFINITE_DURATION;
		xrWaitSwapchainImage(r->sc[e], &wi);

		glBindFramebuffer(GL_FRAMEBUFFER, r->fbo[e][idx]);
		glViewport(0, 0, r->w, r->h);
		glClearColor(0, 0, 0, 1);
		glClear(GL_COLOR_BUFFER_BIT | GL_DEPTH_BUFFER_BIT);
		float proj[16], view[16];
		mat_proj(proj, views[e].fov, 0.05f, 8000.0f);   // el río tiene montañas a 3,7 km
		mat_view(view, views[e].pose);
		if(scene_ready) scene_draw(scene, proj, view, scene_light, r->srgb);

		if(e == 0 && capture_path)
		{
			unsigned char *px = malloc((size_t)r->w * r->h * 4);
			glReadPixels(0, 0, r->w, r->h, GL_RGBA, GL_UNSIGNED_BYTE, px);
			FILE *f = fopen(capture_path, "wb");
			if(f) { fprintf(f, "%d %d\n", r->w, r->h); fwrite(px, 4, (size_t)r->w * r->h, f); fclose(f); LOGI("captura del entorno: %s", capture_path); }
			free(px);
		}
		const GLenum discard = GL_DEPTH_ATTACHMENT;
		glInvalidateFramebuffer(GL_FRAMEBUFFER, 1, &discard);

		XrSwapchainImageReleaseInfo ri = { XR_TYPE_SWAPCHAIN_IMAGE_RELEASE_INFO };
		xrReleaseSwapchainImage(r->sc[e], &ri);

		XrCompositionLayerProjectionView *pv = &r->views[e];
		memset(pv, 0, sizeof(*pv));
		pv->type = XR_TYPE_COMPOSITION_LAYER_PROJECTION_VIEW;
		pv->pose = views[e].pose;
		pv->fov = views[e].fov;
		pv->subImage.swapchain = r->sc[e];
		pv->subImage.imageRect.extent.width = r->w;
		pv->subImage.imageRect.extent.height = r->h;
	}
	glBindFramebuffer(GL_FRAMEBUFFER, 0);

	memset(layer, 0, sizeof(*layer));
	layer->type = XR_TYPE_COMPOSITION_LAYER_PROJECTION;
	layer->space = space;
	layer->viewCount = 2;
	layer->views = r->views;
	return 1;
}
