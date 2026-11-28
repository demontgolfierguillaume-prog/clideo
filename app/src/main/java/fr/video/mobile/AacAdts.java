package fr.video.mobile;

import java.io.IOException;
import java.nio.ByteBuffer;

final class AacAdts {
    private AacAdts() {}

    static boolean hasHeader(ByteBuffer data, int offset, int end) {
        return end - offset >= 7
            && (data.get(offset) & 0xff) == 0xff
            && (data.get(offset + 1) & 0xf6) == 0xf0;
    }

    static int headerSize(ByteBuffer data, int offset) {
        return (data.get(offset + 1) & 1) != 0 ? 7 : 9;
    }

    static int frameSize(ByteBuffer data, int offset, int end) throws IOException {
        if (!hasHeader(data, offset, end)) throw new IOException("En-tête AAC invalide.");
        if ((data.get(offset + 6) & 3) != 0) {
            throw new IOException("Trame AAC à plusieurs blocs non prise en charge.");
        }
        int length = ((data.get(offset + 3) & 3) << 11)
            | ((data.get(offset + 4) & 0xff) << 3)
            | ((data.get(offset + 5) & 0xff) >>> 5);
        if (length <= headerSize(data, offset) || length > end - offset) {
            throw new IOException("Trame AAC incomplète.");
        }
        return length;
    }
}
