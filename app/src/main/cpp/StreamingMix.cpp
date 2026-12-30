#include "StreamingMix.h"

#include <algorithm>
#include <chrono>
#include <cmath>
#include <condition_variable>
#include <functional>
#include <mutex>
#include <thread>

#include "EffectStages.h"
#include "LevelMemory.h"
#include "Log.h"
#include "Loudness.h"
#include "RenderCache.h"
#include "Tone.h"
#include "Wav.h"

#if defined(__ANDROID__)
#include <sys/resource.h>
#include <unistd.h>
#elif defined(_WIN32)
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#endif

namespace myaudio {
namespace {

constexpr const char *kTag = "MyAudioStream";
constexpr int kSampleRate = kProjectSampleRate;
constexpr int64_t kAhead = kSampleRate * 7 / 2;      // computed ahead of the playback position
constexpr int64_t kFarAhead = kSampleRate * 18;      // on a device that hardly keeps up
constexpr int64_t kStartBuffer = kSampleRate / 10;   // enough to start on a fast one
constexpr double kFast = 0.6;                        // computing time per second of music
constexpr int64_t kLead = kSampleRate / 5;           // where a stream aims that takes over from a playing mix
constexpr int64_t kFarBehind = kSampleRate;          // then catching up takes longer than starting anew
constexpr int64_t kWarmUp = kSampleRate / 2;         // settles compressors, amp models and tape
constexpr int64_t kLongestWarmUp = kSampleRate * 2;  // with a reverb
constexpr int64_t kTail = kSampleRate * 12;          // effects ring on at most this long after a take
constexpr int kExcerpt = kSampleRate * 3 / 2;
constexpr int kRefinedParts = 6;

/** Streaming keeps the music going, so it goes before renders and the interface. */
void raisePriority() {
#if defined(__ANDROID__)
    setpriority(PRIO_PROCESS, static_cast<id_t>(gettid()), -10);
#elif defined(_WIN32)
    SetThreadPriority(GetCurrentThread(), THREAD_PRIORITY_ABOVE_NORMAL);
#endif
}

/** Runs a function for every index on a few threads that stay alive between calls. */
class Team {
public:
    explicit Team(size_t helpers) {
        for (size_t i = 0; i < helpers; ++i) mThreads.emplace_back([this] { help(); });
    }

    ~Team() {
        {
            std::lock_guard<std::mutex> guard(mLock);
            mStop = true;
        }
        mWake.notify_all();
        for (std::thread &thread : mThreads) thread.join();
    }

    void run(size_t count, const std::function<void(size_t)> &work) {
        if (mThreads.empty() || count < 2) {
            for (size_t i = 0; i < count; ++i) work(i);
            return;
        }
        {
            std::lock_guard<std::mutex> guard(mLock);
            mWork = &work;
            mCount = count;
            mNext = 0;
            mOpen = count;
        }
        mWake.notify_all();
        std::unique_lock<std::mutex> lock(mLock);
        drain(lock);
        mDone.wait(lock, [this] { return mOpen == 0; });
        mWork = nullptr;
    }

private:
    void drain(std::unique_lock<std::mutex> &lock) {
        while (mWork != nullptr && mNext < mCount) {
            const size_t index = mNext++;
            const auto &work = *mWork;
            lock.unlock();
            work(index);
            lock.lock();
            if (--mOpen == 0) mDone.notify_one();
        }
    }

    void help() {
        raisePriority();
        std::unique_lock<std::mutex> lock(mLock);
        while (!mStop) {
            mWake.wait(lock, [this] { return mStop || (mWork != nullptr && mNext < mCount); });
            drain(lock);
        }
    }

