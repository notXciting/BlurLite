package com.blurify.lite.media;

import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;

import com.blurify.lite.core.Models;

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
 * Voice disguise for video audio (original: VoiceEffect Deep/High/Robot/
 * Custom(pitch cents, robotic) + YAMNet speech analysis + preview,
 * applied to the whole video on export).
 *
 * Our implementation: decode track to a 16-bit WAV, detect speech by energy
 * (the original classifies with YAMNet — perceptually similar result for
 * "is there speech, and where does it start"), pitch-shift with duration
 * preserved (OLA time-stretch + resample), robotic = smoothed square-wave
 * ring modulation, then re-encode on export. Processing is chunked with
 * context padding so a 10-minute track never sits in RAM at once.
 */
public final class VoiceProcessor {
    private VoiceProcessor() {}

    public static final class SpeechInfo {
        public boolean hasSpeech;
        public long speechStartMs;
        public long durationMs;
    }

    // ---------------- WAV PCM16 file access ----------------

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
            // Read in blocks to bound the byte[] when a range is huge.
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

    static void writeInterleaved(OutputStream out, short[][] chans, int start, int count)
            throws IOException {
        int ch = chans.length;
        byte[] buf = new byte[Math.min(count, 8192) * ch * 2];
        int done = 0;
        while (done < count) {
            int want = Math.min(buf.length / (ch * 2), count - done);
            for (int i = 0; i < want; i++) {
                for (int c = 0; c < ch; c++) {
                    int s = chans[c][start + done + i];
                    int off = (i * ch + c) * 2;
                    buf[off] = (byte) s;
                    buf[off + 1] = (byte) (s >> 8);
                }
            }
            out.write(buf, 0, want * ch * 2);
            done += want;
        }
    }

    // ---------------- speech analysis (energy VAD) ----------------

    public static SpeechInfo analyzeSpeech(File wav) throws IOException {
        SpeechInfo info = new SpeechInfo();
        try (WavReader reader = new WavReader(wav)) {
            int win = Math.max(1, reader.sampleRate / 10); // 100 ms
            long totalWins = reader.frames / win;
            info.durationMs = reader.sampleRate > 0
                    ? reader.frames * 1000L / reader.sampleRate : 0;
            double peak = 0;
            double[] rms = new double[(int) Math.min(totalWins, 1_000_000)];
            int n = rms.length;
            for (int i = 0; i < n; i++) {
                short[][] seg = reader.readRange(i * (long) win, win);
                double sum = 0;
                int cnt = 0;
                for (short[] ch : seg) {
                    for (short s : ch) { sum += (double) s * s; cnt++; }
                }
                rms[i] = cnt > 0 ? Math.sqrt(sum / cnt) : 0;
                if (rms[i] > peak) peak = rms[i];
            }
            if (peak < 1) return info;
            double thr = Math.max(350.0, peak * 0.18);
            int speechWins = 0;
            long first = -1;
            for (int i = 0; i < n; i++) {
                if (rms[i] > thr) {
                    speechWins++;
                    if (first < 0) first = i;
                }
            }
            info.hasSpeech = speechWins >= 3 && peak > 500;
            info.speechStartMs = first >= 0 ? first * 100L : 0;
            return info;
        }
    }

    // ---------------- pitch / robotic processing ----------------

    static float ratioFor(Models.VoiceEffect fx, float cents, boolean robotic) {
        switch (fx) {
            case DEEP: return (float) Math.pow(2.0, -400.0 / 1200.0);
            case HIGH: return (float) Math.pow(2.0, 400.0 / 1200.0);
            case ROBOT: return (float) Math.pow(2.0, -300.0 / 1200.0);
            case CUSTOM: return (float) Math.pow(2.0, cents / 1200.0);
            default: return 1f;
        }
    }

    static boolean roboticFor(Models.VoiceEffect fx, boolean robotic) {
        return fx == Models.VoiceEffect.ROBOT || (fx == Models.VoiceEffect.CUSTOM && robotic);
    }

