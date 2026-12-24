package it.smg.hu.projection;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.SurfaceView;
import android.view.View;
import android.widget.Toast;

import androidx.annotation.Keep;

import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

import it.smg.hu.config.Settings;
import it.smg.hu.manager.HondaConnectManager;
import it.smg.hu.ui.settings.KeymapFragment;
import it.smg.libs.common.Log;

public class InputDevice extends it.smg.libs.aasdk.projection.InputDevice implements View.OnTouchListener, View.OnKeyListener {
    private static final String TAG = "InputDevice";
    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());

    private static volatile InputDevice sInstance_ = null;

    public static boolean isReady() {
        return sInstance_ != null;
    }

    public static boolean sendButtonPress(final int buttonCode) {
        final InputDevice dev = sInstance_;
        if (dev != null) {
            try {
                if (Log.isInfo()) Log.i(TAG, "sendButtonPress -> sending keycode " + buttonCode);
                dev.sendButtonEvent(0, buttonCode); // ACTION_DOWN
                MAIN_HANDLER.postDelayed(() -> {
                    try {
                        if (sInstance_ == dev) {
                            dev.sendButtonEvent(1, buttonCode); // ACTION_UP
                        }
                    } catch (Exception ignored) {}
                }, 50);
                return true;
            } catch (Exception e) {
                Log.w(TAG, "Error sending button press " + buttonCode, e);
            }
        }
        return false;
    }

    public static void sendMediaPause() {
        final InputDevice dev = sInstance_;
        if (dev != null) {
            try {
                if (Log.isDebug()) Log.d(TAG, "sendMediaPause -> sending keycode 127 (PAUSE)");
                dev.sendButtonEvent(0, 127); // ACTION_DOWN
                MAIN_HANDLER.postDelayed(() -> {
                    try {
                        if (sInstance_ == dev) {
                            dev.sendButtonEvent(1, 127); // ACTION_UP
                        }
                    } catch (Exception ignored) {}
                }, 50);
            } catch (Exception e) {
                Log.w(TAG, "Error sending media pause", e);
            }
        }
    }

    public static void sendMediaPlay() {
        final InputDevice dev = sInstance_;
        if (dev != null) {
            try {
                if (Log.isDebug()) Log.d(TAG, "sendMediaPlay -> sending keycode 126 (PLAY)");
                dev.sendButtonEvent(0, 126); // ACTION_DOWN
                MAIN_HANDLER.postDelayed(() -> {
                    try {
                        if (sInstance_ == dev) {
                            dev.sendButtonEvent(1, 126); // ACTION_UP
                        }
                    } catch (Exception ignored) {}
                }, 50);
            } catch (Exception e) {
                Log.w(TAG, "Error sending media play", e);
            }
        }
    }

    private final Rect screenGeometry_;
    private final Rect touchScreenGeometry_;
    private final boolean isTouchScreenAvailable_;
    private Map<Integer, Integer> supportedButtonCodes_;

    private SurfaceView surfaceView_;
    private InputDevice.OnKeyHolder keyHolder_;
    private Context context_;

    public InputDevice(Context ctx, SurfaceView surfaceView, InputDevice.OnKeyHolder keyHolder){
        sInstance_ = this;
        surfaceView_ = surfaceView;
        keyHolder_ = keyHolder;
        context_ = ctx;

        Settings settings = Settings.instance();
        switch (settings.video.resolution()){
            case 2: // 720p
                screenGeometry_ = new Rect(1280, 720);
                break;
            case 3: // 1080p
                screenGeometry_ = new Rect(1920, 1080);;
                break;
            case 4: // 1440p
                screenGeometry_ = new Rect(2560, 1440);;
                break;
            default: // 480p
                screenGeometry_ = new Rect(800, 480);
                break;
        }

        isTouchScreenAvailable_ = ctx.getPackageManager().hasSystemFeature("android.hardware.touchscreen");
        if (Log.isDebug()) Log.d(TAG, "isAvailable: " + isTouchScreenAvailable_);

        if (isTouchScreenAvailable_) {
            DisplayMetrics metrics = ctx.getResources().getDisplayMetrics();
            touchScreenGeometry_ = new Rect(metrics.widthPixels, metrics.heightPixels);
        } else {
            touchScreenGeometry_ = new Rect(0,0);
        }
        if (Log.isDebug()) Log.d(TAG, "using toucscreen geometry: " + touchScreenGeometry_);

        supportedButtonCodes_ = new HashMap<>();
        for (KeymapFragment.KeyMap c : KeymapFragment.KeyMap.values()){
            int k = settings.keymap.key(c.keyName() + "_code");
            if (k == 0){
                settings.keymap.key(c.keyName() + "_code", c.defaultValue());
                k = c.defaultValue();
            }

            if (k != -1){
                int v = settings.keymap.key(c.keyName());
                if (v == 0){
                    settings.keymap.key(c.keyName(), c.defaultAction());
                    v = c.defaultAction();
                }
                // Default SOURCE button to TOGGLE_PLAY (85) for seamless Play/Pause on steering wheel
                if (c == KeymapFragment.KeyMap.SOURCE && (v == 0 || v == 127 || v == Settings.Keymap.ACTION_CHANGE_SOURCE)) {
                    v = 85;
                    settings.keymap.key(c.keyName(), 85);
                }
                supportedButtonCodes_.put(k, v);
            }
        }

        if (Log.isDebug()) Log.d(TAG, "supported button codes: " + supportedButtonCodes_);
    }

    @Keep
    @Override
    public void start() {
        gainFocus();
    }

    @Keep
    @Override
    public void stop() {
        if (Log.isInfo()) Log.i(TAG, "stop");
        if (sInstance_ == this) {
            sInstance_ = null;
        }
        releaseFocus();
        surfaceView_ = null;
        keyHolder_ = null;
    }

    @Keep
    @Override
    public void gainFocus() {
        Log.d(TAG, "gain focus");
        if (surfaceView_ != null) {
            if (Log.isDebug()) Log.d(TAG,"gainFocus -> add touchlistener to surfaceview");
            surfaceView_.setOnTouchListener(this);
        }
        if (keyHolder_ != null){
            keyHolder_.setOnKeyListener(this);
        }
    }

    @Keep
    @Override
    public void releaseFocus() {
        if (surfaceView_ != null) {
            if (Log.isDebug()) Log.d(TAG,"releaseFocus -> remove touchlistener from surfaceview");
            surfaceView_.setOnTouchListener(null);
        }
        if (keyHolder_ != null){
            keyHolder_.setOnKeyListener(null);
        }
    }

    @Keep
    @Override
    public int[] getSupportedButtonCodes() {
        Set<Integer> uniqueCodes = new LinkedHashSet<>();
        if (supportedButtonCodes_ != null && !supportedButtonCodes_.isEmpty()){
            uniqueCodes.addAll(supportedButtonCodes_.values());
        }
        // Always advertise ButtonCode.BACK (0x04 / KeyEvent.KEYCODE_BACK) so
        // short-pressing the head unit Back button navigates inside Android Auto.
        uniqueCodes.add(KeyEvent.KEYCODE_BACK);

        int[] codes = new int[uniqueCodes.size()];
        int i = 0;
        for (Integer c : uniqueCodes) {
            codes[i++] = c;
        }
        return codes;
    }

    @Keep
    @Override
    public boolean hasTouchscreen() {
        return isTouchScreenAvailable_;
    }

    @Keep
    @Override
    public Rect getTouchscreenGeometry() {
        return touchScreenGeometry_;
    }

    @Override
    public boolean onTouch(View v, MotionEvent event) {
        int count = event.getPointerCount();
        if (count > 0) {
            TouchAction[] ta = new TouchAction[count];
            for (int i = 0; i < count; i++) {
                final int x = (int) ((event.getX(i) / touchScreenGeometry_.width) * screenGeometry_.width);
                final int y = (int) ((event.getY(i) / touchScreenGeometry_.height) * screenGeometry_.height);
                final int owner = event.getPointerId(i);
                ta[i] = new TouchAction(x, y, owner);
            }
            sendTouchEvent(event.getActionMasked(), event.getActionIndex(), ta);
        }
        return true;
    }

    @Override
    public boolean onKey(View v, int keyCode, KeyEvent event) {
        if (supportedButtonCodes_ != null && supportedButtonCodes_.containsKey(keyCode)) {
            int button = supportedButtonCodes_.get(keyCode);
            if (Log.isInfo() && event.getAction() == KeyEvent.ACTION_DOWN) {
                Log.i(TAG, "onKey -> keyCode=" + keyCode + ", button=" + button + ", repeat=" + event.getRepeatCount());
            }
            if (Log.isDebug()) {
                MAIN_HANDLER.post(() -> {
                    Toast.makeText(context_, "event key: " + keyCode + " action: " + event.getAction() + " -> button: " + button, Toast.LENGTH_SHORT).show();
                });
            }

            final int plusKeyCode = Settings.instance().keymap.key(KeymapFragment.KeyMap.PLUS.keyName() + "_code");
            final int minusKeyCode = Settings.instance().keymap.key(KeymapFragment.KeyMap.MINUS.keyName() + "_code");

            if (keyCode == plusKeyCode && Settings.instance().advanced.hondaIntegrationEnabled()){
                if (event.getAction() == KeyEvent.ACTION_DOWN) { // increase/decrease volume only on action down to prevent double increase/decrease
                    HondaConnectManager.instance().increaseVolume();
                }
            } else if (keyCode == minusKeyCode && Settings.instance().advanced.hondaIntegrationEnabled()) {
                if (event.getAction() == KeyEvent.ACTION_DOWN) { // increase/decrease volume only on action down to prevent double increase/decrease
                    HondaConnectManager.instance().decreaseVolume();
                }
            } else if (button == Settings.Keymap.ACTION_CHANGE_SOURCE) {
                // Allow the car's native system / CAN bus to handle SOURCE button natively without ODA intercepting
                if (Log.isDebug()) Log.d(TAG, "SOURCE key mapped to CHANGE_AUDIO_SOURCE -> letting native system handle it");
                return false;
            } else {
                if (button == Settings.Keymap.KEYMAP_BTN_TALK_DEFAULT_VALUE
                        && event.getAction() == KeyEvent.ACTION_DOWN
                        && Settings.instance().advanced.hondaIntegrationEnabled()
                        && HondaConnectManager.instance() != null) {
                    HondaConnectManager.instance().onTalkKeyPressed();
                }
                int action = event.getAction(); // 1 - UP, 0 - DOWN
                sendButtonEvent(action, button);
            }

            return true;
        }

        return false;
    }

    public interface OnKeyHolder {
        void setOnKeyListener(View.OnKeyListener listener);
    }

}
