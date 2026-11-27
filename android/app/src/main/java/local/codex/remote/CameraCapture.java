package local.codex.remote;

import android.Manifest;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.provider.MediaStore;

import androidx.core.content.FileProvider;

import java.io.File;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

public final class CameraCapture {
    private static final String PENDING_FILE = "pending-file";
    private static final String URI_DIRECTORY = "capture";
    private static final Pattern CAPTURE_NAME = Pattern.compile("capture-[0-9]+\\.jpg");
    private static final int CAMERA_GRANT = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
    private static final long EXPIRE_AFTER = TimeUnit.DAYS.toMillis(1);

    private final Activity activity;
    private final SharedPreferences preferences;
    private final String authority;
    private final File directory;

    CameraCapture(Activity activity) {
        this.activity = activity;
        preferences = activity.getSharedPreferences("camera-capture", Context.MODE_PRIVATE);
        authority = activity.getPackageName() + ".camera-capture";
        directory = new File(activity.getCacheDir(), "camera-captures");
    }

    boolean launch(int requestCode) {
        // The QR scanner already declares CAMERA. Android also checks it for capture intents in this app.
        if (activity.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            activity.requestPermissions(new String[]{Manifest.permission.CAMERA}, requestCode);
            return true;
        }
        return launchCamera(requestCode);
    }

    boolean onPermissionResult(int requestCode, int[] grantResults) {
        return grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED && launchCamera(requestCode);
    }

    private boolean launchCamera(int requestCode) {
        resolve(false);
        pruneExpired();
        if (!directory.isDirectory() && !directory.mkdirs()) return false;
        File target = null;
        Uri uri = null;
        try {
            target = File.createTempFile("capture-", ".jpg", directory);
            uri = FileProvider.getUriForFile(activity, authority, target);
            if (!preferences.edit().putString(PENDING_FILE, target.getName()).commit()) {
                target.delete();
                return false;
            }
            Intent capture = new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
            capture.putExtra(MediaStore.EXTRA_OUTPUT, uri);
            capture.setClipData(ClipData.newRawUri("camera-photo", uri));
            capture.addFlags(CAMERA_GRANT);
            activity.startActivityForResult(capture, requestCode);
            return true;
        } catch (ActivityNotFoundException | IOException | IllegalArgumentException | SecurityException unavailable) {
            preferences.edit().remove(PENDING_FILE).apply();
            if (uri != null) activity.revokeUriPermission(uri, CAMERA_GRANT);
            if (target != null) target.delete();
            return false;
        }
    }

    Uri resolve(boolean accepted) {
        String name = preferences.getString(PENDING_FILE, "");
        preferences.edit().remove(PENDING_FILE).apply();
        if (!CAPTURE_NAME.matcher(name).matches()) return null;
        File target = new File(directory, name);
        Uri uri = FileProvider.getUriForFile(activity, authority, target);
        activity.revokeUriPermission(uri, CAMERA_GRANT);
        if (accepted && target.isFile() && target.length() > 0) return uri;
        target.delete();
        return null;
    }

    void cleanup(Uri uri) {
        if (uri == null || !"content".equals(uri.getScheme()) || !authority.equals(uri.getAuthority())) return;
        List<String> path = uri.getPathSegments();
        if (path.size() == 2 && URI_DIRECTORY.equals(path.get(0)) && CAPTURE_NAME.matcher(path.get(1)).matches()) {
            new File(directory, path.get(1)).delete();
        }
    }

    private void pruneExpired() {
        long oldest = System.currentTimeMillis() - EXPIRE_AFTER;
        File[] expired = directory.listFiles(file -> CAPTURE_NAME.matcher(file.getName()).matches() && file.lastModified() < oldest);
        if (expired != null) for (File file : expired) file.delete();
    }

    public static final class ImageFileProvider extends FileProvider {}
}
