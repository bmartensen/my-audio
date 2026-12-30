#pragma once

#include <algorithm>
#include <array>
#include <atomic>
#include <chrono>
#include <cstdint>
#include <memory>
#include <mutex>
#include <thread>
#include <utility>
#include <vector>

namespace myaudio {

/** What the transport can play: stereo samples after the master stage, addressed by project frame. */
class MixSource {
public:
    virtual ~MixSource() = default;
    /** Where the music ends. */
    virtual int64_t frames() const = 0;
    /** Audio thread: whether [count] frames from [frame] on can be read now. */
    virtual bool ready(int64_t frame, int count) const = 0;
    /** Audio thread: the sample at [frame], silent outside of the music. */
    virtual void read(int64_t frame, float &left, float &right) const = 0;
    /** Audio thread: tells the source that it is being played, not just waiting to take over. */
    virtual void heard() {}
    /** True for a source that computes its samples while they are played. */
    virtual bool streaming() const { return false; }
};

/** A completely rendered mix. */
struct StereoMix : MixSource {
    std::vector<float> left;
    std::vector<float> right;
    int64_t frames() const override { return static_cast<int64_t>(left.size()); }
    bool ready(int64_t, int) const override { return true; }
    void read(int64_t frame, float &l, float &r) const override {
        const bool inside = frame >= 0 && frame < frames();
        l = inside ? left[static_cast<size_t>(frame)] : 0.0f;
        r = inside ? right[static_cast<size_t>(frame)] : 0.0f;
    }
};

/**
 * The mix the transport plays. While a stream runs, a newly rendered mix is handed to the audio callback without
 * locks and crossfaded in at the same position; the callback never allocates, frees or waits. Replaced mixes are
 * deleted on a control thread. A stream that is not ready yet takes over once it is; a stream that runs dry holds the
 * playback position until it continues.
 *
 * Playback runs to the longest mix heard since it started, so muting the last sounding track plays silence instead
 * of ending the song.
 */
class PlaybackMix {
public:
    static constexpr int kFadeFrames = 1440;  // 30 ms at 48 kHz

    PlaybackMix() = default;
    PlaybackMix(const PlaybackMix &) = delete;
    PlaybackMix &operator=(const PlaybackMix &) = delete;
    ~PlaybackMix() { set(nullptr); }

    /** Control thread, no stream running: [mix] is played from the next start on. */
    void set(std::unique_ptr<MixSource> mix) {
        std::lock_guard<std::mutex> guard(mControl);
        delete mPending.exchange(nullptr);
        collect();
        delete std::exchange(mIncoming, nullptr);
        delete std::exchange(mFading, nullptr);
        delete std::exchange(mActive, mix.release());
        if (mActive != nullptr) mActive->heard();
        mFadePosition = 0;
        mFrames.store(mActive != nullptr ? mActive->frames() : 0);
    }

    /**
     * Control thread, before a stream starts: finishes a handover the ended stream no longer took up and forgets
     * the length of the previous run.
     */
    void settle() {
        std::unique_ptr<MixSource> latest;
        {
            std::lock_guard<std::mutex> guard(mControl);
            latest.reset(mPending.exchange(nullptr));
            if (!latest) latest.reset(std::exchange(mIncoming, nullptr));
            if (!latest) latest.reset(std::exchange(mActive, nullptr));
        }
        set(std::move(latest));
    }

    /** Control thread, no stream running: whether the mix to play is a stream. */
    bool streaming() const { return mActive != nullptr && mActive->streaming(); }

    /** Control thread, while a stream plays: crossfades to [mix]. One not yet taken up is superseded. */
    void replace(std::unique_ptr<MixSource> mix) {
        std::lock_guard<std::mutex> guard(mControl);
        collect();
        mFrames.store(std::max(mFrames.load(), mix->frames()));
        delete mPending.exchange(mix.release(), std::memory_order_acq_rel);
    }

    /** Control thread: frees the replaced mix once the crossfade is over; gives up when no stream takes it. */
    void awaitHandover() {
        for (int i = 0; i < 25; ++i) {
            std::this_thread::sleep_for(std::chrono::milliseconds(20));
            std::lock_guard<std::mutex> guard(mControl);
            if (collect()) return;
        }
    }

