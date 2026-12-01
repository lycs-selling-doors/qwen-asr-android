package dev.workspace.qwen.asr;

import androidx.test.platform.app.InstrumentationRegistry;
import org.json.JSONObject;
import org.junit.Test;
import okhttp3.MediaType;
import okhttp3.MultipartBody;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;

import java.io.File;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

public final class GatewayDeviceTest {
    @Test public void gatewayContractsAndRebind() throws Exception {
        var context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        var client = new OkHttpClient.Builder().proxy(java.net.Proxy.NO_PROXY)
                .readTimeout(120, TimeUnit.SECONDS).build();
        int port = port();
        var policy = AccessPolicy.parse(port, "", AccessPolicy.Mode.LOCAL, "", true, true, "qwen3-asr-flash");
        try (var wire = new Wire(context, () -> null, policy)) {
            String base = "http://127.0.0.1:" + port;
            String openai = "Bearer " + Secrets.get(context, "openaiKey", true);
            String dash = "Bearer " + Secrets.get(context, "dashKey", true);

            assertEquals(401, get(client, base + "/v1/models", "Bearer invalid").code);
            assertEquals(200, get(client, base + "/v1/models", openai).code);
            assertEquals(400, post(client, base + AudioApi.DASH_PATH, dash, json("{}")).code);
            assertEquals(400, post(client, base + "/v1/audio/transcriptions", openai, json("{}")).code);
            assertEquals(404, post(client, base + "/v1/audio/transcriptions", openai,
                    multipart("unknown-model", new byte[]{1})).code);

            try (var reserved = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
                var blocked = AccessPolicy.parse(reserved.getLocalPort(), "", AccessPolicy.Mode.LOCAL,
                        "", true, true, "");
                assertThrows(java.io.IOException.class, () -> wire.rebind(blocked));
                assertEquals(200, get(client, base + "/v1/models", openai).code);
            }
            wire.rebind(AccessPolicy.parse(port, "", AccessPolicy.Mode.LOCAL, "", false, true, ""));
            assertEquals(404, get(client, base + "/v1/models", openai).code);
            assertEquals(400, post(client, base + AudioApi.DASH_PATH, dash, json("{}")).code);
        }
    }

    @Test public void onDeviceShortAudio() throws Exception {
        String backend = InstrumentationRegistry.getArguments().getString("backend");
        org.junit.Assume.assumeTrue(backend != null && List.of("CPU", "HTP0").contains(backend));
        var context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        var models = new Models(context);
        models.migrateLegacy();
        String modelId = InstrumentationRegistry.getArguments().getString("model", Models.LARGE.id());
        assertNotNull(models.selected(modelId));
        var config = new Inference.Config("", "", "", "", "en", "简体中文", "off", modelId,
                new NativeRuntime.Tuning(backend, 6, 512, 2048, 256, 99));
        try (var inference = new Inference(context, config); var audio = context.getAssets().open("probe-en.pcm")) {
            inference.awaitReady();
            byte[] pcm = Wire.readBounded(audio, 320_000);
            String result = inference.transcribe(pcm, "en", false);
            assertTrue(result.toLowerCase(java.util.Locale.ROOT).contains("speech"));
            assertTrue(inference.backend().contains(backend));
            System.out.println("Verified backend: " + inference.backend());
            var client = new OkHttpClient.Builder().proxy(java.net.Proxy.NO_PROXY)
                    .readTimeout(120, TimeUnit.SECONDS).build();
            int port = port();
            var policy = AccessPolicy.parse(port, "", AccessPolicy.Mode.LOCAL, "", true, true, "qwen3-asr-flash");
            try (var wire = new Wire(context, () -> inference, policy)) {
                var base = "http://127.0.0.1:" + port;
                var openai = "Bearer " + Secrets.get(context, "openaiKey", true);
                byte[] wav = Pcm.wav(pcm);
                Reply response = post(client, base + "/v1/audio/transcriptions", openai, multipart(inference.modelId(), wav));
                assertEquals(200, response.code);
                assertTrue(new JSONObject(response.body).getString("text").toLowerCase(java.util.Locale.ROOT).contains("speech"));

                var dash = "Bearer " + Secrets.get(context, "dashKey", true);
                var request = new JSONObject().put("model", "qwen3-asr-flash")
                        .put("input", new JSONObject().put("messages", new org.json.JSONArray()
                                .put(new JSONObject().put("role", "user").put("content", new org.json.JSONArray()
                                        .put(new JSONObject().put("audio", "data:audio/wav;base64,"
                                                + java.util.Base64.getEncoder().encodeToString(wav)))))))
                        .put("parameters", new JSONObject().put("asr_options", new JSONObject().put("language", "en")));
                var reply = post(client, base + AudioApi.DASH_PATH, dash, json(request.toString()));
                assertEquals(200, reply.code);
                assertTrue(new JSONObject(reply.body).getJSONObject("output").getJSONArray("choices")
                        .getJSONObject(0).getJSONObject("message").getJSONArray("content").getJSONObject(0)
                        .getString("text").toLowerCase(java.util.Locale.ROOT).contains("speech"));
            }
        }
    }

