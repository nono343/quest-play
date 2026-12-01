// Quest Play – sala de cine en 3D alrededor de la pantalla.
//
// Se pinta cada fotograma para cada ojo en una capa de proyección OpenXR que va DEBAJO de la pantalla curva
// (esa la sigue componiendo el sistema, sin pasar por aquí: no cuesta calidad al vídeo). Al ser 3D de verdad
// hay paralaje al mover la cabeza, y la pantalla ilumina la sala con el color de la imagen del juego.
//
// Unidades: metros, espacio LOCAL (los ojos en el origen, mirando a -Z). La sala se genera por código y se
// adapta al tamaño y la distancia de la pantalla: gradas que bajan hacia ella sin tapar nunca su borde inferior.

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

// Materiales (mismo orden que en el sombreador)
enum { M_WALL, M_FLOOR, M_SEAT, M_PLASTIC, M_CEILING, M_MASK, M_STEP, M_SCONCE, M_STAGE, M_PANEL, M_FRAME };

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
	GLuint prog, vao, vbo;
	int n_verts;
	float built_w, built_r, built_cz, built_h;
	XrCompositionLayerProjectionView views[2];
	GLint u_vp, u_cam, u_spos, u_snrm, u_scol, u_sarea, u_ppos, u_pcol, u_screen, u_avg, u_srgb;
	float sconce[4][3];
};

// ---------------------------------------------------------------- geometría
typedef struct { float *v; int n, cap; } Mesh;

static void vert(Mesh *m, float x, float y, float z, float nx, float ny, float nz, int mat)
{
	if(m->n + 7 > m->cap)
	{
		m->cap = m->cap ? m->cap * 2 : 4096;
		m->v = realloc(m->v, sizeof(float) * m->cap);
	}
	float *p = m->v + m->n;
	p[0] = x; p[1] = y; p[2] = z; p[3] = nx; p[4] = ny; p[5] = nz; p[6] = (float)mat;
	m->n += 7;
}

/** Cuadrilátero a-b-c-d (en orden) con su normal. */
static void quad(Mesh *m, const float *a, const float *b, const float *c, const float *d, float nx, float ny, float nz, int mat)
{
	const float *t[6] = { a, b, c, a, c, d };
	for(int i = 0; i < 6; i++)
		vert(m, t[i][0], t[i][1], t[i][2], nx, ny, nz, mat);
}

/** Caja con las normales hacia fuera. */
static void box(Mesh *m, float x0, float y0, float z0, float x1, float y1, float z1, int mat)
{
	float p[8][3] = {
		{ x0, y0, z0 }, { x1, y0, z0 }, { x1, y1, z0 }, { x0, y1, z0 },
		{ x0, y0, z1 }, { x1, y0, z1 }, { x1, y1, z1 }, { x0, y1, z1 } };
	quad(m, p[1], p[2], p[6], p[5], 1, 0, 0, mat);
	quad(m, p[0], p[4], p[7], p[3], -1, 0, 0, mat);
	quad(m, p[3], p[7], p[6], p[2], 0, 1, 0, mat);
	quad(m, p[0], p[1], p[5], p[4], 0, -1, 0, mat);
	quad(m, p[4], p[5], p[6], p[7], 0, 0, 1, mat);
	quad(m, p[0], p[3], p[2], p[1], 0, 0, -1, mat);
}

/** Butaca mirando a -Z, apoyada en el suelo fy. */
static void seat(Mesh *m, float x, float z, float fy, int cushion)
{
	if(cushion)
	{
		box(m, x - 0.24f, fy + 0.40f, z - 0.22f, x + 0.24f, fy + 0.50f, z + 0.20f, M_SEAT);     // asiento
		box(m, x - 0.25f, fy + 0.45f, z + 0.18f, x + 0.25f, fy + 1.02f, z + 0.30f, M_SEAT);     // respaldo
		box(m, x - 0.23f, fy + 0.98f, z + 0.16f, x + 0.23f, fy + 1.06f, z + 0.30f, M_SEAT);     // remate
		box(m, x - 0.18f, fy, z - 0.02f, x + 0.18f, fy + 0.40f, z + 0.20f, M_PLASTIC);          // base
	}
	// reposabrazos a la derecha (el de la izquierda lo pone la butaca de al lado)
	box(m, x + 0.27f, fy + 0.62f, z - 0.24f, x + 0.33f, fy + 0.67f, z + 0.20f, M_PLASTIC);
	box(m, x + 0.28f, fy, z + 0.02f, x + 0.32f, fy + 0.62f, z + 0.14f, M_PLASTIC);
}

