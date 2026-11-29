package com.akuma.draftingspace;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ContentValues;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.provider.Settings;
import java.net.HttpURLConnection;
import java.net.URL;
import android.provider.OpenableColumns;
import android.database.Cursor;
import org.json.JSONObject;
import java.io.InputStream;
import java.io.ByteArrayOutputStream;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import androidx.core.content.FileProvider;
import androidx.webkit.WebViewAssetLoader;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Drafting Space for Android: the same app as the web version, bundled offline.
 * Pages are served from https://appassets.androidplatform.net/app/ so storage,
 * modules and workers behave like a normal website. It only goes online to check
 * GitHub for a newer version of itself (and download it when you tap Update).
 */
public class MainActivity extends Activity {
    private static final String HOME = "https://appassets.androidplatform.net/app/index.html";
    private static final int REQ_FILES = 41;
    private static final int REQ_CAMERA = 42;

    private WebView web;
    private ValueCallback<Uri[]> fileCallback;
    private Uri cameraUri;
    private String pendingShare;
    private String pendingText;
    private boolean pageReady = false;
    private File pendingApk;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        web = new WebView(this);
        web.setBackgroundColor(Color.parseColor("#111113"));
        setContentView(web);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(true);
        s.setTextZoom(100);
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        s.setMediaPlaybackRequiresUserGesture(true);

