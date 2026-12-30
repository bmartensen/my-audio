#include "DesktopEngine.h"

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <memory>

#include "DesktopDevices.h"
#include "Log.h"
#include "Metronome.h"
#include "miniaudio.h"

namespace myaudio {
namespace {

constexpr const char *kTag = "MyAudioEngine";
constexpr int kFifoSeconds = 4;
constexpr int kWriterChunkFrames = 4096;
constexpr int kChannels = 2;
// Larger than any device period, so the reference of a block always fits.
constexpr int kScratchFrames = kProjectSampleRate;
// One step of the buffer setting: 128 frames (2.7 ms) per period.
constexpr int kPeriodFrames = 128;

void dataCallback(ma_device *device, void *output, const void *input, ma_uint32 frames) {
    static_cast<DesktopEngine *>(device->pUserData)
            ->process(static_cast<float *>(output), static_cast<const float *>(input), frames);
}

void notificationCallback(const ma_device_notification *notification) {
    // Another device behind the stream would invalidate the calibrated latency.
    if (notification->type == ma_device_notification_type_stopped ||
        notification->type == ma_device_notification_type_rerouted) {
        static_cast<DesktopEngine *>(notification->pDevice->pUserData)->onDeviceLost();
    }
}

}  // namespace

DesktopEngine &DesktopEngine::instance() {
    static DesktopEngine engine;
    return engine;
}

bool DesktopEngine::setTracks(int64_t version, const std::vector<TrackSource> &sources, const std::vector<EffectSlot> &master) {
    {
        std::lock_guard<std::mutex> guard(mLock);
        if (mRecording) return false;
    }
    // Without the lock: a running playback stays controllable (stop, seek) while the new mix renders.
    return play(version, true, mLoader.render(version, sources, master));
}

bool DesktopEngine::streamTracks(int64_t version, const std::vector<TrackSource> &sources, const std::vector<EffectSlot> &master,
                        int64_t startFrame) {
    bool playing;
    {
        std::lock_guard<std::mutex> guard(mLock);
        if (mRecording || mLoader.outdated(version)) return false;
        if (mCompleteVersion == version) return true;
        playing = mDevice != nullptr && !mMonitorOnly;
        if (playing) startFrame = mPosition.load(std::memory_order_relaxed);
        else mPosition = startFrame;
    }
    return play(version, false, mLoader.stream(sources, master, startFrame, playing, mPosition));
}

bool DesktopEngine::play(int64_t version, bool complete, std::unique_ptr<MixSource> mix) {
    if (!mix) return false;
    {
        std::lock_guard<std::mutex> guard(mLock);
        if (mRecording || mLoader.outdated(version)) return false;
        // The complete mix was faster than its stream.
        if (!complete && mCompleteVersion == version) return true;
        mCompleteVersion = complete ? version : -1;
        if (mDevice == nullptr || mMonitorOnly) {
            mMix.set(std::move(mix));
            return true;
        }
        mMix.replace(std::move(mix));
    }
    mMix.awaitHandover();
    return true;
}

bool DesktopEngine::exportStems(const std::vector<TrackSource> &sources, int64_t projectFrames,
                                const std::vector<std::string> &targets) {
    std::lock_guard<std::mutex> guard(mLock);
    if (mDevice != nullptr) return false;
    return writeStems(sources, projectFrames, targets);
}

void DesktopEngine::setMasterVolume(float volume) {
    mMasterVolume.store(std::clamp(volume, 0.0f, 2.0f), std::memory_order_relaxed);
}

void DesktopEngine::setMetronome(bool enabled, float bpm, float volume) {
    mMetronomeBpm.store(std::clamp(bpm, 20.0f, 400.0f), std::memory_order_relaxed);
    mMetronomeGain.store(std::clamp(volume, 0.0f, 1.0f), std::memory_order_relaxed);
    mMetronomeEnabled.store(enabled, std::memory_order_relaxed);
}

void DesktopEngine::seekPlayback(int64_t frame) {
    std::lock_guard<std::mutex> guard(mLock);
    if (mDevice == nullptr || mRecording) return;
    mSeekRequest.store(std::clamp<int64_t>(frame, 0, mixFrames()), std::memory_order_relaxed);
}

std::vector<float> DesktopEngine::renderPlayback() {
    std::lock_guard<std::mutex> guard(mLock);
    if (mDevice != nullptr) return {};
    mMix.settle();
    if (mMix.streaming()) return {};
    GlidingGain unity;
    const auto frames = static_cast<size_t>(mixFrames());
    std::vector<float> output(frames * kChannels);
    const int64_t savedPosition = mPosition.load();
    mPosition = 0;
    constexpr int kChunk = 4096;
    for (size_t start = 0; start < frames; start += kChunk) {
        const int chunk = static_cast<int>(std::min<size_t>(kChunk, frames - start));
        // Shared mixes keep their level; the master volume only sets how loud Play is.
        mix(output.data() + start * kChannels, kChannels, chunk, unity, 1.0f, nullptr);
    }
    mPosition = savedPosition;
    return output;
}

bool DesktopEngine::openDevice(bool duplex, InputChannel inputChannel) {
    auto device = std::make_unique<ma_device>();
    // Same configuration as the calibration (DesktopCalibration.cpp), so its latency applies.
    ma_device_config config = ma_device_config_init(duplex ? ma_device_type_duplex : ma_device_type_playback);
    config.sampleRate = kSampleRate;
    config.playback.format = ma_format_f32;
    config.playback.channels = kChannels;
    config.capture.format = ma_format_f32;
    // A two-channel interface opens in stereo, whichever channel is recorded, as in the calibration.
    config.capture.channels = inputChannel == InputChannel::Device ? 1 : 2;
    config.performanceProfile = ma_performance_profile_low_latency;
    // The global buffer choice (Settings); the calibration applies the same, so its latency fits.
    if (bufferSetting() > 0) config.periodSizeInFrames = static_cast<ma_uint32>(kPeriodFrames * bufferSetting());
    config.dataCallback = dataCallback;
    config.notificationCallback = notificationCallback;
    config.pUserData = this;
    config.wasapi.noAutoStreamRouting = MA_TRUE;
    if (!initDevice(config, device.get(), kTag)) {
        MYAUDIO_LOGW(kTag, "Cannot open the %s device", duplex ? "duplex" : "playback");
        return false;
    }
    mInputChannel = duplex ? inputChannel : InputChannel::Device;
    if (mInputChannel != InputChannel::Device) mInputScratch.assign(kScratchFrames, 0.0f);
    mDevice = device.release();
    return true;
}

void DesktopEngine::closeDevice() {
    if (mDevice == nullptr) return;
    auto *device = static_cast<ma_device *>(mDevice);
    ma_device_uninit(device);
    delete device;
    mDevice = nullptr;
}

// A stopped stream would keep computing; the next Play starts a new one where it begins.
void DesktopEngine::dropStream() {
    mMix.settle();
    if (mMix.streaming()) mMix.set(nullptr);
}

void DesktopEngine::closeInactiveMonitor() {
    if (mDevice != nullptr && mMonitorOnly && !mActive.load(std::memory_order_relaxed)) {
        closeDevice();
        mMonitorOnly = false;
    }
}

bool DesktopEngine::startPlayback(int64_t startFrame, int /* outputDeviceId */, bool /* bluetooth */) {
    std::lock_guard<std::mutex> guard(mLock);
    closeInactiveMonitor();
    if (mDevice == nullptr) mMix.settle();
    if (mDevice != nullptr || mixFrames() == 0) return false;
    mPosition = std::clamp<int64_t>(startFrame, 0, mixFrames());
    mSeekRequest = -1;
    mPlaybackGain.reset(mMasterVolume.load(std::memory_order_relaxed));
    mRecording = false;
    mDeviceLost = false;
    if (!openDevice(false)) return false;
    mActive = true;
    if (ma_device_start(static_cast<ma_device *>(mDevice)) != MA_SUCCESS) {
        mActive = false;
        closeDevice();
        return false;
    }
    return true;
}

bool DesktopEngine::startRecording(const std::string &path, const std::string &referencePath, int64_t startFrame,
                                   int64_t countInFrames,
                                   int /* outputDeviceId */, int /* inputDeviceId */, bool /* handsFreeInput */,
                                   bool /* bluetooth */, InputChannel inputChannel, StreamPath /* streamPath */) {
    std::lock_guard<std::mutex> guard(mLock);
    closeInactiveMonitor();
    if (mDevice != nullptr) return false;
    mMix.settle();
    // A gap in a stream would shift the take.
    if (mMix.streaming()) return false;
    mPlaybackGain.reset(mMasterVolume.load(std::memory_order_relaxed));
    mPosition = std::max<int64_t>(0, startFrame) - std::max<int64_t>(0, countInFrames);
    mSeekRequest = -1;
    mInputPeak = 0.0f;
    mDroppedFrames = 0;
    mDeviceLost = false;
    if (!mWav.open(path, kSampleRate)) return false;
    mFifo = std::make_unique<SpscFifo>(static_cast<size_t>(kFifoSeconds * kSampleRate));
    mReferenceFifo.reset();
    if (!referencePath.empty() && mixFrames() > 0 && mReferenceWav.open(referencePath, kSampleRate)) {
        mReferenceFifo = std::make_unique<SpscFifo>(static_cast<size_t>(kFifoSeconds * kSampleRate));
        mReferenceScratch.assign(kScratchFrames, 0.0f);
    }
    if (!openDevice(true, inputChannel)) {
        mWav.finish();
        mReferenceWav.finish();
        return false;
    }
    mRecording = true;
    mActive = true;
    mWriterRunning = true;
    mWriter = std::thread(&DesktopEngine::writerLoop, this);
    if (ma_device_start(static_cast<ma_device *>(mDevice)) != MA_SUCCESS) {
        mActive = false;
        closeDevice();
        mWriterRunning = false;
        mWriter.join();
        mWav.finish();
        mReferenceWav.finish();
        mRecording = false;
        return false;
    }
    return true;
}

bool DesktopEngine::startMonitoring(int /* outputDeviceId */, int /* inputDeviceId */, bool /* handsFreeInput */,
                                    bool /* bluetooth */, InputChannel inputChannel) {
    std::lock_guard<std::mutex> guard(mLock);
    closeInactiveMonitor();
    if (mDevice != nullptr) return false;
    mInputPeak = 0.0f;
    if (!openDevice(true, inputChannel)) return false;
    mMonitorOnly = true;
    mActive = true;
    if (ma_device_start(static_cast<ma_device *>(mDevice)) != MA_SUCCESS) {
        mActive = false;
        mMonitorOnly = false;
        closeDevice();
        return false;
    }
    auto *device = static_cast<ma_device *>(mDevice);
    MYAUDIO_LOGI(kTag, "Live monitoring: period %u frames x %u", device->playback.internalPeriodSizeInFrames,
                 device->playback.internalPeriods);
    return true;
}

std::vector<int> DesktopEngine::currentDeviceIds() {
    // Only the system default devices are used so far; a lost device ends the transport instead.
    return {0, 0};
}

int DesktopEngine::transportXruns() {
    return mDroppedFrames.load() > 0 ? 1 : 0;
}

std::string DesktopEngine::transportReport() {
    std::lock_guard<std::mutex> guard(mLock);
    std::string report;
    char text[160];
    if (mDevice != nullptr) {
        const auto *device = static_cast<const ma_device *>(mDevice);
        std::snprintf(text, sizeof(text), "%s period %u frames x %u; ", ma_get_backend_name(device->pContext->backend),
                      device->playback.internalPeriodSizeInFrames, device->playback.internalPeriods);
        report += text;
    }
    if (mRecording) {
        std::snprintf(text, sizeof(text), "dropped %lld frames; ", static_cast<long long>(mDroppedFrames.load()));
        report += text;
    }
    if (mDeviceLost.load()) report += "device stopped or rerouted; ";
    if (report.size() >= 2) report.resize(report.size() - 2);
    return report;
}

int64_t DesktopEngine::stopTransport() {
    std::lock_guard<std::mutex> guard(mLock);
    mActive = false;
    closeDevice();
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
        MYAUDIO_LOGW(kTag, "Dropped %lld input frames", static_cast<long long>(mDroppedFrames.load()));
    }
    return frames;
}

