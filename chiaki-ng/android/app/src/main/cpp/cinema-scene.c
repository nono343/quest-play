// Quest Play – entornos 3D para el modo cine.
//
// Un paquete .qpenv (scripts/quest-environments.py) trae la sala ya colocada en el espacio LOCAL (el espectador en
// el origen, a la altura de los ojos, mirando a -Z) y sus texturas en ASTC 4x4, que la GPU de las Quest lee sin
// descomprimir. El archivo se lee en otro hilo y las texturas se suben de una en una, un fotograma cada una, para
// no parar la imagen. Las texturas de «luz de pantalla» (la luz que la pantalla echa sobre la sala, horneada aparte)
// se tiñen con el color de la imagen del juego, como la sala de cine generada de cinema-room.c.

#include "cinema-scene.h"

#include <android/log.h>
#include <math.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define TAG "QuestPlayScene"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

#define GL_COMPRESSED_RGBA_ASTC_4x4 0x93B0
#define GL_COMPRESSED_SRGB8_ALPHA8_ASTC_4x4 0x93D0
#define GL_TEXTURE_MAX_ANISOTROPY 0x84FE

enum { KIND_ROOM = 0, KIND_SKY = 1 };
enum { MODE_OPAQUE = 0, MODE_CUTOUT = 1, MODE_BLEND = 2, MODE_ADD = 3, MODE_SCREEN = 4 };

#define MAX_TEXTURES 64
#define MAX_DRAWS 64

typedef struct
{
	int tex0, tex1, mode;
	uint32_t nv, ni;
	float *verts;          // x y z u v (se libera al subirlo)
	uint32_t *idx;
	GLuint vao, vbo, ibo;
} Draw;

typedef struct
{
	uint32_t w, h, faces, levels, srgb;
	uint64_t size;
	uint8_t *data;         // bloques ASTC (se libera al subirlo)
	GLuint id;
} Tex;

struct Scene
{
	FILE *f;
	int kind;
	SceneScreen screen;
	uint32_t n_tex, n_draws;
	Tex tex[MAX_TEXTURES];
	Draw draws[MAX_DRAWS];

	pthread_t thread;
	int thread_started;
	atomic_int loaded;     // 0 leyendo, 1 leído, -1 error
	atomic_int cancel;     // scene_destroy pide dejar de leer
	int meshes_ready;
	uint32_t textures_ready;

	GLuint prog, sky_prog, sky_vao, sky_vbo;
	GLint u_vp, u_tex0, u_tex1, u_mode, u_light, u_has_light, u_srgb;
	GLint s_vp, s_cube, s_srgb;
};

// ---------------------------------------------------------------- lectura
static int read_all(FILE *f, void *p, size_t n) { return fread(p, 1, n, f) == n; }

/** Lee por trozos de 8 MB para poder dejarlo a medias si se elige otro entorno. */
static int read_big(Scene *s, void *p, size_t n)
{
	uint8_t *q = p;
	while(n)
	{
		if(atomic_load(&s->cancel)) return 0;
		size_t k = n < (8u << 20) ? n : (8u << 20);
		if(!read_all(s->f, q, k)) return 0;
		q += k; n -= k;
	}
	return 1;
}

static void *load_thread(void *user)
{
	Scene *s = user;
	int ok = 1;
	for(uint32_t i = 0; ok && i < s->n_draws; i++)
	{
		Draw *d = &s->draws[i];
		int32_t hdr[5];
		ok = read_all(s->f, hdr, sizeof(hdr));
		if(!ok) break;
		d->tex0 = hdr[0]; d->tex1 = hdr[1]; d->mode = hdr[2]; d->nv = (uint32_t)hdr[3]; d->ni = (uint32_t)hdr[4];
		d->verts = malloc((size_t)d->nv * 5 * sizeof(float));
		d->idx = malloc((size_t)d->ni * sizeof(uint32_t));
		ok = d->verts && d->idx && read_all(s->f, d->verts, (size_t)d->nv * 5 * sizeof(float))
			&& read_all(s->f, d->idx, (size_t)d->ni * sizeof(uint32_t));
		if(ok && (d->tex0 >= (int)s->n_tex || d->tex1 >= (int)s->n_tex)) ok = 0;
	}
	for(uint32_t i = 0; ok && i < s->n_tex; i++)
	{
		Tex *t = &s->tex[i];
		uint32_t hdr[5];
		ok = read_all(s->f, hdr, sizeof(hdr)) && read_all(s->f, &t->size, sizeof(t->size));
		if(!ok) break;
		t->w = hdr[0]; t->h = hdr[1]; t->faces = hdr[2]; t->levels = hdr[3]; t->srgb = hdr[4];
		if((t->faces != 1 && t->faces != 6) || t->levels < 1 || t->levels > 16 || t->size > (512u << 20)) { ok = 0; break; }
		t->data = malloc((size_t)t->size);
		ok = t->data && read_big(s, t->data, (size_t)t->size);
	}
	fclose(s->f);
	s->f = NULL;
	if(!ok && !atomic_load(&s->cancel)) LOGE("paquete dañado o incompleto");
	atomic_store(&s->loaded, ok ? 1 : -1);
	return NULL;
}

