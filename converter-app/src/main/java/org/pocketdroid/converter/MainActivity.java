package org.pocketdroid.converter;

import android.app.Activity;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Insets;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Single-screen WebView shell for the converter UI. File picking, Keystore-backed
 * token storage, GitHub calls and artifact downloading are all handled natively.
 */
public class MainActivity extends Activity {
    private static final int REQ_PROJECT = 1001;
    private static final int REQ_ICON = 1002;
    private static final int REQ_SAVE = 1003;

    private static final long MAX_PROJECT_BYTES = 500L * 1024L * 1024L;
    private static final long MAX_ICON_BYTES = 10L * 1024L * 1024L;

    private WebView webView;
    private TokenStore tokenStore;
    private ExecutorService executor;
    private final AtomicBoolean busy = new AtomicBoolean(false);

    private volatile File pendingProject;
    private volatile File pendingIcon;
    private volatile File lastResultFile;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        tokenStore = new TokenStore(this);
        executor = Executors.newSingleThreadExecutor();

        configureWindow();
        webView = new WebView(this);
        webView.setBackgroundColor(Color.WHITE);

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(false);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setAllowFileAccessFromFileURLs(false);
        settings.setAllowUniversalAccessFromFileURLs(false);
        settings.setMediaPlaybackRequiresUserGesture(true);
        settings.setCacheMode(WebSettings.LOAD_NO_CACHE);

