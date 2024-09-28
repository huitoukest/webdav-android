package com.tingfeng.webdav.client.support;

import org.fourthline.cling.UpnpServiceConfiguration;
import org.fourthline.cling.android.AndroidUpnpServiceConfiguration;
import org.fourthline.cling.android.AndroidUpnpServiceImpl;
import org.fourthline.cling.binding.xml.ServiceDescriptorBinder;
import org.fourthline.cling.binding.xml.UDA10ServiceDescriptorBinderImpl;

public class MyAndroidUpnpServiceImpl extends AndroidUpnpServiceImpl {
    @Override
    protected UpnpServiceConfiguration createConfiguration() {
        return new AndroidUpnpServiceConfiguration(){
            @Override
            protected ServiceDescriptorBinder createServiceDescriptorBinderUDA10() {
                //return new DLNAUDA10ServiceDescriptorBinderSAXImpl();
                return new UDA10ServiceDescriptorBinderImpl();
            }
        };
    }
}
