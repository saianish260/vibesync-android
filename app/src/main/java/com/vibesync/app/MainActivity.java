package com.vibesync.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Message;
import android.text.InputType;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.EditText;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URISyntaxException;
import java.net.URL;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * VibeSync: one full-screen WebView that loads the deployed Streamlit app.
 *
 * The URL comes from the build (BuildConfig.VIBESYNC_URL) if one was given;
 * otherwise the app asks for it on first launch and remembers it. It can be
 * changed later from the "Change URL" link on the offline screen.
 *
 * Only AndroidX dependency: Credential Manager, for Google sign-in. Permissions: INTERNET, plus POST_NOTIFICATIONS and RECEIVE_BOOT_COMPLETED
 * for new-episode reminders (see Bridge, ReminderReceiver) and the "Tonight's pick" widget (PickWidget).
 */
public class MainActivity extends Activity {

    private static final String PREFS = "vibesync";
    private static final String KEY_URL = "app_url";
    private static final String SETTINGS_SCHEME = "vibesync";
    /** Widget / notification taps: the VibeSync title id to open (the page picks it up through the bridge). */
    static final String EXTRA_OPEN = "vs_open";

    /** OTT website host -> Android app package (must match <queries> in AndroidManifest.xml). */
    private static final Map<String, String[]> APPS = new LinkedHashMap<>();
    static {
        APPS.put("netflix.com", new String[]{"com.netflix.mediaclient", "Netflix"});
        APPS.put("primevideo.com", new String[]{"com.amazon.avod.thirdpartyclient", "Prime Video"});
        APPS.put("hotstar.com", new String[]{"in.startv.hotstar", "JioHotstar"});
        APPS.put("jiohotstar.com", new String[]{"in.startv.hotstar", "JioHotstar"});
        APPS.put("crunchyroll.com", new String[]{"com.crunchyroll.crunchyroid", "Crunchyroll"});
        APPS.put("sonyliv.com", new String[]{"com.sonyliv", "Sony LIV"});
        APPS.put("zee5.com", new String[]{"com.graymatrix.did", "ZEE5"});
        APPS.put("fancode.com", new String[]{"com.dream11sportsguru", "FanCode"});
        APPS.put("aha.video", new String[]{"ahaflix.tv", "aha"});
        APPS.put("tv.apple.com", new String[]{"com.apple.atve.androidtv.appletv", "Apple TV"});
        APPS.put("youtube.com", new String[]{"com.google.android.youtube", "YouTube"});
        APPS.put("youtu.be", new String[]{"com.google.android.youtube", "YouTube"});
        // movie tickets
        APPS.put("sunnxt.com", new String[]{"com.suntv.sunnxt", "Sun NXT"});
        APPS.put("in.bookmyshow.com", new String[]{"com.bt.bms", "BookMyShow"});
        APPS.put("district.in", new String[]{"com.application.zomato.district", "District"});
    }
    /** Apps whose website works fine when the app isn't installed (no Play Store detour). */
    private static final java.util.Set<String> WEB_OK = new java.util.HashSet<>(java.util.Arrays.asList(
            "com.google.android.youtube", "com.bt.bms", "com.application.zomato.district"));
    /** Ticket apps: if one can't take the exact link, open the app itself rather than its website. */
    private static final java.util.Set<String> TICKET_APPS = new java.util.HashSet<>(java.util.Arrays.asList(
            "com.bt.bms", "com.application.zomato.district"));

    private String appUrl = "";
    /** True while the WebView shows a TMDB / JustWatch watch page on the way to an OTT title. */
    private boolean inWatchFlow = false;
    private WebView web;
    private android.widget.FrameLayout root;
    // a trailer's fullscreen (YouTube's ⤢ button): the video fills the screen, landscape, bars hidden
    private android.view.View fsView;
    private WebChromeClient.CustomViewCallback fsCb;
    private android.webkit.ValueCallback<Uri[]> fileCb;
    private static final int REQ_FILE_CHOOSER = 4102;
    private int fsOrient, fsUi;
    /** Shown over the page while it loads (Streamlit's grey screens, the half-built page), until the page says it's ready. */
    private android.view.View splash;
    private final android.os.Handler ui = new android.os.Handler(android.os.Looper.getMainLooper());
    /** Opening the app's own address (…streamlit.app/~/+/) skips Streamlit Cloud's outer page; if that fails, the normal address. */
    private boolean triedDirect = false, fellBack = false;
    private static final String KEY_DIRECT_FAIL = "direct_fail_at";
    /** The page in the main frame; the JS bridge only answers while it's the VibeSync site. */
    private volatile String mainUrl = "";
    private volatile boolean isInForeground = false, needsReload = false, offlineRetried = false;
    private long resumedAt = 0L;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        CrashNote.install(this);                       // if VibeSync ever closes unexpectedly, keep the details
        CrashNote.offer(this);                         // …and offer to copy them the next time it opens

