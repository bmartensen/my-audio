#pragma once

#include <algorithm>
#include <cmath>
#include <deque>
#include <limits>
#include <thread>
#include <utility>
#include <vector>

#include "Tone.h"

namespace myaudio {

/**
 * Integrated loudness in LUFS after ITU-R BS.1770-4 for a 48 kHz stereo signal: K-weighting,
 * 400 ms blocks with 75 % overlap, absolute gate at -70 LUFS and relative gate 10 LU below.
 * Returns -infinity for silence.
 */
inline double integratedLoudness(const std::vector<float> &left, const std::vector<float> &right) {
    const size_t frames = std::min(left.size(), right.size());
    if (frames == 0) return -std::numeric_limits<double>::infinity();
    // K-weighting for 48 kHz, coefficients from the standard: high shelf, then high pass.
    auto kWeighted = [frames](const std::vector<float> &channel) {
        Biquad shelf(1.53512485958697, -2.69169618940638, 1.19839281085285, -1.69065929318241, 0.73248077421585);
        Biquad highPass(1.0, -2.0, 1.0, -1.99004745483398, 0.99007225036621);
        std::vector<double> squares(frames);
        for (size_t i = 0; i < frames; ++i) {
            const double value = highPass.process(shelf.process(channel[i]));
            squares[i] = value * value;
        }
        return squares;
    };
    const std::vector<double> l = kWeighted(left);
    const std::vector<double> r = kWeighted(right);
    constexpr size_t block = 19200;  // 400 ms
    constexpr size_t hop = 4800;     // 100 ms
    std::vector<double> powers;
    for (size_t start = 0; start == 0 || start + block <= frames; start += hop) {
        const size_t end = std::min(start + block, frames);
        double sum = 0.0;
        for (size_t i = start; i < end; ++i) sum += l[i] + r[i];
        powers.push_back(sum / static_cast<double>(end - start));
        if (end == frames) break;
    }
    auto loudness = [](double power) { return -0.691 + 10.0 * std::log10(power); };
    auto gatedMean = [&](double gateLufs) {
        double sum = 0.0;
        size_t count = 0;
        for (double power : powers) {
            if (power > 0.0 && loudness(power) > gateLufs) {
                sum += power;
                ++count;
            }
        }
        return count ? sum / static_cast<double>(count) : 0.0;
    };
    const double absolute = gatedMean(-70.0);
    if (absolute <= 0.0) return -std::numeric_limits<double>::infinity();
    const double relative = gatedMean(loudness(absolute) - 10.0);
    return relative > 0.0 ? loudness(relative) : -std::numeric_limits<double>::infinity();
}

/**
 * The same BS.1770-4 measurement as [integratedLoudness], streamed in 100 ms hops instead of
 * buffering every squared sample, so it stays small for long tracks (level matching runs it twice
 * per effect slot). Results agree with [integratedLoudness] up to summation order.
 */
inline double integratedLoudnessStreamed(const std::vector<float> &left, const std::vector<float> &right) {
    const size_t frames = std::min(left.size(), right.size());
    if (frames == 0) return -std::numeric_limits<double>::infinity();
    constexpr size_t block = 19200;  // 400 ms
    constexpr size_t hop = 4800;     // 100 ms
    auto hopSums = [frames](const std::vector<float> &channel) {
        Biquad shelf(1.53512485958697, -2.69169618940638, 1.19839281085285, -1.69065929318241, 0.73248077421585);
        Biquad highPass(1.0, -2.0, 1.0, -1.99004745483398, 0.99007225036621);
        std::vector<double> sums;
        sums.reserve(frames / hop + 1);
        double sum = 0.0;
        for (size_t i = 0; i < frames; ++i) {
            const double value = highPass.process(shelf.process(channel[i]));
            sum += value * value;
            if ((i + 1) % hop == 0 || i + 1 == frames) {
                sums.push_back(sum);
                sum = 0.0;
            }
        }
        return sums;
    };
    // Both channels at once: this runs for every change of the mix.
    std::vector<double> rightHops;
    std::thread rightChannel([&] { rightHops = hopSums(right); });
    std::vector<double> hops = hopSums(left);
    rightChannel.join();
    for (size_t k = 0; k < hops.size(); ++k) hops[k] += rightHops[k];
    std::vector<double> powers;
    if (frames < block) {
        double total = 0.0;
        for (double h : hops) total += h;
        powers.push_back(total / static_cast<double>(frames));
    } else {
        for (size_t k = 0; k * hop + block <= frames; ++k) {
            powers.push_back((hops[k] + hops[k + 1] + hops[k + 2] + hops[k + 3]) / static_cast<double>(block));
        }
    }
    auto loudness = [](double power) { return -0.691 + 10.0 * std::log10(power); };
    auto gatedMean = [&](double gateLufs) {
        double total = 0.0;
        size_t count = 0;
        for (double power : powers) {
            if (power > 0.0 && loudness(power) > gateLufs) {
                total += power;
                ++count;
            }
        }
        return count ? total / static_cast<double>(count) : 0.0;
    };
    const double absolute = gatedMean(-70.0);
    if (absolute <= 0.0) return -std::numeric_limits<double>::infinity();
    const double relative = gatedMean(loudness(absolute) - 10.0);
    return relative > 0.0 ? loudness(relative) : -std::numeric_limits<double>::infinity();
}

/**
 * Peak limiter: never exceeds [ceilingDb] (sample peak). The gain falls smoothly over [lookaheadMs] before a peak and
 * recovers with [releaseMs]. It runs block by block with the same result for any block size; its output lags the
 * input by delay() samples.
 */
class PeakLimiter {
public:
    PeakLimiter(float ceilingDb, int sampleRate, float lookaheadMs = 5.0f, float releaseMs = 80.0f)
        : mCeiling(std::pow(10.0f, ceilingDb / 20.0f)),
          mWindow(static_cast<size_t>(std::max(1.0f, lookaheadMs * sampleRate / 1000.0f))),
          mRelease(std::exp(-1.0f / (releaseMs * sampleRate / 1000.0f))), mLeft(mWindow), mRight(mWindow),
          // Unity gain before the first frame fills the averaging window.
          mMinimum(mWindow, 1.0f), mSum(static_cast<double>(mWindow)) {}

