// Quest Play – Xbox (xHome) por WebRTC nativo con libdatachannel.
//
// Protocolo de los canales de datos portado de Greenlight (MIT) tal como lo usa Veyra
// (src/xbox/WebRtcSession.cpp, include/veyra/xbox/Protocol.h). El vídeo H.264 va al mismo
// decodificador de baja latencia que la PS5 (video-decoder.c) y, por tanto, al mismo procesado en
// la GPU (fluidez, color, nitidez, modo cine). El audio Opus usa el decodificador y la salida de chiaki.
// La señalización (HTTP con los servidores de Xbox) la hace Kotlin (XboxApi).

#include <jni.h>
#include <android/log.h>

#include <rtc/rtc.hpp>

#include <atomic>
#include <chrono>
#include <condition_variable>
#include <cstring>
#include <deque>
#include <mutex>
#include <random>
#include <sstream>
#include <string>
#include <vector>

extern "C" {
#include <chiaki/log.h>
#include "video-decoder.h"
#include "audio-decoder.h"
#include "audio-output.h"
#include "log.h"
}

#define TAG "QuestPlayXbox"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)

namespace {

using Clock = std::chrono::steady_clock;

// ------------------------------------------------------------ utilidades
std::string uuid4()
{
	static thread_local std::mt19937_64 rng{std::random_device{}()};
	uint8_t b[16];
	for(int i = 0; i < 16; i += 8) { uint64_t r = rng(); std::memcpy(b + i, &r, 8); }
	b[6] = uint8_t((b[6] & 0x0F) | 0x40);
	b[8] = uint8_t((b[8] & 0x3F) | 0x80);
	static const char *hex = "0123456789abcdef";
	std::string s;
	for(int i = 0; i < 16; ++i)
	{
		if(i == 4 || i == 6 || i == 8 || i == 10) s += '-';
		s += hex[b[i] >> 4];
		s += hex[b[i] & 15];
	}
	return s;
}

std::string jsonEscape(const std::string &in)
{
	std::string out;
	for(char c : in)
	{
		switch(c)
		{
			case '"': out += "\\\""; break;
			case '\\': out += "\\\\"; break;
			case '\n': out += "\\n"; break;
			case '\r': out += "\\r"; break;
			case '\t': out += "\\t"; break;
			default: out += c;
		}
	}
	return out;
}

// Valor de un campo de texto en un JSON plano ("key":"valor"); suficiente para los mensajes del protocolo.
std::string jsonField(const std::string &json, const char *key)
{
	std::string pat = std::string("\"") + key + "\"";
	size_t p = json.find(pat);
	if(p == std::string::npos) return {};
	p = json.find(':', p + pat.size());
	if(p == std::string::npos) return {};
	p = json.find('"', p);
	if(p == std::string::npos) return {};
	std::string out;
	for(size_t i = p + 1; i < json.size(); i++)
	{
		if(json[i] == '\\' && i + 1 < json.size()) { out += json[++i]; continue; }
		if(json[i] == '"') break;
		out += json[i];
	}
	return out;
}

std::string message(const std::string &target, const std::string &contentJson)
{
	return "{\"type\":\"Message\",\"content\":\"" + jsonEscape(contentJson) + "\",\"id\":\"" + uuid4() +
		"\",\"target\":\"" + target + "\",\"cv\":\"\"}";
}

void put16(std::vector<uint8_t> &b, size_t at, uint16_t v) { b[at] = uint8_t(v); b[at + 1] = uint8_t(v >> 8); }
void put32(std::vector<uint8_t> &b, size_t at, uint32_t v) { for(int i = 0; i < 4; ++i) b[at + i] = uint8_t(v >> (8 * i)); }
void putDouble(std::vector<uint8_t> &b, size_t at, double v) { uint64_t u; std::memcpy(&u, &v, 8); for(int i = 0; i < 8; ++i) b[at + i] = uint8_t(u >> (8 * i)); }

enum : uint16_t { ReportGamepad = 2, ReportClientMetadata = 8, ReportServerMetadata = 16, ReportVibration = 128 };

uint32_t physicality(uint16_t buttons, int16_t lx, int16_t ly, int16_t rx, int16_t ry, uint16_t lt, uint16_t rt)
{
	static const struct { uint16_t b; uint32_t f; } map[] = {
		{256, 0x1}, {512, 0x2}, {1024, 0x4}, {2048, 0x8}, {4, 0x10}, {8, 0x20}, {16384, 0x40}, {32768, 0x80},
		{4096, 0x100}, {8192, 0x200}, {2, 0x400}, {16, 0x1000}, {32, 0x2000}, {64, 0x4000}, {128, 0x8000},
	};
	uint32_t bits = 0;
	for(auto &m : map) if(buttons & m.b) bits |= m.f;
	if(lt) bits |= 0x10000;
	if(rt) bits |= 0x20000;
	if(lx || ly) bits |= 0x40000 | 0x80000;
	if(rx || ry) bits |= 0x100000 | 0x200000;
	return bits;
}

std::string withoutCandidates(const std::string &sdp)
{
	std::istringstream in(sdp);
	std::string out, line;
	while(std::getline(in, line))
	{
		if(!line.empty() && line.back() == '\r') line.pop_back();
		if(line.rfind("a=candidate:", 0) == 0 || line == "a=end-of-candidates") continue;
		out += line + "\r\n";
	}
	return out;
}

// ------------------------------------------------------------ sesión
class XboxRtc
{
public:
	XboxRtc(int width, int height) : width_(width), height_(height)
	{
		android_chiaki_file_log_init(&log_, CHIAKI_LOG_ALL & ~CHIAKI_LOG_VERBOSE, nullptr);
		android_chiaki_video_decoder_init(&video_, &log_, width, height, CHIAKI_CODEC_H264);
		android_chiaki_audio_decoder_init(&audio_, &log_);
		audioOut_ = android_chiaki_audio_output_new(&log_);
		android_chiaki_audio_decoder_set_cb(&audio_, android_chiaki_audio_output_settings, android_chiaki_audio_output_frame, audioOut_);
		android_chiaki_audio_decoder_get_sink(&audio_, &audioSink_);
		origin_ = Clock::now();
	}

