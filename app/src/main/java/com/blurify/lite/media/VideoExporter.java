package com.blurify.lite.media;

import android.graphics.Bitmap;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;

import com.blurify.lite.core.Models;
import com.blurify.lite.render.Effects;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Full video export (original: NativeVideoRenderer in Kotlin via the
 * com.okilabs.blurize/native channel, OpenCV frames). Ours, framework-only:
 *   MediaExtractor -> MediaCodec decoder -> ImageReader frames ->
 *   per-frame Effects render -> MediaCodec AVC encoder -> MediaMuxer,
 * then a packet-merge mux with the (copied or voice-processed) audio track.
 * The direction of travel matches the traced app; the code is original.
 *
 * Deadlock care: whenever we wait for an encoder input buffer we drain
 * encoder output first (see queueEncoderBytes), otherwise a full encoder
 * queue deadlocks the export.
 */
public final class VideoExporter {
    private VideoExporter() {}

    public interface Progress {
        void onProgress(int percent, String label);
    }

    public static class Cancelled extends Exception {
        public Cancelled() { super("export cancelled"); }
    }

    private static final class EncState {
        MediaCodec codec;
        boolean semiPlanar = true;
        MediaMuxer muxer;
        int track = -1;
        boolean started = false;
        boolean done = false;
        final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
    }

    public static void export(File sourceVideo, Models.Project p, File outMp4,
                              Map<Integer, Bitmap> masks,
                              AtomicBoolean cancelled, Progress progress) throws Exception {
        File tmpDir = new File(sourceVideo.getParentFile(), "export_tmp");
        //noinspection ResultOfMethodCallIgnored
        tmpDir.mkdirs();
        File intermediate = new File(tmpDir, "video_only.mp4");
        File audioM4a = new File(tmpDir, "audio.m4a");
        File origWav = new File(tmpDir, "audio_orig.wav");
        boolean hasAudio = MediaUtil.hasAudioTrack(sourceVideo);
        try {
            checkCancelled(cancelled);
            transcodeVideoOnly(sourceVideo, intermediate, p, masks, cancelled, progress);
            checkCancelled(cancelled);

            if (!hasAudio) {
                copyFile(intermediate, outMp4);
                report(progress, 100, "Done");
                return;
            }

            // 1) Remux the source audio unchanged.
            if (mergeWithAudio(intermediate, sourceVideo, outMp4, cancelled, progress)) {
                return;
            }

            // 2) The source track may use a codec MP4 cannot hold directly
            // (Opus/Vorbis/AMR/...). Decode it and re-encode it as AAC so the
            // export still has sound.
            try {
                if (AudioTranscoder.decodeAudioToWav(sourceVideo, origWav)) {
                    report(progress, 90, "Re-encoding audio…");
                    AudioTranscoder.encodeWavToFile(origWav, audioM4a, cancelled);
                    if (MediaUtil.hasAudioSamples(audioM4a)
                            && mergeWithAudio(intermediate, audioM4a, outMp4,
                                              cancelled, progress)) {
                        return;
                    }
                }
            } catch (Cancelled c) {
                throw c;
            } catch (Throwable t) {
                android.util.Log.w("BlurLiteExport", "Audio re-encode failed", t);
            }

            // 3) Last resort: keep the rendered video even without sound.
            android.util.Log.w("BlurLiteExport",
                    "Audio could not be retained; saving the video without sound");
            deleteQuiet(outMp4);
            if (!hasVideoSamples(intermediate)) {
                throw new IOException("video encode produced no playable video");
            }
            copyFile(intermediate, outMp4);
            report(progress, 100, "Done");
        } finally {
            deleteQuiet(intermediate);
            deleteQuiet(audioM4a);
            deleteQuiet(origWav);
            //noinspection ResultOfMethodCallIgnored
            tmpDir.delete();
        }
    }

    /** Remux the rendered video with {@code audio}. Returns true only when the
     *  output actually contains audio samples, so the caller can try another
     *  audio source instead of silently producing a mute video. */
    private static boolean mergeWithAudio(File video, File audio, File out,
                                          AtomicBoolean cancelled, Progress progress)
            throws Cancelled {
        deleteQuiet(out);
        try {
            mergeTracks(video, audio, out, cancelled, progress);
            if (MediaUtil.hasAudioSamples(out)) {
                report(progress, 100, "Done");
                return true;
            }
            android.util.Log.w("BlurLiteExport", "Merged output has no audio samples");
        } catch (Cancelled c) {
            throw c;
        } catch (Throwable t) {
            android.util.Log.w("BlurLiteExport", "Audio merge failed", t);
        }
        deleteQuiet(out);
        return false;
    }

