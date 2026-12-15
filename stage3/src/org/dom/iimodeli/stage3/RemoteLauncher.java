package org.dom.iimodeli.stage3;
import android.app.*;
import android.os.*;
import android.widget.*;
import org.dom.iimodeli.sdk.*;
/** Fixture-only UI invokes production read/download consent. */
public final class RemoteLauncher extends Activity {
    @Override public void onCreate(Bundle b) {
        super.onCreate(b);
        TextView text=new TextView(this); text.setText("Stage3 remote consent"); setContentView(text);
        new Thread(()-> {
            try(SharedModels sdk=Probe.connect(this)) {
                PendingIntent consent="download".equals(getIntent().getStringExtra("kind")) ? sdk.requestDownload(Probe.publicPlan(this)) : sdk.requestAccess();
                runOnUiThread(()-> {try {startIntentSenderForResult(consent.getIntentSender(),1,null,0,0,0);}catch(Exception e){text.setText(e.toString());}});
            }catch(Exception e){runOnUiThread(()->text.setText(e.toString()));}
        }).start();
    }
}
