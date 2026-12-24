package com.ryanheise.just_audio;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.media3.common.util.UnstableApi;

import io.flutter.embedding.engine.plugins.FlutterPlugin;
import io.flutter.plugin.common.BinaryMessenger;
import io.flutter.plugin.common.MethodCall;
import io.flutter.plugin.common.MethodChannel.MethodCallHandler;
import io.flutter.plugin.common.MethodChannel.Result;
import io.flutter.view.TextureRegistry;

import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.ArrayList;
import java.util.Map;

@UnstableApi
public class MainMethodCallHandler implements MethodCallHandler {

  private final FlutterPlugin.FlutterPluginBinding binding;
  private final BinaryMessenger messenger;

  static private final Map<String, AudioPlayer> players = new HashMap<>();
  static private boolean activityVisible = false;

  static void setActivityVisible(boolean visible) {
    if (activityVisible == visible) return;
    activityVisible = visible;
    for (AudioPlayer player : players.values()) player.setVideoHidden(!visible);
  }

  static Collection<AudioPlayer> allPlayers() {
    return players.values();
  }

  public MainMethodCallHandler(FlutterPlugin.FlutterPluginBinding binding, BinaryMessenger messenger) {
    this.binding = binding;
    this.messenger = messenger;
  }

  @Override
  public void onMethodCall(MethodCall call, @NonNull Result result) {
    switch (call.method) {
      case "init": {
        final String id = call.argument("id");
        AudioPlayer oldplayer = players.get(id);
        if (oldplayer != null) {
          oldplayer.dispose();
          players.remove(id);
        }
        final List<Object> rawAudioEffects = call.argument("androidAudioEffects");

        Context applicationContext = binding.getApplicationContext();
        BinaryMessenger messenger = this.messenger != null ? this.messenger : binding.getBinaryMessenger();
        TextureRegistry textureRegistry = null;
        try {
          textureRegistry = binding.getTextureRegistry();
        } catch (Exception e) {
          //
        }

        final boolean preferSWDecoders = Boolean.TRUE.equals(call.argument("preferSWDecoders"));

        players.put(id, new AudioPlayer(applicationContext, messenger, id, call.argument("audioLoadConfiguration"),
            rawAudioEffects, preferSWDecoders, textureRegistry, !activityVisible));
        result.success(null);
        break;
      }
      case "freePlayer": {
        String id = call.argument("id");
        AudioPlayer player = players.get(id);
        if (player != null) {
          player.freeTemporarily();
        }
        result.success(new HashMap<String, Object>());
        break;
      }
      case "disposePlayer": {
        String id = call.argument("id");
        AudioPlayer player = players.get(id);
        if (player != null) {
          player.dispose();
          players.remove(id);
        }
        outputManager().releaseIfUnused();
        result.success(new HashMap<String, Object>());
        break;
      }
      case "disposeAllPlayers": {
        dispose();
        result.success(new HashMap<String, Object>());
        AudioPlayer.mediaSources.clear();
        AudioPlayer.videoSources.clear();
        players.clear();
        outputManager().releaseIfUnused();
        break;
      }
      case "setParametricEqualizer": {
        ParametricEqualizer.set(call.arguments());
        result.success(null);
        break;
      }
      case "setMonoAudio": {
        ParametricEqualizer.setMono(Boolean.TRUE.equals(call.argument("enabled")));
        result.success(null);
        break;
      }
      case "setSoundEffects": {
        SoundEffects.set(call.arguments());
        result.success(null);
        break;
      }
      case "getAudioOutputState": {
        result.success(outputManager().getState());
        break;
      }
      case "setPreferredAudioOutputDevice": {
        outputManager().setPreferredDevice(call.argument("deviceId"));
        result.success(null);
        break;
      }
      case "setBitPerfectEnabled": {
        final boolean enabled = Boolean.TRUE.equals(call.argument("enabled"));
        final List<String> allowedDevices = call.argument("allowedDevices");
        outputManager().setBitPerfectEnabled(enabled, new HashSet<>(allowedDevices));
        result.success(null);
        break;
      }
      case "setUsbDirectEnabled": {
        outputManager().setUsbDirectEnabled(Boolean.TRUE.equals(call.argument("enabled")));
        result.success(null);
        break;
      }
      default:
        result.notImplemented();
        break;
    }
  }

  private AudioOutputManager outputManager() {
    return AudioOutputManager.get(binding.getApplicationContext());
  }

  void dispose() {
    for (AudioPlayer player : new ArrayList<AudioPlayer>(players.values())) {
      player.dispose();
    }
    players.clear();
  }
}
