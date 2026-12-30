#pragma once

#include <cstdint>
#include <cstdio>
#include <string>
#include <vector>

namespace myaudio {

/** Reads a mono 16-bit PCM WAV file. Returns false for missing files or other formats. */
bool readWavMono16(const std::string &path, std::vector<int16_t> &samples, int &sampleRate);

/** Reads interleaved mono/stereo PCM16; samples.size() / channels is the frame count. */
bool readWav16(const std::string &path, std::vector<int16_t> &samples, int &sampleRate, int &channels);

/** Reads any part of a mono/stereo PCM16 WAV file, so long takes need not be loaded as a whole. */
class WavReader {
public:
    ~WavReader();
    WavReader() = default;
    WavReader(const WavReader &) = delete;
    WavReader &operator=(const WavReader &) = delete;
    bool open(const std::string &path);
    int64_t frames() const { return mFrames; }
    int channels() const { return mChannels; }
    int sampleRate() const { return mSampleRate; }
    /** Reads [count] interleaved frames from [frame] on; what lies outside the file is silent. */
    void read(int64_t frame, int count, int16_t *samples);

private:
    FILE *mFile = nullptr;
    int64_t mData = 0;   // byte offset of the first sample
    int64_t mNext = -1;  // frame the file position stands at
    int64_t mFrames = 0;
    int mChannels = 1;
    int mSampleRate = 0;
};

/** Streams interleaved PCM16 to a WAV file; sizes in the header are patched by finish(). */
class WavWriter {
public:
    ~WavWriter();
    bool open(const std::string &path, int sampleRate, int channels = 1);
    /** Writes count audio frames (count * channels samples). */
    bool write(const int16_t *samples, size_t count);
    /** Finalises the header and closes the file; returns the number of frames written. */
    int64_t finish();

private:
    FILE *mFile = nullptr;
    int64_t mFrames = 0;
    int mChannels = 1;
};

}  // namespace myaudio