    static short[][] processChunk(short[][] chans, int sampleRate,
                                  Models.VoiceEffect fx, float cents, boolean robotic) {
        if (fx == Models.VoiceEffect.NONE || chans == null || chans.length == 0) return chans;
        float ratio = ratioFor(fx, cents, robotic);
        short[][] out = chans;
        if (Math.abs(ratio - 1f) > 0.001f) {
            out = timeStretch(out, ratio);
            out = resample(out, ratio);
        }
        if (roboticFor(fx, robotic)) {
            ringModulate(out, sampleRate);
        }
        return out;
    }

    static short[][] timeStretch(short[][] chans, float factor) {
        short[][] out = new short[chans.length][];
        for (int c = 0; c < chans.length; c++) {
            out[c] = stretchChannel(chans[c], factor);
        }
        return out;
    }

    /** Overlap-add time stretch: longer output for factor>1, same pitch. */
    static short[] stretchChannel(short[] in, float factor) {
        int win = 1024;
        int hopS = 256;
        float hopA = hopS * factor;
        int inLen = in.length;
        int outLen = Math.max(1, Math.round(inLen * factor));
        double[] acc = new double[outLen + win];
        double[] env = new double[outLen + win];
        double[] window = new double[win];
        for (int i = 0; i < win; i++) {
            window[i] = 0.5 - 0.5 * Math.cos(2 * Math.PI * i / (win - 1));
        }
        int frames = (int) Math.ceil(inLen / hopA) + 2;
        for (int f = 0; f < frames; f++) {
            int inPos = Math.round(f * hopA);
            int outPos = f * hopS;
            if (inPos >= inLen) break;
            for (int i = 0; i < win; i++) {
                int ii = inPos + i;
                int oo = outPos + i;
                if (ii >= inLen || oo >= acc.length) break;
                double w = window[i];
                acc[oo] += in[ii] * w;
                env[oo] += w;
            }
        }
        short[] out = new short[outLen];
        for (int i = 0; i < outLen; i++) {
            double v = env[i] > 1e-6 ? acc[i] / env[i] : 0;
            out[i] = (short) clampShort(v);
        }
        return out;
    }

    static short[][] resample(short[][] chans, float ratio) {
        short[][] out = new short[chans.length][];
        for (int c = 0; c < chans.length; c++) {
            out[c] = resampleChannel(chans[c], ratio);
        }
        return out;
    }

    /** Playback-rate change: output[i] = input[i*ratio] (pitch * ratio). */
    static short[] resampleChannel(short[] in, float ratio) {
        int outLen = Math.max(1, Math.round(in.length / ratio));
        short[] out = new short[outLen];
        for (int i = 0; i < outLen; i++) {
            float pos = i * ratio;
            int idx = (int) pos;
            float frac = pos - idx;
            int a = in[Math.min(idx, in.length - 1)];
            int b = in[Math.min(idx + 1, in.length - 1)];
            out[i] = (short) Math.round(a + (b - a) * frac);
        }
        return out;
    }

    static void ringModulate(short[][] chans, int sampleRate) {
        double carrierHz = 55.0;
        int len = chans[0].length;
        for (int c = 0; c < chans.length; c++) {
            short[] s = chans[c];
            for (int i = 0; i < len; i++) {
                double t = i / (double) sampleRate;
                double sq = Math.tanh(6.0 * Math.sin(2 * Math.PI * carrierHz * t));
                double v = s[i] * (0.30 + 0.70 * sq);
                s[i] = (short) clampShort(v);
            }
        }
    }

    private static int clampShort(double v) {
        if (v > 32767) return 32767;
        if (v < -32768) return -32768;
        return (int) Math.round(v);
    }

    // ---------------- whole-file processing (chunked) ----------------

