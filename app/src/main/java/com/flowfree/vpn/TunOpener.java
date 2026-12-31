package com.flowfree.vpn;

import android.content.Context;
import android.net.Network;
import android.net.VpnService;
import android.os.ParcelFileDescriptor;

/**
 * VpnService.Builder 在 Kotlin 2.3 (AGP built-in) 下 inner-class 构造受限，
 * 这里用 Java 建立隧道，返回 TUN fd。
 */
public final class TunOpener {
    private TunOpener() {}

    /** 上次 open() 的捕获报告：成功/失败清单，供 UI 显示 */
    public static volatile String lastReport = "";

    /**
     * @param packages per-app 白名单；空则捕获全部
     * @return TUN fd（detach 后的），失败抛异常
     */
    public static int open(VpnService svc, String session, int mtu,
                           String addr, String dns, Network upstream,
                           String[] packages) throws Exception {
        // android-37.0 stubs 把 Builder 标成非静态内部类，编译需 qualified-new；运行时 Builder 实为静态语义，receiver 无实际用途
        VpnService.Builder b = svc.new Builder();
        b.setSession(session);
        b.setMtu(mtu);
        b.addAddress(addr, 24);
        b.addDnsServer(dns);
        b.addRoute("0.0.0.0", 0);
        StringBuilder ok = new StringBuilder();
        StringBuilder fail = new StringBuilder();
        if (packages != null) {
            for (String pkg : packages) {
                try {
                    b.addAllowedApplication(pkg);
                    if (ok.length() > 0) ok.append(", ");
                    ok.append(pkg);
                } catch (Exception e) {
                    if (fail.length() > 0) fail.append(", ");
                    fail.append(pkg);
                }
            }
        } else {
            ok.append("(全部应用)");
        }
        lastReport = "VPN捕获成功[" + ok + "]" +
            (fail.length() > 0 ? " 失败[" + fail + "]←这些应用不走代理" : "");
        b.setUnderlyingNetworks(new Network[]{upstream});
        ParcelFileDescriptor tun = b.establish();
        if (tun == null) throw new IllegalStateException("establish() returned null");
        int fd = tun.detachFd();
        return fd;
    }
}
