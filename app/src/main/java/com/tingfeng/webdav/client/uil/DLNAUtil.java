package com.tingfeng.webdav.client.uil;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.IBinder;
import android.util.Log;

import com.tingfeng.webdav.client.support.MyAndroidUpnpServiceImpl;

import org.fourthline.cling.android.AndroidUpnpService;
import org.fourthline.cling.model.action.ActionInvocation;
import org.fourthline.cling.model.message.UpnpResponse;
import org.fourthline.cling.model.meta.Device;
import org.fourthline.cling.model.meta.DeviceDetails;
import org.fourthline.cling.model.meta.Service;
import org.fourthline.cling.model.types.UDAServiceType;
import org.fourthline.cling.registry.DefaultRegistryListener;
import org.fourthline.cling.registry.Registry;
import org.fourthline.cling.registry.RegistryListener;
import org.fourthline.cling.support.avtransport.callback.SetAVTransportURI;

import cn.hutool.core.io.FileUtil;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.stream.Collectors;

public class DLNAUtil {
    private static final List<Device> DEVICES = new CopyOnWriteArrayList<>();
    private static Consumer<List<Device>> devicesConsumer = null;
    private static AndroidUpnpService upnpService;
    private static RegistryListener deviceRegistryListener;
    private static ServiceConnection serviceConnection;

    private static void initConnection(){
        if(serviceConnection != null){
            return;
        }
        deviceRegistryListener = new DefaultRegistryListener() {
            @Override
            public void deviceAdded(Registry registry, Device device) {
                if (!DEVICES.contains(device)) {
                    DEVICES.add(device);
                }
                if (devicesConsumer != null) {
                    devicesConsumer.accept(DEVICES);
                }
                super.deviceAdded(registry, device);
            }

            @Override
            public void deviceRemoved(Registry registry, Device device) {
                if (DEVICES.contains(device)) {
                    DEVICES.remove(device);
                }
                if (devicesConsumer != null) {
                    devicesConsumer.accept(DEVICES);
                }
                super.deviceRemoved(registry, device);
            }
        };
        serviceConnection = new ServiceConnection() {
            @Override
            public void onServiceConnected(ComponentName className, IBinder service) {
                upnpService = (AndroidUpnpService) service;
                // 添加监听
                upnpService.getRegistry().addListener(deviceRegistryListener);
                // 添加已知的设备
                for (Device device : upnpService.getRegistry().getDevices()) {
                    DEVICES.add(device);
                }
                // 搜索所有的设备
                upnpService.getControlPoint().search();
            }
            @Override
            public void onServiceDisconnected(ComponentName className) {
                upnpService = null;
            }
        };
    }

    public static void startSearch(Activity activity){
        if (upnpService != null) {
            // Already connected, just trigger a new search
            upnpService.getControlPoint().search();
            return;
        }
        initConnection();
        // This will start the UPnP service if it wasn't already started
        activity.getApplicationContext().bindService(new Intent(activity, MyAndroidUpnpServiceImpl.class),
                serviceConnection, Context.BIND_AUTO_CREATE);
    }

    public static void stopSearch(Activity activity,boolean unbindUPNPService){
        if (upnpService != null) {
            upnpService.getRegistry().removeListener(deviceRegistryListener);
        }
        // This will stop the UPnP service if nobody else is bound to it
        if(unbindUPNPService) {
            activity.getApplicationContext().unbindService(serviceConnection);
        }
    }

    /**
     * 获取此刻的设备列表
     * @return
     */
    public static List<Device> getCurrentDevices(Activity activity){
        if(DEVICES.isEmpty()){
            startSearch(activity);
        }
        return DEVICES;
    }

    public static void setDevicesConsumer(Consumer<List<Device>> consumer){
        DLNAUtil.devicesConsumer = consumer;
    }

    public static List<String> getDeviceNames(Collection<Device> devices){
        return devices.stream().map(it -> getDeviceFriendlyName(it))
                .collect(Collectors.toList());
    }

    public static String getDeviceFriendlyName(Device device){
        return Optional.ofNullable(device).map(Device::getDetails)
                .map(DeviceDetails::getFriendlyName).orElse(device.getDisplayString());
    }


    public static Device findDeviceByName(Collection<Device> devices,String friendlyName){
        return devices.stream()
                .filter(it -> getDeviceFriendlyName(it).equals(friendlyName))
                .findFirst().orElse(null);
    }


    private static String mimeForUrl(String url) {
        String ext = FileUtil.extName(url);
        return MimeType.getType(ext, "video/mp4");
    }

    private static String buildMetadataXml(String url, String fileName) {
        String mime = mimeForUrl(url);
        String safeFileName = fileName != null ? fileName.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;") : "Video";
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
                + "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\""
                + " xmlns:dc=\"http://purl.org/dc/elements/1.1/\""
                + " xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\""
                + " xmlns:dlna=\"urn:schemas-dlna-org:metadata-1-0/\">"
                + "<item id=\"0\" parentID=\"-1\" restricted=\"true\">"
                + "<dc:title>" + safeFileName + "</dc:title>"
                + "<dc:creator>WebDAV</dc:creator>"
                + "<upnp:class>object.item.videoItem</upnp:class>"
                + "<res protocolInfo=\"http-get:*:" + mime + ":DLNA.ORG_OP=01;DLNA.ORG_CI=0\""
                + ">" + url.replace("&", "&amp;") + "</res>"
                + "</item></DIDL-Lite>";
    }

    public static void push(Device device, String url, String fileName, Consumer<Boolean> successOrFailConsumer){
        Service service = device.findService(new UDAServiceType("AVTransport"));
        String metadata = buildMetadataXml(url, fileName);
        upnpService.getControlPoint().execute(new SetAVTransportURI(service, url, metadata) {
            @Override
            public void success(ActionInvocation invocation) {
                Log.i("DLNAUtil", "投屏成功: " + url);
                if(successOrFailConsumer != null){
                    successOrFailConsumer.accept(true);
                }
                super.success(invocation);
            }

            @Override
            public void failure(ActionInvocation invocation, UpnpResponse operation, String defaultMsg) {
                Log.w("DLNAUtil", "投屏失败: " + url + ", msg: " + defaultMsg);
                if(successOrFailConsumer != null){
                    successOrFailConsumer.accept(false);
                }
            }
        });
    }

    /*private static void searchDevices(){

        upnpService.getRegistry().addListener();
        //UPNP_SERVICE.getControlPoint().search(new STAllHeader(), 15); // Search for all devices and services,搜索时间为 12s1
        if (DEVICES.isEmpty()) {
            ThreadUtil.sleep(5000); //暂停5秒 查找设备
        } else {
            ThreadUtil.sleep(3000); //暂停5秒 查找设备
        }
    }*/
}
