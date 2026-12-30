#include "ProjectMix.h"

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <limits>
#include <memory>
#include <thread>

#include "AirwindowsEffects.h"
#include "AmpCabinet.h"
#include "BleedRemoval.h"
#include "Log.h"
#include "LevelMemory.h"
#include "Loudness.h"
#include "RenderCache.h"
#include "Tone.h"
#include "TrackProcessing.h"
#include "Wav.h"

namespace myaudio {
namespace {

constexpr const char *kTag = "MyAudioEngine";
constexpr int kSampleRate = kProjectSampleRate;

/** Removes the recorded click and, with a reference, the speaker bleed (see BleedRemoval.h). */
void cleanTake(const TrackSource &source, std::vector<float> &samples) {
    // Preserve PCM clipping bounds if click removal precedes the bleed estimator.
    const bool needsRaw = source.metronomeBpm > 0.0f && !source.referencePath.empty();
    const std::vector<float> raw = needsRaw ? samples : std::vector<float>{};
    // Click first: the reference holds the mix without the click, so the bleed model must not see it.
    if (source.metronomeBpm > 0.0f) {
        float removedDb = 0.0f;
        const char *method = "count-in template";
        if (!removeMetronomeWithTemplate(samples, source.recordedOffsetFrames(), source.startFrame(),
                                         source.countInFrames, source.metronomeBpm, kSampleRate, removedDb)) {
            method = "linear model";
            removedDb = removeMetronome(samples, source.recordedOffsetFrames(), source.metronomeBpm, source.metronomeVolume,
                                        kSampleRate);
        }
        MYAUDIO_LOGI(kTag, "Metronome removal (%s) %s: %.1f dB around the beats", method, source.path.c_str(),
                     removedDb);
    }
    if (source.referencePath.empty()) return;

    const auto start = std::chrono::steady_clock::now();
    std::vector<int16_t> pcm;
    int sampleRate = 0;
    if (!readWavMono16(source.referencePath, pcm, sampleRate) || sampleRate != kSampleRate) {
        MYAUDIO_LOGW(kTag, "Missing reference %s", source.referencePath.c_str());
        return;
    }
    std::vector<float> reference(pcm.size());
    for (size_t i = 0; i < pcm.size(); ++i) reference[i] = pcm[i] / 32768.0f;
    // Take index j holds what the speaker played at reference index j - latency.
    const int64_t latency = source.latencyFrames;
    float removedDb = 0.0f;
    if (!removeBleed(samples, reference, latency, removedDb, needsRaw ? &raw : nullptr)) return;
    const auto elapsed = std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::steady_clock::now() - start);
    MYAUDIO_LOGI(kTag, "Bleed removal %s: %.2f dB of the take in %lld ms", source.path.c_str(), removedDb,
                 static_cast<long long>(elapsed.count()));

