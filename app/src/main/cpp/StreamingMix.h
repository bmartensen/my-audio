#pragma once

#include <atomic>
#include <cstdint>
#include <memory>
#include <string>
#include <vector>

#include "PlaybackMix.h"
#include "ProjectMix.h"

namespace myaudio {

/**
 * The project mix computed while it is played: a worker thread runs the tracks' effects, the master chain and the
 * master stage a few seconds ahead of the playback position, with the processors of the full render. Playback thus
 * starts and follows a change at once, however long the song is.
 *
 * Levels that need the whole song come from [LevelMemory], where the last full render noted them, and are otherwise
 * estimated from excerpts. A stream that starts within the song first runs its effects over the music just before, so
 * reverbs and compressors are in the state they would have there.
 *
 * The worker measures how fast the device computes. Where it is barely or not faster than real time, the stream
 * holds playback back, at the start and after running dry, until enough is buffered to play on.
 */
class StreamingMix : public MixSource {
public:
    /**
     * Starts computing at [start] (project frame). [position] is the playback position to stay ahead of and must
     * outlive the stream. [playing]: another mix is heard meanwhile, so the stream aims a little ahead of it.
     */
    StreamingMix(const std::vector<TrackSource> &sources, const std::vector<EffectSlot> &master, int64_t start,
                 bool playing, const std::atomic<int64_t> &position, RenderCache &cache, LevelMemory &levels);
    ~StreamingMix() override;

    int64_t frames() const override { return mFrames; }
    bool ready(int64_t frame, int count) const override;
    void read(int64_t frame, float &left, float &right) const override;
    void heard() override { mHeard.store(true, std::memory_order_relaxed); }
    bool streaming() const override { return true; }

    /** The largest computing time per second of music so far, for the log; below 1 the stream keeps up. */
    float load() const { return mLoad.load(std::memory_order_relaxed); }

private:
    class Worker;
    static constexpr int64_t kCapacity = 1 << 20;  // 21.8 s
    static constexpr int kBlock = 2048;

    int64_t mFrames = 0;
    std::vector<float> mLeft = std::vector<float>(kCapacity);  // ring, indexed by project frame
    std::vector<float> mRight = std::vector<float>(kCapacity);
    // Valid project frames: from mStart to mEnd, as far back as the ring reaches.
    std::atomic<int64_t> mStart{INT64_MAX};
    std::atomic<int64_t> mEnd{INT64_MIN};
    std::atomic<bool> mHeard{false};
    std::atomic<bool> mOpen{false};  // enough is buffered to play
    std::atomic<float> mLoad{0.0f};
    std::unique_ptr<Worker> mWorker;
};

/**
 * The summed [sources] with their effects, volume and pan before the master chain, only from [start] for [frames]
 * frames; for listening to the master's effects without rendering the song.
 */
void mixExcerpt(const std::vector<TrackSource> &sources, int64_t start, int64_t frames, RenderCache &cache,
                LevelMemory &levels, std::vector<float> &left, std::vector<float> &right);

}  // namespace myaudio
