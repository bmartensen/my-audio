// The mix computed while it is played (StreamingMix.h) against the full render: the same samples once the levels are
// known, close to them before, seeking, starting within the song and running dry.
//   streaming_mix_test                                 all checks
//   streaming_mix_test bench <minutes> <amp.nam> <cabinet.wav>    speed with an amp model and a cabinet
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <filesystem>
#include <limits>
#include <thread>

#include "../app/src/main/cpp/AmpCabinet.h"
#include "../app/src/main/cpp/LevelMemory.h"
#include "../app/src/main/cpp/Loudness.h"
#include "../app/src/main/cpp/RenderCache.h"
#include "../app/src/main/cpp/StreamingMix.h"
#include "../app/src/main/cpp/Wav.h"

using namespace myaudio;

namespace {

constexpr int kRate = kProjectSampleRate;
constexpr float kOff = std::numeric_limits<float>::quiet_NaN();

void check(bool ok, const char *what) {
    std::printf("%s %s\n", ok ? "ok  " : "FAIL", what);
    std::fflush(stdout);
    if (!ok) std::exit(1);
}

double seconds(std::chrono::steady_clock::time_point since) {
    return std::chrono::duration<double>(std::chrono::steady_clock::now() - since).count();
}

std::filesystem::path projectDir() { return std::filesystem::temp_directory_path() / "my-audio-streaming-test"; }

/** Plucked notes, louder in the second half. */
std::string writeTake(const char *name, double length, double pitch, int channels) {
    const auto dir = projectDir() / "tracks";
    std::filesystem::create_directories(dir);
    const std::string path = (dir / name).string();
    WavWriter wav;
    wav.open(path, kRate, channels);
    std::vector<int16_t> block(static_cast<size_t>(kRate) * channels);
    const auto total = static_cast<int64_t>(length * kRate);
    for (int64_t start = 0; start < total; start += kRate) {
        const int count = static_cast<int>(std::min<int64_t>(kRate, total - start));
        for (int i = 0; i < count; ++i) {
            const double t = static_cast<double>(start + i) / kRate;
            const double level = (t < length / 2 ? 0.15 : 0.4) * std::exp(-3.0 * std::fmod(t, 0.5));
            for (int c = 0; c < channels; ++c) {
                block[i * channels + c] = toPcm16(static_cast<float>(level * std::sin(2 * M_PI * (pitch + 3 * c) * t)));
            }
        }
        wav.write(block.data(), static_cast<size_t>(count));
    }
    wav.finish();
    return path;
}

TrackSource track(const std::string &path, std::vector<EffectSlot> effects, float gain = 1.0f, int64_t offset = 0) {
    TrackSource source{path, "", "", offset, 0, gain, 0.0f, 0.0f, kOff, 0.0f, {}, std::move(effects)};
    return source;
}

/** Plays [stream] like an audio callback, as fast as it delivers; returns the samples and the longest wait. */
std::vector<float> play(StreamingMix &stream, std::atomic<int64_t> &position, int64_t frames, double *longestWait = nullptr) {
    std::vector<float> samples;
    constexpr int kBlock = 192;
    stream.heard();
    double wait = 0.0;
    while (static_cast<int64_t>(samples.size()) < frames) {
        const auto begin = std::chrono::steady_clock::now();
        while (!stream.ready(position, kBlock)) {
            if (seconds(begin) > 60.0) check(false, "the stream delivers");
            std::this_thread::sleep_for(std::chrono::milliseconds(1));
        }
        wait = std::max(wait, seconds(begin));
        for (int i = 0; i < kBlock; ++i) {
            float left;
            float right;
            stream.read(position + i, left, right);
            samples.push_back(left);
        }
        position += kBlock;
    }
    if (longestWait != nullptr) *longestWait = wait;
    return samples;
}

double largestDifference(const std::vector<float> &a, const std::vector<float> &b, size_t offset, size_t from, size_t to) {
    double largest = 0.0;
    for (size_t i = from; i < to; ++i) largest = std::max(largest, std::fabs(static_cast<double>(a[i]) - b[offset + i]));
    return largest;
}

double decibels(const std::vector<float> &a, const std::vector<float> &b, size_t offset) {
    double x = 0.0;
    double y = 0.0;
    for (size_t i = 0; i < a.size(); ++i) {
        x += a[i] * a[i];
        y += b[offset + i] * b[offset + i];
    }
    return 10.0 * std::log10(x / y);
}

void checks() {
    // The running limiter gives the same samples for any block size.
    std::vector<float> left(20000);
    for (size_t i = 0; i < left.size(); ++i) left[i] = 1.6f * static_cast<float>(std::sin(i * 0.05) * std::sin(i * 0.0007));
    std::vector<float> right = left;
    std::vector<float> whole = left;
    std::vector<float> wholeRight = left;
    limitPeaks(whole, wholeRight, -1.0f, kRate);
    PeakLimiter limiter(-1.0f, kRate);
    std::vector<float> blocks;
    for (size_t start = 0; start < left.size(); start += 333) {
        const int written = limiter.process(left.data() + start, right.data() + start, static_cast<int>(std::min<size_t>(333, left.size() - start)));
        blocks.insert(blocks.end(), left.begin() + start, left.begin() + start + written);
    }
    check(largestDifference(blocks, whole, 0, 0, blocks.size()) == 0.0, "the limiter is independent of the block size");

    const EffectSlot tone{EffectType::Tone, {3.0f, 0.0f, -2.0f, 0.4f}};
    const EffectSlot reverb{EffectType::Reverb, {1.2f, 10.0f, 0.4f, 0.3f}};
    const EffectSlot matched{EffectType::AirwindowsLevelMatched, {10.0f}};
    const std::string bass = writeTake("1.wav", 24.0, 110.0, 1);
    const std::string keys = writeTake("2.wav", 20.0, 330.0, 2);
    std::vector<TrackSource> sources{track(bass, {tone, matched}, 0.8f), track(keys, {reverb}, 0.6f, kRate)};
    sources[0].normalizeDb = -3.0f;
    sources[0].volumeEnvelope = {{0, 0.2f}, {10 * kRate, 1.0f}};
    const std::vector<EffectSlot> master{tone, matched};

    RenderCache cache(256 << 20);
    std::atomic<int64_t> position{0};
    std::vector<float> fullLeft;
    std::vector<float> fullRight;
    {
        LevelMemory unknown;
        renderProjectMix(sources, master, fullLeft, fullRight);
        StreamingMix stream(sources, master, 0, false, position, cache, unknown);
        const auto heard = play(stream, position, 20 * kRate);
        const double difference = decibels(heard, fullLeft, 0);
        std::printf("     estimated levels are off by %.1f dB\n", difference);
        check(std::fabs(difference) < 3.0, "without known levels the loudness is close");
    }
    {
        LevelMemory levels;
        renderProjectMix(sources, master, fullLeft, fullRight, {nullptr, &levels, {}});
        position = 0;
        StreamingMix stream(sources, master, 0, false, position, cache, levels);
        const auto heard = play(stream, position, 20 * kRate);
        const double difference = largestDifference(heard, fullLeft, 0, 0, heard.size());
        std::printf("     largest difference %.2g\n", difference);
        check(difference < 2e-3, "with known levels the stream equals the render");

        // Far back, far ahead and within what is buffered.
        for (const int64_t target : {3 * kRate, 15 * kRate, 14 * kRate}) {
            position = target;
            double wait = 0.0;
            const auto after = play(stream, position, 2 * kRate, &wait);
            check(largestDifference(after, fullLeft, target, 0, after.size()) < 0.05, "a seek continues with the right music");
            check(wait < 1.0, "a seek continues within a second");
        }
    }
    {
        // The notes survive in the project folder.
        LevelMemory reopened;
        reopened.open(bass);
        std::vector<float> gains;
        check(reopened.find(renderKey(sources[0]), 3, gains) && gains[0] != 1.0f && gains[2] != 1.0f, "levels are kept with the project");
        check(!reopened.find(renderKey(sources[1]), 5, gains), "a note fits its chain only");
    }
    {
        // Tracks from the cache, and one that arrives there while it is streamed.
        LevelMemory levels;
        renderProjectMix({sources[0]}, {}, fullLeft, fullRight, {&cache, &levels, {}});
        renderProjectMix(sources, master, fullLeft, fullRight, {nullptr, &levels, {}});
        position = 0;
        StreamingMix stream(sources, master, 0, false, position, cache, levels);
        auto heard = play(stream, position, 8 * kRate);
        std::vector<float> l;
        std::vector<float> r;
        renderProjectMix(sources, master, l, r, {&cache, &levels, {}});
        const auto rest = play(stream, position, 8 * kRate);
        heard.insert(heard.end(), rest.begin(), rest.end());
        check(largestDifference(heard, fullLeft, 0, 0, heard.size()) < 2e-3, "finished tracks take over without a trace");
    }
    {
        // A render that is not wanted any more ends soon and keeps what it finished.
        const auto begin = std::chrono::steady_clock::now();
        bool ended = false;
        try {
            renderProjectMix(sources, master, fullLeft, fullRight, {nullptr, nullptr, [&] { return seconds(begin) > 0.01; }});
        } catch (const RenderAbandoned &) {
            ended = true;
        }
        check(ended, "an outdated render gives up");
    }
    std::puts("streaming mix OK");
}

void bench(double minutes, const std::string &amp, const std::string &cabinet) {
    const EffectSlot nam{EffectType::AmpModelLevelMatched, {static_cast<float>(loadTone(amp, ToneKind::AmpModel)), 0.0f, 0.0f}};
    const EffectSlot ir{EffectType::CabinetLevelMatched, {static_cast<float>(loadTone(cabinet, ToneKind::Cabinet))}};
    const EffectSlot reverb{EffectType::Reverb, {1.8f, 20.0f, 0.4f, 0.25f}};
    std::vector<TrackSource> sources{track(writeTake("1.wav", minutes * 60, 110.0, 1), {nam, ir}),
                                     track(writeTake("2.wav", minutes * 60, 220.0, 1), {reverb}),
                                     track(writeTake("3.wav", minutes * 60, 330.0, 2), {})};
    RenderCache cache(RenderCache::deviceBudget());
    LevelMemory levels;
    std::atomic<int64_t> position{0};
    for (const char *what : {"first play", "changed fader", "changed fader again", "play after the render"}) {
        if (what[0] == 'c') sources[0].gain *= 0.7f;
        if (what[0] == 'p') {
            std::vector<float> left;
            std::vector<float> right;
            const auto begin = std::chrono::steady_clock::now();
            renderProjectMix(sources, {}, left, right, {&cache, &levels, {}});
            std::printf("full render: %.1f s\n", seconds(begin));
        }
        position = 60 * kRate;
        const auto begin = std::chrono::steady_clock::now();
        StreamingMix stream(sources, {}, position, false, position, cache, levels);
        const double built = seconds(begin);
        stream.heard();
        while (!stream.ready(position, 192)) std::this_thread::sleep_for(std::chrono::milliseconds(1));
        std::printf("%s: set up %.0f ms, heard after %.0f ms", what, built * 1000, seconds(begin) * 1000);
        // Real time for a while.
        int dry = 0;
        for (int i = 0; i < 50; ++i) {
            if (stream.ready(position, 4800)) position += 4800; else ++dry;
            std::this_thread::sleep_for(std::chrono::milliseconds(100));
        }
        std::printf(", load %.0f %%, dry %d of 50\n", 100.0f * stream.load(), dry);
        std::fflush(stdout);
    }
}

}  // namespace

int main(int argc, char **argv) {
    std::filesystem::remove_all(projectDir());
    if (argc == 5 && std::string(argv[1]) == "bench") bench(std::atof(argv[2]), argv[3], argv[4]);
    else checks();
    std::filesystem::remove_all(projectDir());
    return 0;
}