        web = new WebView(this);
        web.setBackgroundColor(getColor(R.color.vs_background));

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);        // Streamlit's UI is JavaScript
        s.setDomStorageEnabled(true);        // Streamlit uses localStorage/sessionStorage
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setSupportMultipleWindows(true);   // route target=_blank links to onCreateWindow
        s.setJavaScriptCanOpenWindowsAutomatically(true);
        s.setUserAgentString(s.getUserAgentString() + " VibeSyncApp/" + BuildConfig.VERSION_NAME);  // lets the page know links are handled natively
        web.addJavascriptInterface(new Bridge(this, () -> isAppUrl(Uri.parse(mainUrl))), "VibeSyncApp");

        web.setWebViewClient(new WebViewClient() {
            /*
             * Android can stop the page's own process when memory runs low (often while Google's account picker
             * is on top). Without this, the whole app would close. Instead VibeSync starts the page again; a Google
             * sign-in that finished meanwhile is picked up by the page when it's back (Bridge.authLast).
             */
            @Override
            public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                try { if (view.getParent() instanceof android.view.ViewGroup) ((android.view.ViewGroup) view.getParent()).removeView(view); } catch (Exception ignored) { }
                try { view.destroy(); } catch (Exception ignored) { }
                if (view == web) {
                    web = null;
                    if (isInForeground) recreate();
                    else needsReload = true;
                }
                return true;
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                if (SETTINGS_SCHEME.equals(uri.getScheme())) {
                    askForUrl();
                    return true;
                }
                String scheme = uri.getScheme() == null ? "" : uri.getScheme();
                if (!"intent".equals(scheme) && isAppUrl(uri)) { inWatchFlow = false; return false; }
                // TMDB / JustWatch watch pages load inside VibeSync; the provider link they lead to
                // (often via a redirect) is caught below and opened in that app at the exact title.
                if (isWatchHost(uri.getHost()) && resolveWatchPage(uri)) return true;
                if (isWatchHost(uri.getHost())) { inWatchFlow = true; return false; }
                if (inWatchFlow && appFor(uri.getHost()) == null && (scheme.equals("https") || scheme.equals("http"))) return false;
                openExternally(uri);
                return true;
            }

            @Override
            public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
                if (url != null) mainUrl = url;
                if (url != null && isAppUrl(Uri.parse(url))) inWatchFlow = false;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                if (url != null && isAppUrl(Uri.parse(url))) {
                    offlineRetried = false;
                    view.evaluateJavascript(HIDE_HOST_BADGES, null);
                    if (phoneInject == null) phoneInject = buildPhoneInject();
                    view.evaluateJavascript(phoneInject, null);
                }
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                if (!request.isForMainFrame()) return;
                if (triedDirect && !fellBack) { fallBack(); return; }
                if (!offlineRetried && System.currentTimeMillis() - resumedAt < 10_000L) {
                    offlineRetried = true;
                    ui.postDelayed(() -> { if (web != null && isInForeground) web.reload(); }, 900);
                    return;
                }
                showOffline();
            }

            @Override
            public void onReceivedHttpError(WebView view, WebResourceRequest request, android.webkit.WebResourceResponse response) {
                if (request.isForMainFrame() && response != null && response.getStatusCode() >= 400 && triedDirect && !fellBack) fallBack();
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onCreateWindow(WebView view, boolean isDialog, boolean isUserGesture, Message resultMsg) {
                // Trailer / "Watch on" links open in YouTube, JioHotstar, etc.
                WebView catcher = new WebView(MainActivity.this);
                catcher.setWebViewClient(new WebViewClient() {
                    @Override
                    public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                        openExternally(r.getUrl());
                        v.destroy();
                        return true;
                    }
                });
                ((WebView.WebViewTransport) resultMsg.obj).setWebView(catcher);
                resultMsg.sendToTarget();
                return true;
            }

            @Override
            public boolean onShowFileChooser(WebView view, android.webkit.ValueCallback<Uri[]> cb, FileChooserParams params) {
                if (fileCb != null) fileCb.onReceiveValue(null);
                fileCb = cb;
                try {
                    Intent intent = params != null ? params.createIntent() : new Intent(Intent.ACTION_GET_CONTENT);
                    intent.addCategory(Intent.CATEGORY_OPENABLE);
                    if (intent.getType() == null || intent.getType().isEmpty()) intent.setType("*/*");
                    startActivityForResult(intent, REQ_FILE_CHOOSER);
                    return true;
                } catch (Exception e) {
                    fileCb = null;
                    return false;
                }
            }

            /** YouTube's fullscreen button: play the trailer across the whole screen, sideways like the YouTube app. */
            @Override
            public void onShowCustomView(android.view.View view, CustomViewCallback cb) {
                if (fsView != null) { cb.onCustomViewHidden(); return; }
                fsView = view; fsCb = cb;
                view.setBackgroundColor(0xFF000000);
                root.addView(view, new android.widget.FrameLayout.LayoutParams(-1, -1));
                web.setVisibility(android.view.View.GONE);          // nothing drawn behind the video: no flicker
                if (splash != null) splash.setVisibility(android.view.View.GONE);
                fsOrient = getRequestedOrientation();
                setRequestedOrientation(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);   // either way you tilt it
                getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                android.view.View d = getWindow().getDecorView();
                fsUi = d.getSystemUiVisibility();
                d.setSystemUiVisibility(android.view.View.SYSTEM_UI_FLAG_FULLSCREEN | android.view.View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | android.view.View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | android.view.View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | android.view.View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION | android.view.View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
            }

            @Override
            public void onHideCustomView() { exitFullscreen(); }
        });

        root = new android.widget.FrameLayout(this);
        root.addView(web, new android.widget.FrameLayout.LayoutParams(-1, -1));
        splash = buildSplash();
        root.addView(splash, new android.widget.FrameLayout.LayoutParams(-1, -1));
        setContentView(root);
        ui.postDelayed(this::hideSplash, 15000);       // never stays longer than this

        takeOpenIntent(getIntent());
        appUrl = prefs().getString(KEY_URL, BuildConfig.VIBESYNC_URL);
        if (savedInstanceState != null && !appUrl.isEmpty()) {
            web.restoreState(savedInstanceState);
        } else if (appUrl.isEmpty()) {
            showWelcome();
            askForUrl();
        } else {
            web.loadUrl(startUrl(appUrl));
            if (triedDirect) ui.postDelayed(this::checkDirect, 12000);
        }
    }

    /** The app's own address (skips Streamlit Cloud's outer page and its loading screen), unless it failed lately. */
    private String startUrl(String url) {
        Uri u = Uri.parse(url);
        String host = u.getHost() == null ? "" : u.getHost();
        String path = u.getPath() == null ? "" : u.getPath();
        boolean failedLately = System.currentTimeMillis() - prefs().getLong(KEY_DIRECT_FAIL, 0) < 24L * 3600_000L;
        if (!host.endsWith(".streamlit.app") || !(path.isEmpty() || path.equals("/")) || failedLately) return url;
        triedDirect = true;
        return u.buildUpon().path("/~/+/").build().toString();
    }

    /** The direct address didn't work: use the normal one (and don't try the direct one again for a day). */
    private void fallBack() {
        if (!triedDirect || fellBack || web == null) return;
        fellBack = true;
        prefs().edit().putLong(KEY_DIRECT_FAIL, System.currentTimeMillis()).apply();
        hideSplash();                                   // Streamlit Cloud's own page may need a tap (e.g. to wake the app)
        web.loadUrl(appUrl);
    }

    /** 12 s in: if the direct address didn't bring up a Streamlit app (asleep, changed…), use the normal one. */
    private void checkDirect() {
        if (!triedDirect || fellBack || web == null || splash == null || splash.getVisibility() != android.view.View.VISIBLE) return;
        web.evaluateJavascript("!!document.querySelector('.stApp,[data-testid=\"stApp\"]')", v -> { if (!"true".equals(v)) fallBack(); });
    }

    /** The loading screen: app icon, VibeSync and a spinner, centred on any screen (same look as the website's). */
    private android.view.View buildSplash() {
        float dp = getResources().getDisplayMetrics().density;
        android.widget.FrameLayout screen = new android.widget.FrameLayout(this);
        screen.setBackgroundColor(getColor(R.color.vs_background));
        screen.setClickable(true);                      // the half-loaded page underneath can't be tapped
        android.widget.LinearLayout box = new android.widget.LinearLayout(this);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        box.setGravity(android.view.Gravity.CENTER_HORIZONTAL);

        android.widget.ImageView logo = new android.widget.ImageView(this);
        logo.setImageResource(R.mipmap.ic_launcher);
        logo.setScaleType(android.widget.ImageView.ScaleType.CENTER_CROP);
        final float r = 22 * dp;
        logo.setOutlineProvider(new android.view.ViewOutlineProvider() {
            @Override public void getOutline(android.view.View v, android.graphics.Outline o) { o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), r); }
        });
        logo.setClipToOutline(true);
        logo.setElevation(10 * dp);
        android.widget.LinearLayout.LayoutParams lp = new android.widget.LinearLayout.LayoutParams((int) (84 * dp), (int) (84 * dp));
        lp.gravity = android.view.Gravity.CENTER_HORIZONTAL;
        box.addView(logo, lp);

        android.widget.TextView name = new android.widget.TextView(this);
        name.setText(android.text.Html.fromHtml("Vibe<font color='#FFB547'>Sync</font>", android.text.Html.FROM_HTML_MODE_LEGACY));
        name.setTextColor(0xFFF6F2EC);
        name.setTextSize(30);
        name.setTypeface(android.graphics.Typeface.create(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD));
        name.setLetterSpacing(-0.03f);
        name.setGravity(android.view.Gravity.CENTER);
        android.widget.LinearLayout.LayoutParams np = new android.widget.LinearLayout.LayoutParams(-2, -2);
        np.gravity = android.view.Gravity.CENTER_HORIZONTAL;
        np.topMargin = (int) (16 * dp);
        np.bottomMargin = (int) (16 * dp);
        box.addView(name, np);

        android.widget.ProgressBar spin = new android.widget.ProgressBar(this);
        spin.setIndeterminateTintList(android.content.res.ColorStateList.valueOf(getColor(R.color.vs_accent)));
        android.widget.LinearLayout.LayoutParams sp = new android.widget.LinearLayout.LayoutParams((int) (30 * dp), (int) (30 * dp));
        sp.gravity = android.view.Gravity.CENTER_HORIZONTAL;
        box.addView(spin, sp);

        screen.addView(box, new android.widget.FrameLayout.LayoutParams(-2, -2, android.view.Gravity.CENTER));
        return screen;
    }

    /** The page is ready (assets/phone.js says so), or it's taking too long, or another screen must show: fade the splash out. */
    void hideSplash() {
        final android.view.View v = splash;
        if (v == null || v.getVisibility() != android.view.View.VISIBLE) return;
        v.animate().alpha(0f).setDuration(220).withEndAction(() -> v.setVisibility(android.view.View.GONE)).start();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        takeOpenIntent(intent);          // VibeSync is already open: the page notices and opens the title
    }

    private void takeOpenIntent(Intent intent) {
        String id = intent == null ? null : intent.getStringExtra(EXTRA_OPEN);
        if (id != null && !id.isEmpty())
            getSharedPreferences(Bridge.PREFS, MODE_PRIVATE).edit().putString("open", id).apply();
    }

    private long pausedAt = 0L;

    @Override
    protected void onPause() {
        super.onPause();
        isInForeground = false;
        pausedAt = System.currentTimeMillis();
        if (web != null) web.onPause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        isInForeground = true;
        resumedAt = System.currentTimeMillis();
        offlineRetried = false;
        clearNudge();                                  // back in VibeSync: the "Picked your profile?" notification has done its job
        Updater.maybeCheck(this);                      // offers a newer VibeSync in a popup (every few hours)
        if (needsReload || web == null) {
            needsReload = false;
            recreate();
            return;
        }
        web.onResume();
        web.resumeTimers();
        if (pausedAt > 0 && resumedAt - pausedAt > 20_000L && !appUrl.isEmpty()) {
            // Back after background sleep: if Streamlit lost its WebSocket or went blank, quietly reload instead of freezing
            ui.postDelayed(() -> {
                if (web == null || !isInForeground) return;
                web.evaluateJavascript(
                        "(function(){var f=document.querySelector('iframe');var txt=(document.body&&document.body.innerText)||'';"
                                + "var bad=/connection error|couldn.t reach|session.*expired|please wait/i.test(txt);"
                                + "return (!f||bad)?'reload':'ok';})()",
                        v -> {
                            if (v != null && v.contains("reload") && web != null) {
                                web.loadUrl(startUrl(appUrl));
                            }
                        });
            }, 350);
        }
    }

    private SharedPreferences prefs() {
        return getSharedPreferences(PREFS, MODE_PRIVATE);
    }

    /** Dialog to enter or change the VibeSync URL. */
    private void askForUrl() {
        hideSplash();
        final EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        input.setHint("https://vibesync-you.streamlit.app");
        input.setText(appUrl);
        input.setSingleLine(true);
        int pad = (int) (20 * getResources().getDisplayMetrics().density);
        input.setPadding(pad, pad / 2, pad, pad / 2);

        new AlertDialog.Builder(this)
                .setTitle("VibeSync server URL")
                .setMessage("Paste your deployed VibeSync link (Streamlit Cloud), or http://<laptop-ip>:8501 on the same Wi-Fi.")
                .setView(input)
                .setCancelable(!appUrl.isEmpty())
                .setPositiveButton("Open", (d, w) -> {
                    String url = normalize(input.getText().toString());
                    if (url.isEmpty()) {
                        Toast.makeText(this, "Enter a link to continue", Toast.LENGTH_SHORT).show();
                        askForUrl();
                        return;
                    }
                    appUrl = url;
                    prefs().edit().putString(KEY_URL, url).apply();
                    web.loadUrl(url);
                })
                .show();
    }

    private static String normalize(String raw) {
        String url = raw == null ? "" : raw.trim();
        if (url.isEmpty() || url.contains(" ")) return "";
        if (!url.startsWith("http://") && !url.startsWith("https://")) url = "https://" + url;
        return url;
    }

    /**
     * Streamlit Community Cloud pins its hosting badges (crown + profile avatar) to the bottom-right of
     * the page, on top of VibeSync's own tab bar. Inside the app we hide anything small that is pinned to
     * that corner of the outer page (never the app's iframe itself), and keep doing so as it re-renders.
     */
    private static final String HIDE_HOST_BADGES = "(function(){if(window.__vsBadges)return;window.__vsBadges=1;"
            + "var st=document.createElement('style');st.textContent='[class*=\"viewerBadge\"],[class*=\"profileContainer\"],[data-testid=\"stStatusWidget\"],[data-testid=\"stConnectionStatus\"]{display:none!important}';"
            + "(document.head||document.documentElement).appendChild(st);"
            + "function sweep(){if(document.hidden||!document.body)return;var w=innerWidth,h=innerHeight,all=document.body.children;"
            + "for(var i=0;i<all.length;i++){var e=all[i];if(e.tagName==='IFRAME'||e.querySelector('iframe'))continue;"
            + "var p=getComputedStyle(e).position;if(p!=='fixed'&&p!=='absolute')continue;var r=e.getBoundingClientRect();"
            + "if(r.width>0&&r.width<w*0.6&&r.height<h*0.3&&r.bottom>h-160&&r.left>w*0.3)e.style.setProperty('display','none','important');}}"
            + "sweep();var n=0,t=setInterval(function(){sweep();if(++n>12)clearInterval(t);},1000);"
            + "})();";

    private String phoneInject;

    private String asset(String name) {
        try (java.io.InputStream in = getAssets().open(name)) {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toString("UTF-8");
        } catch (Exception e) {
            return "";
        }
    }

    /** Finds VibeSync's page inside Streamlit's frames (same site): the window that holds #app and #bnav. */
    private static final String FIND_VS = "function vsW(w,d){if(d>5)return null;try{var doc=w.document;"
            + "if(doc.getElementById('app')&&doc.getElementById('bnav'))return w;var f=doc.querySelectorAll('iframe');"
            + "for(var i=0;i<f.length;i++){var r=vsW(f[i].contentWindow,d+1);if(r)return r;}}catch(e){}return null}";

    /**
     * Phone-only touches (assets/phone.js: the home spotlight's swipe and press-and-hold browsing). Keeps checking
     * for VibeSync's page (Streamlit can rebuild its frame) and adds the script whenever it's missing.
     */
    private String buildPhoneInject() {
        String js = org.json.JSONObject.quote(asset("phone.js"));
        return "(function(){if(window.__vsPhoneLoop)return;window.__vsPhoneLoop=1;" + FIND_VS
                + "setInterval(function(){var w=vsW(window,0);if(!w||w.__vsPhone)return;var d=w.document;"
                + "var sc=d.createElement('script');sc.textContent=" + js + ";d.head.appendChild(sc);},800);})();";
    }

    private boolean isAppUrl(Uri uri) {
        String host = uri.getHost() == null ? "" : uri.getHost();
        String appHost = Uri.parse(appUrl).getHost();
        return host.equals(appHost) || host.endsWith(".streamlit.app") || host.endsWith("streamlit.io");
    }

    /**
     * Links leaving VibeSync:
     *  - OTT link + app installed  -> open that exact title inside the app
     *  - OTT link + app missing    -> open the app's Play Store page
     *  - anything else             -> default handler (browser)
     */
    private void openExternally(Uri uri) {
        if (resolveBookLink(uri)) return;
        if (isWatchHost(uri.getHost()) && resolveWatchPage(uri)) return;
        if (isWatchHost(uri.getHost())) {                 // watch page: show it in VibeSync, Back returns
            inWatchFlow = true;
            web.loadUrl(uri.toString());
            return;
        }
        if ("intent".equals(uri.getScheme())) {           // intent:// links (from Chrome-style pages)
            try {
                Intent i = Intent.parseUri(uri.toString(), Intent.URI_INTENT_SCHEME);
                String pkg = i.getPackage();
                if (pkg != null && !isInstalled(pkg)) { openPlayStore(pkg, null); return; }
                i.addCategory(Intent.CATEGORY_BROWSABLE);
                i.setComponent(null);
                startActivity(i);
            } catch (URISyntaxException | ActivityNotFoundException e) {
                Toast.makeText(this, "Couldn't open that link", Toast.LENGTH_SHORT).show();
            }
            return;
        }
        if (primeSearchLink(uri)) { primeFromSearch(uri); return; }
        if (primeNeedsGti(uri)) { primeViaGti(uri); return; }
        uri = normalizeOttLink(uri);
        String[] app = appFor(uri.getHost());
        if (app != null) {
            String pkg = app[0], name = app[1];
            if (isInstalled(pkg)) {
                if ("in.startv.hotstar".equals(pkg)) {
                    // JioHotstar: its official title page (https://www.hotstar.com/in/movies/<name>/<id>) first, then
                    // its share-link format (https://jiohotstar.com/<id>), then the old content-id scheme.
                    String id = hotstarId(uri);
                    if (id == null) {                      // no title in the link (e.g. home page): open the app
                        Intent launch = getPackageManager().getLaunchIntentForPackage(pkg);
                        if (launch != null) { startActivity(ott(launch)); return; }
                    } else {
                        Uri official = hotstarOfficial(uri);
                        if (official != null) {
                            try {
                                startActivity(ott(new Intent(Intent.ACTION_VIEW, official).setPackage(pkg).addCategory(Intent.CATEGORY_BROWSABLE)));
                                return;
                            } catch (ActivityNotFoundException ignored) { /* try the share link */ }
                        }
                        try {
                            startActivity(ott(new Intent(Intent.ACTION_VIEW, Uri.parse("https://jiohotstar.com/" + id + "?utm_source=share"))
                                    .setPackage(pkg).addCategory(Intent.CATEGORY_BROWSABLE)));
                            return;
                        } catch (ActivityNotFoundException e) {
                            try {                          // older app versions: the content-id scheme
                                startActivity(ott(new Intent(Intent.ACTION_VIEW, Uri.parse("hotstar://" + id)).setPackage(pkg)));
                                return;
                            } catch (ActivityNotFoundException ignored) { /* fall through to the web link */ }
                        }
                    }
                }
                Intent i = new Intent(Intent.ACTION_VIEW, uri).setPackage(pkg).addCategory(Intent.CATEGORY_BROWSABLE);
                try {
                    startActivity(ott(i));                 // deep link straight to the title
                    return;
                } catch (ActivityNotFoundException ignored) {
                    Intent launch = TICKET_APPS.contains(pkg) ? getPackageManager().getLaunchIntentForPackage(pkg) : null;
                    if (launch != null) {                  // a ticket app that doesn't take links: open the app
                        Toast.makeText(this, "Opening " + name + ". Search for the movie there", Toast.LENGTH_SHORT).show();
                        startActivity(ott(launch));
                        return;
                    }
                    // The app doesn't accept this link. Open the exact title page in the browser
                    // instead of dropping the person on the app's home screen.
                    Toast.makeText(this, name + " can't open this link directly. Opening the title page", Toast.LENGTH_SHORT).show();
                }
            } else if (!WEB_OK.contains(pkg)) {
                openPlayStore(pkg, name);                  // not installed: send them to the Play Store
                return;
            }
        }
        // Any other app on the phone made for this link opens it first; the website
        // (browser) only when there's none
        String handler = linkApp(uri);
        if (handler != null) {
            try {
                startActivity(ott(new Intent(Intent.ACTION_VIEW, uri).setPackage(handler).addCategory(Intent.CATEGORY_BROWSABLE)));
                return;
            } catch (ActivityNotFoundException ignored) { /* open it in the browser */ }
        }
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE));
        } catch (ActivityNotFoundException ignored) {
            Toast.makeText(this, "No app found to open this link", Toast.LENGTH_SHORT).show();
        }
    }

    /** An installed app, other than a browser, that opens this exact link (null if there's none). */
    private String linkApp(Uri uri) {
        if (uri == null || !"https".equalsIgnoreCase(uri.getScheme()) && !"http".equalsIgnoreCase(uri.getScheme())) return null;
        try {
            PackageManager pm = getPackageManager();
            int flags = Build.VERSION.SDK_INT >= 23 ? PackageManager.MATCH_ALL : 0;
            java.util.Set<String> browsers = new java.util.HashSet<>();     // apps that open any web address
            for (ResolveInfo r : pm.queryIntentActivities(new Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com/vibesync-check"))
                    .addCategory(Intent.CATEGORY_BROWSABLE), flags)) browsers.add(r.activityInfo.packageName);
            for (ResolveInfo r : pm.queryIntentActivities(new Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE), flags)) {
                String p = r.activityInfo.packageName;
                if (!browsers.contains(p) && !p.equals(getPackageName())) return p;
            }
        } catch (RuntimeException ignored) { }
        return null;
    }

    /*
     * Prime Video's app opens a specific title only from app.primevideo.com/detail?gti=<title id>. Links like
     * primevideo.com/detail/0ABC… (what most listings give) open the app's home screen instead. So for those,
     * VibeSync reads the title's Prime page once (on the phone), takes its gti, and opens the app with that:
     * the app shows the profile picker, then the title. Found gti's are remembered.
     */
    private static final Pattern GTI = Pattern.compile("amzn1\\.dv\\.gti\\.[0-9a-fA-F-]{36}");

    private static boolean primeNeedsGti(Uri uri) {
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase();
        if (!(host.equals("primevideo.com") || host.endsWith(".primevideo.com"))) return false;
        if (uri.getQueryParameter("vs_nogti") != null) return false;      // already tried
        String gti = uri.getQueryParameter("gti");
        return (gti == null || gti.isEmpty()) && uri.getPath() != null && uri.getPath().contains("/detail");
    }

    private void primeViaGti(final Uri uri) {
        primeResolve(uri.buildUpon().authority("www.primevideo.com").build(), "gti:" + uri.getPath(),
                uri.buildUpon().authority("app.primevideo.com").appendQueryParameter("vs_nogti", "1").build());
    }

    /** A Prime search link (no exact link was known): search Prime's website for the title, open the top match. */
    private static boolean primeSearchLink(Uri uri) {
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase();
        if (!(host.equals("primevideo.com") || host.endsWith(".primevideo.com"))) return false;
        if (uri.getQueryParameter("vs_nogti") != null) return false;
        String q = uri.getQueryParameter("phrase");
        return q != null && !q.trim().isEmpty() && uri.getPath() != null && uri.getPath().contains("/search");
    }

    private void primeFromSearch(final Uri uri) {
        String q = uri.getQueryParameter("phrase");
        primeResolve(Uri.parse("https://www.primevideo.com/search/ref=atv_nb_sr?phrase=" + Uri.encode(q)), "q:" + q.trim().toLowerCase(),
                uri.buildUpon().authority("app.primevideo.com").appendQueryParameter("vs_nogti", "1").build());
    }

    /** Read a Prime page on the phone, take the first title id (gti) on it and open that title in the app. */
    private void primeResolve(final Uri page, final String cacheKey, final Uri fallback) {
        final SharedPreferences prefs = getSharedPreferences("vibesync_links", MODE_PRIVATE);
        String known = prefs.getString(cacheKey, "");
        if (!known.isEmpty()) { openExternally(Uri.parse("https://app.primevideo.com/detail?gti=" + known)); return; }
        Toast.makeText(this, "Opening in Prime Video…", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            String gti = null;
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(page.toString()).openConnection();
                c.setConnectTimeout(6000); c.setReadTimeout(8000); c.setInstanceFollowRedirects(true);
                c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130 Mobile Safari/537.36");
                c.setRequestProperty("Accept-Language", "en-IN,en;q=0.8");
                try (InputStream in = c.getInputStream()) {
                    ByteArrayOutputStream b = new ByteArrayOutputStream(); byte[] buf = new byte[16384]; int n;
                    while ((n = in.read(buf)) > 0 && b.size() < 3_000_000) b.write(buf, 0, n);
                    Matcher m = GTI.matcher(b.toString("UTF-8"));
                    if (m.find()) gti = m.group();
                }
            } catch (Exception ignored) { }
            final String found = gti;
            runOnUiThread(() -> {
                if (found != null) {
                    prefs.edit().putString(cacheKey, found).apply();
                    openExternally(Uri.parse("https://app.primevideo.com/detail?gti=" + found));
                } else openExternally(fallback);           // couldn't find it: still opens Prime Video
            });
        }).start();
    }

    /** An old "Picked your profile?" notification (VibeSync 1.32–1.34) is cleared when VibeSync opens. */
    private void clearNudge() {
        try { NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE); if (nm != null) nm.cancel(4242); } catch (Exception ignored) { }
    }

    /** Prime Video's app only accepts app.primevideo.com links (www.primevideo.com opens the browser).
     *  SonyLIV opens a title from its own share-link format: /movie-bundle/<name>-<id>?utm_source=shared-content. */
    private static Uri normalizeOttLink(Uri uri) {
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase();
        if (host.equals("sonyliv.com") || host.endsWith(".sonyliv.com")) return sonyShareLink(uri);
        if (host.equals("primevideo.com") || host.equals("www.primevideo.com")) {
            return uri.buildUpon().authority("app.primevideo.com").build();
        }
        return uri;
    }

    /**
     * Content id from a Hotstar link: the last long number in the path, e.g.
     * /in/movies/interstellar/1971000531, /in/1271461642, /in/shows/x/123/episode-y/456 (episode wins).
     */
    static Uri sonyShareLink(Uri uri) {
        // SonyLIV's official title page: https://www.sonyliv.com/movies/<name>-<id> (or /shows/…). Older
        // VibeSync links in its share format (/movie-bundle/<name>-<id>?utm_…) are turned back into it.
        java.util.List<String> segs = uri.getPathSegments();
        if (segs == null || segs.isEmpty()) return uri;
        String last = segs.get(segs.size() - 1);
        if (!last.matches(".*-\\d{6,}$")) return uri;                          // no title id: leave it alone
        String first = segs.get(0).toLowerCase();
        String path = first.startsWith("movie") ? "/movies/" + Uri.encode(last.replace(":", ""), "-_.") : uri.getEncodedPath();
        return new Uri.Builder().scheme("https").authority("www.sonyliv.com").encodedPath(path).build();
    }

    /**
     * An OTT app opened from VibeSync starts in its own task, the way a link tapped in Chrome or WhatsApp opens it.
     * Started inside VibeSync's task instead, apps that ask "Who's watching?" (JioHotstar, SonyLIV) lost the title
     * after the profile was picked and showed their home page.
     */
    private static Intent ott(Intent i) {
        return i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
    }

    /** JioHotstar's official title page, https://www.hotstar.com/in/movies|shows/<name>/<id> (null if the link isn't one). */
    static Uri hotstarOfficial(Uri uri) {
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase();
        if (!host.endsWith("hotstar.com")) return null;
        String path = uri.getEncodedPath();
        if (path == null || !path.matches("/in/(movies|shows|tv)/[^/]+/\\d{4,}(/.*)?")) return null;
        return new Uri.Builder().scheme("https").authority("www.hotstar.com").encodedPath(path).build();
    }

    static String hotstarId(Uri uri) {
        String path = uri.getPath();
        if (path == null) return null;
        String found = null;
        for (String seg : path.split("/")) {
            if (seg.length() >= 4 && seg.matches("\\d+")) found = seg;
        }
        return found;
    }

    /*
     * A live title's "Watch on <app>" button points at its TMDB watch page with ?vs_app=<app name>.
     * Instead of showing that page, read it in the background (from this phone, like the WebView would),
     * take the JustWatch link for that app, and open its real destination: the exact title in the app.
     * If anything goes wrong, show the watch page as before.
     */
    private static final Pattern A_TAG = Pattern.compile("<a\\b[^>]*>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern ATTR = Pattern.compile("([a-zA-Z_:-]+)\\s*=\\s*\"([^\"]*)\"");
    private static final Pattern IMG_ALT = Pattern.compile("<img\\b[^>]*\\balt=\"([^\"]+)\"", Pattern.CASE_INSENSITIVE);

    private boolean resolveWatchPage(Uri uri) {
        final String want = uri.getQueryParameter("vs_app");
        if (want == null || want.isEmpty()) return false;
        final String page = uri.toString().replaceAll("[&?]vs_app=[^&#]*", "").replaceFirst("#.*$", "");
        Toast.makeText(this, "Opening " + want + "…", Toast.LENGTH_SHORT).show();
        final String ua = web.getSettings().getUserAgentString();
        new Thread(() -> {
            String dest = null;
            try { dest = findDestination(download(page, ua), norm(want)); } catch (Exception ignored) { }
            final String found = dest;
            runOnUiThread(() -> {
                if (found != null) openExternally(Uri.parse(found));
                else { inWatchFlow = true; web.loadUrl(page); }
            });
        }).start();
        return true;
    }

    /**
     * "Book tickets": the page sends a DuckDuckGo "first result" link (q = "\\ site:<site> <title> <city>")
     * with vs_book=<site> and vs_t=<title>. Look the search up here, take the first result on that site whose
     * address contains the title, and open it in the ticketing app at that exact movie. If nothing matches,
     * the link opens in the browser, where DuckDuckGo jumps to its first result.
     */
    private boolean resolveBookLink(Uri uri) {
        final String site = uri.getQueryParameter("vs_book"), title = uri.getQueryParameter("vs_t"), q = uri.getQueryParameter("q");
        final String city = uri.getQueryParameter("vs_city") == null ? "" : uri.getQueryParameter("vs_city");
        if (site == null || site.isEmpty() || q == null) return false;
        final Uri plain = uri.buildUpon().clearQuery().appendQueryParameter("q", q).build();
        Toast.makeText(this, "Finding this movie on " + site + "…", Toast.LENGTH_SHORT).show();
        final String ua = web.getSettings().getUserAgentString();
        new Thread(() -> {
            String found = null;
            try {
                String html = download("https://html.duckduckgo.com/html/?q=" + Uri.encode(q.replaceFirst("^\\\\\\s*", "")), ua);
                Matcher m = Pattern.compile("uddg=([^&\"']+)").matcher(html);
                String want = norm(title);
                while (m.find() && found == null) {
                    String u = Uri.decode(m.group(1));
                    Uri cand = Uri.parse(u);
                    String host = cand.getHost() == null ? "" : cand.getHost();
                    if (!(host.equals(site) || host.endsWith("." + site))) continue;
                    if (!want.isEmpty() && !norm(cand.getPath()).contains(want)) continue;
                    Uri off = ticketOfficial(cand, city);          // the site's official link format
                    if (off != null) found = off.toString();
                    else if (!host.endsWith("bookmyshow.com") && !host.endsWith("district.in")) found = u;
                }
            } catch (Exception ignored) { }
            final String dest = found;
            runOnUiThread(() -> {
                Uri target = dest != null ? Uri.parse(dest) : plain;
                if (dest == null) {
                    try { startActivity(new Intent(Intent.ACTION_VIEW, target).addCategory(Intent.CATEGORY_BROWSABLE)); }
                    catch (ActivityNotFoundException e) { Toast.makeText(this, "No browser to open this", Toast.LENGTH_SHORT).show(); }
                } else openExternally(target);
            });
        }).start();
        return true;
    }

    private static String download(String page, String ua) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(page).openConnection();
        c.setConnectTimeout(8000);
        c.setReadTimeout(8000);
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", ua);
        c.setRequestProperty("Accept-Language", "en-IN,en;q=0.8");
        String cookies = android.webkit.CookieManager.getInstance().getCookie(page);
        if (cookies != null) c.setRequestProperty("Cookie", cookies);
        try (InputStream in = c.getInputStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0 && out.size() < 3_000_000) out.write(buf, 0, n);
            return out.toString("UTF-8");
        } finally {
            c.disconnect();
        }
    }

    /**
     * A ticketing site's movie page in that site's official link format, for the person's city (null if the link
     * isn't a movie page). Same rules as the website's server (core/book.py):
     *   BookMyShow https://in.bookmyshow.com/movies/<city>/<name>/ET00521598
     *   District   https://www.district.in/movies/<name>-movie-tickets-MV233661
     */
    static Uri ticketOfficial(Uri u, String city) {
        String host = u.getHost() == null ? "" : u.getHost().toLowerCase(java.util.Locale.ROOT);
        String path = u.getPath() == null ? "" : u.getPath();
        String c = city == null ? "" : city.trim();
        if (host.endsWith("bookmyshow.com")) {
            Matcher m = Pattern.compile("/([a-zA-Z0-9-]+)/(ET\\d{8})(?:/|$)").matcher(path);
            if (!m.find()) return null;
            String slug = m.group(1).toLowerCase(java.util.Locale.ROOT), et = m.group(2).toUpperCase(java.util.Locale.ROOT);
            if (slug.equals("movies") || slug.equals("buytickets")) return null;
            java.util.List<String> segs = u.getPathSegments(); String found = "";
            if (segs.size() >= 4 && segs.get(0).equals("movies")) found = segs.get(1);
            else if (segs.size() >= 4 && segs.get(1).equals("movies")) found = segs.get(0);
            String cs = c.isEmpty() ? found : bmsCity(c);
            return cs.isEmpty() ? null : Uri.parse("https://in.bookmyshow.com/movies/" + cs + "/" + slug + "/" + et);
        }
        if (host.endsWith("district.in")) {
            Matcher m = Pattern.compile("/movies/([a-z0-9-]+?)-movie-tickets(?:-in-[a-z0-9-]+?)?-(MV\\d+)", Pattern.CASE_INSENSITIVE).matcher(path);
            return m.find() ? Uri.parse("https://www.district.in/movies/" + m.group(1).toLowerCase(java.util.Locale.ROOT) + "-movie-tickets-" + m.group(2).toUpperCase(java.util.Locale.ROOT)) : null;
        }
        return null;
    }

    private static String bmsCity(String city) {
        String c = city.toLowerCase(java.util.Locale.ROOT).trim();
        switch (c) {
            case "delhi ncr": case "delhi": case "new delhi": case "ncr": case "gurgaon": case "gurugram": case "noida": return "national-capital-region-ncr";
            case "visakhapatnam": case "vizag": return "vizag-visakhapatnam";
            case "bangalore": return "bengaluru";
            case "cochin": return "kochi";
            case "bombay": return "mumbai";
            case "calcutta": return "kolkata";
            case "madras": return "chennai";
            default: return c.replaceAll("[^a-z0-9]+", "-").replaceAll("^-+|-+$", "");
        }
    }

    static String norm(String s) { return s == null ? "" : s.toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z0-9]", ""); }

    /** Destination URL of the first JustWatch link on the page for the wanted app (exact name first, then a close match). */
    static String findDestination(String html, String want) {
        String close = null;
        Matcher m = A_TAG.matcher(html);
        while (m.find()) {
            String href = null, title = "";
            Matcher a = ATTR.matcher(m.group());
            while (a.find()) {
                String k = a.group(1).toLowerCase(java.util.Locale.ROOT), v = a.group(2).replace("&amp;", "&");
                if (k.equals("href")) href = v; else if (k.equals("title")) title = v;
            }
            if (href == null || !href.contains("justwatch.com")) continue;
            String dest = queryParam(href, "r");
            if (dest == null || !(dest.startsWith("https://") || dest.startsWith("http://"))) continue;
            String name = title.contains(" on ") ? title.substring(title.lastIndexOf(" on ") + 4) : "";
            if (name.isEmpty()) {
                Matcher alt = IMG_ALT.matcher(html);
                alt.region(m.end(), Math.min(html.length(), m.end() + 600));
                if (alt.find()) name = alt.group(1);
            }
            String key = norm(name);
            if (key.equals(want)) return dest;
            if (close == null && key.length() > 3 && (key.contains(want) || want.contains(key))) close = dest;
        }
        return close;
    }

    static String queryParam(String url, String key) {
        int q = url.indexOf('?');
        if (q < 0) return null;
        for (String part : url.substring(q + 1).split("&")) {
            int eq = part.indexOf('=');
            if (eq > 0 && part.substring(0, eq).equals(key)) {
                try { return java.net.URLDecoder.decode(part.substring(eq + 1), "UTF-8"); } catch (Exception e) { return null; }
            }
        }
        return null;
    }

    private static boolean isWatchHost(String host) {
        if (host == null) return false;
        host = host.toLowerCase();
        return host.equals("themoviedb.org") || host.endsWith(".themoviedb.org")
                || host.equals("justwatch.com") || host.endsWith(".justwatch.com");
    }

    private static String[] appFor(String host) {
        if (host == null) return null;
        host = host.toLowerCase();
        for (Map.Entry<String, String[]> e : APPS.entrySet()) {
            String k = e.getKey();
            if (host.equals(k) || host.endsWith("." + k)) return e.getValue();
        }
        return null;
    }

    private boolean isInstalled(String pkg) {
        try {
            getPackageManager().getPackageInfo(pkg, 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    private void openPlayStore(String pkg, String name) {
        if (name != null) Toast.makeText(this, name + " isn't installed. Opening Play Store", Toast.LENGTH_SHORT).show();
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=" + pkg))
                    .setPackage("com.android.vending"));
        } catch (ActivityNotFoundException e) {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=" + pkg)));
        }
    }

    private void showPage(String emoji, String message, String buttonsHtml) {
        hideSplash();
        String html = "<html><head><meta name='viewport' content='width=device-width,initial-scale=1'></head>"
                + "<body style='margin:0;min-height:100vh;display:flex;align-items:center;justify-content:center;"
                + "background:#000000;"
                + "color:#F6F2EC;font-family:sans-serif;text-align:center;padding:24px;box-sizing:border-box'><div>"
                + "<div style='font-size:56px'>" + emoji + "</div>"
                + "<h1 style='font-size:34px;font-weight:900;letter-spacing:-.03em;margin:14px 0 8px'>Vibe<span style='color:#FFB547'>Sync</span></h1>"
                + "<p style='color:#A69EB0;max-width:290px;margin:0 auto 26px;line-height:1.5'>" + message + "</p>"
                + buttonsHtml + "</div></body></html>";
        web.loadDataWithBaseURL(appUrl.isEmpty() ? null : appUrl, html, "text/html", "utf-8", null);
    }

    private static String button(String href, String label, boolean primary) {
        return "<a href='" + href + "' style='display:inline-block;margin:6px;padding:15px 26px;border-radius:999px;"
                + (primary ? "background:#FFB547;color:#1A1208;" : "background:#221C2B;color:#F6F2EC;")
                + "font-weight:bold;text-decoration:none;'>" + label + "</a>";
    }

    private void showWelcome() {
        showPage("&#127871;", "Connect to your VibeSync server to get started.",
                button(SETTINGS_SCHEME + "://settings", "Set server URL", true));
    }

    private void showOffline() {
        showPage("&#128225;", "Can't reach the VibeSync server. Check your internet or wake the app, then try again.",
                button(appUrl, "Try again", true) + "<br>"
                        + button(SETTINGS_SCHEME + "://settings", "Change URL", false));
    }

    /** Asks the page (assets/phone.js) to step back: close the open panel, or return to the first tab. */
    private static final String PHONE_BACK = "(function(){" + FIND_VS + "var w=vsW(window,0);try{return w&&w.vsBack&&w.vsBack()?'y':'n'}catch(e){return 'n'}})()";

    /** Leave a trailer's fullscreen: back to the trailer as it was, portrait / bars restored. */
    private void exitFullscreen() {
        if (fsView == null) return;
        web.setVisibility(android.view.View.VISIBLE);
        root.removeView(fsView);
        fsView = null;
        getWindow().getDecorView().setSystemUiVisibility(fsUi);
        getWindow().clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setRequestedOrientation(fsOrient);
        WebChromeClient.CustomViewCallback cb = fsCb; fsCb = null;
        if (cb != null) cb.onCustomViewHidden();
    }

    @Override
    public void onBackPressed() {
        if (fsView != null) { exitFullscreen(); return; }       // Back first leaves a fullscreen trailer
        if (web != null && mainUrl != null && isAppUrl(Uri.parse(mainUrl))) {
            // Back steps back inside VibeSync first (title details, Swipe, search…); it leaves only from For you
            web.evaluateJavascript(PHONE_BACK, r -> { if (r == null || !r.contains("y")) backOut(); });
            return;
        }
        backOut();
    }

    private void backOut() {
        if (web != null && web.canGoBack()) {
            web.goBack();            // back inside the app first
        } else {
            super.onBackPressed();   // then close
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        web.saveState(outState);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQ_FILE_CHOOSER) {
            android.webkit.ValueCallback<Uri[]> cb = fileCb;
            fileCb = null;
            if (cb != null) {
                Uri[] res = (resultCode == RESULT_OK && data != null)
                        ? WebChromeClient.FileChooserParams.parseResult(resultCode, data)
                        : null;
                cb.onReceiveValue(res);
            }
            return;
        }
        super.onActivityResult(requestCode, resultCode, data);
    }

    @Override
    protected void onDestroy() {
        if (web != null) web.destroy();
        super.onDestroy();
    }
}
