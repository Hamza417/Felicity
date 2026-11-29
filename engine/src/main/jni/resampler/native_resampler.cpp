#include "native_resampler.h"
#include <algorithm>
#include <cmath>
#include <cstring>

#ifndef M_PI
#define M_PI 3.14159265358979323846
#endif

// Modified Bessel function of the first kind of order 0
static double besselI0(double x) {
    double sum = 1.0;
    double d = 1.0;
    for (int i = 1; i <= 50; ++i) {
        d *= x / (2.0 * i);
        sum += d * d;
        if (d * d < 1e-14 * sum) break;
    }
    return sum;
}

NativeResampler::NativeResampler(int srcRate, int dstRate, int channels, int quality)
        : srcRate(srcRate), dstRate(dstRate), channels(std::max(1, channels)), quality(quality),
          timePos(0.0) {
    timeStep = (double) srcRate / dstRate;

    // Taps are counted in input frames; when downsampling the kernel is stretched by 1/scale so
    // the number of zero crossings (and thus the stopband quality) is preserved.
    double scale = std::min(1.0, (double) dstRate / srcRate);
    int base = quality > 0 ? quality : 32;
    filterLen = (int) std::ceil(base / scale);
    filterLen = std::max(8, filterLen + (filterLen & 1));
    oversample = 128;
    buildFilter();

    history.assign((filterLen - 1) * this->channels, 0.0f);
    sumA.assign(this->channels, 0.0f);
    sumB.assign(this->channels, 0.0f);
}

void NativeResampler::buildFilter() {
    double scale = std::min(1.0, (double) dstRate / srcRate);
    int numCoeffs = filterLen * oversample;
    // Two extra entries so the linear interpolation of the last tap stays in range.
    filterCoeffs.assign(numCoeffs + 2, 0.0f);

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
    timePos = 0.0;
}

int NativeResampler::maxOutputFrames(int inFrames) const {
    return (int) std::ceil((inFrames + filterLen) / timeStep) + 2;
}

int NativeResampler::process(const float *input, int inFrames, float *output, int maxOutFrames,
                             float gain) {
    if (inFrames <= 0 || maxOutFrames <= 0) return 0;

    const int halfFilter = filterLen / 2;
    const int historySize = filterLen - 1;
    int outFrames = 0;

    while (outFrames < maxOutFrames) {
        // timePos is relative to the start of this block and may be negative (carry-over).
        double base = std::floor(timePos);
        int inIndex = (int) base;

        // The last tap reads input[inIndex + halfFilter]; wait for the next block if it's missing.
        if (inIndex + halfFilter >= inFrames) {
            break;
        }

        // Tap k reads sample (inIndex - halfFilter + 1 + k), at distance (k + 1 - halfFilter - frac)
        // from the output position, which maps to coefficient index k * oversample + q.
        double q = (1.0 - (timePos - base)) * oversample;
        int qi = (int) q;
        float a = (float) (q - qi);
        const float *coeffs = filterCoeffs.data() + qi;

        std::fill(sumA.begin(), sumA.end(), 0.0f);
        std::fill(sumB.begin(), sumB.end(), 0.0f);

        for (int k = 0; k < filterLen; ++k) {
            int sampleIdx = inIndex - halfFilter + 1 + k;
            const float *frame;

            if (sampleIdx < 0) {
                int histIdx = historySize + sampleIdx;
                if (histIdx < 0) continue;
                frame = history.data() + (size_t) histIdx * channels;
            } else {
                frame = input + (size_t) sampleIdx * channels;
            }

            float c0 = coeffs[k * oversample];
            float c1 = coeffs[k * oversample + 1];
            for (int c = 0; c < channels; ++c) {
                sumA[c] += frame[c] * c0;
                sumB[c] += frame[c] * c1;
            }
        }

        float *out = output + (size_t) outFrames * channels;
        for (int c = 0; c < channels; ++c) {
            out[c] = (sumA[c] + a * (sumB[c] - sumA[c])) * gain;
        }

        timePos += timeStep;
        outFrames++;
    }

    // Rebase time to the start of the next block.
    timePos -= inFrames;

    // Keep the last historySize input frames.
    if (inFrames >= historySize) {
        std::memcpy(history.data(), input + (size_t)(inFrames - historySize) * channels,
                    (size_t) historySize * channels * sizeof(float));
    } else {
        size_t keep = (size_t)(historySize - inFrames) * channels;
        std::memmove(history.data(), history.data() + (size_t) inFrames * channels,
                     keep * sizeof(float));
        std::memcpy(history.data() + keep, input,
                    (size_t) inFrames * channels * sizeof(float));
    }

    return outFrames;
}
