#include "TrackProcessing.h"

#include <algorithm>
#include <cmath>

#include "Metronome.h"
#include "Reverb.h"

namespace myaudio {
namespace {

// Click removal filter: 512 taps (10.7 ms) starting 32 frames before the grid. Longer filters did
// not remove more on real Pixel 9 takes; the remaining click is non-linear speaker distortion.
constexpr int kTaps = 512;
constexpr int kPreTaps = 32;

/** Solves the symmetric positive definite system A x = b in place (A is n x n, row-major). */
bool choleskySolve(std::vector<double> &a, std::vector<double> &b, int n) {
    for (int j = 0; j < n; ++j) {
        double diagonal = a[j * n + j];
        for (int k = 0; k < j; ++k) diagonal -= a[j * n + k] * a[j * n + k];
        if (diagonal <= 0.0) return false;
        const double root = std::sqrt(diagonal);
        a[j * n + j] = root;
        for (int i = j + 1; i < n; ++i) {
            double value = a[i * n + j];
            for (int k = 0; k < j; ++k) value -= a[i * n + k] * a[j * n + k];
            a[i * n + j] = value / root;
        }
    }
    for (int i = 0; i < n; ++i) {
        double value = b[i];
        for (int k = 0; k < i; ++k) value -= a[i * n + k] * b[k];
        b[i] = value / a[i * n + i];
    }
    for (int i = n - 1; i >= 0; --i) {
        double value = b[i];
        for (int k = i + 1; k < n; ++k) value -= a[k * n + i] * b[k];
        b[i] = value / a[i * n + i];
    }
    return true;
}

std::vector<double> autocorrelation(const std::vector<float> &signal, int lags) {
    std::vector<double> result(lags, 0.0);
    for (int lag = 0; lag < lags; ++lag) {
        for (size_t n = 0; n + lag < signal.size(); ++n) result[lag] += static_cast<double>(signal[n]) * signal[n + lag];
    }
    return result;
}

}  // namespace

float removeMetronome(std::vector<float> &samples, int64_t offsetFrames, float bpm, float volume, int sampleRate) {
    if (samples.empty() || bpm <= 0.0f || volume <= 0.0f) return 0.0f;
    const ClickGrid grid(bpm, sampleRate);
    const auto length = static_cast<int64_t>(samples.size());
    const int clickLength = static_cast<int>(ClickGrid::click(false).size());
    const int span = clickLength + kTaps;  // samples influenced by one click

    // Beat-synchronous sums of the recording per click type: the least-squares problem only needs
    // the recording around the beats, and summing first keeps the cost independent of the length.
    std::vector<double> sums[2] = {std::vector<double>(span, 0.0), std::vector<double>(span, 0.0)};
    int64_t beats[2] = {0, 0};
    const int64_t firstBeat = std::max<int64_t>(0, grid.beatAt(offsetFrames));
    for (int64_t beat = firstBeat;; ++beat) {
        const int64_t start = grid.beatStart(beat) - offsetFrames - kPreTaps;  // track index of the window
        if (start >= length) break;
        if (start < 0 || start + span > length) continue;
        const int type = ClickGrid::isAccent(beat) ? 1 : 0;
        for (int j = 0; j < span; ++j) sums[type][j] += samples[start + j];
        ++beats[type];
    }
    if (beats[0] + beats[1] < 4) return 0.0f;

    // Normal equations: R(a, b) = autocorrelation of the reference at lag a - b (clicks never
    // overlap), p(a) = cross-correlation of recording and reference at tap a.
    std::vector<double> autocorr(kTaps, 0.0);
    std::vector<double> cross(kTaps, 0.0);
    for (int type = 0; type < 2; ++type) {
        if (beats[type] == 0) continue;
        const std::vector<float> &click = ClickGrid::click(type == 1);
        const std::vector<double> clickAutocorr = autocorrelation(click, kTaps);
        for (int lag = 0; lag < kTaps; ++lag) autocorr[lag] += beats[type] * volume * volume * clickAutocorr[lag];
        for (int tap = 0; tap < kTaps; ++tap) {
            double value = 0.0;
            for (int n = 0; n < clickLength; ++n) value += click[n] * sums[type][n + tap];
            cross[tap] += volume * value;
        }
    }
    std::vector<double> matrix(kTaps * kTaps);
    for (int a = 0; a < kTaps; ++a) {
        for (int b = 0; b < kTaps; ++b) matrix[a * kTaps + b] = autocorr[std::abs(a - b)];
        matrix[a * kTaps + a] += 1e-6 * autocorr[0];  // regularisation
    }
    std::vector<double> filter = cross;
    if (!choleskySolve(matrix, filter, kTaps)) return 0.0f;

    // Pre-compute the modelled click response per type and subtract it at every beat.
    std::vector<float> responses[2];
    for (int type = 0; type < 2; ++type) {
        const std::vector<float> &click = ClickGrid::click(type == 1);
        responses[type].assign(span, 0.0f);
        for (int n = 0; n < clickLength; ++n) {
            for (int tap = 0; tap < kTaps; ++tap) {
                responses[type][n + tap] += static_cast<float>(volume * click[n] * filter[tap]);
            }
        }
    }
    double before = 0.0, after = 0.0;
    for (int64_t beat = firstBeat;; ++beat) {
        const int64_t start = grid.beatStart(beat) - offsetFrames - kPreTaps;
        if (start >= length) break;
        const std::vector<float> &response = responses[ClickGrid::isAccent(beat) ? 1 : 0];
        for (int j = 0; j < span; ++j) {
            const int64_t index = start + j;
            if (index < 0 || index >= length) continue;
            before += static_cast<double>(samples[index]) * samples[index];
            samples[index] -= response[j];
            after += static_cast<double>(samples[index]) * samples[index];
        }
    }
    return after > 0.0 ? static_cast<float>(10.0 * std::log10(before / after)) : 0.0f;
}

bool removeMetronomeWithTemplate(std::vector<float> &samples, int64_t offsetFrames, int64_t startFrame,
                                 int64_t countInFrames, float bpm, int sampleRate, float &removedDb) {
    if (samples.empty() || bpm <= 0.0f || countInFrames <= 0) return false;
    const ClickGrid grid(bpm, sampleRate);
    const auto length = static_cast<int64_t>(samples.size());
    const double framesPerBeat = 60.0 * sampleRate / bpm;
    // Template covers click plus room tail, but always ends before the next beat.
    const int span = static_cast<int>(std::min(0.3 * sampleRate, 0.9 * framesPerBeat));
    auto windowStart = [&](int64_t beat) { return grid.beatStart(beat) - offsetFrames - kPreTaps; };
    auto inside = [&](int64_t start) { return start >= 0 && start + span <= length; };

    // The first beat of the song: the beat at the take's start, or the next one if the start lies between beats.
    int64_t firstSongBeat = grid.beatAt(startFrame);
    if (grid.beatStart(firstSongBeat) < startFrame) ++firstSongBeat;

    // Average the count-in clicks per type (beats before the take's start).
    std::vector<double> templates[2] = {std::vector<double>(span, 0.0), std::vector<double>(span, 0.0)};
    std::vector<int64_t> examples[2];
    for (int64_t beat = grid.beatAt(startFrame - countInFrames); beat < firstSongBeat; ++beat) {
        if (grid.beatStart(beat) < startFrame - countInFrames) continue;
        const int64_t start = windowStart(beat);
        if (!inside(start)) continue;
        const int type = ClickGrid::isAccent(beat) ? 1 : 0;
        for (int j = 0; j < span; ++j) templates[type][j] += samples[start + j];
        examples[type].push_back(start);
    }
    for (int type = 0; type < 2; ++type) {
        if (examples[type].empty()) return false;
        for (double &value : templates[type]) value /= static_cast<double>(examples[type].size());
    }
    // Several examples of one type must agree; otherwise something else was audible (e.g. the
    // musician started early) and the template would paste that sound onto every beat.
    for (int type = 0; type < 2; ++type) {
        if (examples[type].size() < 2) continue;
        double templateEnergy = 0.0;
        for (double value : templates[type]) templateEnergy += value * value;
        for (int64_t start : examples[type]) {
            double deviation = 0.0;
            for (int j = 0; j < span; ++j) {
                const double difference = samples[start + j] - templates[type][j];
                deviation += difference * difference;
            }
            if (deviation > 0.25 * templateEnergy) return false;  // worse than -6 dB agreement
        }
    }

    // One global fit per type over all song beats: gain on the template and on its derivative
    // (a sub-sample shift). The music averages out over the beats; per-beat fits would not.
    double before = 0.0, after = 0.0;
    for (int type = 0; type < 2; ++type) {
        const std::vector<double> &shape = templates[type];
        std::vector<double> slope(span, 0.0);
        for (int j = 1; j + 1 < span; ++j) slope[j] = 0.5 * (shape[j + 1] - shape[j - 1]);
        double tt = 0.0, ts = 0.0, ss = 0.0;
        for (int j = 0; j < span; ++j) {
            tt += shape[j] * shape[j];
            ts += shape[j] * slope[j];
            ss += slope[j] * slope[j];
        }
        double xt = 0.0, xs = 0.0;
        int beats = 0;
        for (int64_t beat = firstSongBeat;; ++beat) {
            const int64_t start = windowStart(beat);
            if (start >= length) break;
            if (ClickGrid::isAccent(beat) != (type == 1) || !inside(start)) continue;
            for (int j = 0; j < span; ++j) {
                xt += samples[start + j] * shape[j];
                xs += samples[start + j] * slope[j];
            }
            ++beats;
        }
        double gain = 1.0, shift = 0.0;
        const double determinant = tt * ss - ts * ts;
        if (beats > 0 && determinant > 0.0) {
            gain = (xt * ss - xs * ts) / (beats * determinant);
            shift = (xs * tt - xt * ts) / (beats * determinant);
        }
        // The count-in heard exactly the same click; a large deviation means the fit chased music.
        if (!(gain > 0.7 && gain < 1.3)) {
            gain = 1.0;
            shift = 0.0;
        }
        for (int64_t beat = firstSongBeat;; ++beat) {
            const int64_t start = windowStart(beat);
            if (start >= length) break;
            if (ClickGrid::isAccent(beat) != (type == 1)) continue;
            for (int j = 0; j < span; ++j) {
                const int64_t index = start + j;
                if (index < 0 || index >= length) continue;
                before += static_cast<double>(samples[index]) * samples[index];
                samples[index] -= static_cast<float>(gain * shape[j] + shift * slope[j]);
                after += static_cast<double>(samples[index]) * samples[index];
            }
        }
    }
    removedDb = after > 0.0 ? static_cast<float>(10.0 * std::log10(before / after)) : 0.0f;
    return true;
}

float normalizePeak(std::vector<float> &samples, float targetDb) {
    float peak = 0.0f;
    for (float sample : samples) peak = std::max(peak, std::fabs(sample));
    if (peak < 1e-6f) return 1.0f;
    const float gain = std::pow(10.0f, targetDb / 20.0f) / peak;
    for (float &sample : samples) sample *= gain;
    return gain;
}
void applyReverb(std::vector<float> &left, std::vector<float> &right, const ReverbParameters &parameters,
                 int sampleRate, bool stereoInput) {
    using fdn::Reverb;
    if (!stereoInput) right = left;
    float dryGain = 1.0f;
    float wetGain = 0.0f;
    if (left.empty() || !fdn::reverbGains(parameters, sampleRate, dryGain, wetGain)) return;
    const auto tail = static_cast<size_t>(fdn::tailSeconds(parameters) * sampleRate);

    Reverb reverb(parameters, sampleRate);
    // A second network preserves the right input, including anti-phase stereo material.
    Reverb rightReverb(parameters, sampleRate);
    const size_t dryLength = left.size();
    left.resize(dryLength + tail, 0.0f);
    right.resize(dryLength + tail, 0.0f);
    for (size_t n = 0; n < left.size(); ++n) {
        const float dry = n < dryLength ? left[n] : 0.0f;
        const float dryRight = n < dryLength ? right[n] : 0.0f;
        float wetLeft = 0.0f;
        float wetRight = 0.0f;
        reverb.process(dry, wetLeft, wetRight);
        if (stereoInput) {
            float unused = 0.0f;
            rightReverb.process(dryRight, unused, wetRight);
        }
        left[n] = dryGain * dry + wetGain * wetLeft;
        right[n] = dryGain * dryRight + wetGain * wetRight;
    }
}

}  // namespace myaudio
