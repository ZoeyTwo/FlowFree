#!/usr/bin/env bash
# 深蓝车机 基础/娱乐流量通道探测（纯 adb，无需安装任何 App）
# 用法: ./probe.sh   （车机需已开启 ADB 调试并连接电脑）
#
# 判断标准：若存在某条 rmnet 通道（非当前默认通道）能到达公共 DNS 等任意公网 IP，
# 则基础流量通道未被白名单锁死，FlowFree 方案可行；否则不可行。

set -u
adb wait-for-device

echo "===== 网络接口 ====="
adb shell ip -o addr show | tr -d '\r'

echo
echo "===== 连接服务（看 APN / iface 归属） ====="
adb shell dumpsys connectivity | tr -d '\r' | grep -E 'NetworkAgentInfo|iface=|type:|apm|APN' | head -60

echo
echo "===== 逐接口测试公网出口 ====="
IFACES=$(adb shell ip -o link show | tr -d '\r' | awk -F': ' '{print $2}' | cut -d@ -f1 | grep -E '^(rmnet|wwan|ccmni|seth)' )
for IF in $IFACES; do
    echo "--- $IF ---"
    # ICMP 探测（部分系统禁 ping，失败不代表通道被封）
    if adb shell ping -c 2 -W 2 -I "$IF" 223.5.5.5 >/dev/null 2>&1; then
        echo "    ping 223.5.5.5 via $IF : OK"
    else
        echo "    ping 223.5.5.5 via $IF : 失败(可能仅禁ICMP,参考下方TCP结果)"
    fi
    # TCP 探测：能连公共DNS的443 = 可访问任意公网
    if adb shell "echo > /dev/tcp/223.5.5.5/443" >/dev/null 2>&1; then
        echo "    TCP 223.5.5.5:443      : OK(未绑定iface的系统级测试)"
    fi
    # 若车机里有 curl 则按接口绑定测试（最准确）
    if adb shell "command -v curl" >/dev/null 2>&1; then
        CODE=$(adb shell curl --interface "$IF" -s -m 6 -o /dev/null -w '%{http_code}' http://connect.rom.miui.com/generate_204 | tr -d '\r')
        if [ "$CODE" = "204" ]; then
            echo "    curl generate_204 via $IF : HTTP $CODE  ==> 此通道可自由出公网 ✔"
        else
            echo "    curl generate_204 via $IF : HTTP ${CODE:-失败}  ==> 此通道出网受限(疑似白名单) ✘"
        fi
    fi
done

echo
echo "===== 结论参考 ====="
echo "若某条 rmnet_dataX（非默认上网通道）curl 得到 204，则可用 FlowFree 借道该通道。"
echo "若所有非默认通道均受限，说明基础流量通道被运营商白名单锁定，纯软件方案不可行。"
