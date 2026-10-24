#include <jni.h>

#include <algorithm>
#include <cmath>
#include <vector>

namespace {
constexpr int kFrameBits = 64800;
constexpr int kChecks = 12960;

int syndrome(const std::vector<float>& llr, const jint* offsets,
             const jint* variables) {
    int failed = 0;
    for (int check = 0; check < kChecks; ++check) {
        int parity = 0;
        for (int edge = offsets[check]; edge < offsets[check + 1]; ++edge) {
            parity ^= llr[variables[edge]] < 0.0f;
        }
        failed += parity;
    }
    return failed;
}
}  // namespace

extern "C" JNIEXPORT jint JNICALL
Java_fr_yvespetit_dvbs2rx_iio_NativeLdpcRate45_syndromeNative(
    JNIEnv* env, jobject, jfloatArray inputArray, jintArray offsetArray,
    jintArray variableArray) {
    if (!inputArray || !offsetArray || !variableArray ||
        env->GetArrayLength(inputArray) != kFrameBits ||
        env->GetArrayLength(offsetArray) != kChecks + 1) return -1;

    const int edgeCount = env->GetArrayLength(variableArray);
    const jint* offsets = static_cast<const jint*>(
        env->GetPrimitiveArrayCritical(offsetArray, nullptr));
    if (!offsets) return -1;
    if (offsets[0] != 0 || offsets[kChecks] != edgeCount) {
        env->ReleasePrimitiveArrayCritical(offsetArray, const_cast<jint*>(offsets), JNI_ABORT);
        return -1;
    }
    const jint* variables = static_cast<const jint*>(
        env->GetPrimitiveArrayCritical(variableArray, nullptr));
    if (!variables) {
        env->ReleasePrimitiveArrayCritical(offsetArray, const_cast<jint*>(offsets), JNI_ABORT);
        return -1;
    }
    const float* llr = static_cast<const float*>(
        env->GetPrimitiveArrayCritical(inputArray, nullptr));
    if (!llr) {
        env->ReleasePrimitiveArrayCritical(variableArray, const_cast<jint*>(variables), JNI_ABORT);
        env->ReleasePrimitiveArrayCritical(offsetArray, const_cast<jint*>(offsets), JNI_ABORT);
        return -1;
    }
    int failed = 0;
    for (int check = 0; check < kChecks; ++check) {
        int parity = 0;
        for (int edge = offsets[check]; edge < offsets[check + 1]; ++edge) {
            parity ^= llr[variables[edge]] < 0.0f;
        }
        failed += parity;
    }
    env->ReleasePrimitiveArrayCritical(inputArray, const_cast<float*>(llr), JNI_ABORT);
    env->ReleasePrimitiveArrayCritical(variableArray, const_cast<jint*>(variables), JNI_ABORT);
    env->ReleasePrimitiveArrayCritical(offsetArray, const_cast<jint*>(offsets), JNI_ABORT);
    return failed;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_fr_yvespetit_dvbs2rx_iio_NativeLdpcRate45_decodeNative(
    JNIEnv* env, jobject, jfloatArray inputArray, jintArray offsetArray,
    jintArray variableArray, jint maxIterations, jfloat normalization,
    jfloatArray outputArray,
    jintArray statsArray) {
    if (!inputArray || !offsetArray || !variableArray || !outputArray ||
        !statsArray || env->GetArrayLength(inputArray) != kFrameBits ||
        env->GetArrayLength(outputArray) != kFrameBits ||
        env->GetArrayLength(offsetArray) != kChecks + 1 ||
        env->GetArrayLength(statsArray) < 2 || maxIterations < 0 ||
        !(normalization > 0.0f && normalization <= 1.0f)) return JNI_FALSE;

    const int edgeCount = env->GetArrayLength(variableArray);
    std::vector<jint> offsets(kChecks + 1);
    std::vector<jint> variables(edgeCount);
    env->GetIntArrayRegion(offsetArray, 0, kChecks + 1, offsets.data());
    env->GetIntArrayRegion(variableArray, 0, edgeCount, variables.data());
    if (env->ExceptionCheck() || offsets[0] != 0 ||
        offsets[kChecks] != edgeCount) return JNI_FALSE;

    std::vector<float> posterior(kFrameBits);
    env->GetFloatArrayRegion(inputArray, 0, kFrameBits, posterior.data());
    if (env->ExceptionCheck()) return JNI_FALSE;
    std::vector<float> best = posterior;
    std::vector<float> checkToVariable(edgeCount, 0.0f);
    std::vector<float> extrinsic(edgeCount);
    const int initial = syndrome(posterior, offsets.data(), variables.data());
    int bestFailed = initial;
    int completed = 0;

    for (int iteration = 1; iteration <= maxIterations && bestFailed != 0;
         ++iteration) {
        for (int check = 0; check < kChecks; ++check) {
            const int start = offsets[check], end = offsets[check + 1];
            int totalSign = 1, minimumEdge = -1;
            float minimum = INFINITY, secondMinimum = INFINITY;
            for (int edge = start; edge < end; ++edge) {
                const float value = std::clamp(
                    posterior[variables[edge]] - checkToVariable[edge],
                    -64.0f, 64.0f);
                extrinsic[edge] = value;
                if (value < 0.0f) totalSign = -totalSign;
                const float magnitude = std::fabs(value);
                if (magnitude < minimum) {
                    secondMinimum = minimum;
                    minimum = magnitude;
                    minimumEdge = edge;
                } else if (magnitude < secondMinimum) {
                    secondMinimum = magnitude;
                }
            }
            for (int edge = start; edge < end; ++edge) {
                const int inputSign = extrinsic[edge] < 0.0f ? -1 : 1;
                const float magnitude = edge == minimumEdge ? secondMinimum : minimum;
                const float updated = std::clamp(
                    normalization * totalSign * inputSign * magnitude,
                    -64.0f, 64.0f);
                posterior[variables[edge]] += updated - checkToVariable[edge];
                checkToVariable[edge] = updated;
            }
        }
        completed = iteration;
        const int failed = syndrome(posterior, offsets.data(), variables.data());
        if (failed < bestFailed) {
            bestFailed = failed;
            best = posterior;
        }
        if (failed == 0 || (iteration >= 12 && bestFailed * 2 >= initial)) break;
    }

    const jint stats[2] = {bestFailed, completed};
    env->SetFloatArrayRegion(outputArray, 0, kFrameBits, best.data());
    env->SetIntArrayRegion(statsArray, 0, 2, stats);
    return env->ExceptionCheck() ? JNI_FALSE : JNI_TRUE;
}
