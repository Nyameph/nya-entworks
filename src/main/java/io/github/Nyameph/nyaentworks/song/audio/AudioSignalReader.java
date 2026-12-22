package io.github.Nyameph.nyaentworks.song.audio;

import org.bytedeco.ffmpeg.global.avutil;
import org.bytedeco.javacv.FFmpegFrameGrabber;
import org.bytedeco.javacv.Frame;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.nio.ShortBuffer;
import java.nio.file.Path;

/**
 * 用随应用分发的 FFmpeg 原生库解码音频或视频容器里的第一条音轨。
 *
 * <p>统一转成 11025Hz 单声道浮点 PCM。这个采样率足以覆盖人声与常见伴奏，
 * 同时把一首 3 分钟歌曲的原始 PCM 控制在约 8MB。
 */
@Component
public class AudioSignalReader {

    public static final int SAMPLE_RATE = 11025;
    private static final int DEFAULT_MAX_SECONDS = 150;

    public float[] readMono(Path file) throws IOException {
        return readMono(file, DEFAULT_MAX_SECONDS);
    }

    /**
     * @param maxSeconds 最多解码的秒数。原曲索引保留 150 秒以提高泛化，
     *                   成品查询只需前 60 秒就足以形成稳定票仓。
     */
    public float[] readMono(Path file, int maxSeconds) throws IOException {
        return readMono(file, 0, maxSeconds);
    }

    /**
     * 从指定秒数开始解码最多 {@code maxSeconds} 秒。只给视频向后找候选的路径使用；
     * 仍然从头解码后跳样，避免 ffmpeg seek 落在最近关键帧导致指纹时间偏移不可信。
     */
    public float[] readMono(Path file, int startSeconds, int maxSeconds) throws IOException {
        if (file == null) {
            throw new IllegalArgumentException("媒体路径不能为空");
        }
        if (startSeconds < 0) {
            throw new IllegalArgumentException("解码起点不能小于 0");
        }
        if (maxSeconds <= 0) {
            throw new IllegalArgumentException("解码秒数必须大于 0");
        }
        avutil.av_log_set_level(avutil.AV_LOG_QUIET);
        int maxSamples = Math.multiplyExact(SAMPLE_RATE, maxSeconds);
        long skipSamples = (long) SAMPLE_RATE * startSeconds;
        float[] result = new float[0];
        FloatBuilder samples = new FloatBuilder(Math.min(maxSamples, SAMPLE_RATE * 30));

        try (FFmpegFrameGrabber grabber = new FFmpegFrameGrabber(file.toFile())) {
            grabber.setOption("vn", "");
            grabber.setOption("sn", "");
            grabber.setAudioChannels(1);
            grabber.setSampleRate(SAMPLE_RATE);
            grabber.setSampleFormat(avutil.AV_SAMPLE_FMT_FLT);
            grabber.start();
            Frame frame;
            while (samples.size() < maxSamples
                    && (frame = grabber.grabSamples()) != null) {
                if (frame.samples == null || frame.samples.length == 0
                        || frame.samples[0] == null) {
                    continue;
                }
                skipSamples = append(frame.samples[0], samples, maxSamples, skipSamples);
            }
            result = samples.toArray();
        } catch (Exception e) {
            throw new IOException("解码音频失败：" + file + "（" + rootMessage(e) + "）", e);
        }
        if (result.length == 0 && startSeconds == 0) {
            throw new IOException("这个文件没有可读取的音轨：" + file);
        }
        return result;
    }

    private static long append(
            Buffer buffer,
            FloatBuilder out,
            int limit,
            long skipSamples
    ) {
        if (buffer instanceof FloatBuffer floats) {
            FloatBuffer copy = floats.duplicate();
            int skip = (int) Math.min(skipSamples, copy.remaining());
            copy.position(copy.position() + skip);
            skipSamples -= skip;
            while (copy.hasRemaining() && out.size() < limit) {
                out.add(copy.get());
            }
            return skipSamples;
        }
        if (buffer instanceof ShortBuffer shorts) {
            ShortBuffer copy = shorts.duplicate();
            int skip = (int) Math.min(skipSamples, copy.remaining());
            copy.position(copy.position() + skip);
            skipSamples -= skip;
            while (copy.hasRemaining() && out.size() < limit) {
                out.add(copy.get() / 32768.0f);
            }
            return skipSamples;
        }
        if (buffer instanceof ByteBuffer bytes) {
            ByteBuffer copy = bytes.duplicate();
            int skip = (int) Math.min(skipSamples, copy.remaining() / Short.BYTES);
            copy.position(copy.position() + skip * Short.BYTES);
            skipSamples -= skip;
            while (copy.remaining() >= Short.BYTES && out.size() < limit) {
                out.add(copy.getShort() / 32768.0f);
            }
        }
        return skipSamples;
    }

    private static String rootMessage(Throwable error) {
        Throwable cursor = error;
        while (cursor.getCause() != null) {
            cursor = cursor.getCause();
        }
        String message = cursor.getMessage();
        return message == null || message.isBlank()
                ? cursor.getClass().getSimpleName() : message;
    }

    /** 避免把几十万个 Float 装箱。 */
    private static final class FloatBuilder {
        private float[] values;
        private int size;

        private FloatBuilder(int capacity) {
            values = new float[Math.max(1, capacity)];
        }

        private void add(float value) {
            if (size == values.length) {
                values = java.util.Arrays.copyOf(values, values.length * 2);
            }
            values[size++] = value;
        }

        private int size() {
            return size;
        }

        private float[] toArray() {
            return java.util.Arrays.copyOf(values, size);
        }
    }
}