    /** Where playback ends; 0 without a mix. */
    int64_t frames() const { return mFrames.load(std::memory_order_relaxed); }

    /**
     * Audio thread, at the start of each block of [count] frames from [position] on. False while the mix to play is
     * not ready: then the block is silent and the position stays.
     */
    bool beginBlock(int64_t position, int count) {
        if (mIncoming == nullptr || hasFreeSlot()) {
            if (MixSource *next = mPending.exchange(nullptr, std::memory_order_acq_rel)) {
                if (mIncoming != nullptr) retire(mIncoming);
                mIncoming = next;
            }
        }
        if (mIncoming != nullptr && mFading == nullptr && mIncoming->ready(position, count)) {
            mFading = std::exchange(mActive, std::exchange(mIncoming, nullptr));
            // Nothing to fade from: take the new mix as it is.
            mFadePosition = mFading == nullptr ? kFadeFrames : 0;
            mActive->heard();
        }
        if (mActive == nullptr) return true;
        if (!mActive->ready(position, count)) return false;
        // An old mix that cannot follow any more fades from silence.
        mFadingReady = mFading != nullptr && mFading->ready(position, count);
        return true;
    }

    /** Audio thread: the mix at [frame], silent outside of it. */
    void sample(int64_t frame, float &left, float &right) {
        read(mActive, frame, left, right);
        if (mFading == nullptr) return;
        float oldLeft;
        float oldRight;
        read(mFadingReady ? mFading : nullptr, frame, oldLeft, oldRight);
        // Both mixes hold the same music, so a linear fade keeps the level.
        const float in = static_cast<float>(std::min(mFadePosition, kFadeFrames)) / kFadeFrames;
        left = oldLeft + in * (left - oldLeft);
        right = oldRight + in * (right - oldRight);
        ++mFadePosition;
    }

    /** Audio thread, at the end of each block: hands a faded-out mix back for deletion. */
    void endBlock() {
        if (mFading == nullptr || mFadePosition < kFadeFrames) return;
        // With all slots taken it stays, inaudible, until the next block.
        if (retire(mFading)) mFading = nullptr;
    }

private:
    static void read(const MixSource *mix, int64_t frame, float &left, float &right) {
        left = right = 0.0f;
        if (mix != nullptr) mix->read(frame, left, right);
    }

    /** Audio thread: hands a source back for deletion; false if there is no room. */
    bool retire(MixSource *mix) {
        for (auto &slot : mRetired) {
            MixSource *empty = nullptr;
            if (slot.compare_exchange_strong(empty, mix, std::memory_order_acq_rel)) return true;
        }
        return false;
    }

    bool hasFreeSlot() const {
        return std::any_of(mRetired.begin(), mRetired.end(),
                           [](const auto &slot) { return slot.load(std::memory_order_acquire) == nullptr; });
    }

    /** Deletes what the callback handed back; true if there was anything. */
    bool collect() {
        bool any = false;
        for (auto &slot : mRetired) {
            if (MixSource *old = slot.exchange(nullptr, std::memory_order_acq_rel)) {
                delete old;
                any = true;
            }
        }
        return any;
    }

    std::mutex mControl;  // control threads only
    std::atomic<MixSource *> mPending{nullptr};
    std::array<std::atomic<MixSource *>, 6> mRetired{};
    std::atomic<int64_t> mFrames{0};
    // Owned by the audio thread while a stream runs, otherwise by the control thread.
    MixSource *mActive = nullptr;
    MixSource *mIncoming = nullptr;  // taken over once it is ready
    MixSource *mFading = nullptr;
    bool mFadingReady = false;
    int mFadePosition = 0;
};

/** Playback level that glides to a new value within one block, so moving the master volume does not click. */
class GlidingGain {
public:
    void reset(float gain) { mGain = gain; }
    /** Audio thread: the step per frame that reaches [target] after [frames]; read values with next(). */
    void begin(float target, int frames) {
        mTarget = target;
        mStep = frames > 0 ? (target - mGain) / static_cast<float>(frames) : 0.0f;
    }
    float next() { return mGain += mStep; }
    void end() { mGain = mTarget; }

private:
    float mGain = 1.0f;
    float mTarget = 1.0f;
    float mStep = 0.0f;
};

}  // namespace myaudio
