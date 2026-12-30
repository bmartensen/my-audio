#include "LevelMemory.h"

#include <algorithm>
#include <filesystem>
#include <fstream>

namespace myaudio {
namespace {

constexpr uint32_t kMagic = 0x314C564Du;  // "MVL1"
constexpr uint32_t kMostGains = 16;

uint64_t hashOf(const std::string &key) {
    uint64_t hash = 14695981039346656037ull;  // FNV-1a
    for (const char c : key) hash = (hash ^ static_cast<unsigned char>(c)) * 1099511628211ull;
    return hash;
}

std::filesystem::path pathOf(const std::string &utf8) {
#if defined(__cpp_char8_t)
    return std::filesystem::path(std::u8string(utf8.begin(), utf8.end()));
#else
    return std::filesystem::u8path(utf8);
#endif
}

template <typename T> bool get(std::ifstream &file, T &value) {
    return static_cast<bool>(file.read(reinterpret_cast<char *>(&value), sizeof(value)));
}

template <typename T> void put(std::ofstream &file, const T &value) {
    file.write(reinterpret_cast<const char *>(&value), sizeof(value));
}

}  // namespace

void LevelMemory::open(const std::string &takePath) {
    const auto tracks = pathOf(takePath).parent_path();
    std::string file;
    if (tracks.filename() == "tracks") {
        const auto name = (tracks.parent_path() / "levels.cache").u8string();  // char8_t from C++20 on
        file.assign(reinterpret_cast<const char *>(name.data()), name.size());
    }
    std::lock_guard<std::mutex> guard(mLock);
    if (file == mFile) return;
    mFile = file;
    mEntries.clear();
    mChanged = false;
    if (mFile.empty()) return;
    std::ifstream in(pathOf(mFile), std::ios::binary);
    uint32_t magic = 0;
    if (!in || !get(in, magic) || magic != kMagic) return;
    Entry entry;
    uint32_t count = 0;
    while (mEntries.size() < kEntries && get(in, entry.key) && get(in, count) && count <= kMostGains) {
        entry.gains.resize(count);
        if (!in.read(reinterpret_cast<char *>(entry.gains.data()), static_cast<std::streamsize>(count * sizeof(float)))) break;
        mEntries.push_back(entry);
    }
}

bool LevelMemory::find(const std::string &key, size_t count, std::vector<float> &gains) {
    const uint64_t hash = hashOf(key);
    std::lock_guard<std::mutex> guard(mLock);
    for (const Entry &entry : mEntries) {
        if (entry.key != hash || entry.gains.size() != count) continue;
        gains = entry.gains;
        return true;
    }
    return false;
}

void LevelMemory::note(const std::string &key, const std::vector<float> &gains) {
    if (gains.size() > kMostGains) return;
    const uint64_t hash = hashOf(key);
    std::lock_guard<std::mutex> guard(mLock);
    const auto known = std::find_if(mEntries.begin(), mEntries.end(), [&](const Entry &e) { return e.key == hash; });
    if (known != mEntries.end()) {
        if (known->gains == gains) return;
        mEntries.erase(known);
    }
    mEntries.push_back({hash, gains});
    if (mEntries.size() > kEntries) mEntries.pop_front();
    mChanged = true;
}

void LevelMemory::save() {
    std::lock_guard<std::mutex> guard(mLock);
    if (!mChanged || mFile.empty()) return;
    mChanged = false;
    const auto target = pathOf(mFile);
    auto temp = target;
    temp += ".tmp";
    {
        std::ofstream out(temp, std::ios::binary | std::ios::trunc);
        put(out, kMagic);
        for (const Entry &entry : mEntries) {
            put(out, entry.key);
            put(out, static_cast<uint32_t>(entry.gains.size()));
            out.write(reinterpret_cast<const char *>(entry.gains.data()),
                      static_cast<std::streamsize>(entry.gains.size() * sizeof(float)));
        }
        if (!out) return;
    }
    std::error_code ignored;
    std::filesystem::rename(temp, target, ignored);
}

}  // namespace myaudio
