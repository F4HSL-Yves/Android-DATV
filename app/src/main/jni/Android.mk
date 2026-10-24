LOCAL_PATH := $(call my-dir)

include $(CLEAR_VARS)
LOCAL_MODULE := dvbs2_ldpc
LOCAL_SRC_FILES := ldpc_native.cpp fir_native.cpp qpsk_carrier_native.cpp qpsk_timing_native.cpp
LOCAL_CPPFLAGS := -std=c++17 -O3 -Wall -Wextra
include $(BUILD_SHARED_LIBRARY)

# Moteur DVB-S2 amont (GPL-3.0), isolé de notre chaîne DSP expérimentale.
include $(CLEAR_VARS)
LOCAL_MODULE := zynqrx_android
ZYNQRX_SRC := $(patsubst $(LOCAL_PATH)/%,%,$(wildcard $(LOCAL_PATH)/third_party/zynqrx/src/*.cpp))
LOCAL_SRC_FILES := zynqrx_bridge.cpp $(ZYNQRX_SRC)
LOCAL_C_INCLUDES := $(LOCAL_PATH)/third_party/zynqrx/include $(LOCAL_PATH)/third_party/zynqrx/src
LOCAL_CPPFLAGS := -std=c++20 -O3 -DNDEBUG -fexceptions -frtti -Wall -Wextra -DONAIR_VERSION=\"zynqrx-android\"
include $(BUILD_SHARED_LIBRARY)
