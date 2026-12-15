package org.dom.iimodeli.stage3;
import android.app.*;
import android.content.*;
import android.os.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import org.json.*;
import org.dom.iimodeli.core.*;
import org.dom.iimodeli.sdk.*;
import org.dom.iimodeli.provider.*;
public final class Probe extends Instrumentation {
    static final String HOST="org.dom.iimodeli.stage3.host";
    static SharedModels connect(Context c) throws Exception {
        return SharedModels.Companion.connect(c,Set.of(new String(c.getAssets().open("host-signer.txt").readAllBytes()).trim()),HOST,5000);
    }
    static DownloadPlan publicPlan(Context c) throws Exception {
        return DownloadPlanCodec.INSTANCE.parse(new String(c.getAssets().open("plan.json").readAllBytes()).replace("http://127.0.0.1:18763/cut","https://127.0.0.1:18763/cut").getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }
    interface Checked { void run() throws Exception; }
    static void denied(String code,Checked action) throws Exception {
        try {action.run(); throw new AssertionError("Expected "+code);} catch(SdkException e){demand(code.equals(e.getCode()),e.toString());}
    }
    private Bundle args;
    @Override public void onCreate(Bundle b) { super.onCreate(b); args=b; start(); }
    static void demand(boolean b, String s) { if (!b) throw new AssertionError(s); }
    @Override public void onStart() {
        Bundle result = new Bundle(); JSONObject r = new JSONObject(); int code=0;
        try {
            Context c=getTargetContext(); String mode=args.getString("mode", "state");
            DownloadEngine e=((App)c.getApplicationContext()).downloadEngine();
            r.put("mode",mode).put("uid",android.os.Process.myUid()).put("pid",android.os.Process.myPid());
            if (mode.equals("enqueue")) {
                DownloadPlan p=DownloadPlanCodec.INSTANCE.parse(c.getAssets().open("plan.json").readAllBytes());
                String id=e.enqueue(p,"fixture"); r.put("id",id);
                Files.writeString(new File(c.getFilesDir(),"job.txt").toPath(),id);
            } else if (mode.equals("pause") || mode.equals("resume") || mode.equals("cancel")) {
                String id=Files.readString(new File(c.getFilesDir(),"job.txt").toPath());
                if (mode.equals("pause")) e.pause(id);
                if (mode.equals("resume")) e.resume(id);
                if (mode.equals("cancel")) e.cancel(id);
            } else if (mode.equals("remote-security")) {
                try(SharedModels sdk=connect(c)) {
                    demand(sdk.downloads(0).isEmpty(),"owner download leaked");
                    String other="00000000-0000-0000-0000-000000000001";
                    denied("PERMISSION_DENIED",()->sdk.pauseDownload(other));
                    denied("PERMISSION_DENIED",()->sdk.cancelDownload(other));
                    denied("PERMISSION_DENIED",()->sdk.requestResumeDownload(other));
                    String raw=new String(DownloadPlanCodec.INSTANCE.encode(publicPlan(c)));
                    denied("PERMISSION_DENIED",()->sdk.requestDownload(DownloadPlanCodec.INSTANCE.parse(raw.replace("\"kind\":\"HTTPS\"","\"kind\":\"LOCAL\"").getBytes())));
                    denied("PERMISSION_DENIED",()->sdk.requestDownload(DownloadPlanCodec.INSTANCE.parse(raw.replace("\"credentialRef\":null","\"credentialRef\":\"host-secret\"").getBytes())));
                    denied("TRUST_VIOLATION",()->sdk.requestDownload(DownloadPlanCodec.INSTANCE.parse(raw.replace("user.stage3","org.dom").replace("\"trust\":\"USER\"","\"trust\":\"BUNDLED\"").getBytes())));
                    demand(sdk.requestDownload(publicPlan(c))!=null,"download consent missing");
                    demand(sdk.downloads(0).isEmpty(),"read grant started network");
                    r.put("remoteDenialsAndSeparateConsent",true);
                }
            } else if (mode.equals("reset")) {
                demand(!e.hasRunnableJobs(),"reset while downloading");
                DownloadPlan p=DownloadPlanCodec.INSTANCE.parse(c.getAssets().open("plan.json").readAllBytes());
                ModelKey key=p.getEntry().getManifest().getKey();
                if(c.getPackageName().endsWith(".host")) {
                    StringBuilder hash=new StringBuilder();
                    for(byte b:java.security.MessageDigest.getInstance("SHA-256").digest(ManifestCodec.INSTANCE.encode(p.getEntry().getManifest()))) hash.append(String.format("%02x",b));
                    ProviderStore store=ProviderStore.Companion.get(c);
                    store.forget(hash.toString());
                    r.put("deleted",store.collectUnused().getDeletedBlobs());
                } else {
                    StandaloneStorageProvider store=AndroidStore.INSTANCE.open(c);
                    store.forget(key); r.put("deleted",store.collectUnused(Set.of()).getDeletedBlobs());
                }
                for(DownloadSnapshot job:e.snapshots()) e.prune(job.getId());
            } else if (mode.equals("credentials")) {
                AndroidDownloadCredentials vault=new AndroidDownloadCredentials(c);
                vault.set("fixture","https://example.com","fixture-value-Stage3");
                demand("fixture-value-Stage3".equals(vault.token("fixture","https://example.com:443")),"decrypt");
                demand(vault.token("fixture","https://other.example:443")==null,"scope");
                for (File f:new File(c.getNoBackupFilesDir(),"download-credentials").listFiles())
                    demand(!Files.readString(f.toPath()).contains("fixture-value-Stage3"),"plaintext persisted");
                vault.remove("fixture"); r.put("encryptedScoped",true);
            } else if (mode.equals("verify")) {
                DownloadPlan p=DownloadPlanCodec.INSTANCE.parse(c.getAssets().open("plan.json").readAllBytes());
                Integrity integrity=c.getPackageName().endsWith(".host") ? ProviderStore.Companion.get(c).verify(p.getEntry().getManifest().getKey()) : AndroidStore.INSTANCE.open(c).verify(p.getEntry().getManifest().getKey());
                demand(integrity==Integrity.Valid.INSTANCE,"integrity: "+integrity); r.put("integrity",integrity.toString());
                demand(new File(c.getNoBackupFilesDir(),"downloads/parts").list().length==0,"part cleanup");
                demand(new File(c.getNoBackupFilesDir(),"downloads/unpack").list().length==0,"unpack cleanup");
                r.put("cleanup",true);
            } else if (mode.equals("gc")) {
                StandaloneModels sdk=new StandaloneModels(c);
                DownloadPlan p=DownloadPlanCodec.INSTANCE.parse(c.getAssets().open("plan.json").readAllBytes());
                ModelKey key=p.getEntry().getManifest().getKey();
                try(ModelFileHandle h=sdk.open(key,"data.bin")) {
                    java.nio.MappedByteBuffer mapped=new FileInputStream(h.getDescriptor().getFileDescriptor()).getChannel().map(java.nio.channels.FileChannel.MapMode.READ_ONLY,0,h.getSize());
                    sdk.getCore().forget(key);
                    CollectionResult gc=sdk.getCore().collectUnused(Set.of());
                    demand(gc.getRetainedExposedBytes()>0 && gc.getDeletedBlobs()==0,"FD retention");
                    demand(h.getDescriptor().getStatSize()==p.getArtifacts().get(0).getSize(),"FD size");
                    byte[] digest=java.security.MessageDigest.getInstance("SHA-256").digest(read(mapped));
                    StringBuilder hex=new StringBuilder(); for(byte b:digest) hex.append(String.format("%02x",b));
                    demand(hex.toString().equals(p.getArtifacts().get(0).getSha256()),"mmap after GC");
                }
                demand(sdk.getCore().collectUnused(Set.of()).getDeletedBlobs()==0,"closed exposure retention");
                String manifest=new String(ManifestCodec.INSTANCE.encode(p.getEntry().getManifest())).replace(p.getEntry().getManifest().getFiles().get(0).getSha256(),"ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad").replace("1048576","3").replace("\"version\":\"1\"","\"version\":\"orphan\"");
                ModelManifest orphan=ManifestCodec.INSTANCE.parse(manifest.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                sdk.importLocal(new CatalogEntry(orphan,p.getEntry().getOrigin()), Map.of("data.bin",()->new ByteArrayInputStream(new byte[]{97,98,99})));
                sdk.getCore().forget(orphan.getKey());
                demand(sdk.getCore().collectUnused(Set.of()).getDeletedBlobs()==1,"unexposed orphan deletion");
                r.put("retainsExposedDeletesOrphan",true);
            }
            r.put("jobs",new JSONArray(new String(DownloadSnapshotsCodec.INSTANCE.encode(e.snapshots()))));
            r.put("runnable",e.hasRunnableJobs());
        } catch(Throwable t) {code=1; try {r.put("error",t.toString());} catch(Exception ignored){} }
        result.putString("result",r.toString()); finish(code,result);
    }
    static byte[] read(java.nio.ByteBuffer buffer) { byte[] bytes=new byte[buffer.remaining()]; buffer.get(bytes); return bytes; }
}