/** Trozo de superficie cilíndrica (radio rad, eje en z = cz, ángulos a0..a1, alturas y0..y1) mirando hacia el eje. */
static void cyl_patch(Mesh *m, float rad, float cz, float a0, float a1, float y0, float y1, int segs, int mat)
{
	for(int i = 0; i < segs; i++)
	{
		float b0 = a0 + (a1 - a0) * i / segs, b1 = a0 + (a1 - a0) * (i + 1) / segs;
		float bm = (b0 + b1) / 2.0f;
		float p0[3] = { rad * sinf(b0), y0, cz - rad * cosf(b0) }, p1[3] = { rad * sinf(b1), y0, cz - rad * cosf(b1) };
		float p2[3] = { rad * sinf(b1), y1, cz - rad * cosf(b1) }, p3[3] = { rad * sinf(b0), y1, cz - rad * cosf(b0) };
		quad(m, p0, p1, p2, p3, -sinf(bm), 0, cosf(bm), mat);
	}
}

/**
 * Pared de la pantalla: curva y con el MISMO radio que la pantalla del juego (que el sistema pinta encima),
 * con un hueco exacto para ella y un marco fino. Así la imagen queda encajada desde cualquier punto de vista.
 */
static void screen_wall(Mesh *m, float R, float cz, float half, float H, float floor_y, float ceil_y, float wall_x)
{
	const float rw = R + 0.02f;                  // un pelo detrás de la imagen
	// hasta dónde llega la pared curva a cada lado (sin atravesar las paredes laterales)
	const float side = fminf(half + 0.55f, asinf(fminf(1.0f, (wall_x - 0.05f) / rw)));
	const int segs = 48;
	cyl_patch(m, rw, cz, -half, half, floor_y, -H / 2.0f, segs, M_MASK);    // debajo
	cyl_patch(m, rw, cz, -half, half, H / 2.0f, ceil_y, segs, M_MASK);      // encima
	cyl_patch(m, rw, cz, -side, -half, floor_y, ceil_y, 12, M_MASK);        // izquierda
	cyl_patch(m, rw, cz, half, side, floor_y, ceil_y, 12, M_MASK);          // derecha
	// marco: 5 cm alrededor del hueco, apenas por delante de la pared
	const float fr = R + 0.005f, fw = 0.05f, fa = fw / R;
	cyl_patch(m, fr, cz, -half - fa, half + fa, -H / 2.0f - fw, -H / 2.0f, segs, M_FRAME);
	cyl_patch(m, fr, cz, -half - fa, half + fa, H / 2.0f, H / 2.0f + fw, segs, M_FRAME);
	cyl_patch(m, fr, cz, -half - fa, -half, -H / 2.0f, H / 2.0f, 1, M_FRAME);
	cyl_patch(m, fr, cz, half, half + fa, -H / 2.0f, H / 2.0f, 1, M_FRAME);
}