Scene *scene_open(const char *path)
{
	FILE *f = fopen(path, "rb");
	if(!f) { LOGE("no se puede abrir %s", path); return NULL; }
	setvbuf(f, NULL, _IOFBF, 1 << 20);   // antes de leer nada: después es indefinido
	struct __attribute__((packed)) { char magic[4]; uint32_t version, kind, screen; float w, h, y, dist, radius; uint32_t n_tex, n_draws; } hdr;
	if(!read_all(f, &hdr, sizeof(hdr)) || memcmp(hdr.magic, "QPE1", 4) || hdr.version != 1
		|| hdr.n_tex > MAX_TEXTURES || hdr.n_draws > MAX_DRAWS)
	{
		LOGE("%s no es un paquete de entorno válido", path);
		fclose(f);
		return NULL;
	}
	Scene *s = calloc(1, sizeof(Scene));
	s->f = f;
	s->kind = (int)hdr.kind;
	s->screen.kind = (int)hdr.screen;
	s->screen.width = hdr.w;
	s->screen.height = hdr.h;
	s->screen.center_y = hdr.y;
	s->screen.distance = hdr.dist;
	s->screen.radius = hdr.radius;
	s->n_tex = hdr.n_tex;
	s->n_draws = hdr.n_draws;
	if(pthread_create(&s->thread, NULL, load_thread, s) != 0) { fclose(f); free(s); return NULL; }
	s->thread_started = 1;
	LOGI("cargando %s: %u mallas, %u texturas, pantalla tipo %d (%.2f x %.2f m a %.2f m)", path, s->n_draws, s->n_tex,
		s->screen.kind, s->screen.width, s->screen.height, s->screen.distance);
	return s;
}

const SceneScreen *scene_screen(const Scene *s) { return &s->screen; }

// ---------------------------------------------------------------- sombreadores
static const char *VS =
	"#version 300 es\n"
	"layout(location=0) in vec3 aPos; layout(location=1) in vec2 aUV;\n"
	"uniform mat4 uVP; out vec3 vPos; out vec2 vUV;\n"
	"void main(){ vPos = aPos; vUV = aUV; gl_Position = uVP * vec4(aPos, 1.0); }\n";

static const char *FS =
	"#version 300 es\n"
	"precision mediump float;\n"
	"in vec3 vPos; in vec2 vUV; out vec4 o;\n"
	"uniform sampler2D uTex0; uniform sampler2D uTex1; uniform int uMode; uniform int uHasLight; uniform int uSrgb;\n"
	"uniform vec3 uLight[3];\n"   // color de la imagen (lineal): izquierda, centro, derecha
	"void main(){\n"
	// la luz de cada tercio de la pantalla llega sobre todo a su lado de la sala
	"  float t = clamp(vPos.x / max(-vPos.z, 1.5), -1.0, 1.0);\n"
	"  vec3 L = t < 0.0 ? mix(uLight[1], uLight[0], -t) : mix(uLight[1], uLight[2], t);\n"
	"  vec3 c; float a = 1.0;\n"
	"  if(uMode == 4) c = L * 0.5;\n"   // pantallas de la sala: brillan con el color del juego
	"  else {\n"
	"    vec4 b = texture(uTex0, vUV); c = b.rgb; a = b.a;\n"
	"    if(uHasLight == 1) c += texture(uTex1, vUV).rgb * L * 1.6;\n"
	"    if(uMode == 1 && a < 0.5) discard;\n"
	"  }\n"
	"  if(uSrgb == 0) c = pow(c, vec3(1.0 / 2.2));\n"
	"  o = vec4(c, a);\n"
	"}\n";

static const char *SKY_VS =
	"#version 300 es\n"
	"layout(location=0) in vec3 aPos; uniform mat4 uVP; out vec3 vDir;\n"
	"void main(){ vDir = aPos; gl_Position = (uVP * vec4(aPos, 1.0)).xyww; }\n";