    if (!source.cachePath.empty()) {
        std::vector<int16_t> cleaned(samples.size());
        for (size_t i = 0; i < samples.size(); ++i) cleaned[i] = toPcm16(samples[i]);
        WavWriter cache;
        if (cache.open(source.cachePath, kSampleRate)) {
            cache.write(cleaned.data(), cleaned.size());
            cache.finish();
        }
    }
}

/** Reads a take (or its cache), removes click and bleed and silences it before project frame 0. */
bool loadCleanTake(const TrackSource &source, std::vector<int16_t> &pcm, std::vector<float> &samples,
                   std::vector<float> &right) {
    int sampleRate = 0;
    pcm.clear();
    int channels = 0;
    right.clear();
    if (!readWav16(source.path, pcm, sampleRate, channels) || sampleRate != kSampleRate) {
        MYAUDIO_LOGW(kTag, "Skipping unreadable track %s", source.path.c_str());
        return false;
    }
    samples.resize(pcm.size() / channels);
    if (channels == 2) right.resize(samples.size());
    for (size_t i = 0; i < samples.size(); ++i) {
        samples[i] = pcm[i * channels] / 32768.0f;
        if (channels == 2) right[i] = pcm[i * channels + 1] / 32768.0f;
    }

    // Stereo files are imports, never microphone takes: no click/bleed model or mono cache applies.
    if (channels == 2) {
        const auto start = static_cast<size_t>(std::clamp<int64_t>(source.leadFrames(), 0, samples.size()));
        std::fill(samples.begin(), samples.begin() + start, 0.0f);
        std::fill(right.begin(), right.begin() + start, 0.0f);
        return true;
    }

    // The cleaned take only depends on the immutable take and reference files, so the costly
    // bleed removal runs once and is cached next to them.
    bool cleaned = false;
    if (!source.cachePath.empty()) {
        int cacheRate = 0;
        pcm.clear();
        if (readWavMono16(source.cachePath, pcm, cacheRate) && cacheRate == kSampleRate && pcm.size() == samples.size()) {
            for (size_t i = 0; i < pcm.size(); ++i) samples[i] = pcm[i] / 32768.0f;
            cleaned = true;
        }
    }
    if (!cleaned) cleanTake(source, samples);

    // Count-in and latency lie before the take's start (and a shift may move audio before project frame 0).
    // Silence them before the effects, so the count-in neither sets the normalisation peak nor rings into the
    // song through the reverb.
    const auto projectStart = static_cast<size_t>(std::clamp<int64_t>(source.leadFrames(), 0, samples.size()));
    std::fill(samples.begin(), samples.begin() + static_cast<std::ptrdiff_t>(projectStart), 0.0f);
    return true;
}

/**
 * Brings [left]/[right] back to the loudness [targetLufs] they had before an effect. Silence on
 * either side leaves the signal as it is; the correction is capped so a near-silent effect output
 * is not lifted into noise.
 */
float matchLoudness(std::vector<float> &left, std::vector<float> &right, double targetLufs) {
    constexpr double kMaxCorrectionDb = 24.0;
    if (!std::isfinite(targetLufs)) return 1.0f;
    const double after = integratedLoudnessStreamed(left, right);
    if (!std::isfinite(after)) return 1.0f;
    const double correctionDb = std::clamp(targetLufs - after, -kMaxCorrectionDb, kMaxCorrectionDb);
    const auto gain = static_cast<float>(std::pow(10.0, correctionDb / 20.0));
    for (float &sample : left) sample *= gain;
    for (float &sample : right) sample *= gain;
    return gain;
}

}  // namespace

int16_t toPcm16(float sample) {
    const float clipped = std::clamp(sample, -1.0f, 1.0f);
    return static_cast<int16_t>(std::lrintf(clipped * 32767.0f));
}

std::vector<EffectSlot> decodeEffectChain(const float *values, size_t count) {
    std::vector<EffectSlot> chain;
    size_t index = 0;
    while (index + 2 <= count) {
        const auto type = static_cast<int>(values[index]);
        const auto parameters = static_cast<size_t>(std::max(0.0f, values[index + 1]));
        index += 2;
        if (index + parameters > count) break;
        const bool tone = type == static_cast<int>(EffectType::Tone) && parameters == 4;
        const bool reverb = type == static_cast<int>(EffectType::Reverb) && parameters == 4;
        const bool airwindows = (type == static_cast<int>(EffectType::Airwindows) ||
                                 type == static_cast<int>(EffectType::AirwindowsLevelMatched)) && parameters >= 1;
        const bool amp = (type == static_cast<int>(EffectType::AmpModel) ||
                          type == static_cast<int>(EffectType::AmpModelLevelMatched)) && parameters == 3;
        const bool cabinet = (type == static_cast<int>(EffectType::Cabinet) ||
                              type == static_cast<int>(EffectType::CabinetLevelMatched)) && parameters == 1;
        if (tone || reverb || airwindows || amp || cabinet) {
            chain.push_back({static_cast<EffectType>(type), std::vector<float>(values + index, values + index + parameters)});
        } else {
            MYAUDIO_LOGW(kTag, "Skipping unknown effect %d with %zu parameters", type, parameters);
        }
        index += parameters;
    }
    return chain;
}