void DesktopEngine::onDeviceLost() {
    mDeviceLost.store(true, std::memory_order_relaxed);
    mActive.store(false, std::memory_order_relaxed);
}

void DesktopEngine::process(float *output, const float *input, uint32_t frames) {
    if (!mActive.load(std::memory_order_relaxed)) {
        std::fill_n(output, frames * kChannels, 0.0f);
        return;
    }
    if (input == nullptr) {
        mix(output, kChannels, static_cast<int>(frames), mPlaybackGain, mMasterVolume.load(std::memory_order_relaxed), nullptr);
        if (mPosition.load(std::memory_order_relaxed) >= mixFrames()) mActive.store(false, std::memory_order_relaxed);
        return;
    }
    if (mInputChannel != InputChannel::Device) {
        // Everything below sees the chosen channel as a mono microphone, as on Android.
        if (frames > mInputScratch.size()) {
            std::fill_n(output, frames * kChannels, 0.0f);
            mDroppedFrames.fetch_add(frames, std::memory_order_relaxed);
            return;
        }
        for (uint32_t frame = 0; frame < frames; ++frame) {
            mInputScratch[frame] = monoInputSample(input + frame * 2, 2, mInputChannel);
        }
        input = mInputScratch.data();
    }
    if (mMonitorOnly) {
        std::fill_n(output, frames * kChannels, 0.0f);
    } else {
        const bool captureReference = mReferenceFifo != nullptr && frames <= mReferenceScratch.size();
        // The reference is the playback alone: captured before the monitored microphone is added.
        mix(output, kChannels, static_cast<int>(frames), mPlaybackGain, mMasterVolume.load(std::memory_order_relaxed),
            captureReference ? mReferenceScratch.data() : nullptr);
        if (captureReference && !mReferenceFifo->write(mReferenceScratch.data(), frames)) {
            mDroppedFrames.fetch_add(frames, std::memory_order_relaxed);
        }
    }
    float peak = mInputPeak.load(std::memory_order_relaxed);
    for (uint32_t frame = 0; frame < frames; ++frame) peak = std::max(peak, std::fabs(input[frame]));
    mInputPeak.store(peak, std::memory_order_relaxed);
    // The take is always the dry microphone, written from the untouched input before any monitoring.
    if (!mMonitorOnly && !mFifo->write(input, frames)) mDroppedFrames.fetch_add(frames, std::memory_order_relaxed);
    // Only the output hears the effects; the monitor reads the input and never changes it.
    mMonitor.process(input, output, kChannels, static_cast<int>(frames));
}

