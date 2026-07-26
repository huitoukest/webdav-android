package com.tingfeng.webdav.client.controller;

import android.app.Activity;
import android.content.Intent;
import android.content.res.Configuration;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Bundle;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ProgressBar;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.ImageButton;
import android.widget.Button;
import android.widget.LinearLayout;
import android.os.Handler;
import android.view.Gravity;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.WindowManager;
import android.widget.PopupWindow;
import android.graphics.Color;
import android.graphics.Point;
import android.view.Display;

import org.videolan.libvlc.LibVLC;
import org.videolan.libvlc.Media;
import org.videolan.libvlc.MediaPlayer;
import org.videolan.libvlc.interfaces.IVLCVout;

import java.util.ArrayList;
import java.util.Locale;

public class VideoPlayerActivity extends Activity implements SurfaceHolder.Callback, MediaPlayer.EventListener {

    private SurfaceView surfaceView;
    private SurfaceHolder surfaceHolder;
    private SurfaceView subtitleSurfaceView;
    private SurfaceHolder subtitleSurfaceHolder;
    private FrameLayout rootFrame;
    private LibVLC libVLC;
    private MediaPlayer mediaPlayer;
    private ProgressBar loadingBar;
    private View decorView;
    private long lastTimeUpdate = 0;
    private boolean isPlaying = false;
    private boolean isComplete = false;
    private boolean subtitleTrackSelected = false;
    private boolean swDecoderTried = false;
    private static final long TIME_UPDATE_INTERVAL = 500;

    // === Controls overlay UI ===
    private FrameLayout controlsOverlay;
    private SeekBar seekBar;
    private TextView currentTimeText;
    private TextView totalTimeText;
    private TextView liveIndicator;
    private ImageButton playPauseButton;
    private Button fastRewindButton;
    private Button fastForwardButton;

    // === Auto-hide mechanism ===
    private final Handler hideHandler = new Handler();
    private Runnable hideControlsRunnable;
    private static final int HIDE_CONTROLS_DELAY_MS = 4000;

    // === UI update loop ===
    private final Handler updateHandler = new Handler();
    private Runnable updateProgressRunnable;
    private static final int UI_UPDATE_INTERVAL_MS = 1000;
    private boolean isSeeking = false;
    private static final long SEEK_STEP_MS = 10000;

    // === Volume & Brightness ===
    private AudioManager audioManager;
    private GestureDetector surfaceGestureDetector;
    private GestureDetector overlayGestureDetector;
    private Button volumeButton;
    private Button brightnessButton;
    private float currentBrightness = -1f;
    private PopupWindow volumePopup;
    private PopupWindow brightnessPopup;
    private boolean volumePopupShowing = false;
    private boolean brightnessPopupShowing = false;
    private static final int GESTURE_BRIGHTNESS_MAX = 100;

    // === Audio/Subtitle Track ===
    private Button audioTrackButton;
    private Button subtitleTrackButton;
    private PopupWindow audioTrackPopup;
    private PopupWindow subtitleTrackPopup;
    private boolean audioTrackPopupShowing = false;
    private boolean subtitleTrackPopupShowing = false;

    // === Aspect Ratio ===
    private Button aspectRatioButton;
    private int currentAspectIndex = 0;
    private static final String[] ASPECT_LABELS = {"ASP", "16:9", "4:3", "Fill"};
    private static final String[] ASPECT_OPTIONS = {null, "16:9", "4:3", "fill"};

    // === Speed Control ===
    private Button speedButton;
    private int currentSpeedIndex = 0;
    private static final float[] SPEED_OPTIONS = {1.0f, 1.5f, 2.0f, 0.5f};

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setVolumeControlStream(AudioManager.STREAM_MUSIC);
        decorView = getWindow().getDecorView();
        decorView.setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(0xFF000000);
        rootFrame = root;