    public static void processFile(File inWav, File outWav, Models.VoiceEffect fx,
                                   float cents, boolean robotic) throws IOException {
        if (fx == Models.VoiceEffect.NONE) {
            // Byte copy.
            try (FileInputStream in = new FileInputStream(inWav);
                 FileOutputStream out = new FileOutputStream(outWav)) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
            return;
        }
        try (WavReader reader = new WavReader(inWav);
             OutputStream out = new BufferedOutputStream(new FileOutputStream(outWav), 64 * 1024)) {
            writeWavHeader(out, reader.channels, reader.sampleRate, reader.frames);
            int chunkFrames = Math.max(4096, reader.sampleRate * 4);
            int pad = reader.sampleRate / 2;
            int fade = Math.min(reader.sampleRate / 20, chunkFrames / 4);
            short[][] pending = null;
            for (long start = 0; start < reader.frames; start += chunkFrames) {
                int len = (int) Math.min(chunkFrames, reader.frames - start);
                long ctxStart = Math.max(0, start - pad);
                int ctxEnd = (int) Math.min(reader.frames, start + len + pad);
                int ctxLen = (int) (ctxEnd - ctxStart);
                short[][] ctx = reader.readRange(ctxStart, ctxLen);
                short[][] processed = processChunk(ctx, reader.sampleRate, fx, cents, robotic);
                int trimHead = (int) (start - ctxStart);
                // Processed length may differ by a sample or two after stretch;
                // anchor on trimHead and take len frames (pad/clamp as needed).
                short[][] cur = sliceFrames(processed, trimHead, len);
                if (pending == null) {
                    pending = cur;
                } else {
                    // Write pending minus its tail fade, then the crossfade.
                    int plen = pending[0].length;
                    int clen = cur[0].length;
                    int f = Math.min(fade, Math.min(plen, clen));
                    if (f > 0) {
                        writeInterleaved(out, pending, 0, plen - f);
                        short[][] blend = sliceFrames(pending, plen - f, f);
                        short[][] head = sliceFrames(cur, 0, f);
                        for (int c = 0; c < blend.length; c++) {
                            for (int i = 0; i < f; i++) {
                                double a = (i + 1.0) / (f + 1.0);
                                blend[c][i] = (short) Math.round(
                                        blend[c][i] * (1 - a) + head[c][i] * a);
                            }
                        }
                        writeInterleaved(out, blend, 0, f);
                        pending = sliceFrames(cur, f, clen - f);
                    } else {
                        writeInterleaved(out, pending, 0, plen);
                        pending = cur;
                    }
                }
            }
            if (pending != null) writeInterleaved(out, pending, 0, pending[0].length);
            out.flush();
        }
    }

    static short[][] sliceFrames(short[][] chans, int start, int len) {
        short[][] out = new short[chans.length][Math.max(0, len)];
        for (int c = 0; c < chans.length; c++) {
            for (int i = 0; i < len; i++) {
                int idx = start + i;
                out[c][i] = idx >= 0 && idx < chans[c].length ? chans[c][idx] : 0;
            }
        }
        return out;
    }

    /** Processed preview snippet around the first speech (original:
     *  VoicePreview plays the disguised voice before export). */
    public static File makePreview(File inWav, File outWav, Models.Project p) throws IOException {
        SpeechInfo info = analyzeSpeech(inWav);
        if (!info.hasSpeech) return null;
        try (WavReader reader = new WavReader(inWav);
             OutputStream out = new BufferedOutputStream(new FileOutputStream(outWav), 32 * 1024)) {
            long startFrame = Math.max(0, (info.speechStartMs - 200) * reader.sampleRate / 1000L);
            int want = reader.sampleRate * 6;
            int len = (int) Math.min(want, Math.max(0, reader.frames - startFrame));
            if (len <= 0) return null;
            short[][] seg = reader.readRange(startFrame, len);
            short[][] processed = processChunk(seg, reader.sampleRate,
                    p.voiceEffect, p.voicePitchCents, p.voiceRobotic);
            writeWavHeader(out, reader.channels, reader.sampleRate, processed[0].length);
            writeInterleaved(out, processed, 0, processed[0].length);
            out.flush();
        }
        return outWav;
    }

    // ---------------- decode video audio track -> WAV ----------------

