package it.smg.hu.projection;

import it.smg.libs.aasdk.messenger.ChannelId;

public class SpeechAudioOutput extends AudioOutput {

    private static final String TAG = "SpeechAudioOutput";

    private final Object speechLock_ = new Object();
    private boolean speechActive_ = false;
    private final AudioCodec.PlaybackListener playbackListener_ = new AudioCodec.PlaybackListener() {
        @Override
        public void onPlaybackFinished(int completedGeneration) {
            boolean shouldNotify = false;
            synchronized (speechLock_) {
                if (speechActive_ && audioCodec_ != null && audioCodec_.isIdleAtGeneration(completedGeneration)) {
                    speechActive_ = false;
                    shouldNotify = true;
                }
            }
            if (shouldNotify && settings_.advanced.hondaIntegrationEnabled() && hondaConnectManager_ != null) {
                hondaConnectManager_.onSpeechAudioStop();
            }
        }
    };

    public SpeechAudioOutput(){
        super();

        channelConfig_ = settings_.audio.speechChannelCount();
        sampleSize_ = settings_.audio.speechSampleSize();
        sampleRate_ = settings_.audio.speechSampleRate();

        if (settings_.advanced.hondaIntegrationEnabled() && hondaConnectManager_ != null){
            audioCodecStreamType_ = hondaConnectManager_.mediaAudioStream(ChannelId.SPEECH_AUDIO);
        }
    }

    @Override
    protected boolean drainOnSuspend() {
        return true;
    }

    @Override
    protected AudioCodec.PlaybackListener playbackListener() {
        return playbackListener_;
    }

    @Override
    public void start() {
        synchronized (speechLock_) {
            speechActive_ = true;
            if (settings_.advanced.hondaIntegrationEnabled() && hondaConnectManager_ != null) {
                hondaConnectManager_.onSpeechAudioStart();
            }
            super.start();
        }
    }

    @Override
    public void suspend() {
        // Non-blocking graceful drain: keep ADA_INTERRUPT_NAVI open until queued PCM
        // and trailing DSP push-through silence finish playing. onSpeechAudioStop()
        // is invoked by playbackListener_ after AudioTrack.release().
        super.suspend();
    }

    @Override
    public void stop() {
        synchronized (speechLock_) {
            speechActive_ = false;
            super.stop();
        }
        if (settings_.advanced.hondaIntegrationEnabled() && hondaConnectManager_ != null) {
            hondaConnectManager_.onSpeechAudioStop();
        }
    }

    @Override
    public String tag() {
        return TAG;
    }
}
