// Flash (.swf) movies for VideoOverlay on Android.
//
// On Windows, krflash.dll hosts the Flash ActiveX control in a child window
// over the game. Here the movie runs in Ruffle inside a WebView that
// KrkrGameActivity places over the SDL surface at the overlay rectangle.
// The "?a=b&c=d" part of the storage name becomes the movie's variables, and
// the movie's fscommand() calls come back as onCallbackCommand events, as
// they do with krflash.dll.

#include "tjsCommHead.h"
#include "AndroidActivity.h"
#include "MainThreadMessageQueue.h"
#include "MsgIntf.h"
#include "VideoOvlImpl.h"
#include "combase.h"
#include "krmovie.h"

#include <android/log.h>
#include <unordered_map>
#include <vector>

namespace {
    using namespace krkr::android;

    class FlashOverlay;
    // Created, destroyed and looked up on the engine thread only.
    std::unordered_map<int, FlashOverlay *> Overlays;

    void LogError(const char *what) {
        __android_log_write(ANDROID_LOG_ERROR, "KrKr2Flash", what);
    }

    // Calls a void KrkrGameActivity method taking the overlay id and ints.
    template <typename... Args>
    void CallActivity(const char *name, const char *signature, Args... args) {
        try {
            ActivityCall call;
            if(!call)
                return;
            auto method = call.Method(name, signature);
            call.Environment()->CallVoidMethod(call.Activity(), method,
                                               args...);
            call.Check();
        } catch(const std::exception &error) {
            LogError(error.what());
        }
    }

    class FlashOverlay final : public iTVPVideoOverlay {
        int refCount = 1;
        int id = -1;
        tTJSNI_VideoOverlay *owner;
        tTVPVideoStatus status = vsStopped;

    public:
        FlashOverlay(tTJSNI_VideoOverlay *owner, IStream *stream,
                     uint64_t size, const ttstr &parameters) :
            owner(owner) {
            std::vector<jbyte> movie(static_cast<size_t>(size));
            ULONG total = 0;
            while(total < movie.size()) {
                ULONG got = 0;
                if(stream->Read(movie.data() + total,
                                static_cast<ULONG>(movie.size() - total),
                                &got) < 0 ||
                   got == 0)
                    break;
                total += got;
            }
            movie.resize(total);

            // krflash passes the query without its leading '?'
            std::string query = parameters.AsStdString();
            if(!query.empty() && query[0] == '?')
                query.erase(0, 1);

            try {
                ActivityCall call;
                if(call) {
                    auto *env = call.Environment();
                    auto method = call.Method("flashCreate",
                                              "([BLjava/lang/String;)I");
                    auto bytes = env->NewByteArray(static_cast<jsize>(total));
                    if(bytes)
                        env->SetByteArrayRegion(
                            bytes, 0, static_cast<jsize>(total), movie.data());
                    id = env->CallIntMethod(call.Activity(), method, bytes,
                                            ToJava(env, query));
                    call.Check();
                }
            } catch(const std::exception &error) {
                LogError(error.what());
                id = -1;
            }
            if(id < 0)
                TVPThrowExceptionMessage(
                    TJS_W("Cannot create window instance (Flash player "
                          "is not available)"));
            Overlays[id] = this;
        }

        ~FlashOverlay() {
            Overlays.erase(id);
            CallActivity("flashDestroy", "(I)V", static_cast<jint>(id));
        }

        void Callback(const ttstr &command, const ttstr &argument) {
            NativeEvent event(WM_CALLBACKCMD);
            event.WParam = reinterpret_cast<std::intptr_t>(command.c_str());
            event.LParam = reinterpret_cast<std::intptr_t>(argument.c_str());
            owner->WndProc(event);
        }

        void AddRef() override { ++refCount; }
        void Release() override {
            if(--refCount == 0)
                delete this;
        }

        void SetWindow(tTJSNI_Window *) override {}
        void SetMessageDrainWindow(void *) override {}
        void SetRect(int l, int t, int r, int b) override {
            CallActivity("flashSetRect", "(IIIII)V", static_cast<jint>(id),
                         static_cast<jint>(l), static_cast<jint>(t),
                         static_cast<jint>(r), static_cast<jint>(b));
        }
        void SetVisible(bool b) override {
            CallActivity("flashSetVisible", "(IZ)V", static_cast<jint>(id),
                         static_cast<jboolean>(b ? JNI_TRUE : JNI_FALSE));
        }
        void Play() override {
            CallActivity("flashPlay", "(I)V", static_cast<jint>(id));
            status = vsPlaying;
        }
        void Stop() override {
            CallActivity("flashPause", "(I)V", static_cast<jint>(id));
            status = vsStopped;
        }
        void Pause() override {
            CallActivity("flashPause", "(I)V", static_cast<jint>(id));
            if(status == vsPlaying)
                status = vsPaused;
        }
        void Rewind() override {
            CallActivity("flashRewind", "(I)V", static_cast<jint>(id));
        }
        void GetStatus(tTVPVideoStatus *s) override { *s = status; }

