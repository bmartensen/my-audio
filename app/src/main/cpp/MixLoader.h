#pragma once

#include <atomic>
#include <cstdint>
#include <memory>
#include <vector>

#include "LevelMemory.h"
#include "PlaybackMix.h"
#include "ProjectMix.h"
#include "RenderCache.h"
#include "StreamingMix.h"

namespace myaudio {

/**
 * Makes the mixes both engines play. Every state of the project has a [version] that grows with each change; once a
 * newer one is announced, renders of older ones give up and their results are not played.
 */
class MixLoader {
public:
    void announce(int64_t version) { mNewest.store(version); }
    bool outdated(int64_t version) const { return version < mNewest.load(); }

    /** The complete mix; null if a newer version was announced meanwhile. Blocks. */
    std::unique_ptr<MixSource> render(int64_t version, const std::vector<TrackSource> &sources,
                                      const std::vector<EffectSlot> &master) {
        // Takes a moment and lets Play start at once while the render is still running.
        if (!sources.empty()) estimate(sources, master);
        auto mix = std::make_unique<StereoMix>();
        try {
            renderProjectMix(sources, master, mix->left, mix->right,
                             {&mCache, &mLevels, [this, version] { return outdated(version); }});
        } catch (const RenderAbandoned &) {
            return nullptr;
        }
        return mix;
    }

    /** Has the levels a stream of these settings needs noted, unless they are. */
    void estimate(const std::vector<TrackSource> &sources, const std::vector<EffectSlot> &master) {
        mLevels.open(sources.front().path);
        std::vector<float> gains;
        if (mLevels.find(mixKey(sources, master), levelCount(master), gains)) return;
        const std::atomic<int64_t> start{0};
        StreamingMix(sources, master, 0, false, start, mCache, mLevels);
    }

    std::unique_ptr<MixSource> stream(const std::vector<TrackSource> &sources, const std::vector<EffectSlot> &master,
                                      int64_t start, bool playing, const std::atomic<int64_t> &position) {
        return std::make_unique<StreamingMix>(sources, master, start, playing, position, mCache, mLevels);
    }

    void excerpt(const std::vector<TrackSource> &sources, int64_t start, int64_t frames, std::vector<float> &left,
                 std::vector<float> &right) {
        mixExcerpt(sources, start, frames, mCache, mLevels, left, right);
    }

    void releaseTracks() { mCache.clear(); }

private:
    RenderCache mCache{RenderCache::deviceBudget()};
    LevelMemory mLevels;
    std::atomic<int64_t> mNewest{0};
};

}  // namespace myaudio