void applyEffectChain(const std::vector<EffectSlot> &chain, std::vector<float> &left, std::vector<float> &right,
                      bool &stereo, int sampleRate, std::vector<float> *matches, const RenderContext &context) {
    if (matches != nullptr) matches->assign(chain.size(), 1.0f);
    const std::function<void()> checkpoint = [&context] { context.check(); };
    for (size_t index = 0; index < chain.size(); ++index) {
        context.check();
        const EffectSlot &slot = chain[index];
        const std::vector<float> &p = slot.parameters;
        switch (slot.type) {
            case EffectType::Tone:
                // EQ, then compressor; the stereo compressor links both channels so the image stays put.
                if (!std::isnan(p[0])) {
                    applyEq(left, {p[0], p[1], p[2]}, sampleRate);
                    if (stereo) applyEq(right, {p[0], p[1], p[2]}, sampleRate);
                }
                if (!std::isnan(p[3])) {
                    if (stereo) applyStereoCompressor(left, right, p[3], sampleRate);
                    else applyCompressor(left, p[3], sampleRate);
                }
                break;
            case EffectType::Reverb:
                // A mono signal becomes stereo here; stereo input keeps separate dry and wet paths.
                applyReverb(left, right, {p[0], p[1], p[2], p[3]}, sampleRate, stereo);
                stereo = true;
                break;
            case EffectType::Airwindows:
            case EffectType::AirwindowsLevelMatched: {
                const bool match = slot.type == EffectType::AirwindowsLevelMatched;
                // Measured as it will be heard: a mono signal counts on both channels, like its output.
                const double before = match ? integratedLoudnessStreamed(left, stereo ? right : left)
                                            : -std::numeric_limits<double>::infinity();
                // Airwindows effects are stereo in and out; a mono signal enters on both channels.
                if (!stereo) right = left;
                const std::vector<float> values(p.begin() + 1, p.end());
                if (applyAirwindows(static_cast<int>(p[0]), values, left, right, sampleRate, checkpoint)) {
                    stereo = true;
                    if (match) {
                        const float gain = matchLoudness(left, right, before);
                        if (matches != nullptr) (*matches)[index] = gain;
                    }
                } else {
                    MYAUDIO_LOGW(kTag, "Skipping unknown Airwindows effect %d", static_cast<int>(p[0]));
                    if (!stereo) right.clear();
                }
                break;
            }
            case EffectType::AmpModel:
            case EffectType::AmpModelLevelMatched:
            case EffectType::Cabinet:
            case EffectType::CabinetLevelMatched: {
                const bool cabinet = slot.type == EffectType::Cabinet || slot.type == EffectType::CabinetLevelMatched;
                const bool match = slot.type == EffectType::AmpModelLevelMatched || slot.type == EffectType::CabinetLevelMatched;
                // The same streaming processor as live monitoring, so the render sounds exactly like it.
                auto processor = ToneProcessor::create(cabinet ? ToneKind::Cabinet : ToneKind::AmpModel,
                                                       static_cast<int>(p[0]), cabinet ? 0.0f : p[1],
                                                       cabinet ? 0.0f : p[2], stereo, sampleRate);
                if (!processor) {
                    MYAUDIO_LOGW(kTag, "Skipping missing tone %d", static_cast<int>(p[0]));
                    break;
                }
                const double before = match ? integratedLoudnessStreamed(left, stereo ? right : left)
                                            : -std::numeric_limits<double>::infinity();
                const size_t tail = static_cast<size_t>(processor->tailFrames());
                left.resize(left.size() + tail, 0.0f);
                if (stereo) right.resize(left.size(), 0.0f);
                constexpr size_t kChunk = 48000;
                for (size_t start = 0; start < left.size(); start += kChunk) {
                    context.check();
                    processor->process(left.data() + start, stereo ? right.data() + start : nullptr,
                                       static_cast<int>(std::min(kChunk, left.size() - start)));
                }
                if (match) {
                    float applied = 1.0f;
                    if (stereo) {
                        applied = matchLoudness(left, right, before);
                    } else {
                        // Measured on both channels like the input, then applied to the mono signal.
                        const double after = integratedLoudnessStreamed(left, left);
                        if (std::isfinite(before) && std::isfinite(after)) {
                            const auto gain = static_cast<float>(std::pow(10.0, std::clamp(before - after, -24.0, 24.0) / 20.0));
                            for (float &sample : left) sample *= gain;
                            applied = gain;
                        }
                    }
                    if (matches != nullptr) (*matches)[index] = applied;
                }
                break;
            }
        }
    }
}

