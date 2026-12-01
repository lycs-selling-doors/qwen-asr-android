package dev.workspace.qwen.asr;

import ai.onnxruntime.OrtException;
import android.content.res.AssetManager;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.media.projection.MediaProjection;

import java.io.IOException;
import java.util.Arrays;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

final class LiveCapture implements AutoCloseable {
    interface Listener {
        void source(Pcm.Cue cue);
        void translated(Pcm.Cue cue);
        void status(String message);
        void finished();
    }

    private record Clip(long start, byte[] pcm) {}
    private final ArrayBlockingQueue<Clip> clips = new ArrayBlockingQueue<>(2);
    private final ArrayBlockingQueue<Pcm.Cue> pendingTranslations = new ArrayBlockingQueue<>(3);
    private final Inference engine;
    private final AudioRecord recorder;
    private final Listener listener;
    private final Thread reader;
    private final Thread recognizer;
    private final Thread translator;
    private volatile boolean recording = true;
    private volatile boolean reading = true;
    private volatile boolean closed;
    private volatile boolean recognizing = true;
    private int dropped;

    LiveCapture(android.content.Context context, Inference engine, MediaProjection projection, Listener listener)
            throws IOException {
        this.engine = engine;
        this.listener = listener;
        if (context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            throw new IOException("需要录音权限才能采集音频");
        }
        int min = AudioRecord.getMinBufferSize(Pcm.RATE, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT);
        if (min <= 0) throw new IOException("设备不支持 16 kHz 录音");
        AudioRecord.Builder builder = new AudioRecord.Builder()
                .setAudioFormat(new AudioFormat.Builder().setSampleRate(Pcm.RATE)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO).build())
                .setBufferSizeInBytes(Math.max(min * 2, 16_384));
        if (projection == null) {
            builder.setAudioSource(MediaRecorder.AudioSource.MIC);
        } else {
            builder.setAudioPlaybackCaptureConfig(new AudioPlaybackCaptureConfiguration.Builder(projection)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN).build());
        }
        recorder = builder.build();
        try {
            recorder.startRecording();
            if (recorder.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                throw new IOException("未能开始录音");
            }
        } catch (RuntimeException | IOException error) {
            recorder.release();
            throw error;
        }
        AssetManager assets = context.getAssets();
        reader = new Thread(() -> read(assets), "Caption audio capture");
        recognizer = new Thread(this::recognize, "Caption recognition");
        translator = engine.hasTranslation() ? new Thread(this::translate, "Caption translation") : null;
        reader.start();
        recognizer.start();
        if (translator != null) translator.start();
    }

    private void read(AssetManager assets) {
        try {
            SileroVad vad = openVad(assets);
            if (vad == null) {
                readFixed(0, new byte[0], 0);
            } else {
                Clip fallback = null;
                try (vad) {
                    fallback = readSpeech(vad);
                } catch (OrtException error) {
                    RuntimeLog.add("WARN", "音频", "", engine.modelId(), "Silero VAD 释放失败");
                }
                if (fallback != null && !closed) readFixed(fallback.start, fallback.pcm, fallback.pcm.length);
            }
        } finally {
            synchronized (recorder) {
                recorder.release();
                recording = false;
            }
            reading = false;
        }
    }

    private SileroVad openVad(AssetManager assets) {
        try (var stream = assets.open(SileroVad.ASSET)) {
            return new SileroVad(stream.readAllBytes());
        } catch (IOException | OrtException | RuntimeException | LinkageError error) {
            reportVadFallback(error);
            return null;
        }
    }

    private Clip readSpeech(SileroVad vad) {
        var segments = new LiveSpeechSegments((start, pcm) -> enqueue(new Clip(start, pcm)));
        byte[] frame = new byte[SileroVad.FRAME_BYTES];
        int used = 0;
        while (recording) {
            int count = readPcm(frame, used);
            if (count < 0) break;
            used += count;
            if (used < frame.length) continue;
            float probability;
            try {
                probability = vad.probability(frame);
            } catch (OrtException | RuntimeException | LinkageError error) {
                reportVadFallback(error);
                return closed ? null : new Clip(segments.finishForFallback(), frame);
            }
            segments.accept(frame, probability);
            used = 0;
        }
        if (!closed) segments.finish(frame, used);
        return null;
    }

    private void readFixed(long start, byte[] prefix, int used) {
        byte[] pcm = Arrays.copyOf(prefix, Pcm.RATE * 2 * 3);
        while (recording) {
            int count = readPcm(pcm, used);
            if (count < 0) break;
            used += count;
            if (used < pcm.length) continue;
            enqueueIfAudible(start, pcm);
            start += pcm.length / 2;
            pcm = new byte[pcm.length];
            used = 0;
        }
        if (!closed && (used >= Pcm.RATE / 4 || (prefix.length > 0 && used >= 2))) {
            enqueueIfAudible(start, Arrays.copyOf(pcm, used & ~1));
        }
    }

    private int readPcm(byte[] buffer, int offset) {
        int count = recorder.read(buffer, offset, Math.min(buffer.length - offset, 4096), AudioRecord.READ_BLOCKING);
        if (count < 0 && recording) listener.status("录音已中断，错误 " + count);
        return count;
    }

    private void reportVadFallback(Throwable error) {
        RuntimeLog.add("WARN", "音频", "", engine.modelId(),
                "Silero VAD 不可用，已切换到固定分段 · " + error.getClass().getSimpleName());
    }

    private void enqueueIfAudible(long start, byte[] pcm) {
        if (!Pcm.silent(pcm)) enqueue(new Clip(start, pcm));
    }

    private void enqueue(Clip clip) {
        if (closed) return;
        while (!clips.offer(clip)) {
            if (clips.poll() != null) {
                dropped++;
                RuntimeLog.add("WARN", "音频", "", engine.modelId(), "已丢弃片段 " + dropped);
                listener.status("推理跟不上输入，已跳过 " + dropped + " 个音频片段");
            }
        }
    }

    private void recognize() {
        try {
            while (!closed && (reading || !clips.isEmpty())) {
                Clip clip = clips.poll(250, TimeUnit.MILLISECONDS);
                if (clip == null) continue;
                try {
                    String source = engine.transcribe(clip.pcm, engine.source(), true);
                    if (source.isBlank() || closed) continue;
                    long start = Pcm.millis(clip.start);
                    long end = Pcm.millis(clip.start + clip.pcm.length / 2);
                    Pcm.Cue cue = new Pcm.Cue(start, end, source, "");
                    listener.source(cue);
                    if (translator != null && !pendingTranslations.offer(cue)) {
                        pendingTranslations.poll();
                        pendingTranslations.offer(cue);
                        listener.status("翻译跟不上输入，部分字幕只显示原文");
                    }
                } catch (Exception error) {
                    if (!closed) listener.status(error instanceof Inference.HttpError
                            ? error.getMessage() : "字幕处理失败（" + error.getClass().getSimpleName() + "）");
                }
            }
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        } finally {
            recognizing = false;
            if (translator == null) listener.finished();
        }
    }

    private void translate() {
        String previous = "";
        long previousEnd = -1;
        try {
            while (!closed && (recognizing || !pendingTranslations.isEmpty())) {
                Pcm.Cue cue = pendingTranslations.poll(250, TimeUnit.MILLISECONDS);
                if (cue == null) continue;
                try {
                    String neighbor = previousEnd >= 0 && cue.startMs() - previousEnd <= 3000 ? previous : "";
                    String text = engine.translateLive(cue, neighbor);
                    if (!closed && !text.isBlank()) {
                        listener.translated(new Pcm.Cue(cue.startMs(), cue.endMs(), cue.source(), text));
                    }
                } catch (Exception error) {
                    if (!closed) listener.status(error instanceof IOException
                            ? error.getMessage() : "部分字幕翻译失败");
                } finally {
                    previous = cue.source().substring(0, Math.min(256, cue.source().length()));
                    previousEnd = cue.endMs();
                }
            }
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        } finally {
            listener.finished();
        }
    }

    void stopInput() {
        synchronized (recorder) {
            if (!recording) return;
            recording = false;
            try { recorder.stop(); } catch (IllegalStateException ignored) {}
        }
    }

    @Override public void close() {
        closed = true;
        stopInput();
        recognizer.interrupt();
        if (translator != null) translator.interrupt();
        clips.clear();
        pendingTranslations.clear();
    }
}
