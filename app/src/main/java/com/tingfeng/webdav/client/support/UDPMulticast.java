package com.tingfeng.webdav.client.support;

import java.net.DatagramPacket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class UDPMulticast {
    private final static int MAX_LENGTH = 1024;
    private final ExecutorService executorService;
    private final String ip;
    private final int port;
    private boolean exit = false;

    public UDPMulticast(String _ip, int _port) {
        ip = _ip;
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
                MulticastSocket sender = new MulticastSocket();
                InetAddress group = InetAddress.getByName(ip);
                DatagramPacket datagramPacket = new DatagramPacket(data, data.length, group, port);
                sender.send(datagramPacket);
                sender.close();
            } catch (Exception e) {
                e.printStackTrace();
            }
        });
    }

    public void receive(DataCallback callback) {
        executorService.execute(() -> {
            try {
                InetAddress groupAddress = InetAddress.getByName(ip);
                MulticastSocket multicastSocket = new MulticastSocket(port);
                multicastSocket.joinGroup(groupAddress);
                byte[] data = new byte[MAX_LENGTH];
                DatagramPacket datagramPacket = new DatagramPacket(data, data.length);

                while (!exit) {
                    multicastSocket.receive(datagramPacket);

                    final String dataString = new String(data, 0, datagramPacket.getLength());
                    InetSocketAddress inetSocketAddress = (InetSocketAddress) datagramPacket.getSocketAddress();
                    System.out.println("UDPMulticast received:" + dataString + ", remote address=" + inetSocketAddress.getHostName() + ", remote port=" + inetSocketAddress.getPort());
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
    @FunctionalInterface
    public interface DataCallback {
        void onDataArrived(String remoteHostName, String dataString);
    }
}

