// by claude
package com.ryanheise.just_audio;

import android.net.Uri;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.DataReader;
import androidx.media3.common.Format;
import androidx.media3.common.util.ParsableByteArray;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.common.util.Util;
import androidx.media3.datasource.DataSource;
import androidx.media3.exoplayer.analytics.PlayerId;
import androidx.media3.exoplayer.source.BundledExtractorsAdapter;
import androidx.media3.exoplayer.source.ProgressiveMediaExtractor;
import androidx.media3.exoplayer.source.UnrecognizedInputFormatException;
import androidx.media3.extractor.Extractor;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.ExtractorsFactory;
import androidx.media3.extractor.PositionHolder;
import androidx.media3.extractor.SeekMap;
import androidx.media3.extractor.SeekPoint;
import androidx.media3.extractor.TrackOutput;

import java.io.IOException;
import java.util.List;
import java.util.Map;

/// media3's extractors, with [FfmpegDecoder] taking over files none of them recognizes. its PCM goes through the player like
/// a wav file. [Factory#preferFfmpeg] makes FFmpeg go first, for files media3 recognizes but can't decode.
@UnstableApi
final class FfmpegFallbackExtractor implements ProgressiveMediaExtractor {

  private static final int SAMPLES_PER_SECOND = 10;

  private final Factory factory;
  private final BundledExtractorsAdapter bundledExtractor;

  @Nullable private FfmpegDecoder decoder;
  @Nullable private Uri uri;
  private long length;
  private boolean isFfmpeg;
  private boolean didTryFfmpeg;

  private final ParsableByteArray sample = new ParsableByteArray();
  @Nullable private TrackOutput trackOutput;
  private int sampleBytes;
  private long pendingSeekUs = C.TIME_UNSET;
  private long positionUs;
  private long outputBytes;
  private boolean didLeaveStart;

  private FfmpegFallbackExtractor(Factory factory) {
    this.factory = factory;
    this.bundledExtractor = new BundledExtractorsAdapter(factory.extractorsFactory);
  }

  @Override
  public void init(DataReader dataReader, Uri uri, Map<String, List<String>> responseHeaders, long position, long length,
      ExtractorOutput output) throws IOException {
    if (isFfmpeg) return;
    if (factory.isFfmpegPreferred && !didTryFfmpeg && openFfmpeg(uri, length, output)) return;
    try {
      bundledExtractor.init(dataReader, uri, responseHeaders, position, length, output);
    } catch (UnrecognizedInputFormatException e) {
      if (didTryFfmpeg || !openFfmpeg(uri, length, output)) throw e;
    }
  }

  private boolean openFfmpeg(Uri uri, long length, ExtractorOutput output) throws IOException {
    this.uri = uri;
    this.length = length;
    decoder = openDecoder();
    didTryFfmpeg = true;
    if (decoder == null) return false;
    isFfmpeg = true;
    trackOutput = output.track(0, C.TRACK_TYPE_AUDIO);
    outputFormat(decoder);
    output.seekMap(new FfmpegSeekMap(decoder.getDurationUs(), length != C.LENGTH_UNSET));
    output.endTracks();
    return true;
  }

  @Nullable
  private FfmpegDecoder openDecoder() throws IOException {
    final DataSource dataSource = factory.dataSourceFactory.createDataSource();
    return FfmpegDecoder.open(uri, dataSource, length);
  }

  private void outputFormat(FfmpegDecoder decoder) {
    final Format pcmFormat = decoder.getFormat();
    final int frameBytes = Util.getPcmFrameSize(pcmFormat.pcmEncoding, pcmFormat.channelCount);
    sampleBytes = pcmFormat.sampleRate / SAMPLES_PER_SECOND * frameBytes;
    sample.ensureCapacity(sampleBytes);
    trackOutput.format(pcmFormat.buildUpon().setMaxInputSize(sampleBytes).build());
  }

  @Override
  public int read(PositionHolder positionHolder) throws IOException {
    if (!isFfmpeg) return bundledExtractor.read(positionHolder);
    try {
      return readFfmpeg();
    } catch (IOException e) {
      // -- the loader retries from a byte position, FFmpeg's own read position isn't one
      outputBytes = 0;
      if (pendingSeekUs == C.TIME_UNSET) pendingSeekUs = positionUs;
      releaseDecoder();
      throw e;
    }
  }

