package chat.dclaze.tether.browser;

import android.app.AlertDialog;
import android.content.Context;
import android.net.Uri;
import android.util.AtomicFile;
import android.webkit.*;
import android.widget.Toast;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.Executors;
import org.json.JSONObject;

/** An independent local origin per approved bundle. Never expose a native bridge here. */
final class LocalSurface {
    private static final java.util.concurrent.Executor IO = Executors.newSingleThreadExecutor();
    private static final String ROOT = "index.html";
    final String title, id, origin;
    final boolean app;
    final WebView view;
    private final Map<String,String> files = new HashMap<>();
    private boolean ready;
    private static final String POLICY = "default-src 'none'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; "
        + "media-src 'self' data:; font-src 'self' data:; connect-src 'none'; object-src 'none'; worker-src 'none'; "
        + "frame-src 'none'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'; ";

    static String title(JSONObject doc) {
        String name = doc.optString("title", "Preview");
        return name.matches("[\\p{L}\\p{N} ._-]{1,48}") ? name : "Preview";
    }

    LocalSurface(Context context, JSONObject doc) throws Exception {
        title = title(doc);
        id = doc.optString("surface", "");
        app = "app".equals(doc.getString("format"));
        String source = doc.getString("source");
        if (app) {
            if (!id.matches("[A-Za-z0-9_-]{1,48}")) throw new IOException();
            JSONObject map = new JSONObject(source);
            if (map.length() > 256) throw new IOException();
            for (Iterator<String> keys = map.keys(); keys.hasNext();) {
                String key = keys.next();
                if (!key.matches("[a-zA-Z0-9_./-]{1,150}") || key.contains("..") || key.startsWith("/")
                        || !(map.get(key) instanceof String)) throw new IOException();
                files.put(key, map.getString(key));
            }
        } else if ("html".equals(doc.getString("format"))) files.put(ROOT, source);
        else throw new IOException();
        if (!files.containsKey(ROOT) || files.get(ROOT).isEmpty()) throw new IOException();
        byte[] digest = MessageDigest.getInstance("SHA-256")
            .digest((id + "\n" + source).getBytes(StandardCharsets.UTF_8));
        StringBuilder subdomain = new StringBuilder();
        for (int i = 0; i < 24; i++) subdomain.append(String.format(Locale.ROOT, "%02x", digest[i]));
        origin = "https://" + subdomain + ".tether-local.invalid";
        view = new WebView(context);
        WebSettings settings = view.getSettings();
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setBlockNetworkLoads(true);
        settings.setJavaScriptEnabled(app);
        settings.setDomStorageEnabled(app);
        settings.setSaveFormData(false);
        settings.setAllowFileAccessFromFileURLs(false);
        settings.setAllowUniversalAccessFromFileURLs(false);
        settings.setGeolocationEnabled(false);
        settings.setSupportMultipleWindows(false);
        settings.setJavaScriptCanOpenWindowsAutomatically(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        view.setImportantForAutofill(android.view.View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        view.setDownloadListener((u,a,d,t,n) -> {});
        CookieManager.getInstance().setAcceptThirdPartyCookies(view, false);
        view.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest request) {
                String path = path(request.getUrl());
                return !path.endsWith(".html") || !files.containsKey(path);
            }
            @Override public void onPageStarted(WebView v, String url, android.graphics.Bitmap icon) { ready = false; }
            @Override public void onPageFinished(WebView v, String url) { ready = files.containsKey(path(Uri.parse(url))); }
            @Override public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest request) {
                String key = path(request.getUrl()), value = files.get(key);
                if (value != null && "GET".equals(request.getMethod())) {
                    String type = MimeTypeMap.getSingleton().getMimeTypeFromExtension(MimeTypeMap.getFileExtensionFromUrl(key));
                    if (key.endsWith(".js")) type = "text/javascript";
                    if (key.endsWith(".css")) type = "text/css";
                    if (key.endsWith(".html")) type = "text/html";
                    byte[] bytes = null;
                    if (type != null && type.startsWith("image/") && value.startsWith("data:" + type + ";base64,")) {
                        try { bytes = android.util.Base64.decode(value.substring(value.indexOf(',')+1), android.util.Base64.DEFAULT); }
                        catch (IllegalArgumentException ignored) { }
                    } else if (type != null && (type.startsWith("text/") || type.equals("application/json") || type.equals("image/svg+xml")))
                        bytes = value.getBytes(StandardCharsets.UTF_8);
                    if (bytes != null) {
                        Map<String,String> headers = new HashMap<>();
                        headers.put("Cache-Control","no-store");
                        headers.put("X-Content-Type-Options","nosniff");
                        headers.put("Content-Security-Policy", POLICY + (app ? "script-src 'self' 'unsafe-inline'" : "script-src 'none'"));
                        return new WebResourceResponse(type, "UTF-8", 200, "OK", headers, new ByteArrayInputStream(bytes));
                    }
                }
                return new WebResourceResponse("text/plain","UTF-8",403,"Blocked",Collections.emptyMap(),new ByteArrayInputStream(new byte[0]));
            }
        });
        view.loadUrl(origin + "/" + ROOT);
    }
    private String path(Uri uri) {
        if (!"https".equals(uri.getScheme()) || !origin.equals("https://" + uri.getEncodedAuthority())) return "";
        String p = uri.getPath();
        return p == null || p.length() < 2 ? "" : p.substring(1);
    }
    boolean patch(JSONObject doc) throws Exception {
        if (!ready || !app || !id.equals(doc.getString("surface"))) return false;
        String source = doc.getString("source");
        if (source.length() > 64000) return false;
        new JSONObject(source);
        view.evaluateJavascript("window.dispatchEvent(new CustomEvent('tetherpatch',{detail:JSON.parse("
                + JSONObject.quote(source) + ")}))", null);
        return true;
    }
    private static File directory(Context context) { return new File(context.getNoBackupFilesDir(),"surfaces"); }
    void save(MainActivity activity, JSONObject doc) {
        File dir = directory(activity);
        IO.execute(() -> {
            AtomicFile file = new AtomicFile(new File(dir, Uri.parse(origin).getHost() + ".json"));
            FileOutputStream output = null;
            try {
                dir.mkdirs();
                File[] entries = dir.listFiles();
                if (!file.getBaseFile().exists() && (entries == null || entries.length >= 16)) throw new IOException();
                output = file.startWrite();
                output.write(doc.toString().getBytes(StandardCharsets.UTF_8));
                file.finishWrite(output);
                activity.runOnUiThread(activity::refreshApps);
            } catch (Exception failure) {
                if (output != null) file.failWrite(output);
                activity.runOnUiThread(() -> Toast.makeText(activity,"Could not save app", Toast.LENGTH_SHORT).show());
            }
        });
    }
    static void open(MainActivity activity, File file) {
        IO.execute(() -> {
            try {
                JSONObject doc = read(file);
                activity.runOnUiThread(() -> activity.showSurface(doc,false));
            } catch (Exception ignored) { activity.runOnUiThread(activity::refreshApps); }
        });
    }

    static void listApps(MainActivity activity, java.util.function.BiConsumer<List<String>,List<File>> result) {
        IO.execute(() -> {
            File[] entries = directory(activity).listFiles((dir,name) -> name.endsWith(".json"));
            List<String> names = new ArrayList<>();
            List<File> apps = new ArrayList<>();
            if (entries != null) {
                Arrays.sort(entries, Comparator.comparingLong(File::lastModified).reversed());
                for (File file: entries) try {
                    JSONObject doc = read(file);
                    names.add(title(doc)); apps.add(file);
                } catch (Exception ignored) {}
            }
            activity.runOnUiThread(() -> {
                if (activity.isDestroyed() || activity.isFinishing()) return;
                result.accept(names,apps);
            });
        });
    }

    static void library(MainActivity activity) {
        listApps(activity,(names, apps) -> {
                AlertDialog.Builder menu = new AlertDialog.Builder(activity).setTitle("Apps");
                if (apps.isEmpty()) menu.setMessage("Apps you accept from your agent will appear here.");
                else menu.setItems(names.toArray(new String[0]), (dialog,index) -> {
                    File file = apps.get(index);
                    new AlertDialog.Builder(activity).setTitle(names.get(index))
                        .setPositiveButton("Open", (d,i) -> IO.execute(() -> {
                            try {
                                JSONObject doc = read(file);
                                activity.runOnUiThread(() -> activity.showSurface(doc,false));
                            } catch (Exception ignored) {}
                        })).setNeutralButton("Remove", (d,i) -> {
                            WebStorage.getInstance().deleteOrigin("https://" + file.getName().replace(".json",""));
                            IO.execute(() -> { new AtomicFile(file).delete(); activity.runOnUiThread(activity::refreshApps); });
                        }).setNegativeButton("Cancel",null).show();
                });
                menu.show();
        });
    }
    private static JSONObject read(File file) throws Exception {
        return new JSONObject(new String(new AtomicFile(file).readFully(), StandardCharsets.UTF_8));
    }
}
