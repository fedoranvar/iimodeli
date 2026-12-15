package org.dom.iimodeli.poc;

import java.nio.ByteBuffer;

final class OrtBridge {
    static { System.loadLibrary("onnxruntime"); System.loadLibrary("model-probe"); }
    static native String load(ByteBuffer model);
}
