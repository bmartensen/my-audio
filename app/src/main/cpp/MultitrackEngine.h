#pragma once

#include <atomic>
#include <cstdint>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#include <oboe/Oboe.h>

#include "InputChannel.h"
#include "LiveChain.h"
#include "MixLoader.h"
#include "PlaybackMix.h"
#include "ProjectMix.h"
#include "Wav.h"
#include "VolumeEnvelope.h"
#include "StreamPath.h"
#include "StreamWarmup.h"

namespace myaudio {

/**
 * Plays the project mix and, for overdubs, records the microphone in the same full-duplex
 * callback. Output frame n is project frame n; recorded frame n therefore belongs to project
 * frame n - latency, which the caller stores as the new track's offset.
 *
 * The mix is rendered offline by setTracks(), so per-track processing (gain now, effects such
 * as reverb later) never runs in the real-time callback and never modifies the WAV files.
 * All public methods are serialised. A mix rendered while playback runs is crossfaded in; during a take it never changes.
 */
class MultitrackEngine : public oboe::FullDuplexStream, public oboe::AudioStreamErrorCallback {
public:
    static constexpr int kSampleRate = kProjectSampleRate;

    static MultitrackEngine &instance();

    /** Renders the project mix; blocks, call from a background thread. A running playback crossfades to it, a take refuses it. */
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
    /**
     * Writes each take as a mono WAV from project frame 0 to [projectFrames]: click and bleed
     * removed, latency compensated, without effects, volume or pan. Blocks; fails while streaming.
     */
    bool exportStems(const std::vector<TrackSource> &sources, int64_t projectFrames,
                     const std::vector<std::string> &targets);
    /** Plays from [startFrame]. */
    bool startPlayback(int64_t startFrame, int outputDeviceId, bool bluetooth);
    /**
     * Records from project frame startFrame - countInFrames, so the count-in clicks precede the start. If
     * the mix is not empty, the played mix (without the click) is written to [referencePath] in step
     * with the take, for the later bleed removal.
     */
    bool startRecording(const std::string &path, const std::string &referencePath, int64_t startFrame,
                        int64_t countInFrames,
                        int outputDeviceId, int inputDeviceId, bool handsFreeInput, bool bluetooth,
                        InputChannel inputChannel, StreamPath streamPath);
    /**
     * Live audition: microphone through the monitor chain to the output, nothing else played or recorded.
     * Same stream configuration as a take, so the heard latency is the one of recording.
     */
    bool startMonitoring(int outputDeviceId, int inputDeviceId, bool handsFreeInput, bool bluetooth,
                         InputChannel inputChannel);
    /** The chain the microphone is monitored through while recording or in live audition; any time. */
    void setMonitorChain(std::unique_ptr<LiveChain> chain) { mMonitor.setChain(std::move(chain)); }
    std::vector<int> currentDeviceIds();
    int transportXruns();
    /**
     * One line on the running or just ended transport for the transport log: stream path, xruns of output and input
     * since the start, input backlog, read-ahead and dropped frames and a stream error.
     */
    std::string transportReport();
    /** Stops any stream; returns the recorded frames for a recording, otherwise -1. */
    int64_t stopTransport();
    int64_t positionFrames() const { return mPosition.load(std::memory_order_relaxed); }
    /** False when idle, after playback reached the end, or after a stream error. */
    bool isActive() const { return mActive.load(std::memory_order_relaxed); }
    float takeInputPeak() { return mInputPeak.exchange(0.0f, std::memory_order_relaxed); }
    /** Why the last startRecording() failed, see TransportStartError. */
    int lastStartError() const { return mLastStartError; }
    /** Click synthesised in the callback on top of the mix; may change while a stream runs. */
    void setMetronome(bool enabled, float bpm, float volume);
    /** Playback level of the mix (master volume, linear); the click and the monitored input keep their level. */
    void setMasterVolume(float volume);
    /** Exactly what playback outputs (mix plus audible click), for export; empty while a stream runs. */
    std::vector<float> renderPlayback();
    /** Jumps playback to a project frame; ignored while recording (a take runs on from its start). */
    void seekPlayback(int64_t frame);

    /** Oboe's duplex callback; a failed input read makes it stop both streams, which ends the transport. */
    oboe::DataCallbackResult onAudioReady(oboe::AudioStream *stream, void *audioData, int numFrames) override;
    oboe::DataCallbackResult onBothStreamsReady(const void *inputData, int numInputFrames,
                                                void *outputData, int numOutputFrames) override;
    void onErrorBeforeClose(oboe::AudioStream *stream, oboe::Result error) override;

private:
    /** Output-only callback for plain playback. */
    class PlaybackCallback : public oboe::AudioStreamDataCallback {
    public:
        explicit PlaybackCallback(MultitrackEngine &engine) : mEngine(engine) {}
        oboe::DataCallbackResult onAudioReady(oboe::AudioStream *stream, void *audioData, int32_t numFrames) override;

    private:
        MultitrackEngine &mEngine;
    };

