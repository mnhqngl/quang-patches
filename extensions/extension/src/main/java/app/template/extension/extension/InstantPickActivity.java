package app.template.extension.extension;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.util.Log;
import android.widget.Toast;

/** Transparent picker screen used by the Instants/QuickSnap shutter hook. */
public final class InstantPickActivity extends Activity {
    private static final int PICK = 1;
    private boolean answered;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (state != null) return;
        try {
            Intent pick = InstantGallery.pickIntent(this);
            if (pick == null) {
                give("Không tìm thấy thư viện ảnh");
                return;
            }
            startActivityForResult(pick, PICK);
        } catch (ActivityNotFoundException error) {
            give("Không tìm thấy thư viện ảnh");
        } catch (RuntimeException error) {
            Log.e("MessengerAmdGallery", "Can't open gallery app", error);
            give("Không mở được thư viện ảnh");
        }
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode != PICK || answered) return;
        answered = true;
        Uri photo = resultCode == RESULT_OK ? first(data) : null;
        if (photo == null) {
            InstantGallery.canceled();
            finish();
            return;
        }
        InstantGallery.picked(getApplicationContext(), photo, this::finish);
    }

    @Override protected void onDestroy() {
        if (!answered && isFinishing()) {
            answered = true;
            InstantGallery.canceled();
        }
        super.onDestroy();
    }

    static Uri first(Intent data) {
        if (data == null) return null;
        if (data.getData() != null) return data.getData();
        ClipData clip = data.getClipData();
        return clip != null && clip.getItemCount() > 0 ? clip.getItemAt(0).getUri() : null;
    }

    private void give(String message) {
        answered = true;
        InstantGallery.canceled();
        Toast.makeText(this, message, Toast.LENGTH_LONG).show();
        finish();
    }
}
