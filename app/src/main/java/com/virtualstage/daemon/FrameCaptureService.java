package com.virtualstage.daemon;

import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Matrix;
import android.media.Image;
import android.util.Log;
import com.virtualstage.model.PreviewPacketCodec;
import com.virtualstage.model.StageConstants;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Handles binary PSF1 snapshot extraction and throttled live preview streaming
 * from {@link VirtualDisplayPool} ImageReader slots.
 */
final class FrameCaptureService {

    private static final String TAG = StageConstants.DAEMON_TAG;

    static final class CaptureResult {
        final int status;
        final int width;
        final int height;
        final long frameSeq;
        final byte[] jpeg;

        CaptureResult(int status, int width, int height, long frameSeq, byte[] jpeg) {
            this.status = status;
            this.width = width;
            this.height = height;
            this.frameSeq = frameSeq;
            this.jpeg = jpeg;
        }
    }

    private final VirtualDisplayPool pool;
    private final AtomicBoolean running;

    FrameCaptureService(VirtualDisplayPool pool, AtomicBoolean running) {
        this.pool = pool;
        this.running = running;
    }

    void handleSnapshotBin(String cmdLine, OutputStream rawOut) throws IOException {
        DaemonCommandParser.SnapshotRequest req = DaemonCommandParser.parseSnapshotRequest(cmdLine);
        DataOutputStream out = new DataOutputStream(new BufferedOutputStream(rawOut));
        VirtualDisplayPool.StageSlot slot = pool.findSlotByDisplayId(req.displayId);
        if (slot == null) {
            PreviewPacketCodec.writePacket(out, StageConstants.PREVIEW_STATUS_UNAVAILABLE, 0, 0, 0L, null);
            out.flush();
            return;
        }
        CaptureResult res = captureSlotJpeg(slot, req.maxEdge, req.quality, req.knownSeq);
        PreviewPacketCodec.writePacket(out, res.status, res.width, res.height, res.frameSeq, res.jpeg);
        out.flush();
    }

