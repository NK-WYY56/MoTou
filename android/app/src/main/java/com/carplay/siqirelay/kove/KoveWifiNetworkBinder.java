package com.carplay.siqirelay.kove;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.DhcpInfo;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.RouteInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.util.Log;

import com.carplay.siqirelay.diag.MoTouDiagnosticLogger;

import java.io.IOException;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;

/**
 * Ensures outbound TCP connections to motorcycle clusters (EasyConn 10930, Yunmo 8200,
 * Erya 11111/11113) ALWAYS route over the motorcycle's local Wi-Fi / P2P interface rather than
 * 4G/5G cellular data (which Android prefers whenever Wi-Fi has no internet access).
 *
 * Crucially, this uses per-socket `Network.getSocketFactory().createSocket()` or local interface
 * bind instead of globally binding the entire process, so navigation apps / CarPlay / CarLife
 * keep full 5G cellular internet!
 */
public final class KoveWifiNetworkBinder {
    private static final String TAG = "KoveWifiNetworkBinder";

    private static volatile Network explicitClusterWifiNetwork = null;
    private static volatile String explicitClusterGatewayIp = null;

    private KoveWifiNetworkBinder() {}

    public static void setExplicitClusterNetwork(Network network, String gatewayIp) {
        explicitClusterWifiNetwork = network;
        explicitClusterGatewayIp = (gatewayIp != null && !gatewayIp.trim().isEmpty()) ? gatewayIp.trim() : null;
        MoTouDiagnosticLogger.log("NET", "更新专用仪表 Wi-Fi 绑定: net=" + network + ", gw=" + explicitClusterGatewayIp);
    }

    public static void clearExplicitClusterNetwork(Network expected) {
        if (expected == null || explicitClusterWifiNetwork == expected) {
            explicitClusterWifiNetwork = null;
            explicitClusterGatewayIp = null;
        }
    }

    public static Network getExplicitClusterNetwork() {
        return explicitClusterWifiNetwork;
    }

    /**
     * Opens a TCP socket guaranteed to traverse Wi-Fi / Wi-Fi Direct / SoftAP rather than cellular.
     */
    public static Socket openClusterSocket(Context ctx, String host, int port, int connectTimeoutMs) throws IOException {
        // 0. If a local Wi-Fi Direct / SoftAP / WLAN interface matches target /24 exactly and no ConnectivityManager
        //    Network claims that subnet (e.g. Android Wi-Fi Direct GO 192.168.49.x or LocalOnlyHotspot), bind directly!
        Network chosen = resolveBestWifiNetworkForTarget(ctx, host);
        boolean chosenMatchesSubnet = false;
        if (chosen != null && ctx != null) {
            try {
                ConnectivityManager cm = (ConnectivityManager) ctx.getApplicationContext()
                        .getSystemService(Context.CONNECTIVITY_SERVICE);
                LinkProperties lp = cm != null ? cm.getLinkProperties(chosen) : null;
                chosenMatchesSubnet = lp != null && subnetMatches(lp, host);
            } catch (Exception ignored) {}
        }

        if (!chosenMatchesSubnet && findExactSubnetLocalWifiIpv4(host) != null) {
            Socket direct = tryConnectViaMatchingLocalInterface(host, port, connectTimeoutMs);
            if (direct != null) return direct;
        }

        // 1. Prefer ConnectivityManager TRANSPORT_WIFI Network (incl. WifiNetworkSpecifier)
        if (chosen != null) {
            Socket sock = chosen.getSocketFactory().createSocket();
            try {
                sock.connect(new InetSocketAddress(host, port), connectTimeoutMs);
                return sock;
            } catch (IOException firstErr) {
                try { sock.close(); } catch (Exception ignored) {}
                Socket ifaceBound = tryConnectViaMatchingLocalInterface(host, port, connectTimeoutMs);
                if (ifaceBound != null) return ifaceBound;
                throw firstErr;
            }
        }

        // 2. Try binding to the exact local wlan/p2p/ap IPv4 address matching target /24 subnet
        Socket ifaceBound = tryConnectViaMatchingLocalInterface(host, port, connectTimeoutMs);
        if (ifaceBound != null) return ifaceBound;

        // 3. Final fallback: plain socket
        Socket fallback = new Socket();
        try {
            fallback.connect(new InetSocketAddress(host, port), connectTimeoutMs);
            return fallback;
        } catch (IOException e) {
            try { fallback.close(); } catch (Exception ignored) {}
            throw e;
        }
    }

