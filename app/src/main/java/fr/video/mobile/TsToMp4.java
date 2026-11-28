package fr.video.mobile;

import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;

final class TsToMp4 {
    private TsToMp4() {}

    static void copy(File source, FileDescriptor destination) throws IOException {
        MediaExtractor extractor = new MediaExtractor();
        try {
            extractor.setDataSource(source.getAbsolutePath());
            MediaMuxer muxer = new MediaMuxer(destination, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            try {
                int[] tracks = new int[extractor.getTrackCount()];
                int[] aacSampleRates = new int[tracks.length];
                Arrays.fill(tracks, -1);
                boolean hasVideo = false;
                for (int track = 0; track < tracks.length; track++) {
                    MediaFormat format = extractor.getTrackFormat(track);
                    String mime = format.getString(MediaFormat.KEY_MIME);
                    if (mime == null || (!mime.startsWith("video/") && !mime.startsWith("audio/"))) continue;
                    if (MediaFormat.MIMETYPE_AUDIO_AAC.equals(mime)) {
                        aacSampleRates[track] = format.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                        format.removeKey(MediaFormat.KEY_IS_ADTS);
                    }
                    tracks[track] = muxer.addTrack(format);
                    extractor.selectTrack(track);
                    hasVideo |= mime.startsWith("video/");
                }
                if (!hasVideo) throw new IOException("Aucune piste vidéo trouvée dans le flux.");

                muxer.start();
                MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
                ByteBuffer data = ByteBuffer.allocateDirect(1024 * 1024);
                for (int track = extractor.getSampleTrackIndex(); track >= 0;
                        track = extractor.getSampleTrackIndex()) {
                    if (Thread.currentThread().isInterrupted()) {
                        throw new IOException("Téléchargement annulé.");
                    }
                    long sampleSize = extractor.getSampleSize();
                    if (sampleSize > 32 * 1024 * 1024) {
                        throw new IOException("Échantillon vidéo trop volumineux.");
                    }
                    if (sampleSize > data.capacity()) data = ByteBuffer.allocateDirect((int) sampleSize);
                    data.clear();
                    int size = extractor.readSampleData(data, 0);
                    if (size < 0) break;
                    int flags = (extractor.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                        ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;
                    long timeUs = Math.max(0, extractor.getSampleTime());
                    int sampleRate = aacSampleRates[track];
                    if (sampleRate > 0 && AacAdts.hasHeader(data, 0, size)) {
                        writeAacFrames(muxer, tracks[track], data, size, timeUs, sampleRate, info);
                    } else {
                        info.set(0, size, timeUs, flags);
                        muxer.writeSampleData(tracks[track], data, info);
                    }
                    extractor.advance();
                }
                muxer.stop();
            } finally {
                muxer.release();
            }
        } finally {
            extractor.release();
        }
    }
    private static void writeAacFrames(MediaMuxer muxer, int track, ByteBuffer data, int size,
            long timeUs, int sampleRate, MediaCodec.BufferInfo info) throws IOException {
        // A transport packet can contain several AAC frames. MP4 stores one headerless frame per sample.
        int frame = 0;
        for (int offset = 0; offset < size; frame++) {
            int length = AacAdts.frameSize(data, offset, size);
            int header = AacAdts.headerSize(data, offset);
            long frameTimeUs = timeUs + frame * 1_024_000_000L / sampleRate;
            info.set(offset + header, length - header, frameTimeUs, 0);
            muxer.writeSampleData(track, data, info);
            offset += length;
        }
    }
}
