#pragma once

#include <functional>
#include <memory>
#include <vector>

#include "ProjectMix.h"

namespace myaudio {

/** One effect of a chain as a running processor; it sounds like the offline render for any block size. */
class EffectStage {
public:
    virtual ~EffectStage() = default;
    /** Processes [frames] of both channels in place; a mono signal enters on both. Never allocates. */
    virtual void process(float *left, float *right, int frames) = 0;
};

/**
 * Builds the stages of [chain]. [stereo] says whether the input is stereo and then whether the output is.
 * [levelMatch] supplies the gain of a level-matched slot, which a running signal cannot measure itself.
 */
std::vector<std::unique_ptr<EffectStage>> buildEffectStages(
        const std::vector<EffectSlot> &chain, bool &stereo, int sampleRate,
        const std::function<float(size_t slot, bool stereoInput)> &levelMatch);

}  // namespace myaudio
