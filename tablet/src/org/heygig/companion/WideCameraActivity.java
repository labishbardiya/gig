package org.heygig.companion;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Handler;
import android.util.Log;
import android.view.Gravity;
import android.view.Surface;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.view.SurfaceHolder;
import android.view.WindowManager;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONObject;
import org.webrtc.*;

public final class WideCameraActivity extends Activity {
    private static final String TAG = "GigWideCamera";
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor();
    private final AtomicBoolean offered = new AtomicBoolean();
    private final Handler main = new Handler(android.os.Looper.getMainLooper());
    private EglBase egl;
    private SurfaceViewRenderer renderer;
    private PeerConnectionFactory factory;
    private PeerConnection peer;
    private VideoTrack track;
    private TextView status;
    private WideVoiceChat voice;
    private static final int WIDE_MICROPHONE = 120;
    private String origin;
    private String token;
    private String cameraEpoch;
    private volatile boolean closed;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        origin = getIntent().getStringExtra("backend");
        token = getIntent().getStringExtra("token");
        if (origin == null || token == null) {
            finish();
            return;
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        WindowManager.LayoutParams window = getWindow().getAttributes();
        window.preferredRefreshRate = 60;
        getWindow().setAttributes(window);
        egl = EglBase.create();
        renderer = new SurfaceViewRenderer(this);
        renderer.init(egl.getEglBaseContext(), new RendererCommon.RendererEvents() {
            public void onFirstFrameRendered() {
                main.post(() -> status.setText("Wide camera · Live"));
            }
            public void onFrameResolutionChanged(int width, int height, int rotation) {}
        });
        renderer.setEnableHardwareScaler(true);
        renderer.getHolder().addCallback(new SurfaceHolder.Callback() {
            public void surfaceCreated(SurfaceHolder holder) {
                if (android.os.Build.VERSION.SDK_INT >= 30) {
                    holder.getSurface().setFrameRate(60, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE);
                }
            }
            public void surfaceChanged(SurfaceHolder h, int f, int w, int y) {}
            public void surfaceDestroyed(SurfaceHolder h) {}
        });
        FrameLayout layout = new FrameLayout(this);
        layout.setBackgroundColor(android.graphics.Color.BLACK);
        layout.addView(renderer);
        status = new TextView(this);
        status.setText("Connecting to wide camera…");
        status.setBackgroundColor(0xDD211A17);
        status.setTextColor(android.graphics.Color.WHITE);
        status.setPadding(20, 12, 20, 12);
        status.setAccessibilityLiveRegion(android.view.View.ACCESSIBILITY_LIVE_REGION_POLITE);
        layout.addView(status, new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.END));
        Button back = new Button(this);
        back.setText("Back to Hey GIG");
        back.setOnClickListener(button -> finish());
        layout.addView(back, new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.START));
        LinearLayout voicePanel = new LinearLayout(this);
        voicePanel.setOrientation(LinearLayout.VERTICAL);
        voicePanel.setBackgroundColor(0xEE211A17);
        voicePanel.setPadding(18, 8, 18, 10);
        layout.addView(voicePanel, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
        LinearLayout voiceControls = new LinearLayout(this);
        voiceControls.setGravity(Gravity.CENTER_VERTICAL);
        voicePanel.addView(voiceControls);
        Button voiceButton = new Button(this);
        voiceButton.setText("Voice chat");
        voiceControls.addView(voiceButton);
        TextView voiceState = voiceLabel(voiceControls);
        TextView reply = voiceLabel(voicePanel);
        TextView review = voiceLabel(voicePanel);
        LinearLayout approvalButtons = new LinearLayout(this);
        voicePanel.addView(approvalButtons);
        approvalButtons.setVisibility(android.view.View.GONE);
        Button approve = new Button(this);
        approve.setText("Approve");
        approvalButtons.addView(approve);
        Button deny = new Button(this);
        deny.setText("Deny");
        approvalButtons.addView(deny);
        voice = new WideVoiceChat(this, this::connect, new WideVoiceChat.Display() {
            public void status(boolean running, String message) {
                voiceButton.setText(running ? "End voice chat" : "Voice chat");
                showVoiceLabel(voiceState, message);
                if (!running) showVoiceLabel(reply, "");
            }
            public void review(String text, boolean canDecide) {
                showVoiceLabel(review, text);
                approvalButtons.setVisibility(canDecide ? android.view.View.VISIBLE : android.view.View.GONE);
            }
            public void reply(String message) { showVoiceLabel(reply, message); }
        });
        voiceButton.setOnClickListener(button -> {
            if (!voice.isRunning() && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, WIDE_MICROPHONE);
            } else voice.toggle();
        });
        approve.setOnClickListener(button -> voice.decide("approve"));
        deny.setOnClickListener(button -> voice.decide("deny"));
        setContentView(layout);
        PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions
            .builder(this).setEnableInternalTracer(false).createInitializationOptions());
        factory = PeerConnectionFactory.builder()
            .setVideoDecoderFactory(new DefaultVideoDecoderFactory(egl.getEglBaseContext()))
            .createPeerConnectionFactory();
        PeerConnection.RTCConfiguration config =
            new PeerConnection.RTCConfiguration(Collections.emptyList());
        config.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN;
        peer = factory.createPeerConnection(config, new Observer());
        peer.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO,
            new RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY));
        peer.createOffer(new Sdp() {
            @Override public void onCreateSuccess(SessionDescription offer) {
                peer.setLocalDescription(new Sdp(), offer);
            }
        }, new MediaConstraints());
        worker.scheduleWithFixedDelay(this::checkPrivacy, 1, 1, TimeUnit.SECONDS);
        main.postDelayed(() -> {
            if (!offered.get() && !closed) fail("Wide camera connection timed out.");
        }, 8000);
    }

    private static TextView voiceLabel(LinearLayout parent) {
        TextView label = new TextView(parent.getContext());
        label.setTextColor(android.graphics.Color.WHITE);
        label.setPadding(12, 4, 12, 4);
        label.setMaxLines(3);
        label.setEllipsize(android.text.TextUtils.TruncateAt.END);
        label.setAccessibilityLiveRegion(android.view.View.ACCESSIBILITY_LIVE_REGION_POLITE);
        label.setVisibility(android.view.View.GONE);
        parent.addView(label);
        return label;
    }

    private static void showVoiceLabel(TextView label, String message) {
        if (!message.contentEquals(label.getText())) label.setText(message);
        label.setVisibility(message.isEmpty() ? android.view.View.GONE : android.view.View.VISIBLE);
    }

    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] result) {
        super.onRequestPermissionsResult(request, permissions, result);
        if (request != WIDE_MICROPHONE || voice == null) return;
        if (result.length > 0 && result[0] == PackageManager.PERMISSION_GRANTED) voice.toggle();
        else android.widget.Toast.makeText(this, "Microphone permission is required for voice chat.",
                                           android.widget.Toast.LENGTH_SHORT).show();
    }

    private HttpURLConnection connect(String path) throws java.io.IOException {
        HttpURLConnection http = (HttpURLConnection) new URL(origin + path).openConnection();
        http.setConnectTimeout(2000);
        http.setReadTimeout(3000);
        http.setInstanceFollowRedirects(false);
        http.setRequestProperty("Authorization", "Bearer " + token);
        return http;
    }

    static String read(HttpURLConnection http, int limit) throws java.io.IOException {
        try (java.io.InputStream input = http.getInputStream()) {
            java.io.ByteArrayOutputStream body = new java.io.ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            for (int count; (count = input.read(buffer)) != -1;) {
                if (body.size() + count > limit) throw new java.io.IOException("Response too large");
                body.write(buffer, 0, count);
            }
            return new String(body.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private void checkPrivacy() {
        if (closed) return;
        HttpURLConnection http = null;
        try {
            http = connect("/privacy");
            JSONObject privacy = new JSONObject(read(http, 65536));
            String epoch = privacy.getString("camera_epoch");
            if (privacy.getBoolean("camera_paused") || (cameraEpoch != null && !cameraEpoch.equals(epoch))) {
                main.post(this::finish);
            } else {
                cameraEpoch = epoch;
                if (voice != null) voice.refresh(privacy);
            }
        } catch (Exception error) {
            fail("Wide camera disconnected.");
        } finally {
            if (http != null) http.disconnect();
        }
    }

    private void fail(String message) {
        main.post(() -> {
            if (closed) return;
            android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_SHORT).show();
            finish();
        });
    }

    private void sendOffer() {
        if (closed || !offered.compareAndSet(false, true)) return;
        worker.execute(() -> {
            HttpURLConnection http = null;
            try {
                http = connect("/camera/scene/whep");
                http.setReadTimeout(5000);
                http.setRequestMethod("POST");
                http.setRequestProperty("Content-Type", "application/sdp");
                http.setDoOutput(true);
                byte[] offer = peer.getLocalDescription().description.getBytes(StandardCharsets.UTF_8);
                try (java.io.OutputStream output = http.getOutputStream()) { output.write(offer); }
                if (http.getResponseCode() != 201) throw new java.io.IOException("WHEP " + http.getResponseCode());
                String answer = read(http, 65536);
                if (!closed) peer.setRemoteDescription(new Sdp(),
                    new SessionDescription(SessionDescription.Type.ANSWER, answer));
            } catch (Exception error) {
                if (!closed) Log.w(TAG, "WebRTC handshake failed", error);
                fail("Wide camera unavailable. The standard preview is still available.");
            } finally {
                if (http != null) http.disconnect();
            }
        });
    }

    private class Observer implements PeerConnection.Observer {
        public void onSignalingChange(PeerConnection.SignalingState state) {}
        public void onIceConnectionChange(PeerConnection.IceConnectionState state) {
            if (state == PeerConnection.IceConnectionState.FAILED) fail("Wide camera disconnected.");
        }
        public void onIceConnectionReceivingChange(boolean receiving) {}
        public void onIceGatheringChange(PeerConnection.IceGatheringState state) {
            if (state == PeerConnection.IceGatheringState.COMPLETE) sendOffer();
        }
        public void onIceCandidate(IceCandidate candidate) {}
        public void onIceCandidatesRemoved(IceCandidate[] candidates) {}
        public void onAddStream(MediaStream stream) {}
        public void onRemoveStream(MediaStream stream) {}
        public void onDataChannel(DataChannel channel) {}
        public void onRenegotiationNeeded() {}
        @Override public void onTrack(RtpTransceiver transceiver) {
            MediaStreamTrack incoming = transceiver.getReceiver().track();
            if (incoming instanceof VideoTrack) main.post(() -> {
                if (closed) return;
                track = (VideoTrack) incoming;
                track.addSink(renderer);
            });
        }
    }

    private static class Sdp implements SdpObserver {
        public void onCreateSuccess(SessionDescription description) {}
        public void onSetSuccess() {}
        public void onCreateFailure(String message) { Log.e(TAG, message); }
        public void onSetFailure(String message) { Log.e(TAG, message); }
    }

    @Override protected void onStop() {
        super.onStop();
        if (voice != null) voice.stop("");
        if (!isFinishing()) finish();
    }

    @Override protected void onDestroy() {
        closed = true;
        worker.shutdownNow();
        if (voice != null) voice.close();
        if (track != null) track.removeSink(renderer);
        if (peer != null) peer.dispose();
        if (renderer != null) renderer.release();
        if (factory != null) factory.dispose();
        if (egl != null) egl.release();
        super.onDestroy();
    }
}
