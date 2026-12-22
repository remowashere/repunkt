package com.repunkt.phone;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.widget.Toast;

/**
 * ACTION_CALL from another app (which must itself hold CALL_PHONE). Places the call and closes.
 * An emergency number is never dialled on someone else's behalf: the dialer opens pre-filled and the
 * user presses Call themselves.
 */
public class CallActivity extends Activity {
    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        Uri u = getIntent().getData();
        String err;
        if (u != null && "voicemail".equals(u.getScheme())) {
            err = Dial.voicemail(this);
        } else {
            String number = u == null ? "" : u.getSchemeSpecificPart();
            if (number == null || number.isEmpty() || Dial.isEmergency(number)) {
                startActivity(new Intent(Intent.ACTION_DIAL, u, this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                err = null;
            } else {
                err = Dial.call(this, number);
            }
        }
        if (err != null) Toast.makeText(this, err, Toast.LENGTH_LONG).show();
        finish();
    }
}