    void handlePreviewStream(String cmdLine, OutputStream rawOut) throws IOException {
        DaemonCommandParser.StreamRequest req = DaemonCommandParser.parseStreamRequest(cmdLine);
        long minIntervalMs = Math.max(33L, 1000L / req.targetFps);

        DataOutputStream out = new DataOutputStream(new BufferedOutputStream(rawOut));
        long lastSentSeq = -1L;
        long lastPushMs = 0L;
        long lastHeartbeatMs = 0L;

        while (running.get()) {
            VirtualDisplayPool.StageSlot slot = pool.findSlotByDisplayId(req.displayId);
            if (slot == null || slot.frameHolder.released) {
                PreviewPacketCodec.writePacket(out, StageConstants.PREVIEW_STATUS_CLOSED, 0, 0, Math.max(0L, lastSentSeq), null);
                out.flush();
                break;
            }
            long pushStartMs = System.currentTimeMillis();
            long elapsedSincePush = pushStartMs - lastPushMs;
            if (lastSentSeq < 0 || elapsedSincePush >= minIntervalMs) {
                CaptureResult res = captureSlotJpeg(slot, req.maxEdge, req.quality, lastSentSeq);
                if (res.status == StageConstants.PREVIEW_STATUS_FRAME && res.jpeg != null) {
                    PreviewPacketCodec.writePacket(out, StageConstants.PREVIEW_STATUS_FRAME, res.width, res.height, res.frameSeq, res.jpeg);
                    out.flush();
                    lastSentSeq = res.frameSeq;
                    lastPushMs = pushStartMs;
                    lastHeartbeatMs = System.currentTimeMillis();
                    continue;
                }
            }

            if (System.currentTimeMillis() - lastHeartbeatMs >= 650L) {
                VirtualDisplayPool.DisplayGeometry geo = pool.queryDisplayGeometry(slot);
                PreviewPacketCodec.writePacket(out, StageConstants.PREVIEW_STATUS_UNCHANGED, geo.logicalWidth, geo.logicalHeight, Math.max(0L, lastSentSeq), null);
                out.flush();
                lastHeartbeatMs = System.currentTimeMillis();
            }

            long waitMs = (lastSentSeq >= 0 && System.currentTimeMillis() - lastPushMs < minIntervalMs)
                    ? Math.max(15L, minIntervalMs - (System.currentTimeMillis() - lastPushMs))
                    : 300L;
            synchronized (slot.frameHolder.lock) {
                if (slot.frameHolder.released) continue;
                if (slot.frameHolder.heldFrameSeq == lastSentSeq || waitMs < minIntervalMs) {
                    try {
                        slot.frameHolder.lock.wait(waitMs);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        }
    }

    static final class RawFrame {
        final int width;
        final int height;
        final byte[] rgba;

        RawFrame(int width, int height, byte[] rgba) {
            this.width = width;
            this.height = height;
            this.rgba = rgba;
        }
    }

    RawFrame captureSlotRgba(VirtualDisplayPool.StageSlot slot) {
        VirtualDisplayPool.DisplayGeometry geo = pool.queryDisplayGeometry(slot);
        if (geo.rotation == 0) {
            synchronized (slot.frameHolder.lock) {
                if (slot.frameHolder.released) {
                    return null;
                }
                if (slot.frameHolder.heldImage == null) {
                    int w = Math.max(1, geo.logicalWidth);
                    int h = Math.max(1, geo.logicalHeight);
                    byte[] rgba = new byte[w * h * 4];
                    for (int i = 3; i < rgba.length; i += 4) {
                        rgba[i] = (byte) 0xFF;
                    }
                    return new RawFrame(w, h, rgba);
                }
                Image img = slot.frameHolder.heldImage;
                Image.Plane[] planes = img.getPlanes();
                if (planes != null && planes.length > 0 && planes[0].getPixelStride() == 4) {
                    int imgW = img.getWidth();
                    int imgH = img.getHeight();
                    Image.Plane plane = planes[0];
                    ByteBuffer buf = plane.getBuffer();
                    int rowStride = plane.getRowStride();
                    int rowBytes = imgW * 4;
                    byte[] rgba = new byte[rowBytes * imgH];
                    buf.rewind();
                    if (rowStride == rowBytes && buf.remaining() >= rgba.length) {
                        buf.get(rgba, 0, rgba.length);
                    } else {
                        for (int y = 0; y < imgH; y++) {
                            buf.position(y * rowStride);
                            int toRead = Math.min(rowBytes, buf.remaining());
                            if (toRead > 0) {
                                buf.get(rgba, y * rowBytes, toRead);
                            }
                        }
                    }
                    if (rgba.length >= 4) {
                        rgba[rgba.length - 1] = (byte) 0xFF;
                    }
                    return new RawFrame(imgW, imgH, rgba);
                }
            }
        }
        Bitmap bmp = captureUprightBitmap(slot);
        if (bmp == null) {
            return null;
        }
        try {
            int w = bmp.getWidth();
            int h = bmp.getHeight();
            ByteBuffer buf = ByteBuffer.allocate(w * h * 4);
            bmp.copyPixelsToBuffer(buf);
            byte[] rgba = buf.array();
            if (rgba.length >= 4) {
                rgba[rgba.length - 1] = (byte) 0xFF;
            }
            return new RawFrame(w, h, rgba);
        } catch (Throwable t) {
            Log.w(TAG, "captureSlotRgba failed on D#" + slot.displayId + ": " + t.getMessage());
            return null;
        } finally {
            if (!bmp.isRecycled()) bmp.recycle();
        }
    }

    RawFrame captureSlotRgbaScaled(VirtualDisplayPool.StageSlot slot, int targetW, int targetH) {
        if (targetW <= 0 || targetH <= 0) {
            return captureSlotRgba(slot);
        }
        Bitmap bmp = captureUprightBitmap(slot);
        if (bmp == null) {
            return null;
        }
        Bitmap scaled = null;
        try {
            Bitmap active = bmp;
            if (bmp.getWidth() != targetW || bmp.getHeight() != targetH) {
                scaled = Bitmap.createScaledBitmap(bmp, targetW, targetH, true);
                active = scaled;
            }
            int w = active.getWidth();
            int h = active.getHeight();
            ByteBuffer buf = ByteBuffer.allocate(w * h * 4);
            active.copyPixelsToBuffer(buf);
            byte[] rgba = buf.array();
            if (rgba.length >= 4) {
                rgba[rgba.length - 1] = (byte) 0xFF;
            }
            return new RawFrame(w, h, rgba);
        } catch (Throwable t) {
            Log.w(TAG, "captureSlotRgbaScaled failed on D#" + slot.displayId + ": " + t.getMessage());
            return null;
        } finally {
            if (scaled != null && !scaled.isRecycled()) scaled.recycle();
            if (!bmp.isRecycled()) bmp.recycle();
        }
    }

    byte[] captureSlotPng(VirtualDisplayPool.StageSlot slot) {
        Bitmap bmp = captureUprightBitmap(slot);
        if (bmp == null) {
            return null;
        }
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream(64 * 1024);
            bmp.compress(Bitmap.CompressFormat.PNG, 100, baos);
            return baos.toByteArray();
        } catch (Throwable t) {
            Log.w(TAG, "captureSlotPng failed on D#" + slot.displayId + ": " + t.getMessage());
            return null;
        } finally {
            if (!bmp.isRecycled()) bmp.recycle();
        }
    }

    byte[] captureSlotJpegBytes(VirtualDisplayPool.StageSlot slot, int maxEdge, int quality) {
        Bitmap bmp = captureUprightBitmap(slot);
        if (bmp == null) {
            return null;
        }
        Bitmap scaled = null;
        try {
            Bitmap active = bmp;
            int longest = Math.max(active.getWidth(), active.getHeight());
            if (maxEdge > 0 && longest > maxEdge) {
                float scale = (float) maxEdge / (float) longest;
                int tw = Math.max(1, Math.round(active.getWidth() * scale));
                int th = Math.max(1, Math.round(active.getHeight() * scale));
                scaled = Bitmap.createScaledBitmap(active, tw, th, true);
                active = scaled;
            }
            ByteArrayOutputStream baos = new ByteArrayOutputStream(32 * 1024);
            active.compress(Bitmap.CompressFormat.JPEG, quality, baos);
            return baos.toByteArray();
        } catch (Throwable t) {
            Log.w(TAG, "captureSlotJpegBytes failed on D#" + slot.displayId + ": " + t.getMessage());
            return null;
        } finally {
            if (scaled != null && !scaled.isRecycled()) scaled.recycle();
            if (!bmp.isRecycled()) bmp.recycle();
        }
    }

    private Bitmap captureUprightBitmap(VirtualDisplayPool.StageSlot slot) {
        Bitmap copiedBmp;
        int imgW;
        int imgH;
        synchronized (slot.frameHolder.lock) {
            if (slot.frameHolder.released) {
                return null;
            }
            if (slot.frameHolder.heldImage == null) {
                VirtualDisplayPool.DisplayGeometry geo = pool.queryDisplayGeometry(slot);
                int w = Math.max(1, geo.logicalWidth);
                int h = Math.max(1, geo.logicalHeight);
                Bitmap blank = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                blank.eraseColor(Color.BLACK);
                return blank;
            }
            Image img = slot.frameHolder.heldImage;
            Image.Plane[] planes = img.getPlanes();
            if (planes == null || planes.length == 0) {
                return null;
            }
            imgW = img.getWidth();
            imgH = img.getHeight();
            Image.Plane plane = planes[0];
            ByteBuffer buf = plane.getBuffer();
            int pixelStride = plane.getPixelStride();
            int rowStride = plane.getRowStride();
            buf.rewind();
            if (pixelStride == 4 && rowStride >= imgW * 4 && rowStride % 4 == 0) {
                int stridePixels = rowStride / 4;
                copiedBmp = Bitmap.createBitmap(stridePixels, imgH, Bitmap.Config.ARGB_8888);
                copiedBmp.copyPixelsFromBuffer(buf);
            } else {
                byte[] tight = new byte[imgW * imgH * 4];
                byte[] rowBuf = new byte[rowStride];
                int dstOff = 0;
                for (int y = 0; y < imgH; y++) {
                    int remaining = Math.min(rowStride, buf.remaining());
                    buf.get(rowBuf, 0, remaining);
                    if (pixelStride == 4) {
                        System.arraycopy(rowBuf, 0, tight, dstOff, imgW * 4);
                        dstOff += imgW * 4;
                    } else {
                        for (int x = 0; x < imgW; x++) {
                            int srcOff = x * pixelStride;
                            tight[dstOff++] = rowBuf[srcOff];
                            tight[dstOff++] = rowBuf[srcOff + 1];
                            tight[dstOff++] = rowBuf[srcOff + 2];
                            tight[dstOff++] = rowBuf[srcOff + 3];
                        }
                    }
                }
                copiedBmp = Bitmap.createBitmap(imgW, imgH, Bitmap.Config.ARGB_8888);
                copiedBmp.copyPixelsFromBuffer(ByteBuffer.wrap(tight));
            }
        }

        VirtualDisplayPool.DisplayGeometry geo = pool.queryDisplayGeometry(slot);
        Bitmap cropped = null;
        Bitmap active = copiedBmp;
        try {
            if (active.getWidth() != imgW || active.getHeight() != imgH) {
                cropped = Bitmap.createBitmap(active, 0, 0, imgW, imgH);
                active = cropped;
            }
            if (geo.rotation != 0) {
                Matrix matrix = new Matrix();
                matrix.postRotate(H264StreamCodec.uprightRotationDegrees(geo.rotation));
                Bitmap rotated = Bitmap.createBitmap(active, 0, 0, active.getWidth(), active.getHeight(), matrix, true);
                if (cropped != null && !cropped.isRecycled()) cropped.recycle();
                if (!copiedBmp.isRecycled()) copiedBmp.recycle();
                return rotated;
            }
            if (cropped != null) {
                if (!copiedBmp.isRecycled()) copiedBmp.recycle();
                return cropped;
            }
            return copiedBmp;
        } catch (Throwable t) {
            if (cropped != null && !cropped.isRecycled()) cropped.recycle();
            if (!copiedBmp.isRecycled()) copiedBmp.recycle();
            Log.w(TAG, "captureUprightBitmap failed on D#" + slot.displayId + ": " + t.getMessage());
            return null;
        }
    }

    CaptureResult captureSlotJpeg(VirtualDisplayPool.StageSlot slot, int maxEdge, int quality, long knownSeq) {
        Bitmap copiedBmp;
        int imgW;
        int imgH;
        long seq;
        synchronized (slot.frameHolder.lock) {
            if (slot.frameHolder.released || slot.frameHolder.heldImage == null) {
                return new CaptureResult(StageConstants.PREVIEW_STATUS_UNAVAILABLE, slot.width, slot.height, slot.frameHolder.heldFrameSeq, null);
            }
            seq = slot.frameHolder.heldFrameSeq;
            if (knownSeq >= 0 && seq == knownSeq) {
                return new CaptureResult(StageConstants.PREVIEW_STATUS_UNCHANGED, slot.width, slot.height, seq, null);
            }
            Image img = slot.frameHolder.heldImage;
            Image.Plane[] planes = img.getPlanes();
            if (planes == null || planes.length == 0) {
                return new CaptureResult(StageConstants.PREVIEW_STATUS_UNAVAILABLE, slot.width, slot.height, seq, null);
            }
            imgW = img.getWidth();
            imgH = img.getHeight();
            Image.Plane plane = planes[0];
            ByteBuffer buf = plane.getBuffer();
            int pixelStride = plane.getPixelStride();
            int rowStride = plane.getRowStride();
            buf.rewind();
            if (pixelStride == 4 && rowStride >= imgW * 4 && rowStride % 4 == 0) {
                int stridePixels = rowStride / 4;
                copiedBmp = Bitmap.createBitmap(stridePixels, imgH, Bitmap.Config.ARGB_8888);
                copiedBmp.copyPixelsFromBuffer(buf);
            } else {
                byte[] tight = new byte[imgW * imgH * 4];
                byte[] rowBuf = new byte[rowStride];
                int dstOff = 0;
                for (int y = 0; y < imgH; y++) {
                    int remaining = Math.min(rowStride, buf.remaining());
                    buf.get(rowBuf, 0, remaining);
                    if (pixelStride == 4) {
                        System.arraycopy(rowBuf, 0, tight, dstOff, imgW * 4);
                        dstOff += imgW * 4;
                    } else {
                        for (int x = 0; x < imgW; x++) {
                            int srcOff = x * pixelStride;
                            tight[dstOff++] = rowBuf[srcOff];
                            tight[dstOff++] = rowBuf[srcOff + 1];
                            tight[dstOff++] = rowBuf[srcOff + 2];
                            tight[dstOff++] = rowBuf[srcOff + 3];
                        }
                    }
                }
                copiedBmp = Bitmap.createBitmap(imgW, imgH, Bitmap.Config.ARGB_8888);
                copiedBmp.copyPixelsFromBuffer(ByteBuffer.wrap(tight));
            }
        }

        Bitmap cropped = null;
        Bitmap rotated = null;
        Bitmap scaled = null;
        VirtualDisplayPool.DisplayGeometry geo = pool.queryDisplayGeometry(slot);
        try {
            Bitmap active = copiedBmp;
            if (active.getWidth() != imgW || active.getHeight() != imgH) {
                cropped = Bitmap.createBitmap(active, 0, 0, imgW, imgH);
                active = cropped;
            }
            if (geo.rotation != 0) {
                Matrix matrix = new Matrix();
                matrix.postRotate(H264StreamCodec.uprightRotationDegrees(geo.rotation));
                rotated = Bitmap.createBitmap(active, 0, 0, active.getWidth(), active.getHeight(), matrix, true);
                active = rotated;
            }
            int longest = Math.max(active.getWidth(), active.getHeight());
            if (maxEdge > 0 && longest > maxEdge) {
                float scale = (float) maxEdge / (float) longest;
                int tw = Math.max(1, Math.round(active.getWidth() * scale));
                int th = Math.max(1, Math.round(active.getHeight() * scale));
                scaled = Bitmap.createScaledBitmap(active, tw, th, true);
                active = scaled;
            }
            ByteArrayOutputStream baos = new ByteArrayOutputStream(32 * 1024);
            active.compress(Bitmap.CompressFormat.JPEG, quality, baos);
            return new CaptureResult(StageConstants.PREVIEW_STATUS_FRAME, geo.logicalWidth, geo.logicalHeight, seq, baos.toByteArray());
        } catch (Throwable t) {
            Log.w(TAG, "captureSlotJpeg failed on D#" + slot.displayId + ": " + t.getMessage());
            return new CaptureResult(StageConstants.PREVIEW_STATUS_UNAVAILABLE, geo.logicalWidth, geo.logicalHeight, seq, null);
        } finally {
            if (scaled != null && !scaled.isRecycled()) scaled.recycle();
            if (rotated != null && !rotated.isRecycled()) rotated.recycle();
            if (cropped != null && !cropped.isRecycled()) cropped.recycle();
            if (copiedBmp != null && !copiedBmp.isRecycled()) copiedBmp.recycle();
        }
    }
}