    std::mutex mLock;
    std::condition_variable mWake;
    std::condition_variable mDone;
    std::vector<std::thread> mThreads;
    const std::function<void(size_t)> *mWork = nullptr;
    size_t mCount = 0;
    size_t mNext = 0;
    size_t mOpen = 0;
    bool mStop = false;
};

/** The longest time a chain needs to reach the state it has within the song. */
int64_t warmUpOf(const std::vector<EffectSlot> &chain) {
    int64_t frames = chain.empty() ? 0 : kWarmUp;
    for (const EffectSlot &slot : chain) {
        if (slot.type == EffectType::Reverb) {
            frames = std::max(frames, static_cast<int64_t>(slot.parameters[0] * kSampleRate));
        }
    }
    return std::min(frames, kLongestWarmUp);
}

/** One take running through its effects block by block, or the finished track once it is in the cache. */
class TrackStream {
public:
    TrackStream(const TrackSource &source, RenderCache &cache, LevelMemory &levels)
        : mSource(source), mCache(cache), mKey(renderKey(source)) {
        mFinished = cache.find(mKey);
        if (!mFinished) openTake(levels);
        mAudible = mFinished != nullptr || mDry != nullptr || mReader != nullptr;
        if (mFinished) {
            mStereoInput = mFinished->stereoInput;
            mLength = static_cast<int64_t>(mFinished->left.size());
        }
        if (mStereoInput) balanceGains(source.pan, mPanLeft, mPanRight);
        else panGains(source.pan, mPanLeft, mPanRight);
    }

    bool audible() const { return mAudible; }
    /** True while the effects run here instead of coming from the cache. */
    bool live() const { return !mFinished; }
    int64_t warmUp() const { return mFinished ? 0 : warmUpOf(mSource.effects); }
    int64_t endFrame() const { return mSource.offsetFrames + mLength; }

    /** Back to silence, before continuing somewhere else. */
    void restart() {
        mSegment = 0;
        mRinging = false;
        if (mFinished) return;
        bool stereo = mStereoInput;
        mStages = buildEffectStages(mSource.effects, stereo, kSampleRate,
                                    [this](size_t slot, bool) { return mLevels[slot + 1]; });
    }

    /** Computes the frames [frame, frame + count) of the track before volume and pan. */
    void compute(int64_t frame, int count) {
        mLeft.resize(static_cast<size_t>(count));
        mRight.resize(static_cast<size_t>(count));
        const int64_t first = frame - mSource.offsetFrames;
        if (mFinished) {
            copyFinished(first, count);
            return;
        }
        mSilent = first + count <= mSource.leadFrames() ? !mRinging : first >= mLength + kTail;
        if (mSilent) return;
        mRinging = true;
        readDry(first, count);
        for (const auto &stage : mStages) stage->process(mLeft.data(), mRight.data(), count);
        // The full render got this far meanwhile: glide over to it and save the effort.
        if (--mUntilLookup <= 0) {
            mUntilLookup = 24;
            if (auto finished = mCache.find(mKey)) {
                const std::vector<float> ownLeft = mLeft;
                const std::vector<float> ownRight = mRight;
                mFinished = std::move(finished);
                mStages.clear();
                copyFinished(first, count);
                for (int i = 0; i < count; ++i) {
                    const float in = static_cast<float>(i) / static_cast<float>(count);
                    mLeft[i] = ownLeft[i] + in * (mLeft[i] - ownLeft[i]);
                    mRight[i] = ownRight[i] + in * (mRight[i] - ownRight[i]);
                }
            }
        }
    }

