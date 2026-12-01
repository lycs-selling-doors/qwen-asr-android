package dev.workspace.qwen.asr;

import java.util.Arrays;

final class LiveSpeechSegments {
    private static final int FRAME_BYTES = SileroVad.FRAME_BYTES;
    private static final int MAX_BYTES = (Pcm.RATE * 3 / SileroVad.FRAME_SAMPLES) * FRAME_BYTES;
    private static final int PRE_ROLL_BYTES = 6 * FRAME_BYTES; // 192 ms
    private static final int POST_ROLL_BYTES = 5 * FRAME_BYTES; // 160 ms
    private static final int END_SILENCE_FRAMES = 10; // 320 ms
    private static final float START_THRESHOLD = 0.5f;
    private static final float CONTINUE_THRESHOLD = 0.35f;

    interface Output { void accept(long startSample, byte[] pcm); }

    private final Output output;
    private final byte[] pcm = new byte[MAX_BYTES];
    private long nextSample;
    private int used;
    private int startFrames;
    private int quietFrames;
    private int lastSpeechEnd;
    private boolean speaking;

    LiveSpeechSegments(Output output) {
        this.output = output;
    }

    void accept(byte[] frame, float probability) {
        System.arraycopy(frame, 0, pcm, used, FRAME_BYTES);
        used += FRAME_BYTES;
        nextSample += SileroVad.FRAME_SAMPLES;

        if (!speaking) {
            startFrames = probability >= START_THRESHOLD ? startFrames + 1 : 0;
            if (startFrames < 2) {
                keepTail(PRE_ROLL_BYTES + startFrames * FRAME_BYTES);
                return;
            }
            speaking = true;
        }

        if (probability >= CONTINUE_THRESHOLD) {
            lastSpeechEnd = used;
            quietFrames = 0;
        } else {
            quietFrames++;
        }

        if (quietFrames == END_SILENCE_FRAMES) {
            int emitted = emitSpeech();
            keepTail(Math.min(PRE_ROLL_BYTES, used - emitted));
            startFrames = quietFrames = lastSpeechEnd = 0;
            speaking = false;
        } else if (used == pcm.length) {
            emitSpeech();
            used = lastSpeechEnd = 0;
        }
    }

    void finish(byte[] frame, int length) {
        // At a manual stop the final, incomplete frame has no VAD score.
        if (speaking && quietFrames == 0 && length >= 2) {
            int bytes = length & ~1;
            System.arraycopy(frame, 0, pcm, used, bytes);
            used += bytes;
            nextSample += bytes / 2;
            lastSpeechEnd = used;
        }
        emitSpeech();
    }

    long finishForFallback() {
        // Keep the pending PCM when switching to fixed windows after a runtime failure.
        if (used > 0) output.accept(nextSample - used / 2, Arrays.copyOf(pcm, used));
        return nextSample;
    }

    private int emitSpeech() {
        if (lastSpeechEnd == 0) return 0;
        int bytes = Math.min(used, lastSpeechEnd + POST_ROLL_BYTES);
        output.accept(nextSample - used / 2, Arrays.copyOf(pcm, bytes));
        return bytes;
    }

    private void keepTail(int bytes) {
        if (used <= bytes) return;
        System.arraycopy(pcm, used - bytes, pcm, 0, bytes);
        used = bytes;
    }
}
