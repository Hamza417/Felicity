// Created by Assistant
#pragma once

#include <vector>
#include <cstdint>
#include <cmath>
#include <memory>

class NativeResampler {
public:
    NativeResampler(int srcRate, int dstRate, int channels, int quality);

    ~NativeResampler() = default;

    int process(const float *input, int inFrames, float *output, int maxOutFrames, float gain);

    void reset();

private:
    int srcRate;
    int dstRate;
    int channels;
    int quality;

    int filterLen;
    int oversample;
    std::vector<float> filterCoeffs;

    std::vector<float> history;
    int historyPos;

    double timePos;
    double timeStep;

    void buildFilter();
};
