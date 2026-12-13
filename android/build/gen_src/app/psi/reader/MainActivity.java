package app.psi.reader;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.res.AssetManager;
import android.graphics.Color;
import android.net.Uri;
import android.net.http.HttpResponseCache;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Embedded launcher Activity running Psi's local Java server inside the Android app,
 * serving APK assets directly via WebView shouldInterceptRequest, caching HTTP responses,
 * and applying proper system WindowInsets and fullscreen immersive controls.
 */
public final class MainActivity extends Activity {
    private FrameLayout rootContainer;
    private WebView webView;
    private FrameLayout splashOverlay;
    private FrameLayout fullscreenContainer;
    private View customView;
    private WebChromeClient.CustomViewCallback customViewCallback;
    private volatile MiniHttpServer server;
    private volatile boolean serverBooting = false;
    private volatile boolean webLoaded = false;
    private volatile boolean videoModeActive = false;
    private volatile String serverOriginUrl = "";
    private final Map<String, byte[]> apkAssetCache = new ConcurrentHashMap<>();
    private ValueCallback<Uri[]> filePathCallback;
    private String pendingExportJson = "";
    private static final int REQ_IMPORT_JSON = 4101;
    private static final int REQ_EXPORT_JSON = 4102;

    public final class PsiAndroidBridge {
        @JavascriptInterface
        public void setVideoMode(boolean active) {
            videoModeActive = active;
        }

        @JavascriptInterface
        public boolean isApp() {
            return true;
        }

