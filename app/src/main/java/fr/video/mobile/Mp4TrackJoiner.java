package fr.video.mobile;

import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;

final class Mp4TrackJoiner {
    private static final int MAX_SAMPLE_SIZE = 32 * 1024 * 1024;
    private static final int EBML = 0x1a45dfa3;
    private static final int FILE_TYPE_BOX = 0x66747970;

    private Mp4TrackJoiner() {}

    static void validate(File file, boolean webm) throws IOException {
        checkContainer(file, webm);
        try (Track video = Track.open(file, webm, true);
                Track audio = Track.open(file, webm, false)) {
            video.checkSample();
            audio.checkSample();
        }
    }

    static void join(File video, File audio, FileDescriptor output, MediaTransfer.Control control)
            throws IOException {
        join(video, audio, output, control, false);
    }

    static void join(File video, File audio, FileDescriptor output, MediaTransfer.Control control,
                     boolean webm) throws IOException {
        control.checkpoint();
        checkContainer(video, webm);
        checkContainer(audio, webm);
        try (Track videoTrack = Track.open(video, webm, true);
                Track audioTrack = Track.open(audio, webm, false)) {
            videoTrack.checkSample();
            audioTrack.checkSample();
            int container = webm ? MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM
                : MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4;
            MediaMuxer muxer = new MediaMuxer(output, container);
            try (NativeRelease ignored = muxer::release) {
                if (!webm && videoTrack.format.containsKey(MediaFormat.KEY_ROTATION)) {
                    int rotation = videoTrack.format.getInteger(MediaFormat.KEY_ROTATION);
                    if (rotation == 90 || rotation == 180 || rotation == 270) muxer.setOrientationHint(rotation);
                }
                videoTrack.outputTrack = muxer.addTrack(videoTrack.format);
                audioTrack.outputTrack = muxer.addTrack(audioTrack.format);
                muxer.start();
                writeTracks(muxer, videoTrack, audioTrack, control);
                control.checkpoint();
                muxer.stop();
            }
        } catch (IllegalStateException | IllegalArgumentException | ArithmeticException e) {
            throw new IOException("Les pistes audio et vidéo ne peuvent pas être assemblées sur cet appareil.", e);
        }
    }

    private static void checkContainer(File file, boolean webm) throws IOException {
        try (DataInputStream input = new DataInputStream(new FileInputStream(file))) {
            int first = input.readInt();
            boolean recognized = webm ? first == EBML : (first == 1 || first >= 16)
                && input.readInt() == FILE_TYPE_BOX;
            if (!recognized) throw new IOException(webm ? "Fichier WebM non valide." : "Fichier MP4 non valide.");
        }
    }

    private static void writeTracks(MediaMuxer muxer, Track video, Track audio, MediaTransfer.Control control)
            throws IOException {
        // Keep both tracks on the same timeline. Only shift the origin if the first PTS requires it.
        long origin = Math.min(0, Math.min(video.timestamp, audio.timestamp));
        ByteBuffer buffer = ByteBuffer.allocateDirect(1024 * 1024);
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (video.hasSample() || audio.hasSample()) {
            control.checkpoint();
            // Preserve extractor order within each track, including AVC/HEVC with reordered frames.
            Track next = video.hasSample() && (!audio.hasSample() || video.timestamp <= audio.timestamp)
                ? video : audio;
            int size = next.checkSample();
            if (size > buffer.capacity()) buffer = ByteBuffer.allocateDirect(size);
            buffer.clear();
            if (next.extractor.readSampleData(buffer, 0) != size) throw new IOException("Échantillon média incomplet.");
            buffer.position(0);
            buffer.limit(size);
            int flags = (next.flags & MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;
            long timestamp = Math.subtractExact(next.timestamp, origin);
            if (timestamp < 0) throw new IOException("Horodatage média non pris en charge.");
            info.set(0, size, timestamp, flags);
            muxer.writeSampleData(next.outputTrack, buffer, info);
            next.extractor.advance();
            next.updateSample();
        }
    }

    @FunctionalInterface
    private interface NativeRelease extends AutoCloseable {
        @Override void close();
    }

    private static final class Track implements AutoCloseable {
        final MediaExtractor extractor;
        final MediaFormat format;
        int outputTrack;
        int flags;
        long timestamp;
        long size;

        private Track(MediaExtractor extractor, MediaFormat format) throws IOException {
            this.extractor = extractor;
            this.format = format;
            updateSample();
            if (!hasSample()) throw new IOException("Une des pistes ne contient aucune donnée.");
        }

        static Track open(File file, boolean webm, boolean video) throws IOException {
            MediaExtractor extractor = new MediaExtractor();
            boolean opened = false;
            try {
                extractor.setDataSource(file.getAbsolutePath());
                if (extractor.getDrmInitData() != null) throw new IOException("Ce fichier contient une protection DRM.");
                for (int index = 0; index < extractor.getTrackCount(); index++) {
                    MediaFormat format = extractor.getTrackFormat(index);
                    if (!compatible(format.getString(MediaFormat.KEY_MIME), webm, video)) continue;
                    extractor.selectTrack(index);
                    Track track = new Track(extractor, format);
                    opened = true;
                    return track;
                }
                throw new IOException(video ? "Aucune piste vidéo avec un codec compatible."
                    : "Aucune piste audio avec un codec compatible.");
            } catch (IllegalStateException | IllegalArgumentException e) {
                throw new IOException("Impossible d’ouvrir les pistes de ce fichier.", e);
            } finally {
                if (!opened) extractor.release();
            }
        }

        private static boolean compatible(String mime, boolean webm, boolean video) {
            if (webm) {
                return video ? MediaFormat.MIMETYPE_VIDEO_VP8.equals(mime) || MediaFormat.MIMETYPE_VIDEO_VP9.equals(mime)
                    : MediaFormat.MIMETYPE_AUDIO_OPUS.equals(mime) || MediaFormat.MIMETYPE_AUDIO_VORBIS.equals(mime);
            }
            return video ? MediaFormat.MIMETYPE_VIDEO_AVC.equals(mime) || MediaFormat.MIMETYPE_VIDEO_HEVC.equals(mime)
                : MediaFormat.MIMETYPE_AUDIO_AAC.equals(mime);
        }

        void updateSample() {
            size = extractor.getSampleSize();
            if (hasSample()) {
                flags = extractor.getSampleFlags();
                timestamp = extractor.getSampleTime();
            }
        }

        boolean hasSample() { return size >= 0; }

        int checkSample() throws IOException {
            if ((flags & MediaExtractor.SAMPLE_FLAG_ENCRYPTED) != 0) throw new IOException("Une piste est chiffrée.");
            if ((flags & MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME) != 0) {
                throw new IOException("Une piste contient des trames partielles non prises en charge.");
            }
            if (size <= 0 || size > MAX_SAMPLE_SIZE) throw new IOException("Taille d’échantillon média non prise en charge.");
            return (int) size;
        }

        @Override public void close() { extractor.release(); }
    }
}
