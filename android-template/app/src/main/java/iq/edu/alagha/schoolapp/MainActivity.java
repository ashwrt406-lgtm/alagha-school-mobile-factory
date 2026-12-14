package iq.edu.alagha.schoolapp;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.DownloadManager;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.DownloadListener;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.URLUtil;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.EdgeToEdge;
import androidx.activity.OnBackPressedCallback;
import androidx.activity.SystemBarStyle;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends AppCompatActivity {

    private static final ExecutorService PUSH_EXECUTOR = Executors.newSingleThreadExecutor();
    private static volatile WeakReference<MainActivity> activeInstanceRef = null;

    public static void notifyFcmTokenUpdated() {
        WeakReference<MainActivity> ref = activeInstanceRef;
        MainActivity act = ref != null ? ref.get() : null;
        if (act != null && !act.isFinishing() && !act.isDestroyed()) {
            act.dispatchJsCustomEvent("alagha-native-push-state-refresh");
        }
    }

    private WebView webView;
    private LinearLayout splashOverlay;
    private LinearLayout errorOverlay;
    private ValueCallback<Uri[]> filePathCallback;
    private PermissionRequest pendingWebPermission;
    private boolean firstLoadFinished = false;
    private int primaryColor;
    private int softTintColor;
    private boolean hasPendingPushRequest = false;
    private String pendingPollUrl = "";
    private String pendingSchoolSlug = "";
    private String pendingPollToken = "";
    private long pendingLastEventId = 0L;

    private final ActivityResultLauncher<Intent> filePickerLauncher =
        registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
            if (filePathCallback == null) return;
            Uri[] results = null;
            if (result.getResultCode() == RESULT_OK && result.getData() != null) {
                Intent data = result.getData();
                String dataString = data.getDataString();
                ClipData clipData = data.getClipData();
                if (clipData != null && clipData.getItemCount() > 0) {
                    results = new Uri[clipData.getItemCount()];
                    for (int i = 0; i < clipData.getItemCount(); i++) {
                        results[i] = clipData.getItemAt(i).getUri();
                    }
                } else if (dataString != null) {
                    results = new Uri[]{Uri.parse(dataString)};
                }
            }
            filePathCallback.onReceiveValue(results);
            filePathCallback = null;
        });

    private final ActivityResultLauncher<String[]> runtimePermissionLauncher =
        registerForActivityResult(new ActivityResultContracts.RequestMultiplePermissions(), grants -> {
            if (pendingWebPermission == null) return;
            boolean anyGranted = false;
            for (Boolean granted : grants.values()) {
                if (Boolean.TRUE.equals(granted)) {
                    anyGranted = true;
                    break;
                }
            }
            try {
                if (anyGranted) {
                    pendingWebPermission.grant(pendingWebPermission.getResources());
                } else {
                    pendingWebPermission.deny();
                }
            } catch (Throwable ignored) {}
            pendingWebPermission = null;
        });

    private final ActivityResultLauncher<String> notificationPermissionLauncher =
        registerForActivityResult(new ActivityResultContracts.RequestPermission(), granted -> {
            boolean allowed = Boolean.TRUE.equals(granted) && PushNotificationHelper.hasNotificationPermission(this);
            if (hasPendingPushRequest) {
                hasPendingPushRequest = false;
                if (allowed) {
                    completeNativePushActivation(pendingPollUrl, pendingSchoolSlug, pendingPollToken, pendingLastEventId);
                } else {
                    deliverJsPushCallback(false, true);
                }
                return;
            }
            // Initial onCreate permission grant: wake JS layer so it immediately registers token & starts background push service
            if (allowed) {
                if (PushNotificationHelper.isEnabled(this)) {
                    PushNotificationHelper.scheduleBackgroundPolling(this, false);
                }
                dispatchJsCustomEvent("alagha-native-push-permission-granted");
            }
        });

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        activeInstanceRef = new WeakReference<>(this);

        primaryColor = safeParseColor(BuildConfig.PRIMARY_HEX, Color.parseColor("#10896B"));
        softTintColor = safeParseColor(BuildConfig.SOFT_TINT_HEX, Color.parseColor("#EAF7F2"));

        EdgeToEdge.enable(
            this,
            SystemBarStyle.light(softTintColor, softTintColor),
            SystemBarStyle.light(Color.WHITE, Color.WHITE)
        );
        enforceLightBars();

        FrameLayout root = new FrameLayout(this);
        root.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        root.setBackgroundColor(softTintColor);

        webView = new WebView(this);
        webView.setLayoutParams(new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        ));
        webView.setBackgroundColor(Color.parseColor("#F7FAF8"));

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setAllowFileAccess(true);
        settings.setAllowContentAccess(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setCacheMode(WebSettings.LOAD_DEFAULT);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        settings.setSupportZoom(false);
        settings.setBuiltInZoomControls(false);
        settings.setDisplayZoomControls(false);
        settings.setUseWideViewPort(true);
        settings.setLoadWithOverviewMode(true);
        settings.setUserAgentString(settings.getUserAgentString() + " AlaghaNativeApp/4.1 (Android)");

        PushNotificationHelper.ensureChannel(this);
        PushNotificationHelper.fetchFcmTokenAsync(this, token -> {
            if (token != null && !token.isEmpty()) {
                if (PushNotificationHelper.isEnabled(getApplicationContext())) {
                    PUSH_EXECUTOR.execute(() -> PushNotificationHelper.syncFcmTokenToServer(getApplicationContext(), token));
                }
                dispatchJsCustomEvent("alagha-native-push-state-refresh");
            }
        });
        webView.addJavascriptInterface(new NativePushBridge(), "AlaghaNativePush");

        CookieManager cookieManager = CookieManager.getInstance();
        cookieManager.setAcceptCookie(true);
        cookieManager.setAcceptThirdPartyCookies(webView, true);

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return handleUrlNavigation(request.getUrl());
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                CookieManager.getInstance().flush();
                if (!firstLoadFinished) {
                    firstLoadFinished = true;
                    hideSplashOverlay();
                }
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                super.onReceivedError(view, request, error);
                if (request != null && request.isForMainFrame()) {
                    hideSplashOverlay();
                    errorOverlay.setVisibility(View.VISIBLE);
                }
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(PermissionRequest request) {
                runOnUiThread(() -> handleWebPermissionRequest(request));
            }

            @Override
            public boolean onShowFileChooser(
                WebView view,
                ValueCallback<Uri[]> callback,
                FileChooserParams params
            ) {
                if (filePathCallback != null) {
                    filePathCallback.onReceiveValue(null);
                }
                filePathCallback = callback;
                try {
                    Intent chooserIntent = params.createIntent();
                    filePickerLauncher.launch(chooserIntent);
                    return true;
                } catch (Throwable err) {
                    try {
                        Intent fallback = new Intent(Intent.ACTION_GET_CONTENT);
                        fallback.addCategory(Intent.CATEGORY_OPENABLE);
                        fallback.setType("*/*");
                        filePickerLauncher.launch(Intent.createChooser(fallback, "اختر ملفاً"));
                        return true;
                    } catch (Throwable ignored) {
                        filePathCallback = null;
                        return false;
                    }
                }
            }
        });

        webView.setDownloadListener(new DownloadListener() {
            @Override
            public void onDownloadStart(
                String url,
                String userAgent,
                String contentDisposition,
                String mimeType,
                long contentLength
            ) {
                if (url == null || url.startsWith("blob:") || url.startsWith("data:")) {
                    return;
                }
                try {
                    DownloadManager.Request req = new DownloadManager.Request(Uri.parse(url));
                    req.setMimeType(mimeType);
                    String cookies = CookieManager.getInstance().getCookie(url);
                    if (cookies != null) req.addRequestHeader("cookie", cookies);
                    req.addRequestHeader("User-Agent", userAgent);
                    String fileName = URLUtil.guessFileName(url, contentDisposition, mimeType);
                    req.setTitle(fileName);
                    req.setDescription(BuildConfig.SCHOOL_NAME);
                    req.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
                    req.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName);
                    DownloadManager dm = (DownloadManager) getSystemService(Context.DOWNLOAD_SERVICE);
                    if (dm != null) {
                        dm.enqueue(req);
                        Toast.makeText(MainActivity.this, "جارٍ حفظ الملف في التنزيلات...", Toast.LENGTH_SHORT).show();
                    }
                } catch (Throwable e) {
                    openExternal(Uri.parse(url));
                }
            }
        });

        splashOverlay = buildSplashOverlay();
        errorOverlay = buildErrorOverlay();

        root.addView(webView);
        root.addView(errorOverlay);
        root.addView(splashOverlay);

        ViewCompat.setOnApplyWindowInsetsListener(root, (v, windowInsets) -> {
            Insets sys = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout()
            );
            Insets ime = windowInsets.getInsets(WindowInsetsCompat.Type.ime());
            int bottom = Math.max(sys.bottom, ime.bottom);
            v.setPadding(sys.left, sys.top, sys.right, bottom);
            return WindowInsetsCompat.CONSUMED;
        });

        setContentView(root);
        ViewCompat.requestApplyInsets(root);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS);
            }
        }

        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if (webView != null && webView.canGoBack()) {
                    webView.goBack();
                } else {
                    moveTaskToBack(true);
                }
            }
        });

        String startUrl = resolveStartUrl(getIntent());
        loadFreshUrl(startUrl, false);
    }

    @Override
    protected void onNewIntent(@NonNull Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        String url = resolveStartUrl(intent);
        if (webView != null && url != null && !url.isEmpty()) {
            loadFreshUrl(url, false);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        activeInstanceRef = new WeakReference<>(this);
        if (PushNotificationHelper.isEnabled(this) && PushNotificationHelper.hasNotificationPermission(this)) {
            if (PushNotificationHelper.isFcmModeActive(this)) {
                PushNotificationHelper.stopPushService(this);
                PushNotificationHelper.cancelWatchdogAlarm(this);
                PushNotificationHelper.fetchFcmTokenAsync(this, token -> {
                    if (token != null && !token.isEmpty()) {
                        PUSH_EXECUTOR.execute(() -> PushNotificationHelper.syncFcmTokenToServer(getApplicationContext(), token));
                    }
                });
            } else {
                // Fallback mode: start/ensure foreground WebSocket push service while Activity is in foreground
                if (!NotificationPushService.isRunning()) {
                    PushNotificationHelper.startPushService(this, false);
                } else {
                    NotificationPushService.triggerKeepaliveFromAlarm(this);
                }
                PUSH_EXECUTOR.execute(() -> {
                    PushNotificationHelper.pollServerOnce(getApplicationContext());
                    PushNotificationHelper.scheduleNextAlarm(getApplicationContext());
                });
            }
        }
        dispatchJsCustomEvent("alagha-native-push-state-refresh");
        dispatchJsCustomEvent("alagha-native-app-resumed");
    }

    @Override
    protected void onPause() {
        super.onPause();
        CookieManager.getInstance().flush();
    }

    private void completeNativePushActivation(
        String pollUrl,
        String schoolSlug,
        String pollToken,
        long lastEventId
    ) {
        boolean tokenChanged = PushNotificationHelper.saveRegistration(this, pollUrl, schoolSlug, pollToken, lastEventId, true);
        PushNotificationHelper.scheduleBackgroundPolling(this, tokenChanged);
        PushNotificationHelper.showNotification(
            this,
            "تم تفعيل إشعارات " + BuildConfig.SCHOOL_NAME + " ✓",
            "ستصلك إشعارات الرسائل والتبليغات والواجبات والدرجات فورياً حتى عند إغلاق التطبيق.",
            BuildConfig.SCHOOL_URL,
            "alagha-push-enabled"
        );
        deliverJsPushCallback(true, false);
    }

    private void dispatchJsCustomEvent(String eventName) {
        runOnUiThread(() -> {
            if (webView == null) return;
            String js = "window.dispatchEvent(new CustomEvent('" + eventName + "'));";
            webView.evaluateJavascript(js, null);
        });
    }

    @SuppressLint("BatteryLife")
    private void openBatteryOptimizationSettings() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return;
        if (PushNotificationHelper.isIgnoringBatteryOptimizations(this)) return;
        try {
            Intent intent = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
            intent.setData(Uri.parse("package:" + getPackageName()));
            startActivity(intent);
        } catch (Throwable err) {
            try {
                Intent fallback = new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS);
                startActivity(fallback);
            } catch (Throwable ignored) {}
        }
    }

    private void deliverJsPushCallback(boolean granted, boolean denied) {
        runOnUiThread(() -> {
            if (webView == null) return;
            String js = "window.__alaghaNativePushCallback && window.__alaghaNativePushCallback({ok:"
                + granted + ",granted:" + granted + ",denied:" + denied + "});";
            webView.evaluateJavascript(js, null);
        });
    }

    private void openExactAlarmSettings() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return;
        try {
            Intent intent = new Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM);
            intent.setData(Uri.parse("package:" + getPackageName()));
            startActivity(intent);
        } catch (Throwable ignored) {}
    }

    private void openAppNotificationSettings() {
        try {
            Intent intent = new Intent();
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                intent.setAction(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
                intent.putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName());
            } else {
                intent.setAction(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
                intent.setData(Uri.fromParts("package", getPackageName(), null));
            }
            startActivity(intent);
        } catch (Throwable ignored) {}
    }

    private final class NativePushBridge {

        @JavascriptInterface
        public String getPlatform() {
            return "android";
        }

        @JavascriptInterface
        public String getDeviceId() {
            return PushNotificationHelper.getOrCreateDeviceId(MainActivity.this);
        }

        @JavascriptInterface
        public String getFcmToken() {
            return PushNotificationHelper.getFcmToken(MainActivity.this);
        }

        @JavascriptInterface
        public boolean isFcmReady() {
            return PushNotificationHelper.isFirebaseConfigured(MainActivity.this)
                && !PushNotificationHelper.getFcmToken(MainActivity.this).isEmpty();
        }

        @JavascriptInterface
        public boolean isFcmActive() {
            return PushNotificationHelper.isFcmModeActive(MainActivity.this);
        }

        @JavascriptInterface
        public void setFcmServerActive(boolean active) {
            PUSH_EXECUTOR.execute(() -> {
                PushNotificationHelper.setFcmServerActive(MainActivity.this, active);
                if (PushNotificationHelper.isEnabled(MainActivity.this)
                    && PushNotificationHelper.hasNotificationPermission(MainActivity.this)) {
                    PushNotificationHelper.scheduleBackgroundPolling(MainActivity.this, false);
                }
                dispatchJsCustomEvent("alagha-native-push-state-refresh");
            });
        }

        @JavascriptInterface
        public boolean hasPermission() {
            return PushNotificationHelper.hasNotificationPermission(MainActivity.this);
        }

        @JavascriptInterface
        public boolean isRegistered() {
            return PushNotificationHelper.isEnabled(MainActivity.this);
        }

        @JavascriptInterface
        public boolean isServiceRunning() {
            return NotificationPushService.isRunning();
        }

        @JavascriptInterface
        public boolean isSocketConnected() {
            return NotificationPushService.isSocketConnected();
        }

        @JavascriptInterface
        public boolean isIgnoringBatteryOptimizations() {
            return PushNotificationHelper.isIgnoringBatteryOptimizations(MainActivity.this);
        }

        @JavascriptInterface
        public boolean canScheduleExactAlarms() {
            return PushNotificationHelper.canScheduleExactAlarms(MainActivity.this);
        }

        @JavascriptInterface
        public void requestIgnoreBatteryOptimizations() {
            runOnUiThread(MainActivity.this::openBatteryOptimizationSettings);
        }

        @JavascriptInterface
        public void requestExactAlarmPermission() {
            runOnUiThread(MainActivity.this::openExactAlarmSettings);
        }

        @JavascriptInterface
        public void openOemBackgroundSettings() {
            runOnUiThread(() -> PushNotificationHelper.openOemBackgroundSettings(MainActivity.this));
        }

        @JavascriptInterface
        public String getPushDiagnostics() {
            return PushNotificationHelper.getDiagnosticsJson(MainActivity.this);
        }

        @JavascriptInterface
        public void requestPermissionAndEnable(
            String pollUrl,
            String schoolSlug,
            String pollToken,
            long lastEventId
        ) {
            runOnUiThread(() -> {
                if (PushNotificationHelper.hasNotificationPermission(MainActivity.this)) {
                    completeNativePushActivation(pollUrl, schoolSlug, pollToken, lastEventId);
                    return;
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                    && ContextCompat.checkSelfPermission(MainActivity.this, Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED) {
                    pendingPollUrl = pollUrl != null ? pollUrl : "";
                    pendingSchoolSlug = schoolSlug != null ? schoolSlug : BuildConfig.SCHOOL_SLUG;
                    pendingPollToken = pollToken != null ? pollToken : "";
                    pendingLastEventId = lastEventId;
                    hasPendingPushRequest = true;
                    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS);
                } else {
                    deliverJsPushCallback(false, true);
                }
            });
        }

        @JavascriptInterface
        public void syncRegistration(
            String pollUrl,
            String schoolSlug,
            String pollToken,
            long lastEventId
        ) {
            PUSH_EXECUTOR.execute(() -> {
                if (!PushNotificationHelper.hasNotificationPermission(MainActivity.this)) {
                    return;
                }
                boolean tokenChanged = PushNotificationHelper.saveRegistration(
                    MainActivity.this,
                    pollUrl,
                    schoolSlug,
                    pollToken,
                    lastEventId,
                    true
                );
                PushNotificationHelper.scheduleBackgroundPolling(MainActivity.this, tokenChanged);
            });
        }

        @JavascriptInterface
        public void disablePush() {
            PUSH_EXECUTOR.execute(() -> PushNotificationHelper.clearRegistration(MainActivity.this));
        }

        @JavascriptInterface
        public void showNotification(String title, String body, String url, String tag) {
            PUSH_EXECUTOR.execute(() -> PushNotificationHelper.showNotification(
                MainActivity.this,
                title,
                body,
                url,
                tag
            ));
        }

        @JavascriptInterface
        public void openNotificationSettings() {
            runOnUiThread(MainActivity.this::openAppNotificationSettings);
        }

        @JavascriptInterface
        public void clearWebCache() {
            runOnUiThread(() -> {
                if (webView != null) {
                    try {
                        // Clears HTTP disk/RAM cache ONLY; cookies, localStorage, and push prefs remain untouched
                        webView.clearCache(true);
                    } catch (Throwable ignored) {}
                }
            });
        }

        @JavascriptInterface
        public void reloadFresh(String targetUrl) {
            runOnUiThread(() -> loadFreshUrl(targetUrl, true));
        }

        @JavascriptInterface
        public int getNativeVersionCode() {
            return BuildConfig.VERSION_CODE;
        }

        @JavascriptInterface
        public String getNativeVersionName() {
            return BuildConfig.VERSION_NAME;
        }
    }

    private String sanitizeSchoolUrl(String rawUrl) {
        if (rawUrl != null && !rawUrl.trim().isEmpty()) {
            String trimmed = rawUrl.trim();
            if (trimmed.startsWith("/")) {
                return "https://" + BuildConfig.SCHOOL_HOST + trimmed;
            }
            try {
                Uri parsed = Uri.parse(trimmed);
                if (("https".equalsIgnoreCase(parsed.getScheme()) || "http".equalsIgnoreCase(parsed.getScheme()))
                    && BuildConfig.SCHOOL_HOST.equalsIgnoreCase(parsed.getHost())) {
                    return trimmed;
                }
            } catch (Throwable ignored) {}
        }
        return BuildConfig.SCHOOL_URL;
    }

    private void loadFreshUrl(String rawUrl, boolean clearHttpCache) {
        if (webView == null) return;
        if (clearHttpCache) {
            try {
                webView.clearCache(true);
            } catch (Throwable ignored) {}
        }
        Map<String, String> headers = new HashMap<>();
        headers.put("Cache-Control", "no-cache, no-store, must-revalidate");
        headers.put("Pragma", "no-cache");
        webView.loadUrl(sanitizeSchoolUrl(rawUrl), headers);
    }

    private String resolveStartUrl(Intent intent) {
        if (intent != null) {
            if (intent.getData() != null) {
                Uri data = intent.getData();
                if ("https".equalsIgnoreCase(data.getScheme())
                    && BuildConfig.SCHOOL_HOST.equalsIgnoreCase(data.getHost())) {
                    return data.toString();
                }
            }
            // Handle FCM system-tray notification tap extras (`data.url`) when opening from closed state
            String extraUrl = intent.getStringExtra("url");
            if (extraUrl != null && !extraUrl.trim().isEmpty()) {
                String trimmed = extraUrl.trim();
                if (trimmed.startsWith("/")) {
                    return "https://" + BuildConfig.SCHOOL_HOST + trimmed;
                }
                try {
                    Uri parsed = Uri.parse(trimmed);
                    if ("https".equalsIgnoreCase(parsed.getScheme())
                        && BuildConfig.SCHOOL_HOST.equalsIgnoreCase(parsed.getHost())) {
                        return trimmed;
                    }
                } catch (Throwable ignored) {}
            }
        }
        return BuildConfig.SCHOOL_URL;
    }

    private boolean handleUrlNavigation(Uri uri) {
        if (uri == null) return false;
        String scheme = uri.getScheme() != null ? uri.getScheme().toLowerCase() : "";
        String host = uri.getHost() != null ? uri.getHost().toLowerCase() : "";

        if (("https".equals(scheme) || "http".equals(scheme))
            && BuildConfig.SCHOOL_HOST.equalsIgnoreCase(host)) {
            return false;
        }
        openExternal(uri);
        return true;
    }

    private void openExternal(Uri uri) {
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, uri);
            startActivity(intent);
        } catch (Throwable ignored) {}
    }

    private void handleWebPermissionRequest(PermissionRequest request) {
        List<String> needed = new ArrayList<>();
        for (String res : request.getResources()) {
            if (PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(res)
                && ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                    != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.CAMERA);
            }
            if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(res)
                && ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                    != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.RECORD_AUDIO);
            }
        }
        if (needed.isEmpty()) {
            try {
                request.grant(request.getResources());
            } catch (Throwable ignored) {}
        } else {
            pendingWebPermission = request;
            runtimePermissionLauncher.launch(needed.toArray(new String[0]));
        }
    }

    private LinearLayout buildSplashOverlay() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setGravity(Gravity.CENTER);
        layout.setBackgroundColor(softTintColor);
        layout.setPadding(dp(28), dp(28), dp(28), dp(28));
        layout.setLayoutParams(new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        ));

        ImageView logo = new ImageView(this);
        logo.setImageResource(R.drawable.school_splash_logo);
        LinearLayout.LayoutParams logoLp = new LinearLayout.LayoutParams(dp(110), dp(110));
        logo.setLayoutParams(logoLp);
        logo.setScaleType(ImageView.ScaleType.CENTER_CROP);
        layout.addView(logo);

        TextView title = new TextView(this);
        title.setText(BuildConfig.SCHOOL_NAME);
        title.setTextSize(20f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(Color.parseColor("#12372C"));
        title.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        );
        titleLp.topMargin = dp(18);
        title.setLayoutParams(titleLp);
        layout.addView(title);

        ProgressBar spinner = new ProgressBar(this);
        spinner.setIndeterminateTintList(ColorStateList.valueOf(primaryColor));
        LinearLayout.LayoutParams spLp = new LinearLayout.LayoutParams(dp(34), dp(34));
        spLp.topMargin = dp(20);
        spinner.setLayoutParams(spLp);
        layout.addView(spinner);

        return layout;
    }

    private LinearLayout buildErrorOverlay() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setGravity(Gravity.CENTER);
        layout.setBackgroundColor(Color.parseColor("#F7FAF8"));
        layout.setPadding(dp(28), dp(28), dp(28), dp(28));
        layout.setVisibility(View.GONE);
        layout.setLayoutParams(new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        ));

        TextView heading = new TextView(this);
        heading.setText("تعذر الاتصال بالإنترنت");
        heading.setTextSize(19f);
        heading.setTypeface(Typeface.DEFAULT_BOLD);
        heading.setTextColor(Color.parseColor("#1E293B"));
        heading.setGravity(Gravity.CENTER);
        layout.addView(heading);

        TextView desc = new TextView(this);
        desc.setText("يرجى التحقق من اتصال الهاتف بالإنترنت ثم إعادة المحاولة لفتح تطبيق " + BuildConfig.SCHOOL_NAME);
        desc.setTextSize(14f);
        desc.setTextColor(Color.parseColor("#64748B"));
        desc.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams descLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        );
        descLp.topMargin = dp(10);
        desc.setLayoutParams(descLp);
        layout.addView(desc);

        Button retry = new Button(this);
        retry.setText("إعادة المحاولة");
        retry.setTextColor(Color.WHITE);
        retry.setTypeface(Typeface.DEFAULT_BOLD);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(primaryColor);
        bg.setCornerRadius(dp(14));
        retry.setBackground(bg);
        retry.setPadding(dp(28), dp(12), dp(28), dp(12));
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        );
        btnLp.topMargin = dp(22);
        retry.setLayoutParams(btnLp);
        retry.setOnClickListener(v -> {
            errorOverlay.setVisibility(View.GONE);
            loadFreshUrl(BuildConfig.SCHOOL_URL, true);
        });
        layout.addView(retry);

        return layout;
    }

    private void hideSplashOverlay() {
        if (splashOverlay == null || splashOverlay.getVisibility() == View.GONE) return;
        splashOverlay.animate()
            .alpha(0f)
            .setDuration(240)
            .withEndAction(() -> splashOverlay.setVisibility(View.GONE))
            .start();
    }

    private void enforceLightBars() {
        try {
            WindowInsetsControllerCompat ic =
                WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
            if (ic != null) {
                ic.setAppearanceLightStatusBars(true);
                ic.setAppearanceLightNavigationBars(true);
            }
        } catch (Throwable ignored) {}
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private int safeParseColor(String hex, int fallback) {
        try {
            return Color.parseColor(hex);
        } catch (Throwable ignored) {
            return fallback;
        }
    }
}