    MultitrackEngine();
    oboe::Result openOutput(oboe::AudioStreamDataCallback *callback, int deviceId);
    /** Output with this engine as full-duplex callback plus the matching input; false after closing both. */
    bool openDuplex(int outputDeviceId, int inputDeviceId, bool handsFreeInput, InputChannel inputChannel,
                    StreamPath path = StreamPath::Any);
    bool openDuplexOnce(int outputDeviceId, int inputDeviceId, bool handsFreeInput, InputChannel inputChannel);
    bool onPath(StreamPath path) const;
    enum class ProbeVerdict { Ok, Silent, OutOfStep, Timeout };
    ProbeVerdict waitForProbe();
    void probe(const float *input, int numInputFrames, int numOutputFrames);
    void logStreams(const char *when);
    /** Renders the output; [mixOnly] (optional) receives the mix without the click. */
    void mix(float *output, int channels, int numFrames, GlidingGain &gain, float volumeTarget, float *mixOnly = nullptr);
    void writerLoop();
    void closeStreams();
    /** Closes a dead live-monitoring stream (e.g. after a disconnect callback) so a new transport is never blocked. */
    void closeInactiveMonitor();
    bool play(int64_t version, bool complete, std::unique_ptr<MixSource> mix);
    void dropStream();
    bool waitForWarmup();
    /** Writes [frames] of interleaved input to the take and returns their highest level above [peak]. */
    float recordInput(const float *input, int frames, int channels, float peak);
    /** Reads the input beyond a small cushion into the take, so a backlog shrinks again; returns the new peak. */
    float catchUpInput(int inputChannels, float peak);
    int outputXruns() const;
    int inputXruns() const;
    int streamXruns() const { return outputXruns() + inputXruns(); }

    std::mutex mLock;
    StreamWarmup mWarmup;
    int mStartOutputXruns = 0;
    int mStartInputXruns = 0;
    int mLastStartError = kTransportStartOk;
    PlaybackMix mMix;
    MixLoader mLoader;
    int64_t mCompleteVersion = -1;  // version of the complete mix in mMix, -1 for a stream
    GlidingGain mPlaybackGain;  // audio thread while a stream runs
    int64_t mixFrames() const { return mMix.frames(); }
    PlaybackCallback mPlaybackCallback;
    std::shared_ptr<oboe::AudioStream> mOutput;
    std::shared_ptr<oboe::AudioStream> mInput;
    bool mRecording = false;
    bool mMonitorOnly = false;  // live audition: no mix, no take
    InputChannel mInputChannel = InputChannel::Device;
    LiveMonitor mMonitor;
    std::vector<float> mMonitorInput;  // copy of the mono input for the monitor; the take never reads it

    std::atomic<int64_t> mPosition{0};
    std::atomic<int64_t> mSeekRequest{-1};  // pending playback jump, -1 = none
    std::atomic<bool> mActive{false};
    std::atomic<float> mInputPeak{0.0f};

    std::atomic<bool> mMetronomeEnabled{false};
    std::atomic<float> mMetronomeBpm{120.0f};
    std::atomic<float> mMetronomeGain{0.15f};
    std::atomic<float> mMasterVolume{1.0f};

    std::unique_ptr<oboe::FifoBuffer> mFifo;
    std::unique_ptr<oboe::FifoBuffer> mReferenceFifo;  // null when nothing is played
    std::vector<float> mReferenceScratch;
    WavWriter mReferenceWav;
    std::atomic<bool> mWriterRunning{false};
    std::atomic<int64_t> mDroppedFrames{0};
    // Diagnostics per take: what the duplex callback received against what it played.
    std::atomic<int64_t> mCallbackCount{0};
    std::atomic<int64_t> mOutputFramesSeen{0};
    std::atomic<int64_t> mInputFramesSeen{0};
    std::atomic<int64_t> mShortReads{0};
    int64_t mInputFramesWrittenAtStart = 0;
    // Start check of a take (#61): the first callbacks after the duplex start stay silent and verify that the input
    // delivers signal and keeps in step with the output, before anything is played or recorded.
    std::atomic<int64_t> mProbeFramesLeft{0};
    std::atomic<int> mProbeShortReads{0};
    std::atomic<int> mProbeCallbacks{0};
    std::atomic<int> mProbeMaxBacklog{0};
    std::atomic<bool> mProbeSignal{false};
    std::atomic<bool> mProbeDone{false};
    // Set when the input backlog runs away during a take although the callback reads ahead; counts like a dropout,
    // so the take stops with a message.
    std::atomic<bool> mBacklogExceeded{false};
    // Transport log of a take: the largest backlog seen, the frames read beyond the played ones, how it ended.
    std::vector<float> mReadAhead;  // interleaved input read beyond the callback's own block
    std::atomic<int> mMaxBacklog{0};
    std::atomic<int64_t> mReadAheadFrames{0};
    std::atomic<int> mStreamError{0};  // oboe::Result of an error callback, 0 = none
    std::atomic<bool> mStreamErrorOnInput{false};
    std::atomic<bool> mInputReadFailed{false};
    int64_t mInputFramesReadAtStart = 0;
    std::thread mWriter;
    WavWriter mWav;
};

}  // namespace myaudio
