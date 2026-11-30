package it.smg.hu.projection;

import android.os.SystemClock;
import android.view.Surface;
import android.view.SurfaceView;

import androidx.annotation.Keep;

import java.nio.ByteBuffer;

import it.smg.libs.common.Log;
import it.smg.libs.omxvideocodec.OMXVideoCodec;

public class OMXVideoOutput extends VideoOutput /*implements Runnable*/ {

    private static final String TAG = "OMXVideoOutput";
    private static final long SURFACE_READY_TIMEOUT_MS = 3000L;
    private static final long SURFACE_POLL_INTERVAL_MS = 50L;

    // write() runs on a native io_service thread while stop() comes from the
    // session teardown on another thread, so every field they share has to be
    // published safely - otherwise the writer can still see running_ == true and
    // reach into a codec that has already been shut down.
    private volatile OMXVideoCodec videoCodec_;

    private int frameSize_;
    private volatile boolean configured_;
    private volatile boolean running_;
    private volatile boolean stopping_;

    public OMXVideoOutput(SurfaceView surfaceView){
        super(surfaceView);
        frameSize_ = getFrameSizeFromResolution();
    }

    private int getFrameSizeFromResolution(){
        switch (resolution_){
            case 1: //480p
                return 800*480;
            case 2:
                return 1280*720;
            case 3:
                return 1920*1080;
            case 4:
                return 2560*1440;
            default:
                return -1;
        }
    }

    @Keep
    @Override
    public boolean open() {
        stopping_ = false;
        return true;
    }

    @Keep
    @Override
    public boolean init() {
        stopping_ = false;
        if (surfaceView_ == null || surfaceView_.getHolder() == null) {
            Log.e(TAG, "init failed: surfaceView or holder is null");
            return false;
        }

        Surface surface = surfaceView_.getHolder().getSurface();
        int width = surfaceView_.getWidth();
        int height = surfaceView_.getHeight();

        // On cold boot, WindowManager can take 1-3s to lay out PlayerActivity while the
        // wireless dongle completes AOAP/SSL in <500ms. Wait on this worker thread until
        // the hardware Surface is valid and has non-zero dimensions before starting OMX.
        if (surface == null || !surface.isValid() || width <= 0 || height <= 0) {
            long deadline = SystemClock.elapsedRealtime() + SURFACE_READY_TIMEOUT_MS;
            if (Log.isInfo()) {
                Log.i(TAG, "Waiting for SurfaceView layout (valid="
                        + (surface != null && surface.isValid()) + ", " + width + "x" + height + ")");
            }
            while (!stopping_ && SystemClock.elapsedRealtime() < deadline) {
                SystemClock.sleep(SURFACE_POLL_INTERVAL_MS);
                surface = surfaceView_.getHolder().getSurface();
                width = surfaceView_.getWidth();
                height = surfaceView_.getHeight();
                if (surface != null && surface.isValid() && width > 0 && height > 0) {
                    break;
                }
            }
        }

        if (stopping_ || surface == null || !surface.isValid() || width <= 0 || height <= 0) {
            Log.w(TAG, "SurfaceView not ready for OMX init (stopping=" + stopping_
                    + ", valid=" + (surface != null && surface.isValid())
                    + ", size=" + width + "x" + height + ")");
            return false;
        }

        OMXVideoCodec codec = new OMXVideoCodec(fps_);
        codec.setSurface(surface, width, height);
        if (!codec.init()) {
            Log.e(TAG, "OMXVideoCodec.init() failed");
            codec.shutdown();
            return false;
        }
        if (stopping_) {
            codec.shutdown();
            return false;
        }
        videoCodec_ = codec;
        configured_ = true;
        running_ = true;
        return true;
    }

    @Keep
    @Override
    public void write(long timestamp, ByteBuffer data) {
        // Read the codec once: stop() can null it out between the guard and the
        // call, which used to be an NPE (or worse, a decode into a codec whose
        // native side was already deleted) on every teardown while frames were
        // still arriving.
        OMXVideoCodec videoCodec = videoCodec_;
        if (configured_ && running_ && videoCodec != null) {
            if (Log.isVerbose()) Log.v(TAG, "video message size: " + data.limit());
            videoCodec.mediaDecode(timestamp, data, data.limit());
        }
    }

    @Keep
    @Override
    public void stop() {
        if(Log.isInfo()) Log.i(TAG, "stop");
        stopping_ = true;
        if (running_) {
            running_ = false;
            configured_ = false;
            OMXVideoCodec videoCodec = videoCodec_;
            videoCodec_ = null;
            if (videoCodec != null) {
                videoCodec.shutdown();
            }
            if(Log.isInfo()) Log.i(TAG, "deleted");
        }
    }

    @Override
    protected String tag() {
        return TAG;
    }
}
