// Handover of a newly rendered mix to a running playback: position, crossfade, newest state, length and memory.
#include "../app/src/main/cpp/PlaybackMix.h"

#include <cmath>
#include <cstdio>
#include <cstdlib>

using namespace myaudio;

namespace {

void check(bool ok, const char *what) {
    if (ok) return;
    std::fprintf(stderr, "FAILED: %s\n", what);
    std::exit(1);
}

std::unique_ptr<StereoMix> constant(float value, size_t frames) {
    auto mix = std::make_unique<StereoMix>();
    mix->left.assign(frames, value);
    mix->right.assign(frames, -value);
    return mix;
}

struct Block {
    float first = 0.0f;
    float last = 0.0f;
    float largestStep = 0.0f;
};

Block play(PlaybackMix &mix, int64_t &position, int frames, float previous) {
    Block block;
    mix.beginBlock();
    for (int i = 0; i < frames; ++i) {
        float left;
        float right;
        mix.sample(position++, left, right);
        check(std::fabs(left + right) < 1e-6f, "both channels fade together");
        if (i == 0) block.first = left;
        block.largestStep = std::max(block.largestStep, std::fabs(left - previous));
        previous = left;
    }
    mix.endBlock();
    block.last = previous;
    return block;
}

}  // namespace

int main() {
    PlaybackMix mix;
    int64_t position = 0;
    mix.set(constant(0.2f, 48000));
    check(mix.frames() == 48000, "length of the first mix");
    check(play(mix, position, 480, 0.2f).last == 0.2f, "plays the first mix unchanged");

    // A new mix fades in without a jump and then plays exactly.
    mix.replace(constant(0.8f, 48000));
    float last = 0.2f;
    for (int i = 0; i < 4; ++i) {
        const Block block = play(mix, position, 480, last);
        check(block.largestStep < 0.001f, "no step in the crossfade");
        last = block.last;
    }
    check(last == 0.8f, "ends exactly on the new mix");
    check(position == 5 * 480, "position runs on");

    // Of several quick changes the newest wins, also one that arrives during a crossfade.
    mix.replace(constant(0.1f, 48000));
    mix.replace(constant(0.3f, 48000));
    last = play(mix, position, 480, last).last;
    mix.replace(constant(0.4f, 48000));
    mix.replace(constant(0.5f, 48000));
    for (int i = 0; i < 12; ++i) {
        const Block block = play(mix, position, 480, last);
        check(block.largestStep < 0.001f, "no step between overlapping changes");
        last = block.last;
    }
    check(last == 0.5f, "ends on the newest mix");

    // A shorter mix plays silence to the end of the run; the next start has its own length.
    mix.replace(constant(0.5f, 24000));
    check(mix.frames() == 48000, "a shorter mix does not end the run early");
    mix.replace(std::make_unique<StereoMix>());
    for (int i = 0; i < 4; ++i) last = play(mix, position, 480, last).last;
    check(last == 0.0f && mix.frames() == 48000, "an empty mix is silent");
    mix.replace(constant(0.6f, 96000));
    check(mix.frames() == 96000, "a longer mix extends the run");
    // The stream ends before it takes up the change.
    mix.settle();
    check(mix.frames() == 96000, "a mix not taken up is used by the next start");
    position = 0;
    check(play(mix, position, 480, 0.6f).first == 0.6f, "the next start plays it without a fade");
    mix.set(constant(0.7f, 1000));
    check(mix.frames() == 1000, "without a stream the mix is exchanged at once");

    // Many changes with a small block size: nothing gets stuck.
    position = 0;
    for (int i = 0; i < 200; ++i) {
        mix.replace(constant(static_cast<float>(i) / 200, 48000));
        position = 0;
        for (int b = 0; b < i % 20; ++b) play(mix, position, 96, 0.0f);
    }
    for (int b = 0; b < 40; ++b) last = play(mix, position, 96, 0.0f).last;
    check(last == 199.0f / 200, "the last of many changes is heard");

    // The callback on its own thread, as in the engines.
    std::atomic<bool> running{true};
    std::thread audio([&] {
        int64_t frame = 0;
        while (running.load()) play(mix, frame, 96, 0.0f);
    });
    for (int i = 0; i < 300; ++i) mix.replace(constant(0.25f, 4800));
    mix.awaitHandover();
    running = false;
    audio.join();

    GlidingGain gain;
    gain.reset(1.0f);
    gain.begin(0.5f, 100);
    float previous = 1.0f;
    for (int i = 0; i < 100; ++i) {
        const float value = gain.next();
        check(previous - value > 0.0f && previous - value < 0.01f, "the master volume glides");
        previous = value;
    }
    gain.end();
    gain.begin(0.5f, 100);
    check(gain.next() == 0.5f, "the master volume arrives exactly");
    std::puts("playback mix OK");
    return 0;
}