	~XboxRtc()
	{
		close();
		android_chiaki_video_decoder_fini(&video_);
		android_chiaki_audio_decoder_fini(&audio_);
		android_chiaki_audio_output_free(audioOut_);
		android_chiaki_file_log_fini(&log_);
	}

	void setSurface(JNIEnv *env, jobject surface) { android_chiaki_video_decoder_set_surface(&video_, env, surface); }

	// Crea la oferta y espera a reunir los candidatos. Devuelve JSON {"sdp":..., "candidates":[...]}.
	std::string createOffer()
	{
		rtc::Configuration config;
		config.iceServers.emplace_back("stun:stun.l.google.com:19302");
		config.disableAutoNegotiation = true;
		config.maxMessageSize = 256 * 1024;
		pc_ = std::make_shared<rtc::PeerConnection>(config);

		pc_->onStateChange([this](rtc::PeerConnection::State s) {
			LOGI("estado de conexión %d", int(s));
			if(s == rtc::PeerConnection::State::Connected) { connected_ = true; cv_.notify_all(); }
			if(s == rtc::PeerConnection::State::Failed || s == rtc::PeerConnection::State::Disconnected)
			{
				bool was = connected_.exchange(false);
				failed_ = true;
				cv_.notify_all();
				if(was && !closed_) pushEvent("ended:Se perdió la conexión con la consola");
			}
		});
		pc_->onGatheringStateChange([this](rtc::PeerConnection::GatheringState) { cv_.notify_all(); });

		rtc::Description::Audio audio("0", rtc::Description::Direction::SendRecv);
		audio.addOpusCodec(111, std::string("minptime=10;useinbandfec=1;stereo=1"));
		audioTrack_ = pc_->addTrack(audio);
		rtc::Description::Video video("1", rtc::Description::Direction::RecvOnly);
		video.addH264Codec(102, std::string("level-asymmetry-allowed=1;packetization-mode=1;profile-level-id=4d001f"));
		video.addH264Codec(104, std::string("level-asymmetry-allowed=1;packetization-mode=1;profile-level-id=42e01f"));
		video.addH264Codec(106, std::string("level-asymmetry-allowed=1;packetization-mode=1;profile-level-id=42001f"));
		videoTrack_ = pc_->addTrack(video);

		videoTrack_->setMediaHandler(std::make_shared<rtc::H264RtpDepacketizer>(rtc::NalUnit::Separator::LongStartSequence));
		videoTrack_->chainMediaHandler(std::make_shared<rtc::RtcpReceivingSession>());
		videoTrack_->onFrame([this](rtc::binary data, rtc::FrameInfo) {
			if(closed_ || data.empty()) return;
			videoUnits_++;
			videoBytes_ += data.size();
			android_chiaki_video_decoder_video_sample(reinterpret_cast<uint8_t *>(data.data()), data.size(), 0, false, &video_);
		});
		audioTrack_->setMediaHandler(std::make_shared<rtc::OpusRtpDepacketizer>());
		audioTrack_->chainMediaHandler(std::make_shared<rtc::RtcpReceivingSession>());
		audioTrack_->onFrame([this](rtc::binary data, rtc::FrameInfo) {
			if(closed_ || data.empty()) return;
			if(!audioHeaderSent_)
			{
				audioHeaderSent_ = true;
				ChiakiAudioHeader h{};
				h.channels = 2; h.bits = 16; h.rate = 48000; h.frame_size = 480;
				audioSink_.header_cb(&h, audioSink_.user);
			}
			audioSink_.frame_cb(reinterpret_cast<uint8_t *>(data.data()), data.size(), audioSink_.user);
		});

		auto channel = [this](const char *label, const char *protocol) {
			rtc::DataChannelInit init;
			init.protocol = protocol;
			return pc_->createDataChannel(label, init);
		};
		chat_ = channel("chat", "chatV1");
		control_ = channel("control", "controlV1");
		input_ = channel("input", "1.0");
		message_ = channel("message", "messageV1");

		auto maybeHandshake = [this] {
			if(!message_->isOpen() || !control_->isOpen() || !input_->isOpen() || !chat_->isOpen()) return;
			if(handshakeSent_.exchange(true)) return;
			LOGI("canales abiertos: enviando handshake");
			sendText(message_, "{\"type\":\"Handshake\",\"version\":\"messageV1\",\"id\":\"be0bfc6d-1e83-4c8a-90ed-fa8601c5a179\",\"cv\":\"0\"}");
		};
		for(auto &dc : {chat_, control_, input_, message_}) dc->onOpen(maybeHandshake);
		message_->onMessage([this](rtc::message_variant d) {
			if(auto *t = std::get_if<std::string>(&d)) onMessageChannel(*t);
			else if(auto *b = std::get_if<rtc::binary>(&d)) onMessageChannel(std::string(reinterpret_cast<const char *>(b->data()), b->size()));
		});
		input_->onMessage([this](rtc::message_variant d) {
			if(auto *b = std::get_if<rtc::binary>(&d)) onInputChannel(reinterpret_cast<const uint8_t *>(b->data()), b->size());
		});

		pc_->setLocalDescription(rtc::Description::Type::Offer);
		{
			std::unique_lock<std::mutex> lock(mutex_);
			cv_.wait_for(lock, std::chrono::seconds(5), [this] {
				return pc_->gatheringState() == rtc::PeerConnection::GatheringState::Complete;
			});
		}
		auto local = pc_->localDescription();
		if(!local) return {};
		std::string json = "{\"sdp\":\"" + jsonEscape(withoutCandidates(std::string(*local))) + "\",\"candidates\":[";
		bool first = true;
		for(const auto &c : local->candidates())
		{
			std::string text = c.candidate();
			if(text.rfind("a=", 0) == 0) text = text.substr(2);
			int index = c.mid() == "0" ? 0 : (c.mid() == "1" ? 1 : 2);
			json += std::string(first ? "" : ",") + "{\"candidate\":\"" + jsonEscape(text) + "\",\"sdpMid\":\"" + jsonEscape(c.mid()) +
				"\",\"sdpMLineIndex\":" + std::to_string(index) + "}";
			first = false;
		}
		json += "]}";
		return json;
	}

