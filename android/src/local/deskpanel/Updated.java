package local.deskpanel;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Brings the panel back after the app was updated, which closes it. */
public final class Updated extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        context.startActivity(new Intent(context, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    }
}
