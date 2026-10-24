// Android JNI adapter for the GPL-3.0 zynqrx receiver (F5OEO/tezuka_fw).
#include <jni.h>

#include "dect2/dvbs_rx.h"
#include "dect2/dvbs_tel.h"
#include <algorithm>
#include <complex>
#include <cstdint>
#include <cstring>
#include <deque>
#include <mutex>
#include <string>
#include <vector>

namespace {
constexpr size_t kPacketBytes = 188;
constexpr size_t kMaxQueuedPackets = 8192;

struct AndroidReceiver {
    std::mutex packetMutex;
    std::deque<std::vector<uint8_t>> packetBatches;
    // feedNative is called by one IQ thread; reuse its large scratch buffers.
    std::vector<uint8_t> rawIq;
    std::vector<dect2::cf32> complexIq;
    size_t queuedPackets = 0;
    uint64_t droppedPackets = 0;
    // Destroyed first, so callbacks stop before the queue and mutex disappear.
    dect2::DvbsReceiver receiver;

    AndroidReceiver(double sampleRateHz, double symbolRateHz, double rollOff) {
        receiver.setPacketCallback([this](const uint8_t* packets, size_t count, double) {
            if (!packets || count == 0) return;
            std::lock_guard<std::mutex> lock(packetMutex);
            while (!packetBatches.empty() && queuedPackets + count > kMaxQueuedPackets) {
                droppedPackets += packetBatches.front().size() / kPacketBytes;
                queuedPackets -= packetBatches.front().size() / kPacketBytes;
                packetBatches.pop_front();
            }
            if (count > kMaxQueuedPackets) {
                droppedPackets += count;
                return;
            }
            packetBatches.emplace_back(packets, packets + count * kPacketBytes);
            queuedPackets += count;
        });
        receiver.setStandardHint(2);
        receiver.setSymbolRate(symbolRateHz);
        // Symbol rate given, carrier offset measured by zynqrx from its spectrum: a few kHz of LNB
        // error is enough to keep 8PSK from locking when the carrier is assumed at the centre.
        // The spectrum search rejects a carrier wider than dvbsMaxSymbolRate(fs, 0.35) (about
        // fs / 1.75): at 2.2 MS/s without DDC, the 1500 kS/s beacon would never be accepted.
        // Then keep the carrier at the centre, as before.
        const bool searchCarrier = symbolRateHz <= dect2::dvbsMaxSymbolRate(sampleRateHz, 0.35);
        receiver.setCenter(!searchCarrier, 0.0);
        receiver.setRollOff(rollOff);
        receiver.setComputeMode(0);
        // No setLdpc8(true): zynqrx's adaptive default decodes LDPC on 8 bits from code rate ~0.7 (3/4 and up)
        // and in float below, where forced 8 bits lost about 2-3 dB (QPSK 2/5) near the threshold.
        receiver.setConstantModcod(true);
        receiver.configure(sampleRateHz);
    }
};

AndroidReceiver* fromHandle(jlong handle) {
    return reinterpret_cast<AndroidReceiver*>(static_cast<intptr_t>(handle));
}

void fail(JNIEnv* env, const char* message) {
    jclass type = env->FindClass("java/lang/IllegalArgumentException");
    if (type) env->ThrowNew(type, message);
}
}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_fr_yvespetit_dvbs2rx_iio_NativeZynqRx_createNative(
    JNIEnv* env, jobject, jdouble sampleRateHz, jdouble symbolRateHz,
    jdouble rollOff) {
    if (sampleRateHz <= 0 || symbolRateHz <= 0 || rollOff < 0 || rollOff > 0.5) {
        fail(env, "Invalid zynqrx receiver parameters");
        return 0;
    }
    try {
        auto* instance = new AndroidReceiver(sampleRateHz, symbolRateHz, rollOff);
        if (!instance->receiver.ready()) {
            delete instance;
            fail(env, "Input sample rate is too low for zynqrx");
            return 0;
        }
        return static_cast<jlong>(reinterpret_cast<intptr_t>(instance));
    } catch (...) {
        fail(env, "Could not create zynqrx receiver");
        return 0;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_fr_yvespetit_dvbs2rx_iio_NativeZynqRx_feedNative(
    JNIEnv* env, jobject, jlong handle, jbyteArray input, jint byteCount,
    jint bytesPerSample, jboolean littleEndian) {
    auto* instance = fromHandle(handle);
    if (!instance || !input || (bytesPerSample != 2 && bytesPerSample != 4) ||
        byteCount < 0 || byteCount > env->GetArrayLength(input) ||
        byteCount % bytesPerSample != 0) {
        fail(env, "Invalid zynqrx IQ buffer");
        return;
    }
    instance->rawIq.resize(static_cast<size_t>(byteCount));
    env->GetByteArrayRegion(input, 0, byteCount,
                            reinterpret_cast<jbyte*>(instance->rawIq.data()));
    if (env->ExceptionCheck()) return;
    const size_t samples = instance->rawIq.size() / static_cast<size_t>(bytesPerSample);
    instance->complexIq.resize(samples);
    for (size_t i = 0; i < samples; ++i) {
        const uint8_t* p = instance->rawIq.data() + i * static_cast<size_t>(bytesPerSample);
        if (bytesPerSample == 2) {
            instance->complexIq[i] = dect2::cf32(static_cast<int8_t>(p[0]) / 128.0f,
                                static_cast<int8_t>(p[1]) / 128.0f);
        } else {
            const auto s16 = [littleEndian](const uint8_t* x) {
                const uint16_t bits = littleEndian
                    ? (static_cast<uint16_t>(x[1]) << 8) | x[0]
                    : (static_cast<uint16_t>(x[0]) << 8) | x[1];
                return static_cast<int16_t>(bits);
            };
            instance->complexIq[i] = dect2::cf32(s16(p) / 32768.0f, s16(p + 2) / 32768.0f);
        }
    }
    instance->receiver.feed(instance->complexIq.data(), instance->complexIq.size());
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_fr_yvespetit_dvbs2rx_iio_NativeZynqRx_pollPacketsNative(
    JNIEnv* env, jobject, jlong handle) {
    auto* instance = fromHandle(handle);
    if (!instance) { fail(env, "Invalid zynqrx handle"); return nullptr; }
    std::vector<uint8_t> packets;
    {
        std::lock_guard<std::mutex> lock(instance->packetMutex);
        while (!instance->packetBatches.empty() &&
               packets.size() < 512 * kPacketBytes) {
            auto& batch = instance->packetBatches.front();
            packets.insert(packets.end(), batch.begin(), batch.end());
            instance->queuedPackets -= batch.size() / kPacketBytes;
            instance->packetBatches.pop_front();
        }
    }
    jbyteArray output = env->NewByteArray(static_cast<jsize>(packets.size()));
    if (output && !packets.empty()) env->SetByteArrayRegion(
        output, 0, static_cast<jsize>(packets.size()),
        reinterpret_cast<const jbyte*>(packets.data()));
    return output;
}

extern "C" JNIEXPORT jlongArray JNICALL
Java_fr_yvespetit_dvbs2rx_iio_NativeZynqRx_statsNative(
    JNIEnv* env, jobject, jlong handle) {
    auto* instance = fromHandle(handle);
    if (!instance) { fail(env, "Invalid zynqrx handle"); return nullptr; }
    dect2::DvbsTelemetry telemetry;
    instance->receiver.telemetry(telemetry, 0);
    uint32_t merBits = 0;
    static_assert(sizeof(merBits) == sizeof(telemetry.merDb));
    std::memcpy(&merBits, &telemetry.merDb, sizeof(merBits));
    uint32_t rollBits = 0;
    static_assert(sizeof(rollBits) == sizeof(telemetry.rollOff));
    std::memcpy(&rollBits, &telemetry.rollOff, sizeof(rollBits));
    int64_t cfoBits = 0;
    static_assert(sizeof(cfoBits) == sizeof(telemetry.cfoHz));
    std::memcpy(&cfoBits, &telemetry.cfoHz, sizeof(cfoBits));
    uint32_t iterBits = 0, berBits = 0;
    std::memcpy(&iterBits, &telemetry.ldpcIterAvg, sizeof(iterBits));
    std::memcpy(&berBits, &telemetry.preFecBer, sizeof(berBits));
    const jlong lockFlags = (telemetry.lockCarrier ? 1 : 0) | (telemetry.lockFrame ? 2 : 0) |
        (telemetry.lockFec ? 4 : 0) | (telemetry.pilots ? 8 : 0);
    jlong values[20] = {
        static_cast<jlong>(telemetry.framesSeen),
        static_cast<jlong>(telemetry.blocksOk),
        static_cast<jlong>(telemetry.blocksBad),
        static_cast<jlong>(telemetry.packets),
        static_cast<jlong>(telemetry.state),
        static_cast<jlong>(telemetry.modcod),
        static_cast<jlong>(telemetry.tsLock ? 1 : 0),
        static_cast<jlong>(telemetry.bchBad),
        0, 0,
        static_cast<jlong>(telemetry.framesDropped),
        static_cast<jlong>(merBits),
        static_cast<jlong>(rollBits),
        static_cast<jlong>(telemetry.rollOffSource),
        static_cast<jlong>(cfoBits),
        static_cast<jlong>(iterBits),
        static_cast<jlong>(berBits),
        static_cast<jlong>(telemetry.crcErrors),
        lockFlags,
        static_cast<jlong>(telemetry.framesDummy),
    };
    {
        std::lock_guard<std::mutex> lock(instance->packetMutex);
        values[8] = static_cast<jlong>(instance->queuedPackets);
        values[9] = static_cast<jlong>(instance->droppedPackets);
    }
    jlongArray result = env->NewLongArray(20);
    if (result) env->SetLongArrayRegion(result, 0, 20, values);
    return result;
}

extern "C" JNIEXPORT jstring JNICALL
Java_fr_yvespetit_dvbs2rx_iio_NativeZynqRx_summaryNative(
    JNIEnv* env, jobject, jlong handle) {
    auto* instance = fromHandle(handle);
    if (!instance) { fail(env, "Invalid zynqrx handle"); return nullptr; }
    dect2::DvbsTelemetry telemetry;
    instance->receiver.telemetry(telemetry, 0);
    const std::string summary = dect2::dvbsSummary(telemetry);
    return env->NewStringUTF(summary.c_str());
}

// Matched filter roll-off, e.g. the one signalled in the BBHEADER once locked (zynqrx reacquires).
extern "C" JNIEXPORT void JNICALL
Java_fr_yvespetit_dvbs2rx_iio_NativeZynqRx_setRollOffNative(
    JNIEnv* env, jobject, jlong handle, jdouble rollOff) {
    auto* instance = fromHandle(handle);
    if (!instance || rollOff < 0 || rollOff > 0.5) { fail(env, "Invalid zynqrx roll-off"); return; }
    instance->receiver.setRollOff(rollOff);
}

// Back to the carrier search, as a retune does: used when no frame has been seen for a while.
extern "C" JNIEXPORT void JNICALL
Java_fr_yvespetit_dvbs2rx_iio_NativeZynqRx_resetNative(
    JNIEnv* env, jobject, jlong handle) {
    auto* instance = fromHandle(handle);
    if (!instance) { fail(env, "Invalid zynqrx handle"); return; }
    instance->receiver.reset();
}

extern "C" JNIEXPORT void JNICALL
Java_fr_yvespetit_dvbs2rx_iio_NativeZynqRx_closeNative(
    JNIEnv*, jobject, jlong handle) {
    delete fromHandle(handle);
}