	bool setAnswer(const std::string &sdp)
	{
		try { pc_->setRemoteDescription(rtc::Description(sdp, rtc::Description::Type::Answer)); return true; }
		catch(const std::exception &e) { LOGW("respuesta rechazada: %s", e.what()); return false; }
	}

	bool addRemoteCandidate(std::string text, const std::string &mid)
	{
		if(text.rfind("a=", 0) == 0) text = text.substr(2);
		while(!text.empty() && text.back() == ' ') text.pop_back();
		try { pc_->addRemoteCandidate(rtc::Candidate(text, mid.empty() ? "0" : mid)); return true; }
		catch(const std::exception &e) { LOGW("candidato ignorado: %s", e.what()); return false; }
	}

	bool waitConnected(int timeoutMs)
	{
		std::unique_lock<std::mutex> lock(mutex_);
		cv_.wait_for(lock, std::chrono::milliseconds(timeoutMs), [this] { return connected_.load() || failed_.load(); });
		return connected_.load();
	}

	void sendGamepad(uint16_t buttons, int16_t lx, int16_t ly, int16_t rx, int16_t ry, uint16_t lt, uint16_t rt)
	{
		if(!handshakeDone_ || closed_) return;
		std::vector<uint8_t> b(14 + 1 + 23, 0);
		header(b, ReportGamepad);
		size_t at = 14;
		b[at++] = 1;   // número de mandos
		b[at++] = 0;   // índice
		put16(b, at, buttons);
		put16(b, at + 2, uint16_t(lx)); put16(b, at + 4, uint16_t(ly));
		put16(b, at + 6, uint16_t(rx)); put16(b, at + 8, uint16_t(ry));
		put16(b, at + 10, lt); put16(b, at + 12, rt);
		put32(b, at + 14, physicality(buttons, lx, ly, rx, ry, lt, rt));
		put32(b, at + 18, 0);
		sendBinary(input_, b);
	}

