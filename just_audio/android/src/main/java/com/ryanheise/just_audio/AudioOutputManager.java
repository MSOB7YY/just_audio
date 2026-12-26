// by claude
package com.ryanheise.just_audio;

import android.content.Context;
import android.content.Intent;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioMixerAttributes;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.common.util.Util;
import androidx.media3.exoplayer.audio.AudioOutputProvider.OutputConfig;

import io.flutter.plugin.common.BinaryMessenger;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/// Output device selection and bit-perfect USB playback, shared by every player: Android 14's bit-perfect mixer, or
/// any Android through [UsbDirectManager] driving the dac itself. A bit-perfect stream is only ever written as
/// integer PCM, so any integer output config reaching [#prepareOutput] belongs to the bit-perfect path.
/// tracks the bit-perfect mixer can't take still get android's mixer opened at their own rate on usb outputs.
@UnstableApi
final class AudioOutputManager {

  private static final String TAG = "AudioOutputManager";

  private static final String REASON_ACTIVE = "active";
  private static final String REASON_READY = "ready";
  private static final String REASON_NATIVE_RATE = "native_rate";
  private static final String REASON_DISABLED = "disabled";
  private static final String REASON_UNSUPPORTED_ANDROID = "unsupported_android";
  private static final String REASON_NO_DEVICE = "no_device";
  private static final String REASON_UNSUPPORTED_FORMAT = "unsupported_format";
  private static final String REASON_NOT_ALLOWED = "not_allowed";

  private static final int USB_DIRECT_DEVICE_ID = -1;
  private static final int MAX_MIXER_SAMPLE_RATE = 192_000;

  // -- off cuz it played at the wrong speed on a usb dac (#1281)
  private static final boolean IS_NATIVE_RATE_FALLBACK_ENABLED = false;

  @Nullable private static AudioOutputManager instance;

  static AudioOutputManager get(Context context) {
    if (instance == null) instance = new AudioOutputManager(context.getApplicationContext());
    return instance;
  }