bool loadProcessedTake(const TrackSource &source, std::vector<float> &left, std::vector<float> &right, float *normalizeGain) {
    if (normalizeGain != nullptr) *normalizeGain = 1.0f;
    std::vector<int16_t> pcm;
    if (!loadCleanTake(source, pcm, left, right)) return false;
    if (!std::isnan(source.normalizeDb)) {
        const float gain = !right.empty() ? normalizeStereoPeak(left, right, source.normalizeDb)
                                          : normalizePeak(left, source.normalizeDb);
        if (normalizeGain != nullptr) *normalizeGain = gain;
    }
    return true;
}

float applyMasterStage(std::vector<float> &left, std::vector<float> &right) {
    return masterLoudness(left, right, kMasterLufs, kMasterCeilingDb, kMasterMaxGainDb, kSampleRate);
}

void renderProjectMix(const std::vector<TrackSource> &sources, const std::vector<EffectSlot> &master,
                      std::vector<float> &mixLeft, std::vector<float> &mixRight, const RenderContext &context) {
    const auto renderStart = std::chrono::steady_clock::now();
    if (context.levels != nullptr && !sources.empty()) context.levels->open(sources.front().path);
    mixTracks(sources, mixLeft, mixRight, context);
    const auto summed = std::chrono::steady_clock::now();
    // Master chain on the summed mix, then -14 LUFS with a -1 dBFS limiter; quiet projects are lifted by at most 24 dB.
    if (!mixLeft.empty()) {
        bool stereo = true;
        std::vector<float> matches;
        applyEffectChain(master, mixLeft, mixRight, stereo, kSampleRate, &matches, context);
        context.check();
        std::vector<float> gains{applyMasterStage(mixLeft, mixRight)};
        if (context.levels != nullptr) {
            gains.insert(gains.end(), matches.begin(), matches.end());
            context.levels->note(mixKey(sources, master), gains);
            context.levels->save();
        }
    }
    const auto elapsed = std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::steady_clock::now() - renderStart);
    const auto tracks = std::chrono::duration_cast<std::chrono::milliseconds>(summed - renderStart);
    MYAUDIO_LOGI(kTag, "Rendered stereo mix of %zu tracks (%.1f s) in %lld ms, tracks %lld ms", sources.size(),
                 static_cast<double>(mixLeft.size()) / kSampleRate, static_cast<long long>(elapsed.count()),
                 static_cast<long long>(tracks.count()));
}

namespace {

void appendChain(std::string &key, const std::vector<EffectSlot> &chain) {
    const auto append = [&key](const auto &value) { key.append(reinterpret_cast<const char *>(&value), sizeof(value)); };
    for (const EffectSlot &slot : chain) {
        append(slot.type);
        const bool tone = slot.type == EffectType::AmpModel || slot.type == EffectType::AmpModelLevelMatched ||
                          slot.type == EffectType::Cabinet || slot.type == EffectType::CabinetLevelMatched;
        // A tone's handle differs between runs, its file does not.
        if (tone) key += tonePath(static_cast<int>(slot.parameters[0]));
        for (size_t i = tone ? 1 : 0; i < slot.parameters.size(); ++i) append(slot.parameters[i]);
        key += ';';
    }
}

}  // namespace

