package dev.pocketvm.app;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.pm.ServiceInfo;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Process;
import android.util.Log;

/**
 * One program's recording. Android's microphone is open only from the moment the program really wants to hear something until it stops,
 * so Android's green dot tells the truth about it. Nobody may start this without having asked {@link Bridge} for the permission.
 */
final class SoundIn implements Runnable {
    interface Listener {
        /** New samples in the program's own format. The array is used again afterwards. */
        void heard(byte[] b, int n);
        /** Android or the user ended it. */
        void ended();
    }

    /** The strength of the microphone for all programs, which Android has no setting for. In PulseAudio's scale. */
    static volatile int strength = 65536;
    static volatile boolean mute;

    final Pcm pcm;
    private final Context app;
    private final Listener to;
    private final boolean call;
    private volatile boolean corked, over;
    private volatile float gain = 1;

    /** call: a conversation, for which Android removes the echo of the other side. */
    SoundIn(Context app, Pcm pcm, boolean corked, boolean call, Listener to) { this.app = app; this.pcm = pcm; this.corked = corked; this.call = call; this.to = to; }

    void start() { new Thread(this, "sound-in").start(); }

    synchronized void cork(boolean on) { corked = on; notify(); }

    boolean corked() { return corked; }

    void volume(int volume, boolean muted) { gain = gain(volume, muted); }

    static float gain(int volume, boolean muted) { return muted ? 0 : (float) Math.pow((volume & 0xffffffffL) / 65536.0, 3); }

    synchronized void close() { over = true; notify(); }

    @Override public void run() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
        while (true) {
            synchronized (this) {
                try { while (corked && !over) wait(); } catch (InterruptedException e) { return; }
                if (over) return;
            }
            if (!listen()) { if (!over) to.ended(); return; }
        }
    }

    /** Records until the program pauses or goes away. False: it does not work. */
    @SuppressLint("MissingPermission")   // see above
    private boolean listen() {
        int channels = pcm.channels() == 2 ? 2 : 1, rate = pcm.rate(), mask = channels == 2 ? AudioFormat.CHANNEL_IN_STEREO : AudioFormat.CHANNEL_IN_MONO;
        AudioRecord r = null;
        VmService.use(ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE, true);
        try {
            r = new AudioRecord.Builder().setAudioSource(call ? MediaRecorder.AudioSource.VOICE_COMMUNICATION : MediaRecorder.AudioSource.MIC)
                    .setAudioFormat(new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_FLOAT).setSampleRate(rate).setChannelMask(mask).build())
                    .setBufferSizeInBytes(Math.max(rate / 5 * channels * 4, 2 * AudioRecord.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_FLOAT))).build();
            Sound.silence(r, true);
            r.startRecording();
            float[] in = new float[Math.max(1, rate / 50) * channels];
            byte[] b = new byte[in.length / channels * pcm.frame()];
            Bridge.Part part = Bridge.PARTS.get("microphone");
            int size = pcm.frame() / pcm.channels();
            while (!corked && !over) {
                int n = r.read(in, 0, in.length, AudioRecord.READ_BLOCKING);
                if (n <= 0 || !part.on(app)) return false;
                float by = gain * gain(strength, mute);
                int frames = n / channels;
                for (int f = 0, at = 0; f < frames; f++) for (int c = 0; c < pcm.channels(); c++, at += size) pcm.put(b, at, by * in[f * channels + (channels == 2 ? c : 0)]);
                if (!corked && !over) to.heard(b, frames * pcm.frame());
            }
            return true;
        } catch (UnsupportedOperationException | IllegalArgumentException | IllegalStateException | SecurityException e) {
            Log.w("SoundIn", "cannot record at " + rate + " Hz", e);
            return false;
        } finally {
            if (r != null) { Sound.silence(r, false); r.release(); }
            VmService.use(ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE, false);
        }
    }
}
