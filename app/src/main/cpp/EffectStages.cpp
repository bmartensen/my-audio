#include "EffectStages.h"

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstring>

#include "AirwindowsEffects.h"
#include "AmpCabinet.h"
#include "Log.h"
#include "Reverb.h"
#include "Tone.h"

namespace myaudio {
namespace {

constexpr const char *kTag = "MyAudioEffects";

/** NaN means "off"; std::isnan is no use here, as fast math assumes there is none. */
bool isOff(float value) {
    uint32_t bits;
    std::memcpy(&bits, &value, sizeof(bits));
    return (bits & 0x7fffffffu) > 0x7f800000u;
}

/** "EQ (My Audio)": EQ, then the linked compressor, as in applyEffectChain. */
class ToneStage : public EffectStage {
public:
    ToneStage(const std::vector<float> &p, int sampleRate)
        : mEq(!isOff(p[0])), mCompress(!isOff(p[3])),
          mLeft({mEq ? p[0] : 0.0f, p[1], p[2]}, sampleRate), mRight({mEq ? p[0] : 0.0f, p[1], p[2]}, sampleRate),
          mCompressor(mCompress ? p[3] : 0.0f, sampleRate) {}

    void process(float *left, float *right, int frames) override {
        for (int i = 0; i < frames; ++i) {
            if (mEq) {
                left[i] = mLeft.process(left[i]);
                right[i] = mRight.process(right[i]);
            }
            if (mCompress) {
                // A mono signal has equal channels, so this is also the mono detector of the offline mix.
                const float gain = mCompressor.gain(std::max(std::fabs(left[i]), std::fabs(right[i])));
                left[i] *= gain;
                right[i] *= gain;
            }
        }
    }

private:
    bool mEq;
    bool mCompress;
    EqFilter mLeft;
    EqFilter mRight;
    Compressor mCompressor;
};

/** "Hall (My Audio)": a mono input feeds one network, a stereo input keeps a second one for the right channel. */
class ReverbStage : public EffectStage {
public:
    ReverbStage(const ReverbParameters &parameters, bool stereoInput, int sampleRate)
        : mStereoInput(stereoInput), mLeft(parameters, sampleRate), mRight(parameters, sampleRate) {
        mActive = fdn::reverbGains(parameters, sampleRate, mDryGain, mWetGain);
    }

    void process(float *left, float *right, int frames) override {
        if (!mActive) {
            if (!mStereoInput) std::copy_n(left, frames, right);
            return;
        }
        for (int i = 0; i < frames; ++i) {
            const float dry = left[i];
            const float dryRight = mStereoInput ? right[i] : dry;
            float wetLeft = 0.0f;
            float wetRight = 0.0f;
            mLeft.process(dry, wetLeft, wetRight);
            if (mStereoInput) {
                float unused = 0.0f;
                mRight.process(dryRight, unused, wetRight);
            }
            left[i] = mDryGain * dry + mWetGain * wetLeft;
            right[i] = mDryGain * dryRight + mWetGain * wetRight;
        }
    }

private:
    bool mStereoInput;
    bool mActive = false;
    float mDryGain = 1.0f;
    float mWetGain = 0.0f;
    fdn::Reverb mLeft;
    fdn::Reverb mRight;
};

class AirwindowsStage : public EffectStage {
public:
    AirwindowsStage(std::unique_ptr<AirwindowsProcessor> processor, float gain)
        : mProcessor(std::move(processor)), mGain(gain) {}

    void process(float *left, float *right, int frames) override {
        mProcessor->process(left, right, frames);
        if (mGain == 1.0f) return;
        for (int i = 0; i < frames; ++i) {
            left[i] *= mGain;
            right[i] *= mGain;
        }
    }

private:
    std::unique_ptr<AirwindowsProcessor> mProcessor;
    float mGain;
};

/** Imported amp model or cabinet; a mono signal is processed once and copied to the right channel. */
class ToneModelStage : public EffectStage {
public:
    ToneModelStage(std::unique_ptr<ToneProcessor> processor, bool stereo, float gain)
        : mProcessor(std::move(processor)), mStereo(stereo), mGain(gain) {}

    void process(float *left, float *right, int frames) override {
        mProcessor->process(left, mStereo ? right : nullptr, frames);
        if (!mStereo) std::copy_n(left, frames, right);
        if (mGain == 1.0f) return;
        for (int i = 0; i < frames; ++i) {
            left[i] *= mGain;
            right[i] *= mGain;
        }
    }

private:
    std::unique_ptr<ToneProcessor> mProcessor;
    bool mStereo;
    float mGain;
};

}  // namespace

std::vector<std::unique_ptr<EffectStage>> buildEffectStages(
        const std::vector<EffectSlot> &chain, bool &stereo, int sampleRate,
        const std::function<float(size_t slot, bool stereoInput)> &levelMatch) {
    // Mirrors applyEffectChain: a mono signal stays mono until a reverb or Airwindows effect makes it stereo.
    std::vector<std::unique_ptr<EffectStage>> stages;
    for (size_t index = 0; index < chain.size(); ++index) {
        const EffectSlot &slot = chain[index];
        const std::vector<float> &p = slot.parameters;
        switch (slot.type) {
            case EffectType::Tone:
                stages.push_back(std::make_unique<ToneStage>(p, sampleRate));
                break;
            case EffectType::Reverb:
                stages.push_back(std::make_unique<ReverbStage>(ReverbParameters{p[0], p[1], p[2], p[3]}, stereo, sampleRate));
                stereo = true;
                break;
            case EffectType::Airwindows:
            case EffectType::AirwindowsLevelMatched: {
                const auto effect = static_cast<int>(p[0]);
                const std::vector<float> values(p.begin() + 1, p.end());
                auto processor = AirwindowsProcessor::create(effect, values, sampleRate);
                if (!processor) {
                    MYAUDIO_LOGW(kTag, "Skipping unknown Airwindows effect %d", effect);
                    break;
                }
                const float match = slot.type == EffectType::AirwindowsLevelMatched
                                    ? levelMatch(index, stereo) : 1.0f;
                stages.push_back(std::make_unique<AirwindowsStage>(std::move(processor), match));
                stereo = true;
                break;
            }
            case EffectType::AmpModel:
            case EffectType::AmpModelLevelMatched:
            case EffectType::Cabinet:
            case EffectType::CabinetLevelMatched: {
                const bool cabinet = slot.type == EffectType::Cabinet || slot.type == EffectType::CabinetLevelMatched;
                const ToneKind kind = cabinet ? ToneKind::Cabinet : ToneKind::AmpModel;
                auto processor = ToneProcessor::create(kind, static_cast<int>(p[0]), cabinet ? 0.0f : p[1],
                                                       cabinet ? 0.0f : p[2], stereo, sampleRate);
                if (!processor) {
                    MYAUDIO_LOGW(kTag, "Skipping missing tone %d", static_cast<int>(p[0]));
                    break;
                }
                const bool match = slot.type == EffectType::AmpModelLevelMatched || slot.type == EffectType::CabinetLevelMatched;
                const float gain = match ? levelMatch(index, stereo) : 1.0f;
                stages.push_back(std::make_unique<ToneModelStage>(std::move(processor), stereo, gain));
                break;
            }
        }
    }
    return stages;
}

}  // namespace myaudio
