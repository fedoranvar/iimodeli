package org.dom.iimodeli.stage3;
import android.app.Application;
import org.dom.iimodeli.core.*;
import org.dom.iimodeli.sdk.*;
import org.dom.iimodeli.provider.ProviderStore;
public final class App extends Application implements DownloadOwner {
    private DownloadEngine engine;
    @Override public synchronized DownloadEngine downloadEngine() {
        if (engine == null || engine.isClosed()) {
            DownloadPolicy policy = new DownloadPolicy(2, 5, 200, 2000, 5000, 5000, 32L*1024*1024, 1024*1024, true, 200, 2048);
            engine = getPackageName().endsWith(".host") ? ProviderStore.Companion.get(this).downloads(policy) : AndroidDownloads.create(this, AndroidStore.INSTANCE.open(this), policy);
        }
        return engine;
    }
}
