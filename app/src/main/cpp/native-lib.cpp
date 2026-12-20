#include <jni.h>
#include <string>
#include <android/log.h>

// hev-socks5-tunnel API（third_party 源码随仓库构建）
extern "C" {
int hev_socks5_tunnel_main_from_str(const unsigned char *config_str,
                                    unsigned int config_len, int tun_fd);
void hev_socks5_tunnel_quit(void);
void hev_socks5_tunnel_stats(size_t *tx_packets, size_t *tx_bytes,
                             size_t *rx_packets, size_t *rx_bytes);
}

#define LOG_TAG "FlowVpnService"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

jint JNI_OnLoad(JavaVM *vm, void *) {
    return JNI_VERSION_1_6;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_flowfree_vpn_FlowVpnService_runHevTunnel(JNIEnv *env, jobject /*thiz*/,
                                                  jbyteArray config, jint tun_fd) {
    jsize len = env->GetArrayLength(config);
    std::string yaml(len, '\0');
    env->GetByteArrayRegion(config, 0, len, reinterpret_cast<jbyte *>(yaml.data()));

    int fd = static_cast<int>(tun_fd);
    LOGI("hev_socks5_tunnel_main_from_str start (tun_fd=%d, config %u bytes)", fd,
         static_cast<unsigned>(len));

    // 阻塞运行直到 quit()；对应 Kotlin 侧 tunnelThread
    int ret = hev_socks5_tunnel_main_from_str(
        reinterpret_cast<const unsigned char *>(yaml.data()),
        static_cast<unsigned int>(len), fd);
    LOGI("hev tunnel returned %d", ret);
    return ret;
}

extern "C" JNIEXPORT void JNICALL
Java_com_flowfree_vpn_FlowVpnService_stopTunnel(JNIEnv *, jobject) {
    hev_socks5_tunnel_quit();
}

// 返回 longArray[4] = {txBytes, rxBytes, txPackets, rxPackets}
// 符号名必须与 Kotlin external fun tunnelStatsNative() 一致，否则 UnsatisfiedLinkError
extern "C" JNIEXPORT jlongArray JNICALL
Java_com_flowfree_vpn_FlowVpnService_tunnelStatsNative(JNIEnv *env, jobject) {
    size_t txp = 0, txb = 0, rxp = 0, rxb = 0;
    hev_socks5_tunnel_stats(&txp, &txb, &rxp, &rxb);
    jlong out[4] = { static_cast<jlong>(txb), static_cast<jlong>(rxb),
                     static_cast<jlong>(txp), static_cast<jlong>(rxp) };
    jlongArray arr = env->NewLongArray(4);
    env->SetLongArrayRegion(arr, 0, 4, out);
    return arr;
}
