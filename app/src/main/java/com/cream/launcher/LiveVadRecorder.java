package com.cream.launcher;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.util.ArrayDeque;
import java.util.Arrays;

/**
 * Continuous local microphone VAD for PRISM DIVE Live.
 *
 * <p>Audio never leaves the device while the user is silent. The recorder keeps
 * a short 300 ms pre-roll and only emits complete 16 kHz PCM WAV utterances
 * after speech starts (2 consecutive loud frames) and ends (~500 ms silence).
 * This replaces both the streamed Live API microphone and the old Android
 * SpeechRecognizer path: the audio clip itself is later sent to Gemini
 * (gemini-helium) together with screen frames for direct audio understanding.</p>
 */
final class LiveVadRecorder {
    private static final String TAG = "PrismLiveVad";

    static final int SAMPLE_RATE = 16000;
    private static final int FRAME_SAMPLES = 320;          // 20 ms
    private static final int FRAME_BYTES = FRAME_SAMPLES * 2;
    private static final int PRE_ROLL_FRAMES = 15;         // 300 ms
    private static final int SPEECH_START_FRAMES = 2;      // 40 ms above start threshold
    private static final int SPEECH_END_FRAMES = 25;       // 500 ms below keep threshold
    private static final int MIN_VOICED_FRAMES = 10;       // at least 200 ms voiced
    private static final int MAX_UTTERANCE_FRAMES = 750;   // 15 s hard cap
    private static final float MIN_START_RMS = 420f;
    private static final float MAX_START_RMS = 2600f;
    private static final float NOISE_FLOOR_MIN = 40f;
    private static final float NOISE_FLOOR_MAX = 900f;

    interface Listener {
        /** Called on the capture thread with a complete WAV file. */
        void onUtterance(byte[] wav, long durationMs);

        /** Called on the capture thread when speech starts/ends. */
        void onSpeechState(boolean speaking);

        /** Called on the main thread. */
        void onError(String message);
    }