        final WebViewAssetLoader.AssetsPathHandler assets = new WebViewAssetLoader.AssetsPathHandler(this);
        final WebViewAssetLoader loader = new WebViewAssetLoader.Builder()
                .addPathHandler("/app/", path -> assets.handle("app/" + path))
                .build();

        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                WebResourceResponse r = loader.shouldInterceptRequest(request.getUrl());
                if (r != null && request.getUrl().getPath() != null && request.getUrl().getPath().endsWith(".js")) {
                    r.setMimeType("text/javascript");
                }
                return r;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                pageReady = true;
                flushShare();
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri u = request.getUrl();
                if ("appassets.androidplatform.net".equals(u.getHost())) return false;
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, u));
                } catch (Exception ignored) {
                }
                return true;
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
                if (fileCallback != null) fileCallback.onReceiveValue(null);
                fileCallback = callback;
                List<String> accept = new ArrayList<>(Arrays.asList(params.getAcceptTypes()));
                String joined = String.join(",", accept).toLowerCase();
                boolean images = joined.contains("image/");
                boolean pdf = joined.contains("pdf");
                boolean anyFile = joined.contains(".psd") || joined.contains(".drafting") || joined.contains(".ora");
                boolean multiple = params.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE;

                if (params.isCaptureEnabled() && images && openCamera()) return true;

                Intent pick = new Intent(Intent.ACTION_GET_CONTENT);
                pick.addCategory(Intent.CATEGORY_OPENABLE);
                pick.setType(anyFile ? "*/*" : images ? "image/*" : pdf ? "application/pdf" : "*/*");
                if (multiple) pick.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                try {
                    startActivityForResult(Intent.createChooser(pick, "Choose a file"), REQ_FILES);
                } catch (ActivityNotFoundException e) {
                    fileCallback = null;
                    return false;
                }
                return true;
            }
        });

        web.addJavascriptInterface(new Bridge(), "AndroidBridge");

        if (savedInstanceState != null) web.restoreState(savedInstanceState);
        else web.loadUrl(HOME);
        handleShare(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleShare(intent);
    }

    /** Art shared from another app (ibisPaint, Gallery, Files…) or opened with Drafting Space. */
    private void handleShare(Intent in) {
        if (in == null || in.getAction() == null) return;
        final List<Uri> uris = new ArrayList<>();
        String a = in.getAction();
        try {
            if (Intent.ACTION_SEND.equals(a)) {
                Uri u = in.getParcelableExtra(Intent.EXTRA_STREAM);
                if (u != null) uris.add(u);
                else {
                    String t = in.getStringExtra(Intent.EXTRA_TEXT);
                    if (t != null && t.contains("http")) {
                        in.setAction(null);
                        pendingText = t;
                        flushShare();
                        return;
                    }
                }
            } else if (Intent.ACTION_SEND_MULTIPLE.equals(a)) {
                ArrayList<Uri> l = in.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
                if (l != null) uris.addAll(l);
            } else if (Intent.ACTION_VIEW.equals(a) && in.getData() != null) {
                uris.add(in.getData());
            }
        } catch (Exception ignored) {
        }
        in.setAction(null);
        if (uris.isEmpty()) return;
        toast("Opening in Drafting Space…");
        new Thread(() -> {
            StringBuilder sb = new StringBuilder("[");
            for (Uri u : uris) {
                try {
                    String name = "Shared file";
                    try (Cursor c = getContentResolver().query(u, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
                        if (c != null && c.moveToFirst() && !c.isNull(0)) name = c.getString(0);
                    } catch (Exception ignored) {
                    }
                    String type = getContentResolver().getType(u);
                    ByteArrayOutputStream bos = new ByteArrayOutputStream();
                    try (InputStream is = getContentResolver().openInputStream(u)) {
                        if (is == null) continue;
                        byte[] buf = new byte[65536];
                        int n;
                        while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
                    }
                    if (sb.length() > 1) sb.append(',');
                    sb.append("{\"name\":").append(JSONObject.quote(name))
                      .append(",\"type\":").append(JSONObject.quote(type == null ? "" : type))
                      .append(",\"b64\":\"").append(Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)).append("\"}");
                } catch (Exception e) {
                    toast("Couldn't read a shared file");
                }
            }
            sb.append(']');
            pendingShare = sb.toString();
            runOnUiThread(this::flushShare);
        }).start();
    }

    private void flushShare() {
        if (pageReady && pendingText != null && web != null) {
            String jt = "window.DS_receiveText&&window.DS_receiveText(" + JSONObject.quote(pendingText) + ")";
            pendingText = null;
            web.evaluateJavascript(jt, null);
        }
        if (!pageReady || pendingShare == null || web == null) return;
        String js = "window.DS_receive&&window.DS_receive(" + pendingShare + ")";
        pendingShare = null;
        web.evaluateJavascript(js, null);
    }

    private boolean openCamera() {
        try {
            File dir = new File(getCacheDir(), "camera");
            if (!dir.exists()) dir.mkdirs();
            File photo = File.createTempFile("scan_", ".jpg", dir);
            cameraUri = FileProvider.getUriForFile(this, getPackageName() + ".files", photo);
            Intent cam = new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
            cam.putExtra(MediaStore.EXTRA_OUTPUT, cameraUri);
            cam.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivityForResult(cam, REQ_CAMERA);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (fileCallback == null) return;
        Uri[] result = null;
        if (resultCode == RESULT_OK) {
            if (requestCode == REQ_CAMERA) {
                result = new Uri[]{cameraUri};
            } else if (requestCode == REQ_FILES && data != null) {
                ClipData clip = data.getClipData();
                if (clip != null && clip.getItemCount() > 0) {
                    result = new Uri[clip.getItemCount()];
                    for (int i = 0; i < clip.getItemCount(); i++) result[i] = clip.getItemAt(i).getUri();
                } else if (data.getData() != null) {
                    result = new Uri[]{data.getData()};
                }
            }
        }
        fileCallback.onReceiveValue(result);
        fileCallback = null;
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (pendingApk != null && (Build.VERSION.SDK_INT < 26 || getPackageManager().canRequestPackageInstalls())) {
            File f = pendingApk;
            pendingApk = null;
            installApk(f);
        }
    }

    private void js(final String code) {
        runOnUiThread(() -> { if (web != null) web.evaluateJavascript(code, null); });
    }

    private void installApk(File f) {
        try {
            if (Build.VERSION.SDK_INT >= 26 && !getPackageManager().canRequestPackageInstalls()) {
                pendingApk = f;
                toast("Allow Drafting Space to install updates, then come back");
                startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + getPackageName())));
                return;
            }
            Uri uri = FileProvider.getUriForFile(this, getPackageName() + ".files", f);
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(uri, "application/vnd.android.package-archive");
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Exception e) {
            js("window.DS_updFailed&&DS_updFailed('Couldn\\'t open the installer')");
        }
    }

    @Override
    public void onBackPressed() {
        if (web != null && web.canGoBack()) web.goBack();
        else super.onBackPressed();
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        if (web != null) web.saveState(outState);
    }

    private void toast(final String msg) {
        runOnUiThread(() -> Toast.makeText(MainActivity.this, msg, Toast.LENGTH_LONG).show());
    }

    private static String clean(String name) {
        String n = name == null ? "drawing" : name.replaceAll("[\\\\/:*?\"<>|]+", "").trim();
        return n.isEmpty() ? "drawing" : n;
    }

    /** Called from the web app to save and share exported files, and to update itself. */
    private class Bridge {
        @JavascriptInterface
        public int versionCode() {
            try {
                return (int) (Build.VERSION.SDK_INT >= 28
                        ? getPackageManager().getPackageInfo(getPackageName(), 0).getLongVersionCode()
                        : getPackageManager().getPackageInfo(getPackageName(), 0).versionCode);
            } catch (Exception e) {
                return 0;
            }
        }

        @JavascriptInterface
        public void downloadUpdate(final String url) {
            if (url == null || !url.startsWith("https://github.com/codyanay123411/drafting-space/")) {
                js("window.DS_updFailed&&DS_updFailed('That update link isn\\'t from the Drafting Space page')");
                return;
            }
            new Thread(() -> {
                try {
                    File dir = new File(getCacheDir(), "updates");
                    if (!dir.exists()) dir.mkdirs();
                    File out = new File(dir, "DraftingSpace.apk");
                    String u = url;
                    HttpURLConnection c = null;
                    for (int hop = 0; hop < 6; hop++) {
                        c = (HttpURLConnection) new URL(u).openConnection();
                        c.setInstanceFollowRedirects(false);
                        c.setConnectTimeout(15000);
                        c.setReadTimeout(30000);
                        int code = c.getResponseCode();
                        if (code >= 300 && code < 400) {
                            String loc = c.getHeaderField("Location");
                            c.disconnect();
                            if (loc == null || !loc.startsWith("https://")) throw new Exception("bad redirect");
                            u = loc;
                            continue;
                        }
                        if (code != 200) throw new Exception("http " + code);
                        break;
                    }
                    long total = c.getContentLengthLong();
                    try (InputStream is = c.getInputStream(); FileOutputStream fo = new FileOutputStream(out)) {
                        byte[] buf = new byte[65536];
                        long got = 0;
                        int n, last = -1;
                        while ((n = is.read(buf)) > 0) {
                            fo.write(buf, 0, n);
                            got += n;
                            if (total > 0) {
                                int p = (int) (got * 100 / total);
                                if (p != last) { last = p; js("window.DS_updProgress&&DS_updProgress(" + p + ")"); }
                            }
                        }
                    }
                    js("window.DS_updProgress&&DS_updProgress(100)");
                    runOnUiThread(() -> installApk(out));
                } catch (Exception e) {
                    js("window.DS_updFailed&&DS_updFailed()");
                }
            }).start();
        }

        @JavascriptInterface
        public void saveFile(String name, String mime, String base64) {
            try {
                byte[] bytes = Base64.decode(base64, Base64.DEFAULT);
                String file = clean(name);
                if (Build.VERSION.SDK_INT >= 29) {
                    boolean image = mime != null && mime.startsWith("image/");
                    ContentValues v = new ContentValues();
                    v.put(MediaStore.MediaColumns.DISPLAY_NAME, file);
                    v.put(MediaStore.MediaColumns.MIME_TYPE, mime);
                    v.put(MediaStore.MediaColumns.RELATIVE_PATH,
                            (image ? Environment.DIRECTORY_PICTURES : Environment.DIRECTORY_DOWNLOADS) + "/Drafting Space");
                    Uri col = image ? MediaStore.Images.Media.EXTERNAL_CONTENT_URI : MediaStore.Downloads.EXTERNAL_CONTENT_URI;
                    Uri uri = getContentResolver().insert(col, v);
                    if (uri == null) throw new Exception("no uri");
                    try (OutputStream out = getContentResolver().openOutputStream(uri)) {
                        if (out == null) throw new Exception("no stream");
                        out.write(bytes);
                    }
                    toast("Saved to " + (image ? "Pictures" : "Downloads") + " › Drafting Space › " + file);
                } else {
                    File dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
                    if (dir != null && !dir.exists()) dir.mkdirs();
                    File out = new File(dir, file);
                    try (FileOutputStream f = new FileOutputStream(out)) {
                        f.write(bytes);
                    }
                    toast("Saved: " + out.getAbsolutePath());
                }
            } catch (Exception e) {
                toast("Couldn't save the file — try Share instead");
            }
        }

        @JavascriptInterface
        public void shareFile(String name, String mime, String base64) {
            try {
                byte[] bytes = Base64.decode(base64, Base64.DEFAULT);
                File dir = new File(getCacheDir(), "shared");
                if (!dir.exists()) dir.mkdirs();
                File out = new File(dir, clean(name));
                try (FileOutputStream f = new FileOutputStream(out)) {
                    f.write(bytes);
                }
                Uri uri = FileProvider.getUriForFile(MainActivity.this, getPackageName() + ".files", out);
                Intent send = new Intent(Intent.ACTION_SEND);
                send.setType(mime == null || mime.isEmpty() ? "application/octet-stream" : mime);
                send.putExtra(Intent.EXTRA_STREAM, uri);
                send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                runOnUiThread(() -> startActivity(Intent.createChooser(send, "Share " + out.getName())));
            } catch (Exception e) {
                toast("Couldn't share the file");
            }
        }
    }
}