	void requestKeyframe()
	{
		if(closed_) return;
		try { if(videoTrack_) videoTrack_->requestKeyframe(); } catch(...) {}
		if(handshakeDone_) sendText(control_, "{\"message\":\"videoKeyframeRequested\",\"ifrRequested\":true}");
	}

	std::string pollEvent()
	{
		std::lock_guard<std::mutex> lock(eventsMutex_);
		if(events_.empty()) return {};
		std::string e = events_.front();
		events_.pop_front();
		return e;
	}

	// [bytes de vídeo recibidos, RTT ms, unidades de vídeo]
	void stats(double out[3])
	{
		out[0] = double(videoBytes_.load());
		out[1] = -1;
		try { if(pc_) if(auto r = pc_->rtt()) out[1] = double(r->count()); } catch(...) {}
		out[2] = double(videoUnits_.load());
	}

	void close()
	{
		if(closed_.exchange(true)) return;
		handshakeDone_ = false;
		for(auto &dc : {chat_, control_, input_, message_}) if(dc) dc->resetCallbacks();
		if(audioTrack_) audioTrack_->resetCallbacks();
		if(videoTrack_) videoTrack_->resetCallbacks();
		if(pc_) { pc_->resetCallbacks(); try { pc_->close(); } catch(...) {} }
		chat_.reset(); control_.reset(); input_.reset(); message_.reset();
		audioTrack_.reset(); videoTrack_.reset(); pc_.reset();
	}

private:
	double nowMs() const { return std::chrono::duration<double, std::milli>(Clock::now() - origin_).count(); }

	void header(std::vector<uint8_t> &b, uint16_t type)
	{
		put16(b, 0, type);
		put32(b, 2, ++sequence_);
		putDouble(b, 6, nowMs());
	}

	bool sendBinary(const std::shared_ptr<rtc::DataChannel> &ch, const std::vector<uint8_t> &b)
	{
		if(!ch || !ch->isOpen()) return false;
		try { ch->send(reinterpret_cast<const std::byte *>(b.data()), b.size()); return true; }
		catch(const std::exception &e) { LOGW("envío fallido: %s", e.what()); return false; }
	}

	bool sendText(const std::shared_ptr<rtc::DataChannel> &ch, const std::string &s)
	{
		return sendBinary(ch, std::vector<uint8_t>(s.begin(), s.end()));
	}

	void pushEvent(const std::string &e)
	{
		std::lock_guard<std::mutex> lock(eventsMutex_);
		events_.push_back(e);
	}