        @JavascriptInterface
        public void exportJsonFile(String filename, String jsonContent) {
            final String safeName = (filename == null || filename.isBlank()) ? "psi-library-backup.json" : filename;
            pendingExportJson = jsonContent == null ? "{}" : jsonContent;
            runOnUiThread(() -> {
                try {
                    Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                    intent.addCategory(Intent.CATEGORY_OPENABLE);
                    intent.setType("application/json");
                    intent.putExtra(Intent.EXTRA_TITLE, safeName);
                    startActivityForResult(intent, REQ_EXPORT_JSON);
                } catch (Throwable ignored) {}
            });
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        try {
            installDiskHttpCache();
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

            // Start local HTTP server immediately in parallel with WebView initialization
            ensureServerStarted(true);

            rootContainer = new FrameLayout(this);
            rootContainer.setBackgroundColor(Color.parseColor("#140f0a"));

            webView = new WebView(this);
            webView.setBackgroundColor(Color.parseColor("#140f0a"));
            webView.setLayerType(View.LAYER_TYPE_HARDWARE, null);

            WebSettings ws = webView.getSettings();
            ws.setJavaScriptEnabled(true);
            ws.setDomStorageEnabled(true);
            ws.setDatabaseEnabled(true);
            ws.setCacheMode(WebSettings.LOAD_DEFAULT);
            ws.setMediaPlaybackRequiresUserGesture(false);
            ws.setUseWideViewPort(true);
            ws.setLoadWithOverviewMode(true);
            ws.setSupportZoom(true);
            ws.setBuiltInZoomControls(true);
            ws.setDisplayZoomControls(false);
            ws.setSupportMultipleWindows(false);
            ws.setOffscreenPreRaster(true);
            ws.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);

            webView.addJavascriptInterface(new PsiAndroidBridge(), "PsiAndroid");

            webView.setWebViewClient(new WebViewClient() {
                @Override
                public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                    Uri uri = request.getUrl();
                    String host = uri.getHost();
                    if ("127.0.0.1".equals(host) || "localhost".equals(host)) {
                        String path = uri.getPath();
                        if (path == null || path.isEmpty() || "/".equals(path)) {
                            path = "/index.html";
                        }
                        if (!path.startsWith("/api/") && "GET".equalsIgnoreCase(request.getMethod())) {
                            WebResourceResponse fast = serveLocalApkAsset(path.substring(1));
                            if (fast != null) return fast;
                        }
                    }
                    return null;
                }

                @Override
                public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                    Uri uri = request.getUrl();
                    String host = uri.getHost();
                    if ("127.0.0.1".equals(host) || "localhost".equals(host)) {
                        return false;
                    }
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW, uri));
                    } catch (Throwable ignored) {}
                    return true;
                }

                @Override
                public void onPageFinished(WebView view, String url) {
                    webLoaded = true;
                    if (splashOverlay != null) {
                        splashOverlay.setVisibility(View.GONE);
                    }
                }

                @Override
                public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                    if (request != null && request.isForMainFrame() && !serverOriginUrl.isEmpty()) {
                        view.postDelayed(() -> {
                            if (webView != null && !webLoaded) {
                                webView.loadUrl(serverOriginUrl);
                            }
                        }, 300);
                    }
                }
            });

            webView.setWebChromeClient(new WebChromeClient() {
                @Override
                public boolean onShowFileChooser(
                        WebView view,
                        ValueCallback<Uri[]> callback,
                        FileChooserParams params
                ) {
                    if (filePathCallback != null) {
                        try { filePathCallback.onReceiveValue(null); } catch (Throwable ignored) {}
                    }
                    filePathCallback = callback;
                    try {
                        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                        intent.addCategory(Intent.CATEGORY_OPENABLE);
                        intent.setType("*/*");
                        intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"application/json", "text/plain"});
                        startActivityForResult(intent, REQ_IMPORT_JSON);
                        return true;
                    } catch (Throwable t) {
                        filePathCallback = null;
                        return false;
                    }
                }

                @Override
                public void onShowCustomView(View view, CustomViewCallback callback) {
                    if (customView != null) {
                        callback.onCustomViewHidden();
                        return;
                    }
                    customView = view;
                    customViewCallback = callback;
                    fullscreenContainer = new FrameLayout(MainActivity.this);
                    fullscreenContainer.setBackgroundColor(Color.BLACK);
                    fullscreenContainer.addView(view, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                    rootContainer.setPadding(0, 0, 0, 0);
                    rootContainer.addView(fullscreenContainer, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                    setFullscreenImmersive(true);
                    if (videoModeActive) {
                        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
                    }
                }

                @Override
                public void onHideCustomView() {
                    if (customView == null) return;
                    webView.setVisibility(View.VISIBLE);
                    if (fullscreenContainer != null) {
                        rootContainer.removeView(fullscreenContainer);
                        fullscreenContainer = null;
                    }
                    customView = null;
                    if (customViewCallback != null) {
                        customViewCallback.onCustomViewHidden();
                        customViewCallback = null;
                    }
                    setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
                    setFullscreenImmersive(false);
                    try { rootContainer.requestApplyInsets(); } catch (Throwable ignored) {}
                }
            });

            rootContainer.addView(webView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

            splashOverlay = createSplashOverlay();
            rootContainer.addView(splashOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

            setContentView(rootContainer);
            configureSystemBars();
            applyWindowInsetsPadding();
            if (server != null && server.isRunning() && !serverOriginUrl.isEmpty() && !webLoaded) {
                webView.loadUrl(serverOriginUrl);
            }
        } catch (Throwable t) {
            showFatalFallback(t);
        }
    }

    private void installDiskHttpCache() {
        try {
            if (HttpResponseCache.getInstalled() == null) {
                File cacheDir = new File(getCacheDir(), "psi_http_cache");
                HttpResponseCache.install(cacheDir, 64L * 1024L * 1024L);
            }
        } catch (Throwable ignored) {}
    }

    private WebResourceResponse serveLocalApkAsset(String rel) {
        try {
            String clean = rel.contains("..") ? "index.html" : rel;
            byte[] bytes = loadApkAssetBytes(clean);
            if (bytes == null) {
                clean = "index.html";
                bytes = loadApkAssetBytes(clean);
            }
            if (bytes == null) return null;

            String lower = clean.toLowerCase();
            String mime = "application/octet-stream";
            String encoding = null;
            if (lower.endsWith(".html")) { mime = "text/html"; encoding = "utf-8"; }
            else if (lower.endsWith(".css")) { mime = "text/css"; encoding = "utf-8"; }
            else if (lower.endsWith(".js")) { mime = "application/javascript"; encoding = "utf-8"; }
            else if (lower.endsWith(".png")) { mime = "image/png"; }
            else if (lower.endsWith(".svg")) { mime = "image/svg+xml"; encoding = "utf-8"; }
            else if (lower.endsWith(".json")) { mime = "application/json"; encoding = "utf-8"; }

            Map<String, String> headers = new HashMap<>();
            headers.put("Access-Control-Allow-Origin", "*");
            headers.put("Cache-Control", lower.endsWith(".png") || lower.contains("hls.min.js")
                ? "public, max-age=86400" : "no-store");

            return new WebResourceResponse(mime, encoding, 200, "OK", headers, new ByteArrayInputStream(bytes));
        } catch (Throwable ignored) {
            return null;
        }
    }

    private byte[] loadApkAssetBytes(String rel) {
        byte[] cached = apkAssetCache.get(rel);
        if (cached != null) return cached;
        try (InputStream in = getAssets().open("public/" + rel)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(8192);
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
            byte[] data = out.toByteArray();
            if ("index.html".equals(rel)) {
                String html = new String(data, StandardCharsets.UTF_8);
                if (!html.contains("android-bridge.js")) {
                    html = html.replace("<script src=\"/app.js\"></script>",
                        "<script src=\"/app.js\"></script>\n  <script src=\"/android-bridge.js\"></script>");
                    data = html.getBytes(StandardCharsets.UTF_8);
                }
            }
            apkAssetCache.put(rel, data);
            return data;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void showFatalFallback(Throwable t) {
        try {
            StringWriter sw = new StringWriter();
            t.printStackTrace(new PrintWriter(sw));
            ScrollView scroll = new ScrollView(this);
            scroll.setBackgroundColor(Color.parseColor("#140f0a"));
            TextView tv = new TextView(this);
            tv.setTextColor(Color.parseColor("#fff5eb"));
            tv.setTextSize(13f);
            tv.setPadding(40, 80, 40, 40);
            tv.setText("Psi Startup Diagnostic:\n\n" + sw.toString());
            scroll.addView(tv);
            setContentView(scroll);
        } catch (Throwable ignored) {}
    }

    @SuppressWarnings("deprecation")
    private void configureSystemBars() {
        try {
            Window w = getWindow();
            w.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
            w.setStatusBarColor(Color.parseColor("#140f0a"));
            w.setNavigationBarColor(Color.parseColor("#100c09"));
            if (Build.VERSION.SDK_INT >= 30) {
                Api30Compat.clearLightBars(w);
            }
            w.getDecorView().setOnSystemUiVisibilityChangeListener(visibility -> {
                if (customView != null && (visibility & View.SYSTEM_UI_FLAG_FULLSCREEN) == 0) {
                    setFullscreenImmersive(true);
                }
            });
        } catch (Throwable ignored) {}
    }

    @SuppressWarnings("deprecation")
    private void applyWindowInsetsPadding() {
        try {
            rootContainer.setOnApplyWindowInsetsListener((v, insets) -> {
                try {
                    if (customView != null) {
                        v.setPadding(0, 0, 0, 0);
                        return insets;
                    }
                    if (Build.VERSION.SDK_INT >= 30) {
                        return Api30Compat.applyPadding(v, insets);
                    } else {
                        v.setPadding(
                            insets.getSystemWindowInsetLeft(),
                            insets.getSystemWindowInsetTop(),
                            insets.getSystemWindowInsetRight(),
                            insets.getSystemWindowInsetBottom()
                        );
                        return insets.consumeSystemWindowInsets();
                    }
                } catch (Throwable ignored) {
                    return insets;
                }
            });
            rootContainer.requestApplyInsets();
        } catch (Throwable ignored) {}
    }

    @SuppressWarnings("deprecation")
    private void setFullscreenImmersive(boolean enable) {
        try {
            Window w = getWindow();
            if (Build.VERSION.SDK_INT >= 30) {
                Api30Compat.setImmersive(w, enable);
            } else {
                View decor = w.getDecorView();
                if (enable) {
                    decor.setSystemUiVisibility(
                        View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                            | View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    );
                } else {
                    decor.setSystemUiVisibility(View.SYSTEM_UI_FLAG_VISIBLE);
                }
            }
        } catch (Throwable ignored) {}
    }

    private static final class Api30Compat {
        static void setImmersive(Window w, boolean enable) {
            try {
                android.view.WindowInsetsController ctrl = w.getInsetsController();
                if (ctrl != null) {
                    if (enable) {
                        ctrl.hide(WindowInsets.Type.systemBars());
                        ctrl.setSystemBarsBehavior(
                            android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                        );
                    } else {
                        ctrl.show(WindowInsets.Type.systemBars());
                    }
                }
            } catch (Throwable ignored) {}
        }

        static void clearLightBars(Window w) {
            try {
                android.view.WindowInsetsController ctrl = w.getInsetsController();
                if (ctrl != null) {
                    ctrl.setSystemBarsAppearance(0,
                        android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                            | android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
                }
            } catch (Throwable ignored) {}
        }

        static WindowInsets applyPadding(View v, WindowInsets insets) {
            android.graphics.Insets bars = insets.getInsets(
                WindowInsets.Type.systemBars()
                    | WindowInsets.Type.displayCutout()
                    | WindowInsets.Type.ime()
            );
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return WindowInsets.CONSUMED;
        }
    }

    private FrameLayout createSplashOverlay() {
        FrameLayout overlay = new FrameLayout(this);
        overlay.setBackgroundColor(Color.parseColor("#140f0a"));

        ProgressBar pb = new ProgressBar(this);
        FrameLayout.LayoutParams pbLp = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        pbLp.bottomMargin = 64;
        overlay.addView(pb, pbLp);

        TextView tv = new TextView(this);
        tv.setText("Psi");
        tv.setTextColor(Color.parseColor("#ff7722"));
        tv.setTextSize(22f);
        FrameLayout.LayoutParams tvLp = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        tvLp.topMargin = 56;
        overlay.addView(tv, tvLp);
        return overlay;
    }

    private synchronized void ensureServerStarted(boolean loadIntoWebView) {
        if (server != null && server.isRunning()) {
            if (loadIntoWebView && !webLoaded && webView != null && !serverOriginUrl.isEmpty()) {
                runOnUiThread(() -> {
                    if (webView != null) webView.loadUrl(serverOriginUrl);
                });
            }
            return;
        }
        if (serverBooting) return;
        serverBooting = true;

        try { System.setProperty("http.maxConnections", "32"); } catch (Throwable ignored) {}
        final AssetManager am = getAssets();
        final File appRoot = getFilesDir();
        new File(appRoot, "public").mkdirs();

        AssetProvider assets = relPath -> {
            String clean = relPath.startsWith("/") ? relPath.substring(1) : relPath;
            byte[] cached = apkAssetCache.get(clean);
            if (cached != null) return cached;
            try (InputStream in = am.open("public/" + clean)) {
                ByteArrayOutputStream out = new ByteArrayOutputStream(8192);
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                }
                return out.toByteArray();
            }
        };

        new Thread(() -> {
            try {
                final MiniHttpServer srv = AniCliWebServer.startServer(appRoot.toPath(), 0, assets);
                MainActivity.this.server = srv;
                final String url = "http://127.0.0.1:" + srv.getPort() + "/";
                MainActivity.this.serverOriginUrl = url;
                runOnUiThread(() -> {
                    if (webView != null && !webLoaded) {
                        webView.loadUrl(url);
                    }
                });
            } catch (Throwable e) {
                final String msg = e.getMessage() != null ? e.getMessage() : e.toString();
                runOnUiThread(() -> {
                    if (splashOverlay != null) splashOverlay.setVisibility(View.GONE);
                    if (webView != null) {
                        webView.loadData(
                            "<html><body style='background:#140f0a;color:#fff;font-family:sans-serif;padding:24px'>"
                            + "<h3>Startup Error</h3><p>" + msg + "</p></body></html>",
                            "text/html", "UTF-8");
                    }
                });
            } finally {
                serverBooting = false;
            }
        }, "psi-server-boot").start();
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            if (customView != null && webView != null && webView.getWebChromeClient() != null) {
                webView.getWebChromeClient().onHideCustomView();
                return true;
            }
            if (webView != null) {
                try {
                    webView.evaluateJavascript(
                        "(window.__psiHandleBack ? window.__psiHandleBack() : false)",
                        val -> {
                            if (!"true".equals(val)) {
                                moveTaskToBack(true);
                            }
                        }
                    );
                } catch (Throwable t) {
                    moveTaskToBack(true);
                }
                return true;
            }
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQ_IMPORT_JSON) {
            ValueCallback<Uri[]> cb = filePathCallback;
            filePathCallback = null;
            if (cb != null) {
                Uri[] results = WebChromeClient.FileChooserParams.parseResult(resultCode, data);
                if (results == null && resultCode == RESULT_OK && data != null && data.getData() != null) {
                    results = new Uri[]{data.getData()};
                }
                try { cb.onReceiveValue(results); } catch (Throwable ignored) {}
            }
            return;
        }
        if (requestCode == REQ_EXPORT_JSON) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                try (OutputStream out = getContentResolver().openOutputStream(data.getData())) {
                    if (out != null) {
                        out.write(pendingExportJson.getBytes(StandardCharsets.UTF_8));
                        out.flush();
                    }
                } catch (Throwable ignored) {}
            }
            pendingExportJson = "";
            return;
        }
        super.onActivityResult(requestCode, resultCode, data);
    }

    @Override
    protected void onPause() {
        try {
            if (webView != null && webLoaded) {
                webView.evaluateJavascript("window.__psiFlushProgress && window.__psiFlushProgress();", null);
            }
        } catch (Throwable ignored) {}
        super.onPause();
        try { if (webView != null) webView.onPause(); } catch (Throwable ignored) {}
    }

    @Override
    protected void onResume() {
        super.onResume();
        try {
            if (webView != null) {
                webView.onResume();
                ensureServerStarted(true);
                if (webLoaded) {
                    webView.evaluateJavascript("window.__psiOnAppResume && window.__psiOnAppResume();", null);
                }
            }
        } catch (Throwable ignored) {}
    }

    @Override
    protected void onDestroy() {
        try {
            HttpResponseCache cache = HttpResponseCache.getInstalled();
            if (cache != null) cache.flush();
        } catch (Throwable ignored) {}
        try {
            if (webView != null) {
                webView.destroy();
                webView = null;
            }
        } catch (Throwable ignored) {}
        try {
            if (server != null) {
                server.stop();
                server = null;
            }
        } catch (Throwable ignored) {}
        super.onDestroy();
    }
}