static void build(CinemaRoom *r, Mesh *m, float W, float R, float cz, float H)
{
	const float half = W / R / 2.0f;
	const float sx = R * sinf(half);
	const float D = R - cz;                      // distancia al centro de la pantalla (R y cz: su cilindro)
	const float scr_bot = -H / 2.0f, scr_top = H / 2.0f;
	const float eye_floor = -1.2f;
	const float wall_x = fmaxf(sx + 1.6f, 4.2f);
	const float z_front = -D - 0.4f;
	const float row_d = 1.1f;

	// Filas: 0 la del usuario; hacia delante bajan lo justo para no tapar la pantalla; detrás suben
	float row_z[16], row_y[16];
	int n_rows = 0;
	row_z[n_rows] = 0.0f; row_y[n_rows] = eye_floor; n_rows++;
	for(int k = 1; k < 8; k++)
	{
		float z = -row_d * k;
		if(z > 0.0f || z < -D + 1.8f) break;
		// el remate del respaldo (fy + 1.06 en z + 0.3) bajo la línea ojo → borde inferior de la pantalla
		float zt = z + 0.3f;
		float sight = scr_bot * (-zt) / D;
		float fy = fminf(row_y[n_rows - 1] - 0.22f, sight - 1.06f - 0.08f);
		row_z[n_rows] = z; row_y[n_rows] = fy; n_rows++;
	}
	const int n_front_rows = n_rows;
	for(int k = 1; k <= 3; k++) { row_z[n_rows] = row_d * k; row_y[n_rows] = eye_floor + 0.38f * k; n_rows++; }

	float lowest = eye_floor;
	for(int i = 0; i < n_rows; i++) lowest = fminf(lowest, row_y[i]);
	const float floor_y = fminf(lowest - 0.3f, scr_bot - 0.6f);
	const float ceil_y = fmaxf(scr_top + 1.5f, 3.2f);
	const float z_back = row_z[n_rows - 1] + 0.9f;

	// Caja de la sala (normales hacia dentro)
	{
		float a[3], b[3], c[3], d[3];
		#define P(v, X, Y, Z) (v[0] = X, v[1] = Y, v[2] = Z)
		P(a, -wall_x, floor_y, z_front); P(b, wall_x, floor_y, z_front); P(c, wall_x, floor_y, z_back); P(d, -wall_x, floor_y, z_back);
		quad(m, a, b, c, d, 0, 1, 0, M_FLOOR);
		P(a, -wall_x, ceil_y, z_front); P(b, wall_x, ceil_y, z_front); P(c, wall_x, ceil_y, z_back); P(d, -wall_x, ceil_y, z_back);
		quad(m, a, b, c, d, 0, -1, 0, M_CEILING);
		P(a, -wall_x, floor_y, z_front); P(b, wall_x, floor_y, z_front); P(c, wall_x, ceil_y, z_front); P(d, -wall_x, ceil_y, z_front);
		quad(m, a, b, c, d, 0, 0, 1, M_MASK);
		P(a, -wall_x, floor_y, z_back); P(b, wall_x, floor_y, z_back); P(c, wall_x, ceil_y, z_back); P(d, -wall_x, ceil_y, z_back);
		quad(m, a, b, c, d, 0, 0, -1, M_WALL);
		P(a, -wall_x, floor_y, z_front); P(b, -wall_x, floor_y, z_back); P(c, -wall_x, ceil_y, z_back); P(d, -wall_x, ceil_y, z_front);
		quad(m, a, b, c, d, 1, 0, 0, M_WALL);
		P(a, wall_x, floor_y, z_front); P(b, wall_x, floor_y, z_back); P(c, wall_x, ceil_y, z_back); P(d, wall_x, ceil_y, z_front);
		quad(m, a, b, c, d, -1, 0, 0, M_WALL);
		#undef P
	}

	screen_wall(m, R, cz, half, H, floor_y, ceil_y, wall_x);

	// Escenario bajo la pantalla (madera brillante: refleja la imagen). Llega hasta la pared curva.
	const float stage_top = scr_bot - 0.15f;
	if(stage_top > floor_y + 0.1f)
		box(m, -sx - 0.6f, floor_y, -D - 0.05f, sx + 0.6f, stage_top, cz - R * cosf(half) + 0.7f, M_STAGE);

	// Gradas, butacas y luces de escalón
	const float seat_span = wall_x - 1.3f;
	for(int i = 0; i < n_rows; i++)
	{
		float z = row_z[i], fy = row_y[i];
		float z0 = z - row_d / 2.0f, z1 = z + row_d / 2.0f;
		if(i == n_rows - 1) z1 = z_back;
		if(fy > floor_y + 0.01f)
			box(m, -wall_x, floor_y, z0, wall_x, fy, z1, M_FLOOR);
		for(int j = -12; j <= 12; j++)
		{
			float x = 0.6f * j;
			if(fabsf(x) > seat_span) continue;
			// en la fila del usuario no hay butaca en su sitio (solo sus reposabrazos)
			seat(m, x, z, fy, !(i == 0 && j == 0));
		}
		// reposabrazos del extremo izquierdo
		float xl = -0.6f * floorf(seat_span / 0.6f) - 0.6f;
		box(m, xl + 0.27f, fy + 0.62f, z - 0.24f, xl + 0.33f, fy + 0.67f, z + 0.20f, M_PLASTIC);
		box(m, xl + 0.28f, fy, z + 0.02f, xl + 0.32f, fy + 0.62f, z + 0.14f, M_PLASTIC);
		// luces de escalón en el borde de cada grada, en los pasillos
		if(i > 0 || n_front_rows > 1)
			for(int s = -1; s <= 1; s += 2)
			{
				float x = s * (wall_x - 0.65f);
				box(m, x - 0.06f, fy - 0.06f, z0 - 0.015f, x + 0.06f, fy - 0.03f, z0 + 0.01f, M_STEP);
			}
	}

	// Paneles acústicos y apliques en las paredes laterales
	const float panel_y0 = fmaxf(eye_floor + 0.6f, floor_y + 1.0f), panel_y1 = ceil_y - 0.5f;
	int sc_n = 0;
	for(int s = -1; s <= 1; s += 2)
	{
		float xw = s * wall_x, xin = xw - s * 0.06f;
		for(float z = z_front + 0.8f; z + 1.0f < z_back - 0.3f; z += 1.4f)
			box(m, fminf(xw, xin), panel_y0, z, fmaxf(xw, xin), panel_y1, z + 1.1f, M_PANEL);
		for(int k = 0; k < 2; k++)
		{
			float z = k == 0 ? -D * 0.45f : 1.6f;
			float y = eye_floor + 2.1f;
			float xs = xw - s * 0.1f;
			box(m, fminf(xw, xs), y - 0.14f, z - 0.05f, fmaxf(xw, xs), y + 0.14f, z + 0.05f, M_SCONCE);
			if(sc_n < 4)
			{
				r->sconce[sc_n][0] = xw - s * 0.35f; r->sconce[sc_n][1] = y; r->sconce[sc_n][2] = z;
				sc_n++;
			}
		}
	}
	LOGI("sala: %d triángulos, %d filas, suelo %.2f, techo %.2f, paredes ±%.2f", m->n / 21, n_rows, floor_y, ceil_y, wall_x);
}

