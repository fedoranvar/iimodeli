package org.dom.iimodeli.poc;

import android.app.Instrumentation;
import android.content.*;
import android.content.pm.PackageManager;
import android.os.*;
import android.system.Os;
import java.io.*;
import java.nio.*;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.security.MessageDigest;
import org.json.JSONObject;
import com.k2fsa.sherpa.onnx.*;

/** Each APK runs in its own UID. No INTERNET, microphone or user audio. */
public final class Probe extends Instrumentation {
    private Bundle args;
    @Override public void onCreate(Bundle b) { super.onCreate(b); args = b; start(); }
    private void save(String name, JSONObject r) throws Exception {
        File target = new File(getTargetContext().getFilesDir(), name);
        File temp = new File(target.getPath() + ".tmp");
        Files.writeString(temp.toPath(), r.toString());
        if (!temp.renameTo(target)) throw new IOException("rename");
    }
    private static String hash(ByteBuffer buffer) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        md.update(buffer.duplicate());
        StringBuilder out = new StringBuilder();
        for (byte b : md.digest()) out.append(String.format("%02x", b));
        return out.toString();
    }
    @Override public void onStart() {
        JSONObject r = new JSONObject();
        int code = 0;
        try {
            Context c = getTargetContext();
            r.put("uid", android.os.Process.myUid());
            r.put("internetDenied", c.checkSelfPermission("android.permission.INTERNET") == PackageManager.PERMISSION_DENIED);
            if ("denied".equals(args.getString("mode"))) {
                try (ParcelFileDescriptor fd = c.getContentResolver().openFileDescriptor(Store.uri(Store.FILES[0]), "r")) {
                    throw new AssertionError("unexpected access");
                } catch (SecurityException e) { r.put("result", "permission_denied").put("accessFailure", e.toString()); }
                catch (FileNotFoundException e) { r.put("result", "file_missing").put("accessFailure", e.toString()); }
            } else {
                try (ParcelFileDescriptor model = c.getContentResolver().openFileDescriptor(Store.uri(Store.FILES[0]), "r");
                     ParcelFileDescriptor tokens = c.getContentResolver().openFileDescriptor(Store.uri(Store.FILES[1]), "r");
                     FileInputStream input = new ParcelFileDescriptor.AutoCloseInputStream(ParcelFileDescriptor.dup(model.getFileDescriptor()))) {
                    var stat = Os.fstat(model.getFileDescriptor());
                    MappedByteBuffer mapped = input.getChannel().map(FileChannel.MapMode.READ_ONLY, 0, stat.st_size);
                    r.put("dev", stat.st_dev).put("ino", stat.st_ino).put("size", stat.st_size).put("sha256", hash(mapped));
                    r.put("mappingPresent", Files.readString(new File("/proc/self/maps").toPath()).contains("model.int8.onnx"));
                    save("ready.json", r);
                    long deadline = SystemClock.elapsedRealtime() + 180000;
                    while (!new File(c.getFilesDir(), "proceed").exists()) {
                        if (SystemClock.elapsedRealtime() > deadline) throw new IOException("gate timeout");
                        Thread.sleep(100);
                    }
                    try (ParcelFileDescriptor again = c.getContentResolver().openFileDescriptor(Store.uri(Store.FILES[0]), "r")) {
                        throw new AssertionError("revoke failed");
                    } catch (SecurityException | FileNotFoundException e) {
                        r.put("newOpenDenied", true).put("newOpenFailure", e.toString());
                    }
                    r.put("heldFdHashAfterRevoke", hash(mapped));
                    // This is a true native session creation from the mapped provider file.
                    // ORT may allocate/parse weights internally; no app-private model file.
                    String ort = OrtBridge.load(mapped);
                    if (ort == null) throw new IOException("ORT session has no inputs");
                    r.put("nativeOrtVersion", ort).put("nativeModelLoaded", true);
                    boolean procfdReadable;
                    try (FileInputStream reopened = new FileInputStream("/proc/self/fd/" + model.getFd())) {
                        procfdReadable = reopened.read() >= 0;
                    } catch (IOException e) {
                        procfdReadable = false;
                        r.put("procfdFailure", e.toString());
                    }
                    r.put("procfdReadable", procfdReadable);
                    if (procfdReadable) {
                    OfflineRecognizerConfig config = new OfflineRecognizerConfig();
                    config.setFeatConfig(new FeatureConfig(16000, 64, 0.0f));
                    config.getModelConfig().getNemo().setModel("/proc/self/fd/" + model.getFd());
                    config.getModelConfig().setTokens("/proc/self/fd/" + tokens.getFd());
                    config.getModelConfig().setNumThreads(2);
                    config.getModelConfig().setProvider("cpu");
                    OfflineRecognizer recognizer = new OfflineRecognizer(null, config);
                    try {
                        OfflineStream stream = recognizer.createStream();
                        try {
                            stream.acceptWaveform(new float[16000], 16000);
                            recognizer.decode(stream);
                            r.put("nativeDecode", recognizer.getResult(stream) != null);
                        } finally { stream.release(); }
                    } finally { recognizer.release(); }
                    }
                    r.put("result", "passed");
                }
            }
        } catch (Throwable e) {
            code = 1;
            try { r.put("error", e.toString()); } catch (Exception ignored) { }
        }
        try { save("result.json", r); } catch (Exception e) { code = 1; }
        Bundle result = new Bundle(); result.putString("report", r.toString()); finish(code, result);
    }
}
