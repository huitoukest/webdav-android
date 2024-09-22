package com.tingfeng.webdav.client.uil;

import android.util.Log;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.*;
import java.util.stream.Collectors;

public class IpUtil {
    /**
     * 获取全部 IPV4地址:
     * @param excludeUnCommon 是否排除回环地址与虚拟网卡地址
     * @return
     * @throws SocketException
     */
    public static List<String> getIpv4Address(boolean excludeUnCommon) throws SocketException {
        List<String> list = new LinkedList<>();
        Enumeration<NetworkInterface> enumeration = NetworkInterface.getNetworkInterfaces();
        while (enumeration.hasMoreElements()) {
            NetworkInterface network = enumeration.nextElement();
            if (!(network.isVirtual() || !network.isUp())) {
                Enumeration<InetAddress> addresses = network.getInetAddresses();
                //System.out.println("网卡名称：" + network.getDisplayName() + ";" + network.getName());
                String displayName = network.getDisplayName().toLowerCase();
                if (displayName.contains("usb") || !excludeUnCommon || !Arrays.asList("VirtualBox","VMware", "VMnet").stream()
                        .anyMatch(it -> displayName.contains(it.toLowerCase()))) {
                    while (addresses.hasMoreElements()) {
                        InetAddress address = addresses.nextElement();
                        if ((address instanceof Inet4Address)) {
                            list.add(address.getHostAddress());
                        }
                    }
                }
            }
        }
        list = list.stream()
                .filter(it -> !excludeUnCommon || !it.equals("127.0.0.1"))
                .sorted(Comparator.comparingInt(it -> getOrderByIp(it)))
                .collect(Collectors.toList());
        return list;
    }



    private static int getOrderByIp(String ip){
        if(ip.contains("192.168.")){
            return 0;
        }
        if(ip.contains("172.16.")){
            return 1;
        }
        if(ip.contains("10.")){
            return 2;
        }
        return 3;
    }

    /**
     * 获取本地的一个ipv4地址,优先选取局域网地址
     * @return
     */
    public static String getLocalIpV4(){
        List<String> ipv4Address = null;
        try {
            ipv4Address = getIpv4Address(true);
        } catch (SocketException e) {
            e.printStackTrace();
            Log.e("网络地址获取异常:",e.getMessage());
        }
        if(ipv4Address == null || ipv4Address.isEmpty()) {
            return "";
        }
        return ipv4Address.get(0);
    }
}
