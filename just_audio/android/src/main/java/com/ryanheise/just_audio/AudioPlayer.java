package com.ryanheise.just_audio;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.Intent;
import android.media.AudioDeviceInfo;
import android.media.audiofx.AudioEffect;
import android.media.audiofx.BassBoost;
import android.media.audiofx.Equalizer;
import android.media.audiofx.LoudnessEnhancer;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.Surface;
import android.util.Rational;

import androidx.annotation.Nullable;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.PlaybackParameters;
import androidx.media3.common.Player;
import androidx.media3.common.Player.PositionInfo;
import androidx.media3.common.Metadata;
import androidx.media3.common.Timeline;
import androidx.media3.common.TrackGroup;
import androidx.media3.common.Tracks;
import androidx.media3.common.text.CueGroup;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.TrackSelectionParameters;
import androidx.media3.common.util.StuckPlayerException;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.common.util.Util;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.exoplayer.DefaultLivePlaybackSpeedControl;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.decoder.ffmpeg.ExperimentalFfmpegVideoRenderer;
import androidx.media3.decoder.flac.LibflacAudioRenderer;
import androidx.media3.exoplayer.DecoderReuseEvaluation;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.NoSampleRenderer;
import androidx.media3.exoplayer.Renderer;
import androidx.media3.exoplayer.video.VideoRendererEventListener;
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo;
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector;
import androidx.media3.exoplayer.ExoPlaybackException;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.LivePlaybackSpeedControl;
import androidx.media3.exoplayer.LoadControl;
import androidx.media3.exoplayer.RenderersFactory;
import androidx.media3.exoplayer.analytics.AnalyticsListener;
import androidx.media3.exoplayer.audio.AudioRendererEventListener;
import androidx.media3.exoplayer.audio.AudioSink;
import androidx.media3.exoplayer.audio.AudioTrackAudioOutputProvider;
import androidx.media3.exoplayer.audio.DefaultAudioSink;
import androidx.media3.exoplayer.audio.SilenceSkippingAudioProcessor;
import androidx.media3.exoplayer.dash.DashMediaSource;
import androidx.media3.exoplayer.dash.DefaultDashChunkSource;
import androidx.media3.exoplayer.hls.HlsMediaSource;
import androidx.media3.exoplayer.metadata.MetadataOutput;
import androidx.media3.exoplayer.smoothstreaming.DefaultSsChunkSource;
import androidx.media3.exoplayer.smoothstreaming.SsMediaSource;
import androidx.media3.exoplayer.source.ClippingMediaSource;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.source.MergingMediaSource;
import androidx.media3.exoplayer.source.ProgressiveMediaSource;
import androidx.media3.exoplayer.source.ShuffleOrder;
import androidx.media3.exoplayer.source.SilenceMediaSource;
import androidx.media3.common.MimeTypes;
import androidx.media3.extractor.DefaultExtractorsFactory;
import androidx.media3.extractor.metadata.icy.IcyHeaders;
import androidx.media3.extractor.metadata.icy.IcyInfo;
import io.flutter.Log;
import io.flutter.plugin.common.BinaryMessenger;
import io.flutter.plugin.common.MethodCall;
import io.flutter.plugin.common.MethodChannel;
import io.flutter.plugin.common.MethodChannel.MethodCallHandler;
import io.flutter.plugin.common.MethodChannel.Result;
import io.flutter.view.TextureRegistry;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.HashSet;
import java.util.Set;
import java.util.Map;
import java.util.Random;

@SuppressWarnings("deprecation")
@UnstableApi
public class AudioPlayer implements MethodCallHandler, Player.Listener, MetadataOutput {

  static final String TAG = "AudioPlayer";

  private static Random random = new Random();

  private final Context context;
  private final AudioOutputManager outputManager;
  private final MethodChannel methodChannel;
  private final BetterEventChannel eventChannel;
  private final BetterEventChannel dataEventChannel;

  private ProcessingState processingState;
  private boolean handledVideoError = false;
  private boolean preferSWDecoders = false;
  private long updatePosition;
  private long updateTime;
  private long bufferedPosition;
  private Long start;
  private Long end;
  private Long seekPos;
  private Integer initialIndex;
  private Result prepareResult;
  private Result playResult;
  private Result seekResult;
  public static Map<String, MediaSource> mediaSources = new HashMap<String, MediaSource>();
  public static Map<String, MediaSource> videoSources = new HashMap<String, MediaSource>();
  private IcyInfo icyInfo;
  private IcyHeaders icyHeaders;
  private List<Map<String, Object>> audioTracks;
  private List<Map<String, Object>> textTracks;
  private String subtitleText;
  private int errorCount;
  private AudioAttributes pendingAudioAttributes;
  private LoadControl loadControl;
  private LivePlaybackSpeedControl livePlaybackSpeedControl;
  private List<Object> rawAudioEffects;
  private List<AudioEffect> audioEffects = new ArrayList<AudioEffect>();
  private Map<String, AudioEffect> audioEffectsMap = new HashMap<String, AudioEffect>();
  private int lastPlaylistLength = 0;
  private Map<String, Object> pendingPlaybackEvent;

  private RendererTier rendererTier = RendererTier.HW;
  private boolean didFallbackForItem = false;

  // -- a flutter texture shows frames as soon as they're released (a SurfaceView waits for their timestamp),
  // -- so release them on time instead of up to 50 ms early. the media fork wakes the loop right then.
  private static final long VIDEO_EARLY_RELEASE_US = 1_000;

  // -- vendor lossless decoders can label 24-bit output as float (static noise), platform and extension decoders are exact.
  private static final MediaCodecSelector NO_VENDOR_LOSSLESS_CODEC_SELECTOR = (mimeType, requiresSecureDecoder, requiresTunnelingDecoder) -> {
    List<MediaCodecInfo> infos = MediaCodecSelector.DEFAULT.getDecoderInfos(mimeType, requiresSecureDecoder, requiresTunnelingDecoder);
    if (!isLosslessAudio(mimeType)) return infos;
    List<MediaCodecInfo> platformInfos = new ArrayList<>(infos.size());
    for (MediaCodecInfo info : infos) if (!info.vendor) platformInfos.add(info);
    return platformInfos;
  };

  private static boolean isLosslessAudio(String mimeType) {
    switch (mimeType) {
      case MimeTypes.AUDIO_FLAC:
      case MimeTypes.AUDIO_ALAC:
      case MimeTypes.AUDIO_APE:
      case MimeTypes.AUDIO_WAVPACK:
        return true;
      default:
        return false;
    }
  }

  // -- the SW tier puts software codecs first, hardware ones can hang without ever reporting an error.
  private static final MediaCodecSelector SOFTWARE_FIRST_CODEC_SELECTOR = (mimeType, requiresSecureDecoder, requiresTunnelingDecoder) -> {
    List<MediaCodecInfo> infos = NO_VENDOR_LOSSLESS_CODEC_SELECTOR.getDecoderInfos(mimeType, requiresSecureDecoder, requiresTunnelingDecoder);
    List<MediaCodecInfo> sorted = new ArrayList<>(infos.size());
    for (MediaCodecInfo info : infos) if (info.softwareOnly) sorted.add(info);
    for (MediaCodecInfo info : infos) if (!info.softwareOnly) sorted.add(info);
    return sorted;
  };

  // -- a decoder that accepts the stream but never outputs keeps the player buffering with data available.
  private static final long STUCK_BUFFERING_MIN_BUFFERED_MS = 3000;
  private static final long STUCK_BUFFERING_TIMEOUT_MS = 8000;

  // -- a hidden video track keeps its samples from the last keyframe, showing it again continues without resetting the audio muxed with it.
  private static final boolean RETAIN_BACK_BUFFER_FROM_KEYFRAME = true;
  private long stuckBufferingSinceMs = 0;

  private String pendingAudioTrackId = null;
  // -- the text track the app wants, re-resolved whenever the tracks change (decoder fallback, reselections).
  private String selectedTextTrackId = null;

  private final BetterEventChannel videoEventChannel;
  private TextureRegistry.SurfaceTextureEntry surfaceTextureEntry;
  private Surface surface;
  private VideoOptions videoOptions;
  private boolean videoHidden;
  private boolean videoInfoOutdated = false;

  private DefaultHttpDataSource.Factory httpDataSourceFactory = new DefaultHttpDataSource.Factory();

  private ExoPlayer player;
  private ExoPlayer loopingPlayer;
  private DefaultExtractorsFactory extractorsFactory = new DefaultExtractorsFactory();
  private Integer audioSessionId;
  private MediaSource mediaSource;
  private MediaSource audioSource;
  private Integer currentIndex;
  private final Timeline.Window liveWindowHolder = new Timeline.Window();
  private final Handler handler = new Handler(Looper.getMainLooper());
  private final Runnable bufferWatcher = new Runnable() {
    @Override
    public void run() {
      if (player == null) {
        return;
      }

      long newBufferedPosition = player.getBufferedPosition();
      if (newBufferedPosition != bufferedPosition) {
        // This method updates bufferedPosition.
        broadcastImmediatePlaybackEvent();
      }
      switch (player.getPlaybackState()) {
        case Player.STATE_BUFFERING:
          if (checkStuckBuffering()) return;
          handler.postDelayed(this, 200);
          break;
        case Player.STATE_READY:
          stuckBufferingSinceMs = 0;
          if (player.getPlayWhenReady()) {
            handler.postDelayed(this, 500);
          } else {
            handler.postDelayed(this, 1000);
          }
          break;
        default:
          stuckBufferingSinceMs = 0;
          // Stop watching buffer
      }
    }
  };
  private final Runnable positionResync = () -> {
    if (updatePositionIfChanged()) broadcastImmediatePlaybackEvent();
  };

