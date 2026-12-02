// by claude
//
// Decodes the best audio stream of any file to interleaved PCM, with the FFmpeg of libffmpegkit. Another package ships that
// library, so its functions are looked up at runtime and without it nothing opens.

#include <dlfcn.h>
#include <jni.h>

#include <algorithm>
#include <cstdint>
#include <cstring>

extern "C" {
#include <libavcodec/avcodec.h>
#include <libavformat/avformat.h>
}

namespace {

constexpr int kIoBufferBytes = 64 * 1024;

// -- android.media.AudioFormat
constexpr int kEncodingPcm16 = 2;
constexpr int kEncodingPcmFloat = 4;
constexpr int kEncodingPcm24 = 21;
constexpr int kEncodingPcm32 = 22;

constexpr jint kReadEnd = -1;
constexpr jint kReadFormatChanged = -2;

constexpr jint kSeekDone = 0;
constexpr jint kSeekPastEnd = 1;
constexpr jint kSeekUnsupported = 2;

constexpr AVRational kMicroseconds = {1, 1000000};

// -- decoders start from silence, what comes before the target warms them up
constexpr int64_t kSeekPrerollUs = 100000;
constexpr int64_t kMaxLateSeekUs = 200000;

#define FFMPEG_FUNCTIONS(F)        \
  F(avformat_version)              \
  F(avcodec_version)               \
  F(avutil_version)                \
  F(avformat_alloc_context)        \
  F(avformat_open_input)           \
  F(avformat_find_stream_info)     \
  F(avformat_close_input)          \
  F(av_find_best_stream)           \
  F(av_read_frame)                 \
  F(av_seek_frame)                 \
  F(avio_alloc_context)            \
  F(avio_context_free)             \
  F(avcodec_alloc_context3)        \
  F(avcodec_parameters_to_context) \
  F(avcodec_open2)                 \
  F(avcodec_free_context)          \
  F(avcodec_send_packet)           \
  F(avcodec_receive_frame)         \
  F(avcodec_flush_buffers)         \
  F(av_packet_alloc)               \
  F(av_packet_unref)               \
  F(av_packet_free)                \
  F(av_frame_alloc)                \
  F(av_frame_free)                 \
  F(av_sample_fmt_is_planar)       \
  F(av_malloc)                     \
  F(av_freep)                      \
  F(av_rescale_q)

struct Ffmpeg {
#define DECLARE_FUNCTION(name) decltype(&::name) name;
  FFMPEG_FUNCTIONS(DECLARE_FUNCTION)
#undef DECLARE_FUNCTION

  bool isLoaded = false;

