# FlowFree JNI 桥 + hev-socks5-tunnel（源码树在 hev/ 子目录）
# hev 自带的 Android.mk 定义了 import-modules（yaml/lwip/hev-task-system）与
# 共享库 hev-socks5-tunnel，这里 include 它并追加 JNI 桥模块。
TOP_PATH := $(call my-dir)
HEV_PATH := $(TOP_PATH)/hev

ifeq ($(filter $(modules-get-list),yaml),)
    include $(HEV_PATH)/third-part/yaml/Android.mk
endif
ifeq ($(filter $(modules-get-list),lwip),)
    include $(HEV_PATH)/third-part/lwip/Android.mk
endif
ifeq ($(filter $(modules-get-list),hev-task-system),)
    ENABLE_MEMALLOC_SLICE := 0
    include $(HEV_PATH)/third-part/hev-task-system/Android.mk
endif

# hev 主模块（其 Android.mk 位于 hev/ 根，LOCAL_PATH 以其自身 my-dir 计）
LOCAL_PATH := $(HEV_PATH)
SRCDIR := $(LOCAL_PATH)/src
include $(LOCAL_PATH)/build.mk
# 剔除 hev-jni.c：它是独立 APK 运行模式的 JNI（FindClass "hev/htproxy/TProxyService"），
# 编进库会导致依赖库加载时执行它的 JNI_OnLoad，找不到类返回 JNI_ERR → System.loadLibrary 失败 → 服务崩溃。
HEV_SOCKS5_TUNNEL_SRC := $(filter-out %hev-jni.c,$(SRCFILES))
HEV_SOCKS5_TUNNEL_INCLUDES := \
    $(LOCAL_PATH)/src \
    $(LOCAL_PATH)/src/misc \
    $(LOCAL_PATH)/src/core/include \
    $(LOCAL_PATH)/third-part/yaml/include \
    $(LOCAL_PATH)/third-part/lwip/src/include \
    $(LOCAL_PATH)/third-part/lwip/src/ports/include \
    $(LOCAL_PATH)/third-part/hev-task-system/include

include $(CLEAR_VARS)
LOCAL_MODULE := hev-socks5-tunnel
LOCAL_SRC_FILES := $(HEV_SOCKS5_TUNNEL_SRC)
LOCAL_C_INCLUDES := $(HEV_SOCKS5_TUNNEL_INCLUDES)
LOCAL_CFLAGS += -DFD_SET_DEFINED -DSOCKLEN_T_DEFINED -DENABLE_LIBRARY
LOCAL_CFLAGS += -fno-stack-clash-protection $(VERSION_CFLAGS)
ifeq ($(TARGET_ARCH_ABI),armeabi-v7a)
LOCAL_CFLAGS += -mfpu=neon
endif
LOCAL_STATIC_LIBRARIES := yaml lwip hev-task-system
LOCAL_LDFLAGS += -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384
include $(BUILD_SHARED_LIBRARY)

# JNI 桥
include $(CLEAR_VARS)
LOCAL_MODULE := hev-socks5-tunnel-jni
LOCAL_PATH := $(TOP_PATH)
LOCAL_SRC_FILES := native-lib.cpp
LOCAL_C_INCLUDES := $(HEV_PATH)/src $(LOCAL_PATH)
LOCAL_SHARED_LIBRARIES := hev-socks5-tunnel
LOCAL_LDLIBS := -llog -lc++_static
LOCAL_LDFLAGS += -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384
include $(BUILD_SHARED_LIBRARY)