    void addTo(float *left, float *right, int64_t frame, int count) {
        if (mSilent) return;
        for (int i = 0; i < count; ++i) {
            if (frame + i < 0) continue;
            const float gain = mSource.gain * envelopeGain(mSource.volumeEnvelope, frame + i, mSegment);
            left[i] += gain * mPanLeft * mLeft[i];
            right[i] += gain * mPanRight * mRight[i];
        }
    }

private:
    void openTake(LevelMemory &levels) {
        const bool cleaned = mSource.metronomeBpm > 0.0f || !mSource.referencePath.empty();
        auto take = std::make_unique<WavReader>();
        if (!take->open(mSource.path) || take->sampleRate() != kSampleRate) {
            MYAUDIO_LOGW(kTag, "Skipping unreadable track");
            return;
        }
        mStereoInput = take->channels() == 2;
        mLength = take->frames();
        const bool known = levels.find(mKey, levelCount(mSource.effects), mLevels);
        if (!mStereoInput && cleaned) {
            auto clean = std::make_unique<WavReader>();
            if (!mSource.cachePath.empty() && clean->open(mSource.cachePath) && clean->channels() == 1 &&
                clean->sampleRate() == kSampleRate && clean->frames() == mLength) {
                take = std::move(clean);
            } else {
                // Cleaning needs the whole take; its result is kept on disk, so this happens once.
                auto dry = std::make_shared<RenderedTrack>();
                float gain = 1.0f;
                if (!loadProcessedTake(mSource, dry->left, dry->right, &gain)) return;
                mDry = std::move(dry);
            }
        }
        if (!mDry) mReader = std::move(take);
        // An estimate serves until a full render knows the exact levels.
        const std::string estimate = "about\n" + mKey;
        if (!known && !levels.find(estimate, levelCount(mSource.effects), mLevels)) {
            measure();
            levels.note(estimate, mLevels);
        }
        if (mDry) mLevels[0] = 1.0f;  // already normalised
    }

    /** The exact normalisation and, from the louder parts of the take, an estimate of the level matches. */
    void measure() {
        mLevels.assign(levelCount(mSource.effects), 1.0f);
        const bool normalize = !std::isnan(mSource.normalizeDb) && !mDry;  // a cleaned take is normalised already
        const bool match = std::any_of(mSource.effects.begin(), mSource.effects.end(), [](const EffectSlot &slot) {
            return slot.type == EffectType::AirwindowsLevelMatched || slot.type == EffectType::AmpModelLevelMatched ||
                   slot.type == EffectType::CabinetLevelMatched;
        });
        if (!normalize && !match) return;
        float peak = 0.0f;
        std::vector<std::pair<double, int64_t>> parts;  // energy, first frame
        for (int64_t first = 0; first < mLength; first += kExcerpt) {
            mLeft.resize(kExcerpt);
            mRight.resize(kExcerpt);
            readDry(first, kExcerpt);
            double energy = 0.0;
            for (int i = 0; i < kExcerpt; ++i) {
                peak = std::max({peak, std::fabs(mLeft[i]), std::fabs(mRight[i])});
                energy += static_cast<double>(mLeft[i]) * mLeft[i] + static_cast<double>(mRight[i]) * mRight[i];
            }
            parts.emplace_back(energy, first);
        }
        if (normalize && peak > 1e-6f) mLevels[0] = std::pow(10.0f, mSource.normalizeDb / 20.0f) / peak;
        if (!match || parts.empty()) return;
        // The loudness of a take is that of its louder parts; quiet ones are gated.
        std::sort(parts.begin(), parts.end(), std::greater<>());
        std::vector<float> left;
        std::vector<float> right;
        for (const size_t rank : {parts.size() / 10, parts.size() * 3 / 10, parts.size() / 2}) {
            readDry(parts[rank].second, kExcerpt);
            left.insert(left.end(), mLeft.begin(), mLeft.end());
            right.insert(right.end(), mRight.begin(), mRight.end());
        }
        bool stereo = mStereoInput;
        if (!stereo) right.clear();
        std::vector<float> matches;
        applyEffectChain(mSource.effects, left, right, stereo, kSampleRate, &matches);
        std::copy(matches.begin(), matches.end(), mLevels.begin() + 1);
    }

    /** The cleaned, normalised take from its sample [first] on; mono on both channels. */
    void readDry(int64_t first, int count) {
        const int64_t lead = mSource.leadFrames();
        if (mDry) {
            for (int i = 0; i < count; ++i) {
                const int64_t index = first + i;
                mLeft[i] = index >= 0 && index < mLength ? mDry->left[static_cast<size_t>(index)] : 0.0f;
                mRight[i] = mLeft[i];
            }
            return;
        }
        const int channels = mReader->channels();
        mPcm.resize(static_cast<size_t>(count) * channels);
        mReader->read(first, count, mPcm.data());
        const float gain = (mLevels.empty() ? 1.0f : mLevels[0]) / 32768.0f;
        for (int i = 0; i < count; ++i) {
            const bool silent = first + i < lead;
            mLeft[i] = silent ? 0.0f : gain * mPcm[static_cast<size_t>(i) * channels];
            mRight[i] = silent ? 0.0f : gain * mPcm[static_cast<size_t>(i) * channels + channels - 1];
        }
    }

