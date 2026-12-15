package org.dom.iimodeli.stage2;

import android.app.*;
import android.content.*;
import android.content.pm.*;
import android.os.*;
import android.system.*;
import java.io.*;
import java.nio.*;
import java.nio.channels.*;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import org.json.*;
import org.dom.iimodeli.core.*;
import org.dom.iimodeli.provider.*;
import org.dom.iimodeli.sdk.*;
import org.dom.iimodeli.poc.OrtBridge;

public final class Probe extends Instrumentation {
    private Bundle args;
    static final String HOST = "org.dom.iimodeli.stage2.host";
    @Override public void onCreate(Bundle b) { super.onCreate(b); args = b; start(); }
    static Set<String> signers(Context c) throws Exception {
        android.content.pm.Signature[] sigs = c.getPackageManager().getPackageInfo(c.getPackageName(), PackageManager.GET_SIGNING_CERTIFICATES).signingInfo.getApkContentsSigners();
        Set<String> result = new HashSet<>();
        for (android.content.pm.Signature sig : sigs) result.add(hex(MessageDigest.getInstance("SHA-256").digest(sig.toByteArray())));
        return result;
    }
    static SharedModels connect(Context c) throws Exception { return SharedModels.Companion.connect(c, Set.of(new String(c.getAssets().open("host-signer.txt").readAllBytes()).trim()), HOST, 5000); }
    static String hex(byte[] b) { StringBuilder out = new StringBuilder(); for (byte x : b) out.append(String.format("%02x", x)); return out.toString(); }
    static String hash(ByteBuffer b) throws Exception { MessageDigest d = MessageDigest.getInstance("SHA-256"); d.update(b.duplicate()); return hex(d.digest()); }
    private void save(String name, JSONObject value) throws Exception { Files.writeString(new File(getTargetContext().getFilesDir(), name).toPath(), value.toString()); }
    static Bundle call(SharedModels sdk, String op, String... pairs) {
        return sdk.command(op, b -> { for (int i=0;i<pairs.length;i+=2) b.putString(pairs[i], pairs[i+1]); return kotlin.Unit.INSTANCE; });
    }
    static String expected(String code, Checked action) throws Exception {
        try { action.run(); throw new AssertionError("Expected " + code); }
        catch (SdkException e) { if (!code.equals(e.getCode())) throw e; return e.getCode(); }
    }
    interface Checked { void run() throws Exception; }
    @Override public void onStart() {
        JSONObject r = new JSONObject(); int status = 0;
        try {
            Context c = getTargetContext(); String mode = args.getString("mode", "check");
            r.put("mode", mode).put("uid", android.os.Process.myUid()).put("internetDenied", c.checkSelfPermission("android.permission.INTERNET") == PackageManager.PERMISSION_DENIED);
            if (mode.equals("import")) {
                ProviderStore store = ProviderStore.Companion.get(c);
                byte[] json = c.getAssets().open("bundled-v1.json").readAllBytes();
                ModelManifest model = CatalogCodec.INSTANCE.parse(json).getModels().get(0);
                Map<String, kotlin.jvm.functions.Function0<InputStream>> files = new HashMap<>();
                for (ModelFile f : model.getFiles()) files.put(f.getPath(), () -> { try { return new FileInputStream(new File(c.getFilesDir(), "input/"+f.getPath())); } catch (IOException e) { throw new RuntimeException(e); } });
                InstalledModel installed = store.importLocal(new CatalogEntry(model, new CatalogOrigin("bundled", "org.dom", SourceTrust.BUNDLED)), files);
                r.put("snapshot", installed.getManifestSha256()).put("integrity", store.verify(model.getKey()).toString());
            } else if (mode.equals("state") || mode.equals("revoke") || mode.equals("forget")) {
                ProviderStore store = ProviderStore.Companion.get(c);
                if (mode.equals("revoke")) store.revoke(args.getString("package"));
                if (mode.equals("forget")) {
                    try { store.forget(args.getString("snapshot")); r.put("forgotten", true); }
                    catch (SdkException e) { r.put("forgetError", e.getCode()); }
                }
                Bundle d = store.diagnostics();
                r.put("leases", d.getInt("leases")).put("live", d.getInt("live")).put("approved", d.getInt("approved")).put("healthy", d.getBoolean("healthy"));
            } else if (mode.equals("standalone")) {
                r.put("missingHost", expected("HOST_UNAVAILABLE", () -> SharedModels.Companion.connect(c, signers(c), "org.dom.iimodeli.notinstalled", 1000)));
                StandaloneModels sdk = new StandaloneModels(c);
                String manifest = "{\"schemaVersion\":1,\"key\":{\"publisher\":\"user.test\",\"modelId\":\"tiny\",\"version\":\"1\",\"variant\":\"f32\"},\"name\":\"tiny\",\"description\":\"fixture\",\"category\":\"stt\",\"family\":\"test\",\"versionOrder\":1,\"revision\":\"fixture\",\"languages\":[\"ru\"],\"license\":{\"id\":\"MIT\"},\"format\":\"bin\",\"quantization\":\"f32\",\"files\":[{\"path\":\"data.bin\",\"size\":3,\"sha256\":\"ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad\",\"role\":\"weights\"}],\"availability\":\"INSTALLABLE\"}";
                ModelManifest m = ManifestCodec.INSTANCE.parse(manifest.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                if (sdk.getCore().installed().isEmpty()) sdk.importLocal(new CatalogEntry(m, new CatalogOrigin("fixture", "user.test", SourceTrust.USER)), Map.of("data.bin", () -> new ByteArrayInputStream(new byte[]{97,98,99})));
                try (ModelFileHandle h = sdk.open(m.getKey(), "data.bin")) { r.put("standaloneSize", h.getSize()).put("data", Os.pread(h.getDescriptor().getFileDescriptor(), new byte[3], 0, 3, 0)); }
                r.put("integrity", sdk.getCore().verify(m.getKey()).toString());
                Path root = new File(c.getNoBackupFilesDir(), "models").getCanonicalFile().toPath();
                Path part = root.resolve("staging/"+UUID.randomUUID()+".part");
                Files.write(part, new byte[]{1,2}); Files.writeString(root.resolve("installed.json.pending"), "interrupted");
                StandaloneModels reopened = new StandaloneModels(c);
                r.put("recovered", !Files.exists(part) && !Files.exists(root.resolve("installed.json.pending")) && reopened.models().size()==1);
                byte[] committed = Files.readAllBytes(root.resolve("installed.json"));
                try {
                    Files.writeString(root.resolve("installed.json"), "{}");
                    try { new StandaloneModels(c); throw new AssertionError("corrupt metadata accepted"); }
                    catch (Exception e) { if (!(e instanceof CoreException) || ((CoreException)e).getCode()!=ErrorCode.CORRUPT_METADATA) throw e; r.put("corruptMetadataRejected",true); }
                } finally { Files.write(root.resolve("installed.json"),committed); }

            } else {
                try (SharedModels sdk = connect(c)) {
                    r.put("hello", call(sdk, "hello").getInt("maxVersion"));
                    if (mode.equals("check")) {
                        r.put("denied", expected("PERMISSION_DENIED", () -> sdk.list(0)));
                        r.put("spoof", expected("PERMISSION_DENIED", () -> call(sdk,"hello","package",HOST)));
                        r.put("wrongHostSigner", expected("HOST_IDENTITY_MISMATCH", () -> SharedModels.Companion.connect(c, Set.of("0".repeat(64)), HOST, 1000)));
                        r.put("wrongVersion", expected("PROTOCOL_UNSUPPORTED", () -> sdk.command("hello", b -> { b.putInt("version", 99); return kotlin.Unit.INSTANCE; })));
                    } else if (mode.equals("stolen")) {
                        try { c.getContentResolver().openFileDescriptor(android.net.Uri.parse(args.getString("uri")),"r"); throw new AssertionError("foreign grant accepted"); }
                        catch (SecurityException | FileNotFoundException e) { r.put("foreignLeaseDenied",true); }
                    } else if (mode.equals("list")) {
                        r.put("snapshots", new JSONArray(sdk.list(0).getStringArrayList("snapshots")));
                    } else if (mode.equals("release")) {
                        call(sdk, "release", "lease", args.getString("lease")); r.put("released", true);
                    } else if (mode.equals("hold")) {
                        String snapshot = sdk.list(0).getStringArrayList("snapshots").get(0);
                        // Real SDK handle, plus a raw lease to test direct provider enforcement.
                        List<ModelManifest> models = sdk.models();
                        r.put("modelCount",models.size());
                        ModelFileHandle h = sdk.open(models.get(0).getKey(), "model.int8.onnx");
                        Bundle raw = call(sdk,"acquire","snapshot",snapshot,"path","tokens.txt");
                        android.net.Uri uri = android.net.Uri.parse(raw.getString("uri"));
                        r.put("snapshot", snapshot).put("modelLease", h.getLeaseToken()).put("lease", raw.getString("lease")).put("uri", uri.toString());
                        var stat = Os.fstat(h.getDescriptor().getFileDescriptor());
                        r.put("dev", stat.st_dev).put("ino", stat.st_ino).put("size", stat.st_size);
                        boolean writeDenied = false;
                        try { Os.pwrite(h.getDescriptor().getFileDescriptor(), new byte[]{0}, 0, 1, 0); } catch (ErrnoException e) { writeDenied = e.errno == OsConstants.EBADF; }
                        if (!writeDenied) throw new AssertionError("FD writable");
                        r.put("writeDenied",true);
                        try { c.getContentResolver().openFileDescriptor(uri,"rw"); throw new AssertionError("write grant"); } catch (SecurityException | FileNotFoundException e) { r.put("writeOpenDenied",true); }
                        try { c.getContentResolver().call(uri,"hello",null,null); throw new AssertionError("unguarded call"); } catch (SecurityException e) { r.put("providerCallDenied",true); }
                        ByteBuffer mapped = NativeMapping.map(h.getDescriptor().getFd(),h.getSize());
                        if (mapped == null) throw new IOException("mmap failed");
                        r.put("sha256",hash(mapped));
                        save("ready.json",r);
                        long deadline = SystemClock.elapsedRealtime()+600000;
                        String previous = "";
                        while (SystemClock.elapsedRealtime()<deadline) {
                            File command = new File(c.getFilesDir(),"command");
                            String action = command.exists()?Files.readString(command.toPath()).trim():"";
                            if (!action.isEmpty() && !action.equals(previous)) {
                                previous=action;
                                if (action.equals("finish")) break;
                                JSONObject step=new JSONObject().put("action",action).put("heldHash",hash(mapped));
                                if (action.equals("native")) step.put("ort",OrtBridge.load(mapped));
                                if (action.equals("revoke") || action.equals("restart")) {
                                    try { c.getContentResolver().openFileDescriptor(uri,"r"); throw new AssertionError("new open survived"); } catch (SecurityException | FileNotFoundException e) { step.put("newOpenDenied",true); }
                                    if (action.equals("revoke")) step.put("newAcquire",expected("PERMISSION_DENIED",()->sdk.open(snapshot,"model.int8.onnx")));
                                }
                                save(action+".json",step);
                            }
                            Thread.sleep(100);
                        }
                        NativeMapping.unmap(mapped); h.close(); h.close(); sdk.releaseLease(raw.getString("lease")); sdk.releaseLease(raw.getString("lease"));
                        r.put("released",true);
                    }
                }
            }
            r.put("result","passed");
        } catch (Throwable e) { status=1; try { r.put("error",e.toString()); StringWriter sw=new StringWriter(); e.printStackTrace(new PrintWriter(sw)); r.put("stack",sw.toString()); } catch(Exception ignored){} }
        try { save("result.json",r); } catch(Exception e){status=1;}
        Bundle result=new Bundle(); result.putString("report",r.toString()); finish(status,result);
    }
}
