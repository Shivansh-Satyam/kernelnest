package dev.pocketvm.app;

import android.annotation.SuppressLint;
import android.net.Uri;
import android.webkit.ConsoleMessage;
import android.webkit.MimeTypeMap;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Shows a web page of the user's project, or what a web server in the machine offers. The project appears under an address of its own,
 * so that modules and fetch work as on a real site, and the page can read no other file.
 */
@SuppressLint("ViewConstructor")
final class CodeWeb extends WebView {
    record Message(String text, String file, int line, boolean bad) {}

    private static final String HOST = "project.localhost";
    private final Consumer<Message> console;
    /** The folder that the page may read. */
    private File root;

    @SuppressLint("SetJavaScriptEnabled")
    CodeWeb(CodeActivity a, Consumer<Message> console) {
        super(a);
        this.console = console;
        setBackgroundColor(0xFFFFFFFF);
        WebSettings s = getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setBuiltInZoomControls(true);
        s.setDisplayZoomControls(false);
        s.setCacheMode(WebSettings.LOAD_NO_CACHE);
        setWebChromeClient(new WebChromeClient() {
            @Override public boolean onConsoleMessage(ConsoleMessage m) {
                Uri u = Uri.parse(m.sourceId() == null ? "" : m.sourceId());
                console.accept(new Message(m.message(), HOST.equals(u.getHost()) ? u.getPath() : null, m.lineNumber(), m.messageLevel() == ConsoleMessage.MessageLevel.ERROR));
                return true;
            }
        });
        setWebViewClient(new WebViewClient() {
            @Override public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) { return HOST.equals(r.getUrl().getHost()) ? serve(r.getUrl().getPath()) : null; }
            @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                String s = r.getUrl().getScheme();
                return !"http".equals(s) && !"https".equals(s);   // a page must not start other apps by itself
            }
            @Override public void onReceivedError(WebView v, WebResourceRequest r, android.webkit.WebResourceError e) {
                if (r.isForMainFrame()) console.accept(new Message("The page did not load: " + e.getDescription(), null, 0, true));
            }
            @Override public boolean onRenderProcessGone(WebView v, android.webkit.RenderProcessGoneDetail d) {
                a.webGone();   // Android took its memory, or the page crashed it
                return true;
            }
        });
    }

    void page(File root, File f) {
        this.root = root;
        String path = f.getPath().substring(root.getPath().length());
        loadUrl(new Uri.Builder().scheme("https").authority(HOST).path(path).build().toString());
    }

    void site(String url) { root = null; loadUrl(url); }

    private WebResourceResponse serve(String path) {
        File dir = root;
        try {
            if (dir != null && path != null) {
                File f = new File(dir, path);
                if (f.isDirectory()) f = new File(f, "index.html");
                if (f.getCanonicalPath().startsWith(dir.getCanonicalPath() + "/") && f.isFile()) {
                    WebResourceResponse r = new WebResourceResponse(type(f.getName()), text(type(f.getName())) ? "utf-8" : null, new FileInputStream(f));
                    r.setResponseHeaders(Map.of("Cache-Control", "no-store"));
                    return r;
                }
            }
        } catch (IOException e) { /* the same as if it were not there */ }
        if (path != null && !path.equals("/favicon.ico")) post(() -> console.accept(new Message("Not found: " + path, null, 0, true)));
        return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found", Map.of(), new ByteArrayInputStream(new byte[0]));
    }

    private static boolean text(String type) { return type.startsWith("text/") || type.endsWith("json") || type.endsWith("xml"); }

    private static String type(String n) {
        String ext = n.substring(n.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
        return switch (ext) {   // modules only load with exactly the right type
            case "js", "mjs" -> "text/javascript";
            case "html", "htm" -> "text/html";
            case "css" -> "text/css";
            case "json" -> "application/json";
            case "svg" -> "image/svg+xml";
            case "wasm" -> "application/wasm";
            default -> { String t = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext); yield t == null ? "text/plain" : t; }
        };
    }
}
