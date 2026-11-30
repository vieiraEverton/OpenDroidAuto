package it.smg.hu.manager;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;

import it.smg.hu.config.Settings;
import it.smg.hu.service.ODAService;
import it.smg.hu.ui.MainActivity;
import it.smg.hu.ui.PlayerActivity;
import it.smg.hu.ui.notification.NotificationFactory;
import it.smg.libs.common.Log;

public class UsbReceiver extends BroadcastReceiver {

    private static final String TAG = "UsbReceiver";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (Log.isDebug()) Log.d(TAG, "onReceive action= " + intent.getAction());
        USBManager manager = USBManager.instance();

        if (manager == null || intent == null) {
            return;
        }

        String action = intent.getAction();
        if (USBManager.ACTION_USB_PERMISSION.equals(action)) {
            UsbDevice device = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
            boolean granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
            manager.onUsbPermissionResult(device, granted);
        } else if (USBManager.USB_DEVICE_ATTACHED.equals(action)) {
            UsbDevice device = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
            if (Log.isDebug()) Log.d(TAG, "attached device " + device);
            manager.onUsbDeviceDetected(intent.getParcelableExtra(UsbManager.EXTRA_DEVICE));
        } else if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(action)) {
            manager.onUsbDetached(intent.getParcelableExtra(UsbManager.EXTRA_DEVICE));
            if (manager.aoapDevice() == null
                    && Settings.instance() != null
                    && Settings.instance().advanced.hondaIntegrationEnabled()
                    && HondaConnectManager.instance() != null) {
                HondaConnectManager.instance().cancelPendingBootLaunch();
            }
        } else if (USBManager.ATTACH_AOAP_DEVICE.equals(action)) {
            boolean autoStart = Settings.instance() == null || Settings.instance().connectivity.autoStart();
            if (!autoStart) {
                if (Log.isInfo()) Log.i(TAG, "auto-start disabled in settings; USB device ready for manual/widget launch");
                return;
            }
            if (!PlayerActivity.isActive()){
                if (Settings.instance() != null
                        && Settings.instance().advanced.hondaIntegrationEnabled()
                        && HondaConnectManager.instance() != null) {
                    HondaConnectManager.instance().launchPlayerWhenBootReady(context, ODAService.MODE_USB);
                } else {
                    if (Log.isInfo()) Log.i(TAG, "auto-starting PlayerActivity on USB attach");
                    Intent startIntent = new Intent(context.getApplicationContext(), PlayerActivity.class);
                    startIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
                    startIntent.putExtra("mode", ODAService.MODE_USB);
                    context.getApplicationContext().startActivity(startIntent);
                }
            }
        }
    }
}