// Same rendering as MultitrackEngine::mix on Android: mix and the click.
void DesktopEngine::mix(float *output, int channels, int numFrames, GlidingGain &gain, float volumeTarget, float *mixOnly) {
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
        out[0] = left;
        out[1] = right;
    }
    gain.end();
    mMix.endBlock();
    mPosition.store(position, std::memory_order_relaxed);
}

void DesktopEngine::writerLoop() {
    std::vector<float> chunk(kWriterChunkFrames);
    std::vector<int16_t> pcm(kWriterChunkFrames);
    auto drain = [&](SpscFifo *fifo, WavWriter &wav) {
        if (fifo == nullptr) return size_t{0};
        const size_t frames = fifo->read(chunk.data(), chunk.size());
        for (size_t i = 0; i < frames; ++i) pcm[i] = toPcm16(chunk[i]);
        if (frames > 0) wav.write(pcm.data(), frames);
        return frames;
    };
    while (true) {
        const bool running = mWriterRunning.load(std::memory_order_acquire);
        const size_t written = drain(mFifo.get(), mWav) + drain(mReferenceFifo.get(), mReferenceWav);
        if (written > 0) continue;
        if (!running) break;
        std::this_thread::sleep_for(std::chrono::milliseconds(10));
    }
}

}  // namespace myaudio