  private int readFfmpeg() throws IOException {
    if (decoder == null) {
      decoder = openDecoder();
      if (decoder == null) throw new IOException("FFmpeg couldn't reopen the file");
    }
    if (pendingSeekUs != C.TIME_UNSET) {
      final boolean didSeek = seekDecoder(pendingSeekUs);
      pendingSeekUs = C.TIME_UNSET;
      if (!didSeek) return Extractor.RESULT_END_OF_INPUT;
    }
    didLeaveStart = true;
    positionUs = decoder.getPositionUs();
    final int read = decoder.read(sample.getData(), sampleBytes);
    if (read == FfmpegDecoder.READ_END) return Extractor.RESULT_END_OF_INPUT;
    if (read == FfmpegDecoder.READ_FORMAT_CHANGED) {
      outputFormat(decoder);
      return Extractor.RESULT_CONTINUE;
    }
    sample.setPosition(0);
    trackOutput.sampleData(sample, read);
    trackOutput.sampleMetadata(positionUs, C.BUFFER_FLAG_KEY_FRAME, read, 0, null);
    outputBytes += read;
    return Extractor.RESULT_CONTINUE;
  }

  /// false when the stream ends before [timeUs].
  private boolean seekDecoder(long timeUs) throws IOException {
    final int result = decoder.seek(timeUs);
    if (result != FfmpegDecoder.SEEK_UNSUPPORTED) return result == FfmpegDecoder.SEEK_DONE;
    // -- no seeking in this format, decode up to it from the start
    releaseDecoder();
    decoder = openDecoder();
    return decoder != null && decoder.skipTo(timeUs);
  }

  @Override
  public void seek(long position, long seekTimeUs) {
    if (!isFfmpeg) {
      bundledExtractor.seek(position, seekTimeUs);
      return;
    }
    final boolean isAtStart = seekTimeUs == 0 && !didLeaveStart;
    pendingSeekUs = isAtStart ? C.TIME_UNSET : seekTimeUs;
    outputBytes = 0;
  }

  /// the loader checks its buffer every so many bytes of this, the decoded ones keep low bitrate files from filling it.
  @Override
  public long getCurrentInputPosition() {
    return isFfmpeg ? outputBytes : bundledExtractor.getCurrentInputPosition();
  }

  @Override
  public void disableSeekingOnMp3Streams() {
    if (!isFfmpeg) bundledExtractor.disableSeekingOnMp3Streams();
  }

  @Override
  public void release() {
    releaseDecoder();
    bundledExtractor.release();
  }

  private void releaseDecoder() {
    if (decoder == null) return;
    decoder.release();
    decoder = null;
  }

  @Nullable
  @Override
  public String getUnderlyingImplementationName() {
    return isFfmpeg ? "FfmpegDecoder" : bundledExtractor.getUnderlyingImplementationName();
  }

  private static final class FfmpegSeekMap implements SeekMap {

    private final long durationUs;
    private final boolean isSeekable;

    FfmpegSeekMap(long durationUs, boolean isSeekable) {
      this.durationUs = durationUs;
      this.isSeekable = isSeekable;
    }

    @Override
    public boolean isSeekable() {
      return isSeekable;
    }

    @Override
    public long getDurationUs() {
      return durationUs;
    }

    @Override
    public SeekPoints getSeekPoints(long timeUs) {
      return new SeekPoints(new SeekPoint(timeUs, 0));
    }
  }

  static final class Factory implements ProgressiveMediaExtractor.Factory {

    private final DataSource.Factory dataSourceFactory;
    private final ExtractorsFactory extractorsFactory;
    private volatile boolean isFfmpegPreferred;

    Factory(DataSource.Factory dataSourceFactory, ExtractorsFactory extractorsFactory) {
      this.dataSourceFactory = dataSourceFactory;
      this.extractorsFactory = extractorsFactory;
    }

    /// true when it wasn't already.
    boolean preferFfmpeg() {
      if (isFfmpegPreferred) return false;
      isFfmpegPreferred = true;
      return true;
    }

    @Override
    public ProgressiveMediaExtractor createProgressiveMediaExtractor(PlayerId playerId) {
      return new FfmpegFallbackExtractor(this);
    }
  }
}
