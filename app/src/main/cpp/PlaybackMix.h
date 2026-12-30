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

/** A rendered stereo project mix after the master stage; index = project frame. */
struct StereoMix {
    std::vector<float> left;
    std::vector<float> right;
    int64_t frames() const { return static_cast<int64_t>(left.size()); }
};

/**
 * The mix the transport plays. While a stream runs, a newly rendered mix is handed to the audio callback without
 * locks and crossfaded in at the same position; the callback never allocates, frees or waits. Replaced mixes are
 * deleted on a control thread.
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
    void set(std::unique_ptr<StereoMix> mix) {
        std::lock_guard<std::mutex> guard(mControl);
        delete mPending.exchange(nullptr);
        collect();
        delete std::exchange(mFading, nullptr);
        delete std::exchange(mActive, mix.release());
        mFadePosition = 0;
        mFrames.store(mActive != nullptr ? mActive->frames() : 0);
    }

    /**
     * Control thread, before a stream starts: finishes a handover the ended stream no longer took up and forgets
     * the length of the previous run.
     */
    void settle() {
        std::unique_ptr<StereoMix> latest;
        {
            std::lock_guard<std::mutex> guard(mControl);
            latest.reset(mPending.exchange(nullptr));
            if (!latest) latest.reset(std::exchange(mActive, nullptr));
        }
        set(std::move(latest));
    }

    /** Control thread, while a stream plays: crossfades to [mix]. One not yet taken up is superseded. */
    void replace(std::unique_ptr<StereoMix> mix) {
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

    /** Audio thread, at the start of each block. */
    void beginBlock() {
        if (mFading != nullptr) return;
        StereoMix *next = mPending.exchange(nullptr, std::memory_order_acq_rel);
        if (next == nullptr) return;
        mFading = std::exchange(mActive, next);
        mFadePosition = 0;
        // Nothing to fade from: take the new mix as it is.
        if (mFading == nullptr) mFadePosition = kFadeFrames;
    }

    /** Audio thread: the mix at [frame], silent outside of it. */
    void sample(int64_t frame, float &left, float &right) {
        read(mActive, frame, left, right);
        if (mFading == nullptr) return;
        float oldLeft;
        float oldRight;
        read(mFading, frame, oldLeft, oldRight);
        // Both mixes hold the same music, so a linear fade keeps the level.
        const float in = static_cast<float>(std::min(mFadePosition, kFadeFrames)) / kFadeFrames;
        left = oldLeft + in * (left - oldLeft);
        right = oldRight + in * (right - oldRight);
        ++mFadePosition;
    }

    /** Audio thread, at the end of each block: hands a faded-out mix back for deletion. */
    void endBlock() {
        if (mFading == nullptr || mFadePosition < kFadeFrames) return;
        for (auto &slot : mRetired) {
            StereoMix *empty = nullptr;
            if (slot.compare_exchange_strong(empty, mFading, std::memory_order_acq_rel)) {
                mFading = nullptr;
                return;
            }
        }
        // All slots taken: keep it, inaudible, and try again with the next block.
    }

private:
    static void read(const StereoMix *mix, int64_t frame, float &left, float &right) {
        const bool inside = mix != nullptr && frame >= 0 && frame < mix->frames();
        left = inside ? mix->left[static_cast<size_t>(frame)] : 0.0f;
        right = inside ? mix->right[static_cast<size_t>(frame)] : 0.0f;
    }

    /** Deletes what the callback handed back; true if there was anything. */
    bool collect() {
        bool any = false;
        for (auto &slot : mRetired) {
            if (StereoMix *old = slot.exchange(nullptr, std::memory_order_acq_rel)) {
                delete old;
                any = true;
            }
        }
        return any;
    }

    std::mutex mControl;  // control threads only
    std::atomic<StereoMix *> mPending{nullptr};
    std::array<std::atomic<StereoMix *>, 4> mRetired{};
    std::atomic<int64_t> mFrames{0};
    // Owned by the audio thread while a stream runs, otherwise by the control thread.
    StereoMix *mActive = nullptr;
    StereoMix *mFading = nullptr;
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