    void copyFinished(int64_t first, int count) {
        const RenderedTrack &track = *mFinished;
        const auto length = static_cast<int64_t>(track.left.size());
        mSilent = first + count <= 0 || first >= length;
        if (mSilent) return;
        const std::vector<float> &right = track.right.empty() ? track.left : track.right;
        for (int i = 0; i < count; ++i) {
            const int64_t index = first + i;
            const bool inside = index >= 0 && index < length;
            mLeft[i] = inside ? track.left[static_cast<size_t>(index)] : 0.0f;
            mRight[i] = inside ? right[static_cast<size_t>(index)] : 0.0f;
        }
    }

    const TrackSource mSource;
    RenderCache &mCache;
    const std::string mKey;
    std::shared_ptr<const RenderedTrack> mFinished;
    std::shared_ptr<const RenderedTrack> mDry;  // a take that had to be cleaned here
    std::unique_ptr<WavReader> mReader;
    std::vector<std::unique_ptr<EffectStage>> mStages;
    std::vector<float> mLevels;  // normalisation, then the level match of every slot
    std::vector<int16_t> mPcm;
    std::vector<float> mLeft;
    std::vector<float> mRight;
    int64_t mLength = 0;
    float mPanLeft = 1.0f;
    float mPanRight = 1.0f;
    size_t mSegment = 0;
    int mUntilLookup = 24;
    bool mStereoInput = false;
    bool mAudible = false;
    bool mSilent = false;
    bool mRinging = false;  // the take has begun, so its effects may still sound
};

}  // namespace

class StreamingMix::Worker {
public:
    Worker(StreamingMix &mix, const std::vector<TrackSource> &sources, const std::vector<EffectSlot> &master, int64_t start,
           bool playing, const std::atomic<int64_t> &position, RenderCache &cache, LevelMemory &levels)
        : mMix(mix), mMaster(master), mPosition(position), mCache(cache), mLevelMemory(levels), mSources(sources) {
        const auto begin = std::chrono::steady_clock::now();
        if (!sources.empty()) levels.open(sources.front().path);
        std::vector<std::unique_ptr<TrackStream>> tracks(sources.size());
        const size_t helpers = sources.empty() ? 0 : std::min<size_t>(sources.size(),
                std::clamp<size_t>(std::thread::hardware_concurrency() / 2, 1, 4)) - 1;
        mTeam = std::make_unique<Team>(helpers);
        mTeam->run(sources.size(), [&](size_t i) { tracks[i] = std::make_unique<TrackStream>(sources[i], cache, levels); });
        for (auto &track : tracks) {
            if (!track->audible()) continue;
            mix.mFrames = std::max(mix.mFrames, track->endFrame());
            mTracks.push_back(std::move(track));
        }
        // The key of the last full render of these settings; else the last one that had this master chain.
        const size_t count = levelCount(master);
        const bool exact = levels.find(mixKey(sources, master), count, mGains);
        if (!exact && !levels.find(chainKey(), count, mGains)) {
            // Two excerpts are heard sooner; more follow while it plays.
            mGains = measureLevels(2);
            mGains.resize(count, 1.0f);
            levels.note(chainKey(), mGains);
        }
        mGain = mGains[0];
        restart(playing ? start + kLead : start);
        mStarted = begin;
        mThread = std::thread([this] { run(); });
        if (!exact) mRefiner = std::thread([this] { refine(); });
    }

    ~Worker() {
        mStop = true;
        if (mRefiner.joinable()) mRefiner.join();
        mThread.join();
    }

private:
    std::string chainKey() const { return "chain\n" + mixKey({}, mMaster); }

