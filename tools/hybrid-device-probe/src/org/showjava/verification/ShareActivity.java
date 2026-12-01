package org.showjava.verification;

import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.provider.DocumentsContract;

public final class ShareActivity extends Activity {
    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        Uri uri = DocumentsContract.buildDocumentUri(FixtureProvider.AUTHORITY, "fixture");
        Intent share = new Intent(Intent.ACTION_SEND)
            .setType(FixtureProvider.MIME)
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        share.setClipData(ClipData.newRawUri(FixtureProvider.NAME, uri));
        startActivity(Intent.createChooser(share, "Share hybrid fixture"));
        finish();
    }
}
