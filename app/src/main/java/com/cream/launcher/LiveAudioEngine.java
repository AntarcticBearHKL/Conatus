package com.cream.launcher;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.media.audiofx.AcousticEchoCanceler;
import android.media.audiofx.NoiseSuppressor;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;

import java.util.ArrayDeque;
import java.util.Arrays;

/**
 * Full-duplex PCM audio pipeline for PRISM DIVE Live.
 *
 * <p>Input: continuous 16 kHz / 16-bit mono PCM chunks every 100 ms from the
 * microphone (or zeroed PCM online while muted / suppressed, which is required
 * as a keepalive by Gemini Live Duplex 1). Output: 24 kHz / 16-bit mono PCM
 * streamed into a shallow playback queue (bounded to ~250–500 ms) so model
 * speech stays real-time and barge-in feels immediate.</p>
 */
final class LiveAudioEngine {
    private static final String TAG = "PrismLiveAudio";
    static final int INPUT_SAMPLE_RATE = 16000;
    static final int OUTPUT_SAMPLE_RATE = 24000;
    static final int CHUNK_BYTES = 3200; // 100 ms of 16 kHz PCM16 mono
    private static final int CHUNK_INTERVAL_MS = 100;
    /** Playback queue caps: keep buffered audio shallow so output never lags behind. */
    static final int MAX_QUEUE_BYTES_DUPLEX = 12_000; // ~250 ms at 24 kHz PCM16
    static final int MAX_QUEUE_BYTES_LIVE = 48_000;   // ~1 s (Live 1 flushes on output.interrupted)
    private static final int MAX_WRITE_BYTES = 4096;

    interface Listener {
        /** Called on the capture thread every ~100 ms. The array may be reused after return. */
        void onInputChunk(byte[] pcm16, int length);

        /** Called on the main thread. */
        void onAudioError(String message);
    }

    private final Context context;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Object playbackLock = new Object();
    private final ArrayDeque<byte[]> playbackQueue = new ArrayDeque<>();
    private int queuedBytes;

    private volatile boolean running;
    private volatile boolean micMuted;
    private volatile boolean inputSuppressed;
    private volatile boolean playbackEnabled = true;
    private volatile int maxQueueBytes = MAX_QUEUE_BYTES_LIVE;
    private volatile int playbackGeneration;

    private AudioRecord record;
    private AudioTrack track;
    private AcousticEchoCanceler echoCanceler;
    private NoiseSuppressor noiseSuppressor;
    private Thread captureThread;
    private Thread playbackThread;

    LiveAudioEngine(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
    }

    void setMaxQueueBytes(int bytes) {
        this.maxQueueBytes = Math.max(2400, bytes);
    }

    void setMicMuted(boolean muted) {
        micMuted = muted;
    }

    /** Temporarily sends silence while locked / own UI is foreground without changing the user's mute pref. */
    void setInputSuppressed(boolean suppressed) {
        inputSuppressed = suppressed;
    }

    void setPlaybackEnabled(boolean enabled) {
        playbackEnabled = enabled;
        if (enabled) {
            AudioTrack t = track;
            if (t != null) {
                try {
                    t.setVolume(1f);
                } catch (Throwable ignored) {
                }
            }
        } else {
            flushPlayback();
        }
    }

    boolean isPlaybackEnabled() {
        return playbackEnabled;
    }

    boolean isMicMuted() {
        return micMuted;
    }

    void start() {
        if (running) return;
        running = true;
        micMuted = false;
        AudioRecord created = createRecord();
        synchronized (this) {
            record = created;
        }
        if (record == null) {
            postError("麦克风不可用，将保持静音音频流（仍可听语音或打字）");
        } else {
            try {
                record.startRecording();
            } catch (Throwable error) {
                Log.w(TAG, "AudioRecord.startRecording failed", error);
                releaseRecord();
                postError("麦克风启动失败，将保持静音音频流");
            }
        }
        createTrack();
        captureThread = new Thread(this::captureLoop, "prism-live-audio-in");
        captureThread.setDaemon(true);
        captureThread.start();
        playbackThread = new Thread(this::playbackLoop, "prism-live-audio-out");
        playbackThread.setDaemon(true);
        playbackThread.start();
    }