    /** The summed tracks of a few excerpts spread over the song, through fresh effects. */
    bool sumExcerpts(int parts, std::vector<float> &left, std::vector<float> &right) {
        std::vector<std::unique_ptr<TrackStream>> tracks;
        for (const TrackSource &source : mSources) {
            if (mStop) return false;
            tracks.push_back(std::make_unique<TrackStream>(source, mCache, mLevelMemory));
            if (!tracks.back()->audible()) tracks.pop_back();
        }
        for (int part = 0; part < parts; ++part) {
            const int64_t first = mMix.mFrames * (2 * part + 1) / (2 * parts);
            const size_t offset = left.size();
            left.resize(offset + kExcerpt, 0.0f);
            right.resize(offset + kExcerpt, 0.0f);
            for (auto &track : tracks) {
                track->restart();
                for (int done = 0; done < kExcerpt; done += kBlock) {
                    if (mStop) return false;
                    const int count = std::min(kBlock, kExcerpt - done);
                    track->compute(first + done, count);
                    track->addTo(left.data() + offset + done, right.data() + offset + done, first + done, count);
                }
            }
        }
        return true;
    }

    std::vector<float> measureLevels(int parts) {
        std::vector<float> left;
        std::vector<float> right;
        std::vector<float> gains(levelCount(mMaster), 1.0f);
        if (!sumExcerpts(parts, left, right)) return {};
        bool stereo = true;
        std::vector<float> matches;
        applyEffectChain(mMaster, left, right, stereo, kSampleRate, &matches);
        std::copy(matches.begin(), matches.end(), gains.begin() + 1);
        const double loudness = integratedLoudnessStreamed(left, right);
        if (std::isfinite(loudness)) {
            gains[0] = static_cast<float>(std::pow(10.0, std::min<double>(kMasterLufs - loudness, kMasterMaxGainDb) / 20.0));
        }
        return gains;
    }

    /** A better loudness for the changed settings, while the stream already plays with the previous one. */
    void refine() {
        const std::vector<float> gains = measureLevels(kRefinedParts);
        if (gains.empty() || mStop) return;
        // The running master chain keeps its level matches, so their difference goes into the loudness gain.
        float gain = gains[0];
        for (size_t i = 1; i < gains.size(); ++i) gain *= gains[i] / mGains[i];
        mTarget.store(gain);
        mLevelMemory.note(chainKey(), gains);
    }

    void restart(int64_t at) {
        mMix.mOpen.store(false, std::memory_order_release);
        mMix.mStart.store(INT64_MAX, std::memory_order_release);
        at = std::clamp<int64_t>(at, 0, mMix.mFrames);
        int64_t warmUp = warmUpOf(mMaster);
        for (const auto &track : mTracks) warmUp = std::max(warmUp, track->warmUp());
        mTeam->run(mTracks.size(), [this](size_t i) { mTracks[i]->restart(); });
        bool stereo = true;
        mStages = buildEffectStages(mMaster, stereo, kSampleRate, [this](size_t slot, bool) { return mGains[slot + 1]; });
        mLimiter = std::make_unique<PeakLimiter>(kMasterCeilingDb, kSampleRate);
        mNext = std::max<int64_t>(0, at - warmUp);
        mOutput = mNext;
        mFrom = at;
        // The first frames count as written once they are.
        mMix.mEnd.store(at, std::memory_order_release);
        mMix.mStart.store(at, std::memory_order_release);
    }

    /** How much has to be buffered at [position] so that playing on does not run dry. */
    int64_t neededBuffer(int64_t position) const {
        if (mSpeed < kFast) return kStartBuffer;
        if (mSpeed < 1.0) return kSampleRate * 2;
        // Slower than real time: what is missing by the end of the song, or as much as the ring holds.
        const auto remaining = static_cast<double>(mMix.mFrames - position);
        return std::min(kFarAhead - kSampleRate, static_cast<int64_t>(remaining * (1.0 - 1.0 / mSpeed)) + kSampleRate);
    }