  public AudioPlayer(final Context applicationContext, final BinaryMessenger messenger, final String id,
      Map<?, ?> audioLoadConfiguration, List<Object> rawAudioEffects,
      boolean preferSWDecoders, TextureRegistry textureRegistry, boolean videoHidden) {
    this.context = applicationContext;
    this.outputManager = AudioOutputManager.get(applicationContext);
    this.rawAudioEffects = rawAudioEffects;
    this.videoHidden = videoHidden;
    try {
      this.surfaceTextureEntry = textureRegistry.createSurfaceTexture();
      surface = new Surface(this.surfaceTextureEntry.surfaceTexture());
    } catch (Exception e) {
      //
    }
    methodChannel = new MethodChannel(messenger, "com.ryanheise.just_audio.methods." + id);
    methodChannel.setMethodCallHandler(this);
    eventChannel = new BetterEventChannel(messenger, "com.ryanheise.just_audio.events." + id);
    dataEventChannel = new BetterEventChannel(messenger, "com.ryanheise.just_audio.data." + id);
    videoEventChannel = new BetterEventChannel(messenger, "com.ryanheise.just_audio.video." + id);
    processingState = ProcessingState.none;
    this.preferSWDecoders = preferSWDecoders;
    resetDecodersStrategy();
    extractorsFactory.setConstantBitrateSeekingEnabled(true);
    if (audioLoadConfiguration != null) {
      Map<?, ?> loadControlMap = (Map<?, ?>) audioLoadConfiguration.get("androidLoadControl");
      if (loadControlMap != null) {
        DefaultLoadControl.Builder builder = new DefaultLoadControl.Builder()
            .setBufferDurationsMs((int) ((getLong(loadControlMap.get("minBufferDuration"))) / 1000),
                (int) ((getLong(loadControlMap.get("maxBufferDuration"))) / 1000),
                (int) ((getLong(loadControlMap.get("bufferForPlaybackDuration"))) / 1000),
                (int) ((getLong(loadControlMap.get("bufferForPlaybackAfterRebufferDuration"))) / 1000))
            .setPrioritizeTimeOverSizeThresholds((Boolean) loadControlMap.get("prioritizeTimeOverSizeThresholds"))
            .setBackBuffer((int) ((getLong(loadControlMap.get("backBufferDuration"))) / 1000), RETAIN_BACK_BUFFER_FROM_KEYFRAME);
        if (loadControlMap.get("targetBufferBytes") != null) {
          builder.setTargetBufferBytes((Integer) loadControlMap.get("targetBufferBytes"));
        }
        loadControl = builder.build();
      }
      Map<?, ?> livePlaybackSpeedControlMap = (Map<?, ?>) audioLoadConfiguration.get("androidLivePlaybackSpeedControl");
      if (livePlaybackSpeedControlMap != null) {
        DefaultLivePlaybackSpeedControl.Builder builder = new DefaultLivePlaybackSpeedControl.Builder()
            .setFallbackMinPlaybackSpeed(
                (float) ((double) ((Double) livePlaybackSpeedControlMap.get("fallbackMinPlaybackSpeed"))))
            .setFallbackMaxPlaybackSpeed(
                (float) ((double) ((Double) livePlaybackSpeedControlMap.get("fallbackMaxPlaybackSpeed"))))
            .setMinUpdateIntervalMs(((getLong(livePlaybackSpeedControlMap.get("minUpdateInterval"))) / 1000))
            .setProportionalControlFactor(
                (float) ((double) ((Double) livePlaybackSpeedControlMap.get("proportionalControlFactor"))))
            .setMaxLiveOffsetErrorMsForUnitSpeed(
                ((getLong(livePlaybackSpeedControlMap.get("maxLiveOffsetErrorForUnitSpeed"))) / 1000))
            .setTargetLiveOffsetIncrementOnRebufferMs(
                ((getLong(livePlaybackSpeedControlMap.get("targetLiveOffsetIncrementOnRebuffer"))) / 1000))
            .setMinPossibleLiveOffsetSmoothingFactor(
                (float) ((double) ((Double) livePlaybackSpeedControlMap.get("minPossibleLiveOffsetSmoothingFactor"))));
        livePlaybackSpeedControl = builder.build();
      }
    }
    if (loadControl == null) {
      loadControl = new DefaultLoadControl.Builder()
          .setBackBuffer(DefaultLoadControl.DEFAULT_BACK_BUFFER_DURATION_MS, RETAIN_BACK_BUFFER_FROM_KEYFRAME)
          .build();
    }
  }
  private void resetDecodersStrategy() {
    didFallbackForItem = false;
    if (preferSWDecoders == true){
      rendererTier = RendererTier.SW;
    } else {
      rendererTier = RendererTier.HW;
    }
  }

  private void startWatchingBuffer() {
    handler.removeCallbacks(bufferWatcher);
    handler.post(bufferWatcher);
  }

  /// returns true when the renderers were swapped, the new player restarts the watcher itself.
  private boolean checkStuckBuffering() {
    if (didFallbackForItem || !player.getPlayWhenReady() || player.getTotalBufferedDuration() < STUCK_BUFFERING_MIN_BUFFERED_MS) {
      stuckBufferingSinceMs = 0;
      return false;
    }
    long now = System.currentTimeMillis();
    if (stuckBufferingSinceMs == 0) {
      stuckBufferingSinceMs = now;
      return false;
    }
    if (now - stuckBufferingSinceMs < STUCK_BUFFERING_TIMEOUT_MS) return false;
    stuckBufferingSinceMs = 0;
    Log.d(TAG, "playback stuck buffering with data available, swapping decoders");
    fallbackRenderer();
    return true;
  }

  private void setAudioSessionId(int audioSessionId) {
    if (this.audioSessionId != null) {
      if (this.audioSessionId == audioSessionId) {
        return;
      }
      // close old session id if a new one obtained
      closeSessionId(this.audioSessionId);
    }

    if (audioSessionId == C.AUDIO_SESSION_ID_UNSET) {
      this.audioSessionId = null;
    } else {
      this.audioSessionId = audioSessionId;
    }

    if (this.audioSessionId != null) {
      broadcastSessionId(this.audioSessionId);
    }

    clearAudioEffects();
    if (this.audioSessionId != null) {
      try {
        for (Object rawAudioEffect : rawAudioEffects) {
          Map<?, ?> json = (Map<?, ?>) rawAudioEffect;
          try {
            AudioEffect audioEffect = decodeAudioEffect(rawAudioEffect, this.audioSessionId);
            if ((Boolean) json.get("enabled")) {
              audioEffect.setEnabled(true);
            }
            audioEffects.add(audioEffect);
            audioEffectsMap.put((String) json.get("type"), audioEffect);
          } catch (Exception ignore) {
          }
        }
      } catch (Exception ignore) {
        // audio session might not be correct yet.
      }
    }
    enqueuePlaybackEvent();
  }

  @Override
  public void onAudioSessionIdChanged(int audioSessionId) {
    setAudioSessionId(audioSessionId);
    broadcastPendingPlaybackEvent();
  }

  private void broadcastSessionId(int newSessionId) {
    final Intent intent = new Intent(AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION);
    intent.putExtra(AudioEffect.EXTRA_PACKAGE_NAME, context.getPackageName());
    intent.putExtra(AudioEffect.EXTRA_AUDIO_SESSION, newSessionId);
    intent.putExtra(AudioEffect.EXTRA_CONTENT_TYPE, AudioEffect.CONTENT_TYPE_MUSIC);
    context.sendBroadcast(intent);
  }

  private void closeSessionId(int oldSessionId) {
    final Intent intent = new Intent(AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION);
    intent.putExtra(AudioEffect.EXTRA_PACKAGE_NAME, context.getPackageName());
    intent.putExtra(AudioEffect.EXTRA_AUDIO_SESSION, oldSessionId);
    intent.putExtra(AudioEffect.EXTRA_CONTENT_TYPE, AudioEffect.CONTENT_TYPE_MUSIC);
    context.sendBroadcast(intent);
  }

  @Override
  public void onMetadata(Metadata metadata) {
    for (int i = 0; i < metadata.length(); i++) {
      final Metadata.Entry entry = metadata.get(i);
      if (entry instanceof IcyInfo) {
        icyInfo = (IcyInfo) entry;
        broadcastImmediatePlaybackEvent();
      }
    }
  }

  @Override
  public void onTracksChanged(Tracks tracks) {
    if (player.getPlaybackState() == Player.STATE_READY && preferFfmpegIfAudioMissing()) return;
    sendAudioTracks(tracks);
    applyTextTrackSelection(tracks);
    sendTextTracks(tracks);

    for (int i = 0; i < tracks.getGroups().size(); i++) {
      TrackGroup trackGroup = tracks.getGroups().get(i).getMediaTrackGroup();

      for (int j = 0; j < trackGroup.length; j++) {
        Metadata metadata = trackGroup.getFormat(j).metadata;

        if (metadata != null) {
          for (int k = 0; k < metadata.length(); k++) {
            final Metadata.Entry entry = metadata.get(k);
            if (entry instanceof IcyHeaders) {
              icyHeaders = (IcyHeaders) entry;
              broadcastImmediatePlaybackEvent();
            }
          }
        }
      }
    }
  }
  
  private void sendAudioTracks(Tracks tracks) {
    List<Map<String, Object>> audioTrackList = new ArrayList<>();
    Set<String> seen = new HashSet<>();

    for (int i = 0; i < tracks.getGroups().size(); i++) {
      Tracks.Group group = tracks.getGroups().get(i);
      if (group.getType() != C.TRACK_TYPE_AUDIO) continue;

      for (int j = 0; j < group.length; j++) {
        Format format = group.getTrackFormat(j);
        String key = format.language + "|" + format.channelCount + "|" + format.bitrate + "|" + format.sampleRate;
        if (!seen.add(key)) continue;
        Map<String, Object> trackMap = new HashMap<>();
        trackMap.put("groupIndex", i);
        trackMap.put("trackIndex", j);
        trackMap.put("isSelected", group.isTrackSelected(j));
        trackMap.put("id", format.id);
        trackMap.put("label", format.label);
        trackMap.put("language", format.language);
        trackMap.put("channelCount", format.channelCount);
        trackMap.put("sampleRate", format.sampleRate);
        trackMap.put("bitrate", format.bitrate);
        trackMap.put("mimeType", format.sampleMimeType);
        audioTrackList.add(trackMap);
      }
    }
    this.audioTracks = audioTrackList;
    broadcastImmediatePlaybackEvent();
  }

