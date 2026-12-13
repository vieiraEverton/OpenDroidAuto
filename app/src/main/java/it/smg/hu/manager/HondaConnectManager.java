package it.smg.hu.manager;

import android.annotation.SuppressLint;
import android.app.Instrumentation;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.RemoteException;
import android.os.SystemClock;
import android.widget.Toast;

import com.fujitsu_ten.displayaudio.android.content.CustomContext;
import com.fujitsu_ten.displayaudio.bluetooth.vr.BluetoothVr;
import com.fujitsu_ten.displayaudio.bluetooth.vr.BluetoothVrListener;
import com.fujitsu_ten.displayaudio.ecncservice.EcNcServiceNative;
import com.fujitsu_ten.displayaudio.modemanagement.IModeMgrInspectionCallBack;
import com.fujitsu_ten.displayaudio.modemanagement.IModeMgrServiceCallBack;
import com.fujitsu_ten.displayaudio.modemanagement.IModeMgrServiceSWKeyEventCallBack;
import com.fujitsu_ten.displayaudio.modemanagement.IModeMgrServiceSWSmartPhoneCallBack;
import com.fujitsu_ten.displayaudio.modemanagement.ModeMgrManager;
import com.fujitsu_ten.displayaudio.oom.OomManager;
import com.fujitsu_ten.displayaudio.statemanagement.IStateMgrServiceCallBack;
import com.fujitsu_ten.displayaudio.statemanagement.StateMgrChangeInfo;
import com.fujitsu_ten.displayaudio.statemanagement.StateMgrInfo;
import com.fujitsu_ten.displayaudio.statemanagement.StateMgrManager;
import com.fujitsu_ten.displayaudio.statemanagement.StateMgrServiceConst;
import com.fujitsu_ten.displayaudio.statusbarexservice.StatusBarExConst;
import com.fujitsu_ten.displayaudio.statusbarexservice.StatusBarExManager;
import com.fujitsu_ten.displayaudio.statusbarexservice.StatusBarExManagerData;
import com.fujitsu_ten.displayaudio.steeringmenuservice.service.ISteeringMenuService;
import com.fujitsu_ten.displayaudio.steeringmenuservice.service.ISteeringMenuServiceCallback;
import com.fujitsu_ten.displayaudio.whitelist.common.Constants;
import com.fujitsu_ten.displayaudio.whitelist.common.IWhiteList;
import com.fujitsu_ten.displayaudio.whitelist.common.ProcessControl;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import it.smg.hu.config.Settings;
import it.smg.hu.projection.InputDevice;
import it.smg.hu.projection.MediaStatusEvent;
import it.smg.hu.service.ODAService;
import it.smg.hu.ui.PlayerActivity;
import it.smg.hu.ui.settings.KeymapFragment;
import it.smg.libs.aasdk.messenger.ChannelId;
import it.smg.libs.aasdk.projection.ISensor;
import it.smg.libs.common.Log;

public class HondaConnectManager {

    public static class SWMode {
        public static final String SW_SERVICE = "SW SERVICE";
//        public static final String MODEMGR_KEY_CALLBACK = "MODEMGR KEY CALLBACK";
    }

    public static class  AudioStreamType {
        public static final int ADA_NORMAL = 11;
        public static final int ADA_INTERRUPT = 12;
        public static final int ADA_INTERRUPT_LP = 13;
        public static final int ADA_INTERRUPT_VR = 14;
        public static final int ADA_INTERRUPT_NAVI = 15;
    }

    static class ModeMgrMode {
        public static final int REQUEST_BOTH = Integer.parseInt("011111", 2); //31
        public static final int REQUEST_AUDIO = Integer.parseInt("011101", 2); //29
        public static final int REQUEST_VIDEO = Integer.parseInt("011110", 2); //30
        public static final int CONFIRM_BOTH = Integer.parseInt("111", 2); //7
        public static final int CONFIRM_AUDIO = Integer.parseInt("101", 2); //5
        public static final int CONFIRM_VIDEO = Integer.parseInt("110", 2); //6
        public static final int NOTIFY_BOTH = Integer.parseInt("11", 2); //3
        public static final int NOTIFY_AUDIO = Integer.parseInt("01", 2); //1
        public static final int NOTIFY_VIDEO = Integer.parseInt("10", 2); //2
    }

    private static final String TAG = "HondaConnectManager";

    private static final long HEARTBEAT_INTERVAL_MS = 4000;
    private static final int MODEMGR_ADDR_VOICETAG = 133;
    private static final int MODEMGR_ADDR_SIRI = 136;
    private static final long TALK_SUPPRESSION_WINDOW_MS = 5000L;
    private static final long VOICE_SESSION_TIMEOUT_MS = 15000L;
    private static final long COLD_BOOT_READY_TIMEOUT_MS = 15000L;
    private static final long COLD_BOOT_POLL_INTERVAL_MS = 400L;
    private static final long COLD_BOOT_SETTLE_DELAY_MS = 800L;
    private static final long STARTUP_AUDIO_OFF_GUARD_MS = 3000L;
    private static final long AUDIO_OFF_DEBOUNCE_MS = 1800L;
    private static final long NATIVE_SOURCE_DEBOUNCE_MS = 250L;
    private static final String ACTION_HONDA_STRG_KEY_EVENT = "com.fujitsu_ten.android.content.extra.STRG_KEY_EVENT";
    private static final String EXTRA_HONDA_STRG_KEY_EVENT = "strg_key_event";
    private static final int EXTRA_HONDA_STRG_KEY_VOICE_CANCEL = 4;

    private static HondaConnectManager instance_;

    private /*final*/ ModeMgrManager modeMgrManager_;
    private /*final*/ StateMgrManager stateMgrManager_;
    private StatusBarExManager statusBarExManager_;

    private IModeMgrServiceCallBack modeMgrServiceAudioVideoCallBack_;
    private IModeMgrServiceCallBack modeMgrServiceVideoCallBack_;

    private IStateMgrServiceCallBack stateMgrServiceCallBack_;

    // SteeringWheel service
    private ISteeringMenuService steeringMenuServiceIface_;
    private final ServiceConnection steeringMenuServiceConnection_;
    private ISteeringMenuServiceCallback steeringMenuServiceCallback_;
    private boolean boundToSteeringMenuService_;

    private IModeMgrServiceSWKeyEventCallBack modeMgrServiceSWKeyEventCallBack_;
    private IModeMgrServiceSWSmartPhoneCallBack modeMgrServiceSWSmartPhoneCallBack_;
    private IModeMgrInspectionCallBack modeMgrInspectionCallBack_;

    private volatile boolean micVrStarted_;

    // Bluetooth
    private BluetoothVr bluetoothVR_;
    private BluetoothVrListener bluetoothVrListener_;
    private boolean btVoiceControlRights_;

    private final Context context_;
    private final Settings settings_;

    private volatile boolean restoreActivity_;
    private volatile boolean isRunning_;
    private volatile boolean isSessionActive_;
    private volatile boolean hasAudioFocus_;
    private volatile boolean hasAudioFocusForMic_;
    private volatile boolean isOnNativeAudioSource_;
    private volatile boolean voiceSessionActive_;
    private volatile boolean speechAudioActive_;
    private volatile boolean wasOnNativeAudioBeforeVoice_;
    private volatile boolean restoreAfterVoiceTag_;
    private volatile long lastTalkKeyTimeMs_;
    private volatile long lastBackgroundTimeMs_;
    private volatile long lastReclaimTimeMs_;
    private volatile long lastVoiceTagReleaseTimeMs_;
    private volatile long lastSpeechAudioStartMs_;
    private volatile long lastInitAudioBindingMs_;
    private boolean wasMediaPlayingBeforeSourceSwitch_;
    private Runnable audioSourceSwitchRunnable_;
    private Runnable voiceSessionCleanupRunnable_;
    private Runnable deferredMicReleaseRunnable_;
    private Runnable bootLaunchRunnable_;
    private Runnable startupFocusVerifyRunnable_;
    private Runnable startupFocusSecondVerifyRunnable_;
    private ProcessControl pControl_;
    private CountDownLatch waitCondOn_;
    private CountDownLatch waitCondOff_;

    private ScheduledExecutorService heartbeatExecutor_;
    private ScheduledFuture<?> heartbeatFuture_;
    private volatile int currentModeState_;
    private volatile int currentIdx_;

    private final Handler mainHandler_;
    private ISensor.Listener dayNightListener_;

    public static void init(Context context){
        instance_ = new HondaConnectManager(context);
    }

    public static HondaConnectManager instance(){
        return instance_;
    }

    @SuppressLint("WrongConstant")
    private HondaConnectManager(Context context){
        if (Log.isDebug()) Log.d(TAG, "init");
        context_ = context;
        settings_ = Settings.instance();
        hasAudioFocus_ = false;
        hasAudioFocusForMic_ = false;
        micVrStarted_ = false;
        isRunning_ = false;
        isSessionActive_ = false;
        isOnNativeAudioSource_ = false;
        voiceSessionActive_ = false;
        speechAudioActive_ = false;
        wasOnNativeAudioBeforeVoice_ = false;
        restoreAfterVoiceTag_ = false;
        lastTalkKeyTimeMs_ = 0L;
        lastBackgroundTimeMs_ = 0L;
        lastReclaimTimeMs_ = 0L;
        lastVoiceTagReleaseTimeMs_ = 0L;
        lastSpeechAudioStartMs_ = 0L;
        lastInitAudioBindingMs_ = 0L;
        restoreActivity_ = false;
        mainHandler_ = new Handler(Looper.getMainLooper());
        currentModeState_ = 0;
        currentIdx_ = 255;

        try {
            modeMgrManager_ = (ModeMgrManager) context.getSystemService(CustomContext.MODE_MGR_SERVICE);
            if (modeMgrManager_ == null) {
                if (Log.isWarn()) Log.w(TAG, "modeMgrManager null");
            }

            stateMgrManager_ = (StateMgrManager) context.getSystemService(CustomContext.STATE_MGR_SERVICE);
            if (stateMgrManager_ == null) {
                if (Log.isWarn()) Log.w(TAG, "stateMgrManager null");
            }

            statusBarExManager_ = (StatusBarExManager) context.getSystemService(CustomContext.STATUS_BAR_EX_SERVICE);
            if (statusBarExManager_ == null) {
                if (Log.isWarn()) Log.w(TAG, "statusBarExManager null");
            } else {
                try {
                    statusBarExManager_.initManager(context);
                } catch (Throwable t) {
                    Log.w(TAG, "Error initializing statusBarExManager", t);
                }
            }

        } catch (Error e){
            Log.e(TAG, "error", e);
            modeMgrManager_ = null;
            stateMgrManager_ = null;
        }

        steeringMenuServiceConnection_ = new ServiceConnection() {
            private static final String TAG = "HondaConnectManager-steeringServiceConnection";

            @Override
            public void onServiceConnected(ComponentName name, IBinder service) {
                if (Log.isDebug()) Log.d(TAG, "Honda Wheel Service connected");
                boundToSteeringMenuService_ = true;
                steeringMenuServiceIface_ = ISteeringMenuService.Stub.asInterface(service);

                // Only capture steering wheel controls if Android Auto is actively open in foreground
                if (isRunning_ || it.smg.hu.ui.PlayerActivity.isActive()) {
                    registerSteeringMenuCallback();
                    notifySteeringMenuDispMode(1);
                }
            }

            @Override
            public void onServiceDisconnected(ComponentName name) {
                if (Log.isDebug()) Log.d(TAG, "Honda Wheel Service disconnected");
                boundToSteeringMenuService_ = false;
                steeringMenuServiceIface_ = null;
            }
        };

        if (settings_.advanced.useBtMicVr()) {
            bluetoothVR_ = BluetoothVr.getInstance();
            if (bluetoothVR_ != null) {
                if (Log.isDebug()) Log.d(TAG, "bluetoothVR " + bluetoothVR_);
                bluetoothVrListener_ = new BTVrListener();
            }
        }

        try {
            pControl_ = IWhiteList.getProcessControl("it.smg.hu", null);
            if (pControl_ != null) {
                if (Log.isDebug()) {
                    Log.d(TAG, "ProcessControl [ ");
                    Log.d(TAG, "appType= " + pControl_.appType);
                    Log.d(TAG, "authType= " + pControl_.authType);
                    Log.d(TAG, "lastMode= " + pControl_.lastMode);
                    Log.d(TAG, "oomSetPerm= " + pControl_.oomSetPerm);
                    Log.d(TAG, "result= " + pControl_.result);
                    Log.d(TAG, "soundInterrupt= " + pControl_.soundInterrupt);
                    Log.d(TAG, "soundInterruptMute= " + pControl_.soundInterruptMute);
                    Log.d(TAG, "soundOut= " + pControl_.soundOut);
                    Log.d(TAG, "videoOut= " + pControl_.videoOut);
                    Log.d(TAG, "]");
                }
            }
        } catch (Throwable t){
            Log.e(TAG, "process control error", t);
        }

    }

    public int mediaAudioStream(ChannelId audioChannel){
        if (isPreinstall()){
            switch (audioChannel) {
                case SPEECH_AUDIO:
                case SYSTEM_AUDIO:
                    return AudioStreamType.ADA_INTERRUPT_NAVI;
                case MEDIA_AUDIO:
                default:
                    return AudioStreamType.ADA_NORMAL;
            }
        }

        return AudioTrack.MODE_STREAM;
    }

    public void adjustPermission(){
        try {
            int ret = OomManager.getOomAdjustment(context_);
            if (Log.isDebug()) Log.d(TAG, "getOomAdjustment " + ret);
            ret = OomManager.setOomAdjustmentCoreServer(context_);
            if (Log.isDebug()) Log.d(TAG, "setOomAdjustment " + ret);
        } catch (Exception e){
            Log.e(TAG, "error in adjustPermission", e);
        }
    }