    private final Context context;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());

    private volatile boolean running;
    private volatile boolean muted;
    private volatile boolean paused;
    private AudioRecord record;
    private Thread captureThread;

    private float noiseFloor = 180f;
    private final ArrayDeque<byte[]> preRoll = new ArrayDeque<>();
    private final ByteArrayOutputStream utterance = new ByteArrayOutputStream(32 * 1024);
    private boolean inSpeech;
    private int aboveFrames;
    private int silenceFrames;
    private int voicedFrames;
    private int utteranceFrames;

    LiveVadRecorder(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
    }

    boolean isRunning() {
        return running;
    }

    void setMuted(boolean value) {
        muted = value;
    }

    boolean isMuted() {
        return muted;
    }

    /** Pauses capture/VAD entirely (own UI foreground or lock screen); no utterance is emitted. */
    void setPaused(boolean value) {
        paused = value;
    }

    void start() {
        if (running) return;
        running = true;
        paused = false;
        muted = false;
        AudioRecord created = createRecord();
        synchronized (this) {
            record = created;
        }
        if (record == null) {
            postError("麦克风不可用，仍可用文字输入控制手机");
        } else {
            try {
                record.startRecording();
            } catch (Throwable error) {
                Log.w(TAG, "AudioRecord.startRecording failed", error);
                releaseRecord();
                postError("麦克风启动失败，仍可用文字输入控制手机");
            }
        }
        captureThread = new Thread(this::captureLoop, "prism-live-vad");
        captureThread.setDaemon(true);
        captureThread.start();
    }

    void stop() {
        if (!running) return;
        running = false;
        releaseRecord();
        Thread thread = captureThread;
        captureThread = null;
        if (thread != null) thread.interrupt();
    }

    private void postError(String message) {
        main.post(() -> {
            if (running) {
                try {
                    listener.onError(message);
                } catch (Throwable ignored) {
                }
            }
        });
    }

    private AudioRecord createRecord() {
        try {
            if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                    != PackageManager.PERMISSION_GRANTED) {
                return null;
            }
        } catch (Throwable ignored) {
            return null;
        }
        int min = AudioRecord.getMinBufferSize(SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        int bufferBytes = Math.max(min > 0 ? min : FRAME_BYTES * 4, FRAME_BYTES * 4);
        int[] sources = new int[]{
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                MediaRecorder.AudioSource.MIC,
                MediaRecorder.AudioSource.VOICE_COMMUNICATION
        };
        for (int source : sources) {
            AudioRecord candidate = null;
            try {
                candidate = new AudioRecord(source, SAMPLE_RATE,
                        AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufferBytes);
                if (candidate.getState() == AudioRecord.STATE_INITIALIZED) return candidate;
            } catch (Throwable error) {
                Log.w(TAG, "AudioRecord source " + source + " unavailable", error);
            }
            if (candidate != null) {
                try {
                    candidate.release();
                } catch (Throwable ignored) {
                }
            }
        }
        return null;
    }

    private void releaseRecord() {
        AudioRecord r = record;
        record = null;
        if (r != null) {
            try {
                r.stop();
            } catch (Throwable ignored) {
            }
            try {
                r.release();
            } catch (Throwable ignored) {
            }
        }
    }

    private void captureLoop() {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO);
        } catch (Throwable ignored) {
        }
        byte[] frame = new byte[FRAME_BYTES];
        while (running) {
            AudioRecord r = record;
            if (r == null) {
                sleepQuietly(40L);
                continue;
            }
            int read;
            try {
                read = r.read(frame, 0, FRAME_BYTES);
            } catch (Throwable error) {
                read = -1;
            }
            if (!running) break;
            if (read <= 0) {
                sleepQuietly(20L);
                continue;
            }
            if (paused || muted) {
                if (inSpeech) resetUtterance(false);
                noiseFloor = clamp(noiseFloor * 0.98f + 120f * 0.02f, NOISE_FLOOR_MIN, NOISE_FLOOR_MAX);
                continue;
            }
            if (read < FRAME_BYTES) Arrays.fill(frame, read, FRAME_BYTES, (byte) 0);
            float rms = rms(frame);
            float startThreshold = clamp(noiseFloor * 3.2f, MIN_START_RMS, MAX_START_RMS);
            float keepThreshold = Math.max(200f, startThreshold * 0.55f);
            if (!inSpeech) {
                if (rms < startThreshold) {
                    noiseFloor = clamp(noiseFloor * 0.97f + rms * 0.03f, NOISE_FLOOR_MIN, NOISE_FLOOR_MAX);
                    aboveFrames = 0;
                } else {
                    aboveFrames++;
                }
                if (aboveFrames >= SPEECH_START_FRAMES) {
                    startUtterance();
                    appendFrame(frame);
                    if (rms >= keepThreshold) voicedFrames++;
                } else {
                    rememberPreRoll(frame);
                }
            } else {
                appendFrame(frame);
                if (rms >= keepThreshold) {
                    silenceFrames = 0;
                    voicedFrames++;
                } else {
                    silenceFrames++;
                }
                if (silenceFrames >= SPEECH_END_FRAMES || utteranceFrames >= MAX_UTTERANCE_FRAMES) {
                    finalizeUtterance();
                }
            }
        }
        resetUtterance(false);
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }

    private void rememberPreRoll(byte[] frame) {
        preRoll.addLast(Arrays.copyOf(frame, FRAME_BYTES));
        while (preRoll.size() > PRE_ROLL_FRAMES) preRoll.removeFirst();
    }

    private void startUtterance() {
        inSpeech = true;
        utterance.reset();
        utteranceFrames = 0;
        silenceFrames = 0;
        voicedFrames = 0;
        for (byte[] pre : preRoll) {
            utterance.write(pre, 0, pre.length);
            utteranceFrames++;
        }
        preRoll.clear();
        aboveFrames = 0;
        notifySpeechState(true);
    }

    private void appendFrame(byte[] frame) {
        utterance.write(frame, 0, FRAME_BYTES);
        utteranceFrames++;
    }

    private void finalizeUtterance() {
        boolean accept = voicedFrames >= MIN_VOICED_FRAMES && utterance.size() > 0;
        byte[] pcm = accept ? utterance.toByteArray() : null;
        resetUtterance(true);
        if (pcm == null) return;
        long durationMs = Math.round(pcm.length / (SAMPLE_RATE * 2f) * 1000f);
        try {
            listener.onUtterance(buildWav(pcm), durationMs);
        } catch (Throwable error) {
            Log.w(TAG, "Utterance listener failed", error);
        }
    }

    private void resetUtterance(boolean notify) {
        boolean wasSpeaking = inSpeech;
        inSpeech = false;
        utterance.reset();
        preRoll.clear();
        aboveFrames = 0;
        silenceFrames = 0;
        voicedFrames = 0;
        utteranceFrames = 0;
        if (notify && wasSpeaking) notifySpeechState(false);
    }

    private void notifySpeechState(boolean speaking) {
        try {
            listener.onSpeechState(speaking);
        } catch (Throwable ignored) {
        }
    }

    private static float rms(byte[] pcm) {
        int samples = pcm.length / 2;
        if (samples <= 0) return 0f;
        double sum = 0d;
        for (int i = 0; i < samples; i++) {
            int lo = pcm[i * 2] & 0xff;
            int hi = pcm[i * 2 + 1];
            int value = (short) ((hi << 8) | lo);
            sum += (double) value * value;
        }
        return (float) Math.sqrt(sum / samples);
    }

    private static float clamp(float value, float min, float max) {
        return Math.max(min, Math.min(max, value));
    }

    private static byte[] buildWav(byte[] pcm) {
        int dataLen = pcm.length;
        int total = 44 + dataLen;
        byte[] out = new byte[total];
        writeAscii(out, 0, "RIFF");
        writeIntLe(out, 4, 36 + dataLen);
        writeAscii(out, 8, "WAVE");
        writeAscii(out, 12, "fmt ");
        writeIntLe(out, 16, 16);
        writeShortLe(out, 20, 1);
        writeShortLe(out, 22, 1);
        writeIntLe(out, 24, SAMPLE_RATE);
        writeIntLe(out, 28, SAMPLE_RATE * 2);
        writeShortLe(out, 32, 2);
        writeShortLe(out, 34, 16);
        writeAscii(out, 36, "data");
        writeIntLe(out, 40, dataLen);
        System.arraycopy(pcm, 0, out, 44, dataLen);
        return out;
    }

    private static void writeAscii(byte[] out, int offset, String text) {
        for (int i = 0; i < text.length(); i++) out[offset + i] = (byte) text.charAt(i);
    }

    private static void writeIntLe(byte[] out, int offset, int value) {
        out[offset] = (byte) (value & 0xff);
        out[offset + 1] = (byte) ((value >> 8) & 0xff);
        out[offset + 2] = (byte) ((value >> 16) & 0xff);
        out[offset + 3] = (byte) ((value >> 24) & 0xff);
    }

    private static void writeShortLe(byte[] out, int offset, int value) {
        out[offset] = (byte) (value & 0xff);
        out[offset + 1] = (byte) ((value >> 8) & 0xff);
    }
}
