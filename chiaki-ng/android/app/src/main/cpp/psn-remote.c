// Quest Play – registro de la consola por la cuenta PSN, sin PIN.
//
// Es el mismo camino que usa el PS Remote Play oficial cuando la consola es de tu misma cuenta:
// una sesión «holepunch» por los servidores de PSN abre un canal RUDP con la consola y el registro
// (chiaki_regist con holepunch_info) viaja por ahí, cifrado con datos de la sesión en lugar del PIN.
// La librería de chiaki-ng ya lo implementa (lib/src/remote/holepunch.c, session.c → auto_regist);
// aquí solo se expone a Kotlin para hacerlo en una pantalla aparte, sin abrir una sesión de juego.

#include <jni.h>
#include <string.h>
#include <stdlib.h>
#include <stdio.h>

#include <chiaki/common.h>
#include <chiaki/log.h>
#include <chiaki/regist.h>
#include <chiaki/thread.h>
#include <chiaki/remote/holepunch.h>
#include <chiaki/remote/rudp.h>

#include "log.h"

#define E (*env)
#define PSN_FCN(name) Java_com_metallic_chiaki_psn_PsnNative_##name
#define LIB_PACKAGE "com/metallic/chiaki/lib"

jobject jnistr_from_ascii(JNIEnv *env, const char *str);   // chiaki-jni.c

static jbyteArray bytes(JNIEnv *env, const uint8_t *buf, size_t size)
{
	jbyteArray r = E->NewByteArray(env, (jsize)size);
	E->SetByteArrayRegion(env, r, 0, (jsize)size, (const jbyte *)buf);
	return r;
}

static void hex(char *out, const uint8_t *in, size_t n)
{
	static const char d[] = "0123456789abcdef";
	for(size_t i = 0; i < n; i++)
	{
		out[i * 2] = d[in[i] >> 4];
		out[i * 2 + 1] = d[in[i] & 0xf];
	}
	out[n * 2] = '\0';
}

static int unhex(uint8_t *out, size_t n, const char *in)
{
	if(!in || strlen(in) != n * 2)
		return 0;
	for(size_t i = 0; i < n; i++)
	{
		unsigned v;
		if(sscanf(in + i * 2, "%2x", &v) != 1)
			return 0;
		out[i] = (uint8_t)v;
	}
	return 1;
}

static void init_log(ChiakiLog *log)
{
	android_chiaki_file_log_init(log, CHIAKI_LOG_ALL & ~CHIAKI_LOG_VERBOSE, NULL);
}

JNIEXPORT jstring JNICALL PSN_FCN(generateDuid)(JNIEnv *env, jclass cls)
{
	char duid[CHIAKI_DUID_STR_SIZE];
	size_t size = sizeof(duid);
	if(chiaki_holepunch_generate_client_device_uid(duid, &size) != CHIAKI_ERR_SUCCESS)
		return NULL;
	return E->NewStringUTF(env, duid);
}

/** Consolas de la cuenta: cada elemento es «nombre\tduid-hex\t1|0 (uso a distancia activado)». */
JNIEXPORT jobjectArray JNICALL PSN_FCN(listDevices)(JNIEnv *env, jclass cls, jstring token_j, jboolean ps5)
{
	ChiakiLog log;
	init_log(&log);
	const char *token = E->GetStringUTFChars(env, token_j, NULL);
	ChiakiHolepunchDeviceInfo *devices = NULL;
	size_t count = 0;
	ChiakiErrorCode err = chiaki_holepunch_list_devices(token,
			ps5 ? CHIAKI_HOLEPUNCH_CONSOLE_TYPE_PS5 : CHIAKI_HOLEPUNCH_CONSOLE_TYPE_PS4, &devices, &count, &log);
	E->ReleaseStringUTFChars(env, token_j, token);
	if(err != CHIAKI_ERR_SUCCESS)
	{
		CHIAKI_LOGE(&log, "PSN: no se pudo listar las consolas: %s", chiaki_error_string(err));
		return NULL;
	}
	jobjectArray out = E->NewObjectArray(env, (jsize)count, E->FindClass(env, "java/lang/String"), NULL);
	for(size_t i = 0; i < count; i++)
	{
		char duid[sizeof(devices[i].device_uid) * 2 + 1];
		hex(duid, devices[i].device_uid, sizeof(devices[i].device_uid));
		char line[sizeof(devices[i].device_name) + sizeof(duid) + 8];
		char name[sizeof(devices[i].device_name) + 1];
		memcpy(name, devices[i].device_name, sizeof(devices[i].device_name));
		name[sizeof(devices[i].device_name)] = '\0';
		snprintf(line, sizeof(line), "%s\t%s\t%d", name, duid, devices[i].remoteplay_enabled ? 1 : 0);
		jobject s = jnistr_from_ascii(env, line);
		E->SetObjectArrayElement(env, out, (jsize)i, s);
		E->DeleteLocalRef(env, s);
	}
	chiaki_holepunch_free_device_list(&devices);
	return out;
}