    public void requestAudioFocus(){
        if (!micVrStarted_ && !speechAudioActive_) {
            voiceSessionActive_ = false;
            hasAudioFocusForMic_ = false;
            mainHandler_.post(() -> {
                if (deferredMicReleaseRunnable_ != null) {
                    mainHandler_.removeCallbacks(deferredMicReleaseRunnable_);
                    deferredMicReleaseRunnable_ = null;
                }
                if (voiceSessionCleanupRunnable_ != null) {
                    mainHandler_.removeCallbacks(voiceSessionCleanupRunnable_);
                    voiceSessionCleanupRunnable_ = null;
                }
            });
        }

        int targetIdx = settings_.advanced.modeMgrAudioVideoIdx();
        boolean needsFocus = !hasAudioFocus_;
        if (!needsFocus && modeMgrManager_ != null) {
            try {
                int onAudioAddr = modeMgrManager_.getModeMgrOnAudioAddr();
                int onVideoAddr = modeMgrManager_.getModeMgrOnVideoAddr();
                if ((onAudioAddr != targetIdx && onAudioAddr > 0)
                        || (onVideoAddr != targetIdx && onVideoAddr > 0)) {
                    if (Log.isInfo()) Log.i(TAG, "requestAudioFocus: reclaiming " + targetIdx + " (onAudio=" + onAudioAddr + ", onVideo=" + onVideoAddr + ")");
                    needsFocus = true;
                }
            } catch (Exception ignored) {}
        }

        // If AUTH_TYPE <> preinstall the app has already audio focus
        if (isPreinstall() && modeMgrManager_ != null && needsFocus) {
            isOnNativeAudioSource_ = false;
            requestFocus(targetIdx, ModeMgrMode.REQUEST_BOTH);

            ensureAudioUnmuted();

            if (statusBarExManager_ != null) {
                try {
                    if (Log.isDebug()) Log.d(TAG, "requestAudioFocus statusBarExManager_ audioSourceStartUp");
                    statusBarExManager_.audioSourceStartUp(StatusBarExConst.SOURCE_NAME_BLUETOOTH);
                    StatusBarExManagerData data = new StatusBarExManagerData();

                    if (targetIdx == 197) {
                        data.mSourceName = StatusBarExConst.SOURCE_NAME_BLUETOOTH;
                    } else {
                        data.mSourceName = StatusBarExConst.SOURCE_NAME_3RD_PARTY_AUTH;
                    }

                    statusBarExManager_.requestInterruptDraw(0, data);
                } catch (Exception ignored) {}
            }

            if (isRunning_ || it.smg.hu.ui.PlayerActivity.isActive()) {
                registerSteeringMenuCallback();
                registerModeMgrSWCallbacks();
                notifySteeringMenuDispMode(1);
            }

            hasAudioFocus_ = true;

            if (settings_.advanced.hondaImidEnabled()) {
                try {
                    modeMgrManager_.setImidConnectStatus(0);
                } catch (Exception ignored) {}
            }
        }

        if (restoreAfterVoiceTag_ && isSessionActive_ && !it.smg.hu.ui.PlayerActivity.isActive()) {
            restorePlayerActivity();
        }
    }