        // A Flash movie has no frame clock the engine can use.
        void SetPosition(uint64_t) override {}
        void GetPosition(uint64_t *tick) override { *tick = 0; }
        void SetFrame(int) override {}
        void GetFrame(int *f) override { *f = 0; }
        void GetFPS(double *f) override { *f = 0; }
        void GetNumberOfFrame(int *f) override { *f = 0; }
        void GetTotalTime(int64_t *t) override { *t = 0; }
        void GetVideoSize(long *width, long *height) override {
            *width = 0;
            *height = 0;
        }
        tTVPBaseTexture *GetFrontBuffer() override { return nullptr; }
        void SetVideoBuffer(tTVPBaseTexture *, tTVPBaseTexture *,
                            long) override {}
        void SetStopFrame(int) override {}
        void GetStopFrame(int *frame) override { *frame = 0; }
        void SetDefaultStopFrame() override {}
        void SetPlayRate(double) override {}
        void GetPlayRate(double *rate) override { *rate = 1.0; }
        void SetAudioBalance(long) override {}
        void GetAudioBalance(long *balance) override { *balance = 0; }
        void SetAudioVolume(long) override {}
        void GetAudioVolume(long *volume) override { *volume = 0; }
        void GetNumberOfAudioStream(unsigned long *count) override {
            *count = 0;
        }
        void SelectAudioStream(unsigned long) override {}
        void GetEnableAudioStreamNum(long *num) override { *num = -1; }
        void DisableAudioStream() override {}
        void GetNumberOfVideoStream(unsigned long *count) override {
            *count = 0;
        }
        void SelectVideoStream(unsigned long) override {}
        void GetEnableVideoStreamNum(long *num) override { *num = -1; }
        void SetMixingBitmap(tTVPBaseTexture *, float) override {}
        void ResetMixingBitmap() override {}
        void SetMixingMovieAlpha(float) override {}
        void GetMixingMovieAlpha(float *a) override { *a = 1.0f; }
        void SetMixingMovieBGColor(unsigned long) override {}
        void GetMixingMovieBGColor(unsigned long *col) override { *col = 0; }
        void PresentVideoImage() override {}
        void GetContrastRangeMin(float *v) override { *v = 0; }
        void GetContrastRangeMax(float *v) override { *v = 0; }
        void GetContrastDefaultValue(float *v) override { *v = 0; }
        void GetContrastStepSize(float *v) override { *v = 0; }
        void GetContrast(float *v) override { *v = 0; }
        void SetContrast(float) override {}
        void GetBrightnessRangeMin(float *v) override { *v = 0; }
        void GetBrightnessRangeMax(float *v) override { *v = 0; }
        void GetBrightnessDefaultValue(float *v) override { *v = 0; }
        void GetBrightnessStepSize(float *v) override { *v = 0; }
        void GetBrightness(float *v) override { *v = 0; }
        void SetBrightness(float) override {}
        void GetHueRangeMin(float *v) override { *v = 0; }
        void GetHueRangeMax(float *v) override { *v = 0; }
        void GetHueDefaultValue(float *v) override { *v = 0; }
        void GetHueStepSize(float *v) override { *v = 0; }
        void GetHue(float *v) override { *v = 0; }
        void SetHue(float) override {}
        void GetSaturationRangeMin(float *v) override { *v = 0; }
        void GetSaturationRangeMax(float *v) override { *v = 0; }
        void GetSaturationDefaultValue(float *v) override { *v = 0; }
        void GetSaturationStepSize(float *v) override { *v = 0; }
        void GetSaturation(float *v) override { *v = 0; }
        void SetSaturation(float) override {}
        void SetLoopSegement(int, int) override {}
    };
} // namespace

void TVPCreateFlashOverlay(tTJSNI_VideoOverlay *owner, IStream *stream,
                           const ttstr &parameters, uint64_t size,
                           iTVPVideoOverlay **out) {
    *out = new FlashOverlay(owner, stream, size, parameters);
}

// fscommand() from the movie, called on a WebView binder thread.
extern "C" JNIEXPORT void JNICALL
Java_com_winlator_krkr2_KrkrFlashOverlay_fsCommand(JNIEnv *env, jclass,
                                                   jint id, jstring command,
                                                   jstring argument) {
    try {
        auto cmd = FromJava(env, command);
        auto arg = FromJava(env, argument);
        krkr::event::MainThreadMessages().Post(
            [id, cmd = std::move(cmd), arg = std::move(arg)] {
                auto it = Overlays.find(id);
                if(it != Overlays.end())
                    it->second->Callback(ttstr(cmd), ttstr(arg));
            });
    } catch(const std::exception &error) {
        LogError(error.what());
    }
}
