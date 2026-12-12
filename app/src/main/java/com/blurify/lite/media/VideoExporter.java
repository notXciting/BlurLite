package com.blurify.lite.media;

import android.graphics.Bitmap;
import android.graphics.ImageFormat;
import android.media.Image;
import android.media.ImageReader;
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
        File voicedWav = new File(tmpDir, "audio_voiced.wav");
        boolean hasAudio = MediaUtil.hasAudioTrack(sourceVideo);
        try {
            File audioForMerge = null;
            if (hasAudio && p.voiceEffect != Models.VoiceEffect.NONE) {
                report(progress, 3, "Preparing audio…");
                if (VoiceProcessor.decodeAudioToWav(sourceVideo, origWav)) {
                    VoiceProcessor.processFile(origWav, voicedWav,
                            p.voiceEffect, p.voicePitchCents, p.voiceRobotic);
                    checkCancelled(cancelled);
                    report(progress, 10, "Encoding audio…");
                    VoiceProcessor.encodeWavToFile(voicedWav, audioM4a, cancelled);
                    audioForMerge = audioM4a;
                }
            }
            checkCancelled(cancelled);
            transcodeVideoOnly(sourceVideo, intermediate, p, masks, cancelled, progress);
            checkCancelled(cancelled);
            if (!hasAudio) {
                copyFile(intermediate, outMp4);
                report(progress, 100, "Done");
            } else {
                File audioSource = audioForMerge != null ? audioForMerge : sourceVideo;
                mergeTracks(intermediate, audioSource, outMp4, cancelled, progress);
            }
        } finally {
            deleteQuiet(intermediate);
            deleteQuiet(audioM4a);
            deleteQuiet(origWav);
            deleteQuiet(voicedWav);
            //noinspection ResultOfMethodCallIgnored
            tmpDir.delete();
        }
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
        ImageReader reader = null;
        android.os.HandlerThread frameThread = null;
        // Decoded frames are handed to us on the reader's callback thread, so
        // collect them in a queue with a bounded wait. This keeps the export
        // thread from hanging forever if a codec fails to render a frame.
        final java.util.concurrent.LinkedBlockingQueue<Image> frameQueue =
                new java.util.concurrent.LinkedBlockingQueue<>(4);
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

            reader = ImageReader.newInstance(codedW, codedH, ImageFormat.YUV_420_888, 4);
            frameThread = new android.os.HandlerThread("blurlite-decoder");
            frameThread.start();
            reader.setOnImageAvailableListener(r -> {
                Image img = null;
                try { img = r.acquireNextImage(); } catch (Exception ignored) { }
                if (img == null) return;
                if (!frameQueue.offer(img)) img.close();
            }, new android.os.Handler(frameThread.getLooper()));
            decoder = MediaCodec.createDecoderByType(mime);
            decoder.configure(trackFormat, reader.getSurface(), null, 0);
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
                    if (eos) {
                        decoder.releaseOutputBuffer(outIdx, false);
                        decoderDone = true;
                    } else {
                        // Surface output only becomes available to the
                        // ImageReader after the buffer is released with
                        // render=true, so render first and then take the
                        // image. (Acquiring before the release yields
                        // nothing, and the encoder would get no frames.)
                        decoder.releaseOutputBuffer(outIdx, true);
                        Image image = null;
                        try {
                            image = frameQueue.poll(5, java.util.concurrent.TimeUnit.SECONDS);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                        }
                        if (image != null) {
                            try {
                                Bitmap bmp = YuvConvert.imageToBitmap(image);
                                if (info.rotationDeg != 0) {
                                    Bitmap rot = MediaUtil.rotate(bmp, info.rotationDeg);
                                    if (rot != bmp) { bmp.recycle(); bmp = rot; }
                                }
                                if (bmp.getWidth() != outW || bmp.getHeight() != outH) {
                                    Bitmap scaled = Bitmap.createScaledBitmap(bmp, outW, outH, true);
                                    if (scaled != bmp) { bmp.recycle(); bmp = scaled; }
                                }
                                long ptsMs = decInfo.presentationTimeUs / 1000L;
                                bmp = Effects.ensureMutable(bmp); // rotated/scaled frames may be immutable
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
                            } finally {
                                image.close();
                            }
                        }
                    }
                }
                drainEncoder(enc, 0);
                if (decoderDone) {
                    queueEncoderBytes(enc, null, 0, cancelled); // EOS
                    while (!enc.done) {
                        drainEncoder(enc, 10000);
                        checkCancelled(cancelled);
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
            if (reader != null) {
                try { reader.setOnImageAvailableListener(null, null); } catch (Exception ignored) {}
                try { reader.close(); } catch (Exception ignored) {}
            }
            if (frameThread != null) {
                frameThread.quitSafely();
            }
            Image pending;
            while ((pending = frameQueue.poll()) != null) {
                try { pending.close(); } catch (Exception ignored) {}
            }
            extractor.release();
            recycleMasks(scaledMasks, masks);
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
            boolean semi = false, planar = false;
            for (int f : caps.colorFormats) {
                if (f == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar) semi = true;
                if (f == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar) planar = true;
            }
            if (!semi && planar) {
                chosen = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar;
                enc.semiPlanar = false;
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
            int videoSamples = 0;
            while (true) {
                checkCancelled(cancelled);
                long vTime = videoEos ? -1 : videoEx.getSampleTime();
                long aTime = audioEos ? -1 : audioEx.getSampleTime();
                if (vTime < 0 && aTime < 0) break;
                boolean takeVideo = aTime < 0 || (vTime >= 0 && vTime <= aTime);
                MediaExtractor ex = takeVideo ? videoEx : audioEx;
                int track = takeVideo ? muxV : muxA;
                int size;
                try {
                    size = ex.readSampleData(buf, 0);
                } catch (IllegalArgumentException tooSmall) {
                    // A sample larger than the staging buffer: grow and retry.
                    if (buf.capacity() >= 16 * 1024 * 1024) throw tooSmall;
                    buf = ByteBuffer.allocate(buf.capacity() * 2);
                    size = ex.readSampleData(buf, 0);
                }
                long time = ex.getSampleTime();
                if (size < 0 || time < 0) {
                    if (takeVideo) videoEos = true; else audioEos = true;
                    continue;
                }
                MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
                info.offset = 0;
                info.size = size;
                info.presentationTimeUs = time;
                info.flags = ex.getSampleFlags() == MediaExtractor.SAMPLE_FLAG_SYNC
                        ? MediaCodec.BUFFER_FLAG_SYNC_FRAME : 0;
                muxer.writeSampleData(track, buf, info);
                if (takeVideo) videoSamples++;
                ex.advance();
            }
            if (videoSamples == 0) {
                throw new IOException("video encode produced no frames");
            }
            muxer.stop();
            report(progress, 100, "Done");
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
