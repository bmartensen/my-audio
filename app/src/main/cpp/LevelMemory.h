#pragma once

#include <cstdint>
#include <deque>
#include <mutex>
#include <string>
#include <vector>

namespace myaudio {

/**
 * Gains that need a whole track or song to measure: normalisation, level matching and the master loudness. A full
 * render notes them, so a stream with the same settings has the right level from its first sample. They are kept next
 * to the project's takes and are only a memory: without them a stream starts from an estimate.
 */
class LevelMemory {
public:
    /** Loads what was noted for the project of [takePath] (<project>/tracks/<take>.wav), unless it is loaded. */
    void open(const std::string &takePath);
    /** False without a note of exactly [count] gains under [key]. */
    bool find(const std::string &key, size_t count, std::vector<float> &gains);
    void note(const std::string &key, const std::vector<float> &gains);
    /** Writes new notes to the project folder. */
    void save();

private:
    struct Entry {
        uint64_t key;
        std::vector<float> gains;
    };
    static constexpr size_t kEntries = 256;
    std::mutex mLock;
    std::string mFile;            // empty: not a project folder, nothing is stored
    std::deque<Entry> mEntries;   // oldest first
    bool mChanged = false;
};

}  // namespace myaudio