// ---------------------------------------------------------------- sombreador
static const char *VS =
	"#version 300 es\n"
	"layout(location=0) in vec3 aPos; layout(location=1) in vec3 aNrm; layout(location=2) in float aMat;\n"
	"uniform mat4 uVP;\n"
	"out vec3 vPos; out vec3 vNrm; flat out int vMat;\n"
	"void main(){ vPos = aPos; vNrm = aNrm; vMat = int(aMat + 0.5); gl_Position = uVP * vec4(aPos, 1.0); }\n";

static const char *FS =
	"#version 300 es\n"
	"precision highp float;\n"
	"in vec3 vPos; in vec3 vNrm; flat in int vMat; out vec4 o;\n"
	"uniform vec3 uCam;\n"
	"uniform vec3 uSPos[6]; uniform vec3 uSNrm[6]; uniform vec3 uSCol[6]; uniform float uSArea;\n"
	"uniform vec3 uPPos[4]; uniform vec3 uPCol;\n"
	"uniform vec4 uScreen;\n"   // medio ángulo, radio, media altura, z del eje del cilindro
	"uniform vec3 uAvg; uniform int uSrgb;\n"
	// pared, suelo, butaca, plástico, techo, máscara, escalón, aplique, escenario, panel, marco
	"const vec3 ALB[11] = vec3[11](vec3(0.045,0.036,0.040), vec3(0.055,0.022,0.028), vec3(0.32,0.028,0.045), vec3(0.020,0.020,0.024),\n"
	"  vec3(0.014,0.014,0.017), vec3(0.004,0.004,0.005), vec3(0.0), vec3(0.0), vec3(0.09,0.050,0.030), vec3(0.075,0.040,0.048), vec3(0.03,0.03,0.035));\n"
	"const float SPEC[11] = float[11](0.0, 0.02, 0.0, 0.25, 0.0, 0.0, 0.0, 0.0, 0.7, 0.0, 0.5);\n"
	"const vec3 EMI[11] = vec3[11](vec3(0.0), vec3(0.0), vec3(0.0), vec3(0.0), vec3(0.0), vec3(0.0),\n"
	"  vec3(1.6,0.75,0.18), vec3(2.4,1.5,0.8), vec3(0.0), vec3(0.0), vec3(0.0));\n"
	"void main(){\n"
	"  vec3 n = normalize(vNrm); vec3 V = normalize(uCam - vPos);\n"
	"  vec3 c = EMI[vMat]; vec3 diff = vec3(0.0); vec3 spec = vec3(0.0);\n"
	"  for(int i = 0; i < 6; i++){\n"
	"    vec3 d = uSPos[i] - vPos; float d2 = max(dot(d, d), 0.3); vec3 L = d * inversesqrt(d2);\n"
	"    float ce = max(dot(uSNrm[i], -L), 0.0);\n"
	"    vec3 I = uSCol[i] * uSArea * ce / d2;\n"
	"    diff += I * max(dot(n, L), 0.0);\n"
	"    spec += I * pow(max(dot(n, normalize(L + V)), 0.0), 90.0);\n"
	"  }\n"
	"  for(int i = 0; i < 4; i++){ vec3 d = uPPos[i] - vPos; float d2 = max(dot(d, d), 0.05); diff += uPCol * max(dot(n, d * inversesqrt(d2)), 0.0) / d2; }\n"
	"  diff += uAvg * 0.04 + vec3(0.003);\n"   // luz rebotada
	"  c += ALB[vMat] * diff + SPEC[vMat] * spec * 0.12;\n"
	"  if(vMat == 2) c += ALB[vMat] * pow(1.0 - max(dot(n, V), 0.0), 3.0) * (uAvg * 0.5 + 0.02);\n"   // terciopelo
	"  if(vMat == 5){\n"   // halo alrededor de la pantalla
	"    float phi = atan(vPos.x, uScreen.w - vPos.z);\n"
	"    float dx = max(abs(phi) - uScreen.x, 0.0) * uScreen.y; float dy = max(abs(vPos.y) - uScreen.z, 0.0);\n"
	"    c += uAvg * 0.25 * exp(-length(vec2(dx, dy)) * 4.0);\n"
	"  }\n"
	"  c = vec3(1.0) - exp(-c * 1.5);\n"
	"  if(uSrgb == 0) c = pow(c, vec3(1.0 / 2.2));\n"
	"  o = vec4(c, 1.0);\n"
	"}\n";

