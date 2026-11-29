#include "native_resampler.h"
#include <algorithm>
#include <cmath>

#ifndef M_PI
#define M_PI 3.14159265358979323846
#endif

// Modified Bessel function of the first kind of order 0
static double besselI0(double x) {
    double sum = 1.0;
    double d = 1.0;
    for (int i = 1; i <= 20; ++i) {
        d *= x / (2.0 * i);
        sum += d * d;
        if (d * d < 1e-12 * sum) break;
    }
    return sum;
}

NativeResampler::NativeResampler(int srcRate, int dstRate, int channels, int quality)
        : srcRate(srcRate), dstRate(dstRate), channels(channels), quality(quality),
          historyPos(0), timePos(0.0) {
    timeStep = (double) srcRate / dstRate;
    filterLen = quality > 0 ? quality : 32;
    oversample = 32;
    buildFilter();

    // Allocate history buffer (filterLen - 1 frames of history)
    history.assign((filterLen - 1) * channels, 0.0f);
}

void NativeResampler::buildFilter() {
    double scale = std::min(1.0, (double) dstRate / srcRate);
    int numCoeffs = filterLen * oversample;
    filterCoeffs.assign(numCoeffs + 1, 0.0f);

    double beta = 9.0; // Kaiser window beta for ~90dB stopband attenuation
    double i0Beta = besselI0(beta);
    int halfLen = numCoeffs / 2;

    for (int i = 0; i <= numCoeffs; ++i) {
        double x = (double) (i - halfLen) / oversample;
        double arg = M_PI * x * scale;

        double sinc = (arg == 0.0) ? 1.0 : std::sin(arg) / arg;

        double windowArg = (double) (i - halfLen) / halfLen;
        double kaiser =
                besselI0(beta * std::sqrt(std::max(0.0, 1.0 - windowArg * windowArg))) / i0Beta;

        filterCoeffs[i] = (float) (sinc * kaiser * scale);
    }
}

void NativeResampler::reset() {
    std::fill(history.begin(), history.end(), 0.0f);
    historyPos = 0;
    timePos = 0.0;
}

int NativeResampler::process(const float *input, int inFrames, float *output, int maxOutFrames,
                             float gain) {
    int outFrames = 0;
    int halfFilter = filterLen / 2;

    while (outFrames < maxOutFrames) {
        // Position of the current output sample in the input stream (integer and fractional parts)
        int inIndex = (int) timePos;
        double frac = timePos - inIndex;

        if (inIndex >= inFrames) {
            break;
        }

        // Determine filter phase
        int phase = std::lround(frac * oversample);
        if (phase == oversample) {
            phase = 0;
            inIndex++;
        }

        if (inIndex >= inFrames) {
            break;
        }

        for (int c = 0; c < channels; ++c) {
            float sum = 0.0f;
            int coeffStart = phase;

            for (int k = 0; k < filterLen; ++k) {
                int sampleIdx = inIndex - halfFilter + 1 + k;
                float sample = 0.0f;

                if (sampleIdx < 0) {
                    // Pull from history
                    int histIdx = historyPos + sampleIdx;
                    if (histIdx >= 0 && histIdx < (filterLen - 1)) {
                        sample = history[histIdx * channels + c];
                    }
                } else if (sampleIdx < inFrames) {
                    // Pull from input buffer
                    sample = input[sampleIdx * channels + c];
                }

                sum += sample * filterCoeffs[coeffStart + k * oversample];
            }
            output[outFrames * channels + c] = sum * gain;
        }

        timePos += timeStep;
        outFrames++;
    }

    // Advance fractional time
    int framesConsumed = (int) timePos;
    timePos -= framesConsumed;

    // Update history
    if (framesConsumed > 0) {
        int historySize = filterLen - 1;

        if (framesConsumed >= historySize) {
            // Can fill history entirely from input
            for (int k = 0; k < historySize; ++k) {
                int inIdx = inFrames - historySize + k;
                for (int c = 0; c < channels; ++c) {
                    history[k * channels + c] = input[inIdx * channels + c];
                }
            }
        } else {
            // Shift history
            int shift = framesConsumed;
            int remaining = historySize - shift;

            for (int k = 0; k < remaining; ++k) {
                for (int c = 0; c < channels; ++c) {
                    history[k * channels + c] = history[(k + shift) * channels + c];
                }
            }

            for (int k = 0; k < shift; ++k) {
                int inIdx = inFrames - shift + k;
                for (int c = 0; c < channels; ++c) {
                    history[(remaining + k) * channels + c] = input[inIdx * channels + c];
                }
            }
        }
    }

    return outFrames;
}
