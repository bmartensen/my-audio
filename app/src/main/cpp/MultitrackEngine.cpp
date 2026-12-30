#include "MultitrackEngine.h"

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdio>

#include <android/log.h>

#include "Metronome.h"

namespace myaudio {
namespace {

constexpr const char *kTag = "MyAudioEngine";
constexpr int kFifoSeconds = 4;
constexpr int kWriterChunkFrames = 4096;
// A device released just before may still be held by the audio server for a moment; then a new stream falls
// back to another path. Waiting briefly and opening again usually gets the calibrated path back.
constexpr int kPathAttempts = 4;
constexpr auto kPathRetryDelay = std::chrono::milliseconds(250);
// Start check: about 100 ms of silent duplex operation before a take, up to three openings.
constexpr int64_t kProbeFrames = 4800;
constexpr int kProbeAttempts = 3;
// A healthy input keeps at most a few bursts waiting; more means the callback no longer keeps up with it.
constexpr int kProbeMaxBacklogBursts = 4;
// Oboe's duplex callback reads at most as many input frames as it plays, so a backlog never shrinks by itself. Beyond
// this many bursts the callback reads the excess itself, down to the cushion that keeps the next reads complete.
constexpr int kReadAheadAboveBursts = 4;
constexpr int kReadAheadCushionBursts = 2;
// During a take: 40 ms of input still waiting after reading ahead means the input runs away; the take stops before
// the input buffer overflows and frames are lost.
constexpr int kMaxBacklogFrames = 1920;

}  // namespace

MultitrackEngine::MultitrackEngine() : mPlaybackCallback(*this) {}

MultitrackEngine &MultitrackEngine::instance() {
    static MultitrackEngine engine;
    return engine;
}

void MultitrackEngine::seekPlayback(int64_t frame) {
    std::lock_guard<std::mutex> guard(mLock);
    if (!mOutput || mRecording) return;
    // The callback owns mPosition; it picks the request up at the start of its next block.
    mSeekRequest.store(std::clamp<int64_t>(frame, 0, mixFrames()), std::memory_order_relaxed);
}

std::vector<float> MultitrackEngine::renderPlayback() {
    std::lock_guard<std::mutex> guard(mLock);
    if (mOutput) return {};
    mMix.settle();
    if (mMix.streaming()) return {};
    GlidingGain unity;
    // Same output as the playback callback: the mix plus the click if it is currently audible,
    // ending where playback ends.
    // Interleaved stereo.
    const auto frames = static_cast<size_t>(mixFrames());
    std::vector<float> output(frames * 2);
    const int64_t savedPosition = mPosition.load();
    mPosition = 0;
    constexpr int kChunk = 4096;
    for (size_t start = 0; start < frames; start += kChunk) {
        const int chunk = static_cast<int>(std::min<size_t>(kChunk, frames - start));
        // Shared mixes keep their level; the master volume only sets how loud Play is.
        mix(output.data() + start * 2, 2, chunk, unity, 1.0f);
    }
    mPosition = savedPosition;
    return output;
}

void MultitrackEngine::setMasterVolume(float volume) {
    mMasterVolume.store(std::clamp(volume, 0.0f, 2.0f), std::memory_order_relaxed);
}

void MultitrackEngine::setMetronome(bool enabled, float bpm, float volume) {
    mMetronomeBpm.store(std::clamp(bpm, 20.0f, 400.0f), std::memory_order_relaxed);
    mMetronomeGain.store(std::clamp(volume, 0.0f, 1.0f), std::memory_order_relaxed);
    mMetronomeEnabled.store(enabled, std::memory_order_relaxed);
}

bool MultitrackEngine::setTracks(int64_t version, const std::vector<TrackSource> &sources, const std::vector<EffectSlot> &master) {
    {
        std::lock_guard<std::mutex> guard(mLock);
        if (mRecording) return false;
    }
    // Without the lock: a running playback stays controllable (stop, seek) while the new mix renders.
    return play(version, true, mLoader.render(version, sources, master));
}

bool MultitrackEngine::streamTracks(int64_t version, const std::vector<TrackSource> &sources, const std::vector<EffectSlot> &master,
                        int64_t startFrame) {
    bool playing;
    {
        std::lock_guard<std::mutex> guard(mLock);
        if (mRecording || mLoader.outdated(version)) return false;
        if (mCompleteVersion == version) return true;
        playing = mOutput && !mMonitorOnly;
        if (playing) startFrame = mPosition.load(std::memory_order_relaxed);
        else mPosition = startFrame;
    }
    return play(version, false, mLoader.stream(sources, master, startFrame, playing, mPosition));
}

bool MultitrackEngine::play(int64_t version, bool complete, std::unique_ptr<MixSource> mix) {
    if (!mix) return false;
    {
        std::lock_guard<std::mutex> guard(mLock);
        if (mRecording || mLoader.outdated(version)) return false;
        // The complete mix was faster than its stream.
        if (!complete && mCompleteVersion == version) return true;
        mCompleteVersion = complete ? version : -1;
        if (!mOutput || mMonitorOnly) {
            mMix.set(std::move(mix));
            return true;
        }
        mMix.replace(std::move(mix));
    }
    mMix.awaitHandover();
    return true;
}

bool MultitrackEngine::exportStems(const std::vector<TrackSource> &sources, int64_t projectFrames,
                                   const std::vector<std::string> &targets) {
    std::lock_guard<std::mutex> guard(mLock);
    if (mOutput) return false;
    return writeStems(sources, projectFrames, targets);
}

oboe::Result MultitrackEngine::openOutput(oboe::AudioStreamDataCallback *callback, int deviceId) {
    oboe::AudioStreamBuilder builder;
    builder.setDirection(oboe::Direction::Output)
            ->setDeviceId(deviceId)
            ->setPerformanceMode(oboe::PerformanceMode::LowLatency)
            ->setSharingMode(oboe::SharingMode::Exclusive)
            ->setFormat(oboe::AudioFormat::Float)
            ->setChannelCount(oboe::ChannelCount::Stereo)
            ->setChannelConversionAllowed(true)
            ->setSampleRate(kSampleRate)
            ->setSampleRateConversionQuality(oboe::SampleRateConversionQuality::Medium)
            ->setUsage(oboe::Usage::Media)
            ->setContentType(oboe::ContentType::Music)
            ->setDataCallback(callback)
            ->setErrorCallback(this);
    const auto result = builder.openStream(mOutput);
    if (result == oboe::Result::OK && deviceId != 0 && mOutput->getDeviceId() != deviceId) {
        mOutput->close();
        mOutput.reset();
        return oboe::Result::ErrorUnavailable;
    }
    // The data callback (also the full-duplex one) runs on the output stream: let the system boost the CPU when
    // a live chain needs more time, before the callback misses its deadline (Android 12 and later).
    if (result == oboe::Result::OK) mOutput->setPerformanceHintEnabled(true);
    // The global buffer choice (Settings); the calibration applies the same, so its latency fits.
    if (result == oboe::Result::OK && bufferSetting() > 0) {
        mOutput->setBufferSizeInFrames(mOutput->getFramesPerBurst() * bufferSetting());
    }
    return result;
}

bool MultitrackEngine::onPath(StreamPath path) const {
    if (path == StreamPath::Any) return true;
    const bool mmap = oboe::OboeExtensions::isMMapUsed(mOutput.get()) && oboe::OboeExtensions::isMMapUsed(mInput.get());
    const bool exclusive = mOutput->getSharingMode() == oboe::SharingMode::Exclusive &&
                           mInput->getSharingMode() == oboe::SharingMode::Exclusive;
    return mmap && (path == StreamPath::MMap || exclusive);
}

// One line per take start and stop, so a path change, a growing input backlog or dropouts show in logcat.
void MultitrackEngine::logStreams(const char *when) {
    if (!mOutput || !mInput) return;
    const auto outputLatency = mOutput->calculateLatencyMillis();
    const auto inputLatency = mInput->calculateLatencyMillis();
    const auto backlog = mInput->getAvailableFrames();
    __android_log_print(ANDROID_LOG_INFO, kTag,
                        "Take %s: output %s %s burst %d buffer %d latency %.1f ms, input %s %s latency %.1f ms "
                        "backlog %d frames, xruns %d, dropped %lld",
                        when,
                        oboe::OboeExtensions::isMMapUsed(mOutput.get()) ? "MMAP" : "legacy",
                        oboe::convertToText(mOutput->getSharingMode()), mOutput->getFramesPerBurst(),
                        mOutput->getBufferSizeInFrames(), outputLatency ? outputLatency.value() : -1.0,
                        oboe::OboeExtensions::isMMapUsed(mInput.get()) ? "MMAP" : "legacy",
                        oboe::convertToText(mInput->getSharingMode()), inputLatency ? inputLatency.value() : -1.0,
                        backlog ? backlog.value() : -1, streamXruns(),
                        static_cast<long long>(mDroppedFrames.load()));
    if (std::string(when) == "stop") {
        __android_log_print(ANDROID_LOG_INFO, kTag,
                            "Take counts: callbacks %lld, output frames %lld, input frames %lld, short reads %lld, "
                            "input written %lld read %lld since start; input %d Hz (hardware %d Hz) %d ch (hardware %d) "
                            "burst %d capacity %d, output %d Hz (hardware %d Hz) burst %d",
                            static_cast<long long>(mCallbackCount.load()), static_cast<long long>(mOutputFramesSeen.load()),
                            static_cast<long long>(mInputFramesSeen.load()), static_cast<long long>(mShortReads.load()),
                            static_cast<long long>(mInput->getFramesWritten() - mInputFramesWrittenAtStart),
                            static_cast<long long>(mInput->getFramesRead() - mInputFramesReadAtStart),
                            mInput->getSampleRate(), mInput->getHardwareSampleRate(), mInput->getChannelCount(),
                            mInput->getHardwareChannelCount(), mInput->getFramesPerBurst(), mInput->getBufferCapacityInFrames(),
                            mOutput->getSampleRate(), mOutput->getHardwareSampleRate(), mOutput->getFramesPerBurst());
    }
}

bool MultitrackEngine::openDuplex(int outputDeviceId, int inputDeviceId, bool handsFreeInput, InputChannel inputChannel,
                                  StreamPath path) {
    for (int attempt = 1; attempt <= kPathAttempts; ++attempt) {
        if (!openDuplexOnce(outputDeviceId, inputDeviceId, handsFreeInput, inputChannel)) {
            mLastStartError = kTransportStartFailed;
            return false;
        }
        if (onPath(path)) return true;
        __android_log_print(ANDROID_LOG_WARN, kTag, "Attempt %d: streams not on the calibrated path (output %s %s, input %s %s)",
                            attempt,
                            oboe::OboeExtensions::isMMapUsed(mOutput.get()) ? "MMAP" : "legacy",
                            oboe::convertToText(mOutput->getSharingMode()),
                            oboe::OboeExtensions::isMMapUsed(mInput.get()) ? "MMAP" : "legacy",
                            oboe::convertToText(mInput->getSharingMode()));
        closeStreams();
        if (attempt < kPathAttempts) std::this_thread::sleep_for(kPathRetryDelay);
    }
    mLastStartError = kTransportPathDiffers;
    return false;
}

bool MultitrackEngine::openDuplexOnce(int outputDeviceId, int inputDeviceId, bool handsFreeInput, InputChannel inputChannel) {
    if (openOutput(this, outputDeviceId) != oboe::Result::OK) {
        mOutput.reset();
        return false;
    }
    // Same configuration as the calibration so the measured latency applies unchanged.
    oboe::AudioStreamBuilder inputBuilder;
    inputBuilder.setDirection(oboe::Direction::Input)
            ->setDeviceId(inputDeviceId)
            ->setPerformanceMode(oboe::PerformanceMode::LowLatency)
            ->setSharingMode(oboe::SharingMode::Exclusive)
            ->setFormat(oboe::AudioFormat::Float)
            // Mono conversion keeps only the first channel; two-channel devices pick it in the callback.
            ->setChannelCount(inputChannel == InputChannel::Device ? oboe::ChannelCount::Mono : oboe::ChannelCount::Stereo)
            ->setChannelConversionAllowed(true)
            ->setSampleRate(kSampleRate)
            ->setSampleRateConversionQuality(oboe::SampleRateConversionQuality::Medium)
            ->setInputPreset(handsFreeInput ? oboe::InputPreset::VoiceRecognition : oboe::InputPreset::VoicePerformance)
            ->setBufferCapacityInFrames(mOutput->getBufferCapacityInFrames() * 2)
            ->setErrorCallback(this);
    if (inputBuilder.openStream(mInput) != oboe::Result::OK || mInput->getDeviceId() != inputDeviceId) {
        closeStreams();
        return false;
    }
    // Room for any callback block: the full-duplex callback never delivers more than these capacities.
    mMonitorInput.assign(static_cast<size_t>(std::max(mOutput->getBufferCapacityInFrames(),
                                                      mInput->getBufferCapacityInFrames())), 0.0f);
    mReadAhead.assign(static_cast<size_t>(mInput->getBufferCapacityInFrames() * mInput->getChannelCount()), 0.0f);
    return true;
}

bool MultitrackEngine::startMonitoring(int outputDeviceId, int inputDeviceId, bool handsFreeInput, bool bluetooth,
                                       InputChannel inputChannel) {
    std::lock_guard<std::mutex> guard(mLock);
    closeInactiveMonitor();
    if (mOutput) return false;
    mInputPeak = 0.0f;
    mInputChannel = inputChannel;
    mStreamError = 0;
    mInputReadFailed = false;
    mProbeFramesLeft = 0;  // live audition starts at once, without the start check of a take
    mWarmup.reset(bluetooth ? kSampleRate * StreamWarmup::kBluetoothSeconds : 0);
    if (!openDuplex(outputDeviceId, inputDeviceId, handsFreeInput, inputChannel)) return false;
    setSharedOutputStream(mOutput);
    setSharedInputStream(mInput);
    mMonitorOnly = true;
    mActive = true;
    if (start() != oboe::Result::OK || !waitForWarmup()) {
        mActive = false;
        mMonitorOnly = false;
        closeStreams();
        return false;
    }
    __android_log_print(ANDROID_LOG_INFO, kTag, "Live monitoring: burst %d, output buffer %d frames",
                        mOutput->getFramesPerBurst(), mOutput->getBufferSizeInFrames());
    return true;
}

bool MultitrackEngine::startPlayback(int64_t startFrame, int outputDeviceId, bool bluetooth) {
    std::lock_guard<std::mutex> guard(mLock);
    closeInactiveMonitor();
    if (!mOutput) mMix.settle();
    if (mOutput || mixFrames() == 0) return false;
    mPosition = std::clamp<int64_t>(startFrame, 0, mixFrames());
    mSeekRequest = -1;
    mPlaybackGain.reset(mMasterVolume.load(std::memory_order_relaxed));
    mRecording = false;
    mStreamError = 0;
    mInputReadFailed = false;
    mWarmup.reset(bluetooth ? kSampleRate * StreamWarmup::kBluetoothSeconds : 0);
    if (openOutput(&mPlaybackCallback, outputDeviceId) != oboe::Result::OK) {
        mOutput.reset();
        return false;
    }
    mActive = true;
    if (mOutput->requestStart() != oboe::Result::OK || !waitForWarmup()) {
        mActive = false;
        closeStreams();
        return false;
    }
    return true;
}

bool MultitrackEngine::startRecording(const std::string &path, const std::string &referencePath, int64_t startFrame,
                                      int64_t countInFrames, int outputDeviceId, int inputDeviceId, bool handsFreeInput, bool bluetooth,
                                      InputChannel inputChannel, StreamPath streamPath) {
    std::lock_guard<std::mutex> guard(mLock);
    mLastStartError = kTransportStartFailed;
    closeInactiveMonitor();
    if (mOutput) return false;
    mMix.settle();
    // A gap in a stream would shift the take.
    if (mMix.streaming()) return false;
    mPlaybackGain.reset(mMasterVolume.load(std::memory_order_relaxed));
    mPosition = std::max<int64_t>(0, startFrame) - std::max<int64_t>(0, countInFrames);
    mSeekRequest = -1;  // takes start at their start frame, never at a stale jump target
    mInputPeak = 0.0f;
    mDroppedFrames = 0;
    mCallbackCount = 0;
    mOutputFramesSeen = 0;
    mInputFramesSeen = 0;
    mShortReads = 0;
    mInputChannel = inputChannel;
    mMonitorOnly = false;
    mBacklogExceeded = false;
    mMaxBacklog = 0;
    mReadAheadFrames = 0;
    mStreamError = 0;
    mStreamErrorOnInput = false;
    mInputReadFailed = false;
    mWarmup.reset(bluetooth ? kSampleRate * StreamWarmup::kBluetoothSeconds : 0);
    if (!openDuplex(outputDeviceId, inputDeviceId, handsFreeInput, inputChannel, streamPath)) return false;
    if (!mWav.open(path, kSampleRate)) {
        closeStreams();
        mWav.finish();
        return false;
    }
    mFifo = std::make_unique<oboe::FifoBuffer>(sizeof(float), kFifoSeconds * kSampleRate);
    // Capture exactly what is played (effects as they are now), in step with the take.
    mReferenceFifo.reset();
    if (!referencePath.empty() && mixFrames() > 0 && mReferenceWav.open(referencePath, kSampleRate)) {
        mReferenceFifo = std::make_unique<oboe::FifoBuffer>(sizeof(float), kFifoSeconds * kSampleRate);
        mReferenceScratch.assign(static_cast<size_t>(mOutput->getBufferCapacityInFrames()), 0.0f);
    }
    mRecording = true;
    mWriterRunning = true;
    mWriter = std::thread(&MultitrackEngine::writerLoop, this);
    auto fail = [&]() {
        mActive = false;
        closeStreams();
        mWriterRunning = false;
        mWriter.join();
        mWav.finish();
        mReferenceWav.finish();
        mRecording = false;
        return false;
    };
    for (int attempt = 1;; ++attempt) {
        setSharedOutputStream(mOutput);
        setSharedInputStream(mInput);
        mProbeShortReads = 0;
        mProbeCallbacks = 0;
        mProbeMaxBacklog = 0;
        mProbeSignal = false;
        mProbeDone = false;
        mProbeFramesLeft = kProbeFrames;
        mActive = true;
        if (start() != oboe::Result::OK || !waitForWarmup()) return fail();
        const ProbeVerdict verdict = waitForProbe();
        if (verdict == ProbeVerdict::Ok) break;
        __android_log_print(ANDROID_LOG_WARN, kTag, "Start check %d failed: %s (callbacks %d, short reads %d, backlog %d)",
                            attempt, verdict == ProbeVerdict::Silent ? "input silent"
                                     : verdict == ProbeVerdict::OutOfStep ? "input out of step" : "no callbacks",
                            mProbeCallbacks.load(), mProbeShortReads.load(), mProbeMaxBacklog.load());
        // A device may really deliver digital silence; after the last opening it is recorded as it is.
        if (attempt == kProbeAttempts && verdict == ProbeVerdict::Silent) {
            mProbeFramesLeft = 0;
            break;
        }
        mActive = false;
        closeStreams();
        if (attempt == kProbeAttempts) {
            mLastStartError = kTransportPathDiffers;
            return fail();
        }
        std::this_thread::sleep_for(kPathRetryDelay);
        if (!openDuplex(outputDeviceId, inputDeviceId, handsFreeInput, inputChannel, streamPath)) return fail();
        if (mReferenceFifo) mReferenceScratch.assign(static_cast<size_t>(mOutput->getBufferCapacityInFrames()), 0.0f);
    }
    mStartOutputXruns = outputXruns();
    mStartInputXruns = inputXruns();
    mLastStartError = kTransportStartOk;
    mInputFramesWrittenAtStart = mInput->getFramesWritten();
    mInputFramesReadAtStart = mInput->getFramesRead();
    logStreams("start");
    return true;
}

MultitrackEngine::ProbeVerdict MultitrackEngine::waitForProbe() {
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(2);
    while (!mProbeDone.load() && mActive.load(std::memory_order_relaxed) && std::chrono::steady_clock::now() < deadline) {
        std::this_thread::sleep_for(std::chrono::milliseconds(5));
    }
    if (!mProbeDone.load()) return ProbeVerdict::Timeout;
    const int burst = mOutput ? mOutput->getFramesPerBurst() : 96;
    if (mProbeMaxBacklog.load() > kProbeMaxBacklogBursts * burst || mProbeShortReads.load() * 4 > mProbeCallbacks.load()) {
        return ProbeVerdict::OutOfStep;
    }
    return mProbeSignal.load() ? ProbeVerdict::Ok : ProbeVerdict::Silent;
}

bool MultitrackEngine::waitForWarmup() {
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(StreamWarmup::kBluetoothSeconds + 3);
    while (!mWarmup.ready() && mActive.load(std::memory_order_relaxed) &&
           std::chrono::steady_clock::now() < deadline) {
        std::this_thread::sleep_for(std::chrono::milliseconds(5));
    }
    return mWarmup.ready() && mActive.load(std::memory_order_relaxed);
}

int MultitrackEngine::outputXruns() const {
    const auto xruns = mOutput ? mOutput->getXRunCount() : oboe::ResultWithValue<int32_t>(0);
    return xruns ? xruns.value() : 0;
}

int MultitrackEngine::inputXruns() const {
    const auto xruns = mInput ? mInput->getXRunCount() : oboe::ResultWithValue<int32_t>(0);
    return xruns ? xruns.value() : 0;
}

int MultitrackEngine::transportXruns() {
    std::lock_guard<std::mutex> guard(mLock);
    return std::max(0, outputXruns() - mStartOutputXruns) + std::max(0, inputXruns() - mStartInputXruns) +
           (mDroppedFrames.load() > 0 ? 1 : 0) + (mBacklogExceeded.load() ? 1 : 0);
}

std::string MultitrackEngine::transportReport() {
    std::lock_guard<std::mutex> guard(mLock);
    std::string report;
    char text[256];
    auto stream = [&](const char *name, const std::shared_ptr<oboe::AudioStream> &s) {
        if (!s) return;
        const auto latency = s->calculateLatencyMillis();
        std::snprintf(text, sizeof(text), "%s device %d %s %s burst %d buffer %d/%d latency %.1f ms; ",
                      name, s->getDeviceId(), oboe::OboeExtensions::isMMapUsed(s.get()) ? "MMAP" : "legacy",
                      oboe::convertToText(s->getSharingMode()), s->getFramesPerBurst(), s->getBufferSizeInFrames(),
                      s->getBufferCapacityInFrames(), latency ? latency.value() : -1.0);
        report += text;
    };
    stream("output", mOutput);
    stream("input", mInput);
    if (mRecording) {
        std::snprintf(text, sizeof(text),
                      "xruns output %d input %d; backlog max %d frames; read ahead %lld frames; dropped %lld frames; "
                      "short reads %lld of %lld callbacks; ",
                      std::max(0, outputXruns() - mStartOutputXruns), std::max(0, inputXruns() - mStartInputXruns),
                      mMaxBacklog.load(), static_cast<long long>(mReadAheadFrames.load()),
                      static_cast<long long>(mDroppedFrames.load()), static_cast<long long>(mShortReads.load()),
                      static_cast<long long>(mCallbackCount.load()));
        report += text;
        if (mBacklogExceeded.load()) report += "backlog exceeded; ";
    }
    if (mInputReadFailed.load()) report += "input read failed; ";
    if (mStreamError.load() != 0) {
        std::snprintf(text, sizeof(text), "%s stream error %s; ", mStreamErrorOnInput.load() ? "input" : "output",
                      oboe::convertToText(static_cast<oboe::Result>(mStreamError.load())));
        report += text;
    }
    if (report.size() >= 2) report.resize(report.size() - 2);
    return report;
}

std::vector<int> MultitrackEngine::currentDeviceIds() {
    std::lock_guard<std::mutex> guard(mLock);
    return {mOutput ? mOutput->getDeviceId() : 0, mInput ? mInput->getDeviceId() : 0};
}

int64_t MultitrackEngine::stopTransport() {
    std::lock_guard<std::mutex> guard(mLock);
    if (mRecording) logStreams("stop");
    mActive = false;
    closeStreams();
    dropStream();
    mMonitorOnly = false;
    if (!mRecording) return -1;
    mRecording = false;
    mWriterRunning = false;
    if (mWriter.joinable()) mWriter.join();
    const int64_t frames = mWav.finish();
    mReferenceWav.finish();
    mReferenceFifo.reset();
    if (mDroppedFrames > 0) {
        __android_log_print(ANDROID_LOG_WARN, kTag, "Dropped %lld input frames", static_cast<long long>(mDroppedFrames.load()));
    }
    return frames;
}

// A stopped stream would keep computing; the next Play starts a new one where it begins.
void MultitrackEngine::dropStream() {
    mMix.settle();
    if (mMix.streaming()) mMix.set(nullptr);
}

void MultitrackEngine::closeInactiveMonitor() {
    if (mOutput && mMonitorOnly && !mActive.load(std::memory_order_relaxed)) {
        closeStreams();
        mMonitorOnly = false;
    }
}

void MultitrackEngine::closeStreams() {
    if (mOutput) {
        mOutput->stop();
        mOutput->close();
        mOutput.reset();
    }
    if (mInput) {
        mInput->stop();
        mInput->close();
        mInput.reset();
    }
    // Release Oboe FullDuplexStream's copies only after the callbacks have stopped.
    setSharedOutputStream(mOutput);
    setSharedInputStream(mInput);
}

void MultitrackEngine::mix(float *output, int channels, int numFrames, GlidingGain &gain, float volumeTarget, float *mixOnly) {
    const int64_t seek = mSeekRequest.exchange(-1, std::memory_order_relaxed);
    int64_t position = seek >= 0 ? seek : mPosition.load(std::memory_order_relaxed);
    const bool metronome = mMetronomeEnabled.load(std::memory_order_relaxed);
    const ClickGrid grid(mMetronomeBpm.load(std::memory_order_relaxed), kSampleRate);
    const float metronomeGain = mMetronomeGain.load(std::memory_order_relaxed);
    if (!mMix.beginBlock(position, numFrames)) {
        // A stream that is still computing: silence, and the position waits.
        std::fill_n(output, numFrames * channels, 0.0f);
        if (mixOnly != nullptr) std::fill_n(mixOnly, numFrames, 0.0f);
        mPosition.store(position, std::memory_order_relaxed);
        return;
    }
    gain.begin(volumeTarget, numFrames);
    for (int frame = 0; frame < numFrames; ++frame) {
        const int64_t projectFrame = position++;
        float left;
        float right;
        mMix.sample(projectFrame, left, right);
        const float volume = gain.next();
        left *= volume;
        right *= volume;
        // The overdub reference is what a mono microphone hears: the sum of both channels.
        if (mixOnly != nullptr) mixOnly[frame] = 0.5f * (left + right);
        if (metronome) {
            const int64_t beat = grid.beatAt(projectFrame);
            const int64_t offset = projectFrame - grid.beatStart(beat);
            const std::vector<float> &click = ClickGrid::click(ClickGrid::isAccent(beat));
            if (offset >= 0 && offset < static_cast<int64_t>(click.size())) {
                const float tick = metronomeGain * click[offset];
                left = std::clamp(left + tick, -1.0f, 1.0f);
                right = std::clamp(right + tick, -1.0f, 1.0f);
            }
        }
        float *out = output + frame * channels;
        if (channels == 1) {
            out[0] = 0.5f * (left + right);
        } else {
            out[0] = left;
            out[1] = right;
            for (int channel = 2; channel < channels; ++channel) out[channel] = 0.0f;
        }
    }
    gain.end();
    mMix.endBlock();
    mPosition.store(position, std::memory_order_relaxed);
}

// One silent callback of the start check: signal present, reads complete, backlog small.
void MultitrackEngine::probe(const float *input, int numInputFrames, int numOutputFrames) {
    mProbeCallbacks.fetch_add(1, std::memory_order_relaxed);
    if (numInputFrames < numOutputFrames) mProbeShortReads.fetch_add(1, std::memory_order_relaxed);
    const auto backlog = getInputStream()->getAvailableFrames();
    if (backlog && backlog.value() > mProbeMaxBacklog.load(std::memory_order_relaxed)) {
        mProbeMaxBacklog.store(backlog.value(), std::memory_order_relaxed);
    }
    if (!mProbeSignal.load(std::memory_order_relaxed)) {
        const int samples = numInputFrames * getInputStream()->getChannelCount();
        for (int i = 0; i < samples; ++i) {
            if (input[i] != 0.0f) {
                mProbeSignal.store(true, std::memory_order_relaxed);
                break;
            }
        }
    }
    if (mProbeFramesLeft.fetch_sub(numOutputFrames, std::memory_order_relaxed) <= numOutputFrames) {
        mProbeDone.store(true);
    }
}

oboe::DataCallbackResult MultitrackEngine::onBothStreamsReady(const void *inputData, int numInputFrames,
                                                             void *outputData, int numOutputFrames) {
    if (mWarmup.discard(numOutputFrames)) {
        std::fill_n(static_cast<float *>(outputData),
                    numOutputFrames * getOutputStream()->getChannelCount(), 0.0f);
        return oboe::DataCallbackResult::Continue;
    }
    if (mProbeFramesLeft.load(std::memory_order_relaxed) > 0) {
        probe(static_cast<const float *>(inputData), numInputFrames, numOutputFrames);
        std::fill_n(static_cast<float *>(outputData), numOutputFrames * getOutputStream()->getChannelCount(), 0.0f);
        return oboe::DataCallbackResult::Continue;
    }
    mCallbackCount.fetch_add(1, std::memory_order_relaxed);
    mOutputFramesSeen.fetch_add(numOutputFrames, std::memory_order_relaxed);
    mInputFramesSeen.fetch_add(numInputFrames, std::memory_order_relaxed);
    if (numInputFrames < numOutputFrames) mShortReads.fetch_add(1, std::memory_order_relaxed);
    auto *output = static_cast<float *>(outputData);
    const int outputChannels = getOutputStream()->getChannelCount();
    if (mMonitorOnly) {
        std::fill_n(output, numOutputFrames * outputChannels, 0.0f);
    } else {
        const bool captureReference = mReferenceFifo != nullptr &&
                                      numOutputFrames <= static_cast<int>(mReferenceScratch.size());
        // The reference is the playback alone: it is captured before the monitored microphone is added.
        mix(output, outputChannels, numOutputFrames, mPlaybackGain, mMasterVolume.load(std::memory_order_relaxed),
            captureReference ? mReferenceScratch.data() : nullptr);
        if (captureReference && mReferenceFifo->write(mReferenceScratch.data(), numOutputFrames) != numOutputFrames) {
            mDroppedFrames.fetch_add(numOutputFrames, std::memory_order_relaxed);
        }
    }

    const auto *input = static_cast<const float *>(inputData);
    const int inputChannels = getInputStream()->getChannelCount();
    const int monitored = std::min({numInputFrames, numOutputFrames, static_cast<int>(mMonitorInput.size())});
    for (int frame = 0; frame < monitored; ++frame) {
        mMonitorInput[frame] = monoInputSample(input + frame * inputChannels, inputChannels, mInputChannel);
    }
    float peak = mInputPeak.load(std::memory_order_relaxed);
    if (mMonitorOnly) {
        for (int frame = 0; frame < monitored; ++frame) peak = std::max(peak, std::fabs(mMonitorInput[frame]));
    } else {
        // The take is always the dry microphone: written here, before and independent of any monitoring effect.
        peak = recordInput(input, numInputFrames, inputChannels, peak);
        peak = catchUpInput(inputChannels, peak);
    }
    mInputPeak.store(peak, std::memory_order_relaxed);
    // Only the output hears the effects; the monitor reads its own copy of the input.
    mMonitor.process(mMonitorInput.data(), output, outputChannels, monitored);
    return oboe::DataCallbackResult::Continue;
}

float MultitrackEngine::recordInput(const float *input, int frames, int channels, float peak) {
    for (int frame = 0; frame < frames; ++frame) {
        const float sample = monoInputSample(input + frame * channels, channels, mInputChannel);
        peak = std::max(peak, std::fabs(sample));
        if (mFifo->write(&sample, 1) != 1) mDroppedFrames.fetch_add(1, std::memory_order_relaxed);
    }
    return peak;
}

// Input frames arrive in order and none is skipped, so reading them later than played keeps the take's timing; only
// a lost frame (an input overflow) would shift it. The monitored input skips the frames read ahead.
float MultitrackEngine::catchUpInput(int inputChannels, float peak) {
    oboe::AudioStream *input = getInputStream();
    const int burst = input->getFramesPerBurst();
    auto backlog = input->getAvailableFrames();
    if (!backlog) return peak;
    if (backlog.value() > mMaxBacklog.load(std::memory_order_relaxed)) {
        mMaxBacklog.store(backlog.value(), std::memory_order_relaxed);
    }
    const int capacity = static_cast<int>(mReadAhead.size()) / std::max(1, inputChannels);
    if (backlog.value() > kReadAheadAboveBursts * burst && capacity > 0) {
        int excess = backlog.value() - kReadAheadCushionBursts * burst;
        while (excess > 0) {
            const auto read = input->read(mReadAhead.data(), std::min(excess, capacity), 0);
            if (!read || read.value() <= 0) break;
            peak = recordInput(mReadAhead.data(), read.value(), inputChannels, peak);
            mReadAheadFrames.fetch_add(read.value(), std::memory_order_relaxed);
            excess -= read.value();
        }
        backlog = input->getAvailableFrames();
    }
    if (backlog && backlog.value() > kMaxBacklogFrames) mBacklogExceeded.store(true, std::memory_order_relaxed);
    return peak;
}

oboe::DataCallbackResult MultitrackEngine::onAudioReady(oboe::AudioStream *stream, void *audioData, int numFrames) {
    const auto result = oboe::FullDuplexStream::onAudioReady(stream, audioData, numFrames);
    // Oboe returns Stop when the input cannot be read or queried (e.g. a lost USB input); no error callback follows.
    if (result == oboe::DataCallbackResult::Stop) {
        mInputReadFailed.store(true, std::memory_order_relaxed);
        mActive.store(false, std::memory_order_relaxed);
    }
    return result;
}

oboe::DataCallbackResult MultitrackEngine::PlaybackCallback::onAudioReady(oboe::AudioStream *stream, void *audioData,
                                                                          int32_t numFrames) {
    if (mEngine.mWarmup.discard(numFrames)) {
        std::fill_n(static_cast<float *>(audioData), numFrames * stream->getChannelCount(), 0.0f);
        return oboe::DataCallbackResult::Continue;
    }
    mEngine.mix(static_cast<float *>(audioData), stream->getChannelCount(), numFrames,
                mEngine.mPlaybackGain, mEngine.mMasterVolume.load(std::memory_order_relaxed));
    if (mEngine.positionFrames() >= mEngine.mixFrames()) {
        mEngine.mActive.store(false, std::memory_order_relaxed);
        return oboe::DataCallbackResult::Stop;
    }
    return oboe::DataCallbackResult::Continue;
}

void MultitrackEngine::onErrorBeforeClose(oboe::AudioStream *stream, oboe::Result error) {
    const bool onInput = stream != nullptr && stream->getDirection() == oboe::Direction::Input;
    __android_log_print(ANDROID_LOG_WARN, kTag, "Stream error on %s: %s", onInput ? "input" : "output",
                        oboe::convertToText(error));
    mStreamErrorOnInput.store(onInput, std::memory_order_relaxed);
    mStreamError.store(static_cast<int>(error), std::memory_order_relaxed);
    mActive.store(false, std::memory_order_relaxed);
}

void MultitrackEngine::writerLoop() {
    std::vector<float> chunk(kWriterChunkFrames);
    std::vector<int16_t> pcm(kWriterChunkFrames);
    // Moves what is available from one FIFO to its WAV file; returns the frames written.
    auto drain = [&](oboe::FifoBuffer *fifo, WavWriter &wav) {
        if (fifo == nullptr) return 0;
        const auto available = static_cast<int32_t>(fifo->getFullFramesAvailable());
        if (available <= 0) return 0;
        const int32_t frames = fifo->read(chunk.data(), std::min(available, kWriterChunkFrames));
        for (int32_t i = 0; i < frames; ++i) pcm[i] = toPcm16(chunk[i]);
        wav.write(pcm.data(), static_cast<size_t>(frames));
        return frames;
    };
    while (true) {
        const bool running = mWriterRunning.load(std::memory_order_acquire);
        const int written = drain(mFifo.get(), mWav) + drain(mReferenceFifo.get(), mReferenceWav);
        if (written > 0) continue;
        if (!running) break;  // streams are stopped and both FIFOs are drained
        std::this_thread::sleep_for(std::chrono::milliseconds(10));
    }
}

}  // namespace myaudio
