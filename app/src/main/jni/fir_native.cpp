#include <jni.h>

#include <algorithm>
#include <vector>
#if defined(__aarch64__)
#include <arm_neon.h>
#endif

extern "C" JNIEXPORT jboolean JNICALL
Java_fr_yvespetit_dvbs2rx_iio_NativeFir_filterNative(
    JNIEnv* env, jobject, jdoubleArray inputReArray, jdoubleArray inputImArray,
    jdoubleArray tapsArray, jdoubleArray outputReArray,
    jdoubleArray outputImArray, jboolean useNeon) {
    if (!inputReArray || !inputImArray || !tapsArray || !outputReArray ||
        !outputImArray) return JNI_FALSE;
    const int samples = env->GetArrayLength(inputReArray);
    const int tapCount = env->GetArrayLength(tapsArray);
    if (samples <= 0 || tapCount <= 0 ||
        env->GetArrayLength(inputImArray) != samples ||
        env->GetArrayLength(outputReArray) != samples ||
        env->GetArrayLength(outputImArray) != samples) return JNI_FALSE;

    std::vector<double> inputRe(samples), inputIm(samples), taps(tapCount);
    std::vector<double> outputRe(samples), outputIm(samples);
    env->GetDoubleArrayRegion(inputReArray, 0, samples, inputRe.data());
    env->GetDoubleArrayRegion(inputImArray, 0, samples, inputIm.data());
    env->GetDoubleArrayRegion(tapsArray, 0, tapCount, taps.data());
    if (env->ExceptionCheck()) return JNI_FALSE;

    int index = 0;
    // Au début de la fenêtre, certains coefficients précèdent l'échantillon 0.
    // Cette courte bordure reste scalaire.
    for (; index < std::min(samples, tapCount - 1); ++index) {
        double sumRe = 0.0, sumIm = 0.0;
        const int firstTap = std::max(0, tapCount - 1 - index);
        for (int tap = firstTap; tap < tapCount; ++tap) {
            const int sample = index - (tapCount - 1 - tap);
            sumRe += taps[tap] * inputRe[sample];
            sumIm += taps[tap] * inputIm[sample];
        }
        outputRe[index] = sumRe;
        outputIm[index] = sumIm;
    }

#if defined(__aarch64__)
    // Deux échantillons de sortie indépendants par vecteur FP64 NEON.
    for (; useNeon && index + 1 < samples; index += 2) {
        float64x2_t sumRe = vdupq_n_f64(0.0);
        float64x2_t sumIm = vdupq_n_f64(0.0);
        for (int tap = 0; tap < tapCount; ++tap) {
            const int sample = index - (tapCount - 1 - tap);
            sumRe = vfmaq_n_f64(sumRe, vld1q_f64(inputRe.data() + sample), taps[tap]);
            sumIm = vfmaq_n_f64(sumIm, vld1q_f64(inputIm.data() + sample), taps[tap]);
        }
        vst1q_f64(outputRe.data() + index, sumRe);
        vst1q_f64(outputIm.data() + index, sumIm);
    }
#endif
    for (; index < samples; ++index) {
        double sumRe = 0.0, sumIm = 0.0;
        for (int tap = 0; tap < tapCount; ++tap) {
            const int sample = index - (tapCount - 1 - tap);
            sumRe += taps[tap] * inputRe[sample];
            sumIm += taps[tap] * inputIm[sample];
        }
        outputRe[index] = sumRe;
        outputIm[index] = sumIm;
    }

    env->SetDoubleArrayRegion(outputReArray, 0, samples, outputRe.data());
    env->SetDoubleArrayRegion(outputImArray, 0, samples, outputIm.data());
    return env->ExceptionCheck() ? JNI_FALSE : JNI_TRUE;
}
