package io.reclone.crash;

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

import io.reclone.app.R;

/**
 * Shows the report built by {@link CrashHandler} in its own {@code :crash} process.
 *
 * <p>Extends the framework Activity and uses framework widgets/theme only, so it can still
 * inflate when ReClone's own theme, resources or support libraries caused the crash.
 */
public class CrashActivity extends Activity {

    static final String EXTRA_REPORT = "io.reclone.crash.EXTRA_REPORT";

    private String mReport;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        Intent intent = getIntent();
        mReport = intent == null ? null : intent.getStringExtra(EXTRA_REPORT);
        if (TextUtils.isEmpty(mReport)) {
            // Recreated without a handover; nothing is persisted, so nothing to show.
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
        Process.killProcess(Process.myPid());
    }
}