	void onMessageChannel(const std::string &text)
	{
		const std::string type = jsonField(text, "type");
		if(type == "HandshakeAck")
		{
			LOGI("handshake confirmado");
			sendText(control_, "{\"message\":\"authorizationRequest\",\"accessKey\":\"4BDB3609-C1F1-4195-9B37-FEFF45DA8B8E\"}");
			sendText(control_, "{\"message\":\"gamepadChanged\",\"gamepadIndex\":0,\"wasAdded\":true}");
			sendText(control_, "{\"message\":\"gamepadChanged\",\"gamepadIndex\":0,\"wasAdded\":false}");
			sendText(control_, "{\"message\":\"gamepadChanged\",\"gamepadIndex\":0,\"wasAdded\":true}");
			const std::string ext = "{\"width\":" + std::to_string(width_) + ",\"height\":" + std::to_string(height_) + "}";
			sendText(control_, "{\"message\":\"VideoPreference\",\"type\":\"VideoPreference\",\"resolution\":" + ext + ",\"dimensions\":" + ext + ",\"maxFPS\":60}");
			sendText(control_, "{\"message\":\"userRequestedResolutionUpdate\",\"resolutionAlias\":\"" + std::to_string(height_) + "\"}");
			std::vector<uint8_t> md(15, 0);
			header(md, ReportClientMetadata);
			md[14] = 0;   // sin pantalla táctil: los juegos usan el mando
			sendBinary(input_, md);
			const std::string w = std::to_string(width_), h = std::to_string(height_);
			sendText(message_, message("/streaming/systemUi/configuration", "{\"version\":[0,2,0],\"systemUis\":[]}"));
			sendText(message_, message("/streaming/properties/clientappinstallidchanged", "{\"clientAppInstallId\":\"c97d7ee0-73b2-4239-bf1d-9d805a338429\"}"));
			sendText(message_, message("/streaming/characteristics/orientationchanged", "{\"orientation\":0}"));
			sendText(message_, message("/streaming/characteristics/touchinputenabledchanged", "{\"touchInputEnabled\":false}"));
			sendText(message_, message("/streaming/characteristics/clientdevicecapabilities", "{}"));
			sendText(message_, message("/streaming/characteristics/dimensionschanged",
				"{\"horizontal\":" + w + ",\"vertical\":" + h + ",\"preferredWidth\":" + w + ",\"preferredHeight\":" + h +
				",\"safeAreaLeft\":0,\"safeAreaTop\":0,\"safeAreaRight\":" + w + ",\"safeAreaBottom\":" + h + ",\"supportsCustomResolution\":true}"));
			handshakeDone_ = true;
			pushEvent("ready");
			return;
		}
		if(type == "TransactionStart" || type == "Message")
		{
			const std::string target = jsonField(text, "target");
			const std::string id = jsonField(text, "id");
			auto complete = [&](const std::string &contentJson) {
				sendText(message_, "{\"type\":\"TransactionComplete\",\"content\":\"" + jsonEscape(contentJson) + "\",\"id\":\"" + id + "\",\"cv\":\"\"}");
			};
			if(target.rfind("/streaming/touchcontrols", 0) == 0)
			{
				if(type == "TransactionStart")
					sendText(message_, "{\"type\":\"ReceiverCancel\",\"id\":\"" + id + "\",\"cv\":\"\"}");
			}
			else if(target == "/streaming/sessionLifetimeManagement/serverInitiatedDisconnect")
			{
				complete("\"\"");
				std::string reason = jsonField(jsonField(text, "content"), "reason");
				pushEvent("ended:" + (reason.empty() ? std::string("La consola cerró la sesión") : reason));
			}
			else if(target == "/streaming/systemUi/messages/ShowMessageDialog")
				complete("{\"Result\":0}");
			else if(type == "TransactionStart")
				complete("\"\"");
		}
	}

	void onInputChannel(const uint8_t *p, size_t n)
	{
		if(n >= 13 && p[0] == ReportVibration)
		{
			const int left = p[4], right = p[5];
			const int duration = p[8] | (p[9] << 8);
			pushEvent("vibrate:" + std::to_string(left) + "," + std::to_string(right) + "," + std::to_string(duration));
		}
	}

	int width_, height_;
	ChiakiLog log_{};
	AndroidChiakiVideoDecoder video_{};
	AndroidChiakiAudioDecoder audio_{};
	ChiakiAudioSink audioSink_{};
	void *audioOut_ = nullptr;
	bool audioHeaderSent_ = false;