    @Test public void downloadSmallModelOnWifi() throws Exception {
        org.junit.Assume.assumeTrue("true".equals(InstrumentationRegistry.getArguments().getString("downloadSmall")));
        var context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        var models = new Models(context);
        var last = new java.util.concurrent.atomic.AtomicLong(-1);
        models.install(Models.SMALL, null, null, false, progress -> {
            long portion = progress.bytes() * 10 / progress.total();
            if (last.getAndSet(portion) == portion) return;
            var status = new android.os.Bundle();
            status.putString("stream", "Downloaded " + progress.bytes() + "/" + progress.total() + " bytes\n");
            InstrumentationRegistry.getInstrumentation().sendStatus(2, status);
        });
        assertNotNull(models.installed(Models.SMALL));
    }

    @Test public void recognizeSpeechNearEndOfLongWav() throws Exception {
        org.junit.Assume.assumeTrue("true".equals(InstrumentationRegistry.getArguments().getString("longAudio")));
        var context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        var config = new Inference.Config("", "", "", "", "en", "简体中文", "off", Models.SMALL.id(),
                new NativeRuntime.Tuning("CPU", 6, 512, 2048, 256, 99));
        File audio = File.createTempFile("long-wav-", ".wav", context.getCacheDir());
        try (var probe = context.getAssets().open("probe-en.pcm"); var engine = new Inference(context, config)) {
            var speech = Wire.readBounded(probe, 320_000);
            int durationSeconds = 6 * 60 + 12;
            int speechOffsetSeconds = 6 * 60 + 1;
            int dataBytes = durationSeconds * Pcm.RATE * 2;
            var header = java.nio.ByteBuffer.wrap(Pcm.wav(new byte[0])).order(java.nio.ByteOrder.LITTLE_ENDIAN);
            header.putInt(4, 36 + dataBytes).putInt(40, dataBytes);
            try (var wav = new java.io.RandomAccessFile(audio, "rw")) {
                wav.write(header.array());
                wav.setLength(44L + dataBytes);
                wav.seek(44L + speechOffsetSeconds * Pcm.RATE * 2L);
                wav.write(speech);
            }
            engine.awaitReady();
            var recognized = new java.util.ArrayList<Pcm.Cue>();
            long[] decodedSamples = {0};
            Pcm.decode(audio, 8, "auto", () -> {}, (start, pcm) -> {
                assertEquals(decodedSamples[0], start);
                decodedSamples[0] = start + pcm.length / 2;
                if (!Pcm.silent(pcm)) recognized.add(new Pcm.Cue(Pcm.millis(start), Pcm.millis(decodedSamples[0]),
                        engine.transcribe(pcm), ""));
            });
            assertEquals((long) durationSeconds * Pcm.RATE, decodedSamples[0]);
            assertEquals(1, recognized.size());
            assertEquals(360_000L, recognized.get(0).startMs());
            assertTrue(recognized.get(0).source().toLowerCase(java.util.Locale.ROOT).contains("speech"));
            try (var translator = new Translator.Offline()) {
                assertThrows(Translator.LanguageUndetermined.class,
                        () -> translator.translate(new Translator.Request(0, "…", "", "auto", "en"), 15000));
                assertEquals("…", translator.translate(new Translator.Request(0, "…",
                        "Today we are testing speech recognition in English.", "auto", "en"), 15000));
            }
        } finally {
            java.nio.file.Files.deleteIfExists(audio.toPath());
        }
    }

