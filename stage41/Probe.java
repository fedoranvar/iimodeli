package org.dom.iimodeli.stage41;
import android.app.Instrumentation;
import android.content.Context;
import android.os.Bundle;
import java.io.File;
import java.nio.file.Files;
import java.util.*;
import org.json.*;
import org.dom.iimodeli.core.*;
import org.dom.iimodeli.sdk.*;

/** Independent UID, real public Hub API, bounded download; never touches consumer apps or network settings. */
public final class Probe extends Instrumentation {
    private Bundle args;
    @Override public void onCreate(Bundle b) { super.onCreate(b); args=b; start(); }
    static void demand(boolean b,String message) { if(!b)throw new AssertionError(message); }
    static DiscoveryQuery query(String text,DiscoverySearch field,String category,String language,String format,int limit) {
        return new DiscoveryQuery(text,field,category,language,format,"","",null,null,DiscoverySort.DOWNLOADS,limit);
    }
    static JSONArray ids(DiscoveryPage<DiscoveredModel> page) { JSONArray a=new JSONArray(); for(DiscoveredModel m:page.getItems()) a.put(m.getRepo()); return a; }
    @Override public void onStart() {
        JSONObject r=new JSONObject(); Bundle result=new Bundle(); int code=0;
        Context c=getTargetContext(); String mode=args.getString("mode","network");
        // Offline is confined to this fixture process: expire its own cache and deny its own HTTP via loopback proxy.
        if(mode.equals("offline")) {
            try {
                for(File file:new File(c.getNoBackupFilesDir(),"discovery").listFiles()) if(file.getName().endsWith(".json")) {
                    JSONObject old=new JSONObject(Files.readString(file.toPath()));old.put("fetchedAt",1);Files.writeString(file.toPath(),old.toString());
                }
                java.net.ProxySelector.setDefault(new java.net.ProxySelector() {
                    @Override public List<java.net.Proxy> select(java.net.URI uri) { return List.of(new java.net.Proxy(java.net.Proxy.Type.HTTP,new java.net.InetSocketAddress("127.0.0.1",9))); }
                    @Override public void connectFailed(java.net.URI u,java.net.SocketAddress a,java.io.IOException e) {}
                });
            } catch(Exception e) {throw new RuntimeException(e);}
        }
        try(HuggingFaceDiscovery hub=new HuggingFaceDiscovery(new File(c.getNoBackupFilesDir(),"discovery").getCanonicalFile().toPath(),"https://huggingface.co",null,(a,o)->null)) {
            r.put("mode",mode).put("uid",android.os.Process.myUid());
            DiscoveryQuery gguf=query("",DiscoverySearch.NAME,"llm","","gguf",2);
            if(mode.equals("network")) {
                for(String category:List.of("stt","tts")) {
                    DiscoveryPage<DiscoveredModel> page=hub.search(query("",DiscoverySearch.NAME,category,"ru","",2),null);
                    demand(!page.getItems().isEmpty(),category+" results empty");
                    for(DiscoveredModel m:page.getItems()) demand(m.getLanguages().contains("ru"),"ru metadata missing");
                    r.put(category,ids(page));
                }
                DiscoveryPage<DiscoveredModel> first=hub.search(gguf,null);
                demand(!first.getItems().isEmpty() && first.getNext()!=null,"GGUF pagination missing");
                DiscoveryPage<DiscoveredModel> second=hub.search(gguf,first.getNext());
                Set<String> initial=new HashSet<>(); for(DiscoveredModel m:first.getItems()) initial.add(m.getRepo());
                demand(!second.getItems().isEmpty() && second.getItems().stream().noneMatch(m->initial.contains(m.getRepo())),"duplicate pages");
                r.put("ggufPage1",ids(first)).put("ggufPage2",ids(second));
                DiscoveryPage<DiscoveredModel> author=hub.search(query("onnx-community",DiscoverySearch.AUTHOR,"vad","","onnx",2),null);
                demand(!author.getItems().isEmpty(),"author search empty"); r.put("author",ids(author));
                DiscoveryPage<DiscoveredModel> full=hub.search(query("Russian speech",DiscoverySearch.DESCRIPTION,"stt","ru","",1),null);
                demand(!full.getItems().isEmpty(),"README search empty");r.put("description",ids(full));
                String repo="onnx-community/silero-vad";
                DiscoveryRepository details=hub.repository(repo,"main").getItems().get(0);
                List<DiscoveryFile> files=hub.files(repo,details.getCommit(),null).getItems();
                demand(!hub.readme(repo,details.getCommit()).getItems().get(0).isEmpty(),"README missing");
                demand(!hub.revisions(repo).getItems().isEmpty(),"refs empty");
                DiscoveryImport imported=hub.importUrl("https://huggingface.co/"+repo+"/resolve/"+details.getCommit()+"/onnx/model_int8.onnx");
                demand("onnx/model_int8.onnx".equals(imported.getFile()),"URL import failed");
                List<DiscoveryFile> selected=new ArrayList<>();
                for(DiscoveryFile f:files) if(List.of("onnx/model_int8.onnx","LICENSE").contains(f.getPath())) selected.add(f);
                demand(selected.size()==2,"multi-file selection");
                demand(DiscoveryCompatibilityCheck.INSTANCE.assess(details,selected,null,null).getState()==DiscoveryCompatibility.UNKNOWN,"format used as proof");
                DownloadPlan plan=hub.plan(details,selected,"vad");
                long size=plan.getEntry().getManifest().getTotalBytes(); demand(size<1024*1024,"download budget");
                StandaloneStorageProvider store=AndroidStore.INSTANCE.open(c);
                try(DownloadEngine engine=AndroidDownloads.create(c,store)) {
                    String id=engine.enqueue(plan,"fixture");engine.start();
                    long deadline=System.currentTimeMillis()+90000; DownloadSnapshot job=null;
                    do { Thread.sleep(100); for(DownloadSnapshot s:engine.snapshots()) if(s.getId().equals(id))job=s; } while(System.currentTimeMillis()<deadline && job.getStatus()!=DownloadStatus.SUCCEEDED && job.getStatus()!=DownloadStatus.FAILED);
                    demand(job.getStatus()==DownloadStatus.SUCCEEDED,"download: "+job.getStatus()+" "+job.getError());
                    demand(store.verify(plan.getEntry().getManifest().getKey())==Integrity.Valid.INSTANCE,"local SHA verification");
                    r.put("downloadBytes",size).put("commit",details.getCommit()).put("files",new String(ManifestCodec.INSTANCE.encode(plan.getEntry().getManifest()))).put("downloadEngineShaVerified",true);
                }
            } else if(mode.equals("offline")) {
                DiscoveryPage<DiscoveredModel> cached=hub.search(gguf,null); demand(cached.getCached() && "NETWORK".equals(cached.getWarning()),"not stale/offline cached");
                StandaloneStorageProvider store=AndroidStore.INSTANCE.open(c);
                demand(!store.installed().isEmpty(),"no local models");
                for(InstalledModel m:store.installed()) demand(store.verify(m.getManifest().getKey())==Integrity.Valid.INSTANCE,"offline local verify");
                r.put("cachedAfterProcessRestart",true).put("models",ids(cached));
                r.put("scope","expired cache + process-only dead proxy + fresh process + local SHA; no phone network settings changed");
            } else if(mode.equals("unavailable")) {
                try(HuggingFaceDiscovery bad=new HuggingFaceDiscovery(new File(c.getNoBackupFilesDir(),"discovery").getCanonicalFile().toPath(),"https://unavailable.invalid",null,(a,o)->null)) {
                    try {bad.search(gguf,null);throw new AssertionError("invalid source succeeded");} catch(Exception e) {r.put("unavailable",e.getMessage());}
                }
                try(HuggingFaceDiscovery mirror=new HuggingFaceDiscovery(new File(c.getNoBackupFilesDir(),"discovery").getCanonicalFile().toPath(),"https://hf-mirror.com",null,(a,o)->null)) {
                    try {r.put("externalMirror",ids(mirror.search(gguf,null)));} catch(Exception e) {r.put("externalMirrorError",e.getMessage());}
                }
                demand(!hub.search(gguf,null).getItems().isEmpty(),"switch back failed");r.put("switchBackToOfficial",true);
            } else throw new AssertionError("unknown mode");
            r.put("pass",true);
        } catch(Throwable e) { code=1; try {r.put("pass",false).put("error",e.toString());} catch(Exception ignored){} }
        try {Files.writeString(new File(c.getFilesDir(),mode+".json").toPath(),r.toString(2));}catch(Exception ignored){}
        result.putString("report",r.toString());finish(code,result);
    }
}