    public void ensureAudioUnmuted() {
        try {
            AudioManager am = (AudioManager) context_.getSystemService(Context.AUDIO_SERVICE);
            if (am != null) {
                int stream = AudioStreamType.ADA_NORMAL;
                am.setStreamMute(stream, false);
                int vol = am.getStreamVolume(stream);
                int max = am.getStreamMaxVolume(stream);
                if (vol <= 0 && max > 0) {
                    am.setStreamVolume(stream, max, 0);
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "Error ensuring audio unmuted", t);
        }
    }

    private void ensureSpeechAudioUnmuted() {
        try {
            AudioManager am = (AudioManager) context_.getSystemService(Context.AUDIO_SERVICE);
            if (am != null) {
                int stream = AudioStreamType.ADA_INTERRUPT_NAVI;
                am.setStreamMute(stream, false);
                int vol = am.getStreamVolume(stream);
                int max = am.getStreamMaxVolume(stream);
                if (vol <= 0 && max > 0) {
                    am.setStreamVolume(stream, max, 0);
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "Error ensuring speech audio unmuted", t);
        }
    }

    private void setImidSafeZero() {
        if (isPreinstall() && modeMgrManager_ != null) {
            try {
                modeMgrManager_.setImidConnectStatus(0);
            } catch (Exception ignored) {}
        }
    }

    public boolean isHeadUnitBootReady() {
        if (!isPreinstall() || stateMgrManager_ == null) {
            return true;
        }
        try {
            StateMgrInfo state = stateMgrManager_.getAllState();
            if (state == null) {
                return true;
            }
            return state.openingScreen == StateMgrServiceConst.STATE_OFF
                    && state.audioResumeCompleted == StateMgrServiceConst.STATE_COMPLETED
                    && state.videoResumeCompleted == StateMgrServiceConst.STATE_COMPLETED;
        } catch (Throwable t) {
            return true;
        }
    }

    public void cancelPendingBootLaunch() {
        mainHandler_.post(() -> {
            if (bootLaunchRunnable_ != null) {
                mainHandler_.removeCallbacks(bootLaunchRunnable_);
                bootLaunchRunnable_ = null;
            }
        });
    }

    private void startPlayerActivityIntent(Context appCtx, String mode) {
        Intent startIntent = new Intent(appCtx, PlayerActivity.class);
        startIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
        startIntent.putExtra("mode", mode);
        appCtx.startActivity(startIntent);
    }

    public void launchPlayerWhenBootReady(final Context context, final String mode) {
        final Context appCtx = context.getApplicationContext();
        if (isHeadUnitBootReady()) {
            cancelPendingBootLaunch();
            if (!PlayerActivity.isActive()) {
                if (Log.isInfo()) Log.i(TAG, "auto-starting PlayerActivity on USB attach");
                startPlayerActivityIntent(appCtx, mode);
            }
            return;
        }

        adjustPermission();
        final long startWaitMs = SystemClock.elapsedRealtime();
        if (Log.isInfo()) {
            Log.i(TAG, "Cold boot detected (OpeningScreen/ModeMgr resume active); deferring PlayerActivity launch until ready");
        }

        mainHandler_.post(() -> {
            if (bootLaunchRunnable_ != null) {
                mainHandler_.removeCallbacks(bootLaunchRunnable_);
                bootLaunchRunnable_ = null;
            }
            Runnable poll = new Runnable() {
                @Override
                public void run() {
                    bootLaunchRunnable_ = null;
                    if (PlayerActivity.isActive()) {
                        return;
                    }
                    if (ODAService.MODE_USB.equals(mode)
                            && (USBManager.instance() == null || USBManager.instance().aoapDevice() == null)) {
                        if (Log.isInfo()) Log.i(TAG, "USB detached while waiting for cold boot readiness; cancelling launch");
                        return;
                    }
                    long waitedMs = SystemClock.elapsedRealtime() - startWaitMs;
                    boolean ready = isHeadUnitBootReady();
                    if (ready || waitedMs >= COLD_BOOT_READY_TIMEOUT_MS) {
                        long settleMs = ready ? COLD_BOOT_SETTLE_DELAY_MS : 0L;
                        if (Log.isInfo()) {
                            Log.i(TAG, "Cold boot wait complete (ready=" + ready + ", waited=" + waitedMs
                                    + "ms) -> launching PlayerActivity in " + settleMs + "ms");
                        }
                        bootLaunchRunnable_ = () -> {
                            bootLaunchRunnable_ = null;
                            if (PlayerActivity.isActive()) {
                                return;
                            }
                            if (ODAService.MODE_USB.equals(mode)
                                    && (USBManager.instance() == null || USBManager.instance().aoapDevice() == null)) {
                                return;
                            }
                            startPlayerActivityIntent(appCtx, mode);
                        };
                        if (settleMs > 0L) {
                            mainHandler_.postDelayed(bootLaunchRunnable_, settleMs);
                        } else {
                            bootLaunchRunnable_.run();
                        }
                    } else {
                        bootLaunchRunnable_ = this;
                        mainHandler_.postDelayed(this, COLD_BOOT_POLL_INTERVAL_MS);
                    }
                }
            };
            bootLaunchRunnable_ = poll;
            mainHandler_.postDelayed(poll, COLD_BOOT_POLL_INTERVAL_MS);
        });
    }

    private void cancelStartupFocusVerification() {
        if (startupFocusVerifyRunnable_ != null) {
            mainHandler_.removeCallbacks(startupFocusVerifyRunnable_);
            startupFocusVerifyRunnable_ = null;
        }
        if (startupFocusSecondVerifyRunnable_ != null) {
            mainHandler_.removeCallbacks(startupFocusSecondVerifyRunnable_);
            startupFocusSecondVerifyRunnable_ = null;
        }
    }

    private void scheduleStartupFocusVerification() {
        mainHandler_.post(() -> {
            cancelStartupFocusVerification();
            startupFocusVerifyRunnable_ = () -> {
                startupFocusVerifyRunnable_ = null;
                verifyStartupFocusOnce();
            };
            startupFocusSecondVerifyRunnable_ = () -> {
                startupFocusSecondVerifyRunnable_ = null;
                verifyStartupFocusOnce();
            };
            mainHandler_.postDelayed(startupFocusVerifyRunnable_, 1500L);
            mainHandler_.postDelayed(startupFocusSecondVerifyRunnable_, 3500L);
        });
    }

    private void verifyStartupFocusOnce() {
        if (!isPreinstall() || modeMgrManager_ == null || !isSessionActive_) {
            return;
        }
        if (!isRunning_ && !PlayerActivity.isActive()) {
            return;
        }
        if (isOnNativeAudioSource_ || isVoiceOrTalkSuppressionActive()) {
            return;
        }

        int targetIdx = settings_.advanced.modeMgrAudioVideoIdx();
        int onAudio = -1;
        int onVideo = -1;
        try {
            onAudio = modeMgrManager_.getModeMgrOnAudioAddr();
            onVideo = modeMgrManager_.getModeMgrOnVideoAddr();
        } catch (Exception ignored) {}

        // Never interrupt reverse camera (92) or active phone call (87/109/198)
        if (onVideo == 92 || onVideo == 198 || onAudio == 87 || onAudio == 109) {
            return;
        }

        if (onAudio == targetIdx && onVideo == targetIdx) {
            if (currentIdx_ != targetIdx || currentModeState_ == 0) {
                if (Log.isInfo()) {
                    Log.i(TAG, "verifyStartupFocus: ModeMgr on " + targetIdx + "/" + targetIdx
                            + " without local confirmation -> confirming CompDisp & heartbeat");
                }
                hasAudioFocus_ = true;
                currentIdx_ = targetIdx;
                currentModeState_ = ModeMgrMode.NOTIFY_BOTH;
                try {
                    modeMgrManager_.sendModeMgrOnCnf(targetIdx, ModeMgrMode.CONFIRM_BOTH);
                    modeMgrManager_.sendModeMgrCompDisp(targetIdx, 1);
                } catch (Exception ignored) {}
                startHeartbeat();
            }
            ensureAudioUnmuted();
            setImidSafeZero();
            return;
        }

        if (!isHeadUnitBootReady()) {
            if (Log.isInfo()) {
                Log.i(TAG, "verifyStartupFocus: head unit still completing boot resume; will retry");
            }
            return;
        }

        if (Log.isInfo()) {
            Log.i(TAG, "verifyStartupFocus: focus not yet on " + targetIdx
                    + " (onAudio=" + onAudio + ", onVideo=" + onVideo
                    + ", currentIdx=" + currentIdx_ + ") -> re-asserting 197");
        }

        if (modeMgrServiceAudioVideoCallBack_ == null || modeMgrServiceVideoCallBack_ == null) {
            registerModeMgrCallback();
        }
        if (onAudio == MODEMGR_ADDR_VOICETAG || onVideo == MODEMGR_ADDR_VOICETAG) {
            releaseStuckVoiceTagAndReclaimAA(ModeMgrMode.CONFIRM_BOTH);
            return;
        }

        currentIdx_ = 255;
        currentModeState_ = 0;
        hasAudioFocus_ = true;
        requestFocus(targetIdx, ModeMgrMode.REQUEST_BOTH);
        ensureAudioUnmuted();
        setImidSafeZero();
    }

    public void releaseAudioFocus(){
        // Never request video-only channel 133 (VoiceTag) when the AA session is shutting down:
        // doing so after endAudioBinding() leaves ModeMgr wedged on 133 with blank I-MID & muted audio.
        if (!isSessionActive_) {
            hasAudioFocus_ = false;
            return;
        }
        // If AUTH_TYPE <> preinstall the app has already audio focus
        if (isPreinstall() && modeMgrManager_ != null && hasAudioFocus_) {
            releaseFocus(settings_.advanced.modeMgrAudioVideoIdx(), ModeMgrMode.REQUEST_AUDIO);
            requestFocus(settings_.advanced.modeMgrVideoIdx(), ModeMgrMode.REQUEST_VIDEO);

            hasAudioFocus_ = false;

            unregisterSteeringMenuCallback();
            unregisterModeMgrSWCallbacks();
            notifySteeringMenuDispMode(0);

            setImidSafeZero();
        }
    }

    private void requestFocus(int idx, int mode){
        if (Log.isDebug()) Log.d(TAG, "requestFocus -> app with auth " + authType());
        if (Log.isDebug()) Log.d(TAG, "requestFocus modeMgr hasAudioFocus= " + hasAudioFocus_);
        if (Log.isDebug()) Log.d(TAG, "requestFocus modeMgr idx= " + idx + ", mode= " + mode);

        // If AUTH_TYPE <> preinstall the app has already audio focus
        if (isPreinstall()) {

            if (idx == currentIdx_ && mode == currentModeState_){
                if (Log.isWarn()) Log.w(TAG, "idx == currentIdx && mode == currentModeState -> do nothing");
                return;
            }

            int ret;

            int sound_param = mode & ModeMgrMode.NOTIFY_AUDIO;
            int image_param = mode & ModeMgrMode.NOTIFY_VIDEO;
            if (Log.isDebug()) Log.d(TAG, "requestFocus sound_param= " + sound_param + ", image_param= " + image_param);

            // Always use sendModeMgrOnReqForceVideo: sendModeMgrOnReq leaves video on previous
            // address (e.g. 214/96) and triggers ModeMdl retry-timer failures on Honda Connect.
            if (Log.isInfo()) Log.i(TAG, "requestFocus sendModeMgrOnReqForceVideo idx=" + idx + ", mode=" + mode);
            ret = modeMgrManager_.sendModeMgrOnReqForceVideo(idx, mode);
            if (Log.isDebug()) Log.d(TAG, "requestFocus result= " + ret);

            // Only wait synchronously when invoked from a background thread.
            // Never block the main UI thread with waitForCond to prevent ANRs and Binder stalls.
            if (Looper.myLooper() != Looper.getMainLooper()) {
                if (Log.isDebug()) Log.d(TAG, "requestFocus -> wait for cond");
                waitCondOn_ = new CountDownLatch(1);
                waitForCond(1000, waitCondOn_);
                waitCondOn_ = null;
            }
        }
    }

    private void releaseFocus(int idx, int mode){
        if (Log.isDebug()) Log.d(TAG, "releaseFocus -> app with auth " + pControl_.authType);
        if (Log.isDebug()) Log.d(TAG, "releaseFocus modeMgr audio hasAudioFocus= " + hasAudioFocus_);

        // If AUTH_TYPE <> preinstall the app has already audio focus
        if (isPreinstall()) {
            int ret;

            if (Log.isDebug()) Log.d(TAG, "releaseFocus sendModeMgrOffReq idx= " + idx + ", state = " + mode);
            ret = modeMgrManager_.sendModeMgrOffReq(idx, mode);
            if (Log.isDebug()) Log.d(TAG, "releaseFocus sendModeMgrOffReq ret= " + ret);

            // Only wait synchronously when invoked from a background thread.
            // Never block the main UI thread with waitForCond.
            if (Looper.myLooper() != Looper.getMainLooper()) {
                if (Log.isDebug()) Log.d(TAG, "releaseFocus -> wait for cond");
                waitCondOff_ = new CountDownLatch(1);
                waitForCond(1000, waitCondOff_);
                waitCondOff_ = null;
            }
        }
    }

    public void increaseVolume(){
        if (Log.isDebug()) Log.d(TAG, "increaseVolume");
        modeMgrManager_.reqModeMgrSteeringVolCmd(true);
    }

    public void decreaseVolume(){
        if (Log.isDebug()) Log.d(TAG, "decreaseVolume");
        modeMgrManager_.reqModeMgrSteeringVolCmd(false);
    }

    public void triggerAudioSourceChange(){
        if (Log.isDebug()) Log.d(TAG, "triggerAudioSourceChange -> startAudioLauncher");
        if (steeringMenuServiceIface_ != null) {
            try {
                steeringMenuServiceIface_.startAudioLauncher();
            } catch (Exception e) {
                Log.w(TAG, "Error invoking startAudioLauncher", e);
            }
        } else {
            if (Log.isWarn()) Log.w(TAG, "triggerAudioSourceChange: steeringMenuServiceIface_ is null");
        }
    }

    // Used in onCreate
    public void initialize(){
        if (Log.isDebug()) Log.d(TAG, "initialize -> app with auth " + authType());

        bindToWheelService();

        if (isPreinstall()) {
            registerModeMgrCallback();
            registerStateMgrCallback();
            setImidSafeZero();
        }
    }

    // Used in onResume
    public void initAudioBinding(){
        if (Log.isDebug()) Log.d(TAG, "initAudioBinding -> app with auth " + authType());
        cancelPendingBootLaunch();
        isSessionActive_ = true;
        isRunning_ = true;
        restoreAfterVoiceTag_ = false;
        lastInitAudioBindingMs_ = SystemClock.elapsedRealtime();

        // if app has THIRD_PARTY auth will have exclusive audio focus, only bind wheel service
        if (isPreinstall()){
            if (Log.isDebug()) Log.d(TAG, "initAudioBinding -> app auth = preinstall -> register ModeMgr and SW callback");

            if (modeMgrServiceAudioVideoCallBack_ == null || modeMgrServiceVideoCallBack_ == null) {
                registerModeMgrCallback();
            }
            if (stateMgrServiceCallBack_ == null) {
                registerStateMgrCallback();
            }

            int targetAudioAddr = settings_.advanced.modeMgrAudioVideoIdx();

            // Check if car is already on BOTH target audio AND target video address (197/197)
            boolean alreadyOnAudio = false;
            boolean alreadyOnVideo = false;
            if (stateMgrManager_ != null) {
                try {
                    StateMgrInfo state = stateMgrManager_.getAllState();
                    if (state != null) {
                        alreadyOnAudio = (state.audioAddress == targetAudioAddr);
                        alreadyOnVideo = (state.videoAddress == targetAudioAddr);
                    }
                } catch (Exception ignored) {}
            }
            if ((!alreadyOnAudio || !alreadyOnVideo) && modeMgrManager_ != null) {
                try {
                    if (!alreadyOnAudio) {
                        alreadyOnAudio = (modeMgrManager_.getModeMgrOnAudioAddr() == targetAudioAddr);
                    }
                    if (!alreadyOnVideo) {
                        alreadyOnVideo = (modeMgrManager_.getModeMgrOnVideoAddr() == targetAudioAddr);
                    }
                } catch (Exception ignored) {}
            }

            isOnNativeAudioSource_ = false;

            if (alreadyOnAudio && alreadyOnVideo && modeMgrManager_ != null) {
                if (Log.isInfo()) Log.i(TAG, "initAudioBinding: already on " + targetAudioAddr + "/" + targetAudioAddr + ", confirming directly");
                hasAudioFocus_ = true;
                currentIdx_ = targetAudioAddr;
                currentModeState_ = ModeMgrMode.NOTIFY_BOTH;
                try {
                    modeMgrManager_.sendModeMgrOnCnf(targetAudioAddr, ModeMgrMode.CONFIRM_BOTH);
                    modeMgrManager_.sendModeMgrCompDisp(targetAudioAddr, 1);
                } catch (Exception e) {
                    Log.w(TAG, "Error sending confirmation to ModeMgr", e);
                }
                startHeartbeat();
            } else {
                // Force both audio and video to 197 cleanly (non-blocking on main thread)
                if (Log.isInfo()) Log.i(TAG, "initAudioBinding: requesting " + targetAudioAddr + " (alreadyOnAudio=" + alreadyOnAudio + ", alreadyOnVideo=" + alreadyOnVideo + ")");
                hasAudioFocus_ = true;
                requestFocus(targetAudioAddr, ModeMgrMode.REQUEST_BOTH);
            }

            ensureAudioUnmuted();

            if (statusBarExManager_ != null) {
                try {
                    statusBarExManager_.audioSourceStartUp(StatusBarExConst.SOURCE_NAME_BLUETOOTH);
                    StatusBarExManagerData data = new StatusBarExManagerData();
                    if (targetAudioAddr == 197) {
                        data.mSourceName = StatusBarExConst.SOURCE_NAME_BLUETOOTH;
                    } else {
                        data.mSourceName = StatusBarExConst.SOURCE_NAME_3RD_PARTY_AUTH;
                    }
                    statusBarExManager_.requestInterruptDraw(0, data);
                } catch (Exception e) {
                    Log.w(TAG, "Error updating statusBarExManager", e);
                }
            }

            bindToWheelService();
            if (isRunning_ || it.smg.hu.ui.PlayerActivity.isActive()) {
                registerSteeringMenuCallback();
                registerModeMgrSWCallbacks();
                notifySteeringMenuDispMode(1);
            }

            setImidSafeZero();
            scheduleStartupFocusVerification();
        } else {
            // THIRD_PARTY
            if (Log.isDebug()) Log.d(TAG, "initAudioBinding -> using authType not PREINSTALL -> register SW callback and notify");
            registerSteeringMenuCallback();
            notifySteeringMenuDispMode(1);
        }
    }

    // Used in onPause (app in background)
    public void sendToBackground(){
        if (Log.isDebug()) Log.d(TAG, "sendToBackground -> app with auth " + authType() + " unregister SW callback");
        isRunning_ = false;
        lastBackgroundTimeMs_ = SystemClock.elapsedRealtime();
        mainHandler_.post(this::cancelStartupFocusVerification);
        unregisterSteeringMenuCallback();
        unregisterModeMgrSWCallbacks();
        notifySteeringMenuDispMode(0);
    }

    public void endAudioBinding(){
        if (Log.isDebug()) Log.d(TAG, "endAudioBinding -> app with auth " + authType());

        boolean hadAudioFocus = hasAudioFocus_;
        isSessionActive_ = false;
        isRunning_ = false;
        hasAudioFocus_ = false;
        voiceSessionActive_ = false;
        speechAudioActive_ = false;
        restoreAfterVoiceTag_ = false;
        restoreActivity_ = false;
        mainHandler_.post(() -> {
            cancelStartupFocusVerification();
            if (audioSourceSwitchRunnable_ != null) {
                mainHandler_.removeCallbacks(audioSourceSwitchRunnable_);
                audioSourceSwitchRunnable_ = null;
            }
            if (voiceSessionCleanupRunnable_ != null) {
                mainHandler_.removeCallbacks(voiceSessionCleanupRunnable_);
                voiceSessionCleanupRunnable_ = null;
            }
            if (deferredMicReleaseRunnable_ != null) {
                mainHandler_.removeCallbacks(deferredMicReleaseRunnable_);
                deferredMicReleaseRunnable_ = null;
            }
        });

        stopMicSession();

        if (isPreinstall()){
            if (Log.isDebug()) Log.d(TAG, "endAudioBinding -> auth PREINSTALL -> release audio and unregister modemgr callback");

            stopHeartbeat();

            if (currentIdx_ != 255) {
                releaseFocus(currentIdx_, currentModeState_ != 0 ? currentModeState_ : ModeMgrMode.CONFIRM_BOTH);
                currentIdx_ = 255;
                currentModeState_ = 0;
            } else if (hadAudioFocus) {
                releaseFocus(settings_.advanced.modeMgrAudioVideoIdx(), ModeMgrMode.REQUEST_BOTH);
            }

            if (hadAudioFocus){
                notifySteeringMenuDispMode(0);
            }

            unregisterModeMgrCallback();
            unregisterStateMgrCallback();
            setImidSafeZero();
        }

        unregisterSteeringMenuCallback();
        unregisterModeMgrSWCallbacks();
        unbindToWheelService();
    }

    private void notifySteeringMenuDispMode(int mode){
        if (Log.isDebug()) Log.d(TAG, "notifySteeringMenuDispMode -> boundToSteeringMenuService= " + boundToSteeringMenuService_);
        if (boundToSteeringMenuService_ && steeringMenuServiceIface_ != null) {
            try {
                int idx = settings_.advanced.steeringWheelIdx();
                if (idx > 0) {
                    if (Log.isDebug()) Log.d(TAG, "notifySteeringMenuDispMode " + mode + " addr " + idx);
                    steeringMenuServiceIface_.notifySteeringMenuDispMode(idx, mode);
                }
            } catch (RemoteException e) {
                Log.e(TAG, "Error registering", e);
            } catch (RuntimeException e) {
                Log.e(TAG, "Unexpected error notifySteeringMenuDispMode", e);
            }
        }
    }

    private void registerSteeringMenuCallback(){
        if (Log.isDebug()) Log.d(TAG, "registerSteeringMenuCallback -> boundToSteeringMenuService= " + boundToSteeringMenuService_ + ", steeringMenuServiceCallback= " + (steeringMenuServiceCallback_ == null ? "null" : "not null"));
        try {
            if (boundToSteeringMenuService_ && steeringMenuServiceCallback_ == null) {
                int idx = settings_.advanced.steeringWheelIdx();
                if (Log.isDebug()) Log.d(TAG, "registerCallbackEx swaddr " + idx);
                steeringMenuServiceCallback_ = new SteeringMenuServiceCallback();
                steeringMenuServiceIface_.registerCallbackEx(steeringMenuServiceCallback_, idx);
            }
        } catch (RemoteException e) {
            Log.e(TAG, "Error registerCallbackEx", e);
            steeringMenuServiceCallback_ = null;
        } catch (RuntimeException e) {
            Log.e(TAG, "Unexpected error registerCallbackEx", e);
            steeringMenuServiceCallback_ = null;
        }
    }

    private void registerModeMgrSWCallbacks(){
        if (Log.isDebug()) Log.d(TAG, "registerModeMgrSWCallbacks modeMgrServiceSWSmartPhoneCallBack= " + (modeMgrServiceSWSmartPhoneCallBack_ == null ? "null" : "not null"));
        if (modeMgrServiceSWSmartPhoneCallBack_ == null){
            modeMgrServiceSWSmartPhoneCallBack_ = new ModeMgrServiceSWSmartPhoneCallBack();
            int ret = modeMgrManager_.registerModeMgrSWSmartPhoneCallback(settings_.advanced.modeMgrAudioVideoIdx(), modeMgrServiceSWSmartPhoneCallBack_);
            if (Log.isDebug()) Log.d(TAG, "registerModeMgrSWSmartPhoneCallback ret= " + ret);
        }

        if (Log.isDebug()) Log.d(TAG, "registerModeMgrSWCallbacks modeMgrServiceSWKeyEventCallBack= " + (modeMgrServiceSWKeyEventCallBack_ == null ? "null" : "not null"));
        if (modeMgrServiceSWKeyEventCallBack_ == null){
            modeMgrServiceSWKeyEventCallBack_ = new ModeMgrServiceSWKeyEventCallBack();
            int ret = modeMgrManager_.registerModeMgrSWKeyEventCallback(settings_.advanced.modeMgrAudioVideoIdx(), modeMgrServiceSWKeyEventCallBack_);
            if (Log.isDebug()) Log.d(TAG, "registerModeMgrSWKeyEventCallback ret= " + ret);
        }

        if (Log.isDebug()) Log.d(TAG, "registerModeMgrInspectionCallback modeMgrInspectionCallBack= " + (modeMgrInspectionCallBack_ == null ? "null" : "not null"));
        if (modeMgrInspectionCallBack_ == null){
            modeMgrInspectionCallBack_ = new ModeMgrInspectionCallBack();
            int ret = modeMgrManager_.registerModeMgrInspectionCallback(modeMgrInspectionCallBack_);
            if (Log.isDebug()) Log.d(TAG, "registerModeMgrInspectionCallback ret= " + ret);
        }
    }

    private void unregisterModeMgrSWCallbacks(){
        if (Log.isDebug()) Log.d(TAG, "unregisterModeMgrSWCallbacks modeMgrServiceSWSmartPhoneCallBack= " + (modeMgrServiceSWSmartPhoneCallBack_ == null ? "null" : "not null"));
        if (modeMgrServiceSWSmartPhoneCallBack_ != null){
            int ret = modeMgrManager_.unregisterModeMgrSWSmartPhoneCallback(settings_.advanced.modeMgrAudioVideoIdx());
            if (Log.isDebug()) Log.d(TAG, "unregisterModeMgrSWSmartPhoneCallback ret= " + ret);
            modeMgrServiceSWSmartPhoneCallBack_ = null;
        }

        if (Log.isDebug()) Log.d(TAG, "unregisterModeMgrSWCallbacks modeMgrServiceSWKeyEventCallBack= " + (modeMgrServiceSWKeyEventCallBack_ == null ? "null" : "not null"));
        if (modeMgrServiceSWKeyEventCallBack_ != null){
            int ret = modeMgrManager_.unregisterModeMgrSWKeyEventCallback(settings_.advanced.modeMgrAudioVideoIdx());
            if (Log.isDebug()) Log.d(TAG, "unregisterModeMgrSWKeyEventCallback ret= " + ret);
            modeMgrServiceSWKeyEventCallBack_ = null;
        }

        if (Log.isDebug()) Log.d(TAG, "unregisterModeMgrInspectionCallback modeMgrInspectionCallBack= " + (modeMgrInspectionCallBack_ == null ? "null" : "not null"));
        if (modeMgrInspectionCallBack_ != null){
            int ret = modeMgrManager_.unregisterModeMgrInspectionCallback();
            if (Log.isDebug()) Log.d(TAG, "unregisterModeMgrInspectionCallback ret= " + ret);
            modeMgrInspectionCallBack_ = null;
        }
    }

    private void unregisterSteeringMenuCallback(){
        if (Log.isDebug()) Log.d(TAG, "unregisterSteeringMenuCallback -> boundToSteeringMenuService= " + boundToSteeringMenuService_ + ", steeringMenuServiceCallback= " + (steeringMenuServiceCallback_ == null ? "null" : "not null"));
        try {
            if (boundToSteeringMenuService_ && steeringMenuServiceCallback_ != null) {
                int idx = settings_.advanced.steeringWheelIdx();
                if (Log.isDebug()) Log.d(TAG, "unregisterCallbackEx swaddr " + idx);
                steeringMenuServiceIface_.unregisterCallbackEx(steeringMenuServiceCallback_, idx);
                steeringMenuServiceCallback_ = null;
            }
        } catch (RemoteException e) {
            Log.e(TAG, "Error unregisterCallbackEx", e);
            steeringMenuServiceCallback_ = null;
        } catch (RuntimeException e) {
            Log.e(TAG, "Unexpected error unregisterCallbackEx", e);
            steeringMenuServiceCallback_ = null;
        }
    }

    private boolean isTalkWindowActive() {
        long t = lastTalkKeyTimeMs_;
        return t > 0L && (SystemClock.elapsedRealtime() - t) < TALK_SUPPRESSION_WINDOW_MS;
    }

    public boolean isVoiceOrTalkSuppressionActive() {
        return voiceSessionActive_ || micVrStarted_ || speechAudioActive_
                || restoreAfterVoiceTag_ || isTalkWindowActive();
    }

    private boolean isVoiceFocusProtected() {
        return voiceSessionActive_ || micVrStarted_ || speechAudioActive_ || isTalkWindowActive();
    }

    public void onTalkKeyPressed() {
        long now = SystemClock.elapsedRealtime();
        if (lastTalkKeyTimeMs_ > 0L && (now - lastTalkKeyTimeMs_) < 300L) {
            return;
        }
        lastTalkKeyTimeMs_ = now;

        if (!voiceSessionActive_) {
            wasOnNativeAudioBeforeVoice_ = isOnNativeAudioSource_;
        }
        voiceSessionActive_ = true;
        final boolean shouldRestore = isSessionActive_ && (isRunning_ || PlayerActivity.isActive());
        if (shouldRestore) {
            restoreAfterVoiceTag_ = true;
        }

        if (Log.isInfo()) {
            Log.i(TAG, "onTalkKeyPressed: wasOnNative=" + wasOnNativeAudioBeforeVoice_
                    + ", shouldRestore=" + shouldRestore
                    + ", hasAudioFocus=" + hasAudioFocus_);
        }

        mainHandler_.post(() -> {
            if (audioSourceSwitchRunnable_ != null) {
                mainHandler_.removeCallbacks(audioSourceSwitchRunnable_);
                audioSourceSwitchRunnable_ = null;
            }
            if (deferredMicReleaseRunnable_ != null) {
                mainHandler_.removeCallbacks(deferredMicReleaseRunnable_);
                deferredMicReleaseRunnable_ = null;
            }
            scheduleVoiceSessionTimeout(VOICE_SESSION_TIMEOUT_MS);

            if (shouldRestore) {
                // Cancel native Honda VoiceTag if ModeMgrService launched it on TALK press
                long[] cancelDelays = {80L, 300L};
                for (long delay : cancelDelays) {
                    mainHandler_.postDelayed(() -> {
                        if (isSessionActive_ && isVoiceOrTalkSuppressionActive()) {
                            sendHondaVoiceCancelBroadcast();
                        }
                    }, delay);
                }

                // Bring PlayerActivity back to front quickly: VoiceTagMainActivity.onPause()
                // calls applicationFinish(), aborting native VoiceTag BEFORE it requests channel 133.
                long[] restoreDelays = {100L, 300L, 700L, 1400L};
                for (long delay : restoreDelays) {
                    mainHandler_.postDelayed(() -> {
                        if (!isSessionActive_ || !restoreAfterVoiceTag_) {
                            return;
                        }
                        if (!PlayerActivity.isActive()) {
                            if (Log.isInfo()) Log.i(TAG, "Restoring PlayerActivity over native VoiceTag");
                            restorePlayerActivity();
                        }
                        reclaimAAFocusOnMainThread();
                    }, delay);
                }
            }
        });
    }

    private void sendHondaVoiceCancelBroadcast() {
        try {
            Intent cancelIntent = new Intent(ACTION_HONDA_STRG_KEY_EVENT);
            cancelIntent.putExtra(EXTRA_HONDA_STRG_KEY_EVENT, EXTRA_HONDA_STRG_KEY_VOICE_CANCEL);
            context_.sendBroadcast(cancelIntent);
        } catch (Throwable t) {
            if (Log.isDebug()) Log.d(TAG, "sendHondaVoiceCancelBroadcast ignored: " + t.getMessage());
        }
    }

    public void onSpeechAudioStart() {
        final boolean inVoiceSession = voiceSessionActive_ || micVrStarted_
                || hasAudioFocusForMic_ || isTalkWindowActive();
        speechAudioActive_ = true;
        lastSpeechAudioStartMs_ = SystemClock.elapsedRealtime();
        if (inVoiceSession) {
            voiceSessionActive_ = true;
        }
        if (Log.isInfo()) {
            Log.i(TAG, "onSpeechAudioStart: inVoiceSession=" + inVoiceSession
                    + ", hasAudioFocus=" + hasAudioFocus_
                    + ", hasAudioFocusForMic=" + hasAudioFocusForMic_
                    + ", wasOnNative=" + wasOnNativeAudioBeforeVoice_);
        }

        mainHandler_.post(() -> {
            ensureSpeechAudioUnmuted();
            if (!inVoiceSession) {
                // Passive navigation guidance over FM/AM/CD: let ADA_INTERRUPT_NAVI mix natively
                return;
            }

            if (deferredMicReleaseRunnable_ != null) {
                mainHandler_.removeCallbacks(deferredMicReleaseRunnable_);
                deferredMicReleaseRunnable_ = null;
            }
            if (voiceSessionCleanupRunnable_ != null) {
                mainHandler_.removeCallbacks(voiceSessionCleanupRunnable_);
                voiceSessionCleanupRunnable_ = null;
            }
            if (audioSourceSwitchRunnable_ != null) {
                mainHandler_.removeCallbacks(audioSourceSwitchRunnable_);
                audioSourceSwitchRunnable_ = null;
            }

            reclaimAAFocusOnMainThread();
            ensureAudioUnmuted();
            ensureSpeechAudioUnmuted();
        });
    }

    public void onSpeechAudioStop() {
        speechAudioActive_ = false;
        long speechDurationMs = lastSpeechAudioStartMs_ > 0L
                ? (SystemClock.elapsedRealtime() - lastSpeechAudioStartMs_)
                : 0L;
        // Gemini / Google Assistant plays a short confirmation chime (< 1.5s) before thinking
        // for ~2-3s and speaking the full reply. Keep protection longer after short chimes.
        boolean shortChime = speechDurationMs < 1500L;
        if (Log.isInfo()) {
            Log.i(TAG, "onSpeechAudioStop: durationMs=" + speechDurationMs
                    + ", shortChime=" + shortChime
                    + ", micVrStarted=" + micVrStarted_
                    + ", hasAudioFocusForMic=" + hasAudioFocusForMic_
                    + ", voiceSessionActive=" + voiceSessionActive_
                    + ", restoreAfterVoiceTag=" + restoreAfterVoiceTag_);
        }

        if (isPreinstall() && hasAudioFocusForMic_ && !micVrStarted_) {
            scheduleDeferredMicRelease(shortChime ? 4500L : 800L);
        } else if (voiceSessionActive_ || restoreAfterVoiceTag_) {
            scheduleVoiceSessionTimeout(shortChime ? 5000L : 1500L);
            if (restoreAfterVoiceTag_ && isSessionActive_ && !PlayerActivity.isActive()) {
                restorePlayerActivity();
            }
        }
    }

    private void restorePlayerActivity() {
        mainHandler_.post(() -> {
            if (!isSessionActive_ || PlayerActivity.isActive()) {
                return;
            }
            try {
                Intent i = new Intent(context_, PlayerActivity.class);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                        | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                        | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                context_.startActivity(i);
            } catch (Throwable t) {
                Log.w(TAG, "Error restoring PlayerActivity", t);
            }
        });
    }

    private void releaseStuckVoiceTagAndReclaimAA(final int modeStateToRelease) {
        mainHandler_.post(() -> {
            if (!isPreinstall() || modeMgrManager_ == null || !isSessionActive_) {
                return;
            }
            long now = SystemClock.elapsedRealtime();
            if (lastVoiceTagReleaseTimeMs_ > 0L && (now - lastVoiceTagReleaseTimeMs_) < 300L) {
                return;
            }
            lastVoiceTagReleaseTimeMs_ = now;

            int offMode = (modeStateToRelease > 0) ? modeStateToRelease : ModeMgrMode.CONFIRM_BOTH;
            if (Log.isInfo()) {
                Log.i(TAG, "releaseStuckVoiceTagAndReclaimAA: releasing channel 133 (mode=" + offMode + ") to unblock 197");
            }

            if (currentIdx_ == MODEMGR_ADDR_VOICETAG) {
                stopHeartbeat();
                currentIdx_ = 255;
                currentModeState_ = 0;
            }
            hasAudioFocus_ = false;

            try {
                int ret = modeMgrManager_.sendModeMgrOffReq(MODEMGR_ADDR_VOICETAG, offMode);
                if (Log.isInfo()) Log.i(TAG, "releaseStuckVoiceTagAndReclaimAA: sendModeMgrOffReq(133, " + offMode + ") ret=" + ret);
            } catch (Exception e) {
                Log.w(TAG, "Error releasing channel 133", e);
            }

            // Reclaim 197 right after ModeMgr processes the 133 OFF request
            mainHandler_.postDelayed(() -> {
                if (!isSessionActive_) {
                    return;
                }
                if (!PlayerActivity.isActive()) {
                    restorePlayerActivity();
                }
                lastReclaimTimeMs_ = 0L;
                reclaimAAFocusOnMainThread();
            }, 180L);
        });
    }

    private void reclaimAAFocusOnMainThread() {
        mainHandler_.post(() -> {
            if (!isPreinstall() || modeMgrManager_ == null || !isSessionActive_) {
                return;
            }
            int targetIdx = settings_.advanced.modeMgrAudioVideoIdx();
            int onAudio = -1;
            int onVideo = -1;
            try {
                onAudio = modeMgrManager_.getModeMgrOnAudioAddr();
                onVideo = modeMgrManager_.getModeMgrOnVideoAddr();
            } catch (Exception ignored) {}

            if (hasAudioFocus_ && onAudio == targetIdx && onVideo == targetIdx) {
                ensureAudioUnmuted();
                ensureSpeechAudioUnmuted();
                return;
            }

            // ModeMgr rejects 197 (reason=3) whenever high-priority channel 133 (VoiceTag) is held.
            // Release 133 first before requesting 197.
            if (onAudio == MODEMGR_ADDR_VOICETAG || onVideo == MODEMGR_ADDR_VOICETAG) {
                releaseStuckVoiceTagAndReclaimAA(ModeMgrMode.CONFIRM_BOTH);
                return;
            }

            long now = SystemClock.elapsedRealtime();
            if (lastReclaimTimeMs_ > 0L && (now - lastReclaimTimeMs_) < 400L) {
                return;
            }
            lastReclaimTimeMs_ = now;

            if (Log.isInfo()) {
                Log.i(TAG, "reclaimAAFocusOnMainThread: reclaiming " + targetIdx
                        + " (onAudio=" + onAudio + ", onVideo=" + onVideo + ", hasAudioFocus=" + hasAudioFocus_ + ")");
            }
            isOnNativeAudioSource_ = false;
            hasAudioFocus_ = true;
            requestFocus(targetIdx, ModeMgrMode.REQUEST_BOTH);
            ensureAudioUnmuted();
            ensureSpeechAudioUnmuted();
            if (settings_.advanced.hondaImidEnabled()) {
                try {
                    modeMgrManager_.setImidConnectStatus(0);
                } catch (Exception ignored) {}
            }
        });
    }

    private void scheduleDeferredMicRelease(final long delayMs) {
        mainHandler_.post(() -> {
            if (deferredMicReleaseRunnable_ != null) {
                mainHandler_.removeCallbacks(deferredMicReleaseRunnable_);
                deferredMicReleaseRunnable_ = null;
            }
            deferredMicReleaseRunnable_ = () -> {
                deferredMicReleaseRunnable_ = null;
                if (isPreinstall() && hasAudioFocusForMic_ && !micVrStarted_ && !speechAudioActive_) {
                    if (Log.isInfo()) Log.i(TAG, "Deferred mic release: returning audio to native source");
                    hasAudioFocusForMic_ = false;
                    voiceSessionActive_ = false;
                    restoreAfterVoiceTag_ = false;
                    lastTalkKeyTimeMs_ = 0L;
                    releaseFocus(settings_.advanced.modeMgrAudioVideoIdx(), ModeMgrMode.REQUEST_AUDIO);
                    requestFocus(settings_.advanced.modeMgrVideoIdx(), ModeMgrMode.REQUEST_VIDEO);
                }
            };
            mainHandler_.postDelayed(deferredMicReleaseRunnable_, delayMs);
        });
    }

    private void scheduleVoiceSessionTimeout(final long delayMs) {
        mainHandler_.post(() -> {
            if (voiceSessionCleanupRunnable_ != null) {
                mainHandler_.removeCallbacks(voiceSessionCleanupRunnable_);
                voiceSessionCleanupRunnable_ = null;
            }
            voiceSessionCleanupRunnable_ = () -> {
                voiceSessionCleanupRunnable_ = null;
                if (!micVrStarted_ && !speechAudioActive_) {
                    if (Log.isInfo()) Log.i(TAG, "Voice session cleanup: clearing protection flags");
                    voiceSessionActive_ = false;
                    if (restoreAfterVoiceTag_ && isSessionActive_ && !PlayerActivity.isActive()) {
                        restorePlayerActivity();
                    }
                    restoreAfterVoiceTag_ = false;
                }
            };
            mainHandler_.postDelayed(voiceSessionCleanupRunnable_, delayMs);
        });
    }

    public void startMicSession() {
        if (Log.isInfo()) {
            Log.i(TAG, "startMicSession -> hasAudioFocus=" + hasAudioFocus_
                    + ", isOnNative=" + isOnNativeAudioSource_
                    + ", voiceSessionActive=" + voiceSessionActive_);
        }
        if (!settings_.advanced.hondaMicVrEnabled()){
            if (Log.isDebug()) Log.d(TAG, "mic disabled");
            return;
        }

        if (micVrStarted_) {
            if (Log.isWarn()) Log.w(TAG, "mic session already started");
            return;
        }

        if (!voiceSessionActive_) {
            wasOnNativeAudioBeforeVoice_ = isOnNativeAudioSource_;
        }
        voiceSessionActive_ = true;

        mainHandler_.post(() -> {
            if (audioSourceSwitchRunnable_ != null) {
                mainHandler_.removeCallbacks(audioSourceSwitchRunnable_);
                audioSourceSwitchRunnable_ = null;
            }
            if (deferredMicReleaseRunnable_ != null) {
                mainHandler_.removeCallbacks(deferredMicReleaseRunnable_);
                deferredMicReleaseRunnable_ = null;
            }
            scheduleVoiceSessionTimeout(VOICE_SESSION_TIMEOUT_MS);
        });

        int targetIdx = settings_.advanced.modeMgrAudioVideoIdx();
        boolean needFocus = !hasAudioFocus_;
        if (!needFocus && modeMgrManager_ != null) {
            try {
                int onAudio = modeMgrManager_.getModeMgrOnAudioAddr();
                if (onAudio > 0 && onAudio != targetIdx) {
                    needFocus = true;
                }
            } catch (Exception ignored) {}
        }

        int ret = -1;
        if (settings_.advanced.useBtMicVr()) {
            if (bluetoothVR_ != null) {
                if (isPreinstall()) {
                    if (needFocus) {
                        if (Log.isInfo()) Log.i(TAG, "startMicSession (BT) -> requesting focus on " + targetIdx + " (wasOnNative=" + wasOnNativeAudioBeforeVoice_ + ")");
                        requestFocus(targetIdx, ModeMgrMode.REQUEST_BOTH);
                        hasAudioFocus_ = true;
                    }
                    if (wasOnNativeAudioBeforeVoice_) {
                        hasAudioFocusForMic_ = true;
                    }
                    ensureAudioUnmuted();
                    ensureSpeechAudioUnmuted();
                }

                if (Log.isDebug()) Log.d(TAG, "bluetoothVR -> getVoiceControlRights");
                ret = bluetoothVR_.getVoiceControlRights(bluetoothVrListener_);
                if (Log.isDebug()) Log.d(TAG, "bluetoothVR -> getVoiceControlRights ret = " + ret);
                if (ret == 0){
                    btVoiceControlRights_ = true;
                } else {
                    if (Log.isWarn()) Log.w(TAG, "btVoiceControlRights= false");
                    btVoiceControlRights_ = false;
                    if (Log.isDebug()) {
                        Log.d(TAG, "Error in get Voice Control Rights");
                        printToast("Error in get Voice Control Rights");
                    }
                    return;
                }

                if (Log.isDebug()) Log.d(TAG, "requestVoiceRecognitionActivation START");
                ret = bluetoothVR_.requestVoiceRecognitionActivation(BluetoothVrListener.REQUEST_VBRA_START); // invia AT+BVRA=1
                if (Log.isDebug()) Log.d(TAG, "requestVoiceRecognitionActivation START ret=" + ret);
                if (ret == 0){
                    micVrStarted_ = true;
                } else {
                    if (Log.isWarn()) Log.w(TAG, "micVrStarted= false");
                    micVrStarted_ = false;
                    if (Log.isDebug()) {
                        Log.d(TAG, "Error in activating VR");
                        printToast("Error in activating VR");
                    }
                    return;
                }

                if (ret == 0) {
                    micVrStarted_ = true;
                }
            } else {
                if (Log.isWarn()) Log.w(TAG, "bluetoothVR_ null");
                micVrStarted_ = false;
            }
        } else {
            try {
                if (isPreinstall()) {
                    if (needFocus) {
                        if (Log.isInfo()) Log.i(TAG, "startMicSession -> requesting focus on " + targetIdx + " (wasOnNative=" + wasOnNativeAudioBeforeVoice_ + ")");
                        requestFocus(targetIdx, ModeMgrMode.REQUEST_BOTH);
                        hasAudioFocus_ = true;
                    }
                    if (wasOnNativeAudioBeforeVoice_) {
                        hasAudioFocusForMic_ = true;
                    }
                    ensureAudioUnmuted();
                    ensureSpeechAudioUnmuted();
                }

                ret = EcNcServiceNative.startVR(true, true);
                if (Log.isDebug()) {
                    Log.d(TAG, "ecNcServiceIface_ startVR ret= " + ret);
                    printToast("ecNcServiceIface_ startVR ret= " + ret);
                }

                if (ret == 0) {
                    micVrStarted_ = true;
                }
            } catch (Exception e) {
                Log.e(TAG, "startVR exception", e);
                micVrStarted_ = false;
            }
        }

    }

    public void stopMicSession() {
        if (Log.isInfo()) {
            Log.i(TAG, "stopMicSession -> micVrStarted=" + micVrStarted_
                    + ", hasAudioFocus=" + hasAudioFocus_
                    + ", hasAudioFocusForMic=" + hasAudioFocusForMic_
                    + ", isSessionActive=" + isSessionActive_);
        }
        if (!settings_.advanced.hondaMicVrEnabled()){
            if (Log.isDebug()) Log.d(TAG, "mic disabled");
            return;
        }

        int ret = -1;
        if (settings_.advanced.useBtMicVr()) {
            if (bluetoothVR_ != null) {
                if (Log.isDebug()) Log.d(TAG, "stopMicSession micVrStarted_= " + micVrStarted_ + " btVoiceControlRights_= " + btVoiceControlRights_);
                if (micVrStarted_) {
                    if (Log.isDebug()) Log.d(TAG, "stopMicSession -> requestVoiceRecognitionActivation STOP");
                    ret = bluetoothVR_.requestVoiceRecognitionActivation(BluetoothVrListener.REQUEST_VBRA_STOP); // invia AT+BVRA=1
                    if (Log.isDebug()) Log.d(TAG, "stopMicSession -> requestVoiceRecognitionActivation STOP ret=" + ret);
                    micVrStarted_ = false;
                }

                if (btVoiceControlRights_) {
                    if (Log.isDebug()) Log.d(TAG, "stopMicSession -> releaseVoiceControlRights");
                    ret = bluetoothVR_.releaseVoiceControlRights(bluetoothVrListener_);
                    if (Log.isDebug()) Log.d(TAG, "stopMicSession -> releaseVoiceControlRights ret = " + ret);
                    btVoiceControlRights_ = false;
                }
            } else {
                if (Log.isWarn()) Log.w(TAG, "stopMicSession bluetoothVR_ null");
            }
        } else {
            if (micVrStarted_) {
                try {
                    ret = EcNcServiceNative.endVr(true);
                    if (Log.isDebug()) {
                        Log.d(TAG, "ecNcServiceIface_ endVr ret= " + ret);
                        printToast("ecNcServiceIface_ endVr ret= " + ret);
                    }

                    ret = EcNcServiceNative.driverClose();
                    if (Log.isDebug()) {
                        Log.d(TAG, "ecNcServiceIface_ driverClose ret= " + ret);
                        printToast("ecNcServiceIface_ driverClose ret= " + ret);
                    }

                } catch (Exception e) {
                    Log.e(TAG, "stopVR exception", e);
                }
            }
            micVrStarted_ = false;
        }

        if (isPreinstall() && hasAudioFocusForMic_) {
            if (!isSessionActive_) {
                if (Log.isInfo()) Log.i(TAG, "stopMicSession -> session ending, releasing mic audio focus immediately");
                hasAudioFocusForMic_ = false;
                lastTalkKeyTimeMs_ = 0L;
                releaseFocus(settings_.advanced.modeMgrAudioVideoIdx(), ModeMgrMode.REQUEST_AUDIO);
            } else {
                // Defer releasing 197 back to native source so the assistant's SpeechAudio reply
                // can play uninterrupted on 197 (onSpeechAudioStart cancels this timer, and
                // onSpeechAudioStop releases back to native source after the reply finishes).
                if (Log.isInfo()) Log.i(TAG, "stopMicSession -> deferring return to native audio for assistant reply");
                scheduleDeferredMicRelease(4000L);
            }
        } else if (voiceSessionActive_) {
            // User was already on AA (197): keep 197 active for assistant reply and media resume.
            scheduleVoiceSessionTimeout(8000L);
        }
    }

    private void bindToWheelService(){
        if (!boundToSteeringMenuService_) {
            if (Log.isDebug()) Log.d(TAG, "Request binding to service " + ISteeringMenuService.class.getName());
            Intent intent = new Intent(ISteeringMenuService.class.getName());
            context_.bindService(intent, steeringMenuServiceConnection_, Context.BIND_AUTO_CREATE);
        }
    }

    private void unbindToWheelService(){
        if (boundToSteeringMenuService_) {
            if (Log.isDebug()) Log.d(TAG, "Request unbinding to service " + ISteeringMenuService.class.getName());
            context_.unbindService(steeringMenuServiceConnection_);

            boundToSteeringMenuService_ = false;
            steeringMenuServiceIface_ = null;
        }
    }

    private void unregisterModeMgrCallback() {
        if (Log.isDebug()) Log.d(TAG, "unregisterModeMgrCallback");

        if (modeMgrManager_ != null) {
            int idx = settings_.advanced.modeMgrAudioVideoIdx();
            if (Log.isDebug()) Log.d(TAG, "unregisterModeMgrCallback idx " + idx);
            int ret = modeMgrManager_.unregisterModeMgrCallback(idx);
            if (Log.isDebug()) Log.d(TAG, "unregisterModeMgrCallback ret " + ret);
            modeMgrServiceAudioVideoCallBack_ = null;

            idx = settings_.advanced.modeMgrVideoIdx();
            if (Log.isDebug()) Log.d(TAG, "unregisterModeMgrCallback idx " + idx);
            ret = modeMgrManager_.unregisterModeMgrCallback(idx);
            if (Log.isDebug()) Log.d(TAG, "unregisterModeMgrCallback ret " + ret);
            modeMgrServiceVideoCallBack_ = null;
        }
    }

    private void registerModeMgrCallback(){
        if (Log.isDebug()) Log.d(TAG, "registerModeMgrCallback");
        if (modeMgrManager_ != null) {
            int idx = settings_.advanced.modeMgrAudioVideoIdx();
            if (modeMgrServiceAudioVideoCallBack_ == null) {
                try {
                    // Clear any stale BinderProxy left in ModeMgrService by a killed/previous process
                    modeMgrManager_.unregisterModeMgrCallback(idx);
                } catch (Exception ignored) {}
                if (Log.isDebug()) Log.d(TAG, "registerModeMgrCallback idx " + idx);
                modeMgrServiceAudioVideoCallBack_ = new ModeMgrServiceVideoAudioCallBack();
                int ret = modeMgrManager_.registerModeMgrCallback(idx, modeMgrServiceAudioVideoCallBack_);
                if (Log.isDebug()) Log.d(TAG, "registerModeMgrCallback ret " + ret);
            }

            idx = settings_.advanced.modeMgrVideoIdx();
            if (modeMgrServiceVideoCallBack_ == null) {
                try {
                    modeMgrManager_.unregisterModeMgrCallback(idx);
                } catch (Exception ignored) {}
                if (Log.isDebug()) Log.d(TAG, "registerModeMgrCallback idx " + idx);
                modeMgrServiceVideoCallBack_ = new ModeMgrServiceVideoCallBack();
                int ret = modeMgrManager_.registerModeMgrCallback(idx, modeMgrServiceVideoCallBack_);
                if (Log.isDebug()) Log.d(TAG, "registerModeMgrCallback ret " + ret);
            }
        } else {
            Log.w(TAG, "modeMgrManager_ null -> do nothing");
        }
    }

    private boolean isPreinstall() {
        return pControl_ != null && pControl_.authType == Constants.AUTH_TYPE_PREINSTALL;
    }

    private String authType() {
        return pControl_ == null ? "unavailable" : String.valueOf(pControl_.authType);
    }
  
    private void registerStateMgrCallback() {
        if (Log.isDebug()) Log.d(TAG, "registerStateMgrCallback");
        if (stateMgrManager_ != null){
            StateMgrChangeInfo changeInfo = createStateMgrChangeInfo();
            stateMgrServiceCallBack_ = new StateMgrServiceCallBack();
            int ret = stateMgrManager_.registCallBack(stateMgrServiceCallBack_, changeInfo);
            if (Log.isDebug()) Log.d(TAG, "registerStateMgrCallback ret " + ret);

            try {
                StateMgrInfo initialInfo = stateMgrManager_.getAllState();
                if (initialInfo != null && initialInfo.audioAddress > 0) {
                    int targetIdx = settings_.advanced.modeMgrAudioVideoIdx();
                    if (Log.isDebug()) Log.d(TAG, "registerStateMgrCallback initial audioAddress: " + initialInfo.audioAddress + ", videoAddress: " + initialInfo.videoAddress);
                    if (initialInfo.audioAddress == targetIdx && initialInfo.videoAddress == targetIdx) {
                        hasAudioFocus_ = true;
                        isOnNativeAudioSource_ = false;
                        currentIdx_ = targetIdx;
                        currentModeState_ = ModeMgrMode.NOTIFY_BOTH;
                        if (modeMgrManager_ != null) {
                            try {
                                modeMgrManager_.sendModeMgrOnCnf(currentIdx_, ModeMgrMode.CONFIRM_BOTH);
                                modeMgrManager_.sendModeMgrCompDisp(currentIdx_, 1);
                            } catch (Exception ignored) {}
                        }
                        startHeartbeat();
                    } else if (initialInfo.audioAddress != targetIdx
                            && initialInfo.audioAddress != MODEMGR_ADDR_VOICETAG
                            && initialInfo.audioAddress != MODEMGR_ADDR_SIRI
                            && initialInfo.audioAddress != 255) {
                        isOnNativeAudioSource_ = true;
                    }
                }
            } catch (Exception ignored) {}
        } else {
            Log.w(TAG, "stateMgrManager_ null -> do nothing");
        }
    }

    private void unregisterStateMgrCallback() {
        if (Log.isDebug()) Log.d(TAG, "registerStateMgrCallback");
        if (stateMgrManager_ != null){
            if (Log.isDebug()) Log.d(TAG, "stateMgrManager_ unRegistCallBack");
            int ret = stateMgrManager_.unRegistCallBack(stateMgrServiceCallBack_);
            if (Log.isDebug()) Log.d(TAG, "unRegistCallBack ret " + ret);
            stateMgrServiceCallBack_ = null;
        } else {
            Log.w(TAG, "stateMgrManager_ null -> do nothing");
        }
    }

    private StateMgrChangeInfo createStateMgrChangeInfo(){
        StateMgrChangeInfo changeInfo = new StateMgrChangeInfo();
        changeInfo.audioAddressC = true;
        changeInfo.dayNightStateC = true;
        changeInfo.rdsInterruptC = false;
        changeInfo.rdsAlarmInterruptC = false;
        changeInfo.videoAddressC = true;
        changeInfo.functionInfoC = false;
        changeInfo.openingScreenC = false;
        changeInfo.disclaimerC = false;
        changeInfo.languageC = false;
        changeInfo.antitheftC = false;
        changeInfo.inlineDiagC = false;
        changeInfo.volumePanelC = false;
        changeInfo.brightnessBarC = false;
        changeInfo.sourceFlowC = false;
        changeInfo.steeringMenuC = false;
        changeInfo.steeringPopUpC = false;
        changeInfo.audioLauncherC = false;
        changeInfo.iMidC = false;
        changeInfo.hftPopupC = false;
        changeInfo.screenOffC = true;
        changeInfo.usbPopupC = false;
        changeInfo.parkingSensorC = false;
        changeInfo.highTemperatureDetectionC = false;
        changeInfo.usbOvercurrentC = false;
        changeInfo.keyOffTimerAdvanceC = false;
        changeInfo.keyOffTimerExpirationC = false;
        changeInfo.lastVideoAddressC = true;
        changeInfo.videoResumeCompletedC = false;
        changeInfo.lastAudioAddressC = false;
        changeInfo.audioResumeCompletedC = false;
        changeInfo.hftStateC = false;
        changeInfo.steeringDispKeyC = false;
        changeInfo.headerInterruptC = false;

        return changeInfo;
    }

    private boolean waitForCond(int timeout, CountDownLatch waitCond){
        boolean res = false;
        try {
//            waitCond = new CountDownLatch(1);
            res = waitCond.await(timeout, TimeUnit.MILLISECONDS);
            if (!res) {
                if (Log.isWarn()) Log.w(TAG, "timeout in waiting condition");
            } else {
                if (Log.isDebug()) Log.d(TAG, "received conf/notify condition");
            }
        } catch (InterruptedException e) {
            Log.e(TAG, "error in wait condition", e);
        }

//        waitCond = null;

        return res;
    }

    private void heartbeat(){
        if (Log.isDebug()) Log.d(TAG, "heartbeat currentModeState_= " + currentModeState_ + " currentIdx_= " + currentIdx_);
        if (modeMgrManager_ != null && currentModeState_ != 0) {
            int idx = currentIdx_;

            int sound_param = currentModeState_ & ModeMgrMode.NOTIFY_AUDIO;
            int image_param = currentModeState_ & ModeMgrMode.NOTIFY_VIDEO;
            if (Log.isDebug()) Log.d(TAG, "heartbeat sound_param= " + sound_param + " image_param= " + image_param);

            int notifyMode;
            if (sound_param != 0 && image_param != 0){
                notifyMode = ModeMgrMode.NOTIFY_BOTH;
            } else if (sound_param == 0 && image_param != 0){
                notifyMode = ModeMgrMode.NOTIFY_VIDEO;
            } else if (sound_param != 0){
                notifyMode = ModeMgrMode.NOTIFY_AUDIO;
            } else {
                if (Log.isWarn()) Log.w(TAG, "mode unknown");
                return;
            }

            if (Log.isDebug()) Log.d(TAG, "heartbeat notifyModeMgrStatus idx= " + idx + ", state = " + notifyMode);

            int ret = modeMgrManager_.notifyModeMgrStatus(idx, notifyMode);
            if (Log.isDebug()) Log.d(TAG, "heartbeat notifyModeMgrStatus ret = " + ret);
        }
    }

    private void startHeartbeat() {
        if (Log.isDebug()) Log.d(TAG, "startHeartbeat currentModeState_ " + currentModeState_);

        if (currentModeState_ == 0) {
            if (Log.isDebug()) Log.d(TAG, "startHeartbeat currentState 0 -> stop heartbeat");
            stopHeartbeat();
            return;
        }

        heartbeat();

        if (heartbeatExecutor_ != null){
            if (Log.isDebug()) Log.d(TAG, "startHeartbeat heartbeat already running -> do nothing");
            return;
        }

        heartbeatExecutor_ = Executors.newSingleThreadScheduledExecutor();

        heartbeatFuture_ = heartbeatExecutor_.scheduleWithFixedDelay(this::heartbeat, HEARTBEAT_INTERVAL_MS, HEARTBEAT_INTERVAL_MS, TimeUnit.MILLISECONDS);
    }

    private void stopHeartbeat() {
        if (Log.isDebug()) Log.d(TAG, "stopHeartbeat currentModeState_ " + currentModeState_);

        if (heartbeatFuture_ != null) {
            if (Log.isDebug()) Log.d(TAG, "stopHeartbeat cancel future");
            heartbeatFuture_.cancel(false);
            heartbeatFuture_ = null;
        }
        if (heartbeatExecutor_ != null) {
            if (Log.isDebug()) Log.d(TAG, "stopHeartbeat shutdown executor");
            heartbeatExecutor_.shutdownNow();
            heartbeatExecutor_ = null;
        }
    }

    private void dumpStateMgr(StateMgrInfo info){
        if (Log.isDebug()) {
            if (info != null) {
                if (info.updateState != null) {
                    if (info.updateState.antitheftC) Log.d(TAG, "StateMgrChangeInfo updateState.antitheftC " + info.updateState.antitheftC);
                    if (info.updateState.audioAddressC) Log.d(TAG, "StateMgrChangeInfo updateState.audioAddressC " + info.updateState.audioAddressC);
                    if (info.updateState.audioLauncherC) Log.d(TAG, "StateMgrChangeInfo updateState.audioLauncherC " + info.updateState.audioLauncherC);
                    if (info.updateState.audioResumeCompletedC) Log.d(TAG, "StateMgrChangeInfo updateState.audioResumeCompletedC " + info.updateState.audioResumeCompletedC);
                    if (info.updateState.brightnessBarC) Log.d(TAG, "StateMgrChangeInfo updateState.brightnessBarC " + info.updateState.brightnessBarC);
                    if (info.updateState.dayNightStateC) Log.d(TAG, "StateMgrChangeInfo updateState.dayNightStateC " + info.updateState.dayNightStateC);
                    if (info.updateState.disclaimerC) Log.d(TAG, "StateMgrChangeInfo updateState.disclaimerC " + info.updateState.disclaimerC);
                    if (info.updateState.functionInfoC) Log.d(TAG, "StateMgrChangeInfo updateState.functionInfoC " + info.updateState.functionInfoC);
                    if (info.updateState.headerInterruptC) Log.d(TAG, "StateMgrChangeInfo updateState.headerInterruptC " + info.updateState.headerInterruptC);
                    if (info.updateState.hftPopupC) Log.d(TAG, "StateMgrChangeInfo updateState.hftPopupC " + info.updateState.hftPopupC);
                    if (info.updateState.hftStateC) Log.d(TAG, "StateMgrChangeInfo updateState.hftStateC " + info.updateState.hftStateC);
                    if (info.updateState.highTemperatureDetectionC) Log.d(TAG, "StateMgrChangeInfo updateState.highTemperatureDetectionC " + info.updateState.highTemperatureDetectionC);
                    if (info.updateState.iMidC) Log.d(TAG, "StateMgrChangeInfo updateState.iMidC " + info.updateState.iMidC);
                    if (info.updateState.inlineDiagC) Log.d(TAG, "StateMgrChangeInfo updateState.inlineDiagC " + info.updateState.inlineDiagC);
                    if (info.updateState.keyOffTimerAdvanceC) Log.d(TAG, "StateMgrChangeInfo updateState.keyOffTimerAdvanceC " + info.updateState.keyOffTimerAdvanceC);
                    if (info.updateState.keyOffTimerExpirationC) Log.d(TAG, "StateMgrChangeInfo updateState.keyOffTimerExpirationC " + info.updateState.keyOffTimerExpirationC);
                    if (info.updateState.languageC) Log.d(TAG, "StateMgrChangeInfo updateState.languageC " + info.updateState.languageC);
                    if (info.updateState.lastAudioAddressC) Log.d(TAG, "StateMgrChangeInfo updateState.lastAudioAddressC " + info.updateState.lastAudioAddressC);
                    if (info.updateState.lastVideoAddressC) Log.d(TAG, "StateMgrChangeInfo updateState.lastVideoAddressC " + info.updateState.lastVideoAddressC);
                    if (info.updateState.lcdAdjustStateC) Log.d(TAG, "StateMgrChangeInfo updateState.lcdAdjustStateC " + info.updateState.lcdAdjustStateC);
                    if (info.updateState.openingScreenC) Log.d(TAG, "StateMgrChangeInfo updateState.openingScreenC " + info.updateState.openingScreenC);
                    if (info.updateState.parkingSensorC) Log.d(TAG, "StateMgrChangeInfo updateState.parkingSensorC " + info.updateState.parkingSensorC);
                    if (info.updateState.rdsAlarmInterruptC) Log.d(TAG, "StateMgrChangeInfo updateState.rdsAlarmInterruptC " + info.updateState.rdsAlarmInterruptC);
                    if (info.updateState.rdsInterruptC) Log.d(TAG, "StateMgrChangeInfo updateState.rdsInterruptC " + info.updateState.rdsInterruptC);
                    if (info.updateState.screenOffC) Log.d(TAG, "StateMgrChangeInfo updateState.screenOffC " + info.updateState.screenOffC);
                    if (info.updateState.siriStateC) Log.d(TAG, "StateMgrChangeInfo updateState.siriStateC " + info.updateState.siriStateC);
                    if (info.updateState.sourceFlowC) Log.d(TAG, "StateMgrChangeInfo updateState.sourceFlowC " + info.updateState.sourceFlowC);
                    if (info.updateState.steeringDispKeyC) Log.d(TAG, "StateMgrChangeInfo updateState.steeringDispKeyC " + info.updateState.steeringDispKeyC);
                    if (info.updateState.steeringMenuC) Log.d(TAG, "StateMgrChangeInfo updateState.steeringMenuC " + info.updateState.steeringMenuC);
                    if (info.updateState.steeringPopUpC) Log.d(TAG, "StateMgrChangeInfo updateState.steeringPopUpC " + info.updateState.steeringPopUpC);
                    if (info.updateState.usbOvercurrentC) Log.d(TAG, "StateMgrChangeInfo updateState.usbOvercurrentC " + info.updateState.usbOvercurrentC);
                    if (info.updateState.usbPopupC) Log.d(TAG, "StateMgrChangeInfo updateState.usbPopupC " + info.updateState.usbPopupC);
                    if (info.updateState.videoAddressC) Log.d(TAG, "StateMgrChangeInfo updateState.videoAddressC " + info.updateState.videoAddressC);
                    if (info.updateState.videoResumeCompletedC) Log.d(TAG, "StateMgrChangeInfo updateState.videoResumeCompletedC " + info.updateState.videoResumeCompletedC);
                    if (info.updateState.voiceTagStateC) Log.d(TAG, "StateMgrChangeInfo updateState.voiceTagStateC " + info.updateState.voiceTagStateC);
                    if (info.updateState.volumePanelC) Log.d(TAG, "StateMgrChangeInfo updateState.volumePanelC " + info.updateState.volumePanelC);
                }
                Log.d(TAG, "StateMgrInfo info.antitheft " + info.antitheft);
                Log.d(TAG, "StateMgrInfo info.audioAddress " + info.audioAddress);
                Log.d(TAG, "StateMgrInfo info.audioLauncher " + info.audioLauncher);
                Log.d(TAG, "StateMgrInfo info.functionInfo " + info.functionInfo);
                Log.d(TAG, "StateMgrInfo info.brightnessBar " + info.brightnessBar);
                Log.d(TAG, "StateMgrInfo info.audioResumeCompleted " + info.audioResumeCompleted);
                Log.d(TAG, "StateMgrInfo info.dayNightState " + info.dayNightState);
                Log.d(TAG, "StateMgrInfo info.disclaimer " + info.disclaimer);
                Log.d(TAG, "StateMgrInfo info.headerInterrupt " + info.headerInterrupt);
                Log.d(TAG, "StateMgrInfo info.hftPopup " + info.hftPopup);
                Log.d(TAG, "StateMgrInfo info.hftState " + info.hftState);
                Log.d(TAG, "StateMgrInfo info.highTemperatureDetection " + info.highTemperatureDetection);
                Log.d(TAG, "StateMgrInfo info.iMid " + info.iMid);
                Log.d(TAG, "StateMgrInfo info.inlineDiag " + info.inlineDiag);
                Log.d(TAG, "StateMgrInfo info.keyOffTimerAdvance " + info.keyOffTimerAdvance);
                Log.d(TAG, "StateMgrInfo info.keyOffTimerExpiration " + info.keyOffTimerExpiration);
                Log.d(TAG, "StateMgrInfo info.language " + info.language);
                Log.d(TAG, "StateMgrInfo info.lastAudioAddress " + info.lastAudioAddress);
                Log.d(TAG, "StateMgrInfo info.lastVideoAddress " + info.lastVideoAddress);
                Log.d(TAG, "StateMgrInfo info.lcdAdjustState " + info.lcdAdjustState);
                Log.d(TAG, "StateMgrInfo info.openingScreen " + info.openingScreen);
                Log.d(TAG, "StateMgrInfo info.parkingSensor " + info.parkingSensor);
                Log.d(TAG, "StateMgrInfo info.rdsAlarmInterrupt " + info.rdsAlarmInterrupt);
                Log.d(TAG, "StateMgrInfo info.rdsInterrupt " + info.rdsInterrupt);
                Log.d(TAG, "StateMgrInfo info.screenOff " + info.screenOff);
                Log.d(TAG, "StateMgrInfo info.siriState " + info.siriState);
                Log.d(TAG, "StateMgrInfo info.sourceFlow " + info.sourceFlow);
                Log.d(TAG, "StateMgrInfo info.steeringDispKey " + info.steeringDispKey);
                Log.d(TAG, "StateMgrInfo info.steeringMenu " + info.steeringMenu);
                Log.d(TAG, "StateMgrInfo info.steeringPopUp " + info.steeringPopUp);
                Log.d(TAG, "StateMgrInfo info.usbOvercurrent " + info.usbOvercurrent);
                Log.d(TAG, "StateMgrInfo info.usbPopup " + info.usbPopup);
                Log.d(TAG, "StateMgrInfo info.videoAddress " + info.videoAddress);
                Log.d(TAG, "StateMgrInfo info.videoResumeCompleted " + info.videoResumeCompleted);
                Log.d(TAG, "StateMgrInfo info.voiceTagState " + info.voiceTagState);
                Log.d(TAG, "StateMgrInfo info.volumePanel " + info.volumePanel);
            }
        }
    }

    public boolean isNight(){
        StateMgrInfo currentState = stateMgrManager_.getAllState();
        if (currentState != null) {
            return currentState.dayNightState == StateMgrServiceConst.STATE_NIGHT;
        }

        return false;
    }

    public void setDayNightListener(ISensor.Listener dayNightListener){
        dayNightListener_ = dayNightListener;
    }

    private void printToast(String message){
        mainHandler_.post(() -> {
            Toast.makeText(context_, message, Toast.LENGTH_SHORT).show();
        });
    }

    private class ModeMgrServiceSWKeyEventCallBack extends IModeMgrServiceSWKeyEventCallBack.Stub {

        private static final String TAG = "HondaConnectManager-ModeMgrServiceSWKeyEventCallBack";

        @Override
        public void rcvStrgKeyEvent(int i, int i1) throws RemoteException {
            if (Log.isDebug()) Log.d(TAG, "rcvStrgKeyEvent  " + i + "/" + i1);
            Instrumentation instrumentation = new Instrumentation();
            instrumentation.sendKeyDownUpSync(i);
        }
    };

    private class ModeMgrInspectionCallBack extends IModeMgrInspectionCallBack.Stub {

        private static final String TAG = "HondaConnectManager-ModeMgrInspectionCallBack";

        @Override
        public void rcvKeyInspecCmd(int i, int i1) throws RemoteException {
            if (Log.isDebug()) Log.d(TAG, "rcvKeyInspecCmd  " + i + "/" + i1);
            Instrumentation instrumentation = new Instrumentation();
            instrumentation.sendKeyDownUpSync(i);
        }
    }

    private class ModeMgrServiceSWSmartPhoneCallBack extends IModeMgrServiceSWSmartPhoneCallBack.Stub {
        private static final String TAG = "HondaConnectManager-ModeMgrServiceSWSmartPhoneCallBack";

        @Override
        public void rcvStrgKeyCmd(int i) throws RemoteException {
            if (Log.isDebug()) Log.d(TAG, "rcvStrgKeyCmd  " + i);
            Instrumentation instrumentation = new Instrumentation();
            instrumentation.sendKeyDownUpSync(i);
        }
    };

    private class SteeringMenuServiceCallback extends ISteeringMenuServiceCallback.Stub {
        private static final String TAG = "HondaConnectManager-SteeringMenuServiceCallback";

        public void onShowView() {
            if (Log.isDebug()) Log.d(TAG, "onShowView isRunning_ " + isRunning_);
            if (isRunning_) {
                notifySteeringMenuDispMode(1);
            }
        }

        public boolean onFinishView(boolean flg, boolean anime) {
            if (Log.isDebug()) Log.d(TAG, "onFinishView");
            return true;
        }

        public boolean onSteeringSWDown(int keytype) {
            if (Log.isDebug()) Log.d(TAG, "onSteeringSWDown " + keytype);

            int talkKeyCode = settings_.keymap.key(KeymapFragment.KeyMap.TALK.keyName() + "_code");
            if (talkKeyCode == 0) {
                talkKeyCode = KeymapFragment.KeyMap.TALK.defaultValue();
            }

            if (keytype == talkKeyCode && PlayerActivity.isActive() && InputDevice.isReady()) {
                int talkAction = settings_.keymap.key(KeymapFragment.KeyMap.TALK.keyName());
                if (talkAction == 0) {
                    talkAction = Settings.Keymap.KEYMAP_BTN_TALK_DEFAULT_VALUE;
                }
                if (Log.isInfo()) Log.i(TAG, "onSteeringSWDown TALK (" + keytype + ") -> direct dispatch action=" + talkAction);
                if (talkAction == Settings.Keymap.KEYMAP_BTN_TALK_DEFAULT_VALUE) {
                    onTalkKeyPressed();
                }
                if (InputDevice.sendButtonPress(talkAction)) {
                    return true;
                }
            }

            Instrumentation instrumentation = new Instrumentation();
            instrumentation.sendKeyDownUpSync(keytype);

            return true;
        }
    };

    private class StateMgrServiceCallBack extends IStateMgrServiceCallBack.Stub {
        private static final String TAG = "HondaConnectManager-StateMgrServiceCallBack";

        public void onChangeState(StateMgrInfo info) {
            if (Log.isDebug()) Log.d(TAG, "onChangeState");

            StateMgrChangeInfo changed = info.updateState;
            if (changed == null) return;

            dumpStateMgr(info);

            if (changed.videoAddressC){
                if (Log.isDebug()) Log.d(TAG, "videoAddress=" + info.videoAddress);
                if (Log.isDebug()) Log.d(TAG, "lastVideoAddress=" + info.lastVideoAddress);

                int targetIdx = settings_.advanced.modeMgrAudioVideoIdx();
                boolean recentlyForeground = isRunning_ || PlayerActivity.isActive()
                        || (lastBackgroundTimeMs_ > 0L && (SystemClock.elapsedRealtime() - lastBackgroundTimeMs_) < 2000L);

                if (info.videoAddress == 92 && isSessionActive_ && recentlyForeground) {
                    if (Log.isDebug()) {
                        Log.d(TAG, "activating rear camera -> restore activity after");
                        printToast("videoAddress " + info.videoAddress + " -> activating rear camera");
                    }

                    restoreActivity_ = true;

                } else if (info.videoAddress == 120 && isSessionActive_ && restoreActivity_) { // check info.videoResumeCompleted ?
                    if (Log.isDebug()) {
                        Log.d(TAG, "coming from reverse camera -> restore activity");
                        printToast( "videoAddress " + info.videoAddress + " -> restore activity");
                    }

                    mainHandler_.postDelayed(() -> {
                        if (Log.isDebug()) {
                            Toast.makeText(context_, "restoring PlayerActivity", Toast.LENGTH_SHORT).show();
                        }

                        restorePlayerActivity();
                    }, 500);

                    restoreActivity_ = false;

                } else if (info.videoAddress == 198 && isSessionActive_ && recentlyForeground){
                    mainHandler_.postDelayed(() -> {
                        if (Log.isDebug()) {
                            Toast.makeText(context_, "restoring PlayerActivity", Toast.LENGTH_SHORT).show();
                        }

                        restorePlayerActivity();
                    }, 500);

                } else if (info.videoAddress == MODEMGR_ADDR_VOICETAG
                        && isSessionActive_ && (restoreAfterVoiceTag_ || isVoiceFocusProtected())) {
                    if (Log.isInfo()) Log.i(TAG, "videoAddress=133 (VoiceTag) during AA voice session -> reclaiming screen/focus");
                    mainHandler_.postDelayed(() -> {
                        if (isSessionActive_ && (restoreAfterVoiceTag_ || isVoiceFocusProtected())) {
                            restorePlayerActivity();
                            reclaimAAFocusOnMainThread();
                        }
                    }, 150);

                } else if (info.lastVideoAddress == MODEMGR_ADDR_VOICETAG
                        && info.videoAddress != targetIdx
                        && isSessionActive_ && (restoreAfterVoiceTag_ || isVoiceFocusProtected())) {
                    if (Log.isInfo()) Log.i(TAG, "Leaving VoiceTag (133) to videoAddress=" + info.videoAddress + " -> restoring PlayerActivity");
                    mainHandler_.postDelayed(() -> {
                        if (isSessionActive_ && (restoreAfterVoiceTag_ || isVoiceFocusProtected())) {
                            restorePlayerActivity();
                            reclaimAAFocusOnMainThread();
                        }
                    }, 100);
                }
            }

            if (changed.dayNightStateC) {
                boolean isNight = info.dayNightState == StateMgrServiceConst.STATE_NIGHT;
                if (Log.isDebug()) Log.d(TAG, "DayNight state changed, isNight: " + isNight);
                if (dayNightListener_ != null){
                    dayNightListener_.onDayNightUpdate(isNight);
                }
            }

            if (changed.audioAddressC) {
                if (Log.isDebug()) Log.d(TAG, "audioAddress changed to " + info.audioAddress);
                handleAudioAddressChanged(info.audioAddress);
            }
        }
    };

    private void handleAudioAddressChanged(int audioAddress) {
        if (audioAddress <= 0) {
            return;
        }
        int targetIdx = settings_.advanced.modeMgrAudioVideoIdx();
        if (Log.isInfo()) {
            Log.i(TAG, "handleAudioAddressChanged: addr=" + audioAddress
                    + ", hasAudioFocus=" + hasAudioFocus_
                    + ", voiceProtected=" + isVoiceFocusProtected()
                    + ", wasOnNative=" + wasOnNativeAudioBeforeVoice_);
        }

        mainHandler_.post(() -> {
            if (audioSourceSwitchRunnable_ != null) {
                mainHandler_.removeCallbacks(audioSourceSwitchRunnable_);
                audioSourceSwitchRunnable_ = null;
            }
        });

        if (audioAddress == targetIdx) { // 197 (Bluetooth / Smartphone)
            isOnNativeAudioSource_ = false;
            hasAudioFocus_ = true;
            currentIdx_ = targetIdx;
            currentModeState_ = ModeMgrMode.NOTIFY_BOTH;

            if (isRunning_ || PlayerActivity.isActive()) {
                registerSteeringMenuCallback();
                registerModeMgrSWCallbacks();
                notifySteeringMenuDispMode(1);
            }

            startHeartbeat();
            ensureAudioUnmuted();
            if (isVoiceFocusProtected()) {
                ensureSpeechAudioUnmuted();
            }

            if (settings_.advanced.hondaImidEnabled() && modeMgrManager_ != null) {
                try {
                    if (Log.isDebug()) Log.d(TAG, "audioAddress 197 (Bluetooth) -> setImidConnectStatus 0");
                    modeMgrManager_.setImidConnectStatus(0);
                } catch (Exception e) {
                    Log.w(TAG, "Error setting i-MID connect status to 0", e);
                }
            }

            if (restoreAfterVoiceTag_ && isSessionActive_ && !PlayerActivity.isActive()) {
                restorePlayerActivity();
            }

            // If media was playing before switching away to native source (or pressing power off), resume playback
            // (Skip auto-play during an active voice assistant session.)
            if (wasMediaPlayingBeforeSourceSwitch_ && !isVoiceFocusProtected()) {
                wasMediaPlayingBeforeSourceSwitch_ = false;
                if (Log.isDebug()) Log.d(TAG, "Audio returned to Bluetooth (197), was playing before switch -> resume playback in 800ms");
                mainHandler_.postDelayed(() -> {
                    if (isVoiceFocusProtected()) {
                        return;
                    }
                    try {
                        InputDevice.sendMediaPlay();
                    } catch (Exception e) {
                        Log.w(TAG, "Error resuming playback on audio return", e);
                    }
                }, 800);
            }
        } else if (audioAddress == MODEMGR_ADDR_VOICETAG || audioAddress == MODEMGR_ADDR_SIRI) {
            // 133 = Honda native VoiceTag, 136 = Siri.
            // NEVER treat these as a native radio/CD switch, NEVER send MediaPause,
            // and NEVER overwrite currentIdx_/notifyModeMgrStatus(133) while VoiceTag is active.
            if (Log.isInfo()) Log.i(TAG, "audioAddress=" + audioAddress + " (VoiceTag/Siri) detected; skipping native-source switch");
            if (isSessionActive_ && isVoiceFocusProtected()) {
                mainHandler_.postDelayed(() -> {
                    if (!isSessionActive_ || !isVoiceFocusProtected()) {
                        return;
                    }
                    if (!PlayerActivity.isActive()) {
                        restorePlayerActivity();
                    }
                    reclaimAAFocusOnMainThread();
                }, 150);
            }
        } else {
            // Audio was switched away from smartphone (e.g. 96=FM, 98=AM, 199=USB, 216=CD/HDMI, 255=Audio Off)
            if (isSessionActive_ && isVoiceFocusProtected() && audioAddress != 255) {
                // ModeMgr fell back to previous native source (e.g. FM 96) while AA voice/assistant is active.
                // Reclaim 197 asynchronously on mainHandler (never blocking Binder thread) and keep AA on screen.
                if (Log.isInfo()) Log.i(TAG, "Ignoring native audio fallback (" + audioAddress + ") during active voice session -> reclaiming " + targetIdx);
                mainHandler_.postDelayed(() -> {
                    if (!isSessionActive_ || !isVoiceFocusProtected()) {
                        return;
                    }
                    reclaimAAFocusOnMainThread();
                    if (restoreAfterVoiceTag_ && !PlayerActivity.isActive()) {
                        restorePlayerActivity();
                    }
                }, 100);
                return;
            }

            // Ignore transient Audio Off (255) right after initAudioBinding(): when the car boots
            // with audio off or while Bluetooth HFP/A2DP is still linking, StateMgr briefly reports
            // 255 before ModeMgr finishes switching to 197. Surrendering here wedges ODA into 133.
            long sinceInitMs = lastInitAudioBindingMs_ > 0L
                    ? (SystemClock.elapsedRealtime() - lastInitAudioBindingMs_)
                    : Long.MAX_VALUE;
            if (audioAddress == 255 && isSessionActive_
                    && (isRunning_ || PlayerActivity.isActive())
                    && sinceInitMs < STARTUP_AUDIO_OFF_GUARD_MS) {
                if (Log.isInfo()) {
                    Log.i(TAG, "Ignoring startup Audio Off (255) transient (" + sinceInitMs
                            + "ms since initAudioBinding); waiting for 197 grant");
                }
                return;
            }

            // Use a 1.8s debounce when addr == 255 to filter Bluetooth HFP/RFCOMM transients,
            // while keeping explicit native source switches (96 FM, 98 AM, 216 CD) responsive.
            long delayMs = (audioAddress == 255) ? AUDIO_OFF_DEBOUNCE_MS : NATIVE_SOURCE_DEBOUNCE_MS;

            final Runnable switchTask = () -> {
                audioSourceSwitchRunnable_ = null;
                if (!isSessionActive_) {
                    return;
                }
                if (isVoiceFocusProtected()) {
                    if (Log.isInfo()) Log.i(TAG, "Skipping delayed native-source switch (" + audioAddress + "): voice session active");
                    return;
                }
                if (modeMgrManager_ != null) {
                    try {
                        int liveAudio = modeMgrManager_.getModeMgrOnAudioAddr();
                        if (liveAudio == targetIdx) {
                            if (Log.isInfo()) {
                                Log.i(TAG, "Skipping stale audio switch (" + audioAddress
                                        + "): ModeMgr is already on " + targetIdx);
                            }
                            return;
                        }
                    } catch (Exception ignored) {}
                }
                if (hasAudioFocus_ || MediaStatusEvent.isMediaPlaying()) {
                    wasMediaPlayingBeforeSourceSwitch_ = MediaStatusEvent.isMediaPlaying();
                    if (Log.isDebug()) Log.d(TAG, "Audio switched away from AA (addr=" + audioAddress + "), wasPlaying=" + wasMediaPlayingBeforeSourceSwitch_ + ", sending pause to Android Auto");
                    InputDevice.sendMediaPause();
                }
                if (audioAddress != 255) {
                    isOnNativeAudioSource_ = true;
                }
                hasAudioFocus_ = false;
                currentIdx_ = settings_.advanced.modeMgrVideoIdx(); // 133 (Video only)
                currentModeState_ = ModeMgrMode.NOTIFY_VIDEO;

                if (modeMgrManager_ != null) {
                    try {
                        // Inform ModeMgr that OpenDroidAuto now only occupies video, surrendering audio focus to the car
                        modeMgrManager_.notifyModeMgrStatus(settings_.advanced.modeMgrVideoIdx(), ModeMgrMode.NOTIFY_VIDEO);
                    } catch (Exception e) {
                        Log.w(TAG, "Error notifying video-only status to ModeMgr", e);
                    }

                    setImidSafeZero();
                }
            };

            mainHandler_.post(() -> {
                if (audioSourceSwitchRunnable_ != null) {
                    mainHandler_.removeCallbacks(audioSourceSwitchRunnable_);
                }
                audioSourceSwitchRunnable_ = switchTask;
                mainHandler_.postDelayed(switchTask, delayMs);
            });
        }
    }

    private class ModeMgrServiceVideoCallBack extends IModeMgrServiceCallBack.Stub {

        private static final String TAG = "HondaConnectManager-ModeMgrServiceVideoCallBack";

        public void rcvOnInsCmd(int modestate) {
            if (Log.isDebug()) Log.d(TAG, "rcvOnInsCmd modestate = " + modestate);
            int idx = settings_.advanced.modeMgrVideoIdx();

            int sound_param = modestate & ModeMgrMode.NOTIFY_AUDIO;
            int image_param = modestate & ModeMgrMode.NOTIFY_VIDEO;
            if (Log.isDebug()) Log.d(TAG, "rcvOnInsCmd sound_param= " + sound_param + " image_param= " + image_param);

            if (Log.isDebug()) Log.d(TAG, "rcvOnInsCmd sendModeMgrOnCnf idx= " + idx + ",state = " + modestate);
            int ret = modeMgrManager_.sendModeMgrOnCnf(idx, modestate);
            if (Log.isDebug()) Log.d(TAG, "rcvOnInsCmd sendModeMgrOnCnf ret = " + ret);

            // ODA only ever requests channel 133 for VIDEO-ONLY (sound_param == 0) when the user is
            // listening to native radio/CD. Receiving AUDIO on 133 (or any grant on 133 during an active
            // AA voice/TALK session) means native VoiceTag requested 133 and ModeMgr delivered it to ODA's
            // callback. Holding 133 alive blocks 197 with rcvOnReqCmdFailed(reason=3) and locks the screen
            // black + I-MID "Audio off", so release 133 immediately and reclaim 197.
            if (idx == MODEMGR_ADDR_VOICETAG
                    && (sound_param != 0 || (isSessionActive_ && isVoiceOrTalkSuppressionActive()))) {
                if (Log.isWarn()) {
                    Log.w(TAG, "Unexpected VoiceTag 133 grant (modestate=" + modestate
                            + ", sound=" + sound_param + ") -> releasing 133 and reclaiming 197");
                }
                if (settings_.advanced.hondaImidEnabled() && modeMgrManager_ != null) {
                    try {
                        modeMgrManager_.setImidConnectStatus(0);
                    } catch (Exception ignored) {}
                }
                hasAudioFocus_ = false;
                if (waitCondOn_ != null) {
                    waitCondOn_.countDown();
                }
                releaseStuckVoiceTagAndReclaimAA(modestate);
                return;
            }

            if (image_param != 0){
                if (Log.isDebug()) Log.d(TAG, "rcvOnInsCmd sendModeMgrCompDisp idx= " + idx);
                modeMgrManager_.sendModeMgrCompDisp(idx, 1);
            }

            // Aggiorna il modestate e avvia/aggiorna il heartbeat
            if (currentIdx_ == idx){
                currentModeState_ |= modestate;
            } else {
                currentModeState_ = modestate;
            }

            // Channel 133 (modeMgrVideoIdx) is video-only for ODA; never mark 197 audio focus active here.
            hasAudioFocus_ = false;
            currentIdx_ = idx;

            if (Log.isInfo()) Log.i(TAG, "rcvOnInsCmd idx=" + idx + ", modestate=" + modestate + ", currentModeState=" + currentModeState_);

            if (settings_.advanced.hondaImidEnabled() && modeMgrManager_ != null && sound_param != 0) {
                try {
                    modeMgrManager_.setImidConnectStatus(0);
                } catch (Exception ignored) {}
            }

            if (Log.isDebug()) Log.d(TAG, "rcvOnInsCmd currentModeState_ = " + currentModeState_ + ", currentIdx_= " + currentIdx_ + " hasAudioFocus_= " + hasAudioFocus_);

            startHeartbeat();

            if (waitCondOn_ != null) {
                if (Log.isDebug()) Log.d(TAG, "rcvOnInsCmd notify waitCondOn");
                waitCondOn_.countDown();
            }

        }

        public void rcvOffInsCmd(int modestate) {
            if (Log.isInfo()) Log.i(TAG, "rcvOffInsCmd idx=" + settings_.advanced.modeMgrVideoIdx() + ", modestate=" + modestate);

            int sound_param = modestate & ModeMgrMode.NOTIFY_AUDIO;
            int image_param = modestate & ModeMgrMode.NOTIFY_VIDEO;
            if (Log.isDebug()) Log.d(TAG, "rcvOffInsCmd sound_param= " + sound_param + " image_param= " + image_param);

            int idx = settings_.advanced.modeMgrVideoIdx();
            if (Log.isDebug()) Log.d(TAG, "rcvOffInsCmd sendModeMgrOffCnf idx= " + idx + ", state = " + modestate);
            int ret = modeMgrManager_.sendModeMgrOffCnf(idx, modestate);
            if (Log.isDebug()) Log.d(TAG, "rcvOffInsCmd sendModeMgrOffCnf ret = " + ret);

            // Rimuovi i bit revocati dallo stato corrente
            if (currentIdx_ == idx) {
                currentModeState_ &= ~modestate;
                hasAudioFocus_ = (currentModeState_ & ModeMgrMode.NOTIFY_AUDIO) != 0;
            } else {
                if (Log.isDebug()) Log.d(TAG, "rcvOffInsCmd currentIdx_ <> idx");
            }

            if (settings_.advanced.hondaImidEnabled() && modeMgrManager_ != null && sound_param != 0) {
                try {
                    modeMgrManager_.setImidConnectStatus(0);
                } catch (Exception ignored) {}
            }

            if (Log.isDebug()) Log.d(TAG, "rcvOffInsCmd hasAudioFocus_ " + hasAudioFocus_ + ", currentModeState_ = " + currentModeState_ + ", currentIdx_= " + currentIdx_);
            if (currentModeState_ == 0) {
                if (Log.isDebug()) Log.d(TAG, "rcvOffInsCmd currentModeState_ == 0");
                stopHeartbeat();
                currentIdx_ = 255;
            } else {
                startHeartbeat();
            }

            if (waitCondOff_ != null) {
                if (Log.isDebug()) Log.d(TAG, "rcvOffInsCmd notify waitCondOff");
                waitCondOff_.countDown();
            }
        }

        public void rcvOnReqCmdFailed(int audioaddr, int videoaddr, int reason) throws RemoteException {
            if (Log.isDebug()) Log.d(TAG, "rcvOnReqCmdFailed audioaddr = " + audioaddr + " , videoaddr = " + videoaddr + " , reason = " + reason);
        }

        public void rcvVideoPwrCmd(int addr) throws RemoteException {
            if (Log.isDebug()) Log.d(TAG, "rcvVideoPwrCmd  addr = " + addr);
        }

        public void rcvAudioPwrONCmd(int addr) throws RemoteException {
            if (Log.isDebug()) Log.d(TAG, "rcvAudioPwrONCmd  addr = " + addr);
        }

        public void rcvAudioPwrOFFCmd() throws RemoteException {
            if (Log.isDebug()) Log.d(TAG, "rcvAudioPwrOFFCmd -S");
        }

        public void insDispApl(int disp, int extInfo1, int extInfo2) throws RemoteException {
            if (Log.isDebug()) Log.d(TAG, "insDispApl " + disp + "/" + extInfo1 + "/" + extInfo2);
        }
    };

    private class ModeMgrServiceVideoAudioCallBack extends IModeMgrServiceCallBack.Stub {

        private static final String TAG = "HondaConnectManager-ModeMgrServiceVideoAudioCallBack";

        public void rcvOnInsCmd(int modestate) {
            if (Log.isDebug()) Log.d(TAG, "rcvOnInsCmd modestate = " + modestate);
            int idx = settings_.advanced.modeMgrAudioVideoIdx();

            int sound_param = modestate & ModeMgrMode.NOTIFY_AUDIO;
            int image_param = modestate & ModeMgrMode.NOTIFY_VIDEO;
            if (Log.isDebug()) Log.d(TAG, "rcvOnInsCmd sound_param= " + sound_param + " image_param= " + image_param);

            if (Log.isDebug()) Log.d(TAG, "rcvOnInsCmd sendModeMgrOnCnf idx= " + idx + ",state = " + modestate);
            int ret = modeMgrManager_.sendModeMgrOnCnf(idx, modestate);
            if (Log.isDebug()) Log.d(TAG, "rcvOnInsCmd sendModeMgrOnCnf ret = " + ret);

            if (image_param != 0){
                if (Log.isDebug()) Log.d(TAG, "rcvOnInsCmd sendModeMgrCompDisp idx= " + idx);
                modeMgrManager_.sendModeMgrCompDisp(idx, 1);
            }

            int onAudioAddr = modeMgrManager_.getModeMgrOnAudioAddr();
            int onVideoAddr = modeMgrManager_.getModeMgrOnVideoAddr();
            if (Log.isDebug()) Log.d(TAG, "rcvOnInsCmd iAudioAddr = " + onAudioAddr);
            if (Log.isDebug()) Log.d(TAG, "rcvOnInsCmd iVideoAddr = " + onVideoAddr);

            // Aggiorna il modestate e avvia/aggiorna il heartbeat
            if (currentIdx_ == idx){
                currentModeState_ |= modestate;
            } else {
                currentModeState_ = modestate;
            }
            // ModeMgr grants only the delta (e.g. modestate=6, video-only) when
            // audioAddress was already on idx (197). Preserve the audio bit so
            // hasAudioFocus_ does not falsely drop to false and block MediaAudioOutput.
            if (sound_param == 0 && onAudioAddr == idx) {
                currentModeState_ |= ModeMgrMode.NOTIFY_AUDIO;
            }

            hasAudioFocus_ = (currentModeState_ & ModeMgrMode.NOTIFY_AUDIO) != 0;
            currentIdx_ = idx;

            if (Log.isInfo()) Log.i(TAG, "rcvOnInsCmd idx=" + idx + ", modestate=" + modestate + ", hasAudioFocus=" + hasAudioFocus_);

            if (settings_.advanced.hondaImidEnabled() && modeMgrManager_ != null && sound_param != 0) {
                try {
                    modeMgrManager_.setImidConnectStatus(0);
                } catch (Exception ignored) {}
            }

            if (Log.isDebug()) Log.d(TAG, "rcvOnInsCmd currentModeState_ = " + currentModeState_ + ", currentIdx_= " + currentIdx_ + " hasAudioFocus_= " + hasAudioFocus_);

            startHeartbeat();

            if (waitCondOn_ != null) {
                if (Log.isDebug()) Log.d(TAG, "rcvOnInsCmd notify waitCondOn");
                waitCondOn_.countDown();
            }

        }

        public void rcvOffInsCmd(int modestate) {
            if (Log.isInfo()) Log.i(TAG, "rcvOffInsCmd modestate=" + modestate + ", voiceProtected=" + isVoiceFocusProtected());

            int idx = settings_.advanced.modeMgrAudioVideoIdx();

            int sound_param = modestate & ModeMgrMode.NOTIFY_AUDIO;
            int image_param = modestate & ModeMgrMode.NOTIFY_VIDEO;

            if (Log.isDebug()) Log.d(TAG, "rcvOffInsCmd sound_param= " + sound_param + " image_param= " + image_param);

            if (Log.isDebug()) Log.d(TAG, "rcvOffInsCmd sendModeMgrOffCnf idx= " + idx + ", state = " + modestate);
            int ret = modeMgrManager_.sendModeMgrOffCnf(idx, modestate);
            if (Log.isDebug()) Log.d(TAG, "rcvOffInsCmd sendModeMgrOffCnf ret = " + ret);

            // Rimuovi i bit revocati dallo stato corrente
            if (Log.isDebug()) Log.d(TAG, "rcvOffInsCmd currentIdx_ = " + currentIdx_ + ", idx= " + idx);
            if (currentIdx_ == idx) {
                currentModeState_ &= ~modestate;
                hasAudioFocus_ = (currentModeState_ & ModeMgrMode.NOTIFY_AUDIO) != 0;
            } else {
                if (Log.isDebug()) Log.d(TAG, "rcvOffInsCmd currentIdx_ <> idx");
            }

            if (settings_.advanced.hondaImidEnabled() && modeMgrManager_ != null && sound_param != 0) {
                try {
                    modeMgrManager_.setImidConnectStatus(0);
                } catch (Exception ignored) {}
            }

            if (Log.isDebug()) Log.d(TAG, "rcvOffInsCmd hasAudioFocus_ " + hasAudioFocus_ + ", currentModeState_ = " + currentModeState_ + ", currentIdx_= " + currentIdx_);
            if (currentModeState_ == 0) {
                if (Log.isDebug()) Log.d(TAG, "rcvOffInsCmd currentModeState_ == 0");
                stopHeartbeat();
                currentIdx_ = 255;
            } else {
                startHeartbeat();
            }

            if (waitCondOff_ != null) {
                if (Log.isDebug()) Log.d(TAG, "rcvOffInsCmd notify waitCondOff");
                waitCondOff_.countDown();
            }
        }

        public void rcvOnReqCmdFailed(int audioaddr, int videoaddr, int reason) {
            if (Log.isWarn()) Log.w(TAG, "rcvOnReqCmdFailed audioaddr=" + audioaddr + ", videoaddr=" + videoaddr + ", reason=" + reason);
            if (waitCondOn_ != null) {
                waitCondOn_.countDown();
            }
            if (isSessionActive_ && (audioaddr == MODEMGR_ADDR_VOICETAG || videoaddr == MODEMGR_ADDR_VOICETAG)) {
                releaseStuckVoiceTagAndReclaimAA(ModeMgrMode.CONFIRM_BOTH);
            }
        }

        public void rcvVideoPwrCmd(int addr) {
            if (Log.isDebug()) Log.d(TAG, "rcvVideoPwrCmd  addr = " + addr);
        }

        public void rcvAudioPwrONCmd(int addr) {
            if (Log.isDebug()) Log.d(TAG, "rcvAudioPwrONCmd  addr = " + addr);
        }

        public void rcvAudioPwrOFFCmd() {
            if (Log.isDebug()) Log.d(TAG, "rcvAudioPwrOFFCmd -S");
        }

        public void insDispApl(int disp, int extInfo1, int extInfo2) {
            if (Log.isDebug()) Log.d(TAG, "insDispApl " + disp + "/" + extInfo1 + "/" + extInfo2);
        }
    };

    private final class BTVrListener implements BluetoothVrListener {

        private static final String TAG = "HondaConnectManager-BTVrListener";

        @Override
        public void onErrorOccurred(int i, int i1) {
            if (Log.isWarn()) Log.w(TAG, "onErrorOccurred " + i + "/" + i1);
        }

        @Override
        public void onRequestSamplingRateChange(int rate) {
            if (Log.isDebug()) Log.d(TAG, "onRequestSamplingRateChange rate= " + rate);
            bluetoothVR_.completeSamplingRateChange(rate);
        }

        @Override
        public void onScoChanged(int scoStatus, int samplingRate) {
            if (Log.isDebug()) Log.d(TAG, "onScoChanged scoStatus= " + scoStatus + ", samplingRate= " + samplingRate);
        }

        @Override
        public void onVoiceControlRightsNotification(int i) {
            if (Log.isDebug()) Log.d(TAG, "onVoiceControlRightsNotification " + i);
        }

        @Override
        public void onVoiceControlRightsResponse(int i) {
            if (Log.isDebug()) Log.d(TAG, "onVoiceControlRightsResponse " + i);
            if (i == 1){
               stopMicSession();
            }
        }
    }

}
