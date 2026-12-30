#include "RenderCache.h"

#include <algorithm>

#ifdef _WIN32
#define WIN32_LEAN_AND_MEAN
#define NOMINMAX
#include <windows.h>
#else
#include <unistd.h>
#endif

namespace myaudio {

size_t RenderCache::deviceBudget() {
    constexpr uint64_t kLargest = 512ull * 1024 * 1024;
#ifdef _WIN32
    MEMORYSTATUSEX status{};
    status.dwLength = sizeof(status);
    const uint64_t memory = GlobalMemoryStatusEx(&status) ? status.ullTotalPhys : 0;
#else
    const uint64_t memory = static_cast<uint64_t>(std::max(0L, sysconf(_SC_PHYS_PAGES))) *
                            static_cast<uint64_t>(std::max(0L, sysconf(_SC_PAGESIZE)));
#endif
    return static_cast<size_t>(std::min(kLargest, memory / 8));
}

std::shared_ptr<const RenderedTrack> RenderCache::find(const std::string &key) {
    std::lock_guard<std::mutex> guard(mLock);
    const auto entry = std::find_if(mEntries.begin(), mEntries.end(), [&](const Entry &e) { return e.key == key; });
    if (entry == mEntries.end()) return nullptr;
    mEntries.splice(mEntries.begin(), mEntries, entry);
    return mEntries.front().track;
}

void RenderCache::store(const std::string &key, std::shared_ptr<const RenderedTrack> track,
                        const std::vector<std::string> &inUse) {
    std::lock_guard<std::mutex> guard(mLock);
    const size_t needed = track->bytes();
    for (auto entry = mEntries.end(); mBytes + needed > mBudget && entry != mEntries.begin();) {
        --entry;
        if (std::find(inUse.begin(), inUse.end(), entry->key) != inUse.end()) continue;
        mBytes -= entry->track->bytes();
        entry = mEntries.erase(entry);
    }
    if (mBytes + needed > mBudget) return;
    mBytes += needed;
    mEntries.push_front({key, std::move(track)});
}

void RenderCache::clear() {
    std::lock_guard<std::mutex> guard(mLock);
    mEntries.clear();
    mBytes = 0;
}

size_t RenderCache::bytes() {
    std::lock_guard<std::mutex> guard(mLock);
    return mBytes;
}

}  // namespace myaudio
