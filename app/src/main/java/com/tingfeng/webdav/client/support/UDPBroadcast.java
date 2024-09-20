package com.tingfeng.webdav.client.support;

import java.net.*;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class UDPBroadcast {
    private final static int MAX_LENGTH = 1024;
    private final ExecutorService executorService;
    private final HashMap<String, InetAddress> broadcastMap = new HashMap<>();
    private final int port;
    private boolean exit = false;

    public UDPBroadcast(int _port) {
        port = _port;
        executorService = Executors.newCachedThreadPool();
    }

    public void sendString(String dataString) {
        executorService.execute(() -> {
            try {
                byte[] data = new byte[MAX_LENGTH];
                byte[] tmp = dataString.getBytes();
                if (tmp.length < data.length) {
                    data = tmp;
                } else {
                    Arrays.fill(data, (byte) 0);
                    System.arraycopy(tmp, 0, data, 0, data.length);
                }

                HashMap<String, InetAddress> broadcastAddresses = listAllBroadcastAddresses();
                Set<Map.Entry<String, InetAddress>> entry = broadcastAddresses.entrySet();
                for (Map.Entry<String, InetAddress> item : entry) {
                    DatagramSocket socket = new DatagramSocket();
                    socket.setBroadcast(true);
                    String name = item.getKey();
                    InetAddress inetAddress = item.getValue();
                    //System.out.println("send broadcast from [" + name + "] " + inetAddress);
                    DatagramPacket datagramPacket = new DatagramPacket(data, data.length, inetAddress, port);
                    socket.send(datagramPacket);
                    socket.close();
                }

            } catch (Exception e) {
                e.printStackTrace();
            }
        });
    }

    public void receive(DataCallback callback) {
        executorService.execute(() -> {
            try {
                DatagramSocket datagramSocket = new DatagramSocket(port);
                byte[] data = new byte[MAX_LENGTH];
                DatagramPacket datagramPacket = new DatagramPacket(data, data.length);

                while (!exit) {
                    datagramSocket.receive(datagramPacket);

                    final String dataString = new String(data, 0, datagramPacket.getLength());
                    InetSocketAddress inetSocketAddress = (InetSocketAddress) datagramPacket.getSocketAddress();
                    System.out.println("UDPBroadcast received:" + dataString + ", remote address=" + inetSocketAddress.getHostName() + ", remote port=" + inetSocketAddress.getPort());
                    if (callback != null) {
                        callback.onDataArrived(inetSocketAddress.getHostName(), dataString);
                    }
                }
            } catch (Exception e) {
                e.printStackTrace();
            }
        });
    }

    public void release() {
        exit = true;
        executorService.shutdownNow();
    }

    HashMap<String, InetAddress> listAllBroadcastAddresses() throws SocketException {
        Enumeration<NetworkInterface> networkInterfaces = NetworkInterface.getNetworkInterfaces();
        while (networkInterfaces.hasMoreElements()) {
            NetworkInterface networkInterface = networkInterfaces.nextElement();
            if (networkInterface.isLoopback() || !networkInterface.isUp()) {
                continue;
            }

            for (InterfaceAddress interfaceAddress : networkInterface.getInterfaceAddresses()) {
                InetAddress inetBroadcastAddress = interfaceAddress.getBroadcast();
                if (inetBroadcastAddress != null) {
                    broadcastMap.put(networkInterface.getDisplayName(), inetBroadcastAddress);
                }
            }
        }
        return broadcastMap;
    }

    public interface DataCallback {
        void onDataArrived(String remoteHostName, String dataString);
    }

    public static void main(String[] args) {
        UDPBroadcast udpBroadcast = new UDPBroadcast(1900);
        udpBroadcast.receive(new DataCallback() {
            @Override
            public void onDataArrived(String remoteHostName, String dataString) {
                System.out.println(remoteHostName + " : " + dataString);
            }
        });

        for (int i = 0; i < 100; i++) {
            udpBroadcast.sendString("hello");
            try {
                Thread.sleep(5000);
            } catch (InterruptedException e) {
                e.printStackTrace();
            }
        }
    }
}

