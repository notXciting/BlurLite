package com.blurify.lite.media;

import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Minimal audio plumbing for video export: decode an audio track to PCM16 WAV
 * and re-encode a PCM16 WAV to AAC. Used only as a fallback when the source
 * audio codec cannot be remuxed into MP4 directly.
 */
public final class AudioTranscoder {
    private AudioTranscoder() {}

    static final class WavReader implements AutoCloseable {
        final RandomAccessFile raf;
        final int channels, sampleRate;
        final long frames;

        WavReader(File f) throws IOException {
            raf = new RandomAccessFile(f, "r");
            byte[] head = new byte[44];
            raf.readFully(head);
            if (!(head[0] == 'R' && head[1] == 'I' && head[2] == 'F' && head[3] == 'F')) {
                throw new IOException("not a WAV file");
            }
            channels = u16(head, 22);
            sampleRate = u32(head, 24);
            int bits = u16(head, 34);
            if (bits != 16) throw new IOException("expected PCM16 wav, got " + bits + "-bit");
            long dataBytes = u32(head, 40);
            frames = dataBytes / (2L * Math.max(1, channels));
        }

        private static int u16(byte[] b, int off) {
            return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8);
        }

        private static int u32(byte[] b, int off) {
            return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8)
                    | ((b[off + 2] & 0xFF) << 16) | ((b[off + 3] & 0xFF) << 24);
        }

        /** Read [startFrame, startFrame+count) deinterleaved per channel. */
        short[][] readRange(long startFrame, int count) throws IOException {
            int ch = Math.max(1, channels);
            short[][] out = new short[ch][count];
            if (count <= 0) return out;
            int blockFrames = 8192;
            byte[] buf = new byte[blockFrames * ch * 2];
            long pos = startFrame;
            int done = 0;
            while (done < count) {
                int want = Math.min(blockFrames, count - done);
                raf.seek(44 + (pos + done) * ch * 2L);
                raf.readFully(buf, 0, want * ch * 2);
                for (int i = 0; i < want; i++) {
                    for (int c = 0; c < ch; c++) {
                        int off = (i * ch + c) * 2;
                        out[c][done + i] = (short) ((buf[off] & 0xFF) | (buf[off + 1] << 8));
                    }
                }
                done += want;
            }
            return out;
        }

        @Override public void close() throws IOException { raf.close(); }
    }

    static void writeWavHeader(OutputStream out, int channels, int sampleRate, long frames)
            throws IOException {
        long dataBytes = frames * channels * 2L;
        byte[] h = new byte[44];
        putStr(h, 0, "RIFF");
        putU32(h, 4, 36 + dataBytes);
        putStr(h, 8, "WAVE");
        putStr(h, 12, "fmt ");
        putU32(h, 16, 16);
        putU16(h, 20, 1);
        putU16(h, 22, channels);
        putU32(h, 24, sampleRate);
        putU32(h, 28, (long) sampleRate * channels * 2);
        putU16(h, 32, channels * 2);
        putU16(h, 34, 16);
        putStr(h, 36, "data");
        putU32(h, 40, dataBytes);
        out.write(h);
    }

    private static void putStr(byte[] b, int off, String s) {
        for (int i = 0; i < s.length(); i++) b[off + i] = (byte) s.charAt(i);
    }

    private static void putU16(byte[] b, int off, int v) {
        b[off] = (byte) v; b[off + 1] = (byte) (v >> 8);
    }

    private static void putU32(byte[] b, int off, long v) {
        b[off] = (byte) v; b[off + 1] = (byte) (v >> 8);
        b[off + 2] = (byte) (v >> 16); b[off + 3] = (byte) (v >> 24);
    }

    private static int clampShort(double v) {
        if (v > 32767) return 32767;
        if (v < -32768) return -32768;
        return (int) Math.round(v);
    }

    // ---------------- decode video audio track -> WAV ----------------

    /** @return false if the file has no audio track or no decodable PCM. */
    public static boolean decodeAudioToWav(File video, File wavOut) throws Exception {
        MediaExtractor extractor = new MediaExtractor();
        MediaCodec decoder = null;
        File rawPcm = new File(wavOut.getAbsolutePath() + ".raw");
        try {
            extractor.setDataSource(video.getAbsolutePath());
            int trackIndex = -1;
            MediaFormat format = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat f = extractor.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    trackIndex = i;
                    format = f;
                    break;
                }
            }
            if (trackIndex < 0) return false;
            extractor.selectTrack(trackIndex);
            int sampleRate = format.containsKey(MediaFormat.KEY_SAMPLE_RATE)
                    ? format.getInteger(MediaFormat.KEY_SAMPLE_RATE) : 44100;
            int channels = format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)
                    ? format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : 2;
            String mime = format.getString(MediaFormat.KEY_MIME);
            decoder = MediaCodec.createDecoderByType(mime);
            decoder.configure(format, null, null, 0);
            decoder.start();

            OutputStream rawOut = new BufferedOutputStream(new FileOutputStream(rawPcm), 64 * 1024);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean inputDone = false, outputDone = false;
            int pcmEncoding = AudioFormat.ENCODING_PCM_16BIT;
            long totalBytesWritten = 0;
            try {
                while (!outputDone) {
                    if (!inputDone) {
                        int inIdx = decoder.dequeueInputBuffer(10000);
                        if (inIdx >= 0) {
                            ByteBuffer inBuf = decoder.getInputBuffer(inIdx);
                            inBuf.clear(); // capacity-sized room for readSampleData
                            int size = extractor.readSampleData(inBuf, 0);
                            if (size < 0) {
                                decoder.queueInputBuffer(inIdx, 0, 0, 0,
                                        MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                                inputDone = true;
                            } else {
                                decoder.queueInputBuffer(inIdx, 0, size,
                                        extractor.getSampleTime(), 0);
                                extractor.advance();
                            }
                        }
                    }
                    int outIdx = decoder.dequeueOutputBuffer(info, 10000);
                    if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        MediaFormat of = decoder.getOutputFormat();
                        if (of.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            sampleRate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                        }
                        if (of.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            channels = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                        }
                        if (of.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                            pcmEncoding = of.getInteger(MediaFormat.KEY_PCM_ENCODING);
                        }
                    } else if (outIdx >= 0) {
                        boolean config =
                                (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                        if (info.size > 0 && !config) {
                            ByteBuffer outBuf = decoder.getOutputBuffer(outIdx);
                            if (outBuf != null) {
                                // Codec output buffers are commonly direct and
                                // have no backing array, so array() throws.
                                // Slice the valid region and copy it out.
                                ByteBuffer data = outBuf.duplicate();
                                data.position(info.offset);
                                data.limit(info.offset + info.size);
                                data.order(ByteOrder.LITTLE_ENDIAN);
                                totalBytesWritten += writePcm16(rawOut, data, pcmEncoding);
                            }
                        }
                        decoder.releaseOutputBuffer(outIdx, false);
                        if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true;
                    }
                }
            } finally {
                try { rawOut.flush(); } catch (Exception ignored) {}
                try { rawOut.close(); } catch (Exception ignored) {}
            }
            if (totalBytesWritten <= 0) return false;
            long frames = totalBytesWritten / (2L * Math.max(1, channels));
            try (FileInputStream rawIn = new FileInputStream(rawPcm);
                 OutputStream out = new BufferedOutputStream(new FileOutputStream(wavOut), 64 * 1024)) {
                writeWavHeader(out, channels, sampleRate, frames);
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = rawIn.read(buf)) > 0) out.write(buf, 0, n);
                out.flush();
            }
            return true;
        } finally {
            if (decoder != null) {
                try { decoder.stop(); } catch (Exception ignored) {}
                try { decoder.release(); } catch (Exception ignored) {}
            }
            extractor.release();
            //noinspection ResultOfMethodCallIgnored
            rawPcm.delete();
        }
    }

    /** Append decoded PCM to {@code out} as little-endian PCM16, converting
     *  whatever encoding the audio decoder produced. Returns bytes written. */
    private static int writePcm16(OutputStream out, ByteBuffer data, int encoding)
            throws IOException {
        switch (encoding) {
            case AudioFormat.ENCODING_PCM_FLOAT: {
                int n = data.remaining() / 4;
                byte[] pcm = new byte[n * 2];
                for (int i = 0; i < n; i++) {
                    int s = clampShort(data.getFloat() * 32767.0);
                    pcm[i * 2] = (byte) s;
                    pcm[i * 2 + 1] = (byte) (s >> 8);
                }
                out.write(pcm, 0, pcm.length);
                return pcm.length;
            }
            case AudioFormat.ENCODING_PCM_8BIT: {
                int n = data.remaining();
                byte[] pcm = new byte[n * 2];
                for (int i = 0; i < n; i++) {
                    int s = ((data.get() & 0xFF) - 128) << 8;
                    pcm[i * 2] = (byte) s;
                    pcm[i * 2 + 1] = (byte) (s >> 8);
                }
                out.write(pcm, 0, pcm.length);
                return pcm.length;
            }
            case AudioFormat.ENCODING_PCM_24BIT_PACKED: {
                int n = data.remaining() / 3;
                byte[] pcm = new byte[n * 2];
                for (int i = 0; i < n; i++) {
                    int b0 = data.get() & 0xFF;
                    int b1 = data.get() & 0xFF;
                    int b2 = data.get(); // sign-extends the 24-bit sample
                    int s = ((b2 << 16) | (b1 << 8) | b0) >> 8;
                    pcm[i * 2] = (byte) s;
                    pcm[i * 2 + 1] = (byte) (s >> 8);
                }
                out.write(pcm, 0, pcm.length);
                return pcm.length;
            }
            case AudioFormat.ENCODING_PCM_32BIT: {
                int n = data.remaining() / 4;
                byte[] pcm = new byte[n * 2];
                for (int i = 0; i < n; i++) {
                    int s = data.getInt() >> 16;
                    pcm[i * 2] = (byte) s;
                    pcm[i * 2 + 1] = (byte) (s >> 8);
                }
                out.write(pcm, 0, pcm.length);
                return pcm.length;
            }
            default: { // ENCODING_PCM_16BIT
                int n = data.remaining();
                byte[] pcm = new byte[n];
                data.get(pcm);
                out.write(pcm, 0, n);
                return n;
            }
        }
    }

    /** Encode a WAV (PCM16) file to an AAC .m4a via a single-track muxer. */
    public static void encodeWavToFile(File wav, File outM4a,
                                       java.util.concurrent.atomic.AtomicBoolean cancelled)
            throws Exception {
        try (WavReader reader = new WavReader(wav)) {
            // MP4/AAC players handle mono/stereo; downmix anything wider so a
            // 5.1 source does not produce an audio track that plays silently.
            final int outCh = Math.min(2, Math.max(1, reader.channels));
            MediaFormat format = new MediaFormat();
            format.setString(MediaFormat.KEY_MIME, MediaFormat.MIMETYPE_AUDIO_AAC);
            format.setInteger(MediaFormat.KEY_SAMPLE_RATE, reader.sampleRate);
            format.setInteger(MediaFormat.KEY_CHANNEL_COUNT, outCh);
            format.setInteger(MediaFormat.KEY_BIT_RATE, 128000);
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE,
                    Math.max(4096, (reader.sampleRate / 10) * outCh * 2));
            format.setInteger(MediaFormat.KEY_AAC_PROFILE,
                    android.media.MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            MediaCodec encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
            android.media.MediaMuxer muxer = null;
            try {
                encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                encoder.start();
                MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
                boolean muxerStarted = false;
                int trackIndex = -1;
                boolean inputDone = false, outputDone = false;
                long nextFrame = 0;
                int chunkPerCall = Math.max(1024, reader.sampleRate / 10);
                while (!outputDone) {
                    if (cancelled != null && cancelled.get()) {
                        throw new IOException("cancelled");
                    }
                    if (!inputDone) {
                        int inIdx = encoder.dequeueInputBuffer(10000);
                        if (inIdx >= 0) {
                            ByteBuffer inBuf = encoder.getInputBuffer(inIdx);
                            if (nextFrame >= reader.frames) {
                                encoder.queueInputBuffer(inIdx, 0, 0, 0,
                                        MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                                inputDone = true;
                            } else {
                                // Never queue more PCM than the encoder's input
                                // buffer can hold; truncating but advancing by
                                // the full chunk used to drop/skew audio.
                                int maxFrames = Math.max(1, inBuf.capacity() / (outCh * 2));
                                int want = (int) Math.min(chunkPerCall, reader.frames - nextFrame);
                                want = Math.min(want, maxFrames);
                                short[][] seg = reader.readRange(nextFrame, want);
                                ByteBuffer pcm = ByteBuffer.allocate(want * outCh * 2)
                                        .order(ByteOrder.LITTLE_ENDIAN);
                                for (int i = 0; i < want; i++) {
                                    for (int c = 0; c < outCh; c++) pcm.putShort(seg[c][i]);
                                }
                                pcm.flip();
                                inBuf.clear();
                                inBuf.put(pcm);
                                long ptsUs = nextFrame * 1_000_000L / reader.sampleRate;
                                encoder.queueInputBuffer(inIdx, 0, want * outCh * 2, ptsUs, 0);
                                nextFrame += want;
                            }
                        }
                    }
                    int outIdx = encoder.dequeueOutputBuffer(info, 10000);
                    if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        if (!muxerStarted) {
                            muxer = new android.media.MediaMuxer(outM4a.getAbsolutePath(),
                                    android.media.MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
                            trackIndex = muxer.addTrack(encoder.getOutputFormat());
                            muxer.start();
                            muxerStarted = true;
                        }
                    } else if (outIdx >= 0) {
                        boolean config =
                                (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                        ByteBuffer outBuf = encoder.getOutputBuffer(outIdx);
                        if (info.size > 0 && !config && muxerStarted && outBuf != null) {
                            outBuf.position(info.offset);
                            outBuf.limit(info.offset + info.size);
                            muxer.writeSampleData(trackIndex, outBuf, info);
                        }
                        encoder.releaseOutputBuffer(outIdx, false);
                        if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true;
                        }
                    }
                }
                if (muxer != null && muxerStarted) {
                    try { muxer.stop(); } catch (Exception ignored) {}
                }
            } finally {
                if (muxer != null) {
                    try { muxer.release(); } catch (Exception ignored) {}
                }
                try { encoder.stop(); } catch (Exception ignored) {}
                try { encoder.release(); } catch (Exception ignored) {}
            }
        }
    }
}