static GLuint compile(GLenum type, const char *src)
{
	GLuint s = glCreateShader(type);
	glShaderSource(s, 1, &src, NULL);
	glCompileShader(s);
	GLint ok = 0;
	glGetShaderiv(s, GL_COMPILE_STATUS, &ok);
	if(!ok)
	{
		char log[1024];
		glGetShaderInfoLog(s, sizeof(log), NULL, log);
		LOGE("sombreador: %s", log);
		glDeleteShader(s);
		return 0;
	}
	return s;
}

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
		if(!ok(xrCreateSwapchain(session, &ci, &r->sc[e]), "swapchain de la sala"))
			goto fail;
		XrSwapchainImageOpenGLESKHR imgs[MAX_IMAGES];
		for(int i = 0; i < MAX_IMAGES; i++) { memset(&imgs[i], 0, sizeof(imgs[i])); imgs[i].type = XR_TYPE_SWAPCHAIN_IMAGE_OPENGL_ES_KHR; }
		if(!ok(xrEnumerateSwapchainImages(r->sc[e], MAX_IMAGES, &r->n_img[e], (XrSwapchainImageBaseHeader *)imgs), "imágenes de la sala"))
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
			if(glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE) { LOGE("FBO de la sala incompleto"); goto fail; }
		}
	}
	glBindFramebuffer(GL_FRAMEBUFFER, 0);

	GLuint vs = compile(GL_VERTEX_SHADER, VS), fs = compile(GL_FRAGMENT_SHADER, FS);
	if(!vs || !fs) goto fail;
	r->prog = glCreateProgram();
	glAttachShader(r->prog, vs);
	glAttachShader(r->prog, fs);
	glLinkProgram(r->prog);
	glDeleteShader(vs);
	glDeleteShader(fs);
	GLint linked = 0;
	glGetProgramiv(r->prog, GL_LINK_STATUS, &linked);
	if(!linked) { LOGE("no se pudo enlazar el sombreador de la sala"); goto fail; }
	r->u_vp = glGetUniformLocation(r->prog, "uVP");
	r->u_cam = glGetUniformLocation(r->prog, "uCam");
	r->u_spos = glGetUniformLocation(r->prog, "uSPos");
	r->u_snrm = glGetUniformLocation(r->prog, "uSNrm");
	r->u_scol = glGetUniformLocation(r->prog, "uSCol");
	r->u_sarea = glGetUniformLocation(r->prog, "uSArea");
	r->u_ppos = glGetUniformLocation(r->prog, "uPPos");
	r->u_pcol = glGetUniformLocation(r->prog, "uPCol");
	r->u_screen = glGetUniformLocation(r->prog, "uScreen");
	r->u_avg = glGetUniformLocation(r->prog, "uAvg");
	r->u_srgb = glGetUniformLocation(r->prog, "uSrgb");

	glGenVertexArrays(1, &r->vao);
	glGenBuffers(1, &r->vbo);
	glBindVertexArray(r->vao);
	glBindBuffer(GL_ARRAY_BUFFER, r->vbo);
	glEnableVertexAttribArray(0);
	glEnableVertexAttribArray(1);
	glEnableVertexAttribArray(2);
	glVertexAttribPointer(0, 3, GL_FLOAT, GL_FALSE, 7 * sizeof(float), (void *)0);
	glVertexAttribPointer(1, 3, GL_FLOAT, GL_FALSE, 7 * sizeof(float), (void *)(3 * sizeof(float)));
	glVertexAttribPointer(2, 1, GL_FLOAT, GL_FALSE, 7 * sizeof(float), (void *)(6 * sizeof(float)));
	glBindVertexArray(0);

	LOGI("sala 3D lista: %dx%d por ojo, %s, MSAA %s", r->w, r->h, r->srgb ? "sRGB" : "RGBA8", msaa ? "4x" : "no");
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
	if(r->prog) glDeleteProgram(r->prog);
	if(r->vbo) glDeleteBuffers(1, &r->vbo);
	if(r->vao) glDeleteVertexArrays(1, &r->vao);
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
	// rotación R (columna mayor) y su traspuesta para la inversa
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

