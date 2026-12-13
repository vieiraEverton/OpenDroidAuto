package it.smg.hu.ui;

import android.app.Activity;
import android.content.Intent;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.os.Bundle;

import androidx.annotation.Nullable;

import it.smg.hu.manager.USBManager;
import it.smg.hu.manager.UsbReceiver;
import it.smg.libs.common.Log;

public class UsbActivity extends Activity {

    private static final String TAG = "UsbActivity";

    private Intent newUsbDeviceIntent_ = null;

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (Log.isDebug()) Log.d(TAG, "onCreate");
        getWindow().setLayout(0, 0);
        dispatchAndFinish(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (Log.isDebug()) Log.d(TAG, "onNewIntent, action " + (intent != null ? intent.getAction() : "null"));
        dispatchAndFinish(intent);
    }

    private void dispatchAndFinish(@Nullable Intent intent) {
        if (intent != null) {
            if (Log.isInfo()) Log.i(TAG, "intent action: " + intent.getAction());
            if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equalsIgnoreCase(intent.getAction())) {
                if (Log.isInfo()) Log.i(TAG, "new usb device intent: " + intent);
                UsbDevice device = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                if (device != null) {
                    Intent newUsbDevice = new Intent(this, UsbReceiver.class);
                    newUsbDevice.setAction(USBManager.USB_DEVICE_ATTACHED);
                    newUsbDevice.putExtra(UsbManager.EXTRA_DEVICE, device);
                    sendBroadcast(newUsbDevice);
                }
            }
        }
        newUsbDeviceIntent_ = null;
        finish();
        overridePendingTransition(0, 0);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!isFinishing()) {
            finish();
            overridePendingTransition(0, 0);
        }
    }

    @Override
    protected void onPause() {
        if (Log.isDebug()) Log.d(TAG, "onPause");
        super.onPause();
    }
}
