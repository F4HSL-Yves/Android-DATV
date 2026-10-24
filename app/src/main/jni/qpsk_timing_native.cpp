#include <jni.h>

#include <algorithm>
#include <cmath>
#include <vector>

namespace {
constexpr double kPi = 3.14159265358979323846;
constexpr double kAlpha = 0.025;
constexpr double kBeta = 0.00002;
constexpr double kMaxRateError = 0.005;
double sign(double value) { return value >= 0.0 ? 1.0 : -1.0; }
}  // namespace

extern "C" JNIEXPORT jint JNICALL
Java_fr_yvespetit_dvbs2rx_iio_NativeQpskTiming_recoverNative(
    JNIEnv* env, jobject, jdoubleArray reArray, jdoubleArray imArray,
    jdouble start, jdouble nominalStep, jdoubleArray sampledReArray,
    jdoubleArray sampledImArray, jint initialCount) {
    if (!reArray || !imArray || !sampledReArray || !sampledImArray ||
        !std::isfinite(start) || start < 0.0 ||
        !std::isfinite(nominalStep) || nominalStep <= 0.0) return -1;
    const int inputCount = env->GetArrayLength(reArray);
    const int capacity = env->GetArrayLength(sampledReArray);
    if (inputCount < 2 || env->GetArrayLength(imArray) != inputCount ||
        env->GetArrayLength(sampledImArray) != capacity ||
        initialCount < 0 || initialCount > capacity) return -1;

    const int probeCount = std::min(static_cast<int>(initialCount), 2048);
    std::vector<double> re(inputCount), im(inputCount);
    std::vector<double> sampledRe(capacity), sampledIm(capacity);
    env->GetDoubleArrayRegion(reArray, 0, inputCount, re.data());
    env->GetDoubleArrayRegion(imArray, 0, inputCount, im.data());
    env->GetDoubleArrayRegion(sampledReArray, 0, probeCount, sampledRe.data());
    env->GetDoubleArrayRegion(sampledImArray, 0, probeCount, sampledIm.data());
    if (env->ExceptionCheck()) return -1;

    double previousFourthRe = 0.0, previousFourthIm = 0.0;
    double crossRe = 0.0, crossIm = 0.0;
    for (int index = 0; index < probeCount; ++index) {
        const double squaredRe = sampledRe[index] * sampledRe[index] -
            sampledIm[index] * sampledIm[index];
        const double squaredIm = 2.0 * sampledRe[index] * sampledIm[index];
        const double fourthRe = squaredRe * squaredRe - squaredIm * squaredIm;
        const double fourthIm = 2.0 * squaredRe * squaredIm;
        if (index > 0) {
            crossRe += fourthRe * previousFourthRe + fourthIm * previousFourthIm;
            crossIm += fourthIm * previousFourthRe - fourthRe * previousFourthIm;
        }
        previousFourthRe = fourthRe;
        previousFourthIm = fourthIm;
    }
    const double residual = std::atan2(crossIm, crossRe) / 4.0;
    double fourthSumRe = 0.0, fourthSumIm = 0.0;
    for (int index = 0; index < probeCount; ++index) {
        const double phase = -residual * index;
        const double c = std::cos(phase), s = std::sin(phase);
        const double valueRe = sampledRe[index] * c - sampledIm[index] * s;
        const double valueIm = sampledRe[index] * s + sampledIm[index] * c;
        const double squaredRe = valueRe * valueRe - valueIm * valueIm;
        const double squaredIm = 2.0 * valueRe * valueIm;
        fourthSumRe += squaredRe * squaredRe - squaredIm * squaredIm;
        fourthSumIm += 2.0 * squaredRe * squaredIm;
    }
    const double carrierPhase = (std::atan2(fourthSumIm, fourthSumRe) - kPi) / 4.0;

    double position = start, omega = nominalStep;
    const double minOmega = nominalStep * (1.0 - kMaxRateError);
    const double maxOmega = nominalStep * (1.0 + kMaxRateError);
    double previousRe = 0.0, previousIm = 0.0;
    double previousDecisionRe = 0.0, previousDecisionIm = 0.0;
    double rotationRe = std::cos(-carrierPhase);
    double rotationIm = std::sin(-carrierPhase);
    const double rotationStepRe = std::cos(-residual);
    const double rotationStepIm = std::sin(-residual);
    int count = 0;
    while (count < capacity && position + 1.0 < inputCount) {
        const int sampleIndex = static_cast<int>(position);
        const double fraction = position - sampleIndex;
        const double rawRe = re[sampleIndex] * (1.0 - fraction) +
            re[sampleIndex + 1] * fraction;
        const double rawIm = im[sampleIndex] * (1.0 - fraction) +
            im[sampleIndex + 1] * fraction;
        sampledRe[count] = rawRe;
        sampledIm[count] = rawIm;

        const double valueRe = rawRe * rotationRe - rawIm * rotationIm;
        const double valueIm = rawRe * rotationIm + rawIm * rotationRe;
        const double decisionRe = sign(valueRe);
        const double decisionIm = sign(valueIm);
        double error = 0.0;
        if (count > 0) {
            error = previousDecisionRe * valueRe - decisionRe * previousRe +
                previousDecisionIm * valueIm - decisionIm * previousIm;
            error /= std::fabs(valueRe) + std::fabs(valueIm) +
                std::fabs(previousRe) + std::fabs(previousIm) + 1e-9;
            omega = std::clamp(omega + kBeta * error, minOmega, maxOmega);
        }
        position += omega + kAlpha * error;
        previousRe = valueRe;
        previousIm = valueIm;
        previousDecisionRe = decisionRe;
        previousDecisionIm = decisionIm;
        const double nextRotationRe = rotationRe * rotationStepRe -
            rotationIm * rotationStepIm;
        rotationIm = rotationRe * rotationStepIm + rotationIm * rotationStepRe;
        rotationRe = nextRotationRe;
        ++count;
    }
    env->SetDoubleArrayRegion(sampledReArray, 0, count, sampledRe.data());
    env->SetDoubleArrayRegion(sampledImArray, 0, count, sampledIm.data());
    return env->ExceptionCheck() ? -1 : count;
}
