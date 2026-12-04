package io.sriders.bridge;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** An HTTP envelope for unchanged Control and Data values. Only in bridgeDebug. */
public final class HttpFilesTransport implements FilesTransport {
    private static final byte[] EMPTY = new byte[0];
    private static final int MAX_REPLY_BYTES = 256 * 1024;
    private final BridgeHttp http;

    public HttpFilesTransport(int port) {
        http = new BridgeHttp(port);
    }

    @Override public List<byte[]> writeControl(byte[] command) throws IOException {
        if (command.length == 0 || command.length > FilesProtocol.MAX_DATA_FRAME) {
            throw new IllegalArgumentException("Invalid Control value length: " + command.length);
        }
        try {
            return frames("/files/control", command);
        } catch (IOException failure) {
            int opcode = command[0] & 0xff;
            String offset = opcode == FilesProtocol.WRITE_DATA && command.length >= 6
                    ? " offset " + FilesProtocol.unsigned32(command, 2)
                    : "";
            throw new IOException("Control 0x" + Integer.toHexString(opcode) + offset
                + ": " + failure.getMessage(), failure);
        }
    }

    @Override public List<byte[]> poll() throws IOException {
        return frames("/files/poll", EMPTY);
    }

    public void disconnect() throws IOException {
        frames("/files/disconnect", EMPTY);
    }

    public void reconnect() throws IOException {
        frames("/files/reconnect", EMPTY);
    }

    private List<byte[]> frames(String path, byte[] request) throws IOException {
        return decodeFrames(http.post(path, "X-S510-Files", request, MAX_REPLY_BYTES).body);
    }

    static List<byte[]> decodeFrames(byte[] payload) throws IOException {
        List<byte[]> frames = new ArrayList<>();
        for (int offset = 0; offset < payload.length;) {
            if (payload.length - offset < 2) throw new IOException("Truncated simulator frame length");
            int size = (payload[offset] & 0xff) | ((payload[offset + 1] & 0xff) << 8);
            offset += 2;
            if (size == 0 || size > FilesProtocol.MAX_DATA_FRAME || size > payload.length - offset) {
                throw new IOException("Invalid simulator Data frame length: " + size);
            }
            frames.add(Arrays.copyOfRange(payload, offset, offset + size));
            offset += size;
        }
        return Collections.unmodifiableList(frames);
    }
}
