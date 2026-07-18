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
import android.widget.ImageButton;
import android.widget.ProgressBar;
import android.widget.SeekBar;
import android.widget.TextView;

import org.videolan.libvlc.LibVLC;
import org.videolan.libvlc.Media;
import org.videolan.libvlc.MediaPlayer;
import org.videolan.libvlc.interfaces.IVLCVout;

import java.util.ArrayList;

public class VideoPlayerActivity extends Activity implements SurfaceHolder.Callback, MediaPlayer.EventListener {

    private SurfaceView surfaceView;
    private SurfaceHolder surfaceHolder;
    private SurfaceView subtitleSurfaceView;
    private SurfaceHolder subtitleSurfaceHolder;
    private FrameLayout rootFrame;
    private LibVLC libVLC;
    private MediaPlayer mediaPlayer;
    private SeekBar seekBar;
    private ImageButton playPauseBtn;
    private ProgressBar loadingBar;
    private View decorView;
    private long lastTimeUpdate = 0;
    private boolean isPlaying = false;
    private boolean isComplete = false;
    private boolean subtitleTrackSelected = false;
    private static final long TIME_UPDATE_INTERVAL = 500;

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

        surfaceView.setOnClickListener(v -> togglePlayPause());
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
        if (isPlaying) {
            mediaPlayer.pause();
            isPlaying = false;
        } else {
            if (isComplete) {
                mediaPlayer.setTime(0);
                isComplete = false;
            }
            mediaPlayer.play();
            isPlaying = true;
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
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {}

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        releasePlayer();
    }

    private void releasePlayer() {
        if (mediaPlayer == null) return;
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
            switch (event.type) {
                case MediaPlayer.Event.Playing:
                    loadingBar.setVisibility(View.GONE);
                    isPlaying = true;
                    attachSubtitleSurface();
                    selectFirstSubtitleTrack();
                    break;
                case MediaPlayer.Event.Paused:
                    isPlaying = false;
                    break;
                case MediaPlayer.Event.EndReached:
                    isComplete = true;
                    isPlaying = false;
                    break;
                case MediaPlayer.Event.EncounteredError:
                    loadingBar.setVisibility(View.GONE);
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
            if (tracks != null && tracks.length > 0) {
                mediaPlayer.setSpuTrack(tracks[0].id);
                subtitleTrackSelected = true;
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        releasePlayer();
    }
}
