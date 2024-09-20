package com.tingfeng.webdav.client.uil;

import cn.hutool.core.thread.ThreadUtil;
import org.fourthline.cling.UpnpService;
import org.fourthline.cling.UpnpServiceImpl;
import org.fourthline.cling.model.action.ActionInvocation;
import org.fourthline.cling.model.message.UpnpResponse;
import org.fourthline.cling.model.message.header.STAllHeader;
import org.fourthline.cling.model.meta.Device;
import org.fourthline.cling.model.meta.Service;
import org.fourthline.cling.model.types.UDAServiceType;
import org.fourthline.cling.registry.DefaultRegistryListener;
import org.fourthline.cling.registry.Registry;
import org.fourthline.cling.support.avtransport.callback.SetAVTransportURI;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

public class DLNAUtil {
    private static final List<Device> DEVICES = new ArrayList<>();
    private static Consumer<List<Device>> DEVICES_CONSUMER = null;
    private static final UpnpService UPNP_SERVICE = new UpnpServiceImpl();
    /**
     * 获取此刻的设备列表
     * @return
     */
    public static List<Device> getCurrentDevices(){
        if(DEVICES.isEmpty()){
            searchDevices();
        }
        return DEVICES;
    }

    public static void setDevicesConsumer(Consumer<List<Device>> devicesConsumer){
        DEVICES_CONSUMER = devicesConsumer;
    }


    public static void push(Device device,String url,Consumer<Boolean> successOrFailConsumer){
        Service service = device.findService(new UDAServiceType("AVTransport"));
        UPNP_SERVICE.getControlPoint().execute(new SetAVTransportURI(service, url, "NO METADATA") {
            @Override
            public void success(ActionInvocation invocation) {
                System.out.println("成功投屏: " + url);
                if(successOrFailConsumer != null){
                    successOrFailConsumer.accept(true);
                }
                super.success(invocation);
            }

            @Override
            public void failure(ActionInvocation invocation, UpnpResponse operation, String defaultMsg) {
                System.out.println("失败投屏: " + url);
                if(successOrFailConsumer != null){
                    successOrFailConsumer.accept(false);
                }
                System.out.println("failure");
            }
        });
    }

    private static void searchDevices(){
        UPNP_SERVICE.getRegistry().addListener(new DefaultRegistryListener() {
            @Override
            public void deviceAdded(Registry registry, Device device) {
                if (!DEVICES.contains(device)) {
                    DEVICES.add(device);
                }
                if (DEVICES_CONSUMER != null) {
                    DEVICES_CONSUMER.accept(DEVICES);
                }
                super.deviceAdded(registry, device);
            }

            @Override
            public void deviceRemoved(Registry registry, Device device) {
                if (DEVICES.contains(device)) {
                    DEVICES.remove(device);
                }
                if (DEVICES_CONSUMER != null) {
                    DEVICES_CONSUMER.accept(DEVICES);
                }
                super.deviceRemoved(registry, device);
            }
        });
        UPNP_SERVICE.getControlPoint().search(new STAllHeader(), 15); // Search for all devices and services,搜索时间为 12s1
        if (DEVICES.isEmpty()) {
            ThreadUtil.sleep(5000); //暂停5秒 查找设备
        } else {
            ThreadUtil.sleep(3000); //暂停5秒 查找设备
        }
    }
}