static const char *SKY_FS =
	"#version 300 es\n"
	"precision mediump float;\n"
	"in vec3 vDir; out vec4 o; uniform samplerCube uCube; uniform int uSrgb;\n"
	"void main(){ vec3 c = texture(uCube, vDir).rgb; if(uSrgb == 0) c = pow(c, vec3(1.0 / 2.2)); o = vec4(c, 1.0); }\n";

static GLuint program(const char *vs_src, const char *fs_src)
{
	GLuint sh[2] = { glCreateShader(GL_VERTEX_SHADER), glCreateShader(GL_FRAGMENT_SHADER) };
	const char *src[2] = { vs_src, fs_src };
	for(int i = 0; i < 2; i++)
	{
		glShaderSource(sh[i], 1, &src[i], NULL);
		glCompileShader(sh[i]);
		GLint ok = 0;
		glGetShaderiv(sh[i], GL_COMPILE_STATUS, &ok);
		if(!ok)
		{
			char log[1024];
			glGetShaderInfoLog(sh[i], sizeof(log), NULL, log);
			LOGE("sombreador: %s", log);
			glDeleteShader(sh[0]); glDeleteShader(sh[1]);
			return 0;
		}
	}
	GLuint p = glCreateProgram();
	glAttachShader(p, sh[0]);
	glAttachShader(p, sh[1]);
	glLinkProgram(p);
	glDeleteShader(sh[0]);
	glDeleteShader(sh[1]);
	GLint linked = 0;
	glGetProgramiv(p, GL_LINK_STATUS, &linked);
	if(!linked) { LOGE("no se pudo enlazar el sombreador del entorno"); glDeleteProgram(p); return 0; }
	return p;
}

// ---------------------------------------------------------------- subida a la GPU
static int upload_meshes(Scene *s)
{
	if(s->kind == KIND_SKY)
	{
		s->sky_prog = program(SKY_VS, SKY_FS);
		if(!s->sky_prog) return 0;
		s->s_vp = glGetUniformLocation(s->sky_prog, "uVP");
		s->s_cube = glGetUniformLocation(s->sky_prog, "uCube");
		s->s_srgb = glGetUniformLocation(s->sky_prog, "uSrgb");
		// cubo alrededor del ojo (36 vértices)
		static const float F[6][4][3] = {
			{ { 1, -1, -1 }, { 1, -1, 1 }, { 1, 1, 1 }, { 1, 1, -1 } }, { { -1, -1, 1 }, { -1, -1, -1 }, { -1, 1, -1 }, { -1, 1, 1 } },
			{ { -1, 1, -1 }, { 1, 1, -1 }, { 1, 1, 1 }, { -1, 1, 1 } }, { { -1, -1, 1 }, { 1, -1, 1 }, { 1, -1, -1 }, { -1, -1, -1 } },
			{ { -1, -1, 1 }, { -1, 1, 1 }, { 1, 1, 1 }, { 1, -1, 1 } }, { { 1, -1, -1 }, { 1, 1, -1 }, { -1, 1, -1 }, { -1, -1, -1 } } };
		float v[36 * 3];
		int n = 0;
		static const int Q[6] = { 0, 1, 2, 0, 2, 3 };
		for(int f = 0; f < 6; f++)
			for(int k = 0; k < 6; k++)
				for(int c = 0; c < 3; c++) v[n++] = F[f][Q[k]][c];
		glGenVertexArrays(1, &s->sky_vao);
		glGenBuffers(1, &s->sky_vbo);
		glBindVertexArray(s->sky_vao);
		glBindBuffer(GL_ARRAY_BUFFER, s->sky_vbo);
		glBufferData(GL_ARRAY_BUFFER, sizeof(v), v, GL_STATIC_DRAW);
		glEnableVertexAttribArray(0);
		glVertexAttribPointer(0, 3, GL_FLOAT, GL_FALSE, 3 * sizeof(float), (void *)0);
		glBindVertexArray(0);
		return 1;
	}
	s->prog = program(VS, FS);
	if(!s->prog) return 0;
	s->u_vp = glGetUniformLocation(s->prog, "uVP");
	s->u_tex0 = glGetUniformLocation(s->prog, "uTex0");
	s->u_tex1 = glGetUniformLocation(s->prog, "uTex1");
	s->u_mode = glGetUniformLocation(s->prog, "uMode");
	s->u_has_light = glGetUniformLocation(s->prog, "uHasLight");
	s->u_light = glGetUniformLocation(s->prog, "uLight");
	s->u_srgb = glGetUniformLocation(s->prog, "uSrgb");
	for(uint32_t i = 0; i < s->n_draws; i++)
	{
		Draw *d = &s->draws[i];
		glGenVertexArrays(1, &d->vao);
		glGenBuffers(1, &d->vbo);
		glGenBuffers(1, &d->ibo);
		glBindVertexArray(d->vao);
		glBindBuffer(GL_ARRAY_BUFFER, d->vbo);
		glBufferData(GL_ARRAY_BUFFER, (GLsizeiptr)d->nv * 5 * sizeof(float), d->verts, GL_STATIC_DRAW);
		glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, d->ibo);
		glBufferData(GL_ELEMENT_ARRAY_BUFFER, (GLsizeiptr)d->ni * sizeof(uint32_t), d->idx, GL_STATIC_DRAW);
		glEnableVertexAttribArray(0);
		glEnableVertexAttribArray(1);
		glVertexAttribPointer(0, 3, GL_FLOAT, GL_FALSE, 5 * sizeof(float), (void *)0);
		glVertexAttribPointer(1, 2, GL_FLOAT, GL_FALSE, 5 * sizeof(float), (void *)(3 * sizeof(float)));
		glBindVertexArray(0);
		free(d->verts); d->verts = NULL;
		free(d->idx); d->idx = NULL;
	}
	glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, 0);
	return 1;
}