typedef struct
{
	ChiakiMutex mutex;
	ChiakiCond cond;
	int done;        // 0 en curso · 1 éxito · -1 fallo
	ChiakiRegisteredHost host;
} RegistWait;

static void regist_cb(ChiakiRegistEvent *event, void *user)
{
	RegistWait *w = user;
	chiaki_mutex_lock(&w->mutex);
	if(event->type == CHIAKI_REGIST_EVENT_TYPE_FINISHED_SUCCESS && event->registered_host)
	{
		w->host = *event->registered_host;
		w->done = 1;
	}
	else
		w->done = -1;
	chiaki_mutex_unlock(&w->mutex);
	chiaki_cond_signal(&w->cond);
}

static bool regist_done(void *user) { return ((RegistWait *)user)->done != 0; }

static volatile ChiakiHolepunchSession current_hs = NULL;

/** Cancela un registro en curso (desde otro hilo). */
JNIEXPORT void JNICALL PSN_FCN(cancel)(JNIEnv *env, jclass cls)
{
	ChiakiHolepunchSession hs = current_hs;
	if(hs)
		chiaki_holepunch_main_thread_cancel(hs, false);
}

/**
 * Registra la consola `duid_hex` de la cuenta del token. Bloquea (hasta ~40 s): llamar fuera del hilo
 * principal. Devuelve un RegistHost como el del registro con PIN, o null si falla.
 */