        surfaceView = new SurfaceView(this);
        surfaceHolder = surfaceView.getHolder();
        surfaceHolder.addCallback(this);
        root.addView(surfaceView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));

        loadingBar = new ProgressBar(this);
        loadingBar.setVisibility(View.GONE);
        root.addView(loadingBar, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT));

        audioManager = (AudioManager) getSystemService(AUDIO_SERVICE);
        surfaceGestureDetector = new GestureDetector(this, new PlayerGestureListener(false));
        surfaceView.setOnTouchListener((v, event) -> surfaceGestureDetector.onTouchEvent(event));
        surfaceView.setClickable(true);
        surfaceView.setFocusable(true);
        initControlsOverlay();
        setContentView(root);
    }

    private void initPlayer(String url) {
        try {
            int cachingMs = 30000;
            long maxBufferBytes = 50L * 1024 * 1024;
            long estimatedBytes = cachingMs * 10L * 1024 * 1024 / 8000;
            if (estimatedBytes > maxBufferBytes) {
                cachingMs = (int)(maxBufferBytes * 8000L / (10L * 1024 * 1024));
            }
            ArrayList<String> args = new ArrayList<>();
            args.add("--network-caching=" + cachingMs);
            args.add("--file-caching=" + cachingMs);
            args.add("--live-caching=10000");
            args.add("--http-reconnect");
            args.add("--rtsp-tcp");
            args.add("--no-stats");
            args.add("--fullscreen");
            args.add("--subsdec-encoding=UTF-8");
            args.add("--no-sub-autodetect-file");
            libVLC = new LibVLC(this, args);
            mediaPlayer = new MediaPlayer(libVLC);
            mediaPlayer.setEventListener(this);

            Media media = new Media(libVLC, Uri.parse(url));
            media.addOption(":network-caching=" + cachingMs);
            media.addOption(":http-user-agent=VLC/3.0");
            media.setHWDecoderEnabled(true, false);
            mediaPlayer.setMedia(media);
            media.release();

            IVLCVout vout = mediaPlayer.getVLCVout();
            vout.setVideoSurface(surfaceHolder.getSurface(), null);
            vout.attachViews();

            surfaceHolder.setKeepScreenOn(true);
            mediaPlayer.play();
            isPlaying = true;
        } catch (Exception e) {
            e.printStackTrace();
            finish();
        }
    }

    private void togglePlayPause() {
        if (mediaPlayer == null) return;
        try {
        if (isPlaying) {
            mediaPlayer.pause();
            isPlaying = false;
            if (playPauseButton != null) playPauseButton.setImageResource(android.R.drawable.ic_media_play);
        } else {
            if (isComplete) {
                mediaPlayer.setTime(0);
                isComplete = false;
            }
            mediaPlayer.play();
            isPlaying = true;
            if (playPauseButton != null) playPauseButton.setImageResource(android.R.drawable.ic_media_pause);
        }
        scheduleHideControls();
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        String url = getIntent().getStringExtra("videoUrl");
        if (url != null && libVLC == null) {
            initPlayer(url);
        } else if (url != null && libVLC != null) {
            IVLCVout vout = mediaPlayer.getVLCVout();
            vout.setVideoSurface(surfaceHolder.getSurface(), null);
            vout.attachViews();
        }
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        if (mediaPlayer != null) {
            IVLCVout vout = mediaPlayer.getVLCVout();
            if (vout != null) {
                vout.setWindowSize(width, height);
            }
        }
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        releasePlayer();
    }

    private void releasePlayer() {
        if (mediaPlayer == null) return;
        stopProgressUpdate();
        hideHandler.removeCallbacksAndMessages(null);
        updateHandler.removeCallbacksAndMessages(null);
        mediaPlayer.stop();
        mediaPlayer.setEventListener(null);
        IVLCVout vout = mediaPlayer.getVLCVout();
        vout.detachViews();
        mediaPlayer.release();
        mediaPlayer = null;
        if (libVLC != null) {
            libVLC.release();
            libVLC = null;
        }
    }

    @Override
    public void onEvent(MediaPlayer.Event event) {
        runOnUiThread(() -> {
            try {
            switch (event.type) {
                case MediaPlayer.Event.Playing:
                    loadingBar.setVisibility(View.GONE);
                    isPlaying = true;
                    if (mediaPlayer != null) {
                        int w = surfaceView.getWidth();
                        int h = surfaceView.getHeight();
                        if (w > 0 && h > 0) {
                            IVLCVout vout = mediaPlayer.getVLCVout();
                            if (vout != null) {
                                vout.setWindowSize(w, h);
                            }
                        }
                        // 应用当前播放速度
                        mediaPlayer.setRate(SPEED_OPTIONS[currentSpeedIndex]);
                    }
                    attachSubtitleSurface();
                    selectFirstSubtitleTrack();
                    refreshTrackButtons();
                    playPauseButton.setImageResource(android.R.drawable.ic_media_pause);
                    startProgressUpdate();
                    showControls();
                    break;
                case MediaPlayer.Event.Paused:
                    isPlaying = false;
                    playPauseButton.setImageResource(android.R.drawable.ic_media_play);
                    break;
                case MediaPlayer.Event.EndReached:
                    isComplete = true;
                    isPlaying = false;
                    playPauseButton.setImageResource(android.R.drawable.ic_media_play);
                    updateProgress();
                    showControls();
                    stopProgressUpdate();
                    break;
                case MediaPlayer.Event.EncounteredError:
                    loadingBar.setVisibility(View.GONE);
                    if (!swDecoderTried) {
                        swDecoderTried = true;
                        retryWithSoftwareDecoding();
                    }
                    break;
                case MediaPlayer.Event.Buffering:
                    loadingBar.setVisibility(event.getBuffering() < 100 ? View.VISIBLE : View.GONE);
                    break;
                case MediaPlayer.Event.TimeChanged:
                    long now = System.currentTimeMillis();
                    if (now - lastTimeUpdate > TIME_UPDATE_INTERVAL) {
                        lastTimeUpdate = now;
                    }
                    break;
            }
            } catch (Exception e) {
                e.printStackTrace();
            }
        });
    }

    private void attachSubtitleSurface() {
        if (subtitleSurfaceView != null || rootFrame == null || mediaPlayer == null) return;
        try {
            subtitleSurfaceView = new SurfaceView(this);
            subtitleSurfaceView.setZOrderMediaOverlay(true);
            subtitleSurfaceHolder = subtitleSurfaceView.getHolder();
            subtitleSurfaceHolder.setFormat(android.graphics.PixelFormat.RGBA_8888);
            rootFrame.addView(subtitleSurfaceView, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT));
            IVLCVout vout = mediaPlayer.getVLCVout();
            vout.setVideoSurface(surfaceHolder.getSurface(), subtitleSurfaceHolder);
            vout.attachViews();
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    private void selectFirstSubtitleTrack() {
        if (subtitleTrackSelected || mediaPlayer == null) return;
        try {
            org.videolan.libvlc.MediaPlayer.TrackDescription[] tracks = mediaPlayer.getSpuTracks();
            if (tracks != null) {
                for (org.videolan.libvlc.MediaPlayer.TrackDescription track : tracks) {
                    if (track.id >= 0) {
                        mediaPlayer.setSpuTrack(track.id);
                        break;
                    }
                }
                subtitleTrackSelected = true;
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    private void retryWithSoftwareDecoding() {
        String url = getIntent().getStringExtra("videoUrl");
        if (url == null) return;
        try {
            loadingBar.setVisibility(View.VISIBLE);
            // 完全清理旧实例，避免 libVLC 内部缓存 HW 解码状态
            if (mediaPlayer != null) {
                mediaPlayer.stop();
                mediaPlayer.setEventListener(null);
                IVLCVout vout = mediaPlayer.getVLCVout();
                if (vout != null) {
                    vout.detachViews();
                }
                mediaPlayer.release();
                mediaPlayer = null;
            }
            if (libVLC != null) {
                libVLC.release();
                libVLC = null;
            }

            // 重建 libVLC（新实例，无 HW 解码残留状态）
            int cachingMs = 30000;
            ArrayList<String> args = new ArrayList<>();
            args.add("--network-caching=" + cachingMs);
            args.add("--file-caching=" + cachingMs);
            args.add("--live-caching=10000");
            args.add("--http-reconnect");
            args.add("--rtsp-tcp");
            args.add("--no-stats");
            args.add("--fullscreen");
            args.add("--subsdec-encoding=UTF-8");
            args.add("--no-sub-autodetect-file");
            libVLC = new LibVLC(this, args);

            mediaPlayer = new MediaPlayer(libVLC);
            mediaPlayer.setEventListener(this);

            Media media = new Media(libVLC, Uri.parse(url));
            media.addOption(":network-caching=" + cachingMs);
            media.addOption(":http-user-agent=VLC/3.0");
            media.setHWDecoderEnabled(false, true);
            mediaPlayer.setMedia(media);
            media.release();

            IVLCVout vout = mediaPlayer.getVLCVout();
            vout.setVideoSurface(surfaceHolder.getSurface(), subtitleSurfaceHolder != null ? subtitleSurfaceHolder : null);
            vout.attachViews();
            surfaceHolder.setKeepScreenOn(true);
            mediaPlayer.play();
        } catch (Exception e) {
            e.printStackTrace();
            finish();
        }
    }

    // ===== Aspect Ratio Toggle =====

    /**
     * 循环切换画面比例：ASP(原始) -> 16:9 -> 4:3 -> Fill -> ASP
     */
    private void toggleAspectRatio() {
        currentAspectIndex = (currentAspectIndex + 1) % ASPECT_LABELS.length;
        aspectRatioButton.setText(ASPECT_LABELS[currentAspectIndex]);
        restartWithAspectRatio();
        scheduleHideControls();
    }

    // ===== Speed Control =====

    /**
     * 循环切换播放速度：1.0x -> 1.5x -> 2.0x -> 0.5x -> 1.0x
     * 使用 libVLC MediaPlayer.setRate() 设置播放速率。
     */
    private void toggleSpeed() {
        currentSpeedIndex = (currentSpeedIndex + 1) % SPEED_OPTIONS.length;
        float rate = SPEED_OPTIONS[currentSpeedIndex];
        if (mediaPlayer != null) {
            mediaPlayer.setRate(rate);
        }
        speedButton.setText(String.format(Locale.US, "%.1fx", rate));
        scheduleHideControls();
    }

    /**
     * 重新初始化播放器并应用新画面比例。
     * 保存当前播放位置和状态，释放旧实例，创建新 Media 时附加 aspect-ratio 选项。
     */
    private void restartWithAspectRatio() {
        String url = getIntent().getStringExtra("videoUrl");
        if (url == null || libVLC == null) return;

        long currentPosition = mediaPlayer != null ? mediaPlayer.getTime() : 0;
        boolean wasPlaying = isPlaying;

        try {
            loadingBar.setVisibility(View.VISIBLE);
            stopProgressUpdate();

            // 释放旧播放器
            if (mediaPlayer != null) {
                mediaPlayer.stop();
                mediaPlayer.setEventListener(null);
                IVLCVout vout = mediaPlayer.getVLCVout();
                if (vout != null) {
                    vout.detachViews();
                }
                mediaPlayer.release();
                mediaPlayer = null;
            }
            if (libVLC != null) {
                libVLC.release();
                libVLC = null;
            }

            subtitleTrackSelected = false;

            // 重新创建 libVLC 和 MediaPlayer
            int cachingMs = 30000;
            ArrayList<String> args = new ArrayList<>();
            args.add("--network-caching=" + cachingMs);
            args.add("--file-caching=" + cachingMs);
            args.add("--live-caching=10000");
            args.add("--http-reconnect");
            args.add("--rtsp-tcp");
            args.add("--no-stats");
            args.add("--fullscreen");
            args.add("--subsdec-encoding=UTF-8");
            args.add("--no-sub-autodetect-file");
            libVLC = new LibVLC(this, args);
            mediaPlayer = new MediaPlayer(libVLC);
            mediaPlayer.setEventListener(this);

            Media media = new Media(libVLC, Uri.parse(url));
            media.addOption(":network-caching=" + cachingMs);
            media.addOption(":http-user-agent=VLC/3.0");

            // 应用画面比例选项
            String aspectOption = getAspectRatioOption();
            if (aspectOption != null) {
                media.addOption(aspectOption);
            }

            media.setHWDecoderEnabled(true, false);
            mediaPlayer.setMedia(media);
            media.release();

            IVLCVout vout = mediaPlayer.getVLCVout();
            vout.setVideoSurface(surfaceHolder.getSurface(), subtitleSurfaceHolder);
            vout.attachViews();

            surfaceHolder.setKeepScreenOn(true);
            mediaPlayer.play();
            isPlaying = true;

            // 恢复播放位置
            if (currentPosition > 0) {
                mediaPlayer.setTime(currentPosition);
            }

            if (!wasPlaying) {
                mediaPlayer.pause();
                isPlaying = false;
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    /**
     * 根据 currentAspectIndex 返回对应的 libVLC media option。
     * - null / "fill" 特殊处理（fill 使用屏幕实际宽高比）
     * - "16:9" / "4:3" 直接返回 :aspect-ratio=xx
     */
    private String getAspectRatioOption() {
        String opt = ASPECT_OPTIONS[currentAspectIndex];
        if (opt == null) return null;
        if ("fill".equals(opt)) {
            // Fill 模式：使用屏幕实际宽高比，视频拉伸填满屏幕
            Display display = getWindowManager().getDefaultDisplay();
            Point size = new Point();
            display.getSize(size);
            int w = size.x;
            int h = size.y;
            int g = gcd(w, h);
            return ":aspect-ratio=" + (w / g) + ":" + (h / g);
        }
        return ":aspect-ratio=" + opt;
    }

    /** 计算最大公约数，用于简化宽高比 */
    private static int gcd(int a, int b) {
        return b == 0 ? a : gcd(b, a % b);
    }

    // ===== Controls Overlay =====

    private void initControlsOverlay() {
        // Root overlay — transparent, covers entire screen, intercepts clicks
        controlsOverlay = new FrameLayout(this);
        controlsOverlay.setClickable(true);
        controlsOverlay.setBackgroundColor(Color.TRANSPARENT);
        controlsOverlay.setVisibility(View.GONE);
        overlayGestureDetector = new GestureDetector(this, new PlayerGestureListener(true));
        controlsOverlay.setOnTouchListener((v, event) -> overlayGestureDetector.onTouchEvent(event));

        // Bottom control bar — semi-transparent, aligned to bottom
        LinearLayout bottomBar = new LinearLayout(this);
        bottomBar.setOrientation(LinearLayout.VERTICAL);
        bottomBar.setBackgroundColor(0xCC000000);
        bottomBar.setPadding(16, 16, 16, 24);
        bottomBar.setClickable(true);

        FrameLayout.LayoutParams bottomParams = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT);
        bottomParams.gravity = Gravity.BOTTOM;

        // --- Time row: [current time] [SeekBar] [total time] ---
        LinearLayout seekRow = new LinearLayout(this);
        seekRow.setOrientation(LinearLayout.HORIZONTAL);
        seekRow.setGravity(Gravity.CENTER_VERTICAL);
        seekRow.setPadding(0, 0, 0, 8);

        currentTimeText = new TextView(this);
        currentTimeText.setTextColor(Color.WHITE);
        currentTimeText.setTextSize(13);
        currentTimeText.setText("00:00");
        currentTimeText.setPadding(8, 0, 8, 0);

        seekBar = new SeekBar(this);
        seekBar.setMax(1000);
        seekBar.setProgress(0);
        LinearLayout.LayoutParams seekParams = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        seekBar.setLayoutParams(seekParams);

        totalTimeText = new TextView(this);
        totalTimeText.setTextColor(Color.WHITE);
        totalTimeText.setTextSize(13);
        totalTimeText.setText("00:00");
        totalTimeText.setPadding(8, 0, 8, 0);

        seekRow.addView(currentTimeText);
        seekRow.addView(seekBar);
        seekRow.addView(totalTimeText);

        // --- Button row: [rewind] [play/pause] [forward] ---
        LinearLayout buttonRow = new LinearLayout(this);
        buttonRow.setOrientation(LinearLayout.HORIZONTAL);
        buttonRow.setGravity(Gravity.CENTER);

        fastRewindButton = new Button(this, null, android.R.attr.borderlessButtonStyle);
        fastRewindButton.setText("\u23EE");
        fastRewindButton.setTextSize(24);
        fastRewindButton.setTextColor(Color.WHITE);
        fastRewindButton.setPadding(24, 8, 24, 8);
        fastRewindButton.setOnClickListener(v -> seekRelative(-SEEK_STEP_MS));

        playPauseButton = new ImageButton(this, null, android.R.attr.borderlessButtonStyle);
        playPauseButton.setImageResource(android.R.drawable.ic_media_play);
        playPauseButton.setPadding(24, 8, 24, 8);
        playPauseButton.setColorFilter(Color.WHITE);
        playPauseButton.setOnClickListener(v -> togglePlayPause());

        fastForwardButton = new Button(this, null, android.R.attr.borderlessButtonStyle);
        fastForwardButton.setText("\u23ED");
        fastForwardButton.setTextSize(24);
        fastForwardButton.setTextColor(Color.WHITE);
        fastForwardButton.setPadding(24, 8, 24, 8);
        fastForwardButton.setOnClickListener(v -> seekRelative(SEEK_STEP_MS));

        // === Volume button ===
        volumeButton = new Button(this, null, android.R.attr.borderlessButtonStyle);
        volumeButton.setText("VOL");
        volumeButton.setTextSize(12);
        volumeButton.setTextColor(Color.WHITE);
        volumeButton.setPadding(16, 8, 16, 8);
        volumeButton.setOnClickListener(v -> showVolumeAdjustPopup());

        // === Brightness button ===
        brightnessButton = new Button(this, null, android.R.attr.borderlessButtonStyle);
        brightnessButton.setText("BRI");
        brightnessButton.setTextSize(12);
        brightnessButton.setTextColor(Color.WHITE);
        brightnessButton.setPadding(16, 8, 16, 8);
        brightnessButton.setOnClickListener(v -> showBrightnessAdjustPopup());

        // === Aspect Ratio button ===
        aspectRatioButton = new Button(this, null, android.R.attr.borderlessButtonStyle);
        aspectRatioButton.setText(ASPECT_LABELS[0]);
        aspectRatioButton.setTextSize(12);
        aspectRatioButton.setTextColor(Color.WHITE);
        aspectRatioButton.setPadding(16, 8, 16, 8);
        aspectRatioButton.setOnClickListener(v -> toggleAspectRatio());

        // === Speed button ===
        speedButton = new Button(this, null, android.R.attr.borderlessButtonStyle);
        speedButton.setText(String.format(Locale.US, "%.1fx", SPEED_OPTIONS[0]));
        speedButton.setTextSize(12);
        speedButton.setTextColor(Color.WHITE);
        speedButton.setPadding(16, 8, 16, 8);
        speedButton.setOnClickListener(v -> toggleSpeed());

        // === Audio Track button ===
        audioTrackButton = new Button(this, null, android.R.attr.borderlessButtonStyle);
        audioTrackButton.setText("AUD");
        audioTrackButton.setTextSize(12);
        audioTrackButton.setTextColor(Color.WHITE);
        audioTrackButton.setPadding(16, 8, 16, 8);
        audioTrackButton.setOnClickListener(v -> showAudioTrackPopup());
        audioTrackButton.setVisibility(View.GONE);

        // === Subtitle Track button ===
        subtitleTrackButton = new Button(this, null, android.R.attr.borderlessButtonStyle);
        subtitleTrackButton.setText("SUB");
        subtitleTrackButton.setTextSize(12);
        subtitleTrackButton.setTextColor(Color.WHITE);
        subtitleTrackButton.setPadding(16, 8, 16, 8);
        subtitleTrackButton.setOnClickListener(v -> showSubtitleTrackPopup());
        subtitleTrackButton.setVisibility(View.GONE);

        buttonRow.addView(fastRewindButton);
        buttonRow.addView(playPauseButton);
        buttonRow.addView(fastForwardButton);
        buttonRow.addView(volumeButton);
        buttonRow.addView(brightnessButton);
        buttonRow.addView(aspectRatioButton);
        buttonRow.addView(speedButton);
        buttonRow.addView(audioTrackButton);
        buttonRow.addView(subtitleTrackButton);

        // --- Live indicator (hidden by default) ---
        liveIndicator = new TextView(this);
        liveIndicator.setText("LIVE");
        liveIndicator.setTextColor(Color.RED);
        liveIndicator.setTextSize(20);
        liveIndicator.setGravity(Gravity.CENTER);
        liveIndicator.setVisibility(View.GONE);
        FrameLayout.LayoutParams liveParams = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT);
        liveParams.gravity = Gravity.CENTER;

        // Assemble bottom bar
        bottomBar.addView(seekRow);
        bottomBar.addView(buttonRow);

        // Assemble overlay
        controlsOverlay.addView(bottomBar, bottomParams);
        controlsOverlay.addView(liveIndicator, liveParams);

        // SeekBar change listener
        seekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                if (fromUser && mediaPlayer != null && !isLive()) {
                    long duration = mediaPlayer.getLength();
                    if (duration > 0) {
                        long seekTime = duration * progress / 1000;
                        currentTimeText.setText(formatTime(seekTime));
                    }
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar sb) {
                isSeeking = true;
                hideHandler.removeCallbacks(hideControlsRunnable);
            }

            @Override
            public void onStopTrackingTouch(SeekBar sb) {
                isSeeking = false;
                if (mediaPlayer != null && !isLive()) {
                    long duration = mediaPlayer.getLength();
                    if (duration > 0) {
                        long seekTime = duration * sb.getProgress() / 1000;
                        mediaPlayer.setTime(seekTime);
                    }
                }
                scheduleHideControls();
            }
        });

        // Add overlay to root frame
        rootFrame.addView(controlsOverlay, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
    }

    private void showControls() {
        try {
        if (controlsOverlay == null) return;
        controlsOverlay.setVisibility(View.VISIBLE);
        updateProgress();
        scheduleHideControls();
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    private void hideControls() {
        try {
        if (controlsOverlay == null) return;
        controlsOverlay.setVisibility(View.GONE);
        hideHandler.removeCallbacks(hideControlsRunnable);
        dismissVolumePopup();
        dismissBrightnessPopup();
        dismissAudioTrackPopup();
        dismissSubtitleTrackPopup();
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    private void scheduleHideControls() {
        hideHandler.removeCallbacks(hideControlsRunnable);
        hideControlsRunnable = this::hideControls;
        hideHandler.postDelayed(hideControlsRunnable, HIDE_CONTROLS_DELAY_MS);
    }

    // ===== Playback seek =====

    private void seekRelative(long deltaMs) {
        if (mediaPlayer == null || isLive()) return;
        long newTime = mediaPlayer.getTime() + deltaMs;
        long duration = mediaPlayer.getLength();
        if (newTime < 0) newTime = 0;
        if (newTime > duration) newTime = duration;
        mediaPlayer.setTime(newTime);
        updateProgress();
        scheduleHideControls();
    }

    // ===== UI update loop =====

    private void startProgressUpdate() {
        stopProgressUpdate();
        updateProgressRunnable = new Runnable() {
            @Override
            public void run() {
                if (mediaPlayer != null && !isSeeking) {
                    updateProgress();
                }
                if (updateHandler != null) {
                    updateHandler.postDelayed(this, UI_UPDATE_INTERVAL_MS);
                }
            }
        };
        updateHandler.postDelayed(updateProgressRunnable, UI_UPDATE_INTERVAL_MS);
    }

    private void stopProgressUpdate() {
        if (updateHandler != null && updateProgressRunnable != null) {
            updateHandler.removeCallbacks(updateProgressRunnable);
            updateProgressRunnable = null;
        }
    }

    private void updateProgress() {
        if (mediaPlayer == null) return;
        long duration = mediaPlayer.getLength();
        long currentTime = mediaPlayer.getTime();

        if (isLive()) {
            liveIndicator.setVisibility(View.VISIBLE);
            seekBar.setVisibility(View.GONE);
            currentTimeText.setVisibility(View.GONE);
            totalTimeText.setVisibility(View.GONE);
        } else {
            liveIndicator.setVisibility(View.GONE);
            seekBar.setVisibility(View.VISIBLE);
            currentTimeText.setVisibility(View.VISIBLE);
            totalTimeText.setVisibility(View.VISIBLE);

            if (duration > 0) {
                int progress = (int) (currentTime * 1000 / duration);
                seekBar.setProgress(Math.min(progress, 1000));
            }
            currentTimeText.setText(formatTime(currentTime));
            totalTimeText.setText(formatTime(duration));
        }
    }

    // ===== Utilities =====

    private String formatTime(long millis) {
        if (millis < 0) millis = 0;
        int totalSeconds = (int) (millis / 1000);
        int hours = totalSeconds / 3600;
        int minutes = (totalSeconds % 3600) / 60;
        int seconds = totalSeconds % 60;
        if (hours > 0) {
            return String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds);
        } else {
            return String.format(Locale.US, "%02d:%02d", minutes, seconds);
        }
    }

    private boolean isLive() {
        return mediaPlayer != null && mediaPlayer.getLength() <= 0;
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (mediaPlayer == null) return;
        IVLCVout vout = mediaPlayer.getVLCVout();
        if (vout != null) {
            vout.detachViews();
            rootFrame.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
                @Override
                public void onLayoutChange(View v, int left, int top, int right,
                        int bottom, int oldLeft, int oldTop, int oldRight, int oldBottom) {
                    rootFrame.removeOnLayoutChangeListener(this);
                    if (mediaPlayer != null) {
                        IVLCVout vout2 = mediaPlayer.getVLCVout();
                        vout2.setVideoSurface(surfaceHolder.getSurface(), subtitleSurfaceHolder);
                        vout2.attachViews();
                        vout2.setWindowSize(surfaceView.getWidth(), surfaceView.getHeight());
                    }
                }
            });
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        releasePlayer();
    }

    // ===== Gesture Handling =====

    /**
     * Unified gesture listener for both surfaceView (controls hidden) and controlsOverlay (controls visible).
     * Single tap toggles controls visibility. Vertical swipe on left half adjusts brightness,
     * on right half adjusts volume.
     */
    private class PlayerGestureListener extends GestureDetector.SimpleOnGestureListener {
        private final boolean isOverlay;

        PlayerGestureListener(boolean isOverlay) {
            this.isOverlay = isOverlay;
        }

        @Override
        public boolean onDown(MotionEvent e) {
            return true; // Must return true for onScroll to work
        }

        @Override
        public boolean onSingleTapConfirmed(MotionEvent e) {
            if (isOverlay) {
                hideControls();
            } else {
                showControls();
            }
            return true;
        }

        @Override
        public boolean onDoubleTap(MotionEvent e) {
            togglePlayPause();
            return true;
        }

        @Override
        public boolean onScroll(MotionEvent e1, MotionEvent e2, float distanceX, float distanceY) {
            if (e1 == null) return false;

            // Only respond if the drag is mostly vertical
            float deltaY = e2.getY() - e1.getY();
            float deltaX = e2.getX() - e1.getX();
            if (Math.abs(deltaY) < Math.abs(deltaX)) return false;

            float screenWidth = rootFrame.getWidth();
            if (screenWidth == 0) return false;

            float x = e1.getX();
            float normalizedDelta = -deltaY / (float) rootFrame.getHeight();

            if (x < screenWidth / 2) {
                // Left side: brightness
                adjustBrightness(normalizedDelta);
            } else {
                // Right side: volume
                adjustVolume(normalizedDelta);
            }
            return true;
        }
    }

    // ===== Volume Control =====

    private void adjustVolume(float deltaPercent) {
        if (audioManager == null) return;
        int maxVolume = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        int currentVolume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
        int delta = Math.round(deltaPercent * maxVolume);
        int newVolume = Math.max(0, Math.min(maxVolume, currentVolume + delta));
        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, newVolume, 0);

        // Update volume popup seekbar if showing
        if (volumePopupShowing && volumePopup != null) {
            View popupContent = volumePopup.getContentView();
            if (popupContent instanceof LinearLayout) {
                SeekBar sb = (SeekBar) ((LinearLayout) popupContent).getChildAt(1);
                if (sb != null) {
                    sb.setProgress(newVolume);
                }
            }
        }
    }

    private void showVolumeAdjustPopup() {
        if (volumePopupShowing) {
            dismissVolumePopup();
            return;
        }
        dismissBrightnessPopup();

        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setBackgroundColor(0xCC000000);
        layout.setPadding(24, 16, 24, 16);

        TextView label = new TextView(this);
        label.setText("Volume");
        label.setTextColor(Color.WHITE);
        label.setTextSize(13);

        int maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        int curVol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
        final SeekBar seekBar = new SeekBar(this);
        seekBar.setMax(maxVol);
        seekBar.setProgress(curVol);
        seekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                if (fromUser) {
                    audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, progress, 0);
                }
            }
            @Override public void onStartTrackingTouch(SeekBar sb) {}
            @Override public void onStopTrackingTouch(SeekBar sb) {
                scheduleHideControls();
            }
        });

        layout.addView(label);
        layout.addView(seekBar);

        float density = getResources().getDisplayMetrics().density;
        volumePopup = new PopupWindow(layout,
                (int) (200 * density),
                (int) (80 * density),
                true);
        volumePopup.setOnDismissListener(() -> volumePopupShowing = false);
        volumePopupShowing = true;

        int[] loc = new int[2];
        volumeButton.getLocationOnScreen(loc);
        volumePopup.showAtLocation(volumeButton, Gravity.NO_GRAVITY,
                loc[0] - (int)(80 * density), loc[1] - (int)(90 * density));
        scheduleHideControls();
    }

    private void dismissVolumePopup() {
        if (volumePopup != null && volumePopupShowing) {
            volumePopup.dismiss();
            volumePopup = null;
            volumePopupShowing = false;
        }
    }

    // ===== Brightness Control =====

    private void adjustBrightness(float deltaPercent) {
        if (currentBrightness < 0f) {
            // First time: initialize from current window brightness
            currentBrightness = getWindow().getAttributes().screenBrightness;
            if (currentBrightness < 0f) {
                currentBrightness = 0.5f; // Fallback to mid level
            }
        }
        currentBrightness = Math.max(0.01f, Math.min(1.0f, currentBrightness + deltaPercent));
        WindowManager.LayoutParams layout = getWindow().getAttributes();
        layout.screenBrightness = currentBrightness;
        getWindow().setAttributes(layout);

        // Update brightness popup seekbar if showing
        if (brightnessPopupShowing && brightnessPopup != null) {
            View popupContent = brightnessPopup.getContentView();
            if (popupContent instanceof LinearLayout) {
                SeekBar sb = (SeekBar) ((LinearLayout) popupContent).getChildAt(1);
                if (sb != null) {
                    sb.setProgress(Math.round(currentBrightness * 100));
                }
            }
        }
    }

    private void showBrightnessAdjustPopup() {
        if (brightnessPopupShowing) {
            dismissBrightnessPopup();
            return;
        }
        dismissVolumePopup();

        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setBackgroundColor(0xCC000000);
        layout.setPadding(24, 16, 24, 16);

        TextView label = new TextView(this);
        label.setText("Brightness");
        label.setTextColor(Color.WHITE);
        label.setTextSize(13);

        final SeekBar seekBar = new SeekBar(this);
        seekBar.setMax(GESTURE_BRIGHTNESS_MAX);
        if (currentBrightness < 0f) {
            currentBrightness = getWindow().getAttributes().screenBrightness;
            if (currentBrightness < 0f) {
                currentBrightness = 0.5f;
            }
        }
        seekBar.setProgress(Math.round(currentBrightness * GESTURE_BRIGHTNESS_MAX));
        seekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                if (fromUser) {
                    currentBrightness = Math.max(0.01f, Math.min(1.0f, progress / 100f));
                    WindowManager.LayoutParams layout = getWindow().getAttributes();
                    layout.screenBrightness = currentBrightness;
                    getWindow().setAttributes(layout);
                }
            }
            @Override public void onStartTrackingTouch(SeekBar sb) {}
            @Override public void onStopTrackingTouch(SeekBar sb) {
                scheduleHideControls();
            }
        });

        layout.addView(label);
        layout.addView(seekBar);

        float density = getResources().getDisplayMetrics().density;
        brightnessPopup = new PopupWindow(layout,
                (int) (200 * density),
                (int) (80 * density),
                true);
        brightnessPopup.setOnDismissListener(() -> brightnessPopupShowing = false);
        brightnessPopupShowing = true;

        int[] loc = new int[2];
        brightnessButton.getLocationOnScreen(loc);
        brightnessPopup.showAtLocation(brightnessButton, Gravity.NO_GRAVITY,
                loc[0] - (int)(80 * density), loc[1] - (int)(90 * density));
        scheduleHideControls();
    }

    private void dismissBrightnessPopup() {
        if (brightnessPopup != null && brightnessPopupShowing) {
            brightnessPopup.dismiss();
            brightnessPopup = null;
            brightnessPopupShowing = false;
        }
    }

    // ===== Audio Track Popup =====

    private void showAudioTrackPopup() {
        if (audioTrackPopupShowing) {
            dismissAudioTrackPopup();
            return;
        }
        dismissSubtitleTrackPopup();
        dismissVolumePopup();
        dismissBrightnessPopup();
        if (mediaPlayer == null) return;

        org.videolan.libvlc.MediaPlayer.TrackDescription[] tracks = mediaPlayer.getAudioTracks();
        if (tracks == null || tracks.length <= 1) return;

        int currentTrackId = mediaPlayer.getAudioTrack();

        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setBackgroundColor(0xCC000000);
        layout.setPadding(24, 16, 24, 16);

        TextView label = new TextView(this);
        label.setText("Audio Track");
        label.setTextColor(Color.WHITE);
        label.setTextSize(13);
        label.setPadding(0, 0, 0, 8);
        layout.addView(label);

        for (org.videolan.libvlc.MediaPlayer.TrackDescription track : tracks) {
            TextView item = new TextView(this);
            item.setText(track.name != null ? track.name : "Track " + track.id);
            item.setTextSize(14);
            item.setTextColor(track.id == currentTrackId ? Color.YELLOW : Color.WHITE);
            item.setPadding(8, 8, 8, 8);
            item.setClickable(true);
            item.setOnClickListener(v -> {
                if (mediaPlayer != null) {
                    mediaPlayer.setAudioTrack(track.id);
                }
                dismissAudioTrackPopup();
                scheduleHideControls();
            });
            layout.addView(item);
        }

        float density = getResources().getDisplayMetrics().density;
        int itemCount = tracks.length;
        int popupHeight = (int) ((30 + itemCount * 40 + 32) * density);
        int maxHeight = (int) (400 * density);
        if (popupHeight > maxHeight) popupHeight = maxHeight;

        audioTrackPopup = new PopupWindow(layout,
                (int) (220 * density),
                popupHeight,
                true);
        audioTrackPopup.setOnDismissListener(() -> audioTrackPopupShowing = false);
        audioTrackPopupShowing = true;

        int[] loc = new int[2];
        audioTrackButton.getLocationOnScreen(loc);
        audioTrackPopup.showAtLocation(audioTrackButton, Gravity.NO_GRAVITY,
                loc[0] - (int)(80 * density), loc[1] - popupHeight - (int)(8 * density));
        scheduleHideControls();
    }

    private void dismissAudioTrackPopup() {
        if (audioTrackPopup != null && audioTrackPopupShowing) {
            audioTrackPopup.dismiss();
            audioTrackPopup = null;
            audioTrackPopupShowing = false;
        }
    }

    // ===== Subtitle Track Popup =====

    private void showSubtitleTrackPopup() {
        if (subtitleTrackPopupShowing) {
            dismissSubtitleTrackPopup();
            return;
        }
        dismissAudioTrackPopup();
        dismissVolumePopup();
        dismissBrightnessPopup();
        if (mediaPlayer == null) return;

        org.videolan.libvlc.MediaPlayer.TrackDescription[] tracks = mediaPlayer.getSpuTracks();
        int currentTrackId = mediaPlayer.getSpuTrack();

        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setBackgroundColor(0xCC000000);
        layout.setPadding(24, 16, 24, 16);

        TextView label = new TextView(this);
        label.setText("Subtitle");
        label.setTextColor(Color.WHITE);
        label.setTextSize(13);
        label.setPadding(0, 0, 0, 8);
        layout.addView(label);

        // Add "关闭字幕" as the first option (id=-1 to disable subtitles)
        TextView closeItem = new TextView(this);
        closeItem.setText("关闭字幕");
        closeItem.setTextSize(14);
        closeItem.setTextColor(-1 == currentTrackId ? Color.YELLOW : Color.WHITE);
        closeItem.setPadding(8, 8, 8, 8);
        closeItem.setClickable(true);
        closeItem.setOnClickListener(v -> {
            if (mediaPlayer != null) {
                mediaPlayer.setSpuTrack(-1);
            }
            dismissSubtitleTrackPopup();
            scheduleHideControls();
        });
        layout.addView(closeItem);
        int itemCount = 1;

        // Add existing subtitle tracks
        if (tracks != null) {
            for (org.videolan.libvlc.MediaPlayer.TrackDescription track : tracks) {
                TextView item = new TextView(this);
                item.setText(track.name != null ? track.name : "Track " + track.id);
                item.setTextSize(14);
                item.setTextColor(track.id == currentTrackId ? Color.YELLOW : Color.WHITE);
                item.setPadding(8, 8, 8, 8);
                item.setClickable(true);
                item.setOnClickListener(v -> {
                    if (mediaPlayer != null) {
                        mediaPlayer.setSpuTrack(track.id);
                    }
                    dismissSubtitleTrackPopup();
                    scheduleHideControls();
                });
                layout.addView(item);
                itemCount++;
            }
        }

        float density = getResources().getDisplayMetrics().density;
        int popupHeight = (int) ((30 + itemCount * 40 + 32) * density);
        int maxHeight = (int) (400 * density);
        if (popupHeight > maxHeight) popupHeight = maxHeight;

        subtitleTrackPopup = new PopupWindow(layout,
                (int) (220 * density),
                popupHeight,
                true);
        subtitleTrackPopup.setOnDismissListener(() -> subtitleTrackPopupShowing = false);
        subtitleTrackPopupShowing = true;

        int[] loc = new int[2];
        subtitleTrackButton.getLocationOnScreen(loc);
        subtitleTrackPopup.showAtLocation(subtitleTrackButton, Gravity.NO_GRAVITY,
                loc[0] - (int)(80 * density), loc[1] - popupHeight - (int)(8 * density));
        scheduleHideControls();
    }

    private void dismissSubtitleTrackPopup() {
        if (subtitleTrackPopup != null && subtitleTrackPopupShowing) {
            subtitleTrackPopup.dismiss();
            subtitleTrackPopup = null;
            subtitleTrackPopupShowing = false;
        }
    }

    // ===== Track Button Visibility =====

    private void refreshTrackButtons() {
        refreshAudioTrackButton();
        refreshSubtitleTrackButton();
    }

    private void refreshAudioTrackButton() {
        if (mediaPlayer == null || audioTrackButton == null) return;
        org.videolan.libvlc.MediaPlayer.TrackDescription[] tracks = mediaPlayer.getAudioTracks();
        boolean hasRealTracks = false;
        if (tracks != null) {
            for (org.videolan.libvlc.MediaPlayer.TrackDescription t : tracks) {
                if (t.id >= 0) {
                    hasRealTracks = true;
                    break;
                }
            }
        }
        audioTrackButton.setVisibility(hasRealTracks ? View.VISIBLE : View.GONE);
    }

    private void refreshSubtitleTrackButton() {
        if (mediaPlayer == null || subtitleTrackButton == null) return;
        org.videolan.libvlc.MediaPlayer.TrackDescription[] tracks = mediaPlayer.getSpuTracks();
        boolean hasRealTracks = false;
        if (tracks != null) {
            for (org.videolan.libvlc.MediaPlayer.TrackDescription t : tracks) {
                if (t.id >= 0) {
                    hasRealTracks = true;
                    break;
                }
            }
        }
        subtitleTrackButton.setVisibility(hasRealTracks ? View.VISIBLE : View.GONE);
    }
}