  public void setAudioTrack(String trackId) {
    if (trackId == null) {
      pendingAudioTrackId = null;
      clearAudioTrackOverride();
      return;
    }

    if (player.getCurrentTracks() == Tracks.EMPTY) {
      pendingAudioTrackId = trackId;
      return;
    }

    Tracks tracks = player.getCurrentTracks();
    for (int i = 0; i < tracks.getGroups().size(); i++) {
      Tracks.Group group = tracks.getGroups().get(i);
      if (group.getType() != C.TRACK_TYPE_AUDIO) continue;

      for (int j = 0; j < group.length; j++) {
        Format format = group.getTrackFormat(j);
        if (!trackId.equals(format.id)) continue;

        player.setTrackSelectionParameters(
          player.getTrackSelectionParameters()
            .buildUpon()
            .setOverrideForType(new TrackSelectionOverride(
              group.getMediaTrackGroup(),
              j
            ))
            .build()
        );
        return;
      }
    }
  }

  public void clearAudioTrackOverride() {
    player.setTrackSelectionParameters(
      player.getTrackSelectionParameters()
        .buildUpon()
        .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
        .build()
    );
  }

  public void setPendingAudioTrack(String trackId) {
    pendingAudioTrackId = trackId;
  }

  private void sendTextTracks(Tracks tracks) {
    List<Map<String, Object>> textTrackList = new ArrayList<>();

    for (int i = 0; i < tracks.getGroups().size(); i++) {
      Tracks.Group group = tracks.getGroups().get(i);
      if (group.getType() != C.TRACK_TYPE_TEXT) continue;

      for (int j = 0; j < group.length; j++) {
        Format format = group.getTrackFormat(j);
        Map<String, Object> trackMap = new HashMap<>();
        trackMap.put("groupIndex", i);
        trackMap.put("trackIndex", j);
        trackMap.put("isSelected", group.isTrackSelected(j));
        trackMap.put("isSupported", group.isTrackSupported(j));
        trackMap.put("id", textTrackId(format, i, j));
        trackMap.put("label", format.label);
        trackMap.put("language", format.language);
        trackMap.put("mimeType", textTrackMimeType(format));
        textTrackList.add(trackMap);
      }
    }
    this.textTracks = textTrackList;
    broadcastImmediatePlaybackEvent();
  }

  private static String textTrackId(Format format, int groupIndex, int trackIndex) {
    return format.id != null ? format.id : (groupIndex + ":" + trackIndex);
  }

  // -- subtitles get parsed during extraction, the original mime type survives in `codecs`.
  private static String textTrackMimeType(Format format) {
    if (MimeTypes.APPLICATION_MEDIA3_CUES.equals(format.sampleMimeType) && format.codecs != null) return format.codecs;
    return format.sampleMimeType;
  }

  /// text rendering stays off until a track is picked, so no cues are decoded needlessly.
  public void setTextTrack(String trackId) {
    selectedTextTrackId = trackId;
    if (subtitleText != null) {
      subtitleText = null;
      broadcastImmediatePlaybackEvent();
    }
    if (player != null) applyTextTrackSelection(player.getCurrentTracks());
  }

  private void clearTextTrackSelection() {
    selectedTextTrackId = null;
    if (subtitleText != null) {
      subtitleText = null;
      broadcastImmediatePlaybackEvent();
    }
    disableTextRendering();
  }