    @Test public void importSmallModel() throws Exception {
        org.junit.Assume.assumeTrue("true".equals(InstrumentationRegistry.getArguments().getString("importSmall")));
        var context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        var models = new Models(context);
        var main = new java.io.File(context.getCacheDir(), "handoff-light-main.gguf");
        var projector = new java.io.File(context.getCacheDir(), "handoff-light-mmproj.gguf");
        try {
            models.install(Models.SMALL, android.net.Uri.fromFile(main), android.net.Uri.fromFile(projector),
                    false, progress -> {});
            assertNotNull(models.installed(Models.SMALL));
        } finally {
            java.nio.file.Files.deleteIfExists(main.toPath());
            java.nio.file.Files.deleteIfExists(projector.toPath());
        }
    }

    @Test public void serveSdkFixtures() throws Exception {
        String portValue = InstrumentationRegistry.getArguments().getString("sdkPort");
        org.junit.Assume.assumeNotNull(portValue);
        int port = Integer.parseInt(portValue);
        var context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        var config = new Inference.Config("", "", "", "", "en", "简体中文", "off", Models.LARGE.id(),
                new NativeRuntime.Tuning("CPU", 6, 512, 2048, 256, 99));
        var policy = AccessPolicy.parse(port, "", AccessPolicy.Mode.LOCAL, "", true, true, "qwen3-asr-flash");
        try (var engine = new Inference(context, config)) {
            engine.awaitReady();
            try (var wire = new Wire(context, () -> engine, policy,
                    new Wire.Authentication("fixture-openai", "fixture-dash"))) {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(100);
                while (System.nanoTime() < deadline && (wire.requests() < 4 || wire.busy())) Thread.sleep(100);
                assertTrue("SDK smoke client did not complete requests", wire.requests() >= 4 && !wire.busy());
            }
        }
    }

    @Test public void translateWithInstalledPackages() throws Exception {
        org.junit.Assume.assumeTrue("true".equals(InstrumentationRegistry.getArguments().getString("offline")));
        var manager = com.google.mlkit.common.model.RemoteModelManager.getInstance();
        var conditions = new com.google.mlkit.common.model.DownloadConditions.Builder().requireWifi().build();
        for (String language : List.of("ja", "zh")) {
            if (Translator.Offline.installed().contains(language)) continue;
            var model = new com.google.mlkit.nl.translate.TranslateRemoteModel.Builder(language).build();
            com.google.android.gms.tasks.Tasks.await(manager.download(model, conditions), 40, TimeUnit.SECONDS);
        }
        try (var translator = new Translator.Offline()) {
            String english = "Hello. The weather is nice today.";
            String japanese = "こんにちは。今日はいい天気ですね。";
            String first = translator.translate(new Translator.Request(0, english, "", "en", "zh"), 15000);
            String second = translator.translate(new Translator.Request(3000, japanese, "", "ja", "zh"), 15000);
            String subtitle = Pcm.srt(List.of(new Pcm.Cue(0, 3000, english, first),
                    new Pcm.Cue(3000, 6000, japanese, second)));
            assertTrue(first.codePoints().anyMatch(cp -> Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN));
            assertTrue(second.codePoints().anyMatch(cp -> Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN));
            assertTrue(subtitle.contains("00:00:03,000 --> 00:00:06,000") && subtitle.contains(second));
        }
    }

    private static int port() throws Exception {
        try (var socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) { return socket.getLocalPort(); }
    }

    private static RequestBody json(String value) { return RequestBody.create(value, MediaType.get("application/json")); }

    private static RequestBody multipart(String model, byte[] bytes) {
        return new MultipartBody.Builder().setType(MultipartBody.FORM)
                .addFormDataPart("model", model)
                .addFormDataPart("language", "en")
                .addFormDataPart("file", "probe.wav", RequestBody.create(bytes, MediaType.get("audio/wav"))).build();
    }

    private record Reply(int code, String body) {}

    private static Reply get(OkHttpClient client, String url, String auth) throws Exception {
        return execute(client, new Request.Builder().url(url).header("Authorization", auth).build());
    }

    private static Reply post(OkHttpClient client, String url, String auth, RequestBody body) throws Exception {
        return execute(client, new Request.Builder().url(url).header("Authorization", auth).post(body).build());
    }

    private static Reply execute(OkHttpClient client, Request request) throws Exception {
        try (var response = client.newCall(request).execute()) {
            return new Reply(response.code(), response.body().string());
        }
    }
}
