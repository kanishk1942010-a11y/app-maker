package com.example.engine.universal

import com.example.model.UniversalAppConfig

/**
 * Pure Android SDK (zero external dependency) Java activity templates so every generated app
 * compiles 100% offline in seconds with ECJ + AAPT2 + D8 + apksig.
 */
object NativeTemplateSources {

    fun escapeJava(value: String): String = buildString(value.length + 8) {
        for (ch in value) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> append(ch)
            }
        }
    }

    fun exportProviderJava(pkg: String): String = """package $pkg;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import java.io.File;
import java.io.FileNotFoundException;

public class ExportProvider extends ContentProvider {
    private static final String[] COLUMNS = new String[] {
        OpenableColumns.DISPLAY_NAME,
        OpenableColumns.SIZE
    };

    public static Uri uriForFile(String packageName, File file) {
        return new Uri.Builder()
            .scheme("content")
            .authority(packageName + ".exportprovider")
            .appendPath("shared")
            .appendPath(file.getName())
            .build();
    }

    private File resolveFile(Uri uri) {
        if (getContext() == null) return null;
        String name = uri.getLastPathSegment();
        if (name == null || name.isEmpty() || name.contains("/") || name.contains("\\") || name.contains("..")) {
            return null;
        }
        File dir = new File(getContext().getCacheDir(), "shared_exports");
        File f = new File(dir, name);
        return f.isFile() ? f : null;
    }

    @Override
    public boolean onCreate() { return true; }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        File f = resolveFile(uri);
        if (f == null) return null;
        MatrixCursor cursor = new MatrixCursor(COLUMNS, 1);
        cursor.addRow(new Object[] { f.getName(), f.length() });
        return cursor;
    }

    @Override
    public String getType(Uri uri) {
        String name = uri.getLastPathSegment();
        if (name == null) return "application/octet-stream";
        int dot = name.lastIndexOf('.');
        String ext = dot >= 0 ? name.substring(dot + 1).toLowerCase(java.util.Locale.US) : "";
        String mime = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
        return mime != null ? mime : "application/octet-stream";
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        File f = resolveFile(uri);
        if (f == null) throw new FileNotFoundException("Missing shared file");
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override public Uri insert(Uri uri, ContentValues values) { return null; }
    @Override public int delete(Uri uri, String selection, String[] selectionArgs) { return 0; }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) { return 0; }
}
"""

    fun webViewActivityJava(
        pkg: String,
        entryAssetPath: String,
        config: UniversalAppConfig
    ): String {
        val safeUrl = escapeJava("file:///android_asset/$entryAssetPath")
        val js = config.enableJavaScript
        val zoom = config.enableZoom
        val fs = config.enableFullscreen
        val extLinks = config.allowExternalLinks
        val darkBg = if (config.darkTheme) "0xFF0B1120" else "0xFFFFFFFF"
        return """package $pkg;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.webkit.ConsoleMessage;
import android.webkit.DownloadListener;
import android.webkit.GeolocationPermissions;
import android.webkit.JsPromptResult;
import android.webkit.JsResult;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

public class MainActivity extends Activity {
    private static final int FILE_CHOOSER_REQ = 4101;
    private static final String START_URL = "$safeUrl";
    private WebView webView;
    private ProgressBar progressBar;
    private LinearLayout errorOverlay;
    private TextView errorText;
    private FrameLayout customViewContainer;
    private View customView;
    private WebChromeClient.CustomViewCallback customViewCallback;
    private ValueCallback<Uri[]> filePathCallback;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        if ($fs) {
            getWindow().setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN, WindowManager.LayoutParams.FLAG_FULLSCREEN);
        }

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor($darkBg);

        webView = new WebView(this);
        webView.setBackgroundColor($darkBg);
        root.addView(webView, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(100);
        FrameLayout.LayoutParams pbParams = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 8, Gravity.TOP);
        root.addView(progressBar, pbParams);

        errorOverlay = new LinearLayout(this);
        errorOverlay.setOrientation(LinearLayout.VERTICAL);
        errorOverlay.setGravity(Gravity.CENTER);
        errorOverlay.setPadding(48, 48, 48, 48);
        errorOverlay.setBackgroundColor(Color.WHITE);
        errorOverlay.setVisibility(View.GONE);
        errorText = new TextView(this);
        errorText.setTextColor(Color.rgb(30, 41, 59));
        errorText.setTextSize(15f);
        errorText.setGravity(Gravity.CENTER);
        Button retryBtn = new Button(this);
        retryBtn.setText("Reload");
        retryBtn.setOnClickListener(v -> {
            errorOverlay.setVisibility(View.GONE);
            webView.reload();
        });
        errorOverlay.addView(errorText);
        errorOverlay.addView(retryBtn);
        root.addView(errorOverlay, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        customViewContainer = new FrameLayout(this);
        customViewContainer.setBackgroundColor(Color.BLACK);
        customViewContainer.setVisibility(View.GONE);
        root.addView(customViewContainer, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        setContentView(root);
        configureWebView();
        if (savedInstanceState != null) {
            webView.restoreState(savedInstanceState);
        } else {
            webView.loadUrl(START_URL);
        }
    }

    @SuppressWarnings("deprecation")
    private void configureWebView() {
        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled($js);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(true);
        s.setAllowFileAccessFromFileURLs(true);
        s.setAllowUniversalAccessFromFileURLs(false);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setSupportZoom($zoom);
        s.setBuiltInZoomControls($zoom);
        s.setDisplayZoomControls(false);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                if (uri == null) return false;
                String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(java.util.Locale.US);
                if ("file".equals(scheme) || "about".equals(scheme) || "data".equals(scheme) || "blob".equals(scheme)) {
                    return false;
                }
                if ("http".equals(scheme) || "https".equals(scheme)) {
                    return false;
                }
                if ($extLinks) {
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW, uri));
                        return true;
                    } catch (Throwable ignored) {}
                }
                return true;
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                if (request != null && request.isForMainFrame()) {
                    errorText.setText("Page could not be loaded: " + error.getDescription());
                    errorOverlay.setVisibility(View.VISIBLE);
                }
            }
        });

        webView.setDownloadListener(new DownloadListener() {
            @Override
            public void onDownloadStart(String url, String ua, String cd, String mime, long len) {
                if ($extLinks && url != null) {
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
                    } catch (Throwable ignored) {}
                }
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onProgressChanged(WebView view, int newProgress) {
                progressBar.setProgress(newProgress);
                progressBar.setVisibility(newProgress >= 100 ? View.GONE : View.VISIBLE);
            }

            @Override
            public boolean onJsAlert(WebView view, String url, String message, JsResult result) {
                new AlertDialog.Builder(MainActivity.this)
                    .setMessage(message)
                    .setPositiveButton(android.R.string.ok, (d, w) -> result.confirm())
                    .setOnCancelListener(d -> result.cancel())
                    .show();
                return true;
            }

            @Override
            public boolean onJsConfirm(WebView view, String url, String message, JsResult result) {
                new AlertDialog.Builder(MainActivity.this)
                    .setMessage(message)
                    .setPositiveButton(android.R.string.ok, (d, w) -> result.confirm())
                    .setNegativeButton(android.R.string.cancel, (d, w) -> result.cancel())
                    .setOnCancelListener(d -> result.cancel())
                    .show();
                return true;
            }

            @Override
            public boolean onJsPrompt(WebView view, String url, String message, String defaultValue, JsPromptResult result) {
                EditText input = new EditText(MainActivity.this);
                input.setText(defaultValue);
                new AlertDialog.Builder(MainActivity.this)
                    .setMessage(message)
                    .setView(input)
                    .setPositiveButton(android.R.string.ok, (d, w) -> result.confirm(input.getText().toString()))
                    .setNegativeButton(android.R.string.cancel, (d, w) -> result.cancel())
                    .setOnCancelListener(d -> result.cancel())
                    .show();
                return true;
            }

            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
                if (filePathCallback != null) filePathCallback.onReceiveValue(null);
                filePathCallback = callback;
                try {
                    startActivityForResult(params.createIntent(), FILE_CHOOSER_REQ);
                    return true;
                } catch (Throwable t) {
                    filePathCallback = null;
                    return false;
                }
            }

            @Override
            public void onShowCustomView(View view, CustomViewCallback callback) {
                if (customView != null) { callback.onCustomViewHidden(); return; }
                customView = view;
                customViewCallback = callback;
                customViewContainer.addView(view);
                customViewContainer.setVisibility(View.VISIBLE);
                webView.setVisibility(View.GONE);
            }

            @Override
            public void onHideCustomView() {
                if (customView == null) return;
                customViewContainer.removeView(customView);
                customViewContainer.setVisibility(View.GONE);
                webView.setVisibility(View.VISIBLE);
                if (customViewCallback != null) customViewCallback.onCustomViewHidden();
                customView = null;
                customViewCallback = null;
            }

            @Override
            public void onGeolocationPermissionsShowPrompt(String origin, GeolocationPermissions.Callback callback) {
                callback.invoke(origin, ${config.requestLocation}, false);
            }

            @Override
            public void onPermissionRequest(PermissionRequest request) {
                if (request != null) {
                    if (${config.requestCamera || config.requestMicrophone}) {
                        request.grant(request.getResources());
                    } else {
                        request.deny();
                    }
                }
            }

            @Override
            public boolean onConsoleMessage(ConsoleMessage msg) { return super.onConsoleMessage(msg); }
        });
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == FILE_CHOOSER_REQ && filePathCallback != null) {
            Uri[] result = WebChromeClient.FileChooserParams.parseResult(resultCode, data);
            filePathCallback.onReceiveValue(result);
            filePathCallback = null;
            return;
        }
        super.onActivityResult(requestCode, resultCode, data);
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        if (webView != null) webView.saveState(outState);
    }

    @Override
    public void onBackPressed() {
        if (customView != null) {
            customViewContainer.setVisibility(View.GONE);
            webView.setVisibility(View.VISIBLE);
            customViewContainer.removeAllViews();
            if (customViewCallback != null) customViewCallback.onCustomViewHidden();
            customView = null;
            customViewCallback = null;
            return;
        }
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
        } else {
            super.onBackPressed();
        }
    }

    @Override
    protected void onDestroy() {
        if (webView != null) {
            webView.stopLoading();
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }
}
"""
    }

    fun pdfReaderActivityJava(pkg: String, appName: String, assetFileName: String): String {
        val safeTitle = escapeJava(appName)
        val safeAsset = escapeJava(assetFileName)
        return """package $pkg;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.pdf.PdfRenderer;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;

public class MainActivity extends Activity {
    private static final String ASSET_NAME = "$safeAsset";
    private PdfRenderer renderer;
    private ParcelFileDescriptor pfd;
    private File cachedPdf;
    private int pageIndex = 0;
    private float zoom = 1.0f;
    private ImageView pageView;
    private TextView pageLabel;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.rgb(241, 245, 249));

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(24, 24, 24, 24);
        header.setBackgroundColor(Color.rgb(15, 23, 42));

        TextView title = new TextView(this);
        title.setText("$safeTitle");
        title.setTextColor(Color.WHITE);
        title.setTextSize(17f);
        header.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Button shareBtn = new Button(this);
        shareBtn.setText("Share");
        shareBtn.setOnClickListener(v -> sharePdf());
        header.addView(shareBtn);
        root.addView(header);

        ScrollView vScroll = new ScrollView(this);
        HorizontalScrollView hScroll = new HorizontalScrollView(this);
        pageView = new ImageView(this);
        pageView.setAdjustViewBounds(true);
        pageView.setBackgroundColor(Color.WHITE);
        hScroll.addView(pageView);
        vScroll.addView(hScroll);
        root.addView(vScroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.HORIZONTAL);
        controls.setGravity(Gravity.CENTER);
        controls.setPadding(16, 12, 16, 16);
        controls.setBackgroundColor(Color.WHITE);

        Button prevBtn = new Button(this);
        prevBtn.setText("Prev");
        prevBtn.setOnClickListener(v -> { if (pageIndex > 0) { pageIndex--; renderCurrentPage(); } });

        pageLabel = new TextView(this);
        pageLabel.setPadding(20, 0, 20, 0);
        pageLabel.setTextColor(Color.rgb(15, 23, 42));

        Button nextBtn = new Button(this);
        nextBtn.setText("Next");
        nextBtn.setOnClickListener(v -> {
            if (renderer != null && pageIndex < renderer.getPageCount() - 1) { pageIndex++; renderCurrentPage(); }
        });

        Button zoomOut = new Button(this);
        zoomOut.setText("-");
        zoomOut.setOnClickListener(v -> { zoom = Math.max(0.6f, zoom - 0.25f); renderCurrentPage(); });

        Button zoomIn = new Button(this);
        zoomIn.setText("+");
        zoomIn.setOnClickListener(v -> { zoom = Math.min(3.0f, zoom + 0.25f); renderCurrentPage(); });

        controls.addView(prevBtn);
        controls.addView(pageLabel);
        controls.addView(nextBtn);
        controls.addView(zoomOut);
        controls.addView(zoomIn);
        root.addView(controls);
        setContentView(root);

        try {
            File dir = new File(getCacheDir(), "shared_exports");
            dir.mkdirs();
            cachedPdf = new File(dir, ASSET_NAME);
            if (!cachedPdf.exists()) {
                InputStream in = getAssets().open("content/" + ASSET_NAME);
                FileOutputStream out = new FileOutputStream(cachedPdf);
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                in.close();
                out.close();
            }
            pfd = ParcelFileDescriptor.open(cachedPdf, ParcelFileDescriptor.MODE_READ_ONLY);
            renderer = new PdfRenderer(pfd);
            renderCurrentPage();
        } catch (Throwable t) {
            Toast.makeText(this, "PDF open error: " + t.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private void renderCurrentPage() {
        if (renderer == null || renderer.getPageCount() == 0) {
            pageLabel.setText("0 / 0");
            return;
        }
        PdfRenderer.Page page = renderer.openPage(pageIndex);
        int baseWidth = Math.max(720, getResources().getDisplayMetrics().widthPixels);
        int w = (int) (baseWidth * zoom);
        int h = Math.max(1, (int) ((long) w * page.getHeight() / Math.max(1, page.getWidth())));
        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        bmp.eraseColor(Color.WHITE);
        page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
        page.close();
        pageView.setImageBitmap(bmp);
        pageLabel.setText((pageIndex + 1) + " / " + renderer.getPageCount());
    }

    private void sharePdf() {
        if (cachedPdf == null || !cachedPdf.isFile()) return;
        Uri uri = ExportProvider.uriForFile(getPackageName(), cachedPdf);
        Intent intent = new Intent(Intent.ACTION_SEND);
        intent.setType("application/pdf");
        intent.putExtra(Intent.EXTRA_STREAM, uri);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivity(Intent.createChooser(intent, "Share PDF"));
    }

    @Override
    protected void onDestroy() {
        try { if (renderer != null) renderer.close(); } catch (Throwable ignored) {}
        try { if (pfd != null) pfd.close(); } catch (Throwable ignored) {}
        super.onDestroy();
    }
}
"""
    }

    fun textReaderActivityJava(pkg: String, appName: String, assetFileName: String, darkDefault: Boolean): String {
        val safeTitle = escapeJava(appName)
        val safeAsset = escapeJava(assetFileName)
        return """package $pkg;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.text.Editable;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextWatcher;
import android.text.style.BackgroundColorSpan;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.Locale;

public class MainActivity extends Activity {
    private static final String ASSET_NAME = "$safeAsset";
    private String fullText = "";
    private float fontSize = 14f;
    private boolean darkMode = $darkDefault;
    private LinearLayout root;
    private TextView contentView;
    private EditText searchInput;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(24, 24, 24, 16);
        header.setBackgroundColor(Color.rgb(15, 23, 42));

        TextView title = new TextView(this);
        title.setText("$safeTitle");
        title.setTextColor(Color.WHITE);
        title.setTextSize(17f);
        header.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Button copyBtn = new Button(this);
        copyBtn.setText("Copy");
        copyBtn.setOnClickListener(v -> {
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(ClipData.newPlainText(ASSET_NAME, fullText));
            Toast.makeText(this, "Copied all text", Toast.LENGTH_SHORT).show();
        });
        Button shareBtn = new Button(this);
        shareBtn.setText("Share");
        shareBtn.setOnClickListener(v -> {
            Intent i = new Intent(Intent.ACTION_SEND);
            i.setType("text/plain");
            i.putExtra(Intent.EXTRA_TEXT, fullText.length() > 80000 ? fullText.substring(0, 80000) : fullText);
            startActivity(Intent.createChooser(i, "Share text"));
        });
        header.addView(copyBtn);
        header.addView(shareBtn);
        root.addView(header);

        LinearLayout toolbar = new LinearLayout(this);
        toolbar.setOrientation(LinearLayout.HORIZONTAL);
        toolbar.setGravity(Gravity.CENTER_VERTICAL);
        toolbar.setPadding(16, 8, 16, 8);
        searchInput = new EditText(this);
        searchInput.setHint("Search text…");
        searchInput.setSingleLine(true);
        searchInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { applyHighlight(s.toString()); }
            @Override public void afterTextChanged(Editable s) {}
        });
        Button smaller = new Button(this); smaller.setText("A-");
        smaller.setOnClickListener(v -> { fontSize = Math.max(10f, fontSize - 2f); contentView.setTextSize(fontSize); });
        Button larger = new Button(this); larger.setText("A+");
        larger.setOnClickListener(v -> { fontSize = Math.min(28f, fontSize + 2f); contentView.setTextSize(fontSize); });
        Button themeBtn = new Button(this); themeBtn.setText("Theme");
        themeBtn.setOnClickListener(v -> { darkMode = !darkMode; applyTheme(); });
        toolbar.addView(searchInput, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        toolbar.addView(smaller);
        toolbar.addView(larger);
        toolbar.addView(themeBtn);
        root.addView(toolbar);

        ScrollView scroll = new ScrollView(this);
        contentView = new TextView(this);
        contentView.setPadding(24, 20, 24, 48);
        contentView.setTypeface(Typeface.MONOSPACE);
        contentView.setTextSize(fontSize);
        contentView.setTextIsSelectable(true);
        scroll.addView(contentView);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(root);
        try {
            InputStream in = getAssets().open("content/" + ASSET_NAME);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0 && bos.size() < 2_000_000) bos.write(buf, 0, n);
            in.close();
            fullText = bos.toString("UTF-8");
        } catch (Throwable t) {
            fullText = "Could not load text: " + t.getMessage();
        }
        applyTheme();
        contentView.setText(fullText);
    }

    private void applyTheme() {
        root.setBackgroundColor(darkMode ? Color.rgb(15, 23, 42) : Color.WHITE);
        contentView.setTextColor(darkMode ? Color.rgb(226, 232, 240) : Color.rgb(15, 23, 42));
        searchInput.setTextColor(darkMode ? Color.WHITE : Color.BLACK);
    }

    private void applyHighlight(String query) {
        if (query == null || query.trim().isEmpty()) {
            contentView.setText(fullText);
            return;
        }
        SpannableString span = new SpannableString(fullText);
        String lowerFull = fullText.toLowerCase(Locale.US);
        String lowerQ = query.trim().toLowerCase(Locale.US);
        int idx = 0;
        while ((idx = lowerFull.indexOf(lowerQ, idx)) >= 0) {
            span.setSpan(new BackgroundColorSpan(Color.rgb(253, 224, 71)), idx, idx + lowerQ.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            idx += lowerQ.length();
        }
        contentView.setText(span);
    }
}
"""
    }

    fun imageViewerActivityJava(pkg: String, appName: String, assetFileName: String, mimeType: String, isSvg: Boolean): String {
        val safeTitle = escapeJava(appName)
        val safeAsset = escapeJava(assetFileName)
        val safeMime = escapeJava(mimeType)
        if (isSvg) {
            return webViewActivityJava(pkg, "content/$assetFileName", UniversalAppConfig(enableJavaScript = false, enableZoom = true))
        }
        return """package $pkg;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;

public class MainActivity extends Activity {
    private static final String ASSET_NAME = "$safeAsset";
    private float zoom = 1.0f;
    private boolean darkBg = true;
    private FrameLayout canvas;
    private ImageView imageView;
    private File cachedFile;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(24, 24, 24, 16);
        header.setBackgroundColor(Color.rgb(15, 23, 42));
        TextView title = new TextView(this);
        title.setText("$safeTitle");
        title.setTextColor(Color.WHITE);
        title.setTextSize(17f);
        header.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button share = new Button(this);
        share.setText("Share");
        share.setOnClickListener(v -> shareImage());
        header.addView(share);
        root.addView(header);

        canvas = new FrameLayout(this);
        canvas.setBackgroundColor(Color.BLACK);
        imageView = new ImageView(this);
        imageView.setScaleType(ImageView.ScaleType.FIT_CENTER);
        canvas.addView(imageView, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        root.addView(canvas, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.HORIZONTAL);
        controls.setGravity(Gravity.CENTER);
        controls.setPadding(16, 12, 16, 16);
        controls.setBackgroundColor(Color.rgb(30, 41, 59));
        Button zOut = new Button(this); zOut.setText("-");
        zOut.setOnClickListener(v -> { zoom = Math.max(0.5f, zoom - 0.25f); updateScale(); });
        Button reset = new Button(this); reset.setText("100%");
        reset.setOnClickListener(v -> { zoom = 1.0f; updateScale(); });
        Button zIn = new Button(this); zIn.setText("+");
        zIn.setOnClickListener(v -> { zoom = Math.min(4.0f, zoom + 0.25f); updateScale(); });
        Button bgBtn = new Button(this); bgBtn.setText("Backdrop");
        bgBtn.setOnClickListener(v -> { darkBg = !darkBg; canvas.setBackgroundColor(darkBg ? Color.BLACK : Color.WHITE); });
        controls.addView(zOut); controls.addView(reset); controls.addView(zIn); controls.addView(bgBtn);
        root.addView(controls);
        setContentView(root);

        try {
            File dir = new File(getCacheDir(), "shared_exports");
            dir.mkdirs();
            cachedFile = new File(dir, ASSET_NAME);
            if (!cachedFile.exists()) {
                InputStream in = getAssets().open("content/" + ASSET_NAME);
                FileOutputStream out = new FileOutputStream(cachedFile);
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                in.close(); out.close();
            }
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(cachedFile.getAbsolutePath(), opts);
            int sample = 1;
            while (opts.outWidth / sample > 2048 || opts.outHeight / sample > 2048) sample *= 2;
            opts.inJustDecodeBounds = false;
            opts.inSampleSize = sample;
            Bitmap bmp = BitmapFactory.decodeFile(cachedFile.getAbsolutePath(), opts);
            imageView.setImageBitmap(bmp);
        } catch (Throwable t) {
            Toast.makeText(this, "Image error: " + t.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private void updateScale() {
        imageView.setScaleX(zoom);
        imageView.setScaleY(zoom);
    }

    private void shareImage() {
        if (cachedFile == null || !cachedFile.isFile()) return;
        Uri uri = ExportProvider.uriForFile(getPackageName(), cachedFile);
        Intent intent = new Intent(Intent.ACTION_SEND);
        intent.setType("$safeMime");
        intent.putExtra(Intent.EXTRA_STREAM, uri);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivity(Intent.createChooser(intent, "Share image"));
    }
}
"""
    }

    fun mediaPlayerActivityJava(pkg: String, appName: String, assetFileName: String, mimeType: String, isVideo: Boolean): String {
        val safeTitle = escapeJava(appName)
        val safeAsset = escapeJava(assetFileName)
        val safeMime = escapeJava(mimeType)
        return """package $pkg;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;
import android.widget.VideoView;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.Locale;

public class MainActivity extends Activity {
    private static final String ASSET_NAME = "$safeAsset";
    private static final boolean IS_VIDEO = $isVideo;
    private File cachedMedia;
    private VideoView videoView;
    private MediaPlayer audioPlayer;
    private SeekBar seekBar;
    private TextView timeLabel;
    private Button playBtn;
    private boolean looping = false;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable ticker = new Runnable() {
        @Override public void run() {
            updateProgress();
            handler.postDelayed(this, 500L);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.rgb(11, 17, 32));

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(24, 24, 24, 16);
        TextView title = new TextView(this);
        title.setText("$safeTitle");
        title.setTextColor(Color.WHITE);
        title.setTextSize(17f);
        header.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button share = new Button(this);
        share.setText("Share");
        share.setOnClickListener(v -> shareMedia());
        header.addView(share);
        root.addView(header);

        FrameLayout stage = new FrameLayout(this);
        stage.setBackgroundColor(Color.BLACK);
        if (IS_VIDEO) {
            videoView = new VideoView(this);
            stage.addView(videoView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER));
        } else {
            TextView badge = new TextView(this);
            badge.setText("AUDIO PLAYER\n\n$safeAsset");
            badge.setTextColor(Color.rgb(226, 232, 240));
            badge.setTextSize(18f);
            badge.setGravity(Gravity.CENTER);
            stage.addView(badge, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
        root.addView(stage, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        timeLabel = new TextView(this);
        timeLabel.setText("00:00 / 00:00");
        timeLabel.setTextColor(Color.rgb(148, 163, 184));
        timeLabel.setGravity(Gravity.CENTER);
        timeLabel.setPadding(0, 12, 0, 4);
        root.addView(timeLabel);

        seekBar = new SeekBar(this);
        seekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                if (fromUser) {
                    if (IS_VIDEO && videoView != null) videoView.seekTo(progress);
                    else if (audioPlayer != null) audioPlayer.seekTo(progress);
                }
            }
            @Override public void onStartTrackingTouch(SeekBar sb) {}
            @Override public void onStopTrackingTouch(SeekBar sb) {}
        });
        root.addView(seekBar);

        LinearLayout controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.HORIZONTAL);
        controls.setGravity(Gravity.CENTER);
        controls.setPadding(16, 12, 16, 24);
        playBtn = new Button(this);
        playBtn.setText("Pause");
        playBtn.setOnClickListener(v -> togglePlay());
        Button loopBtn = new Button(this);
        loopBtn.setText("Loop: Off");
        loopBtn.setOnClickListener(v -> {
            looping = !looping;
            loopBtn.setText(looping ? "Loop: On" : "Loop: Off");
            if (audioPlayer != null) audioPlayer.setLooping(looping);
        });
        controls.addView(playBtn);
        controls.addView(loopBtn);
        root.addView(controls);
        setContentView(root);

        try {
            File dir = new File(getCacheDir(), "shared_exports");
            dir.mkdirs();
            cachedMedia = new File(dir, ASSET_NAME);
            if (!cachedMedia.exists()) {
                InputStream in = getAssets().open("content/" + ASSET_NAME);
                FileOutputStream out = new FileOutputStream(cachedMedia);
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                in.close(); out.close();
            }
            if (IS_VIDEO) {
                videoView.setVideoPath(cachedMedia.getAbsolutePath());
                videoView.setOnPreparedListener(mp -> {
                    mp.setLooping(looping);
                    seekBar.setMax(Math.max(1, mp.getDuration()));
                    videoView.start();
                    handler.post(ticker);
                });
                videoView.setOnCompletionListener(mp -> { if (!looping) playBtn.setText("Play"); });
            } else {
                audioPlayer = MediaPlayer.create(this, Uri.fromFile(cachedMedia));
                if (audioPlayer != null) {
                    audioPlayer.setLooping(looping);
                    seekBar.setMax(Math.max(1, audioPlayer.getDuration()));
                    audioPlayer.start();
                    handler.post(ticker);
                }
            }
        } catch (Throwable t) {
            Toast.makeText(this, "Media error: " + t.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private void togglePlay() {
        if (IS_VIDEO && videoView != null) {
            if (videoView.isPlaying()) { videoView.pause(); playBtn.setText("Play"); }
            else { videoView.start(); playBtn.setText("Pause"); }
        } else if (audioPlayer != null) {
            if (audioPlayer.isPlaying()) { audioPlayer.pause(); playBtn.setText("Play"); }
            else { audioPlayer.start(); playBtn.setText("Pause"); }
        }
    }

    private void updateProgress() {
        int pos = 0, dur = 0;
        if (IS_VIDEO && videoView != null) { pos = videoView.getCurrentPosition(); dur = videoView.getDuration(); }
        else if (audioPlayer != null) { pos = audioPlayer.getCurrentPosition(); dur = audioPlayer.getDuration(); }
        if (dur > 0) {
            seekBar.setMax(dur);
            seekBar.setProgress(pos);
            timeLabel.setText(fmt(pos) + " / " + fmt(dur));
        }
    }

    private String fmt(int ms) {
        int sec = Math.max(0, ms / 1000);
        return String.format(Locale.US, "%02d:%02d", sec / 60, sec % 60);
    }

    private void shareMedia() {
        if (cachedMedia == null || !cachedMedia.isFile()) return;
        Uri uri = ExportProvider.uriForFile(getPackageName(), cachedMedia);
        Intent intent = new Intent(Intent.ACTION_SEND);
        intent.setType("$safeMime");
        intent.putExtra(Intent.EXTRA_STREAM, uri);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivity(Intent.createChooser(intent, "Share media"));
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (IS_VIDEO && videoView != null && videoView.isPlaying()) videoView.pause();
        if (audioPlayer != null && audioPlayer.isPlaying()) audioPlayer.pause();
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacks(ticker);
        try { if (audioPlayer != null) audioPlayer.release(); } catch (Throwable ignored) {}
        super.onDestroy();
    }
}
"""
    }

    fun consoleRunnerActivityJava(pkg: String, appName: String, invokeExprJava: String): String {
        val safeTitle = escapeJava(appName)
        return """package $pkg;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;

public class MainActivity extends Activity {
    private TextView outputView;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.rgb(15, 23, 42));

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(24, 24, 24, 16);
        TextView title = new TextView(this);
        title.setText("$safeTitle");
        title.setTextColor(Color.WHITE);
        title.setTextSize(17f);
        header.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button runBtn = new Button(this); runBtn.setText("Run");
        runBtn.setOnClickListener(v -> runEntry());
        Button copyBtn = new Button(this); copyBtn.setText("Copy");
        copyBtn.setOnClickListener(v -> {
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("Output", outputView.getText()));
            Toast.makeText(this, "Copied output", Toast.LENGTH_SHORT).show();
        });
        header.addView(runBtn); header.addView(copyBtn);
        root.addView(header);

        ScrollView scroll = new ScrollView(this);
        outputView = new TextView(this);
        outputView.setPadding(24, 20, 24, 48);
        outputView.setTypeface(Typeface.MONOSPACE);
        outputView.setTextColor(Color.rgb(134, 239, 172));
        outputView.setTextSize(14f);
        outputView.setTextIsSelectable(true);
        scroll.addView(outputView);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);
        runEntry();
    }

    private void runEntry() {
        outputView.setText("Running...\n");
        new Thread(() -> {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            PrintStream ps = new PrintStream(bos);
            PrintStream oldOut = System.out;
            PrintStream oldErr = System.err;
            try {
                System.setOut(ps);
                System.setErr(ps);
                $invokeExprJava
            } catch (Throwable t) {
                t.printStackTrace(ps);
            } finally {
                System.setOut(oldOut);
                System.setErr(oldErr);
                ps.flush();
            }
            String result = bos.toString();
            if (result.isEmpty()) result = "(Program finished with no console output)";
            final String finalOut = result;
            runOnUiThread(() -> outputView.setText(finalOut));
        }).start();
    }
}
"""
    }

    fun genericFileVaultActivityJava(
        pkg: String,
        appName: String,
        assetFileName: String,
        mimeType: String,
        fileSizeBytes: Long,
        sha256: String
    ): String {
        val safeTitle = escapeJava(appName)
        val safeAsset = escapeJava(assetFileName)
        val safeMime = escapeJava(mimeType)
        val safeSha = escapeJava(sha256)
        return """package $pkg;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;

public class MainActivity extends Activity {
    private static final String ASSET_NAME = "$safeAsset";
    private File extracted;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        root.setPadding(48, 64, 48, 64);
        root.setBackgroundColor(Color.rgb(15, 23, 42));

        TextView title = new TextView(this);
        title.setText("$safeTitle");
        title.setTextColor(Color.WHITE);
        title.setTextSize(22f);
        title.setGravity(Gravity.CENTER);
        root.addView(title);

        TextView meta = new TextView(this);
        meta.setText("\nFile: " + ASSET_NAME +
            "\nMIME: $safeMime" +
            "\nSize: $fileSizeBytes bytes" +
            "\nSHA-256:\n$safeSha\n");
        meta.setTextColor(Color.rgb(148, 163, 184));
        meta.setTextSize(13f);
        meta.setGravity(Gravity.CENTER);
        root.addView(meta);

        Button openBtn = new Button(this);
        openBtn.setText("Open With...");
        openBtn.setOnClickListener(v -> openOrShare(false));
        Button shareBtn = new Button(this);
        shareBtn.setText("Share File");
        shareBtn.setOnClickListener(v -> openOrShare(true));
        root.addView(openBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(shareBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        setContentView(root);
        ensureExtracted();
    }

    private File ensureExtracted() {
        if (extracted != null && extracted.isFile()) return extracted;
        try {
            File dir = new File(getCacheDir(), "shared_exports");
            dir.mkdirs();
            extracted = new File(dir, ASSET_NAME);
            InputStream in = getAssets().open("embedded/" + ASSET_NAME);
            FileOutputStream out = new FileOutputStream(extracted);
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            in.close(); out.close();
        } catch (Throwable t) {
            Toast.makeText(this, "Extract error: " + t.getMessage(), Toast.LENGTH_LONG).show();
        }
        return extracted;
    }

    private void openOrShare(boolean share) {
        File f = ensureExtracted();
        if (f == null || !f.isFile()) return;
        Uri uri = ExportProvider.uriForFile(getPackageName(), f);
        try {
            if (share) {
                Intent intent = new Intent(Intent.ACTION_SEND);
                intent.setType("$safeMime");
                intent.putExtra(Intent.EXTRA_STREAM, uri);
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                startActivity(Intent.createChooser(intent, "Share " + ASSET_NAME));
            } else {
                Intent intent = new Intent(Intent.ACTION_VIEW);
                intent.setDataAndType(uri, "$safeMime");
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                startActivity(Intent.createChooser(intent, "Open " + ASSET_NAME));
            }
        } catch (Throwable t) {
            Toast.makeText(this, "No app found to open this file.", Toast.LENGTH_SHORT).show();
        }
    }
}
"""
    }

    fun archiveBrowserActivityJava(pkg: String, appName: String, entriesList: List<String>): String {
        val safeTitle = escapeJava(appName)
        val joined = entriesList.take(300).joinToString("\\n") { escapeJava(it) }
        return """package $pkg;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.ListView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;

public class MainActivity extends Activity {
    private static final String[] FILES = "$joined".isEmpty() ? new String[0] : "$joined".split("\\n");

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.WHITE);

        TextView header = new TextView(this);
        header.setText("$safeTitle (" + FILES.length + " files)");
        header.setTextColor(Color.WHITE);
        header.setTextSize(17f);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(28, 28, 28, 28);
        header.setBackgroundColor(Color.rgb(15, 23, 42));
        root.addView(header);

        ListView list = new ListView(this);
        list.setAdapter(new ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, FILES));
        list.setOnItemClickListener((parent, view, position, id) -> shareEntry(FILES[position]));
        root.addView(list, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);
    }

    private void shareEntry(String relPath) {
        try {
            File dir = new File(getCacheDir(), "shared_exports");
            dir.mkdirs();
            String safeName = new File(relPath).getName();
            File outFile = new File(dir, safeName);
            InputStream in = getAssets().open("bundle/" + relPath);
            FileOutputStream out = new FileOutputStream(outFile);
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            in.close(); out.close();
            Uri uri = ExportProvider.uriForFile(getPackageName(), outFile);
            Intent intent = new Intent(Intent.ACTION_SEND);
            intent.setType("*/*");
            intent.putExtra(Intent.EXTRA_STREAM, uri);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(intent, "Share " + safeName));
        } catch (Throwable t) {
            Toast.makeText(this, "Could not open file: " + t.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }
}
"""
    }
}