        webView.addJavascriptInterface(new Bridge(), "PocketDroid");
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                return uri == null || !uri.toString().startsWith("file:///android_asset/");
            }
        });

        // Draw behind the system bars (enforced for targetSdk 35+), then pad content below them.
        webView.setOnApplyWindowInsetsListener((view, insets) -> {
            int top;
            int bottom;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Insets bars = insets.getInsets(WindowInsets.Type.systemBars());
                Insets ime = insets.getInsets(WindowInsets.Type.ime());
                top = bars.top;
                bottom = Math.max(bars.bottom, ime.bottom);
            } else {
                top = insets.getSystemWindowInsetTop();
                bottom = insets.getSystemWindowInsetBottom();
            }
            view.setPadding(0, top, 0, bottom);
            return insets;
        });

        setContentView(webView);
        webView.loadUrl("file:///android_asset/www/index.html");
    }

    @SuppressWarnings("deprecation")
    private void configureWindow() {
        Window window = getWindow();
        window.setStatusBarColor(Color.WHITE);
        window.setNavigationBarColor(Color.WHITE);
        int flags = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
        }
        window.getDecorView().setSystemUiVisibility(flags);
    }

    @Override
    protected void onDestroy() {
        if (executor != null) {
            executor.shutdownNow();
        }
        if (webView != null) {
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }

    private void callJs(final String function, final Object... args) {
        final StringBuilder script = new StringBuilder("window.pd && window.pd.")
                .append(function).append('(');
        for (int i = 0; i < args.length; i++) {
            if (i > 0) {
                script.append(',');
            }
            Object arg = args[i];
            if (arg == null) {
                script.append("null");
            } else if (arg instanceof Number || arg instanceof Boolean) {
                script.append(arg);
            } else {
                script.append(JSONObject.quote(arg.toString()));
            }
        }
        script.append(");");
        final String js = script.toString();
        runOnUiThread(() -> {
            if (webView != null) {
                webView.evaluateJavascript(js, null);
            }
        });
    }

    private void launchPicker(int requestCode, String mimeType) {
        if (busy.get()) {
            callJs("onPickError", requestCode == REQ_PROJECT ? "project" : "icon",
                    "Wait for the current conversion to finish.");
            return;
        }
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType(mimeType);
        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, false);
        try {
            startActivityForResult(intent, requestCode);
        } catch (Exception e) {
            callJs("onPickError", requestCode == REQ_PROJECT ? "project" : "icon",
                    "No file picker is available on this device.");
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null || data.getData() == null) {
            if (requestCode == REQ_PROJECT) {
                callJs("onPickCancelled", "project");
            } else if (requestCode == REQ_ICON) {
                callJs("onPickCancelled", "icon");
            }
            // A cancelled save dialog needs no callback; nothing was promised to the user yet.
            return;
        }
        final Uri uri = data.getData();
        if (requestCode == REQ_PROJECT || requestCode == REQ_ICON) {
            final boolean isProject = requestCode == REQ_PROJECT;
            final String kind = isProject ? "project" : "icon";
            final long maxBytes = isProject ? MAX_PROJECT_BYTES : MAX_ICON_BYTES;
            executor.execute(() -> copySelectedFile(uri, kind, maxBytes));
        } else if (requestCode == REQ_SAVE) {
            final File source = lastResultFile;
            if (source == null || !source.isFile()) {
                callJs("onSaveResult", false, "No result file is available any more.");
                return;
            }
            final String fileName = source.getName();
            executor.execute(() -> {
                try {
                    try (InputStream in = new BufferedInputStream(new FileInputStream(source));
                         OutputStream out = getContentResolver().openOutputStream(uri, "w")) {
                        if (out == null) {
                            throw new IOException("Could not open the destination file.");
                        }
                        OutputStream buffered = new BufferedOutputStream(out);
                        copyStream(in, buffered);
                        buffered.flush();
                    }
                    callJs("onSaveResult", true, "Saved " + fileName + ".");
                } catch (Exception e) {
                    callJs("onSaveResult", false, "Could not save the file: " + friendlyMessage(e));
                }
            });
        }
    }

    private void copySelectedFile(Uri uri, String kind, long maxBytes) {
        File dest = null;
        try {
            String displayName = queryDisplayName(uri, kind);
            File dir = new File(getCacheDir(), "selected");
            if (!dir.isDirectory() && !dir.mkdirs()) {
                throw new IOException("Could not create a cache directory.");
            }
            String extension = "project".equals(kind) ? ".catrobat" : ".png";
            dest = new File(dir, kind + "-" + System.currentTimeMillis() + extension);
            long total = 0;
            try (InputStream in = new BufferedInputStream(getContentResolver().openInputStream(uri));
                 OutputStream out = new BufferedOutputStream(new FileOutputStream(dest))) {
                if (in == null) {
                    throw new IOException("Could not read the selected file.");
                }
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = in.read(buffer)) != -1) {
                    total += read;
                    if (total > maxBytes) {
                        throw new IOException("project".equals(kind)
                                ? "Project file is larger than 500 MB."
                                : "Icon file is larger than 10 MB.");
                    }
                    out.write(buffer, 0, read);
                }
                out.flush();
            }
            if (total == 0) {
                throw new IOException("The selected file is empty.");
            }
            final File copied = dest;
            final String name = displayName;
            runOnUiThread(() -> {
                if ("project".equals(kind)) {
                    File old = pendingProject;
                    pendingProject = copied;
                    if (old != null && !old.equals(copied)) {
                        //noinspection ResultOfMethodCallIgnored
                        old.delete();
                    }
                    callJs("onProjectPicked", name);
                } else {
                    File old = pendingIcon;
                    pendingIcon = copied;
                    if (old != null && !old.equals(copied)) {
                        //noinspection ResultOfMethodCallIgnored
                        old.delete();
                    }
                    callJs("onIconPicked", name);
                }
            });
        } catch (Exception e) {
            if (dest != null) {
                //noinspection ResultOfMethodCallIgnored
                dest.delete();
            }
            callJs("onPickError", kind, friendlyMessage(e));
        }
    }

    private String queryDisplayName(Uri uri, String kind) {
        String name = null;
        try (Cursor cursor = getContentResolver().query(uri, null, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (index >= 0) {
                    name = cursor.getString(index);
                }
            }
        } catch (Exception ignored) {
            // Fall back to the last path segment or a generic name.
        }
        if (name == null || name.trim().isEmpty()) {
            String segment = uri.getLastPathSegment();
            if (segment != null && !segment.trim().isEmpty()) {
                name = segment;
            } else {
                name = "project".equals(kind) ? "project.catrobat" : "icon.png";
            }
        }
        name = name.replace('\n', ' ').replace('\r', ' ').trim();
        return name.length() > 80 ? name.substring(0, 77) + "..." : name;
    }

    private static void copyStream(InputStream in, OutputStream out) throws IOException {
        byte[] buffer = new byte[64 * 1024];
        int read;
        while ((read = in.read(buffer)) != -1) {
            out.write(buffer, 0, read);
        }
    }

    private static String friendlyMessage(Throwable error) {
        String message = error.getMessage();
        if (message != null && !message.trim().isEmpty()) {
            message = message.trim();
            return message.length() > 300 ? message.substring(0, 300) + "..." : message;
        }
        return "Unexpected error (" + error.getClass().getSimpleName() + ").";
    }

    private void cleanOldWorkDirs() {
        File[] children = getCacheDir().listFiles();
        if (children == null) {
            return;
        }
        for (File child : children) {
            if (child.getName().startsWith("convert-")) {
                deleteRecursively(child);
            }
        }
    }

    private static void deleteRecursively(File file) {
        if (file == null) {
            return;
        }
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteRecursively(child);
                }
            }
        }
        //noinspection ResultOfMethodCallIgnored
        file.delete();
    }

    private final class Bridge {
        @JavascriptInterface
        public boolean hasToken() {
            return tokenStore.hasToken();
        }

        @JavascriptInterface
        public void saveToken(final String rawToken) {
            final String token = rawToken == null ? "" : rawToken.trim();
            if (token.isEmpty() || token.length() < 20 || token.length() > 500
                    || token.matches(".*\\s.*")) {
                callJs("onTokenResult", false, "Enter a valid GitHub personal access token.", tokenStore.hasToken());
                return;
            }
            callJs("onTokenStatus", "Saving token...");
            executor.execute(() -> {
                try {
                    tokenStore.save(token);
                    callJs("onTokenResult", true, "Token saved securely on this device.", true);
                } catch (Exception e) {
                    callJs("onTokenResult", false,
                            "Could not save token securely (" + e.getClass().getSimpleName() + ").",
                            tokenStore.hasToken());
                }
            });
        }

        @JavascriptInterface
        public void clearToken() {
            callJs("onTokenStatus", "Removing token...");
            executor.execute(() -> {
                tokenStore.clear();
                callJs("onTokenResult", true, "Saved token removed from this device.", false);
            });
        }

        @JavascriptInterface
        public void pickProject() {
            runOnUiThread(() -> launchPicker(REQ_PROJECT, "*/*"));
        }

        @JavascriptInterface
        public void pickIcon() {
            runOnUiThread(() -> launchPicker(REQ_ICON, "image/*"));
        }

        @JavascriptInterface
        public void clearProject() {
            runOnUiThread(() -> {
                if (busy.get()) {
                    return;
                }
                File old = pendingProject;
                pendingProject = null;
                if (old != null) {
                    //noinspection ResultOfMethodCallIgnored
                    old.delete();
                }
                callJs("onProjectCleared");
            });
        }

        @JavascriptInterface
        public void clearIcon() {
            runOnUiThread(() -> {
                if (busy.get()) {
                    return;
                }
                File old = pendingIcon;
                pendingIcon = null;
                if (old != null) {
                    //noinspection ResultOfMethodCallIgnored
                    old.delete();
                }
                callJs("onIconCleared");
            });
        }

        @JavascriptInterface
        public void convert(final String owner, final String repo, final String branch,
                            final String appName, final String packageName,
                            final String versionCode, final String versionName, final String format) {
            if (!busy.compareAndSet(false, true)) {
                callJs("onLog", "A conversion is already running.");
                return;
            }
            final File project = pendingProject;
            final File icon = pendingIcon;
            if (project == null || !project.isFile()) {
                busy.set(false);
                callJs("onError", "Choose a .catrobat project file first.", "", "");
                callJs("onBusy", false);
                return;
            }

            final Converter.Config cfg = new Converter.Config();
            cfg.owner = owner;
            cfg.repo = repo;
            cfg.branch = branch;
            cfg.appName = appName;
            cfg.packageName = packageName;
            cfg.versionCode = versionCode;
            cfg.versionName = versionName;
            cfg.format = format;
            cfg.projectFile = project;
            cfg.iconFile = icon;

            callJs("onBusy", true);
            callJs("onProgress", "Starting conversion...", 2);
            executor.execute(() -> {
                try {
                    String token;
                    try {
                        token = tokenStore.load();
                    } catch (Exception e) {
                        throw new Converter.ConversionException(
                                "Could not unlock the saved GitHub token. Save the token again.");
                    }
                    if (token == null || token.trim().isEmpty()) {
                        throw new Converter.ConversionException(
                                "No GitHub token is saved. Save a fine-grained token first.");
                    }

                    cleanOldWorkDirs();
                    lastResultFile = null;

                    Converter.Result result = Converter.run(cfg, token.trim(), getCacheDir(), event -> {
                        String type = event.optString("type");
                        if ("progress".equals(type)) {
                            callJs("onProgress", event.optString("message"), event.optInt("percent"));
                        } else if ("log".equals(type)) {
                            callJs("onLog", event.optString("message"));
                        }
                    });

                    lastResultFile = result.file;
                    JSONObject payload = new JSONObject();
                    payload.put("fileName", result.file.getName());
                    payload.put("format", result.format);
                    payload.put("sha256", result.sha256);
                    payload.put("runUrl", result.runUrl);
                    payload.put("sizeBytes", result.file.length());
                    callJs("onDone", payload.toString());
                } catch (Converter.WorkflowFailureException e) {
                    callJs("onError", e.getMessage(),
                            e.details == null ? "" : e.details,
                            e.runUrl == null ? "" : e.runUrl);
                } catch (Converter.ConversionException e) {
                    callJs("onError", e.getMessage(), "", "");
                } catch (Exception e) {
                    callJs("onError", friendlyMessage(e), "", "");
                } finally {
                    busy.set(false);
                    callJs("onBusy", false);
                }
            });
        }

        @JavascriptInterface
        public void saveResult() {
            runOnUiThread(() -> {
                File source = lastResultFile;
                if (source == null || !source.isFile()) {
                    callJs("onSaveResult", false, "Run a conversion first, then save the result.");
                    return;
                }
                Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                String extension = source.getName().endsWith(".aab") ? ".aab" : ".apk";
                intent.setType(".aab".equals(extension)
                        ? "application/octet-stream" : "application/vnd.android.package-archive");
                intent.putExtra(Intent.EXTRA_TITLE, source.getName());
                try {
                    startActivityForResult(intent, REQ_SAVE);
                } catch (Exception e) {
                    callJs("onSaveResult", false, "No file manager is available to save the result.");
                }
            });
        }

        @JavascriptInterface
        public void openUrl(final String url) {
            if (url == null || !url.startsWith("https://github.com/")) {
                return;
            }
            runOnUiThread(() -> {
                try {
                    Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
                    startActivity(intent);
                } catch (Exception e) {
                    callJs("onLog", "No browser is available to open the link.");
                }
            });
        }
    }
}