static void mat_mul(float *o, const float *a, const float *b)
{
	for(int c = 0; c < 4; c++)
		for(int rr = 0; rr < 4; rr++)
		{
			float s = 0;
			for(int k = 0; k < 4; k++) s += a[k * 4 + rr] * b[c * 4 + k];
			o[c * 4 + rr] = s;
		}
}

static float to_linear(float v) { v = v < 0 ? 0 : (v > 1 ? 1 : v); return powf(v, 2.2f); }

// ---------------------------------------------------------------- dibujo
int room_render(CinemaRoom *r, XrSpace space, XrTime time, const float light[9], float width, float radius, float cz, float height,
	Scene *scene, const char *capture_path, XrCompositionLayerProjection *layer)
{
	// Entorno: se sube a la GPU poco a poco; mientras, la capa sale negra
	const int scene_ready = scene && scene_prepare(scene) == 1;
	float scene_light[9];
	for(int i = 0; i < 9; i++) scene_light[i] = to_linear(light[i]);
	if(!scene && (fabsf(width - r->built_w) > 0.001f || fabsf(radius - r->built_r) > 0.001f || fabsf(cz - r->built_cz) > 0.001f
		|| fabsf(height - r->built_h) > 0.001f))
	{
		Mesh m = { 0 };
		build(r, &m, width, radius, cz, height);
		glBindBuffer(GL_ARRAY_BUFFER, r->vbo);
		glBufferData(GL_ARRAY_BUFFER, (GLsizeiptr)(m.n * sizeof(float)), m.v, GL_STATIC_DRAW);
		r->n_verts = m.n / 7;
		free(m.v);
		r->built_w = width; r->built_r = radius; r->built_cz = cz; r->built_h = height;
	}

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

	// La pantalla como fuente de luz: 3 columnas x 2 alturas, cada una con el color de su tercio de la imagen
	const float GAIN = 5.0f;
	float spos[18], snrm[18], scol[18], avg[3] = { 0, 0, 0 };
	const float half = width / radius / 2.0f;
	for(int col = 0; col < 3; col++)
		for(int row = 0; row < 2; row++)
		{
			int i = col * 2 + row;
			float a = (col - 1) * half * 2.0f / 3.0f;
			spos[i * 3] = radius * sinf(a);
			spos[i * 3 + 1] = (row ? 0.25f : -0.25f) * height;
			spos[i * 3 + 2] = cz - radius * cosf(a);
			snrm[i * 3] = -sinf(a);
			snrm[i * 3 + 1] = 0.0f;
			snrm[i * 3 + 2] = cosf(a);
			for(int k = 0; k < 3; k++)
			{
				scol[i * 3 + k] = to_linear(light[col * 3 + k]) * GAIN;
				avg[k] += scol[i * 3 + k] / 6.0f;
			}
		}
	float ppos[12];
	for(int i = 0; i < 4; i++)
		for(int k = 0; k < 3; k++) ppos[i * 3 + k] = r->sconce[i][k];

	glUseProgram(r->prog);
	glBindVertexArray(r->vao);
	glUniform3fv(r->u_spos, 6, spos);
	glUniform3fv(r->u_snrm, 6, snrm);
	glUniform3fv(r->u_scol, 6, scol);
	glUniform1f(r->u_sarea, width * height / 6.0f);
	glUniform3fv(r->u_ppos, 4, ppos);
	glUniform3f(r->u_pcol, 0.09f, 0.055f, 0.025f);
	glUniform4f(r->u_screen, half, radius, height / 2.0f, cz);
	glUniform3fv(r->u_avg, 1, avg);
	glUniform1i(r->u_srgb, r->srgb);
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
		float proj[16], view[16], vp[16];
		mat_proj(proj, views[e].fov, 0.05f, scene ? 8000.0f : 100.0f);   // Riverbed tiene montañas a 3,7 km
		mat_view(view, views[e].pose);
		mat_mul(vp, proj, view);
		if(scene)
		{
			if(scene_ready) scene_draw(scene, proj, view, scene_light, r->srgb);
		}
		else
		{
			glUseProgram(r->prog);
			glBindVertexArray(r->vao);
			glUniformMatrix4fv(r->u_vp, 1, GL_FALSE, vp);
			glUniform3f(r->u_cam, views[e].pose.position.x, views[e].pose.position.y, views[e].pose.position.z);
			glDrawArrays(GL_TRIANGLES, 0, r->n_verts);
		}

		if(e == 0 && capture_path)
		{
			unsigned char *px = malloc((size_t)r->w * r->h * 4);
			glReadPixels(0, 0, r->w, r->h, GL_RGBA, GL_UNSIGNED_BYTE, px);
			FILE *f = fopen(capture_path, "wb");
			if(f) { fprintf(f, "%d %d\n", r->w, r->h); fwrite(px, 4, (size_t)r->w * r->h, f); fclose(f); LOGI("captura de la sala: %s", capture_path); }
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
	glBindVertexArray(0);

	memset(layer, 0, sizeof(*layer));
	layer->type = XR_TYPE_COMPOSITION_LAYER_PROJECTION;
	layer->space = space;
	layer->viewCount = 2;
	layer->views = r->views;
	return 1;
}
