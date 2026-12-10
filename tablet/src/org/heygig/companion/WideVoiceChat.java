package org.heygig.companion;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaPlayer;
import android.media.MediaRecorder;
import android.os.SystemClock;
import android.util.Base64;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.json.JSONArray;
import org.json.JSONObject;

/** Turn-based local microphone chat sharing the same conversation as Android Home. */
final class WideVoiceChat {
    private static final int RATE = 16000;
    private static final int CHUNK = 320;
    private static final String CONVERSATION = "hey-gig-shared";

    interface Connection {
        HttpURLConnection open(String path) throws IOException;
    }

    interface Display {
        void status(boolean running, String message);
        void review(String text, boolean canDecide);
        void reply(String text);
    }

    private final Activity activity;
    private final Connection connection;
    private final Display display;
    private final ExecutorService voiceWorker = Executors.newSingleThreadExecutor();
    private volatile String microphoneEpoch;
    private volatile boolean microphonePaused = true;
    private volatile int generation;
    private volatile boolean running;
    private volatile boolean closed;
    private volatile JSONObject reviewed;
    private volatile long reviewChecked;
    private volatile boolean submittingDecision;

    WideVoiceChat(Activity activity, Connection connection, Display display) {
        this.activity = activity;
        this.connection = connection;
        this.display = display;
    }

    boolean isRunning() { return running; }

    void refresh(JSONObject privacy) throws Exception {
        if (closed) return;
        String next = privacy.getString("microphone_epoch");
        boolean muted = privacy.getBoolean("microphone_paused");
        boolean changed = microphoneEpoch != null && !microphoneEpoch.equals(next);
        microphoneEpoch = next;
        microphonePaused = muted;
        if (running && (muted || changed)) {
            activity.runOnUiThread(() -> stop("Microphone muted"));
            return;
        }
        if (running && SystemClock.elapsedRealtime() - reviewChecked >= 3000) {
            try { loadReview(); } catch (Exception ignored) { /* Retry while the camera remains live. */ }
        }
    }

    private void loadReview() throws Exception {
        reviewChecked = SystemClock.elapsedRealtime();
        int current = generation;
        JSONObject result = request("/voice/approvals", null, null, null, null);
        JSONArray items = result.getJSONArray("items");
        int total = result.getInt("total");
        activity.runOnUiThread(() -> {
            if (!active(current)) return;
            JSONObject item = items.optJSONObject(0);
            String label = item == null ? "" : item.optString("label");
            if (total == 1 && !label.isEmpty() && label.length() <= 140) {
                reviewed = result;
                display.review(label + " · Say “approve” or “deny”.", !submittingDecision);
            } else {
                reviewed = null;
                display.review(total > 0 ? "Open Hey GIG Home to review the pending approvals." : "", false);
            }
        });
    }

    void toggle() {
        if (running) {
            stop("Voice chat ended");
            return;
        }
        if (microphonePaused || microphoneEpoch == null) {
            display.status(false, "Unmute the microphone on Hey GIG first.");
            return;
        }
        if (activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return;
        }
        running = true;
        int current = ++generation;
        display.status(true, "Opening microphone…");
        voiceWorker.execute(() -> converse(current));
    }

    void stop(String message) {
        generation++;
        running = false;
        reviewed = null;
        submittingDecision = false;
        display.status(false, message);
        display.review("", false);
    }

    void close() {
        closed = true;
        stop("");
        voiceWorker.shutdownNow();
    }

    private boolean active(int current) {
        return running && !closed && current == generation && !microphonePaused;
    }

    private void status(int current, String message) {
        activity.runOnUiThread(() -> {
            if (active(current)) display.status(true, message);
        });
    }

    void decide(String decision) {
        JSONObject review = reviewed;
        if (!running || review == null || review.optInt("total") != 1 || submittingDecision) return;
        int current = generation;
        String context = review.optString("context");
        submittingDecision = true;
        display.review("Recording decision…", false);
        // Use a separate request so a waiting microphone cannot block a tap.
        new Thread(() -> {
            try {
                JSONObject body = new JSONObject().put("context", context).put("decision", decision);
                JSONObject result = request("/voice/approvals", body.toString().getBytes(StandardCharsets.UTF_8),
                                            "application/json", null, null);
                activity.runOnUiThread(() -> {
                    if (active(current)) display.reply(result.optString("answer"));
                });
            } catch (Exception error) {
                status(current, "Decision unavailable. Review the request on Home.");
            } finally {
                if (active(current)) {
                    submittingDecision = false;
                    try { loadReview(); } catch (Exception ignored) { /* Retry on the next poll. */ }
                }
            }
        }, "gig-wide-approval").start();
    }

