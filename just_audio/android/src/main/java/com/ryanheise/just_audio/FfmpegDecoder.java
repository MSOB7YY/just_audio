// by claude
package com.ryanheise.just_audio;

import android.net.Uri;

import androidx.annotation.Keep;
import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSourceUtil;
import androidx.media3.datasource.DataSpec;

import java.io.IOException;
import java.io.InterruptedIOException;

/// one file opened by FFmpeg, read through its own [DataSource] so FFmpeg can seek anywhere in it.
@UnstableApi
final class FfmpegDecoder {

  static final int READ_END = -1;
  static final int READ_FORMAT_CHANGED = -2;

  static final int SEEK_DONE = 0;
  static final int SEEK_PAST_END = 1;
  static final int SEEK_UNSUPPORTED = 2;

  private static final int INPUT_BUFFER_BYTES = 64 * 1024;

  static {
    System.loadLibrary("just_audio_native");
  }

  private final Uri uri;
  private final DataSource dataSource;
  private final long length;
  private final byte[] inputBuffer = new byte[INPUT_BUFFER_BYTES];
  private final long[] formatValues = new long[5];

  private boolean isInputOpen;
  private long inputPosition;
  private long handle;

  private FfmpegDecoder(Uri uri, DataSource dataSource, long length) {
    this.uri = uri;
    this.dataSource = dataSource;
    this.length = length;
  }

  /// null when FFmpeg is missing or finds no audio it can decode.
  @Nullable
  static FfmpegDecoder open(Uri uri, DataSource dataSource, long length) throws IOException {
    final FfmpegDecoder decoder = new FfmpegDecoder(uri, dataSource, length);
    try {
      final String lastSegment = uri.getLastPathSegment();
      final String fileName = lastSegment == null ? "" : lastSegment;
      decoder.handle = decoder.nativeOpen(fileName, length, length != C.LENGTH_UNSET, decoder.inputBuffer);
    } finally {
      if (decoder.handle == 0) decoder.release();
    }
    return decoder.handle == 0 ? null : decoder;
  }

  Format getFormat() {
    nativeGetFormat(handle, formatValues);
    final long bitrate = formatValues[4];
    return new Format.Builder()
        .setId("0")
        .setSampleMimeType(MimeTypes.AUDIO_RAW)
        .setSampleRate((int) formatValues[0])
        .setChannelCount((int) formatValues[1])
        .setPcmEncoding((int) formatValues[2])
        .setAverageBitrate(bitrate > 0 && bitrate <= Integer.MAX_VALUE ? (int) bitrate : Format.NO_VALUE)
        .build();
  }

  long getDurationUs() {
    nativeGetFormat(handle, formatValues);
    final long durationUs = formatValues[3];
    return durationUs < 0 ? C.TIME_UNSET : durationUs;
  }

  /// where the next read starts.
  long getPositionUs() {
    return nativeGetPositionUs(handle);
  }

  /// the bytes written to [out], or one of the READ values.
  int read(byte[] out, int capacity) throws IOException {
    return nativeRead(handle, inputBuffer, out, capacity);
  }

  /// one of the SEEK values.
  int seek(long timeUs) throws IOException {
    return nativeSeek(handle, inputBuffer, timeUs);
  }

  /// false when the stream ends before [timeUs].
  boolean skipTo(long timeUs) throws IOException {
    return nativeSkipTo(handle, inputBuffer, timeUs);
  }

  void release() {
    if (handle != 0) {
      nativeRelease(handle);
      handle = 0;
    }
    closeInput();
  }

  private void closeInput() {
    isInputOpen = false;
    DataSourceUtil.closeQuietly(dataSource);
  }

  /// called by FFmpeg, 0 or less is the end.
  @Keep
  private int readInput(long position, int size) throws IOException {
    if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
    if (length != C.LENGTH_UNSET && position >= length) return C.RESULT_END_OF_INPUT;
    if (!isInputOpen || position != inputPosition) {
      closeInput();
      dataSource.open(new DataSpec.Builder().setUri(uri).setPosition(position).build());
      isInputOpen = true;
      inputPosition = position;
    }
    final int read = dataSource.read(inputBuffer, 0, size);
    if (read > 0) inputPosition += read;
    return read;
  }

  private native long nativeOpen(String fileName, long length, boolean isSeekable, byte[] input) throws IOException;

  private native void nativeGetFormat(long handle, long[] out);

  private native long nativeGetPositionUs(long handle);

  private native int nativeRead(long handle, byte[] input, byte[] out, int capacity) throws IOException;

  private native int nativeSeek(long handle, byte[] input, long timeUs) throws IOException;

  private native boolean nativeSkipTo(long handle, byte[] input, long timeUs) throws IOException;

  private native void nativeRelease(long handle);
}
