package org.dom.iimodeli.stage2;
import android.app.*;
import android.os.*;
import android.widget.*;
import org.dom.iimodeli.sdk.*;

/** Test UI drives the production consent flow, never a hidden approval endpoint. */
public final class Launcher extends Activity {
    @Override public void onCreate(Bundle b) {
        super.onCreate(b);
        TextView text = new TextView(this); text.setText("Stage2: запрос согласия"); setContentView(text);
        new Thread(() -> {
            try {
                SharedModels sdk = Probe.connect(this);
                PendingIntent consent = sdk.requestAccess();
                runOnUiThread(() -> {
                    try { startIntentSenderForResult(consent.getIntentSender(), 1, null, 0, 0, 0); }
                    catch (Exception e) { text.setText(e.toString()); }
                });
            } catch (Exception e) { runOnUiThread(() -> text.setText(e.toString())); }
        }).start();
    }
}