    void stop() {
        if (!running) return;
        running = false;
        releaseRecord();
        synchronized (playbackLock) {
            playbackQueue.clear();
            queuedBytes = 0;
            playbackGeneration++;
            playbackLock.notifyAll();
        }
        AudioTrack t = track;
        track = null;
        if (t != null) {
            try {
                t.pause();
                t.flush();
                t.stop();
            } catch (Throwable ignored) {
            }
            try {
                t.release();
            } catch (Throwable ignored) {
            }
        }
        Thread ct = captureThread;
        captureThread = null;
        if (ct != null) ct.interrupt();
        Thread pt = playbackThread;
        playbackThread = null;
        if (pt != null) pt.interrupt();
    }

    /** Enqueues decoded 24 kHz PCM16 mono audio for playback. Thread-safe. */
    void playPcm(byte[] pcm) {
        if (!running || !playbackEnabled || pcm == null || pcm.length == 0) return;
        synchronized (playbackLock) {
            if (!running || !playbackEnabled) return;
            int cap = maxQueueBytes;
            byte[] chunk = pcm;
            if (cap > 0 && chunk.length > cap) {
                chunk = Arrays.copyOfRange(chunk, chunk.length - cap, chunk.length);
            }
            while (cap > 0 && queuedBytes + chunk.length > cap && !playbackQueue.isEmpty()) {
                byte[] dropped = playbackQueue.pollFirst();
                if (dropped != null) queuedBytes -= dropped.length;
            }
            if (queuedBytes < 0) queuedBytes = 0;
            playbackQueue.addLast(chunk);
            queuedBytes += chunk.length;
            playbackLock.notifyAll();
        }
    }

    /** Drops all queued audio and interrupts the current write (barge-in / local interrupt). */
    void flushPlayback() {
        synchronized (playbackLock) {
            playbackQueue.clear();
            queuedBytes = 0;
            playbackGeneration++;
            playbackLock.notifyAll();
        }
        AudioTrack t = track;
        if (t != null) {
            try {
                t.pause();
                t.flush();
            } catch (Throwable ignored) {
            }
        }
    }

    private void postError(String message) {
        main.post(() -> {
            if (running) {
                try {
                    listener.onAudioError(message);
                } catch (Throwable ignored) {
                }
            }
        });
    }

    // ------------------------------------------------------------------ capture

