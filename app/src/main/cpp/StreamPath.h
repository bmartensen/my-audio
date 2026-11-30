#pragma once

namespace myaudio {

/**
 * The audio path a take must open on, as its calibration measured it: a different path (e.g. the shared
 * legacy path while another stream still holds the device) has a different round trip, so the calibrated
 * latency would be wrong. Values cross JNI as ints.
 */
enum class StreamPath {
    Any = 0,            // no requirement (no calibration, or one from before the path was stored)
    MMap = 1,           // both streams on the MMAP fast path
    MMapExclusive = 2,  // both streams MMAP and exclusive
};

inline StreamPath toStreamPath(int value) {
    switch (value) {
        case 1: return StreamPath::MMap;
        case 2: return StreamPath::MMapExclusive;
        default: return StreamPath::Any;
    }
}

/** Why the last start failed; read by NativeAudio.lastStartError(). */
enum TransportStartError {
    kTransportStartOk = 0,
    kTransportStartFailed = 1,
    kTransportPathDiffers = 2,  // the streams opened, but not on the calibrated path, even after retrying
};

}  // namespace myaudio
