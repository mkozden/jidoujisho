package software.solid.fluttervlcplayer;

import org.videolan.libvlc.LibVLC;
import org.videolan.libvlc.Media;
import org.videolan.libvlc.MediaPlayer;
import org.videolan.libvlc.RendererDiscoverer;
import org.videolan.libvlc.RendererItem;
import org.videolan.libvlc.interfaces.IMedia;
import org.videolan.libvlc.interfaces.IVLCVout;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.SurfaceTexture;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Base64;
import android.util.Log;
import android.view.Surface;
import android.view.SurfaceView;
import android.view.View;

import io.flutter.plugin.common.BinaryMessenger;
import io.flutter.plugin.common.EventChannel;
import io.flutter.plugin.platform.PlatformView;
import io.flutter.view.TextureRegistry;
import software.solid.fluttervlcplayer.Enums.HwAcc;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

final class FlutterVlcPlayer implements PlatformView {

    private final String TAG = this.getClass().getSimpleName();
    private final boolean debug = false;
    //
    private final Context context;
    private final VLCTextureView textureView;
    private final TextureRegistry.SurfaceTextureEntry textureEntry;
    //
    private final QueuingEventSink mediaEventSink = new QueuingEventSink();
    private final EventChannel mediaEventChannel;
    //
    private final QueuingEventSink rendererEventSink = new QueuingEventSink();
    private final EventChannel rendererEventChannel;
    //
    private volatile LibVLC libVLC;
    private volatile MediaPlayer mediaPlayer;
    private List<String> options;
    private List<RendererDiscoverer> rendererDiscoverers = new ArrayList<>();
    private final List<RendererItem> rendererItems = new CopyOnWriteArrayList<>();
    private volatile boolean isDisposed = false;
    //
    // libVLC calls such as stop() wait for VLC's input thread to finish. If
    // that thread hangs (seen after seeking), calling them on the UI thread
    // freezes the app until Android kills it. Every libVLC call goes through
    // this thread instead, so a hang only stops this player.
    private final ExecutorService playerThread = Executors.newSingleThreadExecutor(
            r -> new Thread(r, "vlc-player"));
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    // When the current task on playerThread started, or 0 when it is idle.
    private volatile long playerTaskStartedAt = 0;
    // How long the UI thread waits for a value before giving up.
    private static final long GETTER_TIMEOUT_MS = 300;
    // How long a task can run before getters stop waiting for it at all.
    private static final long PLAYER_STUCK_MS = 1000;

    // Platform view
    @Override
    public View getView() {
        return textureView;
    }

    @Override
    public void dispose() {
        if (isDisposed)
            return;
        isDisposed = true;
        //
        final MediaPlayer player = mediaPlayer;
        final LibVLC vlc = libVLC;
        mediaPlayer = null;
        libVLC = null;
        if (player != null) {
            player.setEventListener(null);
            // Views are detached on the UI thread before stopping, as VLC for
            // Android does.
            player.getVLCVout().detachViews();
        }
        textureView.dispose();
        textureEntry.release();
        mediaEventChannel.setStreamHandler(null);
        rendererEventChannel.setStreamHandler(null);
        runOnPlayerThread(() -> {
            if (player != null) {
                player.stop();
                player.release();
            }
            if (vlc != null) {
                vlc.release();
            }
        });
        playerThread.shutdown();
    }

    private void runOnPlayerThread(Runnable task) {
        try {
            playerThread.execute(() -> {
                playerTaskStartedAt = SystemClock.elapsedRealtime();
                try {
                    task.run();
                } catch (Throwable t) {
                    Log.e(TAG, "VLC player call failed", t);
                } finally {
                    playerTaskStartedAt = 0;
                }
            });
        } catch (RejectedExecutionException e) {
            // Disposed.
        }
    }

    private boolean isPlayerThreadStuck() {
        long startedAt = playerTaskStartedAt;
        return startedAt != 0
                && SystemClock.elapsedRealtime() - startedAt > PLAYER_STUCK_MS;
    }

