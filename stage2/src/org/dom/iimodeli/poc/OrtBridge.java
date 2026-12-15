package org.dom.iimodeli.poc;

import java.nio.ByteBuffer;

public final class OrtBridge {
    static { System.loadLibrary("onnxruntime"); System.loadLibrary("model-probe"); }
    public static native String load(ByteBuffer model);
}