  private final AudioManager audioManager;
  private final Handler handler = new Handler(Looper.getMainLooper());
  private final UsbDirectManager usbDirect;
  private final SystemVolumeFollower systemVolume;
  private final AudioSignalPath signalPath = new AudioSignalPath();
  private int mixerSampleRate;
  private final android.media.AudioAttributes mediaAttributes =
      new android.media.AudioAttributes.Builder()
          .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
          .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC)
          .build();

  @Nullable private BinaryMessenger attachedMessenger;
  @Nullable private BetterEventChannel eventChannel;
  private volatile boolean bitPerfectEnabled;
  private volatile Set<String> bitPerfectAllowedDevices = Collections.emptySet();
  @Nullable private volatile AudioDeviceInfo preferredDevice;

  private final Map<Integer, DeviceMixerFormats> mixerFormatsCache = new HashMap<>();
  @Nullable private MixerFormat appliedFormat;
  @Nullable private AudioDeviceInfo appliedDevice;
  @Nullable private android.media.AudioAttributes appliedAudioAttributes;
  private Map<String, Object> status = statusOf(REASON_DISABLED, null, 0, 0);
  private int usbStreamSampleRate;
  private int usbStreamBitDepth;
  private final Set<AudioPlayer> playersResumingAfterUsbClaim = new HashSet<>();

  private AudioOutputManager(Context context) {
    audioManager = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
    usbDirect = new UsbDirectManager(context, audioManager, handler, new UsbDirectManager.Listener() {
      @Override
      public void onUsbDirectClaiming() {
        for (AudioPlayer player : MainMethodCallHandler.allPlayers()) {
          if (player.pauseForAudioOutput()) playersResumingAfterUsbClaim.add(player);
        }
      }

      @Override
      public void onUsbDirectClaimEnded(boolean resume) {
        if (resume) {
          for (AudioPlayer player : playersResumingAfterUsbClaim) player.resumeForAudioOutput();
        }
        playersResumingAfterUsbClaim.clear();
      }

      @Override
      public void onUsbDirectChanged(boolean didClaimChange) {
        AudioOutputManager.this.onUsbDirectChanged(didClaimChange);
      }
    });
    systemVolume = new SystemVolumeFollower(context, audioManager, handler);
    audioManager.registerAudioDeviceCallback(new AudioDeviceCallback() {
      @Override
      public void onAudioDevicesAdded(AudioDeviceInfo[] addedDevices) {
        onDevicesChanged(addedDevices, true);
      }

      @Override
      public void onAudioDevicesRemoved(AudioDeviceInfo[] removedDevices) {
        onDevicesChanged(removedDevices, false);
      }
    }, handler);
  }

  void attach(BinaryMessenger messenger) {
    attachedMessenger = messenger;
    eventChannel = new BetterEventChannel(messenger, "com.ryanheise.just_audio.output");
  }

  void detach(BinaryMessenger messenger) {
    if (messenger != attachedMessenger) return;
    attachedMessenger = null;
    eventChannel = null;
    usbDirect.setEnabled(false);
  }

  @Nullable
  AudioDeviceInfo getPreferredDevice() {
    return preferredDevice;
  }

  boolean isBitPerfectEnabled() {
    return bitPerfectEnabled;
  }

  @Nullable
  UsbAudioDevice getUsbDevice() {
    return usbDirect.getDevice();
  }

  /// a play during a claim would reach the dac through android's mixer and keep the claim waiting, so it starts once the claim ends.
  boolean holdPlayForUsbClaim(AudioPlayer player) {
    if (!usbDirect.isClaiming()) return false;
    playersResumingAfterUsbClaim.add(player);
    return true;
  }

  void cancelResumeAfterUsbClaim(AudioPlayer player) {
    playersResumingAfterUsbClaim.remove(player);
  }

  void setUsbDirectEnabled(boolean enabled) {
    usbDirect.setEnabled(enabled);
  }

  void onUsbDeviceHandedOver(Intent intent) {
    usbDirect.onHandedOver(intent);
  }

  int getUsbTargetSampleRate(int sampleRate, int channels) {
    @Nullable final UsbAudioDevice device = usbDirect.getDevice();
    if (device == null) return sampleRate;
    final int targetRate = device.getTargetSampleRate(sampleRate, channels);
    return targetRate == 0 ? sampleRate : targetRate;
  }

  /// android's own output refuses rates above [MAX_MIXER_SAMPLE_RATE], a claimed usb dac has its own converter.
  int getMixerTargetSampleRate(int sampleRate, int channels) {
    if (sampleRate <= MAX_MIXER_SAMPLE_RATE || usbDirect.getDevice() != null) return sampleRate;
    int targetRate = sampleRate;
    while (targetRate > MAX_MIXER_SAMPLE_RATE) targetRate /= 2;
    return targetRate;
  }

  void setPreferredDevice(@Nullable Integer deviceId) {
    final AudioDeviceInfo device = deviceId == null ? null : findOutputDevice(deviceId);
    if (device == preferredDevice) return;
    preferredDevice = device;
    for (AudioPlayer player : MainMethodCallHandler.allPlayers()) {
      player.setPreferredAudioDevice(device);
    }
    if (bitPerfectEnabled) {
      synchronized (this) {
        refreshIdleStatusLocked();
      }
      reloadPlayers();
    }
    broadcast(true);
  }

  /// [allowedDevices] are the names of the outputs that may ignore the volume, see [#isBitPerfectAllowed].
  void setBitPerfectEnabled(boolean enabled, Set<String> allowedDevices) {
    final boolean didAllowedChange = !allowedDevices.equals(bitPerfectAllowedDevices);
    bitPerfectAllowedDevices = allowedDevices;
    if (enabled == bitPerfectEnabled) {
      if (enabled && didAllowedChange) onAllowedDevicesChanged();
      return;
    }
    bitPerfectEnabled = enabled;
    synchronized (this) {
      if (!enabled) clearAppliedMixerAttributes();
      refreshIdleStatusLocked();
    }
    for (AudioPlayer player : MainMethodCallHandler.allPlayers()) {
      player.rebuildForAudioOutput();
    }
    broadcast(true);
  }

  private void onAllowedDevicesChanged() {
    synchronized (this) {
      refreshIdleStatusLocked();
    }
    reloadPlayers();
    broadcast(false);
  }

  /// android leaves the volume of its bit-perfect mixer to the phone's audio driver and doesn't check the result, a dac the driver
  /// can't turn down plays at full volume. there is no way to know beforehand, so the user allows each one.
  private boolean isBitPerfectAllowed(AudioDeviceInfo device) {
    @Nullable final CharSequence productName = device.getProductName();
    return productName != null && bitPerfectAllowedDevices.contains(productName.toString());
  }

  /// untouched samples play at full volume on a dac without a volume of its own.
  private boolean isBitPerfectAllowed(UsbAudioDevice device) {
    return device.hasHardwareVolume() || bitPerfectAllowedDevices.contains(device.name);
  }

  List<Map<String, Object>> getOutputDevices() {
    final AudioDeviceInfo[] devices = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
    @Nullable final UsbAudioDevice usbDevice = usbDirect.getDevice();
    @Nullable final AudioDeviceInfo routed = usbDevice == null ? getPlayingDeviceOf(devices) : null;
    final List<Map<String, Object>> list = new ArrayList<>();
    if (usbDevice != null) list.add(usbDeviceEntryOf(usbDevice));
    for (AudioDeviceInfo device : devices) {
      final int type = device.getType();
      if (!isSelectableOutput(type)) continue;
      // -- android keeps listing the claimed dac as connected, only its kernel driver is gone
      if (usbDevice != null && isUsbType(type)) continue;
      final Map<String, Object> map = new HashMap<>();
      map.put("id", device.getId());
      map.put("type", device.getType());
      map.put("name", device.getProductName() == null ? null : device.getProductName().toString());
      map.put("address", Build.VERSION.SDK_INT >= 28 ? device.getAddress() : null);
      map.put("isRouted", routed != null && routed.getId() == device.getId());
      int maxSampleRate = 0;
      int maxBitDepth = 0;
      for (MixerFormat format : getMixerFormats(device).bitPerfect) {
        maxSampleRate = Math.max(maxSampleRate, format.sampleRate);
        maxBitDepth = Math.max(maxBitDepth, bitDepthOf(format.encoding));
      }
      map.put("bitPerfect", maxSampleRate > 0);
      map.put("maxSampleRate", maxSampleRate);
      map.put("maxBitDepth", maxBitDepth);
      list.add(map);
    }
    return list;
  }

  synchronized Map<String, Object> getStatus() {
    return status;
  }

  Map<String, Object> getUsbDirectStatus() {
    final Map<String, Object> map = usbDirect.getStatus();
    final boolean isClaimed = usbDirect.getDevice() != null;
    synchronized (this) {
      map.put("sampleRate", isClaimed ? usbStreamSampleRate : 0);
      map.put("bitDepth", isClaimed ? usbStreamBitDepth : 0);
    }
    return map;
  }

  Map<String, Object> getState() {
    final Map<String, Object> state = new HashMap<>();
    state.put("devices", getOutputDevices());
    state.put("preferredDeviceId", preferredDevice == null ? null : preferredDevice.getId());
    state.put("bitPerfect", getStatus());
    state.put("usbDirect", getUsbDirectStatus());
    state.put("signalPath", signalPath.toMap());
    return state;
  }

  void onSourceFormat(Format format, @Nullable String decoderName) {
    signalPath.setSource(format, decoderName);
    broadcast(false);
  }

  void onDecoderInitialized(String decoderName) {
    signalPath.setDecoder(decoderName);
    broadcast(false);
  }

  void onSinkInput(Format decodedFormat, boolean isBitPerfect) {
    signalPath.setSinkInput(decodedFormat, isBitPerfect);
  }

  /// The integer encoding a PCM `format` reaches the device in untouched, or [C#ENCODING_INVALID].
  @C.PcmEncoding
  int getBitPerfectPcmEncoding(Format format) {
    if (!bitPerfectEnabled) return C.ENCODING_INVALID;
    @Nullable final UsbAudioDevice usbDevice = usbDirect.getDevice();
    if (usbDevice != null) {
      if (!isBitPerfectAllowed(usbDevice)) return C.ENCODING_INVALID;
      return usbDevice.getLosslessEncoding(format.pcmEncoding, format.sampleRate, format.channelCount);
    }
    if (Build.VERSION.SDK_INT < 34) return C.ENCODING_INVALID;
    @Nullable final AudioDeviceInfo device = getTargetDevice();
    if (device == null) return C.ENCODING_INVALID;
    final List<MixerFormat> formats = getMixerFormats(device).bitPerfect;
    if (formats.isEmpty() || !isBitPerfectAllowed(device)) return C.ENCODING_INVALID;
    final int channelMask = Util.getAudioTrackChannelConfig(format.channelCount);
    for (int encoding : losslessEncodingsFor(format.pcmEncoding)) {
      if (findFormat(formats, encoding, format.sampleRate, channelMask) != null) return encoding;
    }
    return C.ENCODING_INVALID;
  }

  @Nullable
  UsbDirectAudioOutput openUsbOutput(OutputConfig config) {
    @Nullable final UsbAudioDevice device = usbDirect.getDevice();
    if (device == null) return null;
    @Nullable final UsbDirectAudioOutput output = UsbDirectAudioOutput.open(usbDirect, device, config);
    if (output == null) return null;
    final int bitDepth = output.getBitDepth();
    final int channels = output.getChannels();
    final boolean isDithered = !output.isLossless();
    signalPath.setUsbOutput(device.name, config.sampleRate, channels, bitDepth, isDithered, device.hasHardwareVolume());
    synchronized (this) {
      usbStreamSampleRate = config.sampleRate;
      usbStreamBitDepth = bitDepth;
      if (!bitPerfectEnabled) {
        status = statusOf(REASON_DISABLED, null, 0, 0);
      } else if (output.isLossless()) {
        status = statusOf(REASON_ACTIVE, USB_DIRECT_DEVICE_ID, device.name, config.sampleRate, bitDepth);
      } else if (!isBitPerfectAllowed(device)) {
        status = statusOf(REASON_NOT_ALLOWED, USB_DIRECT_DEVICE_ID, device.name, 0, 0);
      } else {
        status = statusOf(REASON_UNSUPPORTED_FORMAT, USB_DIRECT_DEVICE_ID, device.name, 0, 0);
      }
    }
    broadcast(false);
    return output;
  }

  /// Called on the playback thread right before an output is created for `config`.
  void prepareOutput(OutputConfig config) {
    @Nullable final AudioDeviceInfo device = getTargetDevice();
    @Nullable final MixerFormat mixerFormat;
    synchronized (this) {
      mixerFormat = prepareOutputLocked(config, device);
    }
    @Nullable final CharSequence productName = device == null ? null : device.getProductName();
    @Nullable final String deviceName = productName == null ? null : productName.toString();
    final int channels = Integer.bitCount(config.channelMask);
    final boolean isBitPerfectMixer = mixerFormat != null && mixerFormat.isBitPerfect;
    final int androidMixerSampleRate;
    if (isBitPerfectMixer) {
      androidMixerSampleRate = 0;
    } else if (mixerFormat != null) {
      androidMixerSampleRate = mixerFormat.sampleRate;
    } else {
      androidMixerSampleRate = getMixerSampleRate();
    }
    signalPath.setAndroidOutput(isBitPerfectMixer, deviceName, config.sampleRate, channels, config.encoding, androidMixerSampleRate);
    broadcast(false);
  }

  /// the mixer format [config] plays through, null when android's mixer keeps its own format.
  @Nullable
  private MixerFormat prepareOutputLocked(OutputConfig config, @Nullable AudioDeviceInfo device) {
    if (!bitPerfectEnabled) {
      clearAppliedMixerAttributes();
      status = statusOf(REASON_DISABLED, null, 0, 0);
      return null;
    }
    if (Build.VERSION.SDK_INT < 34) {
      status = statusOf(REASON_UNSUPPORTED_ANDROID, null, 0, 0);
      return null;
    }
    final DeviceMixerFormats formats = device == null ? DeviceMixerFormats.EMPTY : getMixerFormats(device);
    if (device == null || formats.isEmpty()) {
      clearAppliedMixerAttributes();
      status = statusOf(REASON_NO_DEVICE, device, 0, 0);
      Log.i(TAG, "no mixer formats on " + describeDevice(device));
      return null;
    }
    if (!formats.bitPerfect.isEmpty() && !isBitPerfectAllowed(device)) {
      clearAppliedMixerAttributes();
      status = statusOf(REASON_NOT_ALLOWED, device, 0, 0);
      return null;
    }
    @Nullable final MixerFormat bitPerfectMatch = isIntegerPcm(config.encoding)
        ? findFormat(formats.bitPerfect, config.encoding, config.sampleRate, config.channelMask)
        : null;
    @Nullable final MixerFormat match = bitPerfectMatch != null
        ? bitPerfectMatch
        : findNativeRateFormat(formats.nativeRate, config.sampleRate, config.channelMask);
    if (match == null) {
      clearAppliedMixerAttributes();
      status = statusOf(REASON_UNSUPPORTED_FORMAT, device, 0, 0);
      Log.i(TAG, "no mixer format for " + describeConfig(config) + " on " + describeDevice(device) + ": " + describeMixerFormats(formats));
      return null;
    }
    final android.media.AudioAttributes audioAttributes = config.audioAttributes.getPlatformAudioAttributes();
    if (match != appliedFormat || appliedDevice == null || appliedDevice.getId() != device.getId()) {
      clearAppliedMixerAttributes();
      final boolean didApply = match.setPreferred(audioManager, audioAttributes, device);
      final String resultText = didApply ? "applied " : "android refused ";
      Log.i(TAG, resultText + match + " for " + describeConfig(config) + " on " + describeDevice(device));
      if (didApply) {
        appliedFormat = match;
        appliedDevice = device;
        appliedAudioAttributes = audioAttributes;
      }
    }
    if (appliedFormat == null) {
      status = statusOf(REASON_UNSUPPORTED_FORMAT, device, 0, 0);
    } else if (appliedFormat.isBitPerfect) {
      status = statusOf(REASON_ACTIVE, device, config.sampleRate, bitDepthOf(config.encoding));
    } else {
      status = statusOf(REASON_NATIVE_RATE, device, config.sampleRate, bitDepthOf(appliedFormat.encoding));
    }
    return appliedFormat;
  }

  /// what bit-perfect can do on the current output before anything plays, an output in use keeps reporting its own stream.
  private void refreshIdleStatusLocked() {
    if (!bitPerfectEnabled) {
      status = statusOf(REASON_DISABLED, null, 0, 0);
      return;
    }
    @Nullable final UsbAudioDevice usbDevice = usbDirect.getDevice();
    if (usbDevice != null) {
      final boolean wasNotAllowed = REASON_NOT_ALLOWED.equals(status.get("reason"));
      if (!isBitPerfectAllowed(usbDevice)) {
        status = statusOf(REASON_NOT_ALLOWED, USB_DIRECT_DEVICE_ID, usbDevice.name, 0, 0);
      } else if (!usbDevice.hasOpenStreams() || wasNotAllowed) {
        final int maxSampleRate = usbDevice.getMaxSampleRate();
        final int maxBitDepth = usbDevice.getMaxBitDepth();
        status = statusOf(REASON_READY, USB_DIRECT_DEVICE_ID, usbDevice.name, maxSampleRate, maxBitDepth);
      }
      return;
    }
    if (Build.VERSION.SDK_INT < 34) {
      status = statusOf(REASON_UNSUPPORTED_ANDROID, null, 0, 0);
      return;
    }
    @Nullable final AudioDeviceInfo device = getTargetDevice();
    final DeviceMixerFormats formats = device == null ? DeviceMixerFormats.EMPTY : getMixerFormats(device);
    if (device == null || formats.isEmpty()) {
      status = statusOf(REASON_NO_DEVICE, device, 0, 0);
      return;
    }
    if (appliedFormat != null && appliedDevice != null && appliedDevice.getId() == device.getId()) return;
    if (formats.bitPerfect.isEmpty()) {
      status = statusOf(REASON_NATIVE_RATE, device, 0, 0);
      return;
    }
    if (!isBitPerfectAllowed(device)) {
      status = statusOf(REASON_NOT_ALLOWED, device, 0, 0);
      return;
    }
    int maxSampleRate = 0;
    int maxBitDepth = 0;
    for (MixerFormat format : formats.bitPerfect) {
      maxSampleRate = Math.max(maxSampleRate, format.sampleRate);
      maxBitDepth = Math.max(maxBitDepth, bitDepthOf(format.encoding));
    }
    status = statusOf(REASON_READY, device, maxSampleRate, maxBitDepth);
  }

  /// android's primary output rate, what its mixer resamples everything to.
  private int getMixerSampleRate() {
    if (mixerSampleRate == 0) {
      @Nullable final String property = audioManager.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE);
      mixerSampleRate = property == null ? 0 : Integer.parseInt(property);
    }
    return mixerSampleRate;
  }

  private void clearAppliedMixerAttributes() {
    if (appliedFormat == null) return;
    appliedFormat.clearPreferred(audioManager, appliedAudioAttributes, appliedDevice);
    appliedFormat = null;
    appliedDevice = null;
    appliedAudioAttributes = null;
  }

  void releaseIfUnused() {
    if (!MainMethodCallHandler.allPlayers().isEmpty()) return;
    synchronized (this) {
      clearAppliedMixerAttributes();
    }
  }

  /// a released dac pauses like unplugged headphones would, the players would otherwise carry on out of the phone's speaker.
  private void onUsbDirectChanged(boolean didClaimChange) {
    if (didClaimChange) {
      @Nullable final UsbAudioDevice usbDevice = usbDirect.getDevice();
      systemVolume.follow(usbDevice);
      synchronized (this) {
        refreshIdleStatusLocked();
      }
      for (AudioPlayer player : MainMethodCallHandler.allPlayers()) {
        if (usbDevice == null) player.pauseForAudioOutput();
        player.reloadForAudioOutput();
      }
    }
    broadcast(true);
  }

  private void onDevicesChanged(AudioDeviceInfo[] devices, boolean added) {
    boolean affectsBitPerfect = false;
    synchronized (this) {
      for (AudioDeviceInfo device : devices) {
        if (added) {
          mixerFormatsCache.remove(device.getId());
          if (!getMixerFormats(device).isEmpty()) affectsBitPerfect = true;
        } else {
          final DeviceMixerFormats removed = mixerFormatsCache.remove(device.getId());
          if (removed != null && !removed.isEmpty()) affectsBitPerfect = true;
          if (appliedDevice != null && appliedDevice.getId() == device.getId()) {
            appliedFormat = null;
            appliedDevice = null;
            appliedAudioAttributes = null;
            affectsBitPerfect = true;
          }
        }
      }
    }
    if (!added && preferredDevice != null) {
      for (AudioDeviceInfo device : devices) {
        if (device.getId() == preferredDevice.getId()) {
          preferredDevice = null;
          for (AudioPlayer player : MainMethodCallHandler.allPlayers()) {
            player.setPreferredAudioDevice(null);
          }
          break;
        }
      }
    }
    if (bitPerfectEnabled && affectsBitPerfect) {
      synchronized (this) {
        refreshIdleStatusLocked();
      }
      if (usbDirect.getDevice() == null) reloadPlayers();
    }
    broadcast(true);
  }

  private void reloadPlayers() {
    for (AudioPlayer player : MainMethodCallHandler.allPlayers()) {
      player.reloadForAudioOutput();
    }
  }

  private void broadcast(boolean includeDevices) {
    handler.post(() -> {
      if (eventChannel == null) return;
      final Map<String, Object> event = new HashMap<>();
      if (includeDevices) {
        event.put("devices", getOutputDevices());
        event.put("preferredDeviceId", preferredDevice == null ? null : preferredDevice.getId());
      }
      event.put("bitPerfect", getStatus());
      event.put("usbDirect", getUsbDirectStatus());
      event.put("signalPath", signalPath.toMap());
      eventChannel.success(event);
    });
  }

  @Nullable
  private AudioDeviceInfo getTargetDevice() {
    @Nullable final AudioDeviceInfo preferred = preferredDevice;
    return preferred != null ? preferred : getRoutedDevice();
  }

  @Nullable
  private AudioDeviceInfo getRoutedDevice() {
    if (Build.VERSION.SDK_INT < 33) return null;
    final List<AudioDeviceInfo> routed = audioManager.getAudioDevicesForAttributes(mediaAttributes);
    return routed.isEmpty() ? null : routed.get(0);
  }

  @Nullable
  private AudioDeviceInfo getPlayingDeviceOf(AudioDeviceInfo[] devices) {
    @Nullable final AudioDeviceInfo target = getTargetDevice();
    if (target != null || Build.VERSION.SDK_INT >= 33) return target;
    // -- no route api before 33, guessed by aosp's media order
    @Nullable AudioDeviceInfo best = null;
    int bestRank = 0;
    for (AudioDeviceInfo device : devices) {
      final int rank = mediaRouteRankOf(device.getType());
      if (rank > bestRank) {
        best = device;
        bestRank = rank;
      }
    }
    return best;
  }

  @Nullable
  private AudioDeviceInfo findOutputDevice(int deviceId) {
    for (AudioDeviceInfo device : audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
      if (device.getId() == deviceId) return device;
    }
    return null;
  }

  private synchronized DeviceMixerFormats getMixerFormats(AudioDeviceInfo device) {
    DeviceMixerFormats formats = mixerFormatsCache.get(device.getId());
    if (formats == null) {
      formats = Build.VERSION.SDK_INT >= 34 ? DeviceMixerFormats.listFor(audioManager, device) : DeviceMixerFormats.EMPTY;
      mixerFormatsCache.put(device.getId(), formats);
    }
    return formats;
  }

  @Nullable
  private static MixerFormat findFormat(List<MixerFormat> formats, int encoding, int sampleRate, int channelMask) {
    for (MixerFormat format : formats) {
      if (format.encoding == encoding && format.sampleRate == sampleRate && format.channelMask == channelMask) return format;
    }
    return null;
  }

  @Nullable
  private static MixerFormat findNativeRateFormat(List<MixerFormat> formats, int sampleRate, int channelMask) {
    final int[] encodings = losslessEncodingsFor(C.ENCODING_PCM_FLOAT);
    for (int encoding : encodings) {
      @Nullable final MixerFormat match = findFormat(formats, encoding, sampleRate, channelMask);
      if (match != null) return match;
    }
    // -- mono tracks on stereo dacs, the mixer converts the channels itself
    for (int encoding : encodings) {
      @Nullable final MixerFormat match = findFormat(formats, encoding, sampleRate, AudioFormat.CHANNEL_OUT_STEREO);
      if (match != null) return match;
    }
    return null;
  }

  private static String describeDevice(@Nullable AudioDeviceInfo device) {
    if (device == null) return "no device";
    return device.getProductName() + " (type " + device.getType() + ")";
  }

  private static String describeConfig(OutputConfig config) {
    return "enc " + config.encoding + " " + config.sampleRate + " Hz mask 0x" + Integer.toHexString(config.channelMask);
  }

  /// rates grouped by behavior, encoding and channels, so a whole dac fits in one log line.
  private static String describeMixerFormats(DeviceMixerFormats formats) {
    final Map<String, List<Integer>> ratesByLayout = new LinkedHashMap<>();
    addRatesByLayout(ratesByLayout, formats.bitPerfect);
    addRatesByLayout(ratesByLayout, formats.nativeRate);
    final StringBuilder text = new StringBuilder();
    for (Map.Entry<String, List<Integer>> entry : ratesByLayout.entrySet()) {
      if (text.length() > 0) text.append("; ");
      text.append(entry.getKey()).append(' ').append(entry.getValue());
    }
    return text.toString();
  }

  private static void addRatesByLayout(Map<String, List<Integer>> ratesByLayout, List<MixerFormat> formats) {
    for (MixerFormat format : formats) {
      final String layoutText = format.toLayoutText();
      List<Integer> rates = ratesByLayout.get(layoutText);
      if (rates == null) {
        rates = new ArrayList<>();
        ratesByLayout.put(layoutText, rates);
      }
      rates.add(format.sampleRate);
    }
  }

  /// narrowest first so integer sources keep their own depth, float goes into the widest container.
  private static int[] losslessEncodingsFor(@C.PcmEncoding int encoding) {
    switch (encoding) {
      case C.ENCODING_PCM_16BIT:
        return new int[] {C.ENCODING_PCM_16BIT, C.ENCODING_PCM_24BIT, C.ENCODING_PCM_32BIT};
      case C.ENCODING_PCM_24BIT:
        return new int[] {C.ENCODING_PCM_24BIT, C.ENCODING_PCM_32BIT};
      case C.ENCODING_PCM_32BIT:
        return new int[] {C.ENCODING_PCM_32BIT};
      case C.ENCODING_PCM_FLOAT:
        return new int[] {C.ENCODING_PCM_32BIT, C.ENCODING_PCM_24BIT, C.ENCODING_PCM_16BIT};
      default:
        return new int[0];
    }
  }

  private static boolean isIntegerPcm(int encoding) {
    return encoding == C.ENCODING_PCM_16BIT || encoding == C.ENCODING_PCM_24BIT || encoding == C.ENCODING_PCM_32BIT;
  }

  private static int bitDepthOf(int encoding) {
    switch (encoding) {
      case AudioFormat.ENCODING_PCM_16BIT:
        return 16;
      case AudioFormat.ENCODING_PCM_24BIT_PACKED:
        return 24;
      case AudioFormat.ENCODING_PCM_32BIT:
      case AudioFormat.ENCODING_PCM_FLOAT:
        return 32;
      default:
        return 0;
    }
  }

  private static boolean isUsbType(int type) {
    return type == AudioDeviceInfo.TYPE_USB_DEVICE || type == AudioDeviceInfo.TYPE_USB_HEADSET || type == AudioDeviceInfo.TYPE_USB_ACCESSORY;
  }

  private static int mediaRouteRankOf(int type) {
    switch (type) {
      case AudioDeviceInfo.TYPE_HEARING_AID:
      case AudioDeviceInfo.TYPE_BLE_HEADSET:
      case AudioDeviceInfo.TYPE_BLE_SPEAKER:
      case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP:
        return 5;
      case AudioDeviceInfo.TYPE_WIRED_HEADPHONES:
      case AudioDeviceInfo.TYPE_WIRED_HEADSET:
      case AudioDeviceInfo.TYPE_LINE_ANALOG:
      case AudioDeviceInfo.TYPE_LINE_DIGITAL:
      case AudioDeviceInfo.TYPE_AUX_LINE:
        return 4;
      case AudioDeviceInfo.TYPE_USB_HEADSET:
      case AudioDeviceInfo.TYPE_USB_DEVICE:
      case AudioDeviceInfo.TYPE_USB_ACCESSORY:
      case AudioDeviceInfo.TYPE_DOCK:
      case AudioDeviceInfo.TYPE_DOCK_ANALOG:
        return 3;
      case AudioDeviceInfo.TYPE_HDMI:
      case AudioDeviceInfo.TYPE_HDMI_ARC:
      case AudioDeviceInfo.TYPE_HDMI_EARC:
        return 2;
      case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER:
        return 1;
      default:
        return 0;
    }
  }

  private static boolean isSelectableOutput(int type) {
    switch (type) {
      case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER:
      case AudioDeviceInfo.TYPE_WIRED_HEADSET:
      case AudioDeviceInfo.TYPE_WIRED_HEADPHONES:
      case AudioDeviceInfo.TYPE_LINE_ANALOG:
      case AudioDeviceInfo.TYPE_LINE_DIGITAL:
      case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP:
      case AudioDeviceInfo.TYPE_HDMI:
      case AudioDeviceInfo.TYPE_HDMI_ARC:
      case AudioDeviceInfo.TYPE_HDMI_EARC:
      case AudioDeviceInfo.TYPE_USB_DEVICE:
      case AudioDeviceInfo.TYPE_USB_ACCESSORY:
      case AudioDeviceInfo.TYPE_USB_HEADSET:
      case AudioDeviceInfo.TYPE_DOCK:
      case AudioDeviceInfo.TYPE_DOCK_ANALOG:
      case AudioDeviceInfo.TYPE_AUX_LINE:
      case AudioDeviceInfo.TYPE_HEARING_AID:
      case AudioDeviceInfo.TYPE_BLE_HEADSET:
      case AudioDeviceInfo.TYPE_BLE_SPEAKER:
      case AudioDeviceInfo.TYPE_BLE_BROADCAST:
        return true;
      default:
        return false;
    }
  }

  private static Map<String, Object> statusOf(String reason, @Nullable AudioDeviceInfo device, int sampleRate, int bitDepth) {
    @Nullable final CharSequence productName = device == null ? null : device.getProductName();
    @Nullable final String deviceName = productName == null ? null : productName.toString();
    @Nullable final Integer deviceId = device == null ? null : device.getId();
    return statusOf(reason, deviceId, deviceName, sampleRate, bitDepth);
  }

  private static Map<String, Object> statusOf(String reason, @Nullable Integer deviceId, @Nullable String deviceName, int sampleRate,
      int bitDepth) {
    final boolean isUsbDirect = deviceId != null && deviceId == USB_DIRECT_DEVICE_ID;
    final boolean isSupported = Build.VERSION.SDK_INT >= 34 || isUsbDirect;
    final Map<String, Object> map = new HashMap<>();
    map.put("supported", isSupported);
    map.put("reason", reason);
    map.put("deviceId", deviceId);
    map.put("deviceName", deviceName);
    map.put("sampleRate", sampleRate);
    map.put("bitDepth", bitDepth);
    return map;
  }

  private static Map<String, Object> usbDeviceEntryOf(UsbAudioDevice device) {
    final Map<String, Object> map = new HashMap<>();
    map.put("id", USB_DIRECT_DEVICE_ID);
    map.put("type", AudioDeviceInfo.TYPE_USB_DEVICE);
    map.put("name", device.name);
    map.put("address", null);
    map.put("isRouted", true);
    map.put("bitPerfect", true);
    map.put("maxSampleRate", device.getMaxSampleRate());
    map.put("maxBitDepth", device.getMaxBitDepth());
    map.put("usbDirect", true);
    return map;
  }

  private static final class DeviceMixerFormats {
    static final DeviceMixerFormats EMPTY = new DeviceMixerFormats(Collections.emptyList(), Collections.emptyList());

    final List<MixerFormat> bitPerfect;

    /// mandatory for usb outputs on Android 14+, unlike bit-perfect.
    final List<MixerFormat> nativeRate;

    private DeviceMixerFormats(List<MixerFormat> bitPerfect, List<MixerFormat> nativeRate) {
      this.bitPerfect = bitPerfect;
      this.nativeRate = nativeRate;
    }

    boolean isEmpty() {
      return bitPerfect.isEmpty() && nativeRate.isEmpty();
    }

    @RequiresApi(34)
    static DeviceMixerFormats listFor(AudioManager audioManager, AudioDeviceInfo device) {
      final List<MixerFormat> bitPerfect = new ArrayList<>();
      final List<MixerFormat> nativeRate = new ArrayList<>();
      for (AudioMixerAttributes attributes : audioManager.getSupportedMixerAttributes(device)) {
        final int mixerBehavior = attributes.getMixerBehavior();
        if (mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT) {
          bitPerfect.add(new MixerFormat(attributes, true));
        } else if (IS_NATIVE_RATE_FALLBACK_ENABLED && mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_DEFAULT) {
          nativeRate.add(new MixerFormat(attributes, false));
        }
      }
      return new DeviceMixerFormats(bitPerfect, nativeRate);
    }
  }

  @RequiresApi(34)
  private static final class MixerFormat {
    final AudioMixerAttributes attributes;
    final boolean isBitPerfect;
    final int encoding;
    final int sampleRate;
    final int channelMask;

    private MixerFormat(AudioMixerAttributes attributes, boolean isBitPerfect) {
      final AudioFormat format = attributes.getFormat();
      this.attributes = attributes;
      this.isBitPerfect = isBitPerfect;
      this.encoding = format.getEncoding();
      this.sampleRate = format.getSampleRate();
      this.channelMask = format.getChannelMask();
    }

    boolean setPreferred(AudioManager audioManager, android.media.AudioAttributes audioAttributes, AudioDeviceInfo device) {
      try {
        return audioManager.setPreferredMixerAttributes(audioAttributes, device, attributes);
      } catch (RuntimeException e) {
        Log.w(TAG, "setPreferredMixerAttributes failed", e);
        return false;
      }
    }

    /// with the index mask, entries that only have one can't match a track.
    String toLayoutText() {
      final int channelIndexMask = attributes.getFormat().getChannelIndexMask();
      final String behaviorText = isBitPerfect ? "bit-perfect" : "default";
      return behaviorText + " enc " + encoding + " mask 0x" + Integer.toHexString(channelMask) + " index 0x" + Integer.toHexString(channelIndexMask);
    }

    @Override
    public String toString() {
      return toLayoutText() + " " + sampleRate + " Hz";
    }

    void clearPreferred(AudioManager audioManager, android.media.AudioAttributes audioAttributes, AudioDeviceInfo device) {
      try {
        audioManager.clearPreferredMixerAttributes(audioAttributes, device);
      } catch (RuntimeException ignored) {
      }
    }
  }
}
