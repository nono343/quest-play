// Quest Play – «Fluidez 60 fps (experimental)»: interpolación de fotogramas en la GPU de las Quest.
//
// El decodificador escribe en una SurfaceTexture nuestra. Por cada fotograma:
//   1. Se copia a una textura y se reduce a una pirámide de luminancia (1/4, 1/8, 1/16).
//   2. Se descartan los duplicados (la PS5 manda 60 fps aunque el juego vaya a 30).
//   3. Con dos fotogramas reales A y B, se calcula el flujo óptico A→B y B→A por búsqueda de
//      bloques jerárquica (gruesa → fina, con refinado a medio píxel) y se suaviza respetando bordes.
//   4. Se muestra el intermedio (A+B a t=0.5, con elección por consistencia para oclusiones) y,
//      medio periodo después, B. Coste: ~medio fotograma de origen de latencia (≈17 ms a 30 fps).
// Si el juego ya va a 60 fps, o se desactiva, los fotogramas pasan sin tocar.
package com.metallic.chiaki.session

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES30.*
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import kotlin.math.abs
import kotlin.math.max

class FrameInterpolator(
	output: Surface,
	@Volatile private var outW: Int,
	@Volatile private var outH: Int,
	videoWidth: Int,
	videoHeight: Int,
) {
	companion object {
		private const val TAG = "QuestPlayFG"
		// Diferencia máxima (0-255, luminancia a 1/16) por debajo de la cual un fotograma es repetición
		private const val DUP_MAX_DIFF = 10
		// Niveles de sombras: 0, +1, +2, +2,5, +3 (ganancia máxima de la exposición y realce suave)
		const val SHADOW_LEVELS = 5
		val SHADOW_LABEL = arrayOf("0", "+1", "+2", "+2,5", "+3")
		private val SHADOW_MAX_GAIN = floatArrayOf(1f, 1.5f, 2.0f, 2.3f, 2.6f)
		private val SHADOW_GAMMA = floatArrayOf(1f, 0.9f, 0.8f, 0.75f, 0.7f)
		private const val ADAPT_MID_W = 256; private const val ADAPT_MID_H = 144
		private const val ADAPT_W = 64; private const val ADAPT_H = 36

		private const val VS = """#version 300 es
out vec2 uv;
void main() {
	vec2 p = vec2(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2));
	uv = p;
	gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);
}"""

		// Copia del fotograma decodificado. Con HDR (PS5 en H.265 HDR) aquí se pasa a SDR, aún con la precisión
		// de 10 bits del decodificador: las Quest 3 no tienen pantalla HDR, así que el HDR sirve para tener
		// menos bandas en degradados y más detalle en luces y sombras, no para más brillo.
		//   PQ/HLG → nits → BT.2020 a BT.709 → curva con hombro suave para las luces → gamma de pantalla.
		// El blanco de referencia (gráficos, interfaz) queda en blanco SDR; lo más brillante se comprime sin quemarse.
		private const val FS_OES = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
uniform samplerExternalOES src;
uniform mat4 st;
uniform int hdr;            // 0 SDR · 1 HDR10 (PQ) · 2 HLG
uniform float refWhite;     // nits que se muestran como blanco SDR
in vec2 uv; out vec4 o;
vec3 pqToNits(vec3 e) {
	const float m1 = 0.1593017578125, m2 = 78.84375, c1 = 0.8359375, c2 = 18.8515625, c3 = 18.6875;
	vec3 p = pow(clamp(e, 0.0, 1.0), vec3(1.0 / m2));
	return pow(max(p - c1, 0.0) / (c2 - c3 * p), vec3(1.0 / m1)) * 10000.0;
}
vec3 hlgToNits(vec3 e) {
	const float a = 0.17883277, b = 0.28466892, c = 0.55991073;
	vec3 lo = e * e / 3.0, hi = (exp((e - c) / a) + b) / 12.0;
	vec3 s = mix(lo, hi, step(vec3(0.5), e));                       // luz de escena 0..1
	float y = dot(s, vec3(0.2627, 0.6780, 0.0593));
	return s * 1000.0 * pow(max(y, 1e-6), 0.2);                       // OOTF para una pantalla de 1000 nits
}
float shoulder(float x, float knee) {
	// lineal hasta el codo; después, curva racional que se acerca a 1 despacio (pendiente continua en el codo).
	// Con codo 0,6: blanco de referencia → 0,80 · 400 nits → 0,91 · 1000 → 0,97 · 4000 → 0,99
	if (x <= knee) return x;
	float k = 1.0 - knee, u = x - knee;
	return knee + k * u / (u + k);
}
void main() {
	vec3 c = texture(src, (st * vec4(uv, 0.0, 1.0)).xy).rgb;
	if (hdr != 0) {
		vec3 nits = hdr == 1 ? pqToNits(c) : hlgToNits(c);
		const mat3 toRec709 = mat3(1.6605, -0.1246, -0.0182,  -0.5876, 1.1329, -0.1006,  -0.0728, -0.0083, 1.1187);
		vec3 lin = max(toRec709 * (nits / refWhite), 0.0);           // 1,0 = blanco SDR
		float m = max(lin.r, max(lin.g, lin.b));
		if (m > 0.0) lin *= shoulder(m, 0.6) / m;                    // por el canal mayor: mantiene el tono
		c = pow(clamp(lin, 0.0, 1.0), vec3(1.0 / 2.2));
	}
	o = vec4(c, 1.0);
}"""

		// Filtro antibloques alineado con la rejilla de 8x8 del códec (1080 y 1920 son múltiplos de 8, así que la
		// rejilla cuadra aunque la imagen venga girada en vertical). En cada borde de bloque mira 4 píxeles a cada
		// lado: si los dos lados son lisos y el salto es pequeño, es un escalón de compresión y no un borde real →
		// se reparte en una rampa de 8 píxeles. Los bordes y la textura de verdad no pasan el filtro y no se tocan.
		// Se aplica a cada fotograma recién decodificado (antes de la fluidez: los generados también salen limpios).
		private const val FS_DEBLOCK = """#version 300 es
precision highp float;
uniform sampler2D src;
uniform float strength;   // 0,5 suave · 1 fuerte
uniform float expandRange;
in vec2 uv; out vec4 o;
vec3 px(ivec2 p) { return texelFetch(src, clamp(p, ivec2(0), textureSize(src, 0) - 1), 0).rgb; }
float mx(vec3 v) { return max(abs(v.r), max(abs(v.g), abs(v.b))); }
// Corrección de este píxel por el borde de bloque más cercano en la dirección «dir»
vec3 edge(ivec2 p, int pos, ivec2 dir, float tFlat, float tStep) {
	int r = pos & 7;                      // posición dentro del bloque
	int b = r < 4 ? pos - r : pos - r + 8;// primer píxel del bloque de después del borde más cercano
	if (b <= 0 || b >= (dir.x != 0 ? textureSize(src, 0).x : textureSize(src, 0).y)) return vec3(0.0);
	ivec2 base = p + dir * (b - pos);     // = primer píxel tras el borde
	vec3 p3 = px(base - dir * 4), p2 = px(base - dir * 3), p1 = px(base - dir * 2), p0 = px(base - dir);
	vec3 q0 = px(base), q1 = px(base + dir), q2 = px(base + dir * 2), q3 = px(base + dir * 3);
	// lisura a cada lado (mayor diferencia entre vecinos) y tamaño del salto
	float fl = max(max(mx(p3 - p2), mx(p2 - p1)), mx(p1 - p0));
	float fr = max(max(mx(q0 - q1), mx(q1 - q2)), mx(q2 - q3));
	vec3 d = q0 - p0;
	float s = mx(d);
	// lado liso, salto mayor que el ruido de dentro (si no, no hay bloque) y menor que un borde real
	float w = (1.0 - smoothstep(tFlat, 2.0 * tFlat, max(fl, fr)))
	        * smoothstep(0.6, 1.4, s / max(max(fl, fr), 1.0 / 512.0))
	        * (1.0 - smoothstep(tStep, 1.6 * tStep, s));
	if (w <= 0.0) return vec3(0.0);
	// rampa: el píxel junto al borde se mueve casi la mitad del salto; el de 4 píxeles más allá, casi nada
	float k = float(abs(pos - b) + (pos >= b ? 0 : -1)) + 0.5;   // distancia al borde (0,5 … 3,5)
	float ramp = 0.5 - k / 8.0;
	return d * ramp * (pos >= b ? -1.0 : 1.0) * w;
}
void main() {
	ivec2 p = ivec2(gl_FragCoord.xy);
	vec3 c = px(p);
	// más permisivo en lo oscuro: ahí la PS5 gasta menos bits y los bloques son más grandes
	float y = dot(c, vec3(0.2126, 0.7152, 0.0722));
	if (expandRange > 0.5) y = (y - 16.0 / 255.0) * (255.0 / 219.0);
	float dark = 1.0 - smoothstep(0.03, 0.22, y);
	float k = mix(1.0, 1.6, dark) * mix(0.8, 1.25, strength);
	float tFlat = 0.010 * k, tStep = 0.045 * k;
	vec3 corr = edge(p, p.x, ivec2(1, 0), tFlat, tStep) + edge(p, p.y, ivec2(0, 1), tFlat, tStep);
	o = vec4(clamp(c + corr, 0.0, 1.0), 1.0);
}"""

		// RGBA completo -> luminancia a 1/4 (media de 4x4 con 4 muestras bilineales)
		private const val FS_LUMA4 = """#version 300 es
precision mediump float;
uniform sampler2D src; uniform vec2 srcTexel;
in vec2 uv; out vec4 o;
void main() {
	vec3 c = texture(src, uv + srcTexel * vec2(-1.0, -1.0)).rgb + texture(src, uv + srcTexel * vec2(1.0, -1.0)).rgb
	       + texture(src, uv + srcTexel * vec2(-1.0, 1.0)).rgb + texture(src, uv + srcTexel * vec2(1.0, 1.0)).rgb;
	o = vec4(dot(c * 0.25, vec3(0.299, 0.587, 0.114)), 0.0, 0.0, 1.0);
}"""

		private const val AMB_W = 64
		private const val AMB_H = 36

		private const val FS_COPY = """#version 300 es
precision mediump float;
uniform sampler2D src;
in vec2 uv; out vec4 o;
void main() { o = texture(src, uv); }"""

		// Mapa de adaptación: brillo medio de cada celda (rejilla de 4x4 muestras bilineales = 8x8 píxeles)
		private const val FS_ADAPT_DOWN = """#version 300 es
precision mediump float;
uniform sampler2D src; uniform vec2 cell;
in vec2 uv; out vec4 o;
void main() {
	float s = 0.0;
	for (int j = 0; j < 4; j++) for (int i = 0; i < 4; i++) {
		vec2 off = (vec2(float(i), float(j)) - 1.5) * 0.25 * cell;
		s += dot(texture(src, uv + off).rgb, vec3(0.2126, 0.7152, 0.0722));
	}
	o = vec4(s / 16.0, 0.0, 0.0, 1.0);
}"""

		// Desenfoque amplio del mapa (3x3 muestras bilineales separadas 2 celdas) para que no haya halos marcados
		private const val FS_ADAPT_BLUR = """#version 300 es
precision mediump float;
uniform sampler2D src; uniform vec2 texel;
in vec2 uv; out vec4 o;
void main() {
	float s = 0.0, w = 0.0;
	for (int j = -1; j <= 1; j++) for (int i = -1; i <= 1; i++) {
		float k = (i == 0 ? 2.0 : 1.0) * (j == 0 ? 2.0 : 1.0);
		s += texture(src, uv + vec2(float(i), float(j)) * 2.0 * texel).r * k; w += k;
	}
	o = vec4(s / w, 0.0, 0.0, 1.0);
}"""

		// Búsqueda de bloques: coste SAD 3x3 disperso + leve penalización del desplazamiento.
		private const val FS_FLOW = """#version 300 es
precision highp float;
uniform sampler2D A; uniform sampler2D B; uniform sampler2D prevFlow;
uniform int usePrev; uniform float prevScale; uniform vec2 texel; uniform int R; uniform float stepSz;
uniform int useG; uniform vec2 gshift;   // movimiento global de cámara (celdas) como segundo punto de partida
in vec2 uv; out vec4 o;
float cost(vec2 pb) {
	float s = 0.0;
	for (int y = -1; y <= 1; y++) for (int x = -1; x <= 1; x++) {
		vec2 off = vec2(float(x), float(y)) * texel * 2.0;
		s += abs(texture(A, uv + off).r - texture(B, pb + off).r);
	}
	return s;
}
void main() {
	vec2 base = usePrev == 1 ? texture(prevFlow, uv).rg * prevScale : vec2(0.0);
	float best = cost(uv + base * texel) - 0.01;   // preferir la predicción
	vec2 bd = base;
	for (int dy = -R; dy <= R; dy++) for (int dx = -R; dx <= R; dx++) {
		if (dx == 0 && dy == 0) continue;
		vec2 d = base + vec2(float(dx), float(dy)) * stepSz;
		float c = cost(uv + d * texel) + 0.003 * length(vec2(float(dx), float(dy)) * stepSz);
		if (c < best) { best = c; bd = d; }
	}
	if (useG == 1) {
		// giro de cámara: buscar también ±6 celdas alrededor del movimiento global
		for (int dy = -6; dy <= 6; dy++) for (int dx = -6; dx <= 6; dx++) {
			vec2 d = gshift + vec2(float(dx), float(dy));
			float c = cost(uv + d * texel) + 0.003 * length(vec2(float(dx), float(dy)));
			if (c < best) { best = c; bd = d; }
		}
	}
	o = vec4(bd, 0.0, 1.0);
}"""

		// Limpieza de compresión (pasada propia, ANTES del enfoque para no amplificar el ruido):
		//  1) bilateral disperso con corte duro: quita ruido «mosquito» y bloques sin cruzar bordes reales
		//  2) eliminación de franjas multiescala (libplacebo/mpv), cada muestra comprobada por separado
		//     (flash3kyuu): si una cae al otro lado de un borde, el píxel no se toca → sin líneas en bordes
		//  (el tramado contra escalones va al final de FS_PRESENT: aquí lo amplificarían el enfoque y la exposición)
		private const val FS_CLEAN = """#version 300 es
precision highp float;
uniform sampler2D src; uniform vec2 srcTexel;
uniform float strength;   // 0,5 suave · 1 fuerte
uniform float darkGain;   // ganancia máxima del aclarado de sombras que vendrá después (1 = sin aclarar)
uniform float expandRange; // 1 = el vídeo viene en rango limitado (negro en 16/255)
in vec2 uv; out vec4 o;
float hash(vec2 p) { return fract(sin(dot(p, vec2(12.9898, 78.233))) * 43758.5453); }
void main() {
	vec3 c = texture(src, uv).rgb;
	// En lo oscuro la PS5 gasta muchos menos bits (bitrate variable): los bloques y escalones son más
	// grandes ahí y además el aclarado de sombras los amplifica. Se limpia más fuerte en las sombras.
	float y = dot(c, vec3(0.2126, 0.7152, 0.0722));
	if (expandRange > 0.5) y = (y - 16.0 / 255.0) * (255.0 / 219.0);
	float dark = 1.0 - smoothstep(0.03, 0.22, y);
	float k = 1.0 + dark * min(0.5 + 0.4 * (darkGain - 1.0), 1.1);
	float sr = mix(0.010, 0.022, strength) * k;
	float inv = 1.0 / (2.0 * sr * sr);
	vec3 acc = c; float ws = 1.0;
	for (int i = 0; i < 8; i++) {
		float a = float(i) * 0.785398 + 0.2;
		vec2 dir = vec2(cos(a), sin(a)) * srcTexel;
		for (int k = 1; k <= 2; k++) {
			vec3 n = texture(src, uv + dir * (float(k) * 1.3)).rgb;
			vec3 d = n - c;
			float md = max(abs(d.r), max(abs(d.g), abs(d.b)));
			float w = exp(-dot(d, d) * (1.0 / 3.0) * inv) * (1.0 - smoothstep(1.0 * sr, 1.6 * sr, md))
			        * (k == 1 ? 1.0 : 0.55);
			acc += n * w; ws += w;
		}
	}
	vec3 b = acc / ws;
	float th0 = mix(0.0085, 0.0140, strength) * k;
	for (int it = 1; it <= 3; it++) {
		float rad = float(it) * mix(5.0, 7.0, strength);
		float ang = hash(gl_FragCoord.xy + float(it) * 31.7) * 6.2832;
		vec2 o1 = vec2(cos(ang), sin(ang)) * rad * srcTexel;
		vec2 o2 = vec2(-o1.y, o1.x);
		vec3 s1 = texture(src, uv + o1).rgb, s2 = texture(src, uv - o1).rgb;
		vec3 s3 = texture(src, uv + o2).rgb, s4 = texture(src, uv - o2).rgb;
		vec3 avg = 0.25 * (s1 + s2 + s3 + s4);
		vec3 m = max(max(abs(s1 - b), abs(s2 - b)), max(abs(s3 - b), abs(s4 - b)));
		float th = th0 / float(it);
		b = mix(avg, b, smoothstep(th * 0.5, th, max(m.r, max(m.g, m.b))));
	}
	o = vec4(clamp(b, 0.0, 1.0), 1.0);
}"""

		// Control de calidad del fotograma generado (a 1/16): error de encaje de A y B movidos a mitad de
		// camino (r) frente al error sin mover (g). Se lee en la CPU para descartar fotogramas rotos.
		private const val FS_ERR = """#version 300 es
precision highp float;
uniform sampler2D A; uniform sampler2D B; uniform sampler2D fwd; uniform vec2 flowToUv;
in vec2 uv; out vec4 o;
void main() {
	vec2 f = texture(fwd, uv).rg * flowToUv;
	vec2 pa = uv - 0.5 * f, pb = uv + 0.5 * f;
	// contenido que entra o sale por el borde en un giro: no tiene pareja y no es un fallo
	if (any(lessThan(min(pa, pb), vec2(0.01))) || any(greaterThan(max(pa, pb), vec2(0.99)))) { o = vec4(0.0); return; }
	float e = abs(texture(A, pa).r - texture(B, pb).r);
	float e0 = abs(texture(A, uv).r - texture(B, uv).r);
	o = vec4(e, e0, 0.0, 1.0);
}"""

		// Suavizado del flujo que respeta bordes de la imagen
		private const val FS_SMOOTH = """#version 300 es
precision highp float;
uniform sampler2D flow; uniform sampler2D luma; uniform vec2 texel;
in vec2 uv; out vec4 o;
void main() {
	float l0 = texture(luma, uv).r;
	vec2 acc = vec2(0.0); float wsum = 0.0;
	for (int y = -1; y <= 1; y++) for (int x = -1; x <= 1; x++) {
		vec2 q = uv + vec2(float(x), float(y)) * texel;
		float w = exp(-abs(texture(luma, q).r - l0) * 24.0);
		acc += texture(flow, q).rg * w; wsum += w;
	}
	o = vec4(acc / wsum, 0.0, 1.0);
}"""

		// Corrección de rango limitado (16-235) a completo (0-255)
		private const val RANGE_FN = """
uniform float expandRange;
uniform float vivid;     // 0 natural · 0.5 vivo · 1 muy vivo (solo saturación)
uniform float shadowGamma; // 1.0 sin cambio; <1 aclara sombras sin quemar las luces
uniform sampler2D adaptMap; // brillo local suavizado de la imagen (64x36)
uniform float sceneMean;    // brillo medio logarítmico de la escena (adaptado en el tiempo)
uniform float maxGain;      // ganancia máxima según el nivel de sombras (1 = desactivado)
// brillo en rango completo (en rango limitado el negro llega como 16/255)
float toFull(float v) { return expandRange > 0.5 ? (v - 16.0 / 255.0) * (255.0 / 219.0) : v; }
vec3 range(vec3 c, vec2 st) {
	if (expandRange > 0.5) c = clamp((c - 16.0 / 255.0) * (255.0 / 219.0), 0.0, 1.0);
	if (maxGain > 1.001) {
		// Exposición automática local: la referencia mezcla el brillo de la escena con el de la zona,
		// así un callejón oscuro junto a una farola también se aclara. Multiplica el brillo (el negro
		// sigue negro y el contraste se conserva, no agrisa) y comprime suave las luces.
		float y = dot(c, vec3(0.2126, 0.7152, 0.0722));
		float local = texture(adaptMap, st).r;
		// Sensible a los bordes: la zona solo cuenta si su brillo se parece al del píxel. Junto a una
		// luz fuerte (donde salían halos) el píxel difiere mucho de su zona y se usa la exposición global.
		float diff = abs(log2((y + 0.02) / (local + 0.02)));
		float wl = 0.6 * exp2(-diff * diff * 2.0);
		float ref = max(mix(sceneMean, local, wl), 0.004);
		float exposure = clamp(pow(0.20 / ref, 0.75), 1.0, maxGain);
		float yg = y * exposure;
		float yo = yg < 0.75 ? yg : 0.75 + 0.25 * (1.0 - exp(-(yg - 0.75) / 0.25));
		c = clamp(c * (yo / max(y, 1e-4)), 0.0, 1.0);
	}
	if (shadowGamma < 0.999) {
		// Realce suave de sombras que se desvanece hacia el negro puro (no agrisa el negro)
		float bp = (1.0 - shadowGamma) * 0.03;
		c = max(c - bp, vec3(0.0)) / (1.0 - bp);
		vec3 lifted = pow(c, vec3(shadowGamma));
		c = mix(c, lifted, smoothstep(vec3(0.0), vec3(0.05), c));
	}
	if (vivid > 0.0) {
		float y = dot(c, vec3(0.2126, 0.7152, 0.0722));
		c = clamp(mix(vec3(y), c, 1.0 + 0.3 * vivid), 0.0, 1.0);
	}
	return c;
}
"""

		// Limpieza de compresión: en zonas lisas (cielos, sombras, paredes) se promedian los vecinos que se
		// parecen al centro; los bordes y la textura real no se tocan. Más un tramado mínimo contra escalones.
		private const val DEBAND_FN = """
uniform float deband;    // 0 sin limpieza … 1 fuerte
vec3 debandAt(sampler2D tex, vec2 s, vec2 texel, vec3 raw, vec3 e) {
	if (deband <= 0.0) return e;
	// más fuerte en las sombras: ahí llegan menos bits y el aclarado (maxGain) amplifica los bloques
	float dark = 1.0 - smoothstep(0.03, 0.22, toFull(dot(raw, vec3(0.2126, 0.7152, 0.0722))));
	float th = mix(0.010, 0.022, deband) * (1.0 + dark * min(0.5 + 0.4 * (maxGain - 1.0), 1.1));
	vec3 acc = raw; float wsum = 1.0;
	for (int i = 0; i < 8; i++) {
		float ang = float(i) * 0.785398 + 0.39;
		for (int k = 1; k <= 2; k++) {
			vec2 off = vec2(cos(ang), sin(ang)) * texel * (float(k) * 2.5);
			vec3 n = texture(tex, s + off).rgb;
			float dd = max(max(abs(n.r - raw.r), abs(n.g - raw.g)), abs(n.b - raw.b));
			float w = 1.0 - smoothstep(th * 0.5, th, dd);
			acc += n * w; wsum += w;
		}
	}
	float flatness = (wsum - 1.0) / 16.0;
	e = mix(e, acc / wsum, flatness * flatness * 0.9);
	float nz = fract(sin(dot(gl_FragCoord.xy, vec2(12.9898, 78.233))) * 43758.5453);
	return e + (nz - 0.5) / 255.0 * deband;
}
"""

		// Paso final de la ventana normal (sin escalado): nitidez CAS + limpieza + color
		private const val FS_PRESENT = """#version 300 es
precision highp float;
uniform sampler2D src;
""" + RANGE_FN + DEBAND_FN + """
in vec2 uv; out vec4 o;
uniform vec2 srcTexel;
uniform float sharp;     // 0 sin nitidez … 1 máxima
uniform float flipY;     // 1 = invertir en vertical
void main() {
	vec2 s = flipY > 0.5 ? vec2(uv.x, 1.0 - uv.y) : uv;
	vec3 raw = texture(src, s).rgb;
	vec3 e = raw;
	if (sharp > 0.0) {
		// AMD FidelityFX CAS completo (cruz + diagonales), nitidez adaptativa al contraste
		vec2 t = srcTexel;
		vec3 a = texture(src, s + vec2(-t.x, -t.y)).rgb, b = texture(src, s + vec2(0.0, -t.y)).rgb;
		vec3 c = texture(src, s + vec2(t.x, -t.y)).rgb,  d = texture(src, s + vec2(-t.x, 0.0)).rgb;
		vec3 f = texture(src, s + vec2(t.x, 0.0)).rgb,   g = texture(src, s + vec2(-t.x, t.y)).rgb;
		vec3 h = texture(src, s + vec2(0.0, t.y)).rgb,   i = texture(src, s + vec2(t.x, t.y)).rgb;
		vec3 mnR = min(min(min(d, raw), min(f, b)), h);
		vec3 mxR = max(max(max(d, raw), max(f, b)), h);
		mnR += min(mnR, min(min(a, c), min(g, i)));
		mxR += max(mxR, max(max(a, c), max(g, i)));
		vec3 amp = sqrt(clamp(min(mnR, 2.0 - mxR) / max(mxR, vec3(1e-4)), 0.0, 1.0));
		// CAS enfoca al máximo justo en lo oscuro y liso (mn/mx ≈ 1), que es donde están los bloques de
		// compresión: en zonas sin nada claro alrededor se desvanece (un borde con algo de luz sí se enfoca)
		amp *= smoothstep(0.03, 0.14, toFull(0.5 * max(mxR.r, max(mxR.g, mxR.b))));
		vec3 w = -amp / mix(8.0, 4.5, sharp);
		e = clamp((raw + w * (b + d + f + h)) / (1.0 + 4.0 * w), 0.0, 1.0);
	}
	e = debandAt(src, s, srcTexel, raw, e);
	// tramado final de medio tono, después del enfoque y del color: evita escalones sin verse como grano
	vec3 g = range(clamp(e, 0.0, 1.0), s);
	g += (fract(sin(dot(gl_FragCoord.xy, vec2(12.9898, 78.233))) * 43758.5453) - 0.5) / 255.0;
	o = vec4(g, 1.0);
}"""

		// ---------------- AMD FidelityFX Super Resolution 1.0 (MIT, (c) 2021 AMD), portado a GLSL ES ----------------
		// Paso 1 (resolución del vídeo): limpieza + color, para que FSR trabaje con la imagen final.
		private const val FS_FSR_PREP = """#version 300 es
precision highp float;
uniform sampler2D src;
uniform vec2 srcTexel;
""" + RANGE_FN + DEBAND_FN + """
uniform float sharp;      // 0 … 1: nitidez CAS a la resolución del vídeo (antes de escalar)
in vec2 uv; out vec4 o;
void main() {
	vec3 raw = texture(src, uv).rgb;
	vec3 e = raw;
	if (sharp > 0.0) {
		// AMD FidelityFX CAS (cruz + diagonales): realza el detalle del vídeo antes de EASU, a la escala
		// que de verdad llega al ojo (la pantalla de cine ocupa ~1900 píxeles de la vista)
		vec2 t = srcTexel;
		vec3 a = texture(src, uv + vec2(-t.x, -t.y)).rgb, b = texture(src, uv + vec2(0.0, -t.y)).rgb;
		vec3 c = texture(src, uv + vec2(t.x, -t.y)).rgb,  d = texture(src, uv + vec2(-t.x, 0.0)).rgb;
		vec3 f = texture(src, uv + vec2(t.x, 0.0)).rgb,   g = texture(src, uv + vec2(-t.x, t.y)).rgb;
		vec3 h = texture(src, uv + vec2(0.0, t.y)).rgb,   i = texture(src, uv + vec2(t.x, t.y)).rgb;
		vec3 mnR = min(min(min(d, raw), min(f, b)), h);
		vec3 mxR = max(max(max(d, raw), max(f, b)), h);
		mnR += min(mnR, min(min(a, c), min(g, i)));
		mxR += max(mxR, max(max(a, c), max(g, i)));
		vec3 amp = sqrt(clamp(min(mnR, 2.0 - mxR) / max(mxR, vec3(1e-4)), 0.0, 1.0));
		amp *= smoothstep(0.03, 0.14, toFull(0.5 * max(mxR.r, max(mxR.g, mxR.b))));   // sin enfocar bloques en sombras
		vec3 w = -amp / mix(8.0, 4.5, sharp);
		e = clamp((raw + w * (b + d + f + h)) / (1.0 + 4.0 * w), 0.0, 1.0);
	}
	o = vec4(range(clamp(debandAt(src, uv, srcTexel, raw, e), 0.0, 1.0), uv), 1.0);
}"""

		// Paso 2: FSR EASU (Edge Adaptive Spatial Upsampling), filtro Lanczos-2 adaptativo de 12 muestras.
		// Fiel a FsrEasuF de ffx_fsr1.h; las lecturas «gather4» se sustituyen por texelFetch equivalentes.
		private const val FS_FSR_EASU = """#version 300 es
precision highp float;
uniform sampler2D src;
uniform vec2 srcSize;     // resolución de entrada (píxeles)
in vec2 uv; out vec4 o;

vec3 tap(ivec2 p) { return texelFetch(src, clamp(p, ivec2(0), ivec2(srcSize) - 1), 0).rgb; }
float luma2(vec3 c) { return c.b * 0.5 + (c.r * 0.5 + c.g); }
float rcpLo(float x) { return 1.0 / max(x, 1.0 / 65536.0); }

void easuTap(inout vec3 aC, inout float aW, vec2 off, vec2 dir, vec2 len, float lob, float clp, vec3 c) {
	vec2 v = vec2(off.x * dir.x + off.y * dir.y, off.x * (-dir.y) + off.y * dir.x);
	v *= len;
	float d2 = min(v.x * v.x + v.y * v.y, clp);
	float wB = (2.0 / 5.0) * d2 - 1.0;
	float wA = lob * d2 - 1.0;
	wB *= wB; wA *= wA;
	wB = (25.0 / 16.0) * wB - (25.0 / 16.0 - 1.0);
	float w = wB * wA;
	aC += c * w; aW += w;
}

void easuSet(inout vec2 dir, inout float len, vec2 pp, int q, float lA, float lB, float lC, float lD, float lE) {
	float w = q == 0 ? (1.0 - pp.x) * (1.0 - pp.y) : q == 1 ? pp.x * (1.0 - pp.y) : q == 2 ? (1.0 - pp.x) * pp.y : pp.x * pp.y;
	float dc = lD - lC, cb = lC - lB;
	float lenX = rcpLo(max(abs(dc), abs(cb)));
	float dirX = lD - lB;
	dir.x += dirX * w;
	lenX = clamp(abs(dirX) * lenX, 0.0, 1.0);
	lenX *= lenX;
	len += lenX * w;
	float ec = lE - lC, ca = lC - lA;
	float lenY = rcpLo(max(abs(ec), abs(ca)));
	float dirY = lE - lA;
	dir.y += dirY * w;
	lenY = clamp(abs(dirY) * lenY, 0.0, 1.0);
	lenY *= lenY;
	len += lenY * w;
}

void main() {
	// Posición de 'f' en la entrada (equivale a FsrEasuCon con viewport = textura completa)
	vec2 pp = uv * srcSize - 0.5;
	vec2 fp = floor(pp);
	pp -= fp;
	ivec2 f = ivec2(fp);
	//    b c
	//  e f g h
	//  i j k l
	//    n o
	vec3 b = tap(f + ivec2(0, -1)), c = tap(f + ivec2(1, -1));
	vec3 e = tap(f + ivec2(-1, 0)), ff = tap(f), g = tap(f + ivec2(1, 0)), h = tap(f + ivec2(2, 0));
	vec3 i = tap(f + ivec2(-1, 1)), j = tap(f + ivec2(0, 1)), k = tap(f + ivec2(1, 1)), l = tap(f + ivec2(2, 1));
	vec3 n = tap(f + ivec2(0, 2)), oo = tap(f + ivec2(1, 2));
	float bL = luma2(b), cL = luma2(c), eL = luma2(e), fL = luma2(ff), gL = luma2(g), hL = luma2(h);
	float iL = luma2(i), jL = luma2(j), kL = luma2(k), lL = luma2(l), nL = luma2(n), oL = luma2(oo);

	vec2 dir = vec2(0.0);
	float len = 0.0;
	easuSet(dir, len, pp, 0, bL, eL, fL, gL, jL);
	easuSet(dir, len, pp, 1, cL, fL, gL, hL, kL);
	easuSet(dir, len, pp, 2, fL, iL, jL, kL, nL);
	easuSet(dir, len, pp, 3, gL, jL, kL, lL, oL);

	vec2 dir2 = dir * dir;
	float dirR = dir2.x + dir2.y;
	bool zro = dirR < 1.0 / 32768.0;
	dirR = inversesqrt(max(dirR, 1e-20));
	dirR = zro ? 1.0 : dirR;
	dir.x = zro ? 1.0 : dir.x;
	dir *= dirR;
	len = len * 0.5;
	len *= len;
	float stretch = (dir.x * dir.x + dir.y * dir.y) * rcpLo(max(abs(dir.x), abs(dir.y)));
	vec2 len2 = vec2(1.0 + (stretch - 1.0) * len, 1.0 - 0.5 * len);
	float lob = 0.5 + ((1.0 / 4.0 - 0.04) - 0.5) * len;
	float clp = rcpLo(lob);

	vec3 min4 = min(min(ff, g), min(j, k));
	vec3 max4 = max(max(ff, g), max(j, k));
	vec3 aC = vec3(0.0);
	float aW = 0.0;
	easuTap(aC, aW, vec2( 0.0, -1.0) - pp, dir, len2, lob, clp, b);
	easuTap(aC, aW, vec2( 1.0, -1.0) - pp, dir, len2, lob, clp, c);
	easuTap(aC, aW, vec2(-1.0,  1.0) - pp, dir, len2, lob, clp, i);
	easuTap(aC, aW, vec2( 0.0,  1.0) - pp, dir, len2, lob, clp, j);
	easuTap(aC, aW, vec2( 0.0,  0.0) - pp, dir, len2, lob, clp, ff);
	easuTap(aC, aW, vec2(-1.0,  0.0) - pp, dir, len2, lob, clp, e);
	easuTap(aC, aW, vec2( 1.0,  1.0) - pp, dir, len2, lob, clp, k);
	easuTap(aC, aW, vec2( 2.0,  1.0) - pp, dir, len2, lob, clp, l);
	easuTap(aC, aW, vec2( 2.0,  0.0) - pp, dir, len2, lob, clp, h);
	easuTap(aC, aW, vec2( 1.0,  0.0) - pp, dir, len2, lob, clp, g);
	easuTap(aC, aW, vec2( 1.0,  2.0) - pp, dir, len2, lob, clp, oo);
	easuTap(aC, aW, vec2( 0.0,  2.0) - pp, dir, len2, lob, clp, n);
	// Normalizar y quitar halos (dering)
	o = vec4(min(max4, max(min4, aC / aW)), 1.0);
}"""

		// Paso 3: FSR RCAS (Robust Contrast Adaptive Sharpening) a la resolución final, con detección de ruido.
		// Fiel a FsrRcasF de ffx_fsr1.h (con FSR_RCAS_DENOISE). También invierte en vertical si hace falta.
		private const val FS_FSR_RCAS = """#version 300 es
precision highp float;
uniform sampler2D src;
uniform float sharpness;  // con.x = exp2(-paradas): 1 máximo; 0 desactiva
uniform float flipY;
uniform vec2 origin;      // esquina del viewport (lado a lado: el ojo derecho empieza en x = ancho de un ojo)
out vec4 o;
const float RCAS_LIMIT = 0.25 - (1.0 / 16.0);
vec3 ld(ivec2 p) { return texelFetch(src, clamp(p, ivec2(0), textureSize(src, 0) - 1), 0).rgb; }
float luma2(vec3 c) { return c.b * 0.5 + (c.r * 0.5 + c.g); }
float max3(float a, float b, float c) { return max(a, max(b, c)); }
float min3(float a, float b, float c) { return min(a, min(b, c)); }
void main() {
	ivec2 sp = ivec2(gl_FragCoord.xy - origin);
	if (flipY > 0.5) sp.y = textureSize(src, 0).y - 1 - sp.y;
	vec3 b = ld(sp + ivec2(0, -1)), d = ld(sp + ivec2(-1, 0)), e = ld(sp), f = ld(sp + ivec2(1, 0)), h = ld(sp + ivec2(0, 1));
	if (sharpness <= 0.0) { o = vec4(e, 1.0); return; }
	float bL = luma2(b), dL = luma2(d), eL = luma2(e), fL = luma2(f), hL = luma2(h);
	// Detección de ruido
	float nz = 0.25 * bL + 0.25 * dL + 0.25 * fL + 0.25 * hL - eL;
	float rng = max3(max3(bL, dL, eL), fL, hL) - min3(min3(bL, dL, eL), fL, hL);
	nz = clamp(abs(nz) / max(rng, 1.0 / 65536.0), 0.0, 1.0);
	nz = -0.5 * nz + 1.0;
	vec3 mn4 = min(min(b, d), min(f, h));
	vec3 mx4 = max(max(b, d), max(f, h));
	vec2 peakC = vec2(1.0, -4.0);
	vec3 hitMin = min(mn4, e) / (4.0 * mx4 + 1e-5);
	vec3 hitMax = (peakC.x - max(mx4, e)) / (4.0 * mn4 + peakC.y - 1e-5);
	vec3 lobeRGB = max(-hitMin, hitMax);
	float lobe = max(-RCAS_LIMIT, min(max3(lobeRGB.r, lobeRGB.g, lobeRGB.b), 0.0)) * sharpness;
	lobe *= nz;
	float rcpL = 1.0 / (4.0 * lobe + 1.0);
	o = vec4(clamp((lobe * (b + d + h + f) + e) * rcpL, 0.0, 1.0), 1.0);
}"""

		// ---- 3D simulado (modo cine): profundidad estimada por pistas monoculares + paralaje por ojo ----
		// Rejilla de profundidad (0 = cerca, 1 = lejos) a baja resolución, a partir de:
		//   · altura en la imagen (lo de arriba suele estar más lejos: horizonte, cielo, fondo)
		//   · detalle local (las zonas lisas y desenfocadas suelen ser fondo)
		//   · cielo (arriba, claro, poco saturado o azulado)
		//   · saturación (los objetos cercanos suelen tener color más vivo; la bruma lo apaga)
		// Se suaviza en el tiempo para que no parpadee. No es una red neuronal: da relieve creíble sin coste.
		const val DEPTH_W = 160; const val DEPTH_H = 90
		private const val FS_DEPTH = """#version 300 es
precision highp float;
uniform sampler2D src; uniform sampler2D prev;
uniform vec2 cell;       // tamaño de una celda de la rejilla en uv
uniform float imageUpIsY; // 1: uv.y crece hacia arriba de la imagen; 0: al revés (pantalla de cine)
uniform float blend;     // peso del fotograma nuevo (suavizado temporal)
in vec2 uv; out vec4 o;
void main() {
	float s = 0.0, s2 = 0.0, sat = 0.0, blue = 0.0;
	for (int j = 0; j < 4; j++) for (int i = 0; i < 4; i++) {
		vec3 c = texture(src, uv + (vec2(float(i), float(j)) - 1.5) * cell * 0.25).rgb;
		float l = dot(c, vec3(0.299, 0.587, 0.114));
		s += l; s2 += l * l;
		sat += max(c.r, max(c.g, c.b)) - min(c.r, min(c.g, c.b));
		blue += c.b - 0.5 * (c.r + c.g);
	}
	float m = s / 16.0;
	float detail = clamp(sqrt(max(s2 / 16.0 - m * m, 0.0)) * 7.0, 0.0, 1.0);
	sat /= 16.0; blue /= 16.0;
	float up = imageUpIsY > 0.5 ? uv.y : 1.0 - uv.y;
	float sky = smoothstep(0.45, 0.9, up) * smoothstep(0.3, 0.65, m) * (1.0 - detail)
		* clamp(1.0 - sat * 2.0 + max(blue, 0.0) * 4.0, 0.0, 1.0);
	float far = 0.12 + 0.55 * smoothstep(0.0, 1.0, up) + 0.22 * (1.0 - detail) + 0.35 * sky - 0.18 * sat;
	far = clamp(far, 0.0, 1.0);
	o = vec4(mix(texture(prev, uv).r, far, blend), 0.0, 0.0, 1.0);
}"""

		// Desenfoque amplio de la profundidad: sin bordes duros no hay «recortables» ni huecos al desplazar
		private const val FS_DEPTH_BLUR = """#version 300 es
precision highp float;
uniform sampler2D src; uniform vec2 texel;
in vec2 uv; out vec4 o;
void main() {
	float acc = 0.0, w = 0.0;
	for (int j = -2; j <= 2; j++) for (int i = -2; i <= 2; i++) {
		float k = exp(-float(i * i + j * j) / 4.5);
		acc += texture(src, uv + vec2(float(i), float(j)) * texel * 1.5).r * k; w += k;
	}
	o = vec4(acc / w, 0.0, 0.0, 1.0);
}"""

		// Vista de un ojo: cada píxel toma la imagen desplazada en horizontal según su profundidad.
		// Lo cercano queda casi en el plano de la pantalla y lo lejano se hunde detrás (cómodo de ver).
		private const val FS_STEREO = """#version 300 es
precision highp float;
uniform sampler2D src; uniform sampler2D depth;
uniform float shift;     // desplazamiento máximo en uv, con signo según el ojo
in vec2 uv; out vec4 o;
const float CONVERGE = 0.2;
void main() {
	float d = texture(depth, uv).r;
	vec2 p = uv + vec2(shift * (d - CONVERGE), 0.0);
	d = texture(depth, p).r;                     // segunda iteración: profundidad en el punto de origen
	p = uv + vec2(shift * (d - CONVERGE), 0.0);
	o = vec4(texture(src, clamp(p, vec2(0.0), vec2(1.0))).rgb, 1.0);
}"""

		// Mediana 3x3 por componente: elimina vectores sueltos erróneos
		private const val FS_MEDIAN = """#version 300 es
precision highp float;
uniform sampler2D flow; uniform vec2 texel;
in vec2 uv; out vec4 o;
float med9(float v[9]) {
	for (int i = 0; i < 5; i++) for (int j = i + 1; j < 9; j++) {
		if (v[j] < v[i]) { float t = v[i]; v[i] = v[j]; v[j] = t; }
	}
	return v[4];
}
void main() {
	float xs[9]; float ys[9]; int k = 0;
	for (int y = -1; y <= 1; y++) for (int x = -1; x <= 1; x++) {
		vec2 f = texture(flow, uv + vec2(float(x), float(y)) * texel).rg;
		xs[k] = f.x; ys[k] = f.y; k++;
	}
	o = vec4(med9(xs), med9(ys), 0.0, 1.0);
}"""

		// Fotograma intermedio t=0.5: tres hipótesis por píxel (flujo A→B, flujo B→A y «sin movimiento»),
		// elegidas por consistencia entre A y B. La de «sin movimiento» protege HUD, texto y zonas quietas.
		private const val FS_INTERP = """#version 300 es
precision highp float;
uniform sampler2D FA; uniform sampler2D FB; uniform sampler2D fwd; uniform sampler2D bwd;
uniform vec2 flowToUv;
uniform float tt;   // posición temporal entre A (0) y B (1)
""" + RANGE_FN + """
in vec2 uv; out vec4 o;
void main() {
	vec2 f = texture(fwd, uv).rg * flowToUv;
	vec2 b = texture(bwd, uv).rg * flowToUv;
	vec3 a1 = texture(FA, uv - tt * f).rgb, b1 = texture(FB, uv + (1.0 - tt) * f).rgb;
	vec3 a2 = texture(FA, uv + tt * b).rgb, b2 = texture(FB, uv - (1.0 - tt) * b).rgb;
	vec3 a0 = texture(FA, uv).rgb,           b0 = texture(FB, uv).rgb;
	float e1 = dot(abs(a1 - b1), vec3(1.0));
	float e2 = dot(abs(a2 - b2), vec3(1.0));
	float e0 = dot(abs(a0 - b0), vec3(1.0)) * 0.8;   // ligera preferencia por «quieto»
	float m = min(e0, min(e1, e2));
	float w0 = exp(-(e0 - m) * 40.0), w1 = exp(-(e1 - m) * 40.0), w2 = exp(-(e2 - m) * 40.0);
	vec3 c = (w0 * mix(a0, b0, tt) + w1 * mix(a1, b1, tt) + w2 * mix(a2, b2, tt)) / (w0 + w1 + w2);
	o = vec4(c, 1.0);
}"""
	}

	/** Modo de color: 0 natural, 1 vivo, 2 muy vivo. */
	@Volatile var colorMode = 0

	/** Fondo «luz ambiente» del modo cine: medir el color de la imagen (ver [AmbientLight]). */
	@Volatile var ambientEnabled = false

	/** Invertir en vertical al pintar (la pantalla de cine OpenXR cuenta las filas al revés que OpenGL). */
	@Volatile var flipY = false

	/** Limpieza de compresión (bloques y escalones de color): 0 no, 1 suave, 2 fuerte. */
	@Volatile var debandLevel = 1

	/** Solo pruebas: filtro antibloques (va con la limpieza; false = solo la limpieza de antes). */
	@Volatile var deblockEnabled = true

	/** Nitidez: 0 sin, 1 media, 2 alta. */
	@Volatile var sharpLevel = 1

	/** Aclarado de sombras: 0 ninguno … 3 máximo. */
	@Volatile var shadowLevel = 1

	/** HDR detectado en el vídeo: 0 SDR, 1 HDR10 (PQ), 2 HLG. */
	@Volatile var hdrMode = 0; private set

	/** Solo para pruebas: fuerza el modo HDR (-1 = automático). */
	@Volatile var forceHdr = -1

	/** Nits que se ven como blanco SDR al pasar HDR a la pantalla (más bajo = imagen más clara). */
	@Volatile var hdrRefWhite = 203f

	/** Salida lado a lado (modo cine): la ventana mide 2× el ancho y cada mitad es la vista de un ojo. */
	@Volatile var sbs = false

	/** 3D simulado: 0 no, 1 suave, 2 intenso (solo con [sbs]). */
	@Volatile var stereoLevel = 0

	/** Ancho real de la pantalla de cine en metros, para limitar la separación entre ojos a algo cómodo. */
	@Volatile var screenWidthM = 4.6f

	/** Activa/desactiva la interpolación en caliente (con false, los fotogramas pasan tal cual). */
	@Volatile var interpolate = true

	lateinit var inputSurface: Surface
		private set

	private val thread = HandlerThread("QuestPlay-FG").apply { start() }
	private val handler = Handler(thread.looper)

	private val vw = max(16, videoWidth)
	private val vh = max(16, videoHeight)
	private val l1w = max(1, vw / 4); private val l1h = max(1, vh / 4)
	private val l2w = max(1, vw / 8); private val l2h = max(1, vh / 8)
	private val l3w = max(1, vw / 16); private val l3h = max(1, vh / 16)

	private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
	private var context: EGLContext = EGL14.EGL_NO_CONTEXT
	private var window: EGLSurface = EGL14.EGL_NO_SURFACE
	private lateinit var eglConfig: EGLConfig
	/** Superficie donde se pinta (cambia con [retarget]). */
	@Volatile var output: Surface = output; private set
	private lateinit var surfaceTexture: SurfaceTexture
	private var oesTex = 0

	private var pDeblock = 0; private var deblockTmp = 0
	private var pOes = 0; private var pLuma4 = 0; private var pCopy = 0; private var pFlow = 0; private var pSmooth = 0; private var pInterp = 0; private var pPresent = 0; private var pMedian = 0
	private var pFsrPrep = 0; private var pFsrEasu = 0; private var pFsrRcas = 0
	private var pAdaptDown = 0; private var pAdaptBlur = 0; private var pErr = 0; private var pClean = 0
	private var adaptMid = 0; private var adaptTex = 0; private var adaptTmp = 0
	private var fsrPrepTex = 0; private var fsrUpTex = 0; private var fsrUpW = 0; private var fsrUpH = 0
	private var fsrSharpTex = 0   // 3D en cine con FSR: ojo ya escalado y enfocado, antes de separar las vistas
	private var pDepth = 0; private var pDepthBlur = 0; private var pStereo = 0
	private var monoTex = 0; private val depthEma = IntArray(2); private var depthEmaIdx = 0; private var depthTex = 0
	private var depthFresh = true

	private class Slot(val frame: Int, val l1: Int, val l2: Int, val l3: Int)
	private lateinit var slots: Array<Slot>
	private var stagingIdx = 0; private var aIdx = 1; private var bIdx = 2
	private var haveA = false; private var haveB = false

	private val flowF = IntArray(3); private val flowB = IntArray(3)
	private var flowTmp = 0; private var flowTmp3 = 0; private var fwdS = 0; private var bwdS = 0; private var medTmp = 0; private var midTex = 0
	private var thumbTex = 0
	private var ambTex = 0
	private val ambBuf: ByteBuffer = ByteBuffer.allocateDirect(AMB_W * AMB_H * 4 + 64).order(ByteOrder.nativeOrder())
	private val fbos = HashMap<Int, Int>()

	// Miniatura para detectar repetidos: la luminancia a 1/16 completa (p. ej. 80x45 en 720p)
	private val thumbW get() = l3w
	private val thumbH get() = l3h
	private val thumbBuf: ByteBuffer = ByteBuffer.allocateDirect(max(1, videoWidth / 16) * max(1, videoHeight / 16) * 4 + 64).order(ByteOrder.nativeOrder())
	private val lastThumb = ByteArray(max(1, videoWidth / 16) * max(1, videoHeight / 16) + 16)
	private var lastPresentAt = 0L
	private val stMatrix = FloatArray(16)

	private var lastUniqueAt = 0L
	private var intervalEma = 33.3
	private var pendingB = false
	private val presentB = Runnable { if (pendingB) { pendingB = false; present(slots[bIdx].frame) } }

	// estadísticas
	private var nDecoded = 0; private var nUnique = 0; private var nGenerated = 0; private var statsAt = SystemClock.elapsedRealtime()
	@Volatile var statusText = ""
		private set

	// Contadores acumulados para el contador en pantalla (los lee el hilo de la interfaz)
	@Volatile var totalUnique = 0L; private set
	@Volatile var totalGenerated = 0L; private set
	@Volatile var totalPresented = 0L; private set
	@Volatile var gpuMs = 0.0; private set            // coste medio de generar un fotograma
	@Volatile var addedDelayMs = 0.0; private set     // retardo que añade la fluidez ahora mismo

	init {
		val latch = CountDownLatch(1)
		var error: Throwable? = null
		handler.post {
			try { setup() } catch (e: Throwable) { error = e }
			latch.countDown()
		}
		latch.await()
		error?.let { release(); throw it }
	}

	fun resize(w: Int, h: Int) { outW = w; outH = h }

	/**
	 * Pasar a pintar en otra superficie (p. ej. la pantalla de cine a otra resolución) sin parar el
	 * decodificador: la entrada ([inputSurface]) no cambia. [done] se llama en el hilo de la GPU al terminar.
	 */
	fun retarget(newOutput: Surface, w: Int, h: Int, done: (Boolean) -> Unit) {
		handler.post {
			var okay = false
			try {
				EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, context)
				if (window != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, window)
				window = EGL14.eglCreateWindowSurface(display, eglConfig, newOutput, intArrayOf(EGL14.EGL_NONE), 0)
				okay = window != EGL14.EGL_NO_SURFACE && EGL14.eglMakeCurrent(display, window, window, context)
				if (okay) EGL14.eglSwapInterval(display, 0)
				output = newOutput; outW = w; outH = h
			} catch (e: Throwable) { Log.e(TAG, "retarget", e) }
			Log.i(TAG, "salida cambiada a ${w}x$h: " + if (okay) "bien" else "fallo")
			done(okay)
		}
	}

	fun release() {
		handler.post {
			handler.removeCallbacks(presentB)
			try {
				if (::surfaceTexture.isInitialized) surfaceTexture.release()
				if (::inputSurface.isInitialized) inputSurface.release()
				if (display != EGL14.EGL_NO_DISPLAY) {
					EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
					if (window != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, window)
					if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
					EGL14.eglTerminate(display)
				}
			} catch (e: Throwable) { Log.w(TAG, "release", e) }
			thread.quitSafely()
		}
	}

	// ---------------------------------------------------------------- configuración
	private fun setup() {
		display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
		val ver = IntArray(2)
		check(EGL14.eglInitialize(display, ver, 0, ver, 1)) { "eglInitialize" }
		val cfgAttr = intArrayOf(
			EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
			EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
			EGL14.EGL_NONE)
		val configs = arrayOfNulls<EGLConfig>(1)
		val num = IntArray(1)
		check(EGL14.eglChooseConfig(display, cfgAttr, 0, configs, 0, 1, num, 0) && num[0] > 0) { "eglChooseConfig" }
		context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
		check(context != EGL14.EGL_NO_CONTEXT) { "eglCreateContext" }
		eglConfig = configs[0]!!
		window = EGL14.eglCreateWindowSurface(display, configs[0], output, intArrayOf(EGL14.EGL_NONE), 0)
		check(window != EGL14.EGL_NO_SURFACE) { "eglCreateWindowSurface" }
		check(EGL14.eglMakeCurrent(display, window, window, context)) { "eglMakeCurrent" }
		EGL14.eglSwapInterval(display, 0)

		pOes = program(FS_OES); pLuma4 = program(FS_LUMA4); pCopy = program(FS_COPY); pDeblock = program(FS_DEBLOCK)
		pFlow = program(FS_FLOW); pSmooth = program(FS_SMOOTH); pInterp = program(FS_INTERP)
		pPresent = program(FS_PRESENT); pMedian = program(FS_MEDIAN)
		pFsrPrep = program(FS_FSR_PREP); pFsrEasu = program(FS_FSR_EASU); pFsrRcas = program(FS_FSR_RCAS)
		pAdaptDown = program(FS_ADAPT_DOWN); pAdaptBlur = program(FS_ADAPT_BLUR); pErr = program(FS_ERR); pClean = program(FS_CLEAN)
		pDepth = program(FS_DEPTH); pDepthBlur = program(FS_DEPTH_BLUR); pStereo = program(FS_STEREO)

		val t = IntArray(1); glGenTextures(1, t, 0); oesTex = t[0]
		glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
		glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MIN_FILTER, GL_LINEAR)
		glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
		glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
		glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)

		slots = Array(3) {
			Slot(tex(vw, vh, GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE),
				tex(l1w, l1h, GL_R8, GL_RED, GL_UNSIGNED_BYTE),
				tex(l2w, l2h, GL_R8, GL_RED, GL_UNSIGNED_BYTE),
				tex(l3w, l3h, GL_R8, GL_RED, GL_UNSIGNED_BYTE))
		}
		val lw = intArrayOf(l1w, l2w, l3w); val lh = intArrayOf(l1h, l2h, l3h)
		for (i in 0..2) {
			flowF[i] = tex(lw[i], lh[i], GL_RG16F, GL_RG, GL_HALF_FLOAT)
			flowB[i] = tex(lw[i], lh[i], GL_RG16F, GL_RG, GL_HALF_FLOAT)
		}
		flowTmp = tex(l1w, l1h, GL_RG16F, GL_RG, GL_HALF_FLOAT)
		flowTmp3 = tex(l3w, l3h, GL_RG16F, GL_RG, GL_HALF_FLOAT)
		fwdS = tex(l1w, l1h, GL_RG16F, GL_RG, GL_HALF_FLOAT)
		medTmp = tex(l1w, l1h, GL_RG16F, GL_RG, GL_HALF_FLOAT)
		midTex = tex(vw, vh, GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE)
		fsrPrepTex = tex(vw, vh, GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE)
		deblockTmp = tex(vw, vh, GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE)
		bwdS = tex(l1w, l1h, GL_RG16F, GL_RG, GL_HALF_FLOAT)
		thumbTex = tex(thumbW, thumbH, GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE)
		ambTex = tex(AMB_W, AMB_H, GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE)
		adaptMid = tex(ADAPT_MID_W, ADAPT_MID_H, GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE)
		adaptTex = tex(ADAPT_W, ADAPT_H, GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE)
		adaptTmp = tex(ADAPT_W, ADAPT_H, GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE)
		monoTex = tex(vw, vh, GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE)
		for (i in 0..1) depthEma[i] = tex(DEPTH_W, DEPTH_H, GL_R16F, GL_RED, GL_HALF_FLOAT)
		depthTex = tex(DEPTH_W, DEPTH_H, GL_R16F, GL_RED, GL_HALF_FLOAT)
		val vao = IntArray(1); glGenVertexArrays(1, vao, 0); glBindVertexArray(vao[0])

		surfaceTexture = SurfaceTexture(oesTex)
		surfaceTexture.setDefaultBufferSize(vw, vh)
		surfaceTexture.setOnFrameAvailableListener({ onFrame() }, handler)
		inputSurface = Surface(surfaceTexture)
		Log.i(TAG, "listo: vídeo ${vw}x$vh, flujo ${l1w}x$l1h")
	}

	private fun program(fs: String): Int {
		fun shader(type: Int, src: String): Int {
			val s = glCreateShader(type)
			glShaderSource(s, src); glCompileShader(s)
			val ok = IntArray(1); glGetShaderiv(s, GL_COMPILE_STATUS, ok, 0)
			check(ok[0] != 0) { "shader: " + glGetShaderInfoLog(s) }
			return s
		}
		val p = glCreateProgram()
		glAttachShader(p, shader(GL_VERTEX_SHADER, VS)); glAttachShader(p, shader(GL_FRAGMENT_SHADER, fs))
		glLinkProgram(p)
		val ok = IntArray(1); glGetProgramiv(p, GL_LINK_STATUS, ok, 0)
		check(ok[0] != 0) { "link: " + glGetProgramInfoLog(p) }
		return p
	}

	private fun tex(w: Int, h: Int, internal: Int, format: Int, type: Int): Int {
		val t = IntArray(1); glGenTextures(1, t, 0)
		glBindTexture(GL_TEXTURE_2D, t[0])
		glTexImage2D(GL_TEXTURE_2D, 0, internal, w, h, 0, format, type, null)
		glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR)
		glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
		glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
		glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
		val f = IntArray(1); glGenFramebuffers(1, f, 0)
		glBindFramebuffer(GL_FRAMEBUFFER, f[0])
		glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, t[0], 0)
		check(glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE) { "FBO incompleto (formato $internal)" }
		fbos[t[0]] = f[0]
		return t[0]
	}

	// ---------------------------------------------------------------- utilidades de dibujo
	private fun target(texId: Int, w: Int, h: Int) { glBindFramebuffer(GL_FRAMEBUFFER, fbos[texId]!!); glViewport(0, 0, w, h) }
	private fun bind(p: Int, unit: Int, name: String, texId: Int) {
		glActiveTexture(GL_TEXTURE0 + unit); glBindTexture(GL_TEXTURE_2D, texId)
		glUniform1i(glGetUniformLocation(p, name), unit)
	}
	private fun draw() = glDrawArrays(GL_TRIANGLES, 0, 3)

	private fun pyramid(s: Slot) {
		glUseProgram(pLuma4); target(s.l1, l1w, l1h)
		bind(pLuma4, 0, "src", s.frame); glUniform2f(glGetUniformLocation(pLuma4, "srcTexel"), 1f / vw, 1f / vh); draw()
		glUseProgram(pCopy)
		target(s.l2, l2w, l2h); bind(pCopy, 0, "src", s.l1); draw()
		target(s.l3, l3w, l3h); bind(pCopy, 0, "src", s.l2); draw()
	}

	/** gx, gy: movimiento global de cámara de A a B en celdas de 1/16 (0,0 si no hay giro). */
	private fun flow(a: Slot, b: Slot, out: IntArray, gx: Float, gy: Float) {
		val la = intArrayOf(a.l1, a.l2, a.l3); val lb = intArrayOf(b.l1, b.l2, b.l3)
		val w = intArrayOf(l1w, l2w, l3w); val h = intArrayOf(l1h, l2h, l3h)
		glUseProgram(pFlow)
		fun pass(level: Int, dst: Int, prev: Int?, prevScale: Float, r: Int, step: Float) {
			target(dst, w[level], h[level])
			bind(pFlow, 0, "A", la[level]); bind(pFlow, 1, "B", lb[level]); bind(pFlow, 2, "prevFlow", prev ?: flowTmp)   // nunca la misma textura que el destino
			glUniform1i(glGetUniformLocation(pFlow, "usePrev"), if (prev != null) 1 else 0)
			glUniform1f(glGetUniformLocation(pFlow, "prevScale"), prevScale)
			glUniform2f(glGetUniformLocation(pFlow, "texel"), 1f / w[level], 1f / h[level])
			glUniform1i(glGetUniformLocation(pFlow, "R"), r)
			glUniform1f(glGetUniformLocation(pFlow, "stepSz"), step)
			val useG = level == 2 && (abs(gx) > 4f || abs(gy) > 4f)
			glUniform1i(glGetUniformLocation(pFlow, "useG"), if (useG) 1 else 0)
			glUniform2f(glGetUniformLocation(pFlow, "gshift"), gx, gy)
			draw()
		}
		// 1/16: ±8 celdas alrededor de 0 y, si hay giro de cámara, ±6 alrededor del movimiento global
		pass(2, out[2], null, 1f, 8, 1f)
		pass(1, out[1], out[2], 2f, 2, 1f)        // 1/8
		pass(0, flowTmp, out[1], 2f, 2, 1f)       // 1/4
		pass(0, out[0], flowTmp, 1f, 1, 0.5f)     // 1/4, refinado a medio píxel
	}

	private fun smooth(src: Int, luma: Int, dst: Int) {
		glUseProgram(pMedian); target(medTmp, l1w, l1h)
		bind(pMedian, 0, "flow", src)
		glUniform2f(glGetUniformLocation(pMedian, "texel"), 1f / l1w, 1f / l1h); draw()
		glUseProgram(pSmooth); target(dst, l1w, l1h)
		bind(pSmooth, 0, "flow", medTmp); bind(pSmooth, 1, "luma", luma)
		glUniform2f(glGetUniformLocation(pSmooth, "texel"), 1f / l1w, 1f / l1h); draw()
	}

	private fun toWindow() {
		glBindFramebuffer(GL_FRAMEBUFFER, 0)
		glViewport(0, 0, outW, outH)
	}

	// ---------------------------------------------------------------- capturas de diagnóstico
	/** Nº de fotogramas presentados que quedan por capturar (entrada de la PS5 + salida procesada). */
	@Volatile var captureRemaining = 0
	@Volatile var captureDir: java.io.File? = null
	private var captureSeq = 0

	private fun captureIfRequested(frameTex: Int) {
		val dir = captureDir ?: return
		if (captureRemaining <= 0) return
		captureRemaining--
		val n = captureSeq++
		val kind = if (frameTex == midTex) "generado" else "real"
		// salida tal como va a las gafas (lo que acaba de dibujarse en la ventana)
		val out = ByteBuffer.allocateDirect(outW * outH * 4).order(ByteOrder.nativeOrder())
		glReadPixels(0, 0, outW, outH, GL_RGBA, GL_UNSIGNED_BYTE, out)
		// entrada: el fotograma antes de cualquier procesado (para los generados, el interpolado sin color)
		val inp = ByteBuffer.allocateDirect(vw * vh * 4).order(ByteOrder.nativeOrder())
		glBindFramebuffer(GL_FRAMEBUFFER, fbos[frameTex]!!)
		glReadPixels(0, 0, vw, vh, GL_RGBA, GL_UNSIGNED_BYTE, inp)
		glBindFramebuffer(GL_FRAMEBUFFER, 0)
		val ow = outW; val oh = outH; val iw = vw; val ih = vh
		Thread {
			try {
				dir.mkdirs()
				fun save(buf: ByteBuffer, w: Int, h: Int, name: String) {
					buf.rewind()
					val bmp = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
					bmp.copyPixelsFromBuffer(buf)
					java.io.File(dir, name).outputStream().use { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
				}
				save(out, ow, oh, "cap_%02d_%s_salida.png".format(n, kind))
				save(inp, iw, ih, "cap_%02d_%s_entrada.png".format(n, kind))
				Log.i(TAG, "captura $n ($kind) guardada")
			} catch (e: Throwable) { Log.w(TAG, "captura", e) }
		}.start()
	}

	/** Solo pruebas: esperar a la GPU en cada presentación y medir cuánto tarda (media en [avgPresentMs]). */
	@Volatile var measureGpu = false
	@Volatile var avgPresentMs = 0.0; private set
	private var presentSamples = 0

	private fun present(frameTex: Int) {
		val t0 = if (measureGpu) { glFinish(); System.nanoTime() } else 0L
		// FSR cuando la salida (por ojo, en lado a lado) es claramente mayor que el vídeo:
		// ventana 2D grande, o pantalla de cine a 1440p/4K por ojo (ajuste «Resolución de la pantalla de cine»)
		val eyeOutW = if (sbs) outW / 2 else outW
		if (eyeOutW > vw * 1.1f) presentFsr(frameTex) else presentDirect(frameTex)
		if (measureGpu) {
			glFinish()
			val ms = (System.nanoTime() - t0) / 1e6
			presentSamples++
			avgPresentMs += (ms - avgPresentMs) / presentSamples
		}
		if (captureRemaining > 0) captureIfRequested(frameTex)
		EGL14.eglSwapBuffers(display, window)
		totalPresented++
		lastPresentAt = SystemClock.elapsedRealtime()
	}

	/** Mapa de brillo local del fotograma que se va a mostrar: 1080p → 256x144 → 64x36 → desenfoque. */
	private fun buildAdapt(frameTex: Int) {
		if (shadowLevel <= 0) return
		glUseProgram(pAdaptDown)
		target(adaptMid, ADAPT_MID_W, ADAPT_MID_H); bind(pAdaptDown, 0, "src", frameTex)
		glUniform2f(glGetUniformLocation(pAdaptDown, "cell"), 1f / ADAPT_MID_W, 1f / ADAPT_MID_H); draw()
		target(adaptTmp, ADAPT_W, ADAPT_H); bind(pAdaptDown, 0, "src", adaptMid)
		glUniform2f(glGetUniformLocation(pAdaptDown, "cell"), 1f / ADAPT_W, 1f / ADAPT_H); draw()
		glUseProgram(pAdaptBlur)
		target(adaptTex, ADAPT_W, ADAPT_H); bind(pAdaptBlur, 0, "src", adaptTmp)
		glUniform2f(glGetUniformLocation(pAdaptBlur, "texel"), 1f / ADAPT_W, 1f / ADAPT_H); draw()
	}

	private fun setGrading(p: Int) {
		bind(p, 4, "adaptMap", adaptTex)
		glUniform1f(glGetUniformLocation(p, "sceneMean"), sceneMean)
		glUniform1f(glGetUniformLocation(p, "maxGain"), SHADOW_MAX_GAIN[shadowLevel.coerceIn(0, SHADOW_LEVELS - 1)])
		glUniform1f(glGetUniformLocation(p, "expandRange"), if (rangeExpanded) 1f else 0f)
		glUniform1f(glGetUniformLocation(p, "vivid"), colorMode * 0.5f)
		glUniform1f(glGetUniformLocation(p, "shadowGamma"), SHADOW_GAMMA[shadowLevel.coerceIn(0, SHADOW_LEVELS - 1)])
		glUniform1f(glGetUniformLocation(p, "deband"), debandLevel * 0.5f)
		glUniform2f(glGetUniformLocation(p, "srcTexel"), 1f / vw, 1f / vh)
	}

	/** Resolución nativa: limpieza de compresión (pasada propia) → nitidez CAS + color en pantalla. */
	private fun presentDirect(frameTex: Int) {
		buildAdapt(frameTex)
		var srcTex = frameTex
		if (debandLevel > 0) {
			// limpieza en su propia pasada, antes del enfoque
			glUseProgram(pClean); target(fsrPrepTex, vw, vh); bind(pClean, 0, "src", frameTex)
			glUniform2f(glGetUniformLocation(pClean, "srcTexel"), 1f / vw, 1f / vh)
			glUniform1f(glGetUniformLocation(pClean, "strength"), debandLevel * 0.5f)
			glUniform1f(glGetUniformLocation(pClean, "darkGain"), SHADOW_MAX_GAIN[shadowLevel.coerceIn(0, SHADOW_LEVELS - 1)])
			glUniform1f(glGetUniformLocation(pClean, "expandRange"), if (rangeExpanded) 1f else 0f)
			draw()
			srcTex = fsrPrepTex
		}
		val stereo = sbs && stereoLevel > 0
		if (stereo) target(monoTex, vw, vh) else toWindow()
		glUseProgram(pPresent); bind(pPresent, 0, "src", srcTex)
		setGrading(pPresent)
		glUniform1f(glGetUniformLocation(pPresent, "deband"), 0f)   // ya limpiado en su pasada
		glUniform1f(glGetUniformLocation(pPresent, "sharp"), sharpLevel * 0.5f)
		glUniform1f(glGetUniformLocation(pPresent, "flipY"), if (flipY) 1f else 0f)
		when {
			stereo -> { draw(); presentStereo() }
			sbs -> {
				// Sin 3D: la misma imagen en las dos mitades
				val eyeW = outW / 2
				glViewport(0, 0, eyeW, outH); draw()
				glViewport(eyeW, 0, eyeW, outH); draw()
			}
			else -> draw()
		}
		if (!stereo) depthFresh = true
	}

	/** 3D: estima la profundidad de la imagen ya procesada ([src]) y pinta una vista por ojo. */
	private fun presentStereo(src: Int = monoTex) {
		// 1) profundidad nueva mezclada con la anterior (sin parpadeos), luego desenfocada
		val prev = depthEma[depthEmaIdx]; val cur = depthEma[1 - depthEmaIdx]; depthEmaIdx = 1 - depthEmaIdx
		glUseProgram(pDepth); target(cur, DEPTH_W, DEPTH_H)
		bind(pDepth, 0, "src", src); bind(pDepth, 1, "prev", prev)
		glUniform2f(glGetUniformLocation(pDepth, "cell"), 1f / DEPTH_W, 1f / DEPTH_H)
		glUniform1f(glGetUniformLocation(pDepth, "imageUpIsY"), if (flipY) 0f else 1f)
		glUniform1f(glGetUniformLocation(pDepth, "blend"), if (depthFresh) 1f else 0.12f)
		draw()
		depthFresh = false
		glUseProgram(pDepthBlur); target(depthTex, DEPTH_W, DEPTH_H); bind(pDepthBlur, 0, "src", cur)
		glUniform2f(glGetUniformLocation(pDepthBlur, "texel"), 1f / DEPTH_W, 1f / DEPTH_H)
		draw()
		// 2) separación máxima entre ojos: 2,5 cm (suave) o 4,5 cm (intenso) sobre la pantalla real,
		//    siempre por debajo de la distancia entre pupilas (~6,3 cm) para no forzar la vista
		val maxDisparityM = if (stereoLevel >= 2) 0.045f else 0.025f
		val shift = maxDisparityM / (2f * 0.8f * screenWidthM.coerceAtLeast(1f))
		toWindow()
		glUseProgram(pStereo); bind(pStereo, 0, "src", src); bind(pStereo, 1, "depth", depthTex)
		val eyeW = outW / 2
		glViewport(0, 0, eyeW, outH)
		glUniform1f(glGetUniformLocation(pStereo, "shift"), shift); draw()          // ojo izquierdo
		glViewport(eyeW, 0, eyeW, outH)
		glUniform1f(glGetUniformLocation(pStereo, "shift"), -shift); draw()         // ojo derecho
	}

	private fun freeTex(t: Int) {
		if (t == 0) return
		fbos.remove(t)?.let { glDeleteFramebuffers(1, intArrayOf(it), 0) }
		glDeleteTextures(1, intArrayOf(t), 0)
	}

	/** AMD FSR 1.0 completo (preparación → EASU → RCAS). En lado a lado (cine) se escala un ojo y se pinta en los dos. */
	private fun presentFsr(frameTex: Int) {
		val eyeW = if (sbs) outW / 2 else outW
		val stereo = sbs && stereoLevel > 0
		if (fsrUpW != eyeW || fsrUpH != outH) {
			freeTex(fsrUpTex); freeTex(fsrSharpTex); fsrSharpTex = 0
			fsrUpTex = tex(eyeW, outH, GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE)
			fsrUpW = eyeW; fsrUpH = outH
		}
		if (stereo && fsrSharpTex == 0) fsrSharpTex = tex(eyeW, outH, GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE)
		// 1) limpieza + color a la resolución del vídeo
		buildAdapt(frameTex)
		glUseProgram(pFsrPrep); target(fsrPrepTex, vw, vh); bind(pFsrPrep, 0, "src", frameTex)
		setGrading(pFsrPrep)
		glUniform1f(glGetUniformLocation(pFsrPrep, "sharp"), sharpLevel * 0.5f)
		draw()
		// 2) EASU: escalado con reconstrucción de bordes
		glUseProgram(pFsrEasu); target(fsrUpTex, eyeW, outH); bind(pFsrEasu, 0, "src", fsrPrepTex)
		glUniform2f(glGetUniformLocation(pFsrEasu, "srcSize"), vw.toFloat(), vh.toFloat())
		draw()
		// 3) RCAS: nitidez robusta a la resolución final
		glUseProgram(pFsrRcas); bind(pFsrRcas, 0, "src", fsrUpTex)
		// Nitidez: no / media (0,5 paradas) / alta (0 paradas = máximo de AMD)
		val sharpness = when (sharpLevel) { 0 -> 0f; 1 -> 0.7071f; else -> 1f }
		glUniform1f(glGetUniformLocation(pFsrRcas, "sharpness"), sharpness)
		glUniform1f(glGetUniformLocation(pFsrRcas, "flipY"), if (flipY) 1f else 0f)
		val origin = glGetUniformLocation(pFsrRcas, "origin")
		glUniform2f(origin, 0f, 0f)
		when {
			stereo -> {
				// imagen final de un ojo (ya girada, como monoTex) → profundidad y una vista por ojo
				target(fsrSharpTex, eyeW, outH); draw()
				presentStereo(fsrSharpTex)
			}
			sbs -> {
				toWindow()
				glViewport(0, 0, eyeW, outH); draw()
				glViewport(eyeW, 0, eyeW, outH); glUniform2f(origin, eyeW.toFloat(), 0f); draw()
			}
			else -> { toWindow(); draw() }
		}
		if (!stereo) depthFresh = true
	}

	private fun computeFlows() {
		val a = slots[aIdx]; val b = slots[bIdx]
		flow(a, b, flowF, globalDx, globalDy); flow(b, a, flowB, -globalDx, -globalDy)
		smooth(flowF[0], a.l1, fwdS); smooth(flowB[0], b.l1, bwdS)
	}

	/** Fotogramas generados descartados por estar rotos (se repitió el real en su lugar). */
	@Volatile var totalRejected = 0L; private set

	/** ¿Encaja el fotograma generado? Lee el error de encaje a 1/16 y cuenta las zonas que no cuadran. */
	private fun interpolationOk(a: Slot, b: Slot): Boolean {
		glUseProgram(pErr); target(thumbTex, thumbW, thumbH)
		bind(pErr, 0, "A", a.l3); bind(pErr, 1, "B", b.l3); bind(pErr, 2, "fwd", fwdS)
		glUniform2f(glGetUniformLocation(pErr, "flowToUv"), 1f / l1w, 1f / l1h)
		draw()
		thumbBuf.clear()
		glReadPixels(0, 0, thumbW, thumbH, GL_RGBA, GL_UNSIGNED_BYTE, thumbBuf)
		val n = thumbW * thumbH
		var bad = 0
		for (i in 0 until n) {
			val e = thumbBuf.get(i * 4).toInt() and 0xFF
			val e0 = thumbBuf.get(i * 4 + 1).toInt() and 0xFF
			if (e > 16 && e > e0 / 2) bad++   // no encaja y mover no ha ayudado
		}
		lastBadFrac = bad.toFloat() / max(1, n)
		if (debugFlow) Log.i(TAG, "encaje: roto %.1f%% global (%.0f, %.0f)".format(lastBadFrac * 100, globalDx, globalDy))
		return lastBadFrac < 0.04f
	}
	@Volatile var lastBadFrac = 0f; private set
	@Volatile var debugFlow = false

	private fun presentInterpolated(t: Float = 0.5f, withFlow: Boolean = true) {
		val a = slots[aIdx]; val b = slots[bIdx]
		if (withFlow) computeFlows()
		if (!interpolationOk(a, b)) {
			// Estimación fallida (giro brusco): repetir el fotograma real anterior antes que mostrar uno roto
			present(a.frame)
			totalRejected++
			return
		}
		glUseProgram(pInterp); target(midTex, vw, vh)
		glUniform1f(glGetUniformLocation(pInterp, "tt"), t)
		bind(pInterp, 0, "FA", a.frame); bind(pInterp, 1, "FB", b.frame)
		bind(pInterp, 2, "fwd", fwdS); bind(pInterp, 3, "bwd", bwdS)
		glUniform2f(glGetUniformLocation(pInterp, "flowToUv"), 1f / l1w, 1f / l1h)
		draw()
		present(midTex)
		nGenerated++; totalGenerated++
	}

	/**
	 * ¿Es el fotograma de staging una repetición exacta del último único?
	 * Solo si NINGÚN píxel de la miniatura cambia de forma apreciable: los cambios pequeños
	 * (menús, cursor, HUD) cuentan como fotograma nuevo.
	 */
	private fun isDuplicate(s: Slot): Boolean {
		val n = readThumb(s)
		var maxDiff = 0
		for (i in 0 until n) {
			val v = thumbBuf.get(i * 4).toInt() and 0xFF
			val d = abs(v - (lastThumb[i].toInt() and 0xFF))
			if (d > maxDiff) maxDiff = d
			lastThumbScratch[i] = v.toByte()
		}
		// Red de seguridad: nunca más de ~50 ms sin enseñar algo nuevo
		val stale = SystemClock.elapsedRealtime() - lastPresentAt > 50
		diffHist[when { maxDiff <= 2 -> 0; maxDiff <= 5 -> 1; maxDiff <= 10 -> 2; maxDiff <= 20 -> 3; else -> 4 }]++
		val dup = haveB && maxDiff <= DUP_MAX_DIFF && !stale
		if (!dup) {
			// movimiento global de cámara entre el último único (lastThumb) y este (lastThumbScratch)
			estimateGlobalMotion(lastThumb, lastThumbScratch)
			System.arraycopy(lastThumbScratch, 0, lastThumb, 0, n)
		}
		return dup
	}

	/** Movimiento global de A a B en celdas de 1/16 (positivo = el contenido se desplaza hacia +x/+y en B). */
	@Volatile var globalDx = 0f; private set
	@Volatile var globalDy = 0f; private set

	/**
	 * Desplazamiento que mejor alinea toda la miniatura (120x68) de A con la de B: búsqueda gruesa a saltos
	 * de 2 celdas hasta ±20 en x y ±10 en y, y refinado de ±2. Al usar toda la imagen a la vez, un patrón
	 * repetido (ladrillos, ventanas) no la engaña como a una búsqueda local. Solo lo usa la fluidez como
	 * segundo punto de partida; si no hay giro claro, queda a 0.
	 */
	private fun estimateGlobalMotion(a: ByteArray, b: ByteArray) {
		val w = thumbW; val h = thumbH
		fun sad(dx: Int, dy: Int): Float {
			var s = 0L; var cnt = 0
			val y0 = max(0, -dy) + 2; val y1 = minOf(h, h - dy) - 2
			val x0 = max(0, -dx) + 2; val x1 = minOf(w, w - dx) - 2
			var y = y0
			while (y < y1) {
				var x = x0
				val ra = y * w; val rb = (y + dy) * w + dx
				while (x < x1) {
					s += abs((a[ra + x].toInt() and 0xFF) - (b[rb + x].toInt() and 0xFF)); cnt++
					x += 2
				}
				y += 2
			}
			return if (cnt < 200) Float.MAX_VALUE else s.toFloat() / cnt
		}
		// Mejor movimiento pequeño (±2 celdas): si ya encaja bien, no hay giro rápido y no se usa lo global
		var near = Float.MAX_VALUE
		for (ry in -2..2) for (rx in -2..2) { val c = sad(rx, ry); if (c < near) near = c }
		var best = Float.MAX_VALUE; var bx = 0; var by = 0
		val zero = near
		var dy = -10
		while (dy <= 10) { var dx = -20; while (dx <= 20) { val c = sad(dx, dy); if (c < best) { best = c; bx = dx; by = dy }; dx += 2 }; dy += 2 }
		val cx = bx; val cy = by
		for (ry in -2..2) for (rx in -2..2) { val c = sad(cx + rx, cy + ry); if (c < best) { best = c; bx = cx + rx; by = cy + ry } }
		// Solo si alinear lejos es claramente mejor que cualquier movimiento pequeño (evita coincidencias
		// falsas con estructuras repetidas: fachadas, vallas, baldosas)
		if (best < zero * 0.6f && (abs(bx) > 3 || abs(by) > 3)) { globalDx = bx.toFloat(); globalDy = by.toFloat() }
		else { globalDx = 0f; globalDy = 0f }
	}
	private val diffHist = IntArray(5)

	/** true = se está expandiendo el rango limitado 16-235 a 0-255 (colores lavados corregidos). */
	@Volatile var rangeExpanded = false; private set
	private var windowDarkest = 255
	private var sessionDarkest = 255
	private var rangeWindows = 0

	/** Lee la miniatura de luminancia (cruda) y actualiza la decisión de rango. Devuelve el nº de píxeles leídos. */
	private fun readThumb(s: Slot): Int {
		val n = thumbW * thumbH
		glUseProgram(pCopy); target(thumbTex, thumbW, thumbH); bind(pCopy, 0, "src", s.l3); draw()
		thumbBuf.clear()
		glReadPixels(0, 0, thumbW, thumbH, GL_RGBA, GL_UNSIGNED_BYTE, thumbBuf)
		var logSum = 0.0
		for (i in 0 until n) {
			val v = thumbBuf.get(i * 4).toInt() and 0xFF
			if (v < windowDarkest) windowDarkest = v
			logSum += LOG_LUT[v]
		}
		// Media logarítmica (la de los motores de juego): una farola o el cielo no engañan a la medida
		updateExposure((Math.exp(logSum / max(1, n)) - 0.02).toFloat().coerceAtLeast(0f))
		return n
	}

	/** Ganancia de exposición global aproximada (solo para las estadísticas; la local la calcula el shader). */
	@Volatile var exposureGain = 1f; private set
	private var sceneMean = 0.2f
	private val LOG_LUT = DoubleArray(256) { Math.log(it / 255.0 + 0.02) }
	private var lastExposureNs = 0L

	/** Exposición automática: escena oscura → más ganancia, con un máximo según el nivel de sombras. */
	private fun updateExposure(mean: Float) {
		val now = System.nanoTime()
		val dt = if (lastExposureNs == 0L) 1f else ((now - lastExposureNs) / 1e9f).coerceIn(0f, 1f)
		lastExposureNs = now
		sceneMean += (mean - sceneMean) * (1f - Math.exp(-dt / 0.6).toFloat())   // adaptación suave (~0,6 s)
		val maxGain = SHADOW_MAX_GAIN[shadowLevel.coerceIn(0, SHADOW_LEVELS - 1)]
		val want = Math.pow((0.20f / sceneMean.coerceAtLeast(0.004f)).toDouble(), 0.75).toFloat()
		exposureGain = want.coerceIn(1f, maxGain)
	}

	private fun updateRange() {
		rangeWindows++
		if (windowDarkest < sessionDarkest) sessionDarkest = windowDarkest
		// Con imagen de verdad (≥15 s), si nunca hay negros por debajo de ~13 el vídeo llega en rango limitado sin expandir.
		if (sessionDarkest < 10) rangeExpanded = false
		else if (rangeWindows >= 3 && sessionDarkest >= 13) rangeExpanded = true
		windowDarkest = 255
	}
	private val lastThumbScratch = ByteArray(max(1, videoWidth / 16) * max(1, videoHeight / 16) + 16)

	/**
	 * Luz ambiente: reduce el fotograma a 64x36 y saca el color medio del tercio izquierdo, el centro y el
	 * tercio derecho. Los bordes pesan más (es la luz que «sale» de la pantalla hacia las paredes).
	 */
	private fun sampleAmbient(frameTex: Int) {
		glUseProgram(pCopy); target(ambTex, AMB_W, AMB_H); bind(pCopy, 0, "src", frameTex); draw()
		ambBuf.clear()
		glReadPixels(0, 0, AMB_W, AMB_H, GL_RGBA, GL_UNSIGNED_BYTE, ambBuf)
		val sum = Array(3) { DoubleArray(4) }   // r, g, b, peso
		for (y in 0 until AMB_H) for (x in 0 until AMB_W) {
			val i = (y * AMB_W + x) * 4
			val zone = when { x < AMB_W / 3 -> 0; x >= AMB_W * 2 / 3 -> 2; else -> 1 }
			val edge = 1.0 + 2.0 * abs(x - (AMB_W - 1) / 2.0) / (AMB_W / 2.0)
			val s = sum[zone]
			s[0] += (ambBuf.get(i).toInt() and 0xFF) * edge
			s[1] += (ambBuf.get(i + 1).toInt() and 0xFF) * edge
			s[2] += (ambBuf.get(i + 2).toInt() and 0xFF) * edge
			s[3] += edge
		}
		fun rgb(s: DoubleArray) = (0xFF shl 24) or ((s[0] / s[3]).toInt() shl 16) or ((s[1] / s[3]).toInt() shl 8) or (s[2] / s[3]).toInt()
		AmbientLight.publish(rgb(sum[0]), rgb(sum[1]), rgb(sum[2]))
	}

	// ---------------------------------------------------------------- bucle por fotograma
	private fun onFrame() {
		try {
			surfaceTexture.updateTexImage()
			surfaceTexture.getTransformMatrix(stMatrix)
			nDecoded++
			val staging = slots[stagingIdx]
			// con la limpieza activada, el fotograma pasa antes por el filtro antibloques (decodificado → deblockTmp → slot)
			val deblock = debandLevel > 0 && deblockEnabled
			glUseProgram(pOes); target(if (deblock) deblockTmp else staging.frame, vw, vh)
			glActiveTexture(GL_TEXTURE0); glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
			glUniform1i(glGetUniformLocation(pOes, "src"), 0)
			glUniformMatrix4fv(glGetUniformLocation(pOes, "st"), 1, false, stMatrix, 0)
			// HDR: se comprueba cada ~0,5 s (el formato solo cambia al empezar o si la PS5 cambia de modo)
			if (nDecoded % 30 == 1) {
				val m = if (forceHdr >= 0) forceHdr else try { VideoColor.hdrMode() } catch (e: Throwable) { 0 }
				if (m != hdrMode) { hdrMode = m; Log.i(TAG, "vídeo " + arrayOf("SDR", "HDR10 (PQ)", "HLG")[m]) }
			}
			glUniform1i(glGetUniformLocation(pOes, "hdr"), hdrMode)
			glUniform1f(glGetUniformLocation(pOes, "refWhite"), hdrRefWhite)
			draw()
			if (deblock) {
				glUseProgram(pDeblock); target(staging.frame, vw, vh); bind(pDeblock, 0, "src", deblockTmp)
				glUniform1f(glGetUniformLocation(pDeblock, "strength"), debandLevel * 0.5f)
				glUniform1f(glGetUniformLocation(pDeblock, "expandRange"), if (rangeExpanded) 1f else 0f)
				draw()
			}
			if (ambientEnabled && nDecoded % 4 == 0) sampleAmbient(staging.frame)

			if (!interpolate) {
				// paso directo, sin descartar nada
				if (pendingB) { handler.removeCallbacks(presentB); pendingB = false }
				haveA = false; haveB = false
				addedDelayMs = 0.0
				if (nDecoded % 6 == 0) { pyramid(staging); readThumb(staging) }
				present(staging.frame)
				updateStats()
				return
			}

			pyramid(staging)
			if (isDuplicate(staging)) { updateStats(); return }

			val now = SystemClock.elapsedRealtime()
			val interval = if (lastUniqueAt == 0L) 33.3 else (now - lastUniqueAt).toDouble()
			lastUniqueAt = now
			if (interval < 100) intervalEma = intervalEma * 0.8 + interval * 0.2
			nUnique++; totalUnique++

			// Si B estaba esperando su turno, se muestra ya
			if (pendingB) { handler.removeCallbacks(presentB); pendingB = false; present(slots[bIdx].frame) }

			// rotar: A <- B, B <- staging, staging <- antiguo A
			val oldA = aIdx
			aIdx = bIdx; bIdx = stagingIdx; stagingIdx = oldA
			haveA = haveB; haveB = true

			val lowRate = intervalEma in 24.0..50.0 && interval < 70
			if (haveA && lowRate) {
				val t0 = SystemClock.elapsedRealtime()
				presentInterpolated()
				val spent = SystemClock.elapsedRealtime() - t0
				gpuMs = gpuMs * 0.9 + spent * 0.1
				addedDelayMs = intervalEma / 2
				pendingB = true
				handler.postDelayed(presentB, (intervalEma / 2 - spent).toLong().coerceIn(0, 25))
			} else {
				addedDelayMs = 0.0
				present(slots[bIdx].frame)
			}
			updateStats()
		} catch (e: Throwable) {
			Log.e(TAG, "fallo en el fotograma; se desactiva la interpolación", e)
			interpolate = false
		}
	}

	private fun updateStats() {
		val now = SystemClock.elapsedRealtime()
		if (now - statsAt < 5000) return
		val s = (now - statsAt) / 1000.0
		statusText = "decodificados %.0f fps · únicos %.0f fps · generados %.0f fps · intervalo %.1f ms · difs[≤2,≤5,≤10,≤20,>20]=%s · gpu %.1f ms"
			.format(nDecoded / s, nUnique / s, nGenerated / s, intervalEma, diffHist.joinToString("/"), gpuMs)
		diffHist.fill(0)
		val dark = windowDarkest
		updateRange()
		statusText += " · negro más oscuro %d (sesión %d) · color %s · exposición ×%.2f · descartados %d (último %.0f%% roto)".format(dark, sessionDarkest, if (rangeExpanded) "CORREGIDO" else "original", exposureGain, totalRejected, lastBadFrac * 100)
		Log.i(TAG, statusText)
		nDecoded = 0; nUnique = 0; nGenerated = 0; statsAt = now
	}
}