    /** @return false if the file has no audio track. */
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
            boolean isFloat = false;
            long totalBytesWritten = 0;
            while (!outputDone) {
                if (!inputDone) {
                    int inIdx = decoder.dequeueInputBuffer(10000);
                    if (inIdx >= 0) {
                        ByteBuffer inBuf = decoder.getInputBuffer(inIdx);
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
                    sampleRate = of.containsKey(MediaFormat.KEY_SAMPLE_RATE)
                            ? of.getInteger(MediaFormat.KEY_SAMPLE_RATE) : sampleRate;
                    channels = of.containsKey(MediaFormat.KEY_CHANNEL_COUNT)
                            ? of.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : channels;
                    int enc = of.containsKey(MediaFormat.KEY_PCM_ENCODING)
                            ? of.getInteger(MediaFormat.KEY_PCM_ENCODING) : AudioFormat.ENCODING_PCM_16BIT;
                    isFloat = enc == AudioFormat.ENCODING_PCM_FLOAT;
                } else if (outIdx >= 0) {
                    ByteBuffer outBuf = decoder.getOutputBuffer(outIdx);
                    if (info.size > 0) {
                        outBuf.position(info.offset);
                        outBuf.limit(info.offset + info.size);
                        if (isFloat) {
                            ByteBuffer dup = outBuf.duplicate().order(ByteOrder.nativeOrder());
                            int shorts = info.size / 4;
                            ByteBuffer pcm = ByteBuffer.allocate(shorts * 2);
                            for (int i = 0; i < shorts; i++) {
                                float v = dup.getFloat(i * 4);
                                int s = clampShort(v * 32767.0);
                                pcm.putShort((short) s);
                            }
                            pcm.flip();
                            rawOut.write(pcm.array(), 0, pcm.remaining());
                            totalBytesWritten += pcm.remaining();
                        } else {
                            rawOut.write(outBuf.array(), outBuf.arrayOffset() + info.offset, info.size);
                            totalBytesWritten += info.size;
                        }
                    }
                    decoder.releaseOutputBuffer(outIdx, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true;
                }
            }
            rawOut.flush();
            rawOut.close();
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

    /** Encode a WAV (PCM16) file to an AAC .m4a via a single-track muxer.
     *  The video exporter merges this with the video track afterwards in
     *  timestamp order (MediaMuxer requires monotonic writes across tracks). */
    public static void encodeWavToFile(File wav, File outM4a,
                                       java.util.concurrent.atomic.AtomicBoolean cancelled)
            throws Exception {
        try (WavReader reader = new WavReader(wav)) {
            MediaFormat format = new MediaFormat();
            format.setString(MediaFormat.KEY_MIME, MediaFormat.MIMETYPE_AUDIO_AAC);
            format.setInteger(MediaFormat.KEY_SAMPLE_RATE, reader.sampleRate);
            format.setInteger(MediaFormat.KEY_CHANNEL_COUNT, reader.channels);
            format.setInteger(MediaFormat.KEY_BIT_RATE, 128000);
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
                                int want = (int) Math.min(chunkPerCall, reader.frames - nextFrame);
                                short[][] seg = reader.readRange(nextFrame, want);
                                ByteBuffer pcm = ByteBuffer.allocate(want * reader.channels * 2)
                                        .order(ByteOrder.LITTLE_ENDIAN);
                                for (int i = 0; i < want; i++) {
                                    for (int c = 0; c < reader.channels; c++) {
                                        pcm.putShort(seg[c][i]);
                                    }
                                }
                                pcm.flip();
                                int cap = Math.min(pcm.remaining(), inBuf.capacity());
                                byte[] tmp = new byte[cap];
                                pcm.get(tmp);
                                inBuf.clear();
                                inBuf.put(tmp);
                                long ptsUs = nextFrame * 1_000_000L / reader.sampleRate;
                                encoder.queueInputBuffer(inIdx, 0, cap, ptsUs, 0);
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
                        ByteBuffer outBuf = encoder.getOutputBuffer(outIdx);
                        if (info.size > 0 && muxerStarted) {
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
