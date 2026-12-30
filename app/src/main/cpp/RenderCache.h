#pragma once

#include <cstdint>
#include <list>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

namespace myaudio {

/** A take after cleanup, normalisation and its effect chain, before volume, envelope and pan. */
struct RenderedTrack {
    std::vector<float> left;
    std::vector<float> right;  // empty for a mono result
    std::vector<float> levels;  // normalisation, then the level match of every slot (1 = none)
    bool stereoInput = false;  // a stereo file uses the balance instead of the mono pan
    size_t bytes() const { return (left.size() + right.size()) * sizeof(float); }
};

/**
 * Keeps rendered tracks of the open project, so a change renders only what it touches: volume, pan, mute and solo
 * reuse every track, an effect setting renders one. Bounded by a memory budget; what does not fit is rendered again.
 */
class RenderCache {
public:
    explicit RenderCache(size_t budgetBytes) : mBudget(budgetBytes) {}

    /** The budget for this device: an eighth of its memory, at most 512 MB. */
    static size_t deviceBudget();

    std::shared_ptr<const RenderedTrack> find(const std::string &key);
    /** Keeps [track], dropping the longest unused ones for it, but never one in [inUse]. */
    void store(const std::string &key, std::shared_ptr<const RenderedTrack> track, const std::vector<std::string> &inUse);
    void clear();
    size_t bytes();

private:
    struct Entry {
        std::string key;
        std::shared_ptr<const RenderedTrack> track;
    };
    std::mutex mLock;
    std::list<Entry> mEntries;  // most recently used first
    size_t mBytes = 0;
    const size_t mBudget;
};

}  // namespace myaudio