	std::shared_ptr<rtc::PeerConnection> pc_;
	std::shared_ptr<rtc::Track> audioTrack_, videoTrack_;
	std::shared_ptr<rtc::DataChannel> chat_, control_, input_, message_;
	std::atomic<bool> connected_{false}, failed_{false}, closed_{false}, handshakeSent_{false}, handshakeDone_{false};
	std::atomic<uint64_t> videoBytes_{0}, videoUnits_{0};
	uint32_t sequence_ = 0;
	Clock::time_point origin_;
	std::mutex mutex_;
	std::condition_variable cv_;
	std::mutex eventsMutex_;
	std::deque<std::string> events_;
};

std::string toString(JNIEnv *env, jstring s)
{
	if(!s) return {};
	const char *c = env->GetStringUTFChars(s, nullptr);
	std::string r(c);
	env->ReleaseStringUTFChars(s, c);
	return r;
}

XboxRtc *ptr(jlong p) { return reinterpret_cast<XboxRtc *>(p); }

} // namespace

// ------------------------------------------------------------ JNI
#define XBOX_FCN(name) Java_com_metallic_chiaki_xbox_XboxNative_##name

extern "C" {

JNIEXPORT jlong JNICALL XBOX_FCN(create)(JNIEnv *, jobject, jint width, jint height)
{
	static std::once_flag once;
	std::call_once(once, [] { rtc::InitLogger(rtc::LogLevel::Warning); });
	return reinterpret_cast<jlong>(new XboxRtc(width, height));
}

JNIEXPORT void JNICALL XBOX_FCN(setSurface)(JNIEnv *env, jobject, jlong p, jobject surface)
{
	if(p) ptr(p)->setSurface(env, surface);
}

JNIEXPORT jstring JNICALL XBOX_FCN(createOffer)(JNIEnv *env, jobject, jlong p)
{
	std::string json = p ? ptr(p)->createOffer() : std::string();
	return env->NewStringUTF(json.c_str());
}

JNIEXPORT jboolean JNICALL XBOX_FCN(setAnswer)(JNIEnv *env, jobject, jlong p, jstring sdp)
{
	return p && ptr(p)->setAnswer(toString(env, sdp));
}

JNIEXPORT jboolean JNICALL XBOX_FCN(addRemoteCandidate)(JNIEnv *env, jobject, jlong p, jstring cand, jstring mid)
{
	return p && ptr(p)->addRemoteCandidate(toString(env, cand), toString(env, mid));
}

JNIEXPORT jboolean JNICALL XBOX_FCN(waitConnected)(JNIEnv *, jobject, jlong p, jint timeoutMs)
{
	return p && ptr(p)->waitConnected(timeoutMs);
}

JNIEXPORT void JNICALL XBOX_FCN(sendGamepad)(JNIEnv *, jobject, jlong p, jint buttons, jint lx, jint ly, jint rx, jint ry, jint lt, jint rt)
{
	if(p) ptr(p)->sendGamepad(uint16_t(buttons), int16_t(lx), int16_t(ly), int16_t(rx), int16_t(ry), uint16_t(lt), uint16_t(rt));
}

JNIEXPORT void JNICALL XBOX_FCN(requestKeyframe)(JNIEnv *, jobject, jlong p)
{
	if(p) ptr(p)->requestKeyframe();
}

JNIEXPORT jstring JNICALL XBOX_FCN(pollEvent)(JNIEnv *env, jobject, jlong p)
{
	if(!p) return nullptr;
	std::string e = ptr(p)->pollEvent();
	return e.empty() ? nullptr : env->NewStringUTF(e.c_str());
}

JNIEXPORT jdoubleArray JNICALL XBOX_FCN(stats)(JNIEnv *env, jobject, jlong p)
{
	double v[3] = {0, -1, 0};
	if(p) ptr(p)->stats(v);
	jdoubleArray r = env->NewDoubleArray(3);
	env->SetDoubleArrayRegion(r, 0, 3, v);
	return r;
}

JNIEXPORT void JNICALL XBOX_FCN(destroy)(JNIEnv *, jobject, jlong p)
{
	delete ptr(p);
}

}