std::string renderKey(const TrackSource &source) {
    std::string key = source.path + '\n' + source.referencePath + '\n' + source.cachePath + '\n';
    const auto append = [&key](const auto &value) { key.append(reinterpret_cast<const char *>(&value), sizeof(value)); };
    append(source.offsetFrames);
    append(source.countInFrames);
    append(source.shiftFrames);
    append(source.latencyFrames);
    append(source.metronomeBpm);
    append(source.metronomeVolume);
    append(source.normalizeDb);
    appendChain(key, source.effects);
    return key;
}

std::string mixKey(const std::vector<TrackSource> &sources, const std::vector<EffectSlot> &master) {
    std::string key = "mix\n";
    const auto append = [&key](const auto &value) { key.append(reinterpret_cast<const char *>(&value), sizeof(value)); };
    for (const TrackSource &source : sources) {
        key += renderKey(source);
        append(source.gain);
        append(source.pan);
        for (const VolumePoint &point : source.volumeEnvelope) {
            append(point.frame);
            append(point.gain);
        }
        key += '\n';
    }
    appendChain(key, master);
    return key;
}

namespace {

/** Null if the take cannot be read. */
std::shared_ptr<const RenderedTrack> renderTrack(const TrackSource &source, const RenderContext &context) {
    auto track = std::make_shared<RenderedTrack>();
    float normalize = 1.0f;
    if (!loadProcessedTake(source, track->left, track->right, &normalize)) return nullptr;
    track->stereoInput = !track->right.empty();
    bool stereo = track->stereoInput;
    std::vector<float> matches;
    applyEffectChain(source.effects, track->left, track->right, stereo, kSampleRate, &matches, context);
    if (!stereo) track->right.clear();
    track->levels = {normalize};
    track->levels.insert(track->levels.end(), matches.begin(), matches.end());
    return track;
}

void addTrack(const TrackSource &source, const RenderedTrack &track, std::vector<float> &mixLeft, std::vector<float> &mixRight) {
    const std::vector<float> &left = track.left;
    // A mono track without stereo effect plays the same signal on both channels.
    const std::vector<float> &right = track.right.empty() ? track.left : track.right;
    float panLeft = 1.0f;
    float panRight = 1.0f;
    if (track.stereoInput) balanceGains(source.pan, panLeft, panRight);
    else panGains(source.pan, panLeft, panRight);

    // Frames before project start (the compensated latency) are dropped.
    const int64_t end = source.offsetFrames + static_cast<int64_t>(left.size());
    if (end > static_cast<int64_t>(mixLeft.size())) {
        mixLeft.resize(static_cast<size_t>(std::max<int64_t>(end, 0)), 0.0f);
        mixRight.resize(mixLeft.size(), 0.0f);
    }
    const int64_t first = std::max<int64_t>(0, -source.offsetFrames);
    size_t segment = 0;
    for (int64_t index = first; index < static_cast<int64_t>(left.size()); ++index) {
        const int64_t frame = source.offsetFrames + index;
        const float gain = source.gain * envelopeGain(source.volumeEnvelope, frame, segment);
        mixLeft[frame] += gain * panLeft * left[index];
        mixRight[frame] += gain * panRight * right[index];
    }
}

/** Tracks rendered at the same time; leaves cores for the audio callback and the interface. */
size_t renderThreads(const std::vector<TrackSource> &sources) {
    size_t threads = std::clamp<size_t>(std::thread::hardware_concurrency() / 2, 1, 4);
    // Long tracks take a few hundred megabytes each while their effects run; then fewer at a time.
    constexpr int64_t kWorkingBytes = 384ll * 1024 * 1024;
    int64_t longest = 1;
    for (const TrackSource &source : sources) {
        WavReader take;
        if (take.open(source.path)) longest = std::max(longest, take.frames());
    }
    const int64_t bytes = longest * 2 * static_cast<int64_t>(sizeof(float));
    return static_cast<size_t>(std::clamp<int64_t>(kWorkingBytes / bytes, 1, static_cast<int64_t>(threads)));
}


}  // namespace

