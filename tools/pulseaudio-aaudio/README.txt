module-aaudio-sink for the PulseAudio 13.0 daemon in app/src/main/assets/pulseaudio.tzst
(LGPL-2.1-or-later like PulseAudio; based on the Termux PulseAudio AAudio sink).

- The IO thread renders ahead into a ring buffer, the AAudio data callback only copies from it.
- Buffering grows (20 ms steps, up to 250 ms) after repeated short reads, client stream underruns
  or AAudio xruns; the sink's fixed latency follows, so clients size their buffers to it.
- A disconnected stream (route change) is reopened on the new route; suspending and resuming
  the sink does the same (WinLutus calls this on audio device changes), the client streams stay.
- Arguments: sink_name, sink_properties, rate, volume, performance_mode (0 none, 1 low latency,
  2 power saving), latency_msec (initial buffering).
- Log tag in logcat: LutusAudio.

Build: git clone --depth 1 --branch v13.0 https://gitlab.freedesktop.org/pulseaudio/pulseaudio.git
       NDK=<android-ndk> PA_SRC=<that clone> tools/pulseaudio-aaudio/build.sh <out dir>
then replace modules/module-aaudio-sink.so in pulseaudio.tzst and bump PACKAGE_VERSION in
PulseAudioComponent.