static int upload_texture(Tex *t)
{
	const GLenum target = t->faces == 6 ? GL_TEXTURE_CUBE_MAP : GL_TEXTURE_2D;
	const GLenum fmt = t->srgb ? GL_COMPRESSED_SRGB8_ALPHA8_ASTC_4x4 : GL_COMPRESSED_RGBA_ASTC_4x4;
	glGenTextures(1, &t->id);
	glBindTexture(target, t->id);
	while(glGetError() != GL_NO_ERROR) {}
	uint64_t off = 0;
	for(uint32_t f = 0; f < t->faces; f++)
		for(uint32_t l = 0; l < t->levels; l++)
		{
			uint32_t w = t->w >> l, h = t->h >> l;
			if(!w) w = 1;
			if(!h) h = 1;
			uint64_t n = (uint64_t)((w + 3) / 4) * ((h + 3) / 4) * 16;
			if(off + n > t->size) { LOGE("textura corta"); return 0; }
			glCompressedTexImage2D(t->faces == 6 ? GL_TEXTURE_CUBE_MAP_POSITIVE_X + f : GL_TEXTURE_2D, (GLint)l, fmt,
				(GLsizei)w, (GLsizei)h, 0, (GLsizei)n, t->data + off);
			off += n;
		}
	GLenum err = glGetError();
	free(t->data);
	t->data = NULL;
	if(err != GL_NO_ERROR) { LOGE("la GPU no acepta la textura ASTC %ux%u (error 0x%x)", t->w, t->h, err); return 0; }
	glTexParameteri(target, GL_TEXTURE_MAX_LEVEL, (GLint)t->levels - 1);
	glTexParameteri(target, GL_TEXTURE_MIN_FILTER, t->levels > 1 ? GL_LINEAR_MIPMAP_LINEAR : GL_LINEAR);
	glTexParameteri(target, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
	glTexParameteri(target, GL_TEXTURE_WRAP_S, t->faces == 6 ? GL_CLAMP_TO_EDGE : GL_REPEAT);
	glTexParameteri(target, GL_TEXTURE_WRAP_T, t->faces == 6 ? GL_CLAMP_TO_EDGE : GL_REPEAT);
	if(t->faces == 1)
	{
		glTexParameterf(target, GL_TEXTURE_MAX_ANISOTROPY, 4.0f);   // si no lo admite, se ignora
		while(glGetError() != GL_NO_ERROR) {}
	}
	glBindTexture(target, 0);
	return 1;
}

int scene_prepare(Scene *s)
{
	if(!s) return -1;
	int state = atomic_load(&s->loaded);
	if(state < 0) return -1;
	if(state == 0) return 0;
	if(!s->meshes_ready)
	{
		if(!upload_meshes(s)) { atomic_store(&s->loaded, -1); return -1; }
		s->meshes_ready = 1;
		return 0;
	}
	if(s->textures_ready < s->n_tex)
	{
		if(!upload_texture(&s->tex[s->textures_ready])) { atomic_store(&s->loaded, -1); return -1; }
		if(++s->textures_ready == s->n_tex) LOGI("entorno listo");
		return 0;
	}
	return 1;
}

// ---------------------------------------------------------------- dibujo
static void mat_mul(float *o, const float *a, const float *b)
{
	for(int c = 0; c < 4; c++)
		for(int r = 0; r < 4; r++)
		{
			float v = 0;
			for(int k = 0; k < 4; k++) v += a[k * 4 + r] * b[c * 4 + k];
			o[c * 4 + r] = v;
		}
}

void scene_draw(Scene *s, const float proj[16], const float view[16], const float light[9], int srgb)
{
	float vp[16];
	if(s->kind == KIND_SKY)
	{
		float rot[16];
		memcpy(rot, view, sizeof(rot));
		rot[12] = rot[13] = rot[14] = 0.0f;   // el cielo está en el infinito: solo cuenta el giro de la cabeza
		mat_mul(vp, proj, rot);
		glUseProgram(s->sky_prog);
		glUniformMatrix4fv(s->s_vp, 1, GL_FALSE, vp);
		glUniform1i(s->s_cube, 0);
		glUniform1i(s->s_srgb, srgb);
		glActiveTexture(GL_TEXTURE0);
		glBindTexture(GL_TEXTURE_CUBE_MAP, s->tex[0].id);
		glDisable(GL_BLEND);
		glDepthMask(GL_FALSE);
		glBindVertexArray(s->sky_vao);
		glDrawArrays(GL_TRIANGLES, 0, 36);
		glDepthMask(GL_TRUE);
		glBindTexture(GL_TEXTURE_CUBE_MAP, 0);
		glBindVertexArray(0);
		return;
	}
	mat_mul(vp, proj, view);
	glUseProgram(s->prog);
	glUniformMatrix4fv(s->u_vp, 1, GL_FALSE, vp);
	glUniform1i(s->u_tex0, 0);
	glUniform1i(s->u_tex1, 1);
	glUniform3fv(s->u_light, 3, light);
	glUniform1i(s->u_srgb, srgb);
	for(uint32_t i = 0; i < s->n_draws; i++)
	{
		const Draw *d = &s->draws[i];
		switch(d->mode)
		{
			case MODE_BLEND: glEnable(GL_BLEND); glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA); glDepthMask(GL_FALSE); break;
			case MODE_ADD: glEnable(GL_BLEND); glBlendFunc(GL_SRC_ALPHA, GL_ONE); glDepthMask(GL_FALSE); break;
			default: glDisable(GL_BLEND); glDepthMask(GL_TRUE); break;
		}
		glUniform1i(s->u_mode, d->mode);
		glUniform1i(s->u_has_light, d->tex1 >= 0);
		glActiveTexture(GL_TEXTURE0);
		glBindTexture(GL_TEXTURE_2D, d->tex0 >= 0 ? s->tex[d->tex0].id : 0);
		glActiveTexture(GL_TEXTURE1);
		glBindTexture(GL_TEXTURE_2D, d->tex1 >= 0 ? s->tex[d->tex1].id : 0);
		glBindVertexArray(d->vao);
		glDrawElements(GL_TRIANGLES, (GLsizei)d->ni, GL_UNSIGNED_INT, (void *)0);
	}
	glBindVertexArray(0);
	glActiveTexture(GL_TEXTURE1);
	glBindTexture(GL_TEXTURE_2D, 0);
	glActiveTexture(GL_TEXTURE0);
	glBindTexture(GL_TEXTURE_2D, 0);
	glDisable(GL_BLEND);
	glDepthMask(GL_TRUE);
}

void scene_destroy(Scene *s)
{
	if(!s) return;
	atomic_store(&s->cancel, 1);
	if(s->thread_started) pthread_join(s->thread, NULL);
	for(uint32_t i = 0; i < s->n_draws; i++)
	{
		Draw *d = &s->draws[i];
		if(d->vao) glDeleteVertexArrays(1, &d->vao);
		if(d->vbo) glDeleteBuffers(1, &d->vbo);
		if(d->ibo) glDeleteBuffers(1, &d->ibo);
		free(d->verts);
		free(d->idx);
	}
	for(uint32_t i = 0; i < s->n_tex; i++)
	{
		if(s->tex[i].id) glDeleteTextures(1, &s->tex[i].id);
		free(s->tex[i].data);
	}
	if(s->prog) glDeleteProgram(s->prog);
	if(s->sky_prog) glDeleteProgram(s->sky_prog);
	if(s->sky_vao) glDeleteVertexArrays(1, &s->sky_vao);
	if(s->sky_vbo) glDeleteBuffers(1, &s->sky_vbo);
	free(s);
}