    void run() {
        raisePriority();
        bool first = true;
        double busy = 0.0;
        int64_t computed = 0;
        while (!mStop) {
            const int64_t position = mPosition.load(std::memory_order_relaxed);
            const int64_t start = mMix.mStart.load(std::memory_order_relaxed);
            const int64_t end = mMix.mEnd.load(std::memory_order_relaxed);
            const bool heard = mMix.mHeard.load(std::memory_order_relaxed);
            // Stay close to the position: it jumps with a seek, and a stream waiting to take over may fall behind.
            if (heard ? position < std::max(start, end - kCapacity + 2 * kBlock) || position > end
                      : position > end + kFarBehind || position < start - kFarBehind) {
                restart(heard ? position : position + kLead);
                continue;
            }
            const int64_t buffered = end - std::max(position, start);
            if (mMix.mOpen.load(std::memory_order_relaxed)) {
                if (heard && end < mMix.mFrames && buffered < kBlock) {
                    mMix.mOpen.store(false, std::memory_order_release);
                    MYAUDIO_LOGW(kTag, "Stream ran dry at %.1f s, computing takes %.0f %% of real time",
                                 static_cast<double>(position) / kSampleRate, 100.0 * mSpeed);
                }
            } else if (end >= mMix.mFrames || buffered >= neededBuffer(position)) {
                mMix.mOpen.store(true, std::memory_order_release);
            }
            if (end >= mMix.mFrames || end - position >= (mSpeed < kFast ? kAhead : kFarAhead)) {
                std::this_thread::sleep_for(std::chrono::milliseconds(10));
                continue;
            }
            const auto before = std::chrono::steady_clock::now();
            block();
            const double seconds = std::chrono::duration<double>(std::chrono::steady_clock::now() - before).count();
            busy += seconds;
            mSpeed += 0.1 * (seconds * kSampleRate / kBlock - mSpeed);
            computed += kBlock;
            if (computed >= kSampleRate) {
                const auto load = static_cast<float>(busy * kSampleRate / static_cast<double>(computed));
                if (load > mMix.mLoad.load(std::memory_order_relaxed)) mMix.mLoad.store(load, std::memory_order_relaxed);
                busy = 0.0;
                computed = 0;
            }
            if (first && mMix.mEnd.load(std::memory_order_relaxed) > mFrom) {
                first = false;
                const auto live = std::count_if(mTracks.begin(), mTracks.end(), [](const auto &t) { return t->live(); });
                MYAUDIO_LOGI(kTag, "Stream of %zu tracks (%d live) ready after %lld ms", mTracks.size(), static_cast<int>(live),
                             static_cast<long long>(std::chrono::duration_cast<std::chrono::milliseconds>(
                                     std::chrono::steady_clock::now() - mStarted).count()));
            }
        }
    }

    void block() {
        const int64_t frame = mNext;
        mTeam->run(mTracks.size(), [&](size_t i) { mTracks[i]->compute(frame, kBlock); });
        std::fill(mLeft.begin(), mLeft.end(), 0.0f);
        std::fill(mRight.begin(), mRight.end(), 0.0f);
        // In the order of the full render, which gives the same sums.
        for (const auto &track : mTracks) track->addTo(mLeft.data(), mRight.data(), frame, kBlock);
        for (const auto &stage : mStages) stage->process(mLeft.data(), mRight.data(), kBlock);
        const float target = mTarget.load();
        for (int i = 0; i < kBlock; ++i) {
            // About a second for a refined level, so it is not heard as a step.
            if (target > 0.0f) mGain += (target - mGain) * (1.0f / kSampleRate);
            mLeft[i] *= mGain;
            mRight[i] *= mGain;
        }
        mNext += kBlock;
        const int count = mLimiter->process(mLeft.data(), mRight.data(), kBlock);
        for (int i = 0; i < count; ++i, ++mOutput) {
            if (mOutput < mFrom) continue;
            mMix.mLeft[static_cast<size_t>(mOutput % kCapacity)] = mLeft[i];
            mMix.mRight[static_cast<size_t>(mOutput % kCapacity)] = mRight[i];
        }
        if (mOutput > mFrom) mMix.mEnd.store(mOutput, std::memory_order_release);
    }

