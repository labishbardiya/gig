package org.heygig.companion;

import android.app.Activity;
import android.os.Bundle;
import android.os.Handler;
import android.util.Log;
import android.view.Gravity;
import android.view.Surface;
import android.widget.Button;
import android.widget.FrameLayout;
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

    private HttpURLConnection connect(String path) throws java.io.IOException {
        HttpURLConnection http = (HttpURLConnection) new URL(origin + path).openConnection();
        http.setConnectTimeout(2000);
        http.setReadTimeout(3000);
        http.setInstanceFollowRedirects(false);
        http.setRequestProperty("Authorization", "Bearer " + token);
        return http;
    }

    private static String read(HttpURLConnection http) throws java.io.IOException {
        try (java.io.InputStream input = http.getInputStream()) {
            java.io.ByteArrayOutputStream body = new java.io.ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            for (int count; (count = input.read(buffer)) != -1;) {
                if (body.size() + count > 65536) throw new java.io.IOException("Response too large");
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
            JSONObject privacy = new JSONObject(read(http));
            String epoch = privacy.getString("camera_epoch");
            if (privacy.getBoolean("camera_paused") || (cameraEpoch != null && !cameraEpoch.equals(epoch))) {
                main.post(this::finish);
            } else cameraEpoch = epoch;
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
                String answer = read(http);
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
        if (!isFinishing()) finish();
    }

    @Override protected void onDestroy() {
        closed = true;
        worker.shutdownNow();
        if (track != null) track.removeSink(renderer);
        if (peer != null) peer.dispose();
        if (renderer != null) renderer.release();
        if (factory != null) factory.dispose();
        if (egl != null) egl.release();
        super.onDestroy();
    }
}
