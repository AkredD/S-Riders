package io.sriders.bridge;

import java.io.IOException;
import java.util.List;

/** Delivers Control writes and ordered Data frames independently of the connection mechanism.
 * Transport calls have their own bounded I/O timeout and throw IOException on disconnect.
 */
public interface FilesTransport {
    default int controlFrameLimit() {
        return FilesProtocol.DEFAULT_CONTROL_BYTES;
    }

    /** Writes a Control command and returns any Data frames available in that exchange. */
    List<byte[]> writeControl(byte[] command) throws IOException;

    /** Returns the next batch of Data frames, or an empty list if no frame is ready. */
    List<byte[]> poll() throws IOException;
}