    private static void transcodeVideoOnly(File source, File outMp4, Models.Project p,
                                           Map<Integer, Bitmap> masks,
                                           AtomicBoolean cancelled, Progress progress)
            throws Exception {
        MediaUtil.VideoInfo info = MediaUtil.probeVideo(source);
        int codedW = info.width, codedH = info.height;
        if (codedW <= 0 || codedH <= 0) throw new IOException("bad video size");
        boolean swapped = info.rotationDeg == 90 || info.rotationDeg == 270;
        int dispW = swapped ? codedH : codedW;
        int dispH = swapped ? codedW : codedH;
        // Cap long edge for encode sanity/memory (documented divergence from
        // literal full-res; 1080p cap covers nearly all phone video).
        int outW = dispW, outH = dispH;
        int longest = Math.max(outW, outH);
        if (longest > 1920) {
            float s = 1920f / longest;
            outW = Math.max(2, (int) (outW * s));
            outH = Math.max(2, (int) (outH * s));
        }
        outW -= outW % 2;
        outH -= outH % 2;

        Map<Integer, Bitmap> scaledMasks = scaleMasks(masks, outW, outH);

        MediaExtractor extractor = new MediaExtractor();
        MediaCodec decoder = null;
        EncState enc = new EncState();
        try {
            extractor.setDataSource(source.getAbsolutePath());
            int trackIndex = -1;
            MediaFormat trackFormat = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat f = extractor.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) {
                    trackIndex = i;
                    trackFormat = f;
                    break;
                }
            }
            if (trackIndex < 0) throw new IOException("no video track");
            extractor.selectTrack(trackIndex);
            String mime = trackFormat.getString(MediaFormat.KEY_MIME);

            // Decode to byte buffers and read each frame through
            // getOutputImage(). The previous surface + ImageReader handoff
            // depended on buffer-size negotiation between the codec and the
            // reader, which could stall forever or abort natively on some
            // devices. This path is fully synchronous: one output buffer in,
            // one Bitmap out, then release.
            decoder = MediaCodec.createDecoderByType(mime);
            decoder.configure(trackFormat, null, null, 0);
            decoder.start();

            enc.codec = createEncoder(outW, outH, enc);
            enc.codec.start();
            enc.muxer = new MediaMuxer(outMp4.getAbsolutePath(),
                    MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);

            boolean inputDone = false, decoderDone = false;
            long lastPtsUs = -1;
            long durationMs = Math.max(1, info.durationMs);
            byte[] yuv = new byte[outW * outH * 3 / 2];
            int frameCount = 0;