  Ffmpeg() {
    void *library = dlopen("libffmpegkit.so", RTLD_NOW);
    if (library == nullptr) return;
#define LOAD_FUNCTION(name)                                          \
  name = reinterpret_cast<decltype(&::name)>(dlsym(library, #name)); \
  if (name == nullptr) return;
    FFMPEG_FUNCTIONS(LOAD_FUNCTION)
#undef LOAD_FUNCTION
    // -- the struct layouts come from our headers
    isLoaded = AV_VERSION_MAJOR(avformat_version()) == LIBAVFORMAT_VERSION_MAJOR &&
               AV_VERSION_MAJOR(avcodec_version()) == LIBAVCODEC_VERSION_MAJOR &&
               AV_VERSION_MAJOR(avutil_version()) == LIBAVUTIL_VERSION_MAJOR;
  }
};

const Ffmpeg &ffmpeg() {
  static const Ffmpeg instance;
  return instance;
}

struct PcmFormat {
  int sampleRate = 0;
  int channels = 0;
  int encoding = 0;

  int bytesPerSample() const {
    switch (encoding) {
      case kEncodingPcm16:
        return 2;
      case kEncodingPcm24:
        return 3;
      default:
        return 4;
    }
  }

  bool operator==(const PcmFormat &other) const {
    return sampleRate == other.sampleRate && channels == other.channels && encoding == other.encoding;
  }
};

template <typename In, typename Write>
void interleave(const AVFrame *frame, int offset, int count, int channels, int bytesPerSample, uint8_t *out, Write write) {
  const bool isPlanar = ffmpeg().av_sample_fmt_is_planar(static_cast<AVSampleFormat>(frame->format)) != 0;
  const int stride = isPlanar ? 1 : channels;
  const int frameBytes = channels * bytesPerSample;
  for (int ch = 0; ch < channels; ch++) {
    const In *in = isPlanar ? reinterpret_cast<const In *>(frame->extended_data[ch]) + offset
                            : reinterpret_cast<const In *>(frame->extended_data[0]) + static_cast<size_t>(offset) * channels + ch;
    uint8_t *sample = out + ch * bytesPerSample;
    for (int i = 0; i < count; i++) {
      write(sample, in[static_cast<size_t>(i) * stride]);
      sample += frameBytes;
    }
  }
}

template <typename Out>
void store(uint8_t *out, Out value) {
  std::memcpy(out, &value, sizeof(Out));
}

class Decoder {
 public:
  Decoder(JNIEnv *env, jobject thiz, jlong length, bool isSeekable) : length_(length), isSeekable_(isSeekable) {
    const jclass type = env->GetObjectClass(thiz);
    readInputMethod_ = env->GetMethodID(type, "readInput", "(JI)I");
    env->DeleteLocalRef(type);
  }

  ~Decoder() {
    const Ffmpeg &ff = ffmpeg();
    ff.av_packet_free(&packet_);
    ff.av_frame_free(&frame_);
    ff.avcodec_free_context(&codec_);
    ff.avformat_close_input(&format_);
    if (io_ != nullptr) {
      // -- avformat may have swapped the buffer for a larger one
      ff.av_freep(&io_->buffer);
      ff.avio_context_free(&io_);
    }
  }

  /// the java side of the running call, FFmpeg reads through it.
  struct Call {
    Call(Decoder *decoder, JNIEnv *env, jobject thiz, jbyteArray input) : decoder(decoder) {
      decoder->env_ = env;
      decoder->thiz_ = thiz;
      decoder->input_ = input;
    }
    ~Call() { decoder->env_ = nullptr; }
    Decoder *decoder;
  };

  bool open(const char *fileName) {
    const Ffmpeg &ff = ffmpeg();
    auto *ioBuffer = static_cast<uint8_t *>(ff.av_malloc(kIoBufferBytes));
    if (ioBuffer == nullptr) return false;
    io_ = ff.avio_alloc_context(ioBuffer, kIoBufferBytes, 0, this, readIo, nullptr, seekIo);
    if (io_ == nullptr) {
      ff.av_freep(&ioBuffer);
      return false;
    }
    io_->seekable = isSeekable_ ? AVIO_SEEKABLE_NORMAL : 0;

    format_ = ff.avformat_alloc_context();
    if (format_ == nullptr) return false;
    format_->pb = io_;
    // -- playlist formats would open whatever url or file they name
    format_->io_open = denyOpen;
    if (ff.avformat_open_input(&format_, fileName, nullptr, nullptr) < 0) return false;
    if (ff.avformat_find_stream_info(format_, nullptr) < 0) return false;

    const AVCodec *codec = nullptr;
    streamIndex_ = ff.av_find_best_stream(format_, AVMEDIA_TYPE_AUDIO, -1, -1, &codec, 0);
    if (streamIndex_ < 0 || codec == nullptr) return false;
    for (unsigned i = 0; i < format_->nb_streams; i++) {
      if (static_cast<int>(i) != streamIndex_) format_->streams[i]->discard = AVDISCARD_ALL;
    }

    const AVStream *stream = format_->streams[streamIndex_];
    timeBase_ = stream->time_base;
    startTime_ = stream->start_time == AV_NOPTS_VALUE ? 0 : stream->start_time;

    codec_ = ff.avcodec_alloc_context3(codec);
    if (codec_ == nullptr || ff.avcodec_parameters_to_context(codec_, stream->codecpar) < 0) return false;
    codec_->pkt_timebase = timeBase_;
    codec_->thread_count = 1;
    if (ff.avcodec_open2(codec_, codec, nullptr) < 0) return false;

    frame_ = ff.av_frame_alloc();
    packet_ = ff.av_packet_alloc();
    if (frame_ == nullptr || packet_ == nullptr) return false;
    return skipTo(0);
  }

  /// moves to a keyframe before [timeUs] and decodes up to it.
  jint seek(int64_t timeUs) {
    // -- raw streams without timestamps seek to a guess
    if (durationUs() < 0) return kSeekUnsupported;
    const Ffmpeg &ff = ffmpeg();
    const int64_t prerollUs = std::max<int64_t>(0, timeUs - kSeekPrerollUs);
    const int64_t timestamp = ff.av_rescale_q(prerollUs, kMicroseconds, timeBase_) + startTime_;
    if (ff.av_seek_frame(format_, streamIndex_, timestamp, AVSEEK_FLAG_BACKWARD) < 0) return kSeekUnsupported;
    ff.avcodec_flush_buffers(codec_);
    isDraining_ = false;
    hasFrame_ = false;
    if (!skipTo(timeUs, true)) return samplesSinceAnchor_ > 0 ? kSeekPastEnd : kSeekUnsupported;
    return positionUs() > timeUs + kMaxLateSeekUs ? kSeekUnsupported : kSeekDone;
  }

  /// decodes forward until the sample at [timeUs]. only the first frame is placed by its timestamp, the rest follow it like
  /// they do while reading. after a seek, frames before the first timestamp can't be placed and are dropped.
  bool skipTo(int64_t timeUs, bool isAfterSeek = false) {
    const Ffmpeg &ff = ffmpeg();
    bool isPlaced = hasFrame_;
    bool isCurrentFrame = hasFrame_ && frameOffset_ == 0;
    if (!isPlaced) {
      anchorUs_ = timeUs;
      samplesSinceAnchor_ = 0;
    }
    while (isCurrentFrame || decodeFrame()) {
      isCurrentFrame = false;
      const int64_t timestamp = frame_->best_effort_timestamp;
      const bool hasTimestamp = timestamp != AV_NOPTS_VALUE;
      if (!isPlaced && isAfterSeek && !hasTimestamp) continue;
      if (!isPlaced && hasTimestamp) anchorUs_ = ff.av_rescale_q(timestamp - startTime_, timeBase_, kMicroseconds);
      isPlaced = true;
      const int64_t targetSample = (timeUs - anchorUs_) * frame_->sample_rate / 1000000;
      const int64_t skipped = targetSample - samplesSinceAnchor_;
      if (skipped >= frame_->nb_samples) {
        samplesSinceAnchor_ += frame_->nb_samples;
        continue;
      }
      frameOffset_ = static_cast<int>(std::max<int64_t>(0, skipped));
      samplesSinceAnchor_ += frameOffset_;
      pcm_ = formatOf(frame_);
      isFormatPending_ = false;
      hasFrame_ = true;
      return true;
    }
    hasFrame_ = false;
    return false;
  }

  /// the bytes written to [out], or one of the kRead values.
  jint read(jbyteArray out, int capacity) {
    if (!hasFrame_) return kReadEnd;
    int written = 0;
    while (written < capacity) {
      if (frameOffset_ >= frame_->nb_samples) {
        if (!decodeFrame()) {
          hasFrame_ = false;
          break;
        }
        frameOffset_ = 0;
        const PcmFormat format = formatOf(frame_);
        if (!(format == pcm_)) {
          anchorUs_ = positionUs();
          samplesSinceAnchor_ = 0;
          pendingPcm_ = format;
          isFormatPending_ = true;
        }
      }
      if (isFormatPending_) {
        if (written > 0) break;
        pcm_ = pendingPcm_;
        isFormatPending_ = false;
        return kReadFormatChanged;
      }
      const int frameBytes = pcm_.channels * pcm_.bytesPerSample();
      const int count = std::min(frame_->nb_samples - frameOffset_, (capacity - written) / frameBytes);
      if (count == 0) break;
      auto *bytes = static_cast<uint8_t *>(env_->GetPrimitiveArrayCritical(out, nullptr));
      if (bytes == nullptr) break;
      convert(count, bytes + written);
      env_->ReleasePrimitiveArrayCritical(out, bytes, 0);
      frameOffset_ += count;
      samplesSinceAnchor_ += count;
      written += count * frameBytes;
    }
    return written > 0 ? written : kReadEnd;
  }

  int64_t positionUs() const { return anchorUs_ + samplesSinceAnchor_ * INT64_C(1000000) / pcm_.sampleRate; }

  int64_t durationUs() const {
    const AVStream *stream = format_->streams[streamIndex_];
    if (stream->duration > 0) return ffmpeg().av_rescale_q(stream->duration, timeBase_, kMicroseconds);
    return format_->duration > 0 ? format_->duration : -1;
  }

  int64_t bitrate() const {
    const int64_t streamBitrate = format_->streams[streamIndex_]->codecpar->bit_rate;
    return streamBitrate > 0 ? streamBitrate : format_->bit_rate;
  }

  const PcmFormat &pcm() const { return pcm_; }

 private:
  static int readIo(void *opaque, uint8_t *buffer, int size) {
    auto *decoder = static_cast<Decoder *>(opaque);
    JNIEnv *env = decoder->env_;
    // -- the java exception is thrown once the call returns
    if (env == nullptr || env->ExceptionCheck()) return AVERROR(EIO);
    const jint requested = std::min(size, kIoBufferBytes);
    const jint read = env->CallIntMethod(decoder->thiz_, decoder->readInputMethod_, static_cast<jlong>(decoder->inputPosition_), requested);
    if (env->ExceptionCheck()) return AVERROR(EIO);
    if (read <= 0) return AVERROR_EOF;
    env->GetByteArrayRegion(decoder->input_, 0, read, reinterpret_cast<jbyte *>(buffer));
    decoder->inputPosition_ += read;
    return read;
  }

  static int64_t seekIo(void *opaque, int64_t offset, int whence) {
    auto *decoder = static_cast<Decoder *>(opaque);
    const int origin = whence & ~AVSEEK_FORCE;
    const bool isLengthKnown = decoder->length_ >= 0;
    if (origin == AVSEEK_SIZE) return isLengthKnown ? decoder->length_ : AVERROR(ENOSYS);
    if (origin == SEEK_END && !isLengthKnown) return AVERROR(ENOSYS);
    const int64_t base = origin == SEEK_CUR ? decoder->inputPosition_ : origin == SEEK_END ? decoder->length_ : 0;
    decoder->inputPosition_ = base + offset;
    return decoder->inputPosition_;
  }

  static int denyOpen(AVFormatContext *, AVIOContext **, const char *, int, AVDictionary **) { return AVERROR(EPERM); }

  bool decodeFrame() {
    const Ffmpeg &ff = ffmpeg();
    for (;;) {
      const int received = ff.avcodec_receive_frame(codec_, frame_);
      if (received >= 0) {
        if (frame_->nb_samples > 0 && frame_->sample_rate > 0 && frame_->ch_layout.nb_channels > 0) return true;
        continue;
      }
      if (received == AVERROR_EOF || isDraining_ || !sendPacket()) return false;
    }
  }

  bool sendPacket() {
    const Ffmpeg &ff = ffmpeg();
    for (;;) {
      const int result = ff.av_read_frame(format_, packet_);
      // -- a failed read can still give a cut packet
      if (env_->ExceptionCheck()) {
        ff.av_packet_unref(packet_);
        return false;
      }
      if (result < 0) {
        isDraining_ = true;
        return ff.avcodec_send_packet(codec_, nullptr) >= 0;
      }
      const bool isAudio = packet_->stream_index == streamIndex_;
      // -- a corrupt packet only loses itself
      const bool isSent = isAudio && ff.avcodec_send_packet(codec_, packet_) >= 0;
      ff.av_packet_unref(packet_);
      if (isSent) return true;
    }
  }

  PcmFormat formatOf(const AVFrame *frame) const {
    PcmFormat format;
    format.sampleRate = frame->sample_rate;
    format.channels = frame->ch_layout.nb_channels;
    switch (frame->format) {
      case AV_SAMPLE_FMT_U8:
      case AV_SAMPLE_FMT_U8P:
      case AV_SAMPLE_FMT_S16:
      case AV_SAMPLE_FMT_S16P:
        format.encoding = kEncodingPcm16;
        break;
      case AV_SAMPLE_FMT_S32:
      case AV_SAMPLE_FMT_S32P: {
        // -- FFmpeg keeps 24 bit samples in the high bytes of 32
        const int bits = codec_->bits_per_raw_sample;
        format.encoding = bits > 0 && bits <= 24 ? kEncodingPcm24 : kEncodingPcm32;
        break;
      }
      case AV_SAMPLE_FMT_S64:
      case AV_SAMPLE_FMT_S64P:
        format.encoding = kEncodingPcm32;
        break;
      default:
        format.encoding = kEncodingPcmFloat;
        break;
    }
    return format;
  }

  void convert(int count, uint8_t *out) {
    const int channels = pcm_.channels;
    const int bytes = pcm_.bytesPerSample();
    const bool is24Bit = pcm_.encoding == kEncodingPcm24;
    switch (frame_->format) {
      case AV_SAMPLE_FMT_U8:
      case AV_SAMPLE_FMT_U8P:
        interleave<uint8_t>(frame_, frameOffset_, count, channels, bytes, out, [](uint8_t *o, uint8_t v) {
          store(o, static_cast<int16_t>((v - 128) * 256));
        });
        break;
      case AV_SAMPLE_FMT_S16:
      case AV_SAMPLE_FMT_FLT:
        copy(count, out);
        break;
      case AV_SAMPLE_FMT_S16P:
        interleave<int16_t>(frame_, frameOffset_, count, channels, bytes, out, [](uint8_t *o, int16_t v) { store(o, v); });
        break;
      case AV_SAMPLE_FMT_S32:
      case AV_SAMPLE_FMT_S32P:
        if (is24Bit) {
          interleave<int32_t>(frame_, frameOffset_, count, channels, bytes, out, [](uint8_t *o, int32_t v) {
            o[0] = static_cast<uint8_t>(v >> 8);
            o[1] = static_cast<uint8_t>(v >> 16);
            o[2] = static_cast<uint8_t>(v >> 24);
          });
        } else if (frame_->format == AV_SAMPLE_FMT_S32) {
          copy(count, out);
        } else {
          interleave<int32_t>(frame_, frameOffset_, count, channels, bytes, out, [](uint8_t *o, int32_t v) { store(o, v); });
        }
        break;
      case AV_SAMPLE_FMT_S64:
      case AV_SAMPLE_FMT_S64P:
        interleave<int64_t>(frame_, frameOffset_, count, channels, bytes, out, [](uint8_t *o, int64_t v) {
          store(o, static_cast<int32_t>(v >> 32));
        });
        break;
      case AV_SAMPLE_FMT_FLTP:
        interleave<float>(frame_, frameOffset_, count, channels, bytes, out, [](uint8_t *o, float v) { store(o, v); });
        break;
      case AV_SAMPLE_FMT_DBL:
      case AV_SAMPLE_FMT_DBLP:
        interleave<double>(frame_, frameOffset_, count, channels, bytes, out, [](uint8_t *o, double v) { store(o, static_cast<float>(v)); });
        break;
      default:
        break;
    }
  }

  void copy(int count, uint8_t *out) const {
    const size_t frameBytes = static_cast<size_t>(pcm_.channels) * pcm_.bytesPerSample();
    std::memcpy(out, frame_->extended_data[0] + frameOffset_ * frameBytes, count * frameBytes);
  }

  JNIEnv *env_ = nullptr;
  jobject thiz_ = nullptr;
  jbyteArray input_ = nullptr;
  jmethodID readInputMethod_ = nullptr;

  const int64_t length_;
  const bool isSeekable_;
  int64_t inputPosition_ = 0;

  AVIOContext *io_ = nullptr;
  AVFormatContext *format_ = nullptr;
  AVCodecContext *codec_ = nullptr;
  AVFrame *frame_ = nullptr;
  AVPacket *packet_ = nullptr;
  int streamIndex_ = -1;
  AVRational timeBase_ = {1, 1};
  int64_t startTime_ = 0;

  PcmFormat pcm_;
  PcmFormat pendingPcm_;
  bool isFormatPending_ = false;
  bool isDraining_ = false;
  bool hasFrame_ = false;
  int frameOffset_ = 0;
  int64_t anchorUs_ = 0;
  int64_t samplesSinceAnchor_ = 0;
};

Decoder *fromHandle(jlong handle) { return reinterpret_cast<Decoder *>(handle); }

}  // namespace

extern "C" {

JNIEXPORT jlong JNICALL Java_com_ryanheise_just_1audio_FfmpegDecoder_nativeOpen(JNIEnv *env, jobject thiz, jstring fileName, jlong length,
                                                                                jboolean isSeekable, jbyteArray input) {
  if (!ffmpeg().isLoaded) return 0;
  auto *decoder = new Decoder(env, thiz, length, isSeekable == JNI_TRUE);
  const char *name = env->GetStringUTFChars(fileName, nullptr);
  bool isOpen;
  {
    const Decoder::Call call(decoder, env, thiz, input);
    isOpen = decoder->open(name);
  }
  env->ReleaseStringUTFChars(fileName, name);
  if (isOpen) return reinterpret_cast<jlong>(decoder);
  delete decoder;
  return 0;
}

JNIEXPORT void JNICALL Java_com_ryanheise_just_1audio_FfmpegDecoder_nativeGetFormat(JNIEnv *env, jobject, jlong handle, jlongArray out) {
  const Decoder *decoder = fromHandle(handle);
  const PcmFormat &pcm = decoder->pcm();
  const jlong values[] = {pcm.sampleRate, pcm.channels, pcm.encoding, decoder->durationUs(), decoder->bitrate()};
  env->SetLongArrayRegion(out, 0, 5, values);
}

JNIEXPORT jlong JNICALL Java_com_ryanheise_just_1audio_FfmpegDecoder_nativeGetPositionUs(JNIEnv *, jobject, jlong handle) {
  return fromHandle(handle)->positionUs();
}

JNIEXPORT jint JNICALL Java_com_ryanheise_just_1audio_FfmpegDecoder_nativeRead(JNIEnv *env, jobject thiz, jlong handle, jbyteArray input,
                                                                               jbyteArray out, jint capacity) {
  Decoder *decoder = fromHandle(handle);
  const Decoder::Call call(decoder, env, thiz, input);
  return decoder->read(out, capacity);
}

JNIEXPORT jint JNICALL Java_com_ryanheise_just_1audio_FfmpegDecoder_nativeSeek(JNIEnv *env, jobject thiz, jlong handle, jbyteArray input,
                                                                               jlong timeUs) {
  Decoder *decoder = fromHandle(handle);
  const Decoder::Call call(decoder, env, thiz, input);
  return decoder->seek(timeUs);
}

JNIEXPORT jboolean JNICALL Java_com_ryanheise_just_1audio_FfmpegDecoder_nativeSkipTo(JNIEnv *env, jobject thiz, jlong handle, jbyteArray input,
                                                                                     jlong timeUs) {
  Decoder *decoder = fromHandle(handle);
  const Decoder::Call call(decoder, env, thiz, input);
  return decoder->skipTo(timeUs) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL Java_com_ryanheise_just_1audio_FfmpegDecoder_nativeRelease(JNIEnv *, jobject, jlong handle) {
  delete fromHandle(handle);
}

}  // extern "C"
