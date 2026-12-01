package dev.workspace.qwen.asr;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;

import java.nio.FloatBuffer;
import java.util.Map;

/** Stateful 16 kHz inference for the sherpa-onnx INT8 export. */
final class SileroVad implements AutoCloseable {
    static final String ASSET = "silero_vad.int8.onnx";
    static final int FRAME_SAMPLES = 512;
    static final int FRAME_BYTES = FRAME_SAMPLES * 2;
    private static final long[] AUDIO_SHAPE = {1, FRAME_SAMPLES};
    private static final long[] STATE_SHAPE = {2, 1, 64};

    private final OrtEnvironment environment = OrtEnvironment.getEnvironment();
    private final OrtSession session;
    private final float[] samples = new float[FRAME_SAMPLES];
    private final float[] hidden = new float[128];
    private final float[] cell = new float[128];

    SileroVad(byte[] model) throws OrtException {
        try (var options = new OrtSession.SessionOptions()) {
            options.setIntraOpNumThreads(1);
            options.setInterOpNumThreads(1);
            session = environment.createSession(model, options);
        }
    }

    float probability(byte[] pcm) throws OrtException {
        for (int i = 0; i < samples.length; i++) {
            int offset = 2 * i;
            short sample = (short) ((pcm[offset] & 0xff) | (pcm[offset + 1] << 8));
            samples[i] = sample / 32768f;
        }
        try (var input = OnnxTensor.createTensor(environment, FloatBuffer.wrap(samples), AUDIO_SHAPE);
             var h = OnnxTensor.createTensor(environment, FloatBuffer.wrap(hidden), STATE_SHAPE);
             var c = OnnxTensor.createTensor(environment, FloatBuffer.wrap(cell), STATE_SHAPE);
             var result = session.run(Map.of("x", input, "h", h, "c", c))) {
            output(result, "new_h").get(hidden);
            output(result, "new_c").get(cell);
            float probability = output(result, "prob").get();
            if (!Float.isFinite(probability)) throw new IllegalStateException("Silero VAD returned a non-finite value");
            return probability;
        }
    }

    private static FloatBuffer output(OrtSession.Result result, String name) {
        return ((OnnxTensor) result.get(name).orElseThrow()).getFloatBuffer();
    }

    @Override public void close() throws OrtException {
        session.close();
    }
}
