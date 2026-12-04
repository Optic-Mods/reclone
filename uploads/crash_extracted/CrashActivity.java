package io.virtualapp.crash;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Process;
import android.text.TextUtils;
import android.widget.TextView;
import android.widget.Toast;

/**
 * Shows the report that {@link CrashHandler} just built and lets it leave the device.
 *
 * <p>Runs in its own {@code :crash} process (see the manifest) because the process that crashed
 * usually has a dead main looper by the time the report exists.
 *
 * <p>Extends the framework {@link Activity} and uses framework widgets only, with a framework
 * theme. If the crash came from the app's own theme, resources or support libraries, an
 * AppCompat/Material screen could fail for the same reason the app just did.
 */
public class CrashActivity extends Activity {

    static final String EXTRA_REPORT = "io.virtualapp.crash.EXTRA_REPORT";

    private String mReport;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        Intent intent = getIntent();
        mReport = intent == null ? null : intent.getStringExtra(EXTRA_REPORT);
        if (TextUtils.isEmpty(mReport)) {
            // Reached without a handover, e.g. the activity was recreated after being killed in
            // the background. Nothing is stored, so there is nothing to show.
            mReport = getString(R.string.crash_no_report);
        }

        setContentView(R.layout.activity_crash);

        TextView log = findViewById(R.id.crash_log);
        log.setText(mReport);

        findViewById(R.id.crash_copy).setOnClickListener(v -> copy());
        findViewById(R.id.crash_share).setOnClickListener(v -> share());
        findViewById(R.id.crash_dismiss).setOnClickListener(v -> dismiss());
    }

    private void copy() {
        ClipboardManager clipboard =
                (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (clipboard == null) {
            Toast.makeText(this, R.string.crash_copy_failed, Toast.LENGTH_SHORT).show();
            return;
        }
        clipboard.setPrimaryClip(
                ClipData.newPlainText(getString(R.string.crash_share_subject), mReport));
        Toast.makeText(this, R.string.crash_copied, Toast.LENGTH_SHORT).show();
    }

    private void share() {
        Intent intent = new Intent(Intent.ACTION_SEND);
        intent.setType("text/plain");
        intent.putExtra(Intent.EXTRA_SUBJECT, getString(R.string.crash_share_subject));
        intent.putExtra(Intent.EXTRA_TEXT, mReport);
        try {
            startActivity(Intent.createChooser(intent, getString(R.string.crash_share)));
        } catch (Throwable e) {
            Toast.makeText(this, R.string.crash_share_failed, Toast.LENGTH_SHORT).show();
        }
    }

    private void dismiss() {
        finishAndRemoveTask();
        // Only the :crash process: the host app is already gone, and leaving this one resident
        // would keep an empty process alive for no reason.
        Process.killProcess(Process.myPid());
    }
}