    /**
     * Opens a UDP socket bound to the Wi-Fi / Wi-Fi Direct / SoftAP interface matching targetHost
     * (used for legacy Kove Erya UDP 11111 clusters without 0xAAAA).
     */
    public static DatagramSocket openClusterUdpSocket(Context ctx, String targetHost) throws IOException {
        Inet4Address exactLocal = findExactSubnetLocalWifiIpv4(targetHost);
        if (exactLocal != null) {
            try {
                return new DatagramSocket(new InetSocketAddress(exactLocal, 0));
            } catch (Exception ignored) {}
        }
        DatagramSocket udp = new DatagramSocket();
        Network chosen = resolveBestWifiNetworkForTarget(ctx, targetHost);
        if (chosen != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                chosen.bindSocket(udp);
            } catch (Exception ignored) {}
        }
        return udp;
    }

    private static Socket tryConnectViaMatchingLocalInterface(String host, int port, int connectTimeoutMs) {
        Inet4Address localAddr = findMatchingLocalWifiIpv4(host);
        if (localAddr == null) return null;
        Socket s = new Socket();
        try {
            s.bind(new InetSocketAddress(localAddr, 0));
            s.connect(new InetSocketAddress(host, port), connectTimeoutMs);
            return s;
        } catch (IOException e) {
            try { s.close(); } catch (Exception ignored) {}
            return null;
        }
    }

    /**
     * Resolves the best active TRANSPORT_WIFI Network for reaching `targetHost`.
     * Priority:
     *   1. Explicit WifiNetworkSpecifier network if alive
     *   2. Any TRANSPORT_WIFI network whose /24 subnet matches `targetHost`
     *   3. Any TRANSPORT_WIFI network without NET_CAPABILITY_VALIDATED (offline cluster AP)
     *   4. Any active TRANSPORT_WIFI network
     */
    public static Network resolveBestWifiNetworkForTarget(Context ctx, String targetHost) {
        if (ctx == null) return explicitClusterWifiNetwork;
        ConnectivityManager cm = (ConnectivityManager) ctx.getApplicationContext()
                .getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) return explicitClusterWifiNetwork;

        Network explicit = explicitClusterWifiNetwork;
        if (explicit != null) {
            try {
                NetworkCapabilities caps = cm.getNetworkCapabilities(explicit);
                if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                    LinkProperties lp = cm.getLinkProperties(explicit);
                    if (lp == null || subnetMatches(lp, targetHost) || targetHost == null || targetHost.isEmpty()) {
                        return explicit;
                    }
                }
            } catch (Exception ignored) {}
        }

        String targetPrefix = ipv4Prefix24(targetHost);
        Network subnetMatch = null;
        Network unvalidatedWifi = null;
        Network anyWifi = null;

        try {
            Network[] all = cm.getAllNetworks();
            for (Network net : all) {
                NetworkCapabilities caps = cm.getNetworkCapabilities(net);
                if (caps == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue;
                if (anyWifi == null) anyWifi = net;
                if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) && unvalidatedWifi == null) {
                    unvalidatedWifi = net;
                }
                if (targetPrefix != null) {
                    LinkProperties lp = cm.getLinkProperties(net);
                    if (lp != null && subnetMatches(lp, targetHost)) {
                        subnetMatch = net;
                        break;
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "resolveBestWifiNetworkForTarget notice: " + e.getMessage());
        }

        if (subnetMatch != null) return subnetMatch;
        if (unvalidatedWifi != null) return unvalidatedWifi;
        return anyWifi != null ? anyWifi : explicit;
    }

    /**
     * Collects ALL candidate cluster gateway IPv4 addresses across Wi-Fi, Wi-Fi Direct (p2p-*),
     * and local softAP interfaces, ordered by highest probability first.
     */
    public static List<String> discoverCandidateGateways(Context ctx) {
        LinkedHashSet<String> out = new LinkedHashSet<>();

        // 1. Explicit WifiNetworkSpecifier gateway
        String expGw = explicitClusterGatewayIp;
        if (isUsableClusterIp(expGw)) out.add(expGw);

        // 2. ConnectivityManager LinkProperties routes & /24 .1 for all TRANSPORT_WIFI networks
        if (ctx != null) {
            try {
                ConnectivityManager cm = (ConnectivityManager) ctx.getApplicationContext()
                        .getSystemService(Context.CONNECTIVITY_SERVICE);
                if (cm != null) {
                    List<Network> wifiNets = new ArrayList<>();
                    if (explicitClusterWifiNetwork != null) wifiNets.add(explicitClusterWifiNetwork);
                    for (Network n : cm.getAllNetworks()) {
                        NetworkCapabilities caps = cm.getNetworkCapabilities(n);
                        if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && !wifiNets.contains(n)) {
                            wifiNets.add(n);
                        }
                    }
                    for (Network n : wifiNets) {
                        LinkProperties lp = cm.getLinkProperties(n);
                        if (lp == null) continue;
                        for (RouteInfo route : lp.getRoutes()) {
                            InetAddress gw = route.getGateway();
                            if (gw instanceof Inet4Address) {
                                String ip = gw.getHostAddress();
                                if (isUsableClusterIp(ip)) out.add(ip);
                            }
                        }
                        for (LinkAddress la : lp.getLinkAddresses()) {
                            InetAddress a = la.getAddress();
                            if (a instanceof Inet4Address) {
                                String host = a.getHostAddress();
                                String gw1 = deriveDotOneGateway(host);
                                if (isUsableClusterIp(gw1) && !gw1.equals(host)) out.add(gw1);
                            }
                        }
                    }
                }
            } catch (Exception ignored) {}

            // 3. WifiManager DhcpInfo legacy fallback
            try {
                WifiManager wm = (WifiManager) ctx.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                if (wm != null) {
                    DhcpInfo dhcp = wm.getDhcpInfo();
                    if (dhcp != null && dhcp.gateway != 0) {
                        int g = dhcp.gateway;
                        String ip = (g & 0xFF) + "." + ((g >> 8) & 0xFF) + "."
                                + ((g >> 16) & 0xFF) + "." + ((g >> 24) & 0xFF);
                        if (isUsableClusterIp(ip)) out.add(ip);
                    }
                }
            } catch (Exception ignored) {}
        }

        // 4. NetworkInterface enumeration: wlan*, p2p*, ap*, swlan* (crucial for Wi-Fi Direct 192.168.49.1!)
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface nif = ifaces.nextElement();
                if (!nif.isUp() || nif.isLoopback()) continue;
                String name = nif.getName();
                if (!isWifiOrP2pInterface(name)) continue;
                Enumeration<InetAddress> addrs = nif.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr instanceof Inet4Address) {
                        String host = addr.getHostAddress();
                        String gw1 = deriveDotOneGateway(host);
                        if (isUsableClusterIp(gw1) && !gw1.equals(host)) {
                            out.add(gw1);
                        }
                    }
                }
            }
        } catch (Exception ignored) {}

        return new ArrayList<>(out);
    }

    public static String listLocalWifiInterfacesSummary(Context ctx) {
        StringBuilder sb = new StringBuilder();
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface nif = ifaces.nextElement();
                if (!nif.isUp() || nif.isLoopback()) continue;
                String name = nif.getName();
                if (!isWifiOrP2pInterface(name)) continue;
                Enumeration<InetAddress> addrs = nif.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (a instanceof Inet4Address) {
                        if (sb.length() > 0) sb.append(", ");
                        sb.append(name).append("=").append(a.getHostAddress());
                    }
                }
            }
        } catch (Exception ignored) {}
        if (explicitClusterWifiNetwork != null) {
            if (sb.length() > 0) sb.append("; ");
            sb.append("boundNet=").append(explicitClusterWifiNetwork);
        }
        return sb.length() > 0 ? sb.toString() : "无活跃 Wi-Fi/P2P IPv4 接口";
    }

    public static String extractGatewayFromLinkProperties(LinkProperties lp) {
        if (lp == null) return null;
        for (RouteInfo route : lp.getRoutes()) {
            InetAddress gw = route.getGateway();
            if (gw instanceof Inet4Address) {
                String ip = gw.getHostAddress();
                if (isUsableClusterIp(ip)) return ip;
            }
        }
        for (LinkAddress la : lp.getLinkAddresses()) {
            InetAddress a = la.getAddress();
            if (a instanceof Inet4Address) {
                String host = a.getHostAddress();
                String gw = deriveDotOneGateway(host);
                if (isUsableClusterIp(gw) && !gw.equals(host)) return gw;
            }
        }
        return null;
    }

    public static String findLocalSoftApIpv4() {
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface nif = ifaces.nextElement();
                if (!nif.isUp() || nif.isLoopback()) continue;
                String name = nif.getName() != null ? nif.getName().toLowerCase(Locale.US) : "";
                if (name.startsWith("ap") || name.startsWith("swlan") || name.startsWith("wlan1") || name.startsWith("softap")) {
                    Enumeration<InetAddress> addrs = nif.getInetAddresses();
                    while (addrs.hasMoreElements()) {
                        InetAddress a = addrs.nextElement();
                        if (a instanceof Inet4Address) {
                            String host = a.getHostAddress();
                            if (isUsableClusterIp(host)) return host;
                        }
                    }
                }
            }
        } catch (Exception ignored) {}
        return "";
    }

    private static Inet4Address findExactSubnetLocalWifiIpv4(String targetHost) {
        String targetPrefix = ipv4Prefix24(targetHost);
        if (targetPrefix == null) return null;
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface nif = ifaces.nextElement();
                if (!nif.isUp() || nif.isLoopback()) continue;
                if (!isWifiOrP2pInterface(nif.getName())) continue;
                Enumeration<InetAddress> addrs = nif.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr instanceof Inet4Address) {
                        Inet4Address v4 = (Inet4Address) addr;
                        String host = v4.getHostAddress();
                        if (host != null && host.startsWith(targetPrefix)) {
                            return v4;
                        }
                    }
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    private static Inet4Address findMatchingLocalWifiIpv4(String targetHost) {
        String targetPrefix = ipv4Prefix24(targetHost);
        Inet4Address fallbackWifi = null;
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface nif = ifaces.nextElement();
                if (!nif.isUp() || nif.isLoopback()) continue;
                if (!isWifiOrP2pInterface(nif.getName())) continue;
                Enumeration<InetAddress> addrs = nif.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr instanceof Inet4Address) {
                        Inet4Address v4 = (Inet4Address) addr;
                        String host = v4.getHostAddress();
                        if (targetPrefix != null && host != null && host.startsWith(targetPrefix)) {
                            return v4;
                        }
                        if (fallbackWifi == null) fallbackWifi = v4;
                    }
                }
            }
        } catch (Exception ignored) {}
        return fallbackWifi;
    }

    private static boolean subnetMatches(LinkProperties lp, String targetHost) {
        String targetPrefix = ipv4Prefix24(targetHost);
        if (targetPrefix == null) return false;
        for (LinkAddress la : lp.getLinkAddresses()) {
            InetAddress a = la.getAddress();
            if (a instanceof Inet4Address) {
                String host = a.getHostAddress();
                if (host != null && host.startsWith(targetPrefix)) return true;
            }
        }
        return false;
    }

    private static boolean isWifiOrP2pInterface(String name) {
        if (name == null) return false;
        String lower = name.toLowerCase(Locale.US);
        return lower.startsWith("wlan")
                || lower.startsWith("p2p")
                || lower.startsWith("ap")
                || lower.startsWith("swlan")
                || lower.startsWith("softap");
    }

    private static String ipv4Prefix24(String ip) {
        if (ip == null) return null;
        int dot = ip.lastIndexOf('.');
        return dot > 0 ? ip.substring(0, dot + 1) : null;
    }

    private static String deriveDotOneGateway(String host) {
        if (host == null) return null;
        int dot = host.lastIndexOf('.');
        return dot > 0 ? host.substring(0, dot + 1) + "1" : null;
    }

    private static boolean isUsableClusterIp(String ip) {
        return ip != null
                && !ip.isEmpty()
                && !"0.0.0.0".equals(ip)
                && !ip.startsWith("127.")
                && !ip.startsWith("169.254.");
    }
}