    /// Runs [task] on the player thread and waits briefly for its result.
    /// Gives [fallback] if the player thread is busy for too long.
    private <T> T callOnPlayerThread(Callable<T> task, T fallback) {
        if (isDisposed || isPlayerThreadStuck())
            return fallback;
        Future<T> future;
        try {
            future = playerThread.submit(() -> {
                playerTaskStartedAt = SystemClock.elapsedRealtime();
                try {
                    return task.call();
                } finally {
                    playerTaskStartedAt = 0;
                }
            });
        } catch (RejectedExecutionException e) {
            return fallback;
        }
        try {
            T result = future.get(GETTER_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            return result != null ? result : fallback;
        } catch (Exception e) {
            return fallback;
        }
    }

    private void sendMediaEvent(HashMap<String, Object> eventObject) {
        mainHandler.post(() -> {
            if (!isDisposed)
                sendMediaEvent(eventObject);
        });
    }

    // VLC Player
    FlutterVlcPlayer(int viewId, Context context, BinaryMessenger binaryMessenger, TextureRegistry textureRegistry) {
        this.context = context;
        // event for media
        mediaEventChannel = new EventChannel(binaryMessenger, "flutter_video_plugin/getVideoEvents_" + viewId);
        mediaEventChannel.setStreamHandler(
                new EventChannel.StreamHandler() {
                    @Override
                    public void onListen(Object o, EventChannel.EventSink sink) {
                        mediaEventSink.setDelegate(sink);
                    }

                    @Override
                    public void onCancel(Object o) {
                        mediaEventSink.setDelegate(null);
                    }
                });
        // event for renderer
        rendererEventChannel = new EventChannel(binaryMessenger, "flutter_video_plugin/getRendererEvents_" + viewId);
        rendererEventChannel.setStreamHandler(
                new EventChannel.StreamHandler() {
                    @Override
                    public void onListen(Object o, EventChannel.EventSink sink) {
                        rendererEventSink.setDelegate(sink);
                    }

                    @Override
                    public void onCancel(Object o) {
                        rendererEventSink.setDelegate(null);
                    }
                });
        //
        textureEntry = textureRegistry.createSurfaceTexture();
        textureView = new VLCTextureView(context);
        textureView.setSurfaceTexture(textureEntry.surfaceTexture());
        textureView.forceLayout();
        textureView.setFitsSystemWindows(true);
    }

    // private Uri getStreamUri(String streamPath, boolean isLocal) {
    //     return isLocal ? Uri.fromFile(new File(streamPath)) : Uri.parse(streamPath);
    // }

    public void initialize(List<String> options) {
        this.options = options;
        libVLC = new LibVLC(context, options);
        mediaPlayer = new MediaPlayer(libVLC);
        setupVlcMediaPlayer(options);
    }

    private void setupVlcMediaPlayer(List<String> options) {
        mediaPlayer.getVLCVout().setWindowSize(textureView.getWidth(), textureView.getHeight());
        mediaPlayer.getVLCVout().setVideoSurface(textureView.getSurfaceTexture());
        textureView.setTextureEntry(textureEntry);
        textureView.setPlayAction(this::play);
        textureView.setMediaPlayer(mediaPlayer);
        if (options.contains("--aout=opensles")) {
            mediaPlayer.setAudioOutput("opensles");
        }
        mediaPlayer.setVideoTrackEnabled(true);
        //
        mediaPlayer.setEventListener(
                new MediaPlayer.EventListener() {
                    @Override
                    public void onEvent(MediaPlayer.Event event) {
                        // Reading track info waits on VLC's input lock, so
                        // build the event off the UI thread.
                        runOnPlayerThread(() -> handleMediaEvent(event));
                    }
                }
        );
    }

    private void handleMediaEvent(MediaPlayer.Event event) {
        final MediaPlayer mediaPlayer = this.mediaPlayer;
        if (mediaPlayer == null || isDisposed)
            return;
        HashMap<String, Object> eventObject = new HashMap<>();
        //
        // Current video track is only available when the media is playing
        int height = 0;
        int width = 0;
        Media.VideoTrack currentVideoTrack = mediaPlayer.getCurrentVideoTrack();
        if (currentVideoTrack != null) {
            height = currentVideoTrack.height;
            width = currentVideoTrack.width;
        }
        //
        switch (event.type) {

            case MediaPlayer.Event.Opening:
                eventObject.put("event", "opening");
                sendMediaEvent(eventObject);
                break;

            case MediaPlayer.Event.Paused:
                eventObject.put("event", "paused");
                sendMediaEvent(eventObject);
                break;

            case MediaPlayer.Event.Stopped:
                eventObject.put("event", "stopped");
                sendMediaEvent(eventObject);
                break;

            case MediaPlayer.Event.Playing:
                eventObject.put("event", "playing");
                eventObject.put("height", height);
                eventObject.put("width", width);
                eventObject.put("speed", mediaPlayer.getRate());
                eventObject.put("duration", mediaPlayer.getLength());
                eventObject.put("audioTracksCount", mediaPlayer.getAudioTracksCount());
                eventObject.put("activeAudioTrack", mediaPlayer.getAudioTrack());
                eventObject.put("spuTracksCount", mediaPlayer.getSpuTracksCount());
                eventObject.put("activeSpuTrack", mediaPlayer.getSpuTrack());
                sendMediaEvent(eventObject);
                break;

            case MediaPlayer.Event.Vout:
//                                mediaPlayer.getVLCVout().setWindowSize(textureView.getWidth(), textureView.getHeight());
                break;

            case MediaPlayer.Event.EndReached:
                eventObject.put("event", "ended");
                eventObject.put("position", mediaPlayer.getTime());
                sendMediaEvent(eventObject);
                break;

            case MediaPlayer.Event.Buffering:
            case MediaPlayer.Event.TimeChanged:
                eventObject.put("event", "timeChanged");
                eventObject.put("height", height);
                eventObject.put("width", width);
                eventObject.put("speed", mediaPlayer.getRate());
                eventObject.put("position", mediaPlayer.getTime());
                eventObject.put("duration", mediaPlayer.getLength());
                eventObject.put("buffer", event.getBuffering());
                eventObject.put("audioTracksCount", mediaPlayer.getAudioTracksCount());
                eventObject.put("activeAudioTrack", mediaPlayer.getAudioTrack());
                eventObject.put("spuTracksCount", mediaPlayer.getSpuTracksCount());
                eventObject.put("activeSpuTrack", mediaPlayer.getSpuTrack());
                eventObject.put("isPlaying", mediaPlayer.isPlaying());
                sendMediaEvent(eventObject);
                break;

            case MediaPlayer.Event.EncounteredError:
                //mediaEventSink.error("500", "Player State got an error.", null);
                eventObject.put("event", "error");
                sendMediaEvent(eventObject);
                break;

            case MediaPlayer.Event.RecordChanged:
                eventObject.put("event", "recording");
                eventObject.put("isRecording", event.getRecording());
                eventObject.put("recordPath", event.getRecordPath());
                sendMediaEvent(eventObject);
                break;

            case MediaPlayer.Event.LengthChanged:
            case MediaPlayer.Event.MediaChanged:
            case MediaPlayer.Event.ESAdded:
            case MediaPlayer.Event.ESDeleted:
            case MediaPlayer.Event.ESSelected:
            case MediaPlayer.Event.PausableChanged:
            case MediaPlayer.Event.SeekableChanged:
            case MediaPlayer.Event.PositionChanged:
            default:
                break;
        }
    }

    void play() {
        runOnPlayerThread(() -> {
            final MediaPlayer mediaPlayer = this.mediaPlayer;
            if (mediaPlayer != null)
                mediaPlayer.play();
        });
    }

    void pause() {
        runOnPlayerThread(() -> {
            final MediaPlayer mediaPlayer = this.mediaPlayer;
            if (mediaPlayer != null)
                mediaPlayer.pause();
        });
    }

    void stop() {
        runOnPlayerThread(() -> {
            final MediaPlayer mediaPlayer = this.mediaPlayer;
            if (mediaPlayer != null)
                mediaPlayer.stop();
        });
    }

    boolean isPlaying() {
        return callOnPlayerThread(() -> {
            final MediaPlayer mediaPlayer = this.mediaPlayer;
            return mediaPlayer != null && mediaPlayer.isPlaying();
        }, false);
    }

    boolean isSeekable() {
        return callOnPlayerThread(() -> {
            final MediaPlayer mediaPlayer = this.mediaPlayer;
            return mediaPlayer != null && mediaPlayer.isSeekable();
        }, false);
    }

    void setStreamUrl(String url, boolean isAssetUrl, boolean autoPlay, long hwAcc) {
        runOnPlayerThread(() -> {
            final MediaPlayer mediaPlayer = this.mediaPlayer;
            final LibVLC libVLC = this.libVLC;
            if (mediaPlayer == null || libVLC == null) return;

            try {
                mediaPlayer.stop();
                //
                Media media;
                if (isAssetUrl)
                    media = new Media(libVLC, context.getAssets().openFd(url));
                else
                    media = new Media(libVLC, Uri.parse(url));
                final HwAcc hwAccValue = HwAcc.values()[(int) hwAcc];
                switch (hwAccValue) {
                    case DISABLED:
                        media.setHWDecoderEnabled(false, false);
                        break;
                    case DECODING:
                    case FULL:
                        media.setHWDecoderEnabled(true, true);
                        break;
                }
                if (hwAccValue == HwAcc.DECODING) {
                    media.addOption(":no-mediacodec-dr");
                    media.addOption(":no-omxil-dr");
                }
                if (options != null) {
                    for (String option : options)
                        media.addOption(option);
                }
                mediaPlayer.setMedia(media);
                media.release();
                //
                mediaPlayer.play();
                if (!autoPlay) {
                    mediaPlayer.stop();
                }
            } catch (IOException e) {
                log(e.getMessage());
            }
        });
    }

    void setLooping(boolean value) {
        runOnPlayerThread(() -> {
            final MediaPlayer mediaPlayer = this.mediaPlayer;
            if (mediaPlayer != null && mediaPlayer.getMedia() != null)
                mediaPlayer.getMedia().addOption(value ? "--loop" : "--no-loop");
        });
    }

    void setVolume(long value) {
        long bracketedValue = Math.max(0, Math.min(100, value));
        runOnPlayerThread(() -> {
            final MediaPlayer mediaPlayer = this.mediaPlayer;
            if (mediaPlayer != null)
                mediaPlayer.setVolume((int) bracketedValue);
        });
    }

    int getVolume() {
        return callOnPlayerThread(() -> {
            final MediaPlayer mediaPlayer = this.mediaPlayer;
            return mediaPlayer == null ? -1 : mediaPlayer.getVolume();
        }, -1);
    }

    void setPlaybackSpeed(double value) {
        runOnPlayerThread(() -> {
            final MediaPlayer mediaPlayer = this.mediaPlayer;
            if (mediaPlayer != null)
                mediaPlayer.setRate((float) value);
        });
    }

    float getPlaybackSpeed() {
        return callOnPlayerThread(() -> {
            final MediaPlayer mediaPlayer = this.mediaPlayer;
            return mediaPlayer == null ? -1.0f : mediaPlayer.getRate();
        }, -1.0f);
    }

    void seekTo(int location) {
        runOnPlayerThread(() -> {
            final MediaPlayer mediaPlayer = this.mediaPlayer;
            if (mediaPlayer != null)
                mediaPlayer.setTime(location);
        });
    }

    long getPosition() {
        return callOnPlayerThread(() -> {
            final MediaPlayer mediaPlayer = this.mediaPlayer;
            return mediaPlayer == null ? -1L : mediaPlayer.getTime();
        }, -1L);
    }

    long getDuration() {
        return callOnPlayerThread(() -> {
            final MediaPlayer mediaPlayer = this.mediaPlayer;
            return mediaPlayer == null ? -1L : mediaPlayer.getLength();
        }, -1L);
    }

    int getSpuTracksCount() {
        return callOnPlayerThread(() -> {
            final MediaPlayer mediaPlayer = this.mediaPlayer;
            return mediaPlayer == null ? -1 : mediaPlayer.getSpuTracksCount();
        }, -1);
    }

    HashMap<Integer, String> getSpuTracks() {
        return callOnPlayerThread(() -> {
            final MediaPlayer mediaPlayer = this.mediaPlayer;
            if (mediaPlayer == null) return new HashMap<Integer, String>();
            return trackMap(mediaPlayer.getSpuTracks());
        }, new HashMap<Integer, String>());
    }

    void setSpuTrack(int index) {
        runOnPlayerThread(() -> {
            final MediaPlayer mediaPlayer = this.mediaPlayer;
            if (mediaPlayer != null)
                mediaPlayer.setSpuTrack(index);
        });
    }

    int getSpuTrack() {
        return callOnPlayerThread(() -> {
            final MediaPlayer mediaPlayer = this.mediaPlayer;
            return mediaPlayer == null ? -1 : mediaPlayer.getSpuTrack();
        }, -1);
    }

    void setSpuDelay(long delay) {
        runOnPlayerThread(() -> {
            final MediaPlayer mediaPlayer = this.mediaPlayer;
            if (mediaPlayer != null)
                mediaPlayer.setSpuDelay(delay);
        });
    }

    long getSpuDelay() {
        return callOnPlayerThread(() -> {
            final MediaPlayer mediaPlayer = this.mediaPlayer;
            return mediaPlayer == null ? -1L : mediaPlayer.getSpuDelay();
        }, -1L);
    }

    void addSubtitleTrack(String url, boolean isSelected) {
        runOnPlayerThread(() -> {
            final MediaPlayer mediaPlayer = this.mediaPlayer;
            if (mediaPlayer != null)
                mediaPlayer.addSlave(Media.Slave.Type.Subtitle, Uri.parse(url), isSelected);
        });
    }

    int getAudioTracksCount() {
        return callOnPlayerThread(() -> {
            final MediaPlayer mediaPlayer = this.mediaPlayer;
            return mediaPlayer == null ? -1 : mediaPlayer.getAudioTracksCount();
        }, -1);
    }

    HashMap<Integer, String> getAudioTracks() {
        return callOnPlayerThread(() -> {
            final MediaPlayer mediaPlayer = this.mediaPlayer;
            if (mediaPlayer == null) return new HashMap<Integer, String>();
            return trackMap(mediaPlayer.getAudioTracks());
        }, new HashMap<Integer, String>());
    }

    void setAudioTrack(int index) {
        runOnPlayerThread(() -> {
            final MediaPlayer mediaPlayer = this.mediaPlayer;
            if (mediaPlayer != null)
                mediaPlayer.setAudioTrack(index);
        });
    }

    int getAudioTrack() {
        return callOnPlayerThread(() -> {
            final MediaPlayer mediaPlayer = this.mediaPlayer;
            return mediaPlayer == null ? -1 : mediaPlayer.getAudioTrack();
        }, -1);
    }

    void setAudioDelay(long delay) {
        runOnPlayerThread(() -> {
            final MediaPlayer mediaPlayer = this.mediaPlayer;
            if (mediaPlayer != null)
                mediaPlayer.setAudioDelay(delay);
        });
    }

    long getAudioDelay() {
        return callOnPlayerThread(() -> {
            final MediaPlayer mediaPlayer = this.mediaPlayer;
            return mediaPlayer == null ? -1L : mediaPlayer.getAudioDelay();
        }, -1L);
    }

    void addAudioTrack(String url, boolean isSelected) {
        runOnPlayerThread(() -> {
            final MediaPlayer mediaPlayer = this.mediaPlayer;
            if (mediaPlayer != null)
                mediaPlayer.addSlave(Media.Slave.Type.Audio, Uri.parse(url), isSelected);
        });
    }

    int getVideoTracksCount() {
        return callOnPlayerThread(() -> {
            final MediaPlayer mediaPlayer = this.mediaPlayer;
            return mediaPlayer == null ? -1 : mediaPlayer.getVideoTracksCount();
        }, -1);
    }

    HashMap<Integer, String> getVideoTracks() {
        return callOnPlayerThread(() -> {
            final MediaPlayer mediaPlayer = this.mediaPlayer;
            if (mediaPlayer == null) return new HashMap<Integer, String>();
            return trackMap(mediaPlayer.getVideoTracks());
        }, new HashMap<Integer, String>());
    }

    void setVideoTrack(int index) {
        runOnPlayerThread(() -> {
            final MediaPlayer mediaPlayer = this.mediaPlayer;
            if (mediaPlayer != null)
                mediaPlayer.setVideoTrack(index);
        });
    }

    int getVideoTrack() {
        return callOnPlayerThread(() -> {
            final MediaPlayer mediaPlayer = this.mediaPlayer;
            return mediaPlayer == null ? -1 : mediaPlayer.getVideoTrack();
        }, -1);
    }

    void setVideoScale(float scale) {
        runOnPlayerThread(() -> {
            final MediaPlayer mediaPlayer = this.mediaPlayer;
            if (mediaPlayer != null)
                mediaPlayer.setScale(scale);
        });
    }

    float getVideoScale() {
        return callOnPlayerThread(() -> {
            final MediaPlayer mediaPlayer = this.mediaPlayer;
            return mediaPlayer == null ? -1.0f : mediaPlayer.getScale();
        }, -1.0f);
    }

    void setVideoAspectRatio(String aspectRatio) {
        runOnPlayerThread(() -> {
            final MediaPlayer mediaPlayer = this.mediaPlayer;
            if (mediaPlayer != null)
                mediaPlayer.setAspectRatio(aspectRatio);
        });
    }

    String getVideoAspectRatio() {
        return callOnPlayerThread(() -> {
            final MediaPlayer mediaPlayer = this.mediaPlayer;
            return mediaPlayer == null ? "" : mediaPlayer.getAspectRatio();
        }, "");
    }

    private static HashMap<Integer, String> trackMap(MediaPlayer.TrackDescription[] tracks) {
        HashMap<Integer, String> map = new HashMap<>();
        if (tracks != null)
            for (MediaPlayer.TrackDescription trackDescription : tracks) {
                if (trackDescription.id >= 0)
                    map.put(trackDescription.id, trackDescription.name);
            }
        return map;
    }

    void startRendererScanning(String rendererService) {
        runOnPlayerThread(() -> {
            final LibVLC libVLC = this.libVLC;
            if (libVLC == null) return;

            //
            //  android -> chromecast -> "microdns"
            //  ios -> chromecast -> "Bonjour_renderer"
            //
            rendererDiscoverers = new ArrayList<>();
            rendererItems.clear();
            //
            //todo: check for duplicates
            RendererDiscoverer.Description[] renderers = RendererDiscoverer.list(libVLC);
            for (RendererDiscoverer.Description renderer : renderers) {
                RendererDiscoverer rendererDiscoverer = new RendererDiscoverer(libVLC, renderer.name);
                try {
                    rendererDiscoverer.setEventListener(new RendererDiscoverer.EventListener() {
                        @Override
                        public void onEvent(RendererDiscoverer.Event event) {
                            HashMap<String, Object> eventObject = new HashMap<>();
                            RendererItem item = event.getItem();
                            switch (event.type) {
                                case RendererDiscoverer.Event.ItemAdded:
                                    rendererItems.add(item);
                                    eventObject.put("event", "attached");
                                    eventObject.put("id", item.name);
                                    eventObject.put("name", item.displayName);
                                    sendRendererEvent(eventObject);
                                    break;

                                case RendererDiscoverer.Event.ItemDeleted:
                                    rendererItems.remove(item);
                                    eventObject.put("event", "detached");
                                    eventObject.put("id", item.name);
                                    eventObject.put("name", item.displayName);
                                    sendRendererEvent(eventObject);
                                    break;

                                default:
                                    break;
                            }
                        }
                    });
                    rendererDiscoverer.start();
                    rendererDiscoverers.add(rendererDiscoverer);
                } catch (Exception ex) {
                    rendererDiscoverer.setEventListener(null);
                }
            }
        });
    }

    private void sendRendererEvent(HashMap<String, Object> eventObject) {
        mainHandler.post(() -> {
            if (!isDisposed)
                rendererEventSink.success(eventObject);
        });
    }

    void stopRendererScanning() {
        if (isDisposed)
            return;
        runOnPlayerThread(() -> {
            final MediaPlayer mediaPlayer = this.mediaPlayer;
            if (mediaPlayer == null) return;
            //
            for (RendererDiscoverer rendererDiscoverer : rendererDiscoverers) {
                rendererDiscoverer.stop();
                rendererDiscoverer.setEventListener(null);
            }
            rendererDiscoverers.clear();
            rendererItems.clear();
            //
            // return back to default output
            mediaPlayer.pause();
            mediaPlayer.setRenderer(null);
            mediaPlayer.play();
        });
    }

    ArrayList<String> getAvailableRendererServices() {
        return callOnPlayerThread(() -> {
            final LibVLC libVLC = this.libVLC;
            ArrayList<String> availableRendererServices = new ArrayList<>();
            if (libVLC == null) return availableRendererServices;

            RendererDiscoverer.Description[] renderers = RendererDiscoverer.list(libVLC);
            for (RendererDiscoverer.Description renderer : renderers) {
                availableRendererServices.add(renderer.name);
            }
            return availableRendererServices;
        }, new ArrayList<String>());
    }

    HashMap<String, String> getRendererDevices() {
        HashMap<String, String> renderers = new HashMap<>();
        for (RendererItem rendererItem : rendererItems) {
            renderers.put(rendererItem.name, rendererItem.displayName);
        }
        return renderers;
    }

    void castToRenderer(String rendererDevice) {
        if (isDisposed)
            return;
        runOnPlayerThread(() -> {
            final MediaPlayer mediaPlayer = this.mediaPlayer;
            if (mediaPlayer == null) return;

            boolean isPlaying = mediaPlayer.isPlaying();
            if (isPlaying)
                mediaPlayer.pause();

            // if you set it to null, it will start to render normally (i.e. locally) again
            RendererItem rendererItem = null;
            for (RendererItem item : rendererItems) {
                if (item.name.equals(rendererDevice)) {
                    rendererItem = item;
                    break;
                }
            }
            mediaPlayer.setRenderer(rendererItem);

            // start the playback
            mediaPlayer.play();
        });
    }

    String getSnapshot() {
        if (textureView == null) return "";

        Bitmap bitmap = textureView.getBitmap();
        ByteArrayOutputStream outputStream = new ByteArrayOutputStream();
        bitmap.compress(Bitmap.CompressFormat.JPEG, 100, outputStream);
        return Base64.encodeToString(outputStream.toByteArray(), Base64.NO_WRAP);
    }

    Boolean startRecording(String directory) {
        return callOnPlayerThread(() -> {
            final MediaPlayer mediaPlayer = this.mediaPlayer;
            return mediaPlayer != null && mediaPlayer.record(directory);
        }, false);
    }

    Boolean stopRecording() {
        return callOnPlayerThread(() -> {
            final MediaPlayer mediaPlayer = this.mediaPlayer;
            return mediaPlayer != null && mediaPlayer.record(null);
        }, false);
    }

    private void log(String message) {
        if (debug) {
            Log.d(TAG, message);
        }
    }

}