JNIEXPORT jobject JNICALL PSN_FCN(regist)(JNIEnv *env, jclass cls, jstring token_j, jstring duid_j, jboolean ps5, jbyteArray account_id_j)
{
	ChiakiLog log;
	init_log(&log);

	uint8_t duid[32];
	const char *duid_s = E->GetStringUTFChars(env, duid_j, NULL);
	int duid_ok = unhex(duid, sizeof(duid), duid_s);
	E->ReleaseStringUTFChars(env, duid_j, duid_s);
	if(!duid_ok || E->GetArrayLength(env, account_id_j) != CHIAKI_PSN_ACCOUNT_ID_SIZE)
	{
		CHIAKI_LOGE(&log, "PSN: duid o Account ID no válidos");
		return NULL;
	}

	const char *token = E->GetStringUTFChars(env, token_j, NULL);
	ChiakiHolepunchSession hs = chiaki_holepunch_session_init(token, &log);
	E->ReleaseStringUTFChars(env, token_j, token);
	if(!hs)
		return NULL;
	current_hs = hs;

	ChiakiRudp rudp = NULL;
	jobject result = NULL;
	ChiakiHolepunchConsoleType type = ps5 ? CHIAKI_HOLEPUNCH_CONSOLE_TYPE_PS5 : CHIAKI_HOLEPUNCH_CONSOLE_TYPE_PS4;
	ChiakiErrorCode err = chiaki_holepunch_upnp_discover(hs);
	if(err != CHIAKI_ERR_SUCCESS)
		CHIAKI_LOGW(&log, "PSN: sin UPnP (%s), sigo igualmente", chiaki_error_string(err));
	if((err = chiaki_holepunch_session_create(hs)) != CHIAKI_ERR_SUCCESS) { CHIAKI_LOGE(&log, "PSN: crear sesión: %s", chiaki_error_string(err)); goto out; }
	if((err = holepunch_session_create_offer(hs)) != CHIAKI_ERR_SUCCESS) { CHIAKI_LOGE(&log, "PSN: oferta: %s", chiaki_error_string(err)); goto out; }
	if((err = chiaki_holepunch_session_start(hs, duid, type)) != CHIAKI_ERR_SUCCESS) { CHIAKI_LOGE(&log, "PSN: iniciar sesión con la consola: %s", chiaki_error_string(err)); goto out; }
	if((err = chiaki_holepunch_session_punch_hole(hs, CHIAKI_HOLEPUNCH_PORT_TYPE_CTRL)) != CHIAKI_ERR_SUCCESS) { CHIAKI_LOGE(&log, "PSN: conexión de control: %s", chiaki_error_string(err)); goto out; }

	rudp = chiaki_rudp_init(chiaki_get_holepunch_sock(hs, CHIAKI_HOLEPUNCH_PORT_TYPE_CTRL), &log);
	if(!rudp) { CHIAKI_LOGE(&log, "PSN: RUDP no disponible"); goto out; }

	ChiakiHolepunchRegistInfo hinfo = chiaki_get_regist_info(hs);
	ChiakiRegistInfo info = { 0 };
	info.target = ps5 ? CHIAKI_TARGET_PS5_1 : CHIAKI_TARGET_PS4_10;
	info.holepunch_info = &hinfo;
	info.rudp = rudp;
	E->GetByteArrayRegion(env, account_id_j, 0, CHIAKI_PSN_ACCOUNT_ID_SIZE, (jbyte *)info.psn_account_id);

	RegistWait w = { 0 };
	chiaki_mutex_init(&w.mutex, false);
	chiaki_cond_init(&w.cond);
	ChiakiRegist regist;
	if(chiaki_regist_start(&regist, &log, &info, regist_cb, &w) == CHIAKI_ERR_SUCCESS)
	{
		chiaki_mutex_lock(&w.mutex);
		chiaki_cond_timedwait_pred(&w.cond, &w.mutex, 15000, regist_done, &w);
		chiaki_mutex_unlock(&w.mutex);
		chiaki_regist_stop(&regist);
		chiaki_regist_fini(&regist);
	}
	chiaki_cond_fini(&w.cond);
	chiaki_mutex_fini(&w.mutex);

	if(w.done == 1)
	{
		ChiakiRegisteredHost *h = &w.host;
		CHIAKI_LOGI(&log, "PSN: consola registrada sin PIN: %s", h->server_nickname);
		jclass target_class = E->FindClass(env, LIB_PACKAGE"/Target");
		jobject target = E->CallStaticObjectMethod(env, target_class,
				E->GetStaticMethodID(env, target_class, "fromValue", "(I)L"LIB_PACKAGE"/Target;"), (jint)h->target);
		jclass host_class = E->FindClass(env, LIB_PACKAGE"/RegistHost");
		jmethodID ctor = E->GetMethodID(env, host_class, "<init>",
				"(L"LIB_PACKAGE"/Target;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;[BLjava/lang/String;[BI[B)V");
		result = E->NewObject(env, host_class, ctor, target,
				jnistr_from_ascii(env, h->ap_ssid), jnistr_from_ascii(env, h->ap_bssid),
				jnistr_from_ascii(env, h->ap_key), jnistr_from_ascii(env, h->ap_name),
				bytes(env, h->server_mac, sizeof(h->server_mac)),
				jnistr_from_ascii(env, h->server_nickname),
				bytes(env, (const uint8_t *)h->rp_regist_key, sizeof(h->rp_regist_key)),
				(jint)h->rp_key_type,
				bytes(env, h->rp_key, sizeof(h->rp_key)));
	}
	else
		CHIAKI_LOGE(&log, "PSN: el registro no se completó");

out:
	current_hs = NULL;
	if(rudp)
		chiaki_rudp_fini(rudp);
	chiaki_holepunch_session_fini(hs);
	return result;
}