    int delay() const { return static_cast<int>(mWindow) - 1; }

    /** Limits [frames] in place; returns how many output frames stand at the start of [left]/[right]. */
    int process(float *left, float *right, int frames) {
        int written = 0;
        for (int i = 0; i < frames; ++i, ++mInput) {
            const float peak = std::max(std::fabs(left[i]), std::fabs(right[i]));
            const float needed = peak > mCeiling ? mCeiling / peak : 1.0f;
            // Minimum over the look-ahead window, then a moving average of the same length: the gain ramps down
            // before each peak and is at most the needed gain at the peak itself.
            while (!mCandidates.empty() && mCandidates.back().second >= needed) mCandidates.pop_back();
            mCandidates.emplace_back(mInput, needed);
            const size_t slot = mInput % mWindow;
            const float l = left[i];
            const float r = right[i];
            if (mInput + 1 >= mWindow) {
                const size_t output = mInput + 1 - mWindow;
                while (mCandidates.front().first < output) mCandidates.pop_front();
                const float minimum = mCandidates.front().second;
                float &oldest = mMinimum[output % mWindow];
                mSum += minimum - oldest;
                oldest = minimum;
                const auto target = static_cast<float>(mSum / static_cast<double>(mWindow));
                mGain = target < mGain ? target : mRelease * mGain + (1.0f - mRelease) * target;
                // The oldest delayed sample; with a window of one it is the current one.
                const size_t from = output % mWindow;
                const float outLeft = from == slot ? l : mLeft[from];
                const float outRight = from == slot ? r : mRight[from];
                left[written] = std::clamp(outLeft * mGain, -mCeiling, mCeiling);
                right[written] = std::clamp(outRight * mGain, -mCeiling, mCeiling);
                ++written;
            }
            mLeft[slot] = l;
            mRight[slot] = r;
        }
        return written;
    }

private:
    const float mCeiling;
    const size_t mWindow;
    const float mRelease;
    std::vector<float> mLeft;   // the last mWindow input samples
    std::vector<float> mRight;
    std::vector<float> mMinimum;
    std::deque<std::pair<size_t, float>> mCandidates;
    double mSum;
    size_t mInput = 0;
    float mGain = 1.0f;
};

/** Limits a whole signal, without the running limiter's delay. */
inline void limitPeaks(std::vector<float> &left, std::vector<float> &right, float ceilingDb, int sampleRate) {
    PeakLimiter limiter(ceilingDb, sampleRate);
    const int frames = static_cast<int>(std::min(left.size(), right.size()));
    const int written = limiter.process(left.data(), right.data(), frames);
    // Silence pushes the last frames out.
    std::vector<float> tailLeft(static_cast<size_t>(frames - written) > 0 ? limiter.delay() : 0, 0.0f);
    std::vector<float> tailRight = tailLeft;
    const int rest = limiter.process(tailLeft.data(), tailRight.data(), static_cast<int>(tailLeft.size()));
    const int first = std::max(0, rest - (frames - written));
    std::copy(tailLeft.begin() + first, tailLeft.begin() + rest, left.begin() + written);
    std::copy(tailRight.begin() + first, tailRight.begin() + rest, right.begin() + written);
}

/**
 * Master stage of the mix: brings the integrated loudness to [targetLufs] (boost at most
 * [maxGainDb], so near-silent projects do not lift their noise) and limits peaks to [ceilingDb].
 * Returns the loudness gain.
 */
inline float masterLoudness(std::vector<float> &left, std::vector<float> &right, float targetLufs, float ceilingDb,
                           float maxGainDb, int sampleRate) {
    const double loudness = integratedLoudnessStreamed(left, right);
    if (!std::isfinite(loudness)) return 1.0f;
    const auto gain = static_cast<float>(std::pow(10.0, std::min<double>(targetLufs - loudness, maxGainDb) / 20.0));
    for (float &sample : left) sample *= gain;
    for (float &sample : right) sample *= gain;
    limitPeaks(left, right, ceilingDb, sampleRate);
    return gain;
}

}  // namespace myaudio