    private void converse(int current) {
        try {
            try { loadReview(); } catch (Exception ignored) { /* Voice works without an approval review. */ }
            while (active(current)) {
                status(current, "Listening…");
                Recording clip = record(current);
                if (clip == null || !active(current)) break;
                status(current, "Thinking…");
                String epoch = microphoneEpoch;
                JSONObject result = request("/assistant/tablet-voice", clip.wav, "audio/wav", epoch, clip.approvalContext);
                if (!active(current) || !epoch.equals(microphoneEpoch)) break;
                activity.runOnUiThread(() -> {
                    if (active(current)) display.reply(result.optString("answer"));
                });
                try { loadReview(); } catch (Exception ignored) { /* Refresh again on the next poll. */ }
                if (active(current) && result.has("audio")) {
                    status(current, "Speaking…");
                    play(current, result.getString("audio"));
                }
            }
        } catch (Exception error) {
            activity.runOnUiThread(() -> {
                if (active(current)) stop("Voice unavailable. Check the microphone and backend.");
            });
        }
    }

    private static final class Recording {
        final byte[] wav;
        final String approvalContext;

        Recording(byte[] wav, String approvalContext) {
            this.wav = wav;
            this.approvalContext = approvalContext;
        }
    }

    private Recording record(int current) throws IOException {
        int minimum = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        if (minimum <= 0) throw new IOException("No compatible audio input");
        AudioRecord input = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, Math.max(minimum, 3200));
        ArrayDeque<byte[]> preroll = new ArrayDeque<>();
        ByteArrayOutputStream pcm = null;
        String context = null;
        int loud = 0;
        int quiet = 0;
        int spokenChunks = 0;
        try {
            if (input.getState() != AudioRecord.STATE_INITIALIZED) throw new IOException("Microphone unavailable");
            input.startRecording();
            short[] samples = new short[CHUNK];
            while (active(current)) {
                int count = input.read(samples, 0, samples.length, AudioRecord.READ_BLOCKING);
                if (count <= 0) throw new IOException("Microphone read failed");
                ByteBuffer chunk = ByteBuffer.allocate(count * 2).order(ByteOrder.LITTLE_ENDIAN);
                double squares = 0;
                for (int index = 0; index < count; index++) {
                    chunk.putShort(samples[index]);
                    squares += samples[index] * (double) samples[index];
                }
                boolean speaking = Math.sqrt(squares / count) >= 460;
                loud = speaking ? loud + 1 : 0;
                if (pcm == null) {
                    preroll.addLast(chunk.array());
                    if (preroll.size() > 12) preroll.removeFirst();
                    if (loud < 4) continue;
                    JSONObject shown = reviewed;
                    context = shown == null ? null : shown.optString("context", null);
                    pcm = new ByteArrayOutputStream();
                    for (byte[] bytes : preroll) pcm.write(bytes);
                    preroll.clear();
                    spokenChunks = loud;
                    quiet = 0;
                } else {
                    pcm.write(chunk.array());
                    spokenChunks += speaking ? 1 : 0;
                    quiet = speaking ? 0 : quiet + 1;
                    if (quiet < 32 && pcm.size() < RATE * 2 * 7) continue;
                    if (spokenChunks >= 9) return new Recording(wave(pcm.toByteArray()), context);
                    pcm = null;
                    loud = quiet = spokenChunks = 0;
                }
            }
            return null;
        } finally {
            if (input.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) input.stop();
            input.release();
        }
    }

    private static byte[] wave(byte[] pcm) {
        ByteBuffer wav = ByteBuffer.allocate(44 + pcm.length).order(ByteOrder.LITTLE_ENDIAN);
        wav.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(36 + pcm.length)
            .put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII)).putInt(16).putShort((short) 1)
            .putShort((short) 1).putInt(RATE).putInt(RATE * 2).putShort((short) 2).putShort((short) 16)
            .put("data".getBytes(StandardCharsets.US_ASCII)).putInt(pcm.length).put(pcm);
        return wav.array();
    }

    private JSONObject request(String path, byte[] body, String kind, String epoch, String context) throws Exception {
        HttpURLConnection http = connection.open(path);
        try {
            http.setRequestProperty("X-GIG-Conversation", CONVERSATION);
            if (epoch != null) http.setRequestProperty("X-GIG-Privacy-Epoch", epoch);
            if (context != null) http.setRequestProperty("X-GIG-Approval-Context", context);
            if (body != null) {
                http.setReadTimeout(45000);
                http.setRequestMethod("POST");
                http.setRequestProperty("Content-Type", kind);
                if (epoch != null) http.setRequestProperty("X-GIG-Voice-View", "scene");
                http.setDoOutput(true);
                http.setFixedLengthStreamingMode(body.length);
                try (OutputStream output = http.getOutputStream()) { output.write(body); }
            }
            return new JSONObject(WideCameraActivity.read(http, 2 * 1024 * 1024));
        } finally {
            http.disconnect();
        }
    }

    private void play(int current, String encoded) throws Exception {
        File file = File.createTempFile("gig-voice-", ".wav", activity.getCacheDir());
        MediaPlayer player = new MediaPlayer();
        try {
            try (java.io.FileOutputStream output = new java.io.FileOutputStream(file)) {
                output.write(Base64.decode(encoded, Base64.DEFAULT));
            }
            try (java.io.FileInputStream input = new java.io.FileInputStream(file)) {
                player.setDataSource(input.getFD());
            }
            player.setAudioAttributes(new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANT).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build());
            player.prepare();
            if (!active(current)) return;
            player.start();
            while (active(current) && player.isPlaying()) Thread.sleep(40);
        } finally {
            player.release();
            file.delete();
        }
    }
}
