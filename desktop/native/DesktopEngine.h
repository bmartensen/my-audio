#pragma once

#include <algorithm>
#include <atomic>
#include <cstdint>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#include "InputChannel.h"
#include "LiveChain.h"
#include "MixLoader.h"
#include "PlaybackMix.h"
#include "ProjectMix.h"
#include "StreamPath.h"
#include "Wav.h"

namespace myaudio {

/** Lock-free queue for one producer (audio callback) and one consumer (writer thread). */
class SpscFifo {
public:
    explicit SpscFifo(size_t capacity) : mBuffer(capacity + 1) {}

    /** Writes all [count] samples or none; false when full. */
    bool write(const float *samples, size_t count) {
        const size_t head = mHead.load(std::memory_order_relaxed);
        const size_t tail = mTail.load(std::memory_order_acquire);
        const size_t free = (tail + mBuffer.size() - head - 1) % mBuffer.size();
        if (count > free) return false;
        for (size_t i = 0; i < count; ++i) mBuffer[(head + i) % mBuffer.size()] = samples[i];
        mHead.store((head + count) % mBuffer.size(), std::memory_order_release);
        return true;
    }

    /** Reads up to [count] samples; returns how many were read. */
    size_t read(float *samples, size_t count) {
        const size_t tail = mTail.load(std::memory_order_relaxed);
        const size_t head = mHead.load(std::memory_order_acquire);
        const size_t available = (head + mBuffer.size() - tail) % mBuffer.size();
        const size_t n = std::min(count, available);
        for (size_t i = 0; i < n; ++i) samples[i] = mBuffer[(tail + i) % mBuffer.size()];
        mTail.store((tail + n) % mBuffer.size(), std::memory_order_release);
        return n;
    }

private:
    std::vector<float> mBuffer;
    std::atomic<size_t> mHead{0};
    std::atomic<size_t> mTail{0};
};

/**
 * Desktop transport (Windows WASAPI, Linux PulseAudio/ALSA via miniaudio) with the interface of
 * the Android MultitrackEngine, so the shared JNI bridge and Kotlin code work unchanged. Playback
 * and recording run in one duplex device, like the calibration, so the measured latency applies.
 * Device ids: 0 = the system default device (the only choice so far).
 */
class DesktopEngine {
public:
    static constexpr int kSampleRate = kProjectSampleRate;

    static DesktopEngine &instance();

    bool setTracks(int64_t version, const std::vector<TrackSource> &sources, const std::vector<EffectSlot> &master);
    /**
     * Plays the project from a stream until setTracks() has the complete mix of the same [version]; returns within
     * moments. A running playback crossfades to it, otherwise it is played from [startFrame]. See StreamingMix.
     */
    bool streamTracks(int64_t version, const std::vector<TrackSource> &sources, const std::vector<EffectSlot> &master,
                      int64_t startFrame);
    /** A newer [version] of the project exists: renders of older ones end and are not played. */
    void announceVersion(int64_t version) { mLoader.announce(version); }
    MixLoader &loader() { return mLoader; }
    /** Frees the rendered tracks kept for the next render; the mix itself stays. */
    void releaseRenderedTracks() { mLoader.releaseTracks(); }
    bool exportStems(const std::vector<TrackSource> &sources, int64_t projectFrames,
                     const std::vector<std::string> &targets);
    bool startPlayback(int64_t startFrame, int outputDeviceId, bool bluetooth);
    bool startRecording(const std::string &path, const std::string &referencePath, int64_t startFrame, int64_t countInFrames,
                        int outputDeviceId, int inputDeviceId, bool handsFreeInput, bool bluetooth,
                        InputChannel inputChannel, StreamPath streamPath);
    /** Live audition: microphone through the monitor chain to the output, nothing played or recorded. */
    bool startMonitoring(int outputDeviceId, int inputDeviceId, bool handsFreeInput, bool bluetooth,
                         InputChannel inputChannel);
    /** The chain the microphone is monitored through while recording or in live audition; any time. */
    void setMonitorChain(std::unique_ptr<LiveChain> chain) { mMonitor.setChain(std::move(chain)); }
    std::vector<int> currentDeviceIds();
    int transportXruns();
    /** One line on the running or just ended transport for the transport log: device periods, drops, a lost device. */
    std::string transportReport();
    int64_t stopTransport();
    int64_t positionFrames() const { return mPosition.load(std::memory_order_relaxed); }
    bool isActive() const { return mActive.load(std::memory_order_relaxed); }
    float takeInputPeak() { return mInputPeak.exchange(0.0f, std::memory_order_relaxed); }
    /** Windows has no fast path to compare, so a start fails only as such. */
    int lastStartError() const { return kTransportStartFailed; }
    void setMetronome(bool enabled, float bpm, float volume);
    /** Playback level of the mix (master volume, linear); the click and the monitored input keep their level. */
    void setMasterVolume(float volume);
    std::vector<float> renderPlayback();
    void seekPlayback(int64_t frame);

    /** Audio thread entry; [input] is null for playback only. */
    void process(float *output, const float *input, uint32_t frames);
    /** The device stopped or was rerouted by the system; the transport ends. */
    void onDeviceLost();

private:
    DesktopEngine() = default;
    /** [inputChannel] other than Device opens the microphone in stereo and records that channel. */
    bool openDevice(bool duplex, InputChannel inputChannel = InputChannel::Device);
    void closeDevice();
    /** Closes a dead live-monitoring device (e.g. after a device loss) so a new transport is never blocked. */
    void closeInactiveMonitor();
    bool play(int64_t version, bool complete, std::unique_ptr<MixSource> mix);
    void dropStream();
    void mix(float *output, int channels, int numFrames, GlidingGain &gain, float volumeTarget, float *mixOnly);
    void writerLoop();
    int64_t mixFrames() const { return mMix.frames(); }

    std::mutex mLock;
    PlaybackMix mMix;
    MixLoader mLoader;
    int64_t mCompleteVersion = -1;  // version of the complete mix in mMix, -1 for a stream
    GlidingGain mPlaybackGain;  // audio thread while a stream runs
    void *mDevice = nullptr;  // ma_device, owned
    bool mRecording = false;
    bool mMonitorOnly = false;  // live audition: no mix, no take
    InputChannel mInputChannel = InputChannel::Device;
    std::vector<float> mInputScratch;  // the chosen channel of a stereo microphone, as mono
    LiveMonitor mMonitor;

    std::atomic<int64_t> mPosition{0};
    std::atomic<int64_t> mSeekRequest{-1};
    std::atomic<bool> mActive{false};
    std::atomic<float> mInputPeak{0.0f};
    std::atomic<bool> mMetronomeEnabled{false};
    std::atomic<float> mMetronomeBpm{120.0f};
    std::atomic<float> mMetronomeGain{0.15f};
    std::atomic<float> mMasterVolume{1.0f};

    std::unique_ptr<SpscFifo> mFifo;
    std::unique_ptr<SpscFifo> mReferenceFifo;  // null when nothing is played
    std::vector<float> mReferenceScratch;
    WavWriter mWav;
    WavWriter mReferenceWav;
    std::atomic<bool> mWriterRunning{false};
    std::atomic<int64_t> mDroppedFrames{0};
    std::atomic<bool> mDeviceLost{false};
    std::thread mWriter;
};

}  // namespace myaudio
