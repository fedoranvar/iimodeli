package org.dom.iimodeli.stage2;
import java.nio.ByteBuffer;
final class NativeMapping {
    static { System.loadLibrary("stage2-map"); }
    static native ByteBuffer map(int fd, long size);
    static native void unmap(ByteBuffer buffer);
}