void mixTracks(const std::vector<TrackSource> &sources, std::vector<float> &mixLeft, std::vector<float> &mixRight,
               const RenderContext &context) {
    RenderCache *cache = context.cache;
    mixLeft.clear();
    mixRight.clear();
    std::vector<std::string> keys;
    if (cache != nullptr) {
        for (const TrackSource &source : sources) keys.push_back(renderKey(source));
    }
    // A few tracks at a time, summed in their order, so the result never depends on the threads.
    const size_t step = renderThreads(sources);
    for (size_t begin = 0; begin < sources.size(); begin += step) {
        const size_t count = std::min(step, sources.size() - begin);
        std::vector<std::shared_ptr<const RenderedTrack>> tracks(count);
        std::vector<size_t> missing;
        for (size_t i = 0; i < count; ++i) {
            if (cache != nullptr) tracks[i] = cache->find(keys[begin + i]);
            if (!tracks[i]) missing.push_back(i);
        }
        context.check();
        std::atomic<bool> abandoned{false};
        const auto render = [&](size_t i) {
            try {
                tracks[i] = renderTrack(sources[begin + i], context);
            } catch (const RenderAbandoned &) {
                abandoned = true;
            }
        };
        std::vector<std::thread> threads;
        for (size_t m = 1; m < missing.size(); ++m) threads.emplace_back(render, missing[m]);
        if (!missing.empty()) render(missing[0]);
        for (std::thread &thread : threads) thread.join();
        for (const size_t i : missing) {
            if (!tracks[i]) continue;
            if (cache != nullptr) cache->store(keys[begin + i], tracks[i], keys);
            if (context.levels != nullptr) context.levels->note(renderKey(sources[begin + i]), tracks[i]->levels);
        }
        // What was finished stays usable.
        if (abandoned) throw RenderAbandoned{};
        for (size_t i = 0; i < count; ++i) {
            if (tracks[i]) addTrack(sources[begin + i], *tracks[i], mixLeft, mixRight);
        }
    }
}

bool writeStems(const std::vector<TrackSource> &sources, int64_t projectFrames, const std::vector<std::string> &targets) {
    if (sources.size() != targets.size()) return false;
    std::vector<int16_t> pcm;
    std::vector<float> samples;
    std::vector<float> right;
    const size_t frames = static_cast<size_t>(std::max<int64_t>(projectFrames, 0));
    std::vector<int16_t> stem;
    for (size_t t = 0; t < sources.size(); ++t) {
        const TrackSource &source = sources[t];
        if (!loadCleanTake(source, pcm, samples, right)) return false;
        const int channels = right.empty() ? 1 : 2;
        stem.resize(frames * channels);
        // Project frame n of every stem is sample n, so the files line up in any DAW.
        for (int64_t frame = 0; frame < projectFrames; ++frame) {
            const int64_t index = frame - source.offsetFrames;
            const bool inTake = index >= 0 && index < static_cast<int64_t>(samples.size());
            stem[frame * channels] = inTake ? toPcm16(samples[index]) : 0;
            if (channels == 2) stem[frame * channels + 1] = inTake ? toPcm16(right[index]) : 0;
        }
        WavWriter writer;
        if (!writer.open(targets[t], kSampleRate, channels)) return false;
        writer.write(stem.data(), frames);
        writer.finish();
    }
    return true;
}

}  // namespace myaudio