    StreamingMix &mMix;
    const std::vector<EffectSlot> mMaster;
    const std::atomic<int64_t> &mPosition;
    RenderCache &mCache;
    LevelMemory &mLevelMemory;
    const std::vector<TrackSource> mSources;
    std::unique_ptr<Team> mTeam;
    std::vector<std::unique_ptr<TrackStream>> mTracks;
    std::vector<std::unique_ptr<EffectStage>> mStages;
    std::unique_ptr<PeakLimiter> mLimiter;
    std::vector<float> mGains;  // loudness, then the level match of every master slot
    std::atomic<float> mTarget{0.0f};  // refined loudness gain, 0 = none yet
    float mGain = 1.0f;
    double mSpeed = 0.0;  // smoothed computing time per second of music
    std::vector<float> mLeft = std::vector<float>(kBlock);
    std::vector<float> mRight = std::vector<float>(kBlock);
    int64_t mNext = 0;    // next frame to compute
    int64_t mOutput = 0;  // next frame the limiter gives out
    int64_t mFrom = 0;    // first frame that counts; before it the effects warm up
    std::chrono::steady_clock::time_point mStarted;
    std::atomic<bool> mStop{false};
    std::thread mThread;
    std::thread mRefiner;
};

StreamingMix::StreamingMix(const std::vector<TrackSource> &sources, const std::vector<EffectSlot> &master, int64_t start,
                           bool playing, const std::atomic<int64_t> &position, RenderCache &cache, LevelMemory &levels) {
    mWorker = std::make_unique<Worker>(*this, sources, master, start, playing, position, cache, levels);
}

StreamingMix::~StreamingMix() {
    if (mHeard) MYAUDIO_LOGI(kTag, "Stream ended, highest load %.0f %%", 100.0f * load());
}

bool StreamingMix::ready(int64_t frame, int count) const {
    if (!mOpen.load(std::memory_order_acquire)) return false;
    const int64_t start = mStart.load(std::memory_order_acquire);
    const int64_t end = mEnd.load(std::memory_order_acquire);
    // Two blocks in reserve: the worker may already be overwriting the oldest one.
    return frame >= std::max(start, end - kCapacity + 2 * kBlock) && std::min(frame + count, mFrames) <= end;
}

void StreamingMix::read(int64_t frame, float &left, float &right) const {
    const bool inside = frame >= 0 && frame < mFrames;
    left = inside ? mLeft[static_cast<size_t>(frame % kCapacity)] : 0.0f;
    right = inside ? mRight[static_cast<size_t>(frame % kCapacity)] : 0.0f;
}

void mixExcerpt(const std::vector<TrackSource> &sources, int64_t start, int64_t frames, RenderCache &cache,
                LevelMemory &levels, std::vector<float> &left, std::vector<float> &right) {
    constexpr int kChunk = 4096;
    left.assign(static_cast<size_t>(frames), 0.0f);
    right.assign(static_cast<size_t>(frames), 0.0f);
    if (!sources.empty()) levels.open(sources.front().path);
    for (const TrackSource &source : sources) {
        TrackStream track(source, cache, levels);
        if (!track.audible()) continue;
        track.restart();
        for (int64_t frame = std::max<int64_t>(0, start - track.warmUp()); frame < start; frame += kChunk) {
            track.compute(frame, static_cast<int>(std::min<int64_t>(kChunk, start - frame)));
        }
        for (int64_t done = 0; done < frames; done += kChunk) {
            const int count = static_cast<int>(std::min<int64_t>(kChunk, frames - done));
            track.compute(start + done, count);
            track.addTo(left.data() + done, right.data() + done, start + done, count);
        }
    }
}

}  // namespace myaudio
