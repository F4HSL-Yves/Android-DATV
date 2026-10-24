#include <jni.h>

#include <algorithm>
#include <cmath>
#include <vector>

namespace {
constexpr int kSettling = 48;
constexpr double kAlpha = 0.045;
constexpr double kBeta = 0.0008;
constexpr double kPi = 3.14159265358979323846;

double sign(double value) { return value >= 0.0 ? 1.0 : -1.0; }
}  // namespace

extern "C" JNIEXPORT jboolean JNICALL
Java_fr_yvespetit_dvbs2rx_iio_NativeQpskCarrier_processNative(
    JNIEnv* env, jobject, jdoubleArray reArray, jdoubleArray imArray,
    jint count, jdoubleArray outReArray, jdoubleArray outImArray,
    jdoubleArray statsArray) {
    if (!reArray || !imArray || !outReArray || !outImArray || !statsArray ||
        count <= kSettling || env->GetArrayLength(reArray) < count ||
        env->GetArrayLength(imArray) < count ||
        env->GetArrayLength(outReArray) != count ||
        env->GetArrayLength(outImArray) != count ||
        env->GetArrayLength(statsArray) < 2) return JNI_FALSE;

    std::vector<double> re(count), im(count), outRe(count), outIm(count);
    env->GetDoubleArrayRegion(reArray, 0, count, re.data());
    env->GetDoubleArrayRegion(imArray, 0, count, im.data());
    if (env->ExceptionCheck()) return JNI_FALSE;

    double fourthReSum = 0.0, fourthImSum = 0.0;
    for (int index = 0; index < count; ++index) {
        const double squaredRe = re[index] * re[index] - im[index] * im[index];
        const double squaredIm = 2.0 * re[index] * im[index];
        fourthReSum += squaredRe * squaredRe - squaredIm * squaredIm;
        fourthImSum += 2.0 * squaredRe * squaredIm;
    }
    const double carrierPhase = (std::atan2(fourthImSum, fourthReSum) - kPi) / 4.0;
    double rotationRe = std::cos(-carrierPhase);
    double rotationIm = std::sin(-carrierPhase);
    double loopFrequency = 0.0, trackedFrequencySum = 0.0;
    for (int index = 0; index < count; ++index) {
        const double valueRe = re[index] * rotationRe - im[index] * rotationIm;
        const double valueIm = re[index] * rotationIm + im[index] * rotationRe;
        outRe[index] = valueRe;
        outIm[index] = valueIm;
        const double denominator = std::fabs(valueRe) + std::fabs(valueIm) + 1e-9;
        const double error =
            (sign(valueRe) * valueIm - sign(valueIm) * valueRe) / denominator;
        loopFrequency += kBeta * error;
        const double phaseStep = -(loopFrequency + kAlpha * error);
        const double squared = phaseStep * phaseStep;
        double stepRe, stepIm;
        if (std::fabs(phaseStep) < 0.2) {
            stepRe = 1.0 - squared / 2.0 + squared * squared / 24.0;
            stepIm = phaseStep * (1.0 - squared / 6.0 + squared * squared / 120.0);
        } else {
            stepRe = std::cos(phaseStep);
            stepIm = std::sin(phaseStep);
        }
        const double nextRotationRe = rotationRe * stepRe - rotationIm * stepIm;
        rotationIm = rotationRe * stepIm + rotationIm * stepRe;
        rotationRe = nextRotationRe;
        if ((index & 1023) == 1023) {
            const double inverseMagnitude = 1.0 / std::sqrt(
                rotationRe * rotationRe + rotationIm * rotationIm);
            rotationRe *= inverseMagnitude;
            rotationIm *= inverseMagnitude;
        }
        if (index >= kSettling) trackedFrequencySum += loopFrequency;
    }
    double axisSum = 0.0;
    for (int index = kSettling; index < count; ++index) {
        axisSum += (std::fabs(outRe[index]) + std::fabs(outIm[index])) / 2.0;
    }
    const int usefulCount = count - kSettling;
    const double axis = axisSum / usefulCount;
    if (axis < 1e-6) return JNI_FALSE;
    double errorPower = 0.0;
    for (int index = kSettling; index < count; ++index) {
        const double errorRe = outRe[index] - sign(outRe[index]) * axis;
        const double errorIm = outIm[index] - sign(outIm[index]) * axis;
        errorPower += errorRe * errorRe + errorIm * errorIm;
    }
    const double signalPower = usefulCount * 2.0 * axis * axis;
    const double stats[2] = {
        10.0 * std::log10(signalPower / std::max(errorPower, 1e-12)),
        trackedFrequencySum / usefulCount,
    };
    env->SetDoubleArrayRegion(outReArray, 0, count, outRe.data());
    env->SetDoubleArrayRegion(outImArray, 0, count, outIm.data());
    env->SetDoubleArrayRegion(statsArray, 0, 2, stats);
    return env->ExceptionCheck() ? JNI_FALSE : JNI_TRUE;
}
