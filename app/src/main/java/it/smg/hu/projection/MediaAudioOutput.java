package it.smg.hu.projection;

import it.smg.libs.aasdk.messenger.ChannelId;
import it.smg.libs.common.Log;

public class MediaAudioOutput extends AudioOutput {

    private static final String TAG = "MediaAudioOutput";

    public MediaAudioOutput(){
        super();

        channelConfig_ = settings_.audio.mediaChannelCount();
        sampleSize_ = settings_.audio.mediaSampleSize();
        sampleRate_ = settings_.audio.mediaSampleRate();

        if (settings_.advanced.hondaIntegrationEnabled()){
            audioCodecStreamType_ = hondaConnectManager_.mediaAudioStream(ChannelId.MEDIA_AUDIO);
        }
    }

    @Override
    public void start() {
        if (settings_.advanced.hondaIntegrationEnabled()){
            if (Log.isDebug()) Log.d(TAG, "requestAudioFocus");
            hondaConnectManager_.requestAudioFocus();
            hondaConnectManager_.ensureAudioUnmuted();
        }

        super.start();
    }

    @Override
    public void stop() {
        if (settings_.advanced.hondaIntegrationEnabled()){
            if (Log.isDebug()) Log.d(TAG, "releaseAudioFocus");
            hondaConnectManager_.releaseAudioFocus();
        }

        super.stop();
    }

    @Override
    public void suspend() {
        // Do NOT release audio focus on suspend; Android Auto suspends media
        // during voice assistant interactions (Gemini) and navigation prompts.
        // Surrendering focus here causes the car's native radio/CD to blare while Gemini speaks.
        super.suspend();
    }

    @Override
    public String tag() {
        return TAG;
    }
}
