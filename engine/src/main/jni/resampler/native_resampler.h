#pragma once

#include <vector>
#include <cstdint>
#include <cmath>
#include <memory>

/**
 * Streaming windowed-sinc (Kaiser) resampler for interleaved float audio.
 *
 * The filter needs [filterLen / 2] frames of lookahead, so output lags the input by that many
 * input frames; the unconsumed tail of each block is carried over in an internal history buffer.
 */
class NativeResampler {
public:
    NativeResampler(int srcRate, int dstRate, int channels, int quality);

    ~NativeResampler() = default;

    int process(const float *input, int inFrames, float *output, int maxOutFrames, float gain);

    void reset();

    /** Upper bound on the frames a single process() call can produce for [inFrames] of input. */
    int maxOutputFrames(int inFrames) const;

    int channelCount() const { return channels; }

private:
    int srcRate;
    int dstRate;
    int channels;
    int quality;

    int filterLen;
    int oversample;
    std::vector<float> filterCoeffs;

    std::vector<float> history;
    std::vector<float> sumA;
    std::vector<float> sumB;

    double timePos;
    double timeStep;

    void buildFilter();
};