    private AudioRecord createRecord() {
        try {
            if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                    != PackageManager.PERMISSION_GRANTED) {
                return null;
            }
        } catch (Throwable ignored) {
            return null;
        }
        try {
            int min = AudioRecord.getMinBufferSize(INPUT_SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            int bufferBytes = Math.max(min > 0 ? min : CHUNK_BYTES * 2, CHUNK_BYTES * 2);
            int[] sources = new int[]{
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    MediaRecorder.AudioSource.MIC
            };
            AudioRecord r = null;
            for (int source : sources) {
                AudioRecord candidate = null;
                try {
                    candidate = new AudioRecord(source, INPUT_SAMPLE_RATE,
                            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufferBytes);
                    if (candidate.getState() == AudioRecord.STATE_INITIALIZED) {
                        r = candidate;
                        break;
                    }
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
            if (r == null) return null;
            try {
                if (AcousticEchoCanceler.isAvailable()) {
                    echoCanceler = AcousticEchoCanceler.create(r.getAudioSessionId());
                    if (echoCanceler != null) echoCanceler.setEnabled(true);
                }
            } catch (Throwable ignored) {
            }
            try {
                if (NoiseSuppressor.isAvailable()) {
                    noiseSuppressor = NoiseSuppressor.create(r.getAudioSessionId());
                    if (noiseSuppressor != null) noiseSuppressor.setEnabled(true);
                }
            } catch (Throwable ignored) {
            }
            return r;
        } catch (Throwable error) {
            Log.w(TAG, "Unable to create AudioRecord", error);
            return null;
        }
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
        try {
            if (echoCanceler != null) {
                echoCanceler.setEnabled(false);
                echoCanceler.release();
            }
        } catch (Throwable ignored) {
        }
        echoCanceler = null;
        try {
            if (noiseSuppressor != null) {
                noiseSuppressor.setEnabled(false);
                noiseSuppressor.release();
            }
        } catch (Throwable ignored) {
        }
        noiseSuppressor = null;
    }

    private void captureLoop() {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO);
        } catch (Throwable ignored) {
        }
        byte[] buffer = new byte[CHUNK_BYTES];
        byte[] silence = new byte[CHUNK_BYTES];
        while (running) {
            long startedAt = SystemClock.uptimeMillis();
            byte[] chunk = silence;
            AudioRecord r = record;
            if (r != null) {
                int read;
                try {
                    read = r.read(buffer, 0, CHUNK_BYTES);
                } catch (Throwable error) {
                    read = -1;
                }
                if (read > 0) {
                    if (read < CHUNK_BYTES) Arrays.fill(buffer, read, CHUNK_BYTES, (byte) 0);
                    if (!micMuted && !inputSuppressed) chunk = buffer;
                }
            }
            if (!running) break;
            try {
                listener.onInputChunk(chunk, CHUNK_BYTES);
            } catch (Throwable error) {
                Log.w(TAG, "Input chunk listener failed", error);
            }
            long elapsed = SystemClock.uptimeMillis() - startedAt;
            long remain = CHUNK_INTERVAL_MS - elapsed;
            if (r == null && remain < CHUNK_INTERVAL_MS - 10) remain = CHUNK_INTERVAL_MS;
            if (remain > 0) {
                try {
                    Thread.sleep(remain);
                } catch (InterruptedException interrupted) {
                    break;
                }
            }
        }
    }

    // ------------------------------------------------------------------ playback

    private void createTrack() {
        try {
            int min = AudioTrack.getMinBufferSize(OUTPUT_SAMPLE_RATE,
                    AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
            int bufferBytes = Math.max(min > 0 ? min : 0, 12_000);
            AudioAttributes attributes = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build();
            AudioFormat format = new AudioFormat.Builder()
                    .setSampleRate(OUTPUT_SAMPLE_RATE)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build();
            AudioTrack t = new AudioTrack.Builder()
                    .setAudioAttributes(attributes)
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(bufferBytes)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build();
            if (t.getState() != AudioTrack.STATE_INITIALIZED) {
                t.release();
                postError("扬声器播放初始化失败");
                return;
            }
            t.setVolume(playbackEnabled ? 1f : 0f);
            track = t;
        } catch (Throwable error) {
            Log.w(TAG, "Unable to create AudioTrack", error);
            postError("扬声器播放初始化失败");
        }
    }

    private void playbackLoop() {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO);
        } catch (Throwable ignored) {
        }
        while (true) {
            byte[] chunk;
            int generation;
            synchronized (playbackLock) {
                while (running && playbackQueue.isEmpty()) {
                    try {
                        playbackLock.wait(250L);
                    } catch (InterruptedException interrupted) {
                        if (!running) return;
                    }
                }
                if (!running && playbackQueue.isEmpty()) return;
                chunk = playbackQueue.pollFirst();
                if (chunk == null) continue;
                queuedBytes -= chunk.length;
                if (queuedBytes < 0) queuedBytes = 0;
                generation = playbackGeneration;
            }
            AudioTrack t = track;
            if (t == null || chunk == null) continue;
            if (!running || !playbackEnabled || generation != playbackGeneration) continue;
            try {
                if (t.getPlayState() != AudioTrack.PLAYSTATE_PLAYING) t.play();
                int offset = 0;
                while (offset < chunk.length && running && generation == playbackGeneration) {
                    int want = Math.min(MAX_WRITE_BYTES, chunk.length - offset);
                    int written = t.write(chunk, offset, want);
                    if (written <= 0) break;
                    offset += written;
                }
            } catch (Throwable error) {
                Log.w(TAG, "AudioTrack write failed", error);
            }
        }
    }
}
