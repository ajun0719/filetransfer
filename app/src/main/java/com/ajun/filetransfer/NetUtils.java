package com.ajun.filetransfer;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * 网络与格式化相关的小工具。
 * 关键点：优先返回 Wi-Fi / 有线网卡的局域网地址，避免拿到移动数据、VPN 的地址。
 */
public final class NetUtils {

    private NetUtils() {
    }

    /** 网卡地址信息，用于界面展示与问题排查。 */
    public static class LanAddress {
        public final String ip;
        public final String iface;
        public final int score;

        LanAddress(String ip, String iface, int score) {
            this.ip = ip;
            this.iface = iface;
            this.score = score;
        }
    }

    /** 返回所有可用的局域网 IPv4 地址（按优先级排序）。 */
    public static List<LanAddress> lanAddresses() {
        List<LanAddress> result = new ArrayList<>();
        try {
            for (NetworkInterface nif : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (nif == null || !nif.isUp() || nif.isLoopback()) continue;
                String ifName = nif.getName() == null ? "" : nif.getName().toLowerCase(Locale.ROOT);
                int ifScore = interfaceScore(ifName);
                if (ifScore <= 0) continue;
                for (InetAddress addr : Collections.list(nif.getInetAddresses())) {
                    if (!(addr instanceof Inet4Address)) continue;
                    if (addr.isLoopbackAddress() || addr.isLinkLocalAddress()) continue;
                    String ip = addr.getHostAddress();
                    if (ip == null || ip.indexOf(':') >= 0) continue;
                    result.add(new LanAddress(ip, ifName, ifScore + addressScore(ip)));
                }
            }
        } catch (Throwable ignored) {
        }
        Collections.sort(result, (a, b) -> Integer.compare(b.score, a.score));
        List<LanAddress> unique = new ArrayList<>();
        for (LanAddress a : result) {
            boolean dup = false;
            for (LanAddress u : unique) {
                if (u.ip.equals(a.ip)) {
                    dup = true;
                    break;
                }
            }
            if (!dup) unique.add(a);
        }
        return unique;
    }

    /** 所有局域网 IP（去重、按优先级排序）。 */
    public static List<String> lanIps() {
        List<String> ips = new ArrayList<>();
        for (LanAddress a : lanAddresses()) ips.add(a.ip);
        return ips;
    }

    private static String cachedIp;
    private static long cachedAt;

    /** 最可能被其他设备访问到的地址，取不到返回 null。结果做 1.5 秒缓存，界面高频刷新时不必反复枚举网卡。 */
    public static String bestLanIp() {
        long now = System.currentTimeMillis();
        if (cachedIp != null && now - cachedAt < 1500) return cachedIp;
        List<String> ips = lanIps();
        cachedIp = ips.isEmpty() ? null : ips.get(0);
        cachedAt = now;
        return cachedIp;
    }

    private static int interfaceScore(String name) {
        if (name.startsWith("wlan") || name.startsWith("wl") || name.contains("wi-fi") || name.contains("wifi")) {
            return 100;
        }
        if (name.startsWith("eth") || name.startsWith("en")) return 90;
        if (name.startsWith("ap") || name.contains("softap") || name.contains("swlan")) return 80;
        if (name.startsWith("p2p")) return 60;
        if (name.startsWith("tun") || name.startsWith("tap") || name.contains("vpn")) return 10;
        if (name.startsWith("rmnet") || name.startsWith("ccmni") || name.startsWith("clat")
                || name.startsWith("dummy") || name.startsWith("sit")) return 0;
        return 20;
    }

    private static int addressScore(String ip) {
        if (ip.startsWith("192.168.")) return 30;
        if (ip.startsWith("10.")) return 26;
        if (ip.startsWith("172.")) {
            try {
                int second = Integer.parseInt(ip.split("\\.")[1]);
                if (second >= 16 && second <= 31) return 28;
            } catch (Exception ignored) {
            }
        }
        if (ip.startsWith("169.254.")) return 0;
        return 10;
    }

    /** 人类可读的文件大小。 */
    public static String size(long bytes) {
        if (bytes < 0) return "-";
        if (bytes < 1024) return bytes + " B";
        double kb = bytes / 1024.0;
        if (kb < 1024) return String.format(Locale.getDefault(), "%.1f KB", kb);
        double mb = kb / 1024.0;
        if (mb < 1024) return String.format(Locale.getDefault(), "%.1f MB", mb);
        return String.format(Locale.getDefault(), "%.2f GB", mb / 1024.0);
    }

    /** 传输速度。 */
    public static String speed(long bytesPerSecond) {
        if (bytesPerSecond <= 0) return "";
        return size(bytesPerSecond) + "/s";
    }

    public static String uaToName(String ua) {
        if (ua == null) return "网页设备";
        String s = ua;
        String os;
        String lower = s.toLowerCase(Locale.ROOT);
        if (lower.contains("iphone")) os = "iPhone";
        else if (lower.contains("ipad")) os = "iPad";
        else if (lower.contains("android")) os = "Android";
        else if (lower.contains("mac os") || lower.contains("macintosh")) os = "Mac";
        else if (lower.contains("windows")) os = "Windows";
        else if (lower.contains("linux")) os = "Linux";
        else os = "网页";
        String browser;
        if (lower.contains("edg/")) browser = "Edge";
        else if (lower.contains("opr/") || lower.contains("opera")) browser = "Opera";
        else if (lower.contains("firefox")) browser = "Firefox";
        else if (lower.contains("chrome") || lower.contains("crios")) browser = "Chrome";
        else if (lower.contains("safari")) browser = "Safari";
        else if (lower.contains("micromessenger")) browser = "微信";
        else browser = "";
        return browser.isEmpty() ? os : os + " · " + browser;
    }
}
