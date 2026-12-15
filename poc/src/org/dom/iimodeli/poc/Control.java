package org.dom.iimodeli.poc;

import android.content.*;
import android.system.Os;
import org.json.JSONObject;

/** Shell-triggered fixture control. Must never ship in the production app. */
public final class Control extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent i) {
        JSONObject r = new JSONObject();
        try {
            String command = i.getStringExtra("command");
            synchronized (Store.class) {
                r.put("command", command).put("openHandles", Store.openHandles);
                if ("grant".equals(command) || "revoke".equals(command)) {
                    for (String p : new String[]{"org.dom.iimodeli.poc.a", "org.dom.iimodeli.poc.b"})
                        for (String f : Store.FILES) {
                            if ("grant".equals(command)) c.grantUriPermission(p, Store.uri(f), Intent.FLAG_GRANT_READ_URI_PERMISSION);
                            else c.revokeUriPermission(p, Store.uri(f), Intent.FLAG_GRANT_READ_URI_PERMISSION);
                        }
                } else if ("delete".equals(command)) {
                    if (Store.openHandles != 0) r.put("result", "busy");
                    else {
                        boolean deleted = true;
                        for (String f : Store.FILES) deleted &= Store.file(c, f).delete();
                        r.put("result", deleted ? "deleted" : "missing");
                    }
                } else if ("stat".equals(command)) {
                    var s = Os.stat(Store.file(c, Store.FILES[0]).getPath());
                    r.put("uid", android.os.Process.myUid()).put("dev", s.st_dev).put("ino", s.st_ino).put("size", s.st_size);
                } else throw new IllegalArgumentException("unknown command");
            }
            setResultCode(0); setResultData(r.toString());
        } catch (Exception e) { setResultCode(1); setResultData(e.toString()); }
    }
}