  private void disableTextRendering() {
    if (player == null) return;
    TrackSelectionParameters params = player.getTrackSelectionParameters();
    if (params.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT) && !hasTextOverride(params)) return;
    player.setTrackSelectionParameters(
      params.buildUpon()
        .clearOverridesOfType(C.TRACK_TYPE_TEXT)
        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
        .build()
    );
  }

  private static boolean hasTextOverride(TrackSelectionParameters params) {
    for (TrackSelectionOverride override : params.overrides.values()) {
      if (override.getType() == C.TRACK_TYPE_TEXT) return true;
    }
    return false;
  }

  /// selects [selectedTextTrackId] within [tracks], disabling text output when it can't be found.
  private void applyTextTrackSelection(Tracks tracks) {
    if (player == null) return;
    String trackId = selectedTextTrackId;
    boolean anySelected = false;

    for (int i = 0; i < tracks.getGroups().size(); i++) {
      Tracks.Group group = tracks.getGroups().get(i);
      if (group.getType() != C.TRACK_TYPE_TEXT) continue;

      for (int j = 0; j < group.length; j++) {
        boolean isSelected = group.isTrackSelected(j);
        anySelected |= isSelected;
        if (trackId == null || !trackId.equals(textTrackId(group.getTrackFormat(j), i, j))) continue;
        if (isSelected) return;

        player.setTrackSelectionParameters(
          player.getTrackSelectionParameters()
            .buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            .setOverrideForType(new TrackSelectionOverride(group.getMediaTrackGroup(), j))
            .build()
        );
        return;
      }
    }

    // -- nothing matched (or nothing wanted), never let exoplayer pick a track on its own.
    if (anySelected || trackId == null) disableTextRendering();
  }

  @Override
  public void onCues(CueGroup cueGroup) {
    String text = null;
    if (selectedTextTrackId != null && !cueGroup.cues.isEmpty()) {
      StringBuilder sb = new StringBuilder();
      for (int i = 0; i < cueGroup.cues.size(); i++) {
        CharSequence cueText = cueGroup.cues.get(i).text;
        if (cueText == null || cueText.length() == 0) continue;
        if (sb.length() > 0) sb.append('\n');
        sb.append(cueText);
      }
      if (sb.length() > 0) text = sb.toString();
    }

    if (text == null ? subtitleText == null : text.equals(subtitleText)) return;
    subtitleText = text;
    broadcastImmediatePlaybackEvent();
  }

  private boolean updatePositionIfChanged() {
    if (player == null) return false;
    final long position = getCurrentPosition();
    final boolean isAdvancing = player.getPlayWhenReady() && processingState == ProcessingState.ready;
    if (!isAdvancing && position == updatePosition) return false;
    updatePosition = position;
    updateTime = System.currentTimeMillis();
    return true;
  }

  private void updatePosition() {
    updatePosition = getCurrentPosition();
    updateTime = System.currentTimeMillis();
  }

  @Override
  public void onPositionDiscontinuity(PositionInfo oldPosition, PositionInfo newPosition, int reason) {
    updatePosition();
    updateCurrentIndex();
    switch (reason) {
      case Player.DISCONTINUITY_REASON_AUTO_TRANSITION:
        // -- new item, it deserves its own decoders fallback attempt.
        didFallbackForItem = false;
        clearTextTrackSelection();
        broadcastImmediatePlaybackEvent(true);
        break;
      case Player.DISCONTINUITY_REASON_SEEK:
        broadcastImmediatePlaybackEvent();
        break;
    }
  }

  @Override
  public void onTimelineChanged(Timeline timeline, int reason) {
    if (initialIndex != null) {
      int windowIndex = initialIndex != null ? initialIndex : 0;
      player.seekTo(windowIndex, C.TIME_UNSET);
      initialIndex = null;
    }
    final boolean didIndexChange = updateCurrentIndex();
    // -- live windows slide on every playlist refresh, shifting the position
    final boolean isLive = player.isCurrentMediaItemLive();
    if (isLive) updatePosition();
    if (didIndexChange || isLive) {
      broadcastImmediatePlaybackEvent();
    }
    if (player.getPlaybackState() == Player.STATE_ENDED) {
      try {
        if (player.getPlayWhenReady()) {
          if (lastPlaylistLength == 0 && player.getMediaItemCount() > 0) {
            player.seekTo(0, 0L);
          } else if (player.hasNextMediaItem()) {
            player.seekToNextMediaItem();
          }
        } else {
          if (player.getCurrentMediaItemIndex() < player.getMediaItemCount()) {
            player.seekTo(player.getCurrentMediaItemIndex(), 0L);
          }
        }
      } catch (Exception e) {
        e.printStackTrace();
      }
    }
    lastPlaylistLength = player.getMediaItemCount();
  }

  private boolean updateCurrentIndex() {
    Integer newIndex = player.getCurrentMediaItemIndex();
    // newIndex is never null.
    // currentIndex is sometimes null.
    if (!newIndex.equals(currentIndex)) {
      currentIndex = newIndex;
      return true;
    }
    return false;
  }

  @Override
  public void onPlayWhenReadyChanged(boolean playWhenReady, int reason) {
    updatePosition();
    broadcastImmediatePlaybackEvent();
  }

  @Override
  public void onPlaybackStateChanged(int playbackState) {
    switch (playbackState) {
      case Player.STATE_READY:
        if (preferFfmpegIfAudioMissing()) return;
        if (player.getPlayWhenReady())
          updatePosition();
        processingState = ProcessingState.ready;
        broadcastImmediatePlaybackEvent();
        sendVideoInfo();
        sendAudioTracks(player.getCurrentTracks());
        ppLoopingPlayer(player.getPlayWhenReady());
        if (prepareResult != null) {
          Map<String, Object> response = new HashMap<>();
          final boolean hasDuration = getDuration() != C.TIME_UNSET && !player.isCurrentMediaItemLive();
          response.put("duration", hasDuration ? (1000 * getDuration()) : null);
          prepareResult.success(response);
          prepareResult = null;
          if (pendingAudioAttributes != null) {
            player.setAudioAttributes(pendingAudioAttributes, false);
            pendingAudioAttributes = null;
          }
        }
        if (seekResult != null) {
          completeSeek();
        }
        if (pendingAudioTrackId != null) {
          setAudioTrack(pendingAudioTrackId);
          pendingAudioTrackId = null;
        }
        break;
      case Player.STATE_BUFFERING:
        ppLoopingPlayer(false);
        updatePositionIfChanged();
        if (processingState != ProcessingState.buffering && processingState != ProcessingState.loading) {
          processingState = ProcessingState.buffering;
          broadcastImmediatePlaybackEvent();
        }
        startWatchingBuffer();
        break;
      case Player.STATE_ENDED:
        if (preferFfmpegIfAudioMissing()) return;
        ppLoopingPlayer(false);
        if (processingState != ProcessingState.completed) {
          updatePosition();
          processingState = ProcessingState.completed;
          broadcastImmediatePlaybackEvent();
        }
        if (prepareResult != null) {
          Map<String, Object> response = new HashMap<>();
          prepareResult.success(response);
          prepareResult = null;
          if (pendingAudioAttributes != null) {
            player.setAudioAttributes(pendingAudioAttributes, false);
            pendingAudioAttributes = null;
          }
        }
        if (playResult != null) {
          playResult.success(new HashMap<String, Object>());
          playResult = null;
        }
        break;
    }
  }

  @Override
  public void onPlayerError(PlaybackException error) {
    if (!didFallbackForItem){
        int code = error.errorCode;
        if (code == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ||
            code == PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED ||
            code == PlaybackException.ERROR_CODE_DECODING_FAILED ||
            code == PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES ||
            code == PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED) {
            fallbackRenderer();
            return;
        }
        // -- a stalled output needs a new audio track, not other decoders
        if (isStuckPlayingError(error)) {
            didFallbackForItem = true;
            rebuildPlayer();
            return;
        }
    }
      
    if (error instanceof ExoPlaybackException) {
      final ExoPlaybackException exoError = (ExoPlaybackException) error;
      if (handledVideoError == false && this.mediaSource instanceof MergingMediaSource) {
        videoEventChannel.error("VIDEO_ERROR", "Error playing video", error);
        handledVideoError = true;
        this.videoOptions = null;
        setSourceKeepingPosition(this.audioSource);
        return;
      }
      if (preferFfmpegIfUnsupported(exoError)) return;
      String errorMessage = exoError.getMessage();
      switch (exoError.type) {
        case ExoPlaybackException.TYPE_SOURCE:
          Log.e(TAG, "TYPE_SOURCE: " + exoError.getSourceException().getMessage());
          break;

        case ExoPlaybackException.TYPE_RENDERER:
          Log.e(TAG, "TYPE_RENDERER: " + exoError.getRendererException().getMessage());
          break;

        case ExoPlaybackException.TYPE_UNEXPECTED:
          final String unexpectedError = exoError.getUnexpectedException().toString();
          Log.e(TAG, "TYPE_UNEXPECTED: " + unexpectedError);
          errorMessage += ": " + unexpectedError;
          break;

        default:
          Log.e(TAG, "default ExoPlaybackException: " + exoError.getUnexpectedException().getMessage());
      }
      // TODO: send both errorCode and type
      sendError(String.valueOf(exoError.type), errorMessage);
    } else {
      Log.e(TAG, "default PlaybackException: " + error.getMessage());
      sendError(String.valueOf(error.errorCode), error.getMessage());
    }
    errorCount++;
    // if (player.hasNextMediaItem() && currentIndex != null && errorCount <= 5) {
    //   int nextIndex = currentIndex + 1;
    //   Timeline timeline = player.getCurrentTimeline();
    //   // This condition is due to: https://github.com/ryanheise/just_audio/pull/310
    //   if (nextIndex < timeline.getWindowCount()) {
    //     // TODO: pass in initial position here.
    //     player.setMediaSource(mediaSource);
    //     player.prepare();
    //     player.seekTo(nextIndex, 0);
    //   }
    // }
  }

  private static boolean isStuckPlayingError(PlaybackException error) {
    final Throwable cause = error.getCause();
    if (!(cause instanceof StuckPlayerException)) return false;
    return ((StuckPlayerException) cause).stuckType == StuckPlayerException.STUCK_PLAYING_NO_PROGRESS;
  }

  private void completeSeek() {
    seekPos = null;
    seekResult.success(new HashMap<String, Object>());
    seekResult = null;
  }

  @Override
  public void onMethodCall(final MethodCall call, final Result result) {
    ensurePlayerInitialized();

    try {
      switch (call.method) {
        case "load":
          final Long initialPosition = getLong(call.argument("initialPosition"));
          final Integer initialIndex = call.argument("initialIndex");
          final String audioTrackId = call.argument("audioTrackId");
          final Boolean keepOldVideoSource = call.argument("keepOldVideoSource");
          final Map<?, ?> videoOptionsMap = call.argument("videoOptions");
          final VideoOptions videoOptions = videoOptionsMap == null ? null
              : VideoOptions.fromMap(videoOptionsMap, getVideoSource(videoOptionsMap));
          final long initialPositionFinal = initialPosition == null ? C.TIME_UNSET : initialPosition / 1000;
          final MediaSource audioSource = getAudioSource(call.argument("audioSource"));
          load(audioSource, videoOptions, initialPositionFinal, initialIndex, audioTrackId, keepOldVideoSource, result);
          break;
        case "setVideo":
          setVideoOptions(call.argument("video"));
          result.success(new HashMap<String, Object>());
          break;
        case "setAudioTrack":
          String trackId = call.argument("trackId");
          setAudioTrack(trackId);
          result.success(new HashMap<String, Object>());
          break;
        case "setTextTrack":
          setTextTrack(call.argument("trackId"));
          result.success(new HashMap<String, Object>());
          break;
        case "play":
          play(result);
          break;
        case "pause":
          pause();
          result.success(new HashMap<String, Object>());
          break;
        case "setVolume":
          setVolume((float) ((double) ((Double) call.argument("volume"))));
          result.success(new HashMap<String, Object>());
          break;
        case "setSpeed":
          setSpeed((float) ((double) ((Double) call.argument("speed"))));
          result.success(new HashMap<String, Object>());
          break;
        case "setPitch":
          setPitch((float) ((double) ((Double) call.argument("pitch"))));
          result.success(new HashMap<String, Object>());
          break;
        case "setSkipSilence":
          setSkipSilenceEnabled((Boolean) call.argument("enabled"));
          result.success(new HashMap<String, Object>());
          break;
        case "setLoopMode":
          setLoopMode((Integer) call.argument("loopMode"));
          result.success(new HashMap<String, Object>());
          break;
        case "setShuffleMode":
          setShuffleModeEnabled((Integer) call.argument("shuffleMode") == 1);
          result.success(new HashMap<String, Object>());
          break;
        case "setShuffleOrder":
          setShuffleOrder(call.argument("audioSource"));
          result.success(new HashMap<String, Object>());
          break;
        case "setAutomaticallyWaitsToMinimizeStalling":
          result.success(new HashMap<String, Object>());
          break;
        case "setCanUseNetworkResourcesForLiveStreamingWhilePaused":
          result.success(new HashMap<String, Object>());
          break;
        case "setPreferredPeakBitRate":
          result.success(new HashMap<String, Object>());
          break;
        case "seek":
          Long position = getLong(call.argument("position"));
          Integer index = call.argument("index");
          seek(position == null ? C.TIME_UNSET : position / 1000, index, result);
          break;
        case "concatenatingInsertAll":
          concatenating(call.argument("id")).addMediaSources(call.argument("index"),
              getAudioSources(call.argument("children")), handler, () -> result.success(new HashMap<String, Object>()));
          concatenating(call.argument("id")).setShuffleOrder(decodeShuffleOrder(call.argument("shuffleOrder")));
          break;
        case "concatenatingRemoveRange":
          concatenating(call.argument("id")).removeMediaSourceRange(call.argument("startIndex"),
              call.argument("endIndex"), handler, () -> result.success(new HashMap<String, Object>()));
          concatenating(call.argument("id")).setShuffleOrder(decodeShuffleOrder(call.argument("shuffleOrder")));
          break;
        case "concatenatingMove":
          concatenating(call.argument("id")).moveMediaSource(call.argument("currentIndex"), call.argument("newIndex"),
              handler, () -> result.success(new HashMap<String, Object>()));
          concatenating(call.argument("id")).setShuffleOrder(decodeShuffleOrder(call.argument("shuffleOrder")));
          break;
        case "setAndroidAudioAttributes":
          setAudioAttributes(call.argument("contentType"), call.argument("flags"), call.argument("usage"));
          result.success(new HashMap<String, Object>());
          break;
        case "audioEffectSetEnabled":
          audioEffectSetEnabled(call.argument("type"), call.argument("enabled"));
          result.success(new HashMap<String, Object>());
          break;
        case "androidLoudnessEnhancerSetTargetGain":
          loudnessEnhancerSetTargetGain(call.argument("targetGain"));
          result.success(new HashMap<String, Object>());
          break;
        case "androidEqualizerGetParameters":
          result.success(equalizerAudioEffectGetParameters());
          break;
        case "androidEqualizerBandSetGain":
          equalizerBandSetGain(call.argument("bandIndex"), call.argument("gain"));
          result.success(new HashMap<String, Object>());
          break;
        case "androidBassBoostSetStrength":
          bassBoostSetStrength((Double) call.argument("strength"));
          result.success(new HashMap<String, Object>());
          break;
        case "getCurrentPreset":
          result.success(getCurrentPreset());
          break;
        case "getEqualizerPresets":
          result.success(getPresets());
          break;
        case "setEqualizerPreset":
          result.success(setPreset(call.argument("index")));
          break;
        default:
          result.notImplemented();
          break;
      }
    } catch (IllegalStateException e) {
      e.printStackTrace();
      result.error("Illegal state: " + e.getMessage(), null, null);
    } catch (Exception e) {
      e.printStackTrace();
      result.error("Error: " + e, null, null);
    } finally {
      broadcastPendingPlaybackEvent();
    }
  }

  private ShuffleOrder decodeShuffleOrder(List<Integer> indexList) {
    int[] shuffleIndices = new int[indexList.size()];
    for (int i = 0; i < shuffleIndices.length; i++) {
      shuffleIndices[i] = indexList.get(i);
    }
    return new ShuffleOrder.DefaultShuffleOrder(shuffleIndices, random.nextLong());
  }

  private static int[] shuffle(int length, Integer firstIndex) {
    final int[] shuffleOrder = new int[length];
    for (int i = 0; i < length; i++) {
      final int j = random.nextInt(i + 1);
      shuffleOrder[i] = shuffleOrder[j];
      shuffleOrder[j] = i;
    }
    if (firstIndex != null) {
      for (int i = 1; i < length; i++) {
        if (shuffleOrder[i] == firstIndex) {
          final int v = shuffleOrder[0];
          shuffleOrder[0] = shuffleOrder[i];
          shuffleOrder[i] = v;
          break;
        }
      }
    }
    return shuffleOrder;
  }

  // Create a shuffle order optionally fixing the first index.
  private ShuffleOrder createShuffleOrder(int length, Integer firstIndex) {
    int[] shuffleIndices = shuffle(length, firstIndex);
    return new ShuffleOrder.DefaultShuffleOrder(shuffleIndices, random.nextLong());
  }

  private androidx.media3.exoplayer.source.ConcatenatingMediaSource concatenating(final Object index) {
    return (androidx.media3.exoplayer.source.ConcatenatingMediaSource) mediaSources.get((String) index);
  }

  private void setShuffleOrder(final Object json) {
    Map<?, ?> map = (Map<?, ?>) json;
    String id = mapGet(map, "id");
    MediaSource mediaSource = mediaSources.get(id);
    if (mediaSource == null)
      return;
    switch ((String) mapGet(map, "type")) {
      case "concatenating":
        player.setShuffleOrder(decodeShuffleOrder(mapGet(map, "shuffleOrder")));
        List<Object> children = mapGet(map, "children");
        for (Object child : children) {
          setShuffleOrder(child);
        }
        break;
      case "looping":
        setShuffleOrder(mapGet(map, "child"));
        break;
    }
  }

  private MediaSource getVideoSource(final Map<?, ?> videoOptionsMap) {
    Map<?, ?> map = (Map<?, ?>) videoOptionsMap.get("videoSource");
    String id = (String) map.get("id");
    MediaSource videoSource = videoSources.get(id);
    if (videoSource == null) {
      // -- FFmpeg only gives sound, next to the audio source it would play twice
      final boolean canUseFfmpeg = Boolean.TRUE.equals(videoOptionsMap.get("videoOnly"));
      videoSource = decodeSource(map, canUseFfmpeg);
      videoSources.put(id, videoSource);
    }
    return videoSource;
  }

  private MediaSource getAudioSource(final Object json) {
    Map<?, ?> map = (Map<?, ?>) json;
    String id = (String) map.get("id");
    MediaSource mediaSource = mediaSources.get(id);
    if (mediaSource == null) {
      mediaSource = decodeSource(map, true);
      mediaSources.put(id, mediaSource);
    }
    return mediaSource;
  }

  private MediaSource decodeSource(final Object json, final boolean canUseFfmpeg) {
    Map<?, ?> map = (Map<?, ?>) json;
    String id = (String) map.get("id");
    switch ((String) map.get("type")) {
      case "progressive":
        final DataSource.Factory dataSourceFactory = buildDataSourceFactory();
        final Uri uri = Uri.parse((String) map.get("uri"));
        if (!canUseFfmpeg) {
          return new ProgressiveMediaSource.Factory(dataSourceFactory, extractorsFactory)
              .createMediaSource(new MediaItem.Builder().setUri(uri).setTag(id).build());
        }
        final FfmpegFallbackExtractor.Factory ffmpegFallback = new FfmpegFallbackExtractor.Factory(dataSourceFactory, extractorsFactory);
        return new ProgressiveMediaSource.Factory(dataSourceFactory, ffmpegFallback)
            .createMediaSource(new MediaItem.Builder().setUri(uri).setTag(ffmpegFallback).build());
      case "dash":
        return new DashMediaSource.Factory(buildDataSourceFactory()).createMediaSource(new MediaItem.Builder()
            .setUri(Uri.parse((String) map.get("uri"))).setMimeType(MimeTypes.APPLICATION_MPD).setTag(id).build());
      case "hls":
        return new HlsMediaSource.Factory(buildDataSourceFactory()).createMediaSource(new MediaItem.Builder()
            .setUri(Uri.parse((String) map.get("uri"))).setMimeType(MimeTypes.APPLICATION_M3U8).build());
      case "silence":
        return new SilenceMediaSource.Factory().setDurationUs(getLong(map.get("duration"))).setTag(id)
            .createMediaSource();
      case "concatenating":
        MediaSource[] mediaSources = getAudioSourcesArray(map.get("children"));
        return new androidx.media3.exoplayer.source.ConcatenatingMediaSource(false, // isAtomic
            (Boolean) map.get("useLazyPreparation"), decodeShuffleOrder(mapGet(map, "shuffleOrder")), mediaSources);
      case "clipping":
        Long start = getLong(map.get("start"));
        Long end = getLong(map.get("end"));
        return new ClippingMediaSource(getAudioSource(map.get("child")), start != null ? start : 0,
            end != null ? end : C.TIME_END_OF_SOURCE);
      case "looping":
        Integer count = (Integer) map.get("count");
        MediaSource looperChild = getAudioSource(map.get("child"));
        MediaSource[] looperChildren = new MediaSource[count];
        for (int i = 0; i < looperChildren.length; i++) {
          looperChildren[i] = looperChild;
        }
        return new androidx.media3.exoplayer.source.ConcatenatingMediaSource(looperChildren);
      default:
        throw new IllegalArgumentException("Unknown AudioSource type: " + map.get("type"));
    }
  }

  private MediaSource[] getAudioSourcesArray(final Object json) {
    List<MediaSource> mediaSources = getAudioSources(json);
    MediaSource[] mediaSourcesArray = new MediaSource[mediaSources.size()];
    mediaSources.toArray(mediaSourcesArray);
    return mediaSourcesArray;
  }

  private List<MediaSource> getAudioSources(final Object json) {
    if (!(json instanceof List))
      throw new RuntimeException("List expected: " + json);
    List<?> audioSources = (List<?>) json;
    List<MediaSource> mediaSources = new ArrayList<MediaSource>();
    for (int i = 0; i < audioSources.size(); i++) {
      mediaSources.add(getAudioSource(audioSources.get(i)));
    }
    return mediaSources;
  }

  private AudioEffect decodeAudioEffect(final Object json, int audioSessionId) {
    Map<?, ?> map = (Map<?, ?>) json;
    String type = (String) map.get("type");
    try {
      switch (type) {
        case "AndroidLoudnessEnhancer":
          if (Build.VERSION.SDK_INT < 19)
            throw new RuntimeException("AndroidLoudnessEnhancer requires minSdkVersion >= 19");
          int targetGain = (int) Math.round((((Double) map.get("targetGain")) * 100.0));
          LoudnessEnhancer loudnessEnhancer = new LoudnessEnhancer(audioSessionId);
          loudnessEnhancer.setTargetGain(targetGain);
          return loudnessEnhancer;
        case "AndroidEqualizer":
          Equalizer equalizer = new Equalizer(0, audioSessionId);
          return equalizer;
        case "AndroidBassBoost":
          BassBoost bassBoost = new BassBoost(0, audioSessionId);
          short strength = (short) Math.round(((Double) map.get("strength")) * 1000.0);
          bassBoost.setStrength(strength);
          return bassBoost;
        default:
          throw new IllegalArgumentException("Unknown AudioEffect type: " + map.get("type"));
      }
    } catch (Exception ignore) {
      return null;
    }
  }

  private void bassBoostSetStrength(double strength) {
    short strengthMillis = (short) Math.round(strength * 1000.0);
    ((BassBoost) audioEffectsMap.get("AndroidBassBoost")).setStrength(strengthMillis);
    updateRawAudioEffect("AndroidBassBoost", "strength", strength);
  }

  private void clearAudioEffects() {
    for (AudioEffect eff : audioEffects) {
      try {
        eff.release();
      } catch (Exception e) {
        //
      }
    }
    audioEffects.clear();
    audioEffectsMap.clear();
  }

  private DataSource.Factory buildDataSourceFactory() {
    String userAgent = Util.getUserAgent(context, "just_audio");
    DataSource.Factory httpDataSourceFactory = new DefaultHttpDataSource.Factory().setUserAgent(userAgent)
        .setAllowCrossProtocolRedirects(true);
    return new DefaultDataSource.Factory(context, httpDataSourceFactory);
  }

  private void load(final MediaSource audioSource, final VideoOptions videoOptions, final long initialPosition,
      final Integer initialIndex, final String audioTrackId, final Boolean keepOldVideoSource, final Result result) {
    this.pendingAudioTrackId = audioTrackId;
    this.audioTracks = null;
    this.textTracks = null;
    this.subtitleText = null;
    this.initialIndex = initialIndex;
    this.audioSource = audioSource;
    resetDecodersStrategy();
    stuckBufferingSinceMs = 0;
    clearTextTrackSelection();
    currentIndex = initialIndex != null ? initialIndex : 0;
    switch (processingState) {
      case none:
        break;
      case loading:
        abortExistingConnection();
        player.stop();
        break;
      default:
        player.stop();
        break;
    }
    errorCount = 0;
    prepareResult = result;
    updatePosition();
    processingState = ProcessingState.loading;
    enqueuePlaybackEvent();

    // always update video source, unless specified.
    if (keepOldVideoSource != true) {
      this.videoOptions = videoOptions;
      this.handledVideoError = false;
      sendDisposeVideo();
    }

    Boolean setLoopPlayer = false;

    // TODO: pass in initial position here.
    if (this.videoOptions != null) {
      if (this.videoOptions.videoOnly == true) {
        this.mediaSource = videoOptions.source;
      } else if (this.videoOptions.loop == true) {
        this.mediaSource = audioSource;
        setLoopPlayer = true;
      } else {
        this.mediaSource = mergeWithVideo(audioSource, videoOptions);
      }
    } else {
      this.mediaSource = audioSource;
    }

    if (setLoopPlayer) {
      updateLoopingPlayer();
    } else {
      disposeLoopingPlayer();
    }

    player.setMediaSource(this.mediaSource);

    if (initialPosition != C.TIME_UNSET) {
      player.seekTo(initialPosition);
    }

    // player.setVideoSurface(surface);
    player.prepare();
  }

  private void setVideoOptions(final Map<?, ?> map) {
    sendDisposeVideo();

    final MediaSource videoSource = map == null ? null : getVideoSource(map);
    final VideoOptions videoOptions = map == null ? null : VideoOptions.fromMap(map, videoSource);
    this.videoOptions = videoOptions;
    this.handledVideoError = false;

    final Boolean silentVideoDisposal = false;

    if (videoOptions != null && videoOptions.loop == true) {
      if (this.mediaSource instanceof MergingMediaSource) setSourceKeepingPosition(this.audioSource);
      updateLoopingPlayer();
    } else {
      disposeLoopingPlayer();
      MediaSource finalSource = null;
      if (videoSource != null) {
        // -- null when freed, nothing to merge with until the next load.
        if (this.audioSource != null) finalSource = mergeWithVideo(this.audioSource, videoOptions);
      } else {
        // null video, remove if was set before
        if (this.mediaSource instanceof MergingMediaSource) {
          if (silentVideoDisposal) {
            sendDisposeVideo();
          } else {
            finalSource = this.audioSource;
          }
        }
        // else {} // video is null && current source is already audio only, do nothing.
      }

      if (finalSource != null) setSourceKeepingPosition(finalSource);
    }

  }

  private static MediaSource mergeWithVideo(final MediaSource audioSource, final VideoOptions videoOptions) {
    final long videoStartOffsetUs = videoOptions.startOffsetUs;
    if (videoStartOffsetUs <= 0) return new MergingMediaSource(audioSource, videoOptions.source);

    // -- adjusting period offsets lines the clipped video up with the audio start.
    final MediaSource clippedVideoSource = new ClippingMediaSource.Builder(videoOptions.source).setStartPositionUs(videoStartOffsetUs).build();
    return new MergingMediaSource(true, false, audioSource, clippedVideoSource);
  }

  private void setSourceKeepingPosition(final MediaSource source) {
    this.mediaSource = source;
    final int windowIndex = player.getCurrentMediaItemIndex();
    final long currentPosition = player.getCurrentPosition();
    final long position = Math.max(0, currentPosition);
    player.setMediaSource(source);
    player.seekTo(windowIndex, position);
    player.prepare();
  }

  private void updateLoopingPlayer() {
    if (this.videoOptions != null) {
      if (loopingPlayer == null) {
        // -- ensure initialized
        ExoPlayer.Builder builder = new ExoPlayer.Builder(context);

        // using same load control require also same looper
        // if (loadControl != null) {
        // builder.setLoadControl(loadControl.build());
        // }
        loopingPlayer = builder.build();
        // -- the main player has the audio, a muted track would still be decoded and mixed
        loopingPlayer.setTrackSelectionParameters(
          loopingPlayer.getTrackSelectionParameters()
            .buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
            .build()
        );
        if (surface != null) {
          loopingPlayer.setVideoSurface(surface);
        }
      }
      loopingPlayer.setMediaSource(this.videoOptions.source);
      loopingPlayer.prepare();
      loopingPlayer.setRepeatMode(Player.REPEAT_MODE_ONE);
      loopingPlayer.addListener(new Player.Listener() {
        @Override
        public void onPlaybackStateChanged(int state) {
          if (state == Player.STATE_READY) {
            sendVideoInfo();
          }
        }
      });
      ppLoopingPlayer(player.getPlayWhenReady());
    } else {
      disposeLoopingPlayer();
    }
  }

  private void disposeLoopingPlayer() {
    if (loopingPlayer != null) {
      loopingPlayer.clearVideoSurface();
      loopingPlayer.release();
      loopingPlayer = null;
    }
  }

  private void sendDisposeVideo() {
    // player.clearVideoSurface();
    final Map<String, Integer> event = new HashMap<>();
    event.put("textureId", -1);
    videoEventChannel.success(event);
  }

  /// nothing shows the texture without a started activity. only the video track goes off, sources keep loading and caching.
  void setVideoHidden(boolean hidden) {
    if (videoHidden == hidden) return;
    videoHidden = hidden;
    if (player == null) return;
    player.setTrackSelectionParameters(
      player.getTrackSelectionParameters()
        .buildUpon()
        .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, hidden)
        .build()
    );
    ppLoopingPlayer(player.getPlayWhenReady());
    // -- the looping player only got paused, its format is there already
    if (!hidden && videoInfoOutdated && loopingPlayer != null) sendVideoInfo();
  }

  @Override
  public void onRenderedFirstFrame() {
    if (videoInfoOutdated) sendVideoInfo();
  }

  private void sendVideoInfo() {
    videoInfoOutdated = videoHidden;
    if (videoHidden) return;
    final Map<String, Object> videoInfoMap = new HashMap<String, Object>();
    final Format videoInfo = (loopingPlayer != null ? loopingPlayer : player).getVideoFormat();
    videoInfoMap.put("textureId", videoOptions == null || videoInfo == null || surfaceTextureEntry == null ? -1 : surfaceTextureEntry.id());
    if (videoInfo != null) {
      videoInfoMap.put("id", videoInfo.id);
      videoInfoMap.put("width", videoInfo.width);
      videoInfoMap.put("height", videoInfo.height);
      videoInfoMap.put("frameRate", videoInfo.frameRate);
      videoInfoMap.put("bitrate", videoInfo.bitrate);
      videoInfoMap.put("sampleRate", videoInfo.sampleRate);
      videoInfoMap.put("encoderDelay", videoInfo.encoderDelay);
      videoInfoMap.put("rotationDegrees", videoInfo.rotationDegrees);
      videoInfoMap.put("containerMimeType", videoInfo.containerMimeType);
      videoInfoMap.put("label", videoInfo.label);
      videoInfoMap.put("language", videoInfo.language);
    }
    videoEventChannel.success(videoInfoMap);
  }

  private void ensurePlayerInitialized() {
    if (player == null) {
      ExoPlayer.Builder builder = new ExoPlayer.Builder(context);
      if (loadControl != null) {
        builder.setLoadControl(loadControl);
      }
      if (livePlaybackSpeedControl != null) {
        builder.setLivePlaybackSpeedControl(livePlaybackSpeedControl);
      }

      // -- silences over 2 s shrink to 2 s, anything under -50 dBFS is silent, like the desktop player
      final long silenceDurationUs = 2_000_000;
      final short silenceThresholdPCM = 104;

      final int rendererMode = rendererTier == RendererTier.HW
                    ? DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON
                    : DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER;

      final boolean softwareTier = rendererTier == RendererTier.SW;
      final boolean bitPerfect = outputManager.isBitPerfectEnabled();
      RenderersFactory renderersFactory = new DefaultRenderersFactory(context) {
        // -- ffmpeg is the only real software video path (MediaCodec software decoders are 8-bit only).
        // -- HW tier: last resort behind MediaCodec, SW tier: first choice.
        @Override
        protected void buildVideoRenderers(Context context, int extensionRendererMode, MediaCodecSelector mediaCodecSelector,
            boolean enableDecoderFallback, Handler eventHandler, VideoRendererEventListener eventListener,
            long allowedVideoJoiningTimeMs, ArrayList<Renderer> out) {
          super.buildVideoRenderers(context, extensionRendererMode, mediaCodecSelector, enableDecoderFallback, eventHandler,
              eventListener, allowedVideoJoiningTimeMs, out);
          for (int i = out.size() - 1; i >= 0; i--) {
            if (out.get(i) instanceof ExperimentalFfmpegVideoRenderer) out.remove(i);
          }
          Renderer ffmpegVideo = new ExperimentalFfmpegVideoRenderer(
              allowedVideoJoiningTimeMs,
              eventHandler,
              eventListener,
              MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY,
              Runtime.getRuntime().availableProcessors(),
              /* numInputBuffers= */ 4,
              /* numOutputBuffers= */ 4,
              /* yieldToMediaCodec= */ !softwareTier);
          if (softwareTier) {
            out.add(0, ffmpegVideo);
          } else {
            out.add(ffmpegVideo);
          }
        }

        @Override
        protected void buildMiscellaneousRenderers(Context context, Handler extensionRendererHandler,
            int extensionRendererMode, ArrayList<Renderer> out) {
          super.buildMiscellaneousRenderers(context, extensionRendererHandler, extensionRendererMode, out);
          out.add(new PositionObserverRenderer());
        }

        // -- libflac outputs the file's own bit depth, MediaCodec would hand bit-perfect a 16-bit or float stream.
        @Override
        protected void buildAudioRenderers(Context context, int extensionRendererMode, MediaCodecSelector mediaCodecSelector,
            boolean enableDecoderFallback, AudioSink audioSink, Handler eventHandler, AudioRendererEventListener eventListener,
            ArrayList<Renderer> out) {
          super.buildAudioRenderers(context, extensionRendererMode, mediaCodecSelector, enableDecoderFallback, audioSink,
              eventHandler, eventListener, out);
          if (!bitPerfect) return;
          for (int i = 0; i < out.size(); i++) {
            if (out.get(i) instanceof LibflacAudioRenderer) {
              out.add(0, out.remove(i));
              break;
            }
          }
        }

        @Override
        protected AudioSink buildAudioSink(Context context, boolean enableFloatOutput,
            boolean enableAudioOutputPlaybackParams) {
          return new DefaultAudioSink.Builder(context)
              .setAudioProcessorChain(new PlaybackAudioProcessorChain(
                  new RateConverterAudioProcessor(outputManager::getMixerTargetSampleRate),
                  new SilenceSkippingAudioProcessor(silenceDurationUs, 0f, silenceDurationUs, 0, silenceThresholdPCM),
                  new RateConverterAudioProcessor(outputManager::getUsbTargetSampleRate)))
              .setEnableFloatOutput(true)
              .setEnableAudioOutputPlaybackParameters(enableAudioOutputPlaybackParams)
              .setAudioOutputProvider(new BitPerfectAudioOutputProvider(
                  new AudioTrackAudioOutputProvider.Builder(context).build(), outputManager))
              .build();
        }
      }.setExtensionRendererMode(rendererMode)
          .setMediaCodecSelector(rendererTier == RendererTier.SW ? SOFTWARE_FIRST_CODEC_SELECTOR : NO_VENDOR_LOSSLESS_CODEC_SELECTOR)
          .setEnableDecoderFallback(true)
          .setVideoRendererEarlySchedulingThresholdUs(VIDEO_EARLY_RELEASE_US)
          .setEnableMediaCodecVideoRendererDurationToProgressUs(true);

      builder.setRenderersFactory(renderersFactory);
      player = builder.build();
      // -- text rendering stays off until a subtitle track is explicitly picked
      player.setTrackSelectionParameters(
        player.getTrackSelectionParameters()
          .buildUpon()
          .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
          .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, videoHidden)
          .build()
      );
      player.setPreferredAudioDevice(outputManager.getPreferredDevice());
      setAudioSessionId(player.getAudioSessionId());
      if (surface != null) {
        player.setVideoSurface(surface);
      }
      player.addListener(this);
      player.addAnalyticsListener(signalPathListener);
    }
  }

  private final AnalyticsListener signalPathListener = new AnalyticsListener() {
    @Override
    public void onAudioInputFormatChanged(EventTime eventTime, Format format, @Nullable DecoderReuseEvaluation decoderReuseEvaluation) {
      outputManager.onSourceFormat(format);
    }

    @Override
    public void onAudioDecoderInitialized(EventTime eventTime, String decoderName, long initializedTimestampMs, long initializationDurationMs) {
      outputManager.onDecoderInitialized(decoderName);
    }
  };

  void setPreferredAudioDevice(AudioDeviceInfo device) {
    if (player != null) player.setPreferredAudioDevice(device);
  }

  /// the sink picks bit-perfect or processed output when it configures a stream, re-preparing
  /// re-runs that choice after the output device changed.
  void reloadForAudioOutput() {
    if (player == null || mediaSource == null || processingState == ProcessingState.none) return;
    setSourceKeepingPosition(mediaSource);
  }

  /// true when it was playing, so a usb claim can resume it.
  boolean pauseForAudioOutput() {
    if (player == null || !player.getPlayWhenReady()) return false;
    pause();
    return true;
  }

  void resumeForAudioOutput() {
    if (player == null || player.getPlayWhenReady()) return;
    player.setPlayWhenReady(true);
    ppLoopingPlayer(true);
    updatePosition();
  }

  /// bit-perfect also changes the renderers order, which needs a new player.
  void rebuildForAudioOutput() {
    if (player == null) return;
    rebuildPlayer();
  }

  private void setAudioAttributes(int contentType, int flags, int usage) {
    AudioAttributes.Builder builder = new AudioAttributes.Builder();
    builder.setContentType(contentType);
    builder.setFlags(flags);
    builder.setUsage(usage);
    // builder.setAllowedCapturePolicy((Integer)json.get("allowedCapturePolicy"));
    AudioAttributes audioAttributes = builder.build();
    if (processingState == ProcessingState.loading) {
      // audio attributes should be set either before or after loading to
      // avoid an ExoPlayer glitch.
      pendingAudioAttributes = audioAttributes;
    } else {
      player.setAudioAttributes(audioAttributes, false);
    }
  }

  @SuppressWarnings("unchecked")
  private void updateRawAudioEffect(String type, String key, Object value) {
    for (Object raw : rawAudioEffects) {
      Map<String, Object> map = (Map<String, Object>) raw;
      if (type.equals(map.get("type"))) {
        map.put(key, value);
        break;
      }
    }
  }


  private void audioEffectSetEnabled(String type, boolean enabled) {
    audioEffectsMap.get(type).setEnabled(enabled);
    updateRawAudioEffect(type, "enabled", enabled);
  }

  @SuppressLint("NewApi")
  private void loudnessEnhancerSetTargetGain(double targetGain) {
    int targetGainMillibels = (int) Math.round(targetGain * 100.0);
    ((LoudnessEnhancer) audioEffectsMap.get("AndroidLoudnessEnhancer")).setTargetGain(targetGainMillibels);
    updateRawAudioEffect("AndroidLoudnessEnhancer", "targetGain", targetGain);
  }

  private Map<String, Object> equalizerAudioEffectGetParameters() {
    Equalizer equalizer = (Equalizer) audioEffectsMap.get("AndroidEqualizer");
    ArrayList<Object> rawBands = new ArrayList<>();
    for (short i = 0; i < equalizer.getNumberOfBands(); i++) {
      rawBands.add(mapOf("index", i, "lowerFrequency", (double) equalizer.getBandFreqRange(i)[0] / 1000.0,
          "upperFrequency", (double) equalizer.getBandFreqRange(i)[1] / 1000.0, "centerFrequency",
          (double) equalizer.getCenterFreq(i) / 1000.0, "gain", equalizer.getBandLevel(i) / 100.0));
    }
    return mapOf("parameters", mapOf("minDecibels", equalizer.getBandLevelRange()[0] / 100.0, "maxDecibels",
        equalizer.getBandLevelRange()[1] / 100.0, "bands", rawBands));
  }

  private void equalizerBandSetGain(int bandIndex, double gain) {
    ((Equalizer) audioEffectsMap.get("AndroidEqualizer")).setBandLevel((short) bandIndex,
        (short) (Math.round(gain * 100.0)));
  }

  private Short getCurrentPreset() {
    try {
      final Equalizer equalizer = (Equalizer) audioEffectsMap.get("AndroidEqualizer");
      return equalizer.getCurrentPreset();
    } catch (Exception e) {
      return null;
    }
  }

  private List<String> getPresets() {
    final Equalizer equalizer = (Equalizer) audioEffectsMap.get("AndroidEqualizer");
    final List<String> presets = new ArrayList<>();

    final short numPresets = equalizer.getNumberOfPresets();
    for (short i = 0; i < numPresets; i++) {
      presets.add(equalizer.getPresetName(i));
    }
    return presets;
  }

  private Short setPreset(Integer presetIndex) {
    try {
      final Equalizer equalizer = (Equalizer) audioEffectsMap.get("AndroidEqualizer");
      equalizer.usePreset(presetIndex.shortValue());
      return equalizer.getCurrentPreset();
    } catch (Exception e) {
      return null;
    }
  }

  /// Creates an event based on the current state.
  private Map<String, Object> createPlaybackEvent() {
      return createPlaybackEvent(false);
  }

  private Map<String, Object> createPlaybackEvent(boolean autoTransition) {
    final Map<String, Object> event = new HashMap<String, Object>();
    Long duration = getDuration() == C.TIME_UNSET ? null : (1000 * getDuration());
    bufferedPosition = player != null ? player.getBufferedPosition() : 0L;
    event.put("processingState", processingState.ordinal());
    event.put("playing", player != null && player.getPlayWhenReady());
    event.put("updatePosition", 1000 * updatePosition);
    event.put("updateTime", updateTime);
    event.put("bufferedPosition", 1000 * Math.max(updatePosition, bufferedPosition));
    event.put("icyMetadata", collectIcyMetadata());
    event.put("audioTracks", audioTracks);
    event.put("textTracks", textTracks);
    event.put("subtitleText", subtitleText);
    event.put("duration", duration);
    event.put("currentIndex", currentIndex);
    event.put("androidAudioSessionId", audioSessionId);
    event.put("autoTransition", autoTransition);
    if (duration != null) putLiveWindow(event);
    return event;
  }

  private void putLiveWindow(Map<String, Object> event) {
    if (!player.isCurrentMediaItemLive()) return;
    player.getCurrentTimeline().getWindow(player.getCurrentMediaItemIndex(), liveWindowHolder);
    final long liveEdgeUs = liveWindowHolder.getDefaultPositionUs();
    if (liveEdgeUs == C.TIME_UNSET) return;
    event.put("liveEdge", liveEdgeUs);
    event.put("liveWindowOffset", liveWindowHolder.getPositionInFirstPeriodUs());
  }

  // Broadcast the pending playback event if it was set.
  private void broadcastPendingPlaybackEvent() {
    if (pendingPlaybackEvent != null) {
      eventChannel.success(pendingPlaybackEvent);
      pendingPlaybackEvent = null;
    }
  }

  // Set a pending playback event that should be broadcast at
  // a later time. If we're in a Flutter method call, it will
  // be broadcast just before that method call returns. If
  // we're in an asynchronous callback, it is up to the caller
  // to eventually broadcast that event via
  // broadcastPendingPlaybackEvent.
  //
  // If this is called multiple times before
  // broadcastPendingPlaybackEvent, only the last event is
  // broadcast.
  private void enqueuePlaybackEvent() {
    pendingPlaybackEvent = createPlaybackEvent();
  }

  private void enqueuePlaybackEvent(boolean autoTransition) {
    pendingPlaybackEvent = createPlaybackEvent(autoTransition);
  }

  // Broadcasts a new event immediately.
  private void broadcastImmediatePlaybackEvent() {
    enqueuePlaybackEvent();
    broadcastPendingPlaybackEvent();
  }
  
  private void broadcastImmediatePlaybackEvent(boolean autoTransition) {
    enqueuePlaybackEvent(autoTransition);
    broadcastPendingPlaybackEvent();
  }

  private Map<String, Object> collectIcyMetadata() {
    final Map<String, Object> icyData = new HashMap<>();
    if (icyInfo != null) {
      final Map<String, String> info = new HashMap<>();
      info.put("title", icyInfo.title);
      info.put("url", icyInfo.url);
      icyData.put("info", info);
    }
    if (icyHeaders != null) {
      final Map<String, Object> headers = new HashMap<>();
      headers.put("bitrate", icyHeaders.bitrate);
      headers.put("genre", icyHeaders.genre);
      headers.put("name", icyHeaders.name);
      headers.put("metadataInterval", icyHeaders.metadataInterval);
      headers.put("url", icyHeaders.url);
      headers.put("isPublic", icyHeaders.isPublic);
      icyData.put("headers", headers);
    }
    return icyData;
  }

  private long getCurrentPosition() {
    if (processingState == ProcessingState.none || processingState == ProcessingState.loading) {
      long pos = player.getCurrentPosition();
      if (pos < 0)
        pos = 0;
      return pos;
    } else if (seekPos != null && seekPos != C.TIME_UNSET) {
      return seekPos;
    } else {
      return player.getCurrentPosition();
    }
  }

  private long getDuration() {
    if (processingState == ProcessingState.none || processingState == ProcessingState.loading || player == null) {
      return C.TIME_UNSET;
    } else {
      return player.getDuration();
    }
  }

  // -- a load gets its own error, the event stream only reports errors after loading
  private void sendError(String errorCode, String errorMsg) {
    if (prepareResult != null) {
      prepareResult.error(errorCode, errorMsg, null);
      prepareResult = null;
      return;
    }

    eventChannel.error(errorCode, errorMsg, null);
  }

  private String getLowerCaseExtension(Uri uri) {
    // Until ExoPlayer provides automatic detection of media source types,
    // we
    // rely on the file extension. When this is absent, as a temporary
    // workaround we allow the app to supply a fake extension in the URL
    // fragment. e.g. https://somewhere.com/somestream?x=etc#.m3u8
    String fragment = uri.getFragment();
    String filename = fragment != null && fragment.contains(".") ? fragment : uri.getPath();
    return filename.replaceAll("^.*\\.", "").toLowerCase();
  }

  public void ppLoopingPlayer(Boolean playWhenReady) {
    if (loopingPlayer != null)
      loopingPlayer.setPlayWhenReady(playWhenReady && !videoHidden);
  }

  public void play(Result result) {
    if (player.getPlayWhenReady()) {
      result.success(new HashMap<String, Object>());
      return;
    }
    final boolean isHeldForUsbClaim = outputManager.holdPlayForUsbClaim(this);
    if (isHeldForUsbClaim) {
      result.success(new HashMap<String, Object>());
      return;
    }
    if (playResult != null) {
      playResult.success(new HashMap<String, Object>());
    }
    playResult = result;
    // -- retries an error from where it stopped
    if (player.getPlayerError() != null) player.prepare();
    player.setPlayWhenReady(true);
    ppLoopingPlayer(true);
    updatePosition();
    if (processingState == ProcessingState.completed && playResult != null) {
      playResult.success(new HashMap<String, Object>());
      playResult = null;
    }
  }

  public void pause() {
    outputManager.cancelResumeAfterUsbClaim(this);
    if (!player.getPlayWhenReady())
      return;
    player.setPlayWhenReady(false);
    ppLoopingPlayer(false);
    updatePosition();
    if (playResult != null) {
      playResult.success(new HashMap<String, Object>());
      playResult = null;
    }
  }

  public void setVolume(final float volume) {
    player.setVolume(volume);
  }

  public void setSpeed(final float speed) {
    PlaybackParameters params = player.getPlaybackParameters();
    if (params.speed == speed)
      return;
    player.setPlaybackParameters(new PlaybackParameters(speed, params.pitch));
    if (player.getPlayWhenReady())
      updatePosition();
    enqueuePlaybackEvent();
  }

  public void setPitch(final float pitch) {
    PlaybackParameters params = player.getPlaybackParameters();
    if (params.pitch == pitch)
      return;
    player.setPlaybackParameters(new PlaybackParameters(params.speed, pitch));
    enqueuePlaybackEvent();
  }

  public void setSkipSilenceEnabled(final boolean enabled) {
    player.setSkipSilenceEnabled(enabled);
  }

  public void setLoopMode(final int mode) {
    player.setRepeatMode(mode);
  }

  public void setShuffleModeEnabled(final boolean enabled) {
    player.setShuffleModeEnabled(enabled);
  }

  public void seek(final long position, final Integer index, final Result result) {
    if (processingState == ProcessingState.none || processingState == ProcessingState.loading) {
      result.success(new HashMap<String, Object>());
      return;
    }
    abortSeek();
    seekPos = position;
    seekResult = result;
    try {
      int windowIndex = index != null ? index : player.getCurrentMediaItemIndex();
      player.seekTo(windowIndex, position);
    } catch (RuntimeException e) {
      seekResult = null;
      seekPos = null;
      throw e;
    }
  }

  public void freeTemporarily() {
    if (processingState == ProcessingState.loading) {
      abortExistingConnection();
    }
    if (player != null) {
      player.stop();
      processingState = ProcessingState.none;
      player.clearMediaItems();
      broadcastImmediatePlaybackEvent();
    }
    disposeLoopingPlayer();
    mediaSource = null;
    audioSource = null;
    videoOptions = null;
  }

  private void fallbackRenderer() {
    RendererTier nextTier = null;

    switch (rendererTier) {
        case HW:
            nextTier = RendererTier.SW;
            break;
        case SW:
            nextTier = RendererTier.HW;
            break;
        default:
            break;
    }
 
    if (nextTier == null || nextTier == rendererTier) {
      return;
    }
    if (this.mediaSource == null) return;

    didFallbackForItem = true;
    rendererTier = nextTier;
    rebuildPlayer();
  }

  /// the container opened, but its audio has no decoder or wasn't even listed as a track.
  private boolean preferFfmpegIfAudioMissing() {
    final Tracks tracks = player.getCurrentTracks();
    if (tracks.isTypeSupported(C.TRACK_TYPE_AUDIO, true)) return false;
    // -- FFmpeg only gives sound, a video file would lose its picture
    if (tracks.containsType(C.TRACK_TYPE_VIDEO) && !(this.mediaSource instanceof MergingMediaSource)) return false;
    return preferFfmpeg(player.getCurrentMediaItem());
  }

  private boolean preferFfmpegIfUnsupported(ExoPlaybackException error) {
    if (error.errorCode != PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED &&
        error.errorCode != PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED) return false;
    // -- can be the next item, loaded while this one plays
    final Timeline timeline = player.getCurrentTimeline();
    final int periodIndex = error.mediaPeriodId == null ? C.INDEX_UNSET : timeline.getIndexOfPeriod(error.mediaPeriodId.periodUid);
    if (periodIndex == C.INDEX_UNSET) return false;
    final int windowIndex = timeline.getPeriod(periodIndex, new Timeline.Period()).windowIndex;
    return preferFfmpeg(timeline.getWindow(windowIndex, new Timeline.Window()).mediaItem);
  }

  private boolean preferFfmpeg(@Nullable MediaItem item) {
    if (item == null || item.localConfiguration == null || this.mediaSource == null) return false;
    final Object tag = item.localConfiguration.tag;
    if (!(tag instanceof FfmpegFallbackExtractor.Factory)) return false;
    final boolean didChange = ((FfmpegFallbackExtractor.Factory) tag).preferFfmpeg();
    if (didChange) setSourceKeepingPosition(this.mediaSource);
    return didChange;
  }

  private void rebuildPlayer() {
    // -- restoring the media source itself, `MediaItem` would lose custom/merging/concatenating sources.
    final MediaSource sourceToRestore = this.mediaSource;

    final int windowIndex = player.getCurrentMediaItemIndex();
    final long position = Math.max(0, player.getCurrentPosition());
    final boolean playWhenReady = player.getPlayWhenReady();
    final float volume = player.getVolume();
    final PlaybackParameters playbackParameters = player.getPlaybackParameters();
    final boolean skipSilenceEnabled = player.getSkipSilenceEnabled();
    final AudioAttributes audioAttributes = player.getAudioAttributes();

    player.release();
    player = null;

    ensurePlayerInitialized();

    player.setAudioAttributes(audioAttributes, false);
    player.setVolume(volume);
    player.setPlaybackParameters(playbackParameters);
    player.setSkipSilenceEnabled(skipSilenceEnabled);
    player.setPlayWhenReady(playWhenReady);
    if (sourceToRestore == null) return;
    player.setMediaSource(sourceToRestore);
    player.seekTo(windowIndex, position);
    player.prepare();
  }


  public void dispose() {
    freeTemporarily();
    if (player != null) {
      player.clearVideoSurface();
      player.release();
      player = null;
    }

    if (playResult != null) {
      playResult.success(new HashMap<String, Object>());
      playResult = null;
    }

    clearAudioEffects();
    if (this.audioSessionId != null) {
      closeSessionId(this.audioSessionId);
    }

    eventChannel.endOfStream();
    dataEventChannel.endOfStream();

    // -- video
    // sendDisposeVideo();
    videoEventChannel.endOfStream();
    try {
      surfaceTextureEntry.release();
    } catch (Exception e) {
      // -- could fix crash
    }
    if (surface != null) {
      try {
        surface.release();
        surface = null;
      } catch (Exception e) {
        // -- could fix crash
      }
    }
  }

  private void abortSeek() {
    if (seekResult != null) {
      try {
        seekResult.success(new HashMap<String, Object>());
      } catch (RuntimeException e) {
        // Result already sent
      }
      seekResult = null;
      seekPos = null;
    }
  }

  private void abortExistingConnection() {
    // -- a failed load stays at loading with nothing pending
    if (prepareResult == null) return;
    prepareResult.error("abort", "Connection aborted", null);
    prepareResult = null;
  }

  // Dart can't distinguish between int sizes so
  // Flutter may send us a Long or an Integer
  // depending on the number of bits required to
  // represent it.
  public static Long getLong(Object o) {
    return (o == null || o instanceof Long) ? (Long) o : Long.valueOf(((Integer) o).intValue());
  }

  @SuppressWarnings("unchecked")
  static <T> T mapGet(Object o, String key) {
    if (o instanceof Map) {
      return (T) ((Map<?, ?>) o).get(key);
    } else {
      return null;
    }
  }

  static Map<String, Object> mapOf(Object... args) {
    Map<String, Object> map = new HashMap<>();
    for (int i = 0; i < args.length; i += 2) {
      map.put((String) args[i], args[i + 1]);
    }
    return map;
  }

  enum ProcessingState {
    none, loading, buffering, ready, completed
  }

  // -- resyncs the position once it moves again after stalling (bluetooth output latency).
  private final class PositionObserverRenderer extends NoSampleRenderer {
    private static final int MIN_STALLED_RENDERS = 3;

    private long lastPositionUs = 0L;
    private int stalledRenders = 0;

    @Override
    public void render(long positionUs, long elapsedRealtimeUs) {
      if (positionUs == lastPositionUs) {
        stalledRenders++;
        return;
      }
      if (stalledRenders >= MIN_STALLED_RENDERS) handler.post(positionResync);
      stalledRenders = 0;
      lastPositionUs = positionUs;
    }

    @Override
    public String getName() {
      return "PositionObserverRenderer";
    }
  }

  public Boolean willPlayWhenReady() {
    return player.getPlayWhenReady();
  }

  public Boolean isPlaying() {
    return player.isPlaying();
  }

  public Boolean hasVideo() {
    return videoOptions != null;
  }

  public Rational getVideoRational() {
    if (!hasVideo())
      return null;
    final Format info = (loopingPlayer != null ? loopingPlayer : player).getVideoFormat();
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
      return info == null ? new Rational(1, 1) : new Rational(info.width, info.height);
    }
    return null;
  }

}