            while (!enc.done) {
                checkCancelled(cancelled);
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
                MediaCodec.BufferInfo decInfo = new MediaCodec.BufferInfo();
                int outIdx = decoder.dequeueOutputBuffer(decInfo, 10000);
                if (outIdx >= 0) {
                    boolean eos = (decInfo.flags
                            & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    try {
                        if (!eos) {
                            // Byte-buffer output: the decoded frame is exposed
                            // as an Image on this same buffer, so convert it
                            // before releasing. No Surface/ImageReader handoff,
                            // which some devices abort natively.
                            Bitmap bmp = decoderFrameToBitmap(decoder, outIdx,
                                    info.rotationDeg, outW, outH);
                            if (bmp != null) {
                                long ptsMs = decInfo.presentationTimeUs / 1000L;
                                java.util.List<Effects.Region> regions =
                                        Effects.regionsFor(p, ptsMs, -1, scaledMasks);
                                Effects.apply(bmp, p, regions);
                                if (enc.semiPlanar) {
                                    YuvConvert.bitmapToNV12(bmp, yuv, outW, outH);
                                } else {
                                    YuvConvert.bitmapToYUV420Planar(bmp, yuv, outW, outH);
                                }
                                bmp.recycle();
                                long ptsUs = decInfo.presentationTimeUs;
                                if (ptsUs <= lastPtsUs) ptsUs = lastPtsUs + 1;
                                lastPtsUs = ptsUs;
                                queueEncoderBytes(enc, yuv, ptsUs, cancelled);
                                frameCount++;
                                int pct = 15 + (int) (70 * ptsMs / durationMs);
                                report(progress, Math.min(85, pct),
                                        "Exporting video… " + Math.min(100, ptsMs * 100 / durationMs) + "%");
                            }
                        }
                    } finally {
                        decoder.releaseOutputBuffer(outIdx, false);
                    }
                    if (eos) decoderDone = true;
                }
                drainEncoder(enc, 0);
                if (decoderDone) {
                    queueEncoderBytes(enc, null, 0, cancelled); // EOS
                    long deadline = System.currentTimeMillis() + 30_000L;
                    while (!enc.done) {
                        drainEncoder(enc, 10000);
                        checkCancelled(cancelled);
                        if (System.currentTimeMillis() > deadline) {
                            throw new IOException("device encoder stalled finishing the video");
                        }
                    }
                    break;
                }
            }
            if (frameCount == 0) {
                throw new IOException("decoder produced no frames");
            }
            if (enc.started) {
                try { enc.muxer.stop(); } catch (Exception ignored) {}
            }
        } finally {
            if (enc.muxer != null) {
                try { enc.muxer.release(); } catch (Exception ignored) {}
            }
            if (decoder != null) {
                try { decoder.stop(); } catch (Exception ignored) {}
                try { decoder.release(); } catch (Exception ignored) {}
            }
            if (enc.codec != null) {
                try { enc.codec.stop(); } catch (Exception ignored) {}
                try { enc.codec.release(); } catch (Exception ignored) {}
            }
            extractor.release();
            recycleMasks(scaledMasks, masks);
        }
    }

    /** Convert one decoder output buffer to an upright, mutable frame at the
     *  export size. Returns null when the frame could not be read (a stray
     *  buffer, a codec that ignores byte-buffer output, ...) so the caller can
     *  simply skip it and keep going. */
    private static Bitmap decoderFrameToBitmap(MediaCodec decoder, int outIdx,
                                               int rotationDeg, int outW, int outH) {
        Image image = null;
        try {
            image = decoder.getOutputImage(outIdx);
            if (image == null) return null;
            Bitmap bmp = YuvConvert.imageToBitmap(image);
            if (bmp == null) return null;
            if (rotationDeg != 0) {
                Bitmap rot = MediaUtil.rotate(bmp, rotationDeg);
                if (rot != bmp) { bmp.recycle(); bmp = rot; }
            }
            if (bmp.getWidth() != outW || bmp.getHeight() != outH) {
                Bitmap scaled = Bitmap.createScaledBitmap(bmp, outW, outH, true);
                if (scaled != bmp) { bmp.recycle(); bmp = scaled; }
            }
            return Effects.ensureMutable(bmp); // scaled frames may be immutable
        } catch (Throwable t) {
            android.util.Log.w("BlurLiteExport", "Skipping unreadable decoded frame", t);
            return null;
        } finally {
            if (image != null) {
                try { image.close(); } catch (Exception ignored) {}
            }
        }
    }

    /** Queue one frame (or EOS when data==null), draining encoder output
     *  while waiting for an input buffer so a full encoder cannot deadlock. */
    private static void queueEncoderBytes(EncState enc, byte[] data, long ptsUs,
                                          AtomicBoolean cancelled) throws Exception {
        while (true) {
            checkCancelled(cancelled);
            int inIdx = enc.codec.dequeueInputBuffer(0);
            if (inIdx >= 0) {
                ByteBuffer inBuf = enc.codec.getInputBuffer(inIdx);
                inBuf.clear();
                if (data == null) {
                    enc.codec.queueInputBuffer(inIdx, 0, 0, 0,
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                } else {
                    inBuf.put(data);
                    enc.codec.queueInputBuffer(inIdx, 0, data.length, ptsUs, 0);
                }
                return;
            }
            drainEncoder(enc, 10000);
            if (enc.done) return;
        }
    }

    /** Drain encoder outputs (non-blocking after the first wait). */
    private static void drainEncoder(EncState enc, long timeoutUs) {
        long timeout = timeoutUs;
        while (true) {
            int idx;
            try {
                idx = enc.codec.dequeueOutputBuffer(enc.info, timeout);
            } catch (Exception e) {
                break;
            }
            timeout = 0;
            if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                if (!enc.started) {
                    enc.track = enc.muxer.addTrack(enc.codec.getOutputFormat());
                    enc.muxer.start();
                    enc.started = true;
                }
            } else if (idx >= 0) {
                ByteBuffer outBuf = enc.codec.getOutputBuffer(idx);
                if (enc.info.size > 0 && enc.started) {
                    outBuf.position(enc.info.offset);
                    outBuf.limit(enc.info.offset + enc.info.size);
                    enc.muxer.writeSampleData(enc.track, outBuf, enc.info);
                }
                enc.codec.releaseOutputBuffer(idx, false);
                if ((enc.info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    enc.done = true;
                    break;
                }
            } else {
                break; // TRY_AGAIN_LATER
            }
        }
    }

    private static MediaCodec createEncoder(int w, int h, EncState enc) throws Exception {
        MediaCodec encoder = MediaCodec.createEncoderByType("video/avc");
        int bitrate = (int) Math.max(1_000_000,
                Math.min(16_000_000L, (long) w * h * 30L * 0.15));
        int chosen = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar;
        enc.semiPlanar = true;
        try {
            MediaCodecInfo.CodecCapabilities caps =
                    encoder.getCodecInfo().getCapabilitiesForType("video/avc");
            boolean semi = false, planar = false, flexible = false;
            for (int f : caps.colorFormats) {
                if (f == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar) semi = true;
                if (f == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar) planar = true;
                if (f == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible) flexible = true;
            }
            if (!semi) {
                if (planar) {
                    chosen = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar;
                    enc.semiPlanar = false;
                } else if (flexible) {
                    // Some encoders only advertise the flexible YUV format;
                    // feed it an I420 layout rather than an unsupported
                    // semi-planar constant that would make configure() throw.
                    chosen = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible;
                    enc.semiPlanar = false;
                }
            }
        } catch (Exception ignored) {
            // Fall back to semi-planar default below.
        }
        MediaFormat format = MediaFormat.createVideoFormat("video/avc", w, h);
        format.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, 30);
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, chosen);
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        return encoder;
    }

    private static void mergeTracks(File videoFile, File audioFile, File outMp4,
                                    AtomicBoolean cancelled, Progress progress) throws Exception {
        MediaExtractor videoEx = new MediaExtractor();
        MediaExtractor audioEx = new MediaExtractor();
        MediaMuxer muxer = null;
        try {
            videoEx.setDataSource(videoFile.getAbsolutePath());
            int vTrack = findTrack(videoEx, "video/");
            if (vTrack < 0) {
                throw new IOException("video encode produced no video track");
            }
            videoEx.selectTrack(vTrack);
            int aTrack = -1;
            if (audioFile != null && audioFile.exists()) {
                try {
                    audioEx.setDataSource(audioFile.getAbsolutePath());
                    aTrack = findTrack(audioEx, "audio/");
                } catch (Exception ignored) {
                    aTrack = -1; // keep the video even if the audio is unreadable
                }
            }
            muxer = new MediaMuxer(outMp4.getAbsolutePath(),
                    MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            int muxV = muxer.addTrack(videoEx.getTrackFormat(vTrack));
            int muxA = -1;
            if (aTrack >= 0) {
                audioEx.selectTrack(aTrack);
                muxA = muxer.addTrack(audioEx.getTrackFormat(aTrack));
            }
            muxer.start();
            ByteBuffer buf = ByteBuffer.allocate(4 * 1024 * 1024);
            boolean videoEos = false, audioEos = aTrack < 0;
            boolean baseReady = false;
            long baseUs = 0;
            long lastVideoUs = -1, lastAudioUs = -1;
            int videoSamples = 0, audioSamples = 0;
            while (true) {
                checkCancelled(cancelled);
                // AAC encoders introduce priming, so a freshly encoded audio
                // track can report a NEGATIVE first sample time. Only
                // readSampleData()<0 means end-of-stream; treating a negative
                // timestamp as EOS silently dropped the whole voice track.
                long vTime = videoEos ? Long.MAX_VALUE : videoEx.getSampleTime();
                long aTime = audioEos ? Long.MAX_VALUE : audioEx.getSampleTime();
                if (vTime == Long.MAX_VALUE && aTime == Long.MAX_VALUE) break;
                if (!baseReady) {
                    baseReady = true;
                    long min = Long.MAX_VALUE;
                    if (vTime != Long.MAX_VALUE) min = Math.min(min, vTime);
                    if (aTime != Long.MAX_VALUE) min = Math.min(min, aTime);
                    baseUs = min == Long.MAX_VALUE ? 0 : min;
                }
                boolean takeVideo = aTime == Long.MAX_VALUE
                        || (vTime != Long.MAX_VALUE && vTime <= aTime);
                MediaExtractor ex = takeVideo ? videoEx : audioEx;
                int track = takeVideo ? muxV : muxA;
                buf.clear();
                int size;
                try {
                    size = ex.readSampleData(buf, 0);
                } catch (IllegalArgumentException tooSmall) {
                    // A sample larger than the staging buffer: grow and retry.
                    if (buf.capacity() >= 16 * 1024 * 1024) throw tooSmall;
                    buf = ByteBuffer.allocate(buf.capacity() * 2);
                    size = ex.readSampleData(buf, 0);
                }
                if (size < 0) {
                    if (takeVideo) videoEos = true; else audioEos = true;
                    continue;
                }
                long time = ex.getSampleTime();
                // Normalize both tracks to a shared zero and make each track's
                // timestamps strictly increasing. MediaMuxer rejects negative
                // or decreasing presentation times, which otherwise made the
                // whole merge fail and the export fall back to mute video.
                long pts = time - baseUs;
                if (pts < 0) pts = 0;
                if (takeVideo) {
                    if (pts <= lastVideoUs) pts = lastVideoUs + 1;
                    lastVideoUs = pts;
                    videoSamples++;
                } else {
                    if (pts <= lastAudioUs) pts = lastAudioUs + 1;
                    lastAudioUs = pts;
                    audioSamples++;
                }
                MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
                info.offset = 0;
                info.size = size;
                info.presentationTimeUs = pts;
                info.flags = ex.getSampleFlags() == MediaExtractor.SAMPLE_FLAG_SYNC
                        ? MediaCodec.BUFFER_FLAG_SYNC_FRAME : 0;
                muxer.writeSampleData(track, buf, info);
                ex.advance();
            }
            if (videoSamples == 0) {
                throw new IOException("video encode produced no frames");
            }
            if (aTrack >= 0 && audioSamples == 0) {
                throw new IOException("no audio samples to mux");
            }
            muxer.stop();
        } finally {
            if (muxer != null) {
                try { muxer.release(); } catch (Exception ignored) {}
            }
            videoEx.release();
            audioEx.release();
        }
    }

    private static int findTrack(MediaExtractor ex, String prefix) {
        for (int i = 0; i < ex.getTrackCount(); i++) {
            String mime = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
            if (mime != null && mime.startsWith(prefix)) return i;
        }
        return -1;
    }

    /** True when the file holds at least one readable video sample. */
    private static boolean hasVideoSamples(File f) {
        MediaExtractor ex = new MediaExtractor();
        try {
            ex.setDataSource(f.getAbsolutePath());
            int track = findTrack(ex, "video/");
            if (track < 0) return false;
            ex.selectTrack(track);
            return ex.getSampleTime() >= 0;
        } catch (Exception e) {
            return false;
        } finally {
            ex.release();
        }
    }

    private static Map<Integer, Bitmap> scaleMasks(Map<Integer, Bitmap> masks, int w, int h) {
        Map<Integer, Bitmap> out = new HashMap<>();
        if (masks == null) return out;
        for (Map.Entry<Integer, Bitmap> e : masks.entrySet()) {
            Bitmap m = e.getValue();
            if (m == null) continue;
            if (m.getWidth() == w && m.getHeight() == h) {
                out.put(e.getKey(), m);
            } else {
                out.put(e.getKey(), Bitmap.createScaledBitmap(m, w, h, true));
            }
        }
        return out;
    }

    private static void recycleMasks(Map<Integer, Bitmap> scaled, Map<Integer, Bitmap> original) {
        if (scaled == null) return;
        for (Bitmap b : scaled.values()) {
            boolean shared = original != null && original.values().contains(b);
            if (!shared && b != null && !b.isRecycled()) b.recycle();
        }
    }

    private static void copyFile(File in, File out) throws Exception {
        try (FileInputStream fis = new FileInputStream(in);
             FileOutputStream fos = new FileOutputStream(out)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = fis.read(buf)) > 0) fos.write(buf, 0, n);
        }
    }

    private static void deleteQuiet(File f) {
        if (f != null && f.exists()) {
            //noinspection ResultOfMethodCallIgnored
            f.delete();
        }
    }

    private static void checkCancelled(AtomicBoolean cancelled) throws Cancelled {
        if (cancelled != null && cancelled.get()) throw new Cancelled();
    }

    private static void report(Progress p, int pct, String label) {
        if (p != null) p.onProgress(Math.max(0, Math.min(100, pct)), label);
    }
}
