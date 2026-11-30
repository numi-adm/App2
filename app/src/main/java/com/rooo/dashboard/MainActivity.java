package com.rooo.dashboard;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Rect;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.PixelCopy;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

public class MainActivity extends Activity {

    private static final int REQ_FILE_CHOOSER = 1001;
    private static final int REQ_SAVE_CSV = 1002;
    private static final int REQ_BOT_TEMPLATE = 1003;

    private static final String JS_INSPECT_PAGE =
            "(function(){" +
            "  function deep(el, depth, out){" +
            "    if(!el || depth > 4) return;" +
            "    try { var t = el.innerText || el.textContent || ''; if(t) out.push(t); } catch(e){}" +
            "    try { if(el.shadowRoot) deep(el.shadowRoot, depth + 1, out); } catch(e){}" +
            "  }" +
            "  var parts = [];" +
            "  try { if(document.title) parts.push(document.title); } catch(e){}" +
            "  try {" +
            "    var sels = ['[role=dialog]','[class*=modal]','[class*=Modal]','[data-testid*=modal]','[class*=alert]','[class*=Alert]','[class*=notification]','[class*=Notification]'];" +
            "    for (var s = 0; s < sels.length; s++) {" +
            "      try { document.querySelectorAll(sels[s]).forEach(function(el){ deep(el, 0, parts); }); } catch(e){}" +
            "    }" +
            "  } catch(e){}" +
            "  try {" +
            "    var nodes = document.querySelectorAll('*');" +
            "    for (var i = 0; i < nodes.length; i++) {" +
            "      var host = nodes[i];" +
            "      var sr = null;" +
            "      try { sr = host.shadowRoot; } catch(e){}" +
            "      if (sr) deep(sr, 0, parts);" +
            "    }" +
            "  } catch(e){}" +
            "  try { if(document.body) parts.push(document.body.innerText || ''); } catch(e){}" +
            "  try {" +
            "    Array.from(document.querySelectorAll('iframe')).forEach(function(f){" +
            "      try { var d = f.contentDocument; if(d && d.body) parts.push(d.body.innerText || ''); } catch(e){}" +
            "    });" +
            "  } catch(e){}" +
            "  var ark = false;" +
            "  try {" +
            "    ark = Array.from(document.querySelectorAll('iframe')).some(function(f){" +
            "      return /arkose|funcaptcha|captcha/i.test(f.src || '') && (f.offsetWidth > 0 || f.offsetHeight > 0);" +
            "    });" +
            "  } catch(e){}" +
            "  return JSON.stringify({url: location.href, text: parts.join('\\n').slice(0, 16000), arkose: ark});" +
            "})();";

    private WebView dashWebView;
    private WebView robloxWebView;
    private LinearLayout browserContainer;
    private TextView browserTitle;
    private TextView browserStatusBadge;
    private TextView botBadge;   // แสดง log บอทบนแถบ browser (ไม่รบกวนการจับภาพ WebView)
    private final java.util.ArrayDeque<String> badgeLogLines = new java.util.ArrayDeque<>(); // log หลายบรรทัดบนแถบ
    private static final String CRASH_FILE = "last_crash.txt";   // เก็บ stack trace ตอนแอป crash
    private boolean tapPointArmed = false;   // กำลังรอผู้ใช้แตะจอเพื่อจับพิกัดกด

    private ValueCallback<Uri[]> fileUploadCallback;
    private String pendingCsvExport = "";

    private volatile int activeAccountIdx = -1;
    private boolean autoFillPending = false;
    private volatile boolean browserOpen = false;
    private boolean currentCleanSession = true;
    private boolean currentAutoFill = true;
    private boolean autoCheckMode = false;
    private boolean autoAdvanceMode = false;
    private String noticedStatus = "";
    private String lastStatus = "";
    private String lastNote = "";
    private String lastGrabStatus = "";
    private int autoRetryCount = 0;
    private volatile int openToken = 0;
    private final Object sessionStateLock = new Object();
    private boolean skipScheduled = false;
    private Runnable advanceRunnable = null;   // แทนที่ delay ได้ (กัน delay เก่าค้างบังปุ่มดึงใหม่)

    private final List<Integer> accountQueue = Collections.synchronizedList(new ArrayList<>());
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private volatile boolean destroyed = false;
    private volatile ExecutorService cookieCheckExecutor;
    private final Object cookieExecLock = new Object();
    private final AtomicBoolean classifyInFlight = new AtomicBoolean(false);
    /* แยกงานหนักออกจาก UI thread: C classifier/DB write และการถอดรหัสรูปต้นแบบ */
    private final ExecutorService classifyExecutor = Executors.newSingleThreadExecutor();
    private final ExecutorService botDecodeExecutor = Executors.newSingleThreadExecutor();

    /* Auto-Hold Bot (พอร์ตจาก FFFFFF/bot.py) */
    private AutoHoldBot autoHoldBot;
    private BotStorage botStorage;
    private volatile boolean pendingTemplateRelease = false;
    private final java.util.concurrent.atomic.AtomicBoolean autoConnectStop =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    /* โหมด WebView: จับภาพและส่งทัชจาก robloxWebView โดยตรง (ไม่ต้อง ADB) */
    private volatile String lastWebCaptureError = "";
    /* ดีบักโหมดข้อความ: บอกว่าอ่านจากหน้าไหน/ได้กี่ตัว/เจอ shadow หรือ iframe ข้ามโดเมน */
    private volatile String lastTextDiag = "";
    private volatile String lastTextUrl = "";
    /* MutationObserver ในหน้าเว็บส่งข้อความมาให้by bridge — ไม่ต้องถาม WebView ทุก tick */
    private static final long BOT_TEXT_FRESH_MS = 600L;
    private volatile String pushedBotText = "";
    private volatile String pushedBotTextDiag = "";
    private volatile String pushedBotTextUrl = "";
    private volatile long pushedBotTextAt = 0L;
    private long pixelCopySkipUntil = 0L;
    private final AutoHoldBot.CaptureProvider webCaptureProvider = new AutoHoldBot.CaptureProvider() {
        @Override public AutoHoldBot.Frame capture() { return captureWebViewFrame(); }
        @Override public String lastError() { return lastWebCaptureError; }
    };
    private long webTouchDownTime = 0L;
    private final AutoHoldBot.TouchProvider webTouchProvider = new AutoHoldBot.TouchProvider() {
        @Override public void down(int x, int y) { webTouchDownTime = SystemClock.uptimeMillis(); postWebTouch(MotionEvent.ACTION_DOWN, x, y, webTouchDownTime); }
        @Override public void move(int x, int y) { postWebTouch(MotionEvent.ACTION_MOVE, x, y, webTouchDownTime); }
        @Override public void up(int x, int y) { postWebTouch(MotionEvent.ACTION_UP, x, y, webTouchDownTime); }
    };

    /** อ่านข้อความที่แสดงอยู่ในหน้าเว็บ (DOM) — ใช้กับโหมดบอท "ข้อความ" */
    private final AutoHoldBot.TextProvider webTextProvider = new AutoHoldBot.TextProvider() {
        @Override public String visibleText() {
            /* observer ส่งข้อความมาเรื่อย ๆ → ใช้ค่าในแคชก่อน ไม่ต้องรอ evaluateJavascript */
            if (pushedBotTextAt > 0
                    && System.currentTimeMillis() - pushedBotTextAt <= BOT_TEXT_FRESH_MS) {
                lastTextDiag = pushedBotTextDiag;
                lastTextUrl = pushedBotTextUrl;
                return pushedBotText;
            }
            return readWebViewText();   // fallback สำหรับ canvas/WebGL หรือหน้าที่ไม่ mutate DOM
        }
        @Override public String diag() { return currentBotTextDiag(); }
    };

    /** ล้างค่าข้อความเก่าตอนเปลี่ยนหน้า/เซสชัน กันบอทอ่านข้อความของรอบก่อน */
    private void resetBotTextCache() {
        pushedBotText = "";
        pushedBotTextDiag = "";
        pushedBotTextUrl = "";
        pushedBotTextAt = 0L;
        lastTextDiag = "";
        lastTextUrl = "";
    }

    /** ใช้ diag จาก observer ถ้ายังสด ไม่เช่นนั้นค่อยใช้ค่าที่อ่านแบบ pull */
    private String currentBotTextDiag() {
        String d, u;
        if (pushedBotTextAt > 0 && System.currentTimeMillis() - pushedBotTextAt <= BOT_TEXT_FRESH_MS) {
            d = pushedBotTextDiag == null ? "" : pushedBotTextDiag;
            u = pushedBotTextUrl == null ? "" : pushedBotTextUrl;
        } else {
            d = lastTextDiag == null ? "" : lastTextDiag;
            u = lastTextUrl == null ? "" : lastTextUrl;
        }
        return d + (u.isEmpty() ? "" : " | url=" + u);
    }

    /* ต้อง hook attachShadow ก่อนหน้าเว็บสร้าง modal — ไม่เช่นนั้น shadow แบบ closed จะเก็บคืนไม่ได้
     * และติดตั้ง MutationObserver ส่งข้อความมา bridge แทนการ evaluateJavascript ทุก tick */
    private void injectShadowHook(WebView w) {
        if (w == null) return;
        try {
            w.evaluateJavascript(
                    "(function(){try{if(window.__roooFastTextInstalled)return;"
                            + "window.__roooFastTextInstalled=true;window.__roooClosedShadows=[];"
                            + "var o=Element.prototype.attachShadow;"
                            + "Element.prototype.attachShadow=function(i){var s=o.call(this,i);"
                            + "if(i&&i.mode==='closed'&&s&&window.__roooClosedShadows.indexOf(s)<0)"
                            + "window.__roooClosedShadows.push(s);return s;};"
                            + "var observed=[],lastSent='',timer=null;"
                            + "var obs=new MutationObserver(function(){schedule();});"
                            + "function watch(root){if(!root||observed.indexOf(root)>=0)return;"
                            + "observed.push(root);try{obs.observe(root,{subtree:true,childList:true,characterData:true});}catch(e){}}"
                            + "function collect(){var out=[],seen=[],shadows=0,blocked=0,err='';"
                            + "function push(t){if(t&&String(t).length)out.push(String(t));}"
                            + "function walk(root){try{if(!root||seen.indexOf(root)>=0)return;seen.push(root);watch(root);"
                            + "var b=root.body||root.documentElement;"
                            + "if(b)push(b.innerText||b.textContent||'');else push(root.textContent||'');"
                            + "var all=root.querySelectorAll?root.querySelectorAll('*'):[];"
                            + "for(var i=0;i<all.length;i++){var el=all[i];if(el.shadowRoot){shadows++;walk(el.shadowRoot);}}"
                            + "var closed=window.__roooClosedShadows||[];"
                            + "for(var k=0;k<closed.length;k++){"
                            + "if(closed[k]&&(!closed[k].host||closed[k].host.isConnected)"
                            + "&&seen.indexOf(closed[k])<0){shadows++;walk(closed[k]);}}"
                            + "var fs=root.querySelectorAll?root.querySelectorAll('iframe'):[];"
                            + "for(var j=0;j<fs.length;j++){try{var d=fs[j].contentDocument;"
                            + "if(d)walk(d);else blocked++;}catch(e){blocked++;}}}catch(e){err=String(e&&e.message||e);}}"
                            + "if(document.title)push(document.title);walk(document);"
                            + "var b=document.body||document.documentElement;"
                            + "return {t:out.join(String.fromCharCode(10)).slice(0,20000),"
                            + "d:'rs='+(document.readyState||'')+' · body='+(b?String(b.innerText||b.textContent||'').length:0)"
                            + "+' · shadow='+shadows+' · iframeX='+blocked+(err?' · err='+err:''),"
                            + "u:String(location&&location.href||'')};}"
                            + "function send(){try{var o=collect();var s=JSON.stringify(o);"
                            + "if(s===lastSent)return;lastSent=s;"
                            + "if(window.BotText&&window.BotText.onText)window.BotText.onText(s);}catch(e){}}"
                            + "function schedule(){if(timer)return;timer=setTimeout(function(){timer=null;send();},100);}"
                            + "window.__roooBotTextCollect=collect;"
                            + "obs.observe(document,{subtree:true,childList:true,characterData:true});"
                            + "schedule();}catch(e){}})()", null);
        } catch (Exception ignored) {
        }
    }

    private String readWebViewText() {
        if (destroyed || robloxWebView == null) {
            lastTextDiag = "ยังไม่มี WebView — เปิดแผง browser ก่อน";
            return "";
        }
        final String[] out = {""};
        final CountDownLatch latch = new CountDownLatch(1);
        runOnUiThread(() -> {
            if (destroyed) {
                latch.countDown();
                return;
            }
            try {
                /* hook ถูกติดตั้งใน onPageStarted แล้ว — ไม่ต้องยิงทุกครั้งที่อ่านข้อความ */
                /* evaluateJavascript จะ JSON-encode ผลลัพธ์อยู่แล้ว → return object ตรง ๆ
                 * walk() รวม body + iframe + shadow DOM (open และ closed ที่ hook ไว้) */
                robloxWebView.evaluateJavascript(
                        "(function(){var out=[],seen=[],lastShadows=0,lastBlocked=0,lastErr='';"
                                + "var closed=window.__roooClosedShadows||[];"
                                + "function push(t){if(t&&String(t).length)out.push(String(t));}"
                                + "function walk(root){try{"
                                + "if(!root||seen.indexOf(root)>=0)return;seen.push(root);"
                                + "var b=root.body||root.documentElement;"
                                + "if(b)push(b.innerText||b.textContent||'');"
                                + "else push(root.textContent||'');"
                                + "var all=root.querySelectorAll?root.querySelectorAll('*'):[];"
                                + "for(var i=0;i<all.length;i++){var el=all[i];"
                                + "if(el.shadowRoot){lastShadows++;walk(el.shadowRoot);}}"
                                + "for(var k=0;k<closed.length;k++){"
                                + "if(closed[k]&&(!closed[k].host||closed[k].host.isConnected)"
                                + "&&seen.indexOf(closed[k])<0){lastShadows++;walk(closed[k]);}}"
                                + "var fs=root.querySelectorAll?root.querySelectorAll('iframe'):[];"
                                + "for(var j=0;j<fs.length;j++){try{var d=fs[j].contentDocument;"
                                + "if(d)walk(d);else lastBlocked++;}catch(e){lastBlocked++;}}"
                                + "}catch(e){lastErr=String(e&&e.message||e);}}"
                                + "if(document.title)push(document.title);"
                                + "walk(document);"
                                + "var b=document.body||document.documentElement;"
                                + "return {t:out.join(String.fromCharCode(10)).slice(0,20000),"
                                + "url:String(location&&location.href||''),"
                                + "rs:document.readyState||'',"
                                + "bodyLen:b?String(b.innerText||b.textContent||'').length:0,"
                                + "shadows:lastShadows,blocked:lastBlocked,err:lastErr,"
                                + "html:(document.documentElement&&document.documentElement.outerHTML||'').slice(0,300)};})()",
                        value -> {
                            try {
                                JSONObject j = new JSONObject(value);
                                out[0] = j.optString("t", "");
                                lastTextUrl = j.optString("url", "");
                                lastTextDiag = "rs=" + j.optString("rs", "")
                                        + " · body=" + j.optInt("bodyLen", 0)
                                        + " · shadow=" + j.optInt("shadows", 0)
                                        + " · iframeX=" + j.optInt("blocked", 0);
                                String err = j.optString("err", "");
                                if (!err.isEmpty()) lastTextDiag += " · err=" + err;
                                if (out[0].isEmpty()) {
                                    String html = j.optString("html", "");
                                    if (!html.isEmpty()) lastTextDiag += " · html=" + html;
                                }
                                /* ผลจาก pull ก็เก็บลงแคชด้วย — รอบถัด ๆ ไปไม่ต้องถาม WebView ซ้ำ */
                                pushedBotText = out[0];
                                pushedBotTextDiag = lastTextDiag;
                                pushedBotTextUrl = lastTextUrl;
                                pushedBotTextAt = System.currentTimeMillis();
                            } catch (Exception e) {
                                lastTextDiag = "parse error: " + e.getMessage()
                                        + " · raw=" + (value == null ? "null" : value);
                            }
                            latch.countDown();
                        });
            } catch (Exception e) {
                lastTextDiag = "evaluate error: " + e.getMessage();
                latch.countDown();
            }
        });
        try {
            /* สั้นลงจาก 1500→350ms: หน้าเกมหนัก ๆ ไม่ให้บอทค้างรอ WebView ทุก tick */
            if (!latch.await(350, TimeUnit.MILLISECONDS)) {
                lastTextDiag = "หมดเวลาอ่านข้อความ → ใช้ค่าจาก observer";
                return pushedBotText;   // ใช้ค่าล่าสุดแทนการรายงานว่าข้อความหาย
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            lastTextDiag = "ขัดจังหวะตอนอ่านข้อความ → ใช้ค่าจาก observer";
            return pushedBotText;
        }
        return out[0];
    }

    private final Runnable liveInspectorRunnable = new Runnable() {
        @Override
        public void run() {
            if (destroyed || !browserOpen || robloxWebView == null
                    || browserContainer == null
                    || browserContainer.getVisibility() != View.VISIBLE) {
                return;
            }
            inspectCurrentRobloxPage();
            /* ห่างขึ้นจาก 1500ms → 2200ms: ลดภาระ evaluateJavascript WebView
             * (ยังไวอยู่เพราะ onPageFinished + ปุ่มดึงเรียก inspect ทันทีอยู่แล้ว) */
            scheduleInspector(2200);
        }
    };

    /** ใช้ทางเดียวเพื่อไม่ให้ inspector ตัวเดิมค้างซ้อนกันหลังเปลี่ยนไอดี/ลองใหม่ */
    private void scheduleInspector(long delayMs) {
        if (destroyed) return;
        mainHandler.removeCallbacks(liveInspectorRunnable);
        mainHandler.postDelayed(liveInspectorRunnable, delayMs);
    }

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        installCrashLogger();   // กันเคสแอปปิดแล้วไม่รู้สาเหตุ — เก็บ stack trace ไว้ใน last_crash.txt

        File dbFile = new File(getFilesDir(), "accounts.json");
        if (!dbFile.exists()) {
            copyAssetToFile("accounts.json", dbFile);
        }
        NativeBridge.initDb(dbFile.getAbsolutePath());

        botStorage = new BotStorage(this);
        autoHoldBot = new AutoHoldBot((text, color, force) -> notifyBot(text, color, force), botStorage);
        autoHoldBot.setCaptureProvider(webCaptureProvider);
        autoHoldBot.setTouchProvider(webTouchProvider);
        autoHoldBot.setTextProvider(webTextProvider);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.parseColor("#1e1e1e"));

        // 1. Main Dashboard WebView
        dashWebView = new WebView(this);
        WebSettings ds = dashWebView.getSettings();
        ds.setJavaScriptEnabled(true);
        ds.setDomStorageEnabled(true);
        ds.setAllowFileAccess(true);
        ds.setAllowContentAccess(true);
        dashWebView.setBackgroundColor(Color.parseColor("#1e1e1e"));
        dashWebView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView webView,
                                             ValueCallback<Uri[]> filePathCallback,
                                             FileChooserParams fileChooserParams) {
                if (fileUploadCallback != null) {
                    fileUploadCallback.onReceiveValue(null);
                }
                fileUploadCallback = filePathCallback;
                try {
                    Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
                    intent.addCategory(Intent.CATEGORY_OPENABLE);
                    intent.setType("*/*");
                    String[] mimeTypes = {"text/csv", "text/comma-separated-values", "text/plain", "*/*"};
                    intent.putExtra(Intent.EXTRA_MIME_TYPES, mimeTypes);
                    startActivityForResult(Intent.createChooser(intent, "เลือกไฟล์ Sheet (.csv)"), REQ_FILE_CHOOSER);
                    return true;
                } catch (Exception e) {
                    fileUploadCallback = null;
                    return false;
                }
            }
        });
        dashWebView.setWebViewClient(new WebViewClient() {
            private boolean autoConnectTriggered = false;

            @Override
            public void onPageFinished(WebView view, String url) {
                if (!autoConnectTriggered) {
                    autoConnectTriggered = true;
                    autoConnectBot();
                }
            }
        });
        dashWebView.addJavascriptInterface(new JsBridge(), "NativeApp");
        dashWebView.loadUrl("file:///android_asset/dashboard.html");

        root.addView(dashWebView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));

        // 2. Slide-up In-App Roblox Browser Panel (Single WebView)
        browserContainer = new LinearLayout(this);
        browserContainer.setOrientation(LinearLayout.VERTICAL);
        browserContainer.setBackgroundColor(Color.parseColor("#181818"));
        browserContainer.setVisibility(View.GONE);

        // Top toolbar: Account title & action buttons
        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setBackgroundColor(Color.parseColor("#262626"));
        int pad = dp(6);
        topBar.setPadding(pad, pad, pad, pad);

        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        browserTitle = new TextView(this);
        browserTitle.setTextColor(Color.WHITE);
        browserTitle.setTextSize(13f);
        browserTitle.setText("Roblox Browser");
        titleCol.addView(browserTitle);

        browserStatusBadge = new TextView(this);
        browserStatusBadge.setTextColor(Color.parseColor("#99ccff"));
        browserStatusBadge.setTextSize(11f);
        browserStatusBadge.setText("กำลังโหลดและเช็คสถานะ...");
        titleCol.addView(browserStatusBadge);

        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        topBar.addView(titleCol, titleLp);

        Button btnGrab = makeBarButton("ดึง Cookie", "#1d7a34");
        btnGrab.setOnClickListener(v -> grabAndGoNext());
        topBar.addView(btnGrab);

        Button btnRetry = makeBarButton("ลองใหม่", "#8a5a00");
        btnRetry.setOnClickListener(v -> retryCurrentAccount());
        topBar.addView(btnRetry);

        // แถบ "หน้าหลัก" สำหรับหยุดกลางทางและกลับหน้าหลักทันที
        Button btnHome = makeBarButton("หน้าหลัก", "#444444");
        btnHome.setOnClickListener(v -> {
            stopQueueAndCloseBrowser();
            notifyDashboard("หยุดการทำงานและกลับสู่หน้าหลักแล้ว");
        });
        topBar.addView(btnHome);

        // ปุ่มทดสอบทัช — ใช้เช็กว่าเส้นทาง dispatchTouchEvent ไปถึง WebView หรือไม่
        Button btnTestTap = makeBarButton("👆 ทดสอบแตะ", "#2c6e8f");
        btnTestTap.setOnClickListener(v -> testWebTap(-1, -1));
        topBar.addView(btnTestTap);

        // คัดลอกข้อความที่บอทดึงจากหน้าเว็บ (DOM/shadow/iframe) ใส่คลิปบอร์ด
        Button btnCopyText = makeBarButton("📋 คัดลอก", "#2c6e8f");
        btnCopyText.setOnClickListener(v -> copyExtractedTextFromBar());
        topBar.addView(btnCopyText);

        Button btnLogCopy = makeBarButton("📜 Log", "#2c6e8f");
        btnLogCopy.setOnClickListener(v -> copyBotLogFromBar());
        topBar.addView(btnLogCopy);

        Button btnCloseNext = makeBarButton("ปิด / ถัดไป ⏭", "#a02828");
        btnCloseNext.setOnClickListener(v -> closeAndOpenNextAccount());
        topBar.addView(btnCloseNext);

        browserContainer.addView(topBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        /* แถวบอทเต็มความกว้าง — แตะเพื่อเปิด/หยุดบอท (ปุ่มบนแถบเครื่องมือมีเยอะจนล้นจอ) */
        botBadge = new TextView(this);
        botBadge.setTextColor(Color.parseColor("#8ecbff"));
        botBadge.setTextSize(10.5f);
        /* เดิม setSingleLine + ellipsize ทำให้ log ที่เหลือกลายเป็น "..." อ่านเหตุผลไม่ได้
         * เปลี่ยนเป็นหลายบรรทัด + เลื่อนอ่านได้ (กด📜 Log เพื่อคัดลอก log เต็ม) */
        botBadge.setSingleLine(false);
        botBadge.setEllipsize(null);
        botBadge.setMaxLines(5);
        botBadge.setMaxHeight(dp(96));
        botBadge.setMovementMethod(android.text.method.ScrollingMovementMethod.getInstance());
        /* อย่าเปิด scrollbar — บน Android บางเครื่อง (MuMu) onDrawScrollBars แล้ว NPE
         * ScrollBarDrawable.mutate() ได้ ให้เลื่อนอ่านด้วยนิ้วได้โดยไม่โชว์แถบแทน */
        botBadge.setVerticalScrollBarEnabled(false);
        botBadge.setText("🤖 บอท: ปิดอยู่ — แตะบรรทัดนี้เพื่อเริ่ม/หยุด (กดค้าง = คัดลอก log)");
        botBadge.setBackgroundColor(Color.parseColor("#202a33"));
        botBadge.setPadding(dp(8), dp(5), dp(8), dp(5));
        botBadge.setOnClickListener(v -> toggleBotFromBar());
        botBadge.setOnLongClickListener(v -> {
            copyBotLogFromBar();   // กดค้างที่แถวบอท = คัดลอก log เต็ม
            return true;
        });
        browserContainer.addView(botBadge, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        /* แถวพิกัดกด — แตะปุ่มแล้วแตะบนหน้าเกมเพื่อบันทึกจุดที่อยากให้บอทกด */
        LinearLayout tapRow = new LinearLayout(this);
        tapRow.setOrientation(LinearLayout.HORIZONTAL);
        tapRow.setBackgroundColor(Color.parseColor("#202a33"));
        Button btnArmTap = makeBarButton("📍 จับพิกัด(WebV)", "#1d6a4a");
        btnArmTap.setOnClickListener(v -> {
            tapPointArmed = true;
            Toast.makeText(this, "แตะบนหน้าเกม 1 ครั้งเพื่อบันทึกพิกัด (โหมด WebView)", Toast.LENGTH_SHORT).show();
            if (autoHoldBot != null) {
                autoHoldBot.note("📍 พร้อมจับพิกัด — แตะบนหน้าเกม 1 ครั้ง", "#8ecbff");
            }
        });
        tapRow.addView(btnArmTap, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button btnClearPoints = makeBarButton("🗑 ล้างพิกัด", "#5a3030");
        btnClearPoints.setOnClickListener(v -> clearTapPointsFromBar());
        tapRow.addView(btnClearPoints, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        browserContainer.addView(tapRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        robloxWebView = new WebView(this);
        /* ดักแตะจอเพื่อจับพิกัด — return false ไม่ไปขัดการทำงานปกติของ WebView */
        robloxWebView.setOnTouchListener((v, event) -> {
            if (tapPointArmed && event.getAction() == MotionEvent.ACTION_DOWN) {
                tapPointArmed = false;
                addTapPointFromBar(Math.round(event.getX()), Math.round(event.getY()));
            }
            return false;
        });
        WebSettings rs = robloxWebView.getSettings();
        rs.setJavaScriptEnabled(true);
        rs.setDomStorageEnabled(true);
        rs.setUserAgentString("Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36");
        /* หน้าเกมเป็น untrusted → เปิดเผยเฉพาะ bridge รับข้อความ (ไม่ใช้ JsBridge ของ dashboard) */
        robloxWebView.addJavascriptInterface(new BotTextBridge(), "BotText");

        CookieManager cm = CookieManager.getInstance();
        cm.setAcceptCookie(true);
        cm.setAcceptThirdPartyCookies(robloxWebView, true);

        robloxWebView.setWebChromeClient(new WebChromeClient());
        robloxWebView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageStarted(WebView view, String url, Bitmap favicon) {
                super.onPageStarted(view, url, favicon);
                resetBotTextCache();      // กันข้อความหน้าเก่าค้างมาหน้าใหม่
                injectShadowHook(view);   // hook shadow + observer ก่อนหน้าเว็บสร้าง modal
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return false;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                final int idx = activeAccountIdx;
                final int token = openToken;
                if (!destroyed && autoFillPending && url != null && url.contains("/login") && idx >= 0) {
                    autoFillPending = false;
                    /* buildLoginJs ต้องถือ g_state_mutex — อย่าทำบน UI thread */
                    try {
                        classifyExecutor.execute(() -> {
                            final String js = NativeBridge.buildLoginJs(idx);
                            view.post(() -> {
                                if (!destroyed && browserOpen && activeAccountIdx == idx
                                        && token == openToken
                                        && js != null && !js.isEmpty()
                                        && robloxWebView == view) {
                                    view.evaluateJavascript(js, null);
                                }
                            });
                        });
                    } catch (Exception ignored) {
                    }
                    // ไม่จับเวลา — รอเหตุการณ์จากหน้าเว็บอย่างเดียว
                }
                mainHandler.postDelayed(() -> {
                    /* กันหน้าเก่าส่ง onPageFinished ช้า� แล้วไป classify ไอดีใหม่ */
                    if (!destroyed && browserOpen && token == openToken && idx == activeAccountIdx) {
                        inspectCurrentRobloxPage();
                    }
                }, 500);
            }
        });

        browserContainer.addView(robloxWebView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        root.addView(browserContainer, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));

        setContentView(root);

        /* ตอนนี้ dashWebView/botBadge มีแล้ว — note จะไม่ถูก swallow เหมือนตอน onCreate ตอนต้น */
        try {
            android.content.pm.PackageInfo pi = getPackageManager()
                    .getPackageInfo(getPackageName(), 0);
            autoHoldBot.note("🧩 แอปเวอร์ชัน " + pi.versionName
                    + " (build " + pi.versionCode + ")", "#8ecbff");
        } catch (Exception ignored) {
        }
        String crashAtStart = readCrashText();
        if (!crashAtStart.isEmpty()) {
            autoHoldBot.note("⚠️ พบ crash ล่าสุด — คัดลอก stack trace ใส่คลิปบอร์ดให้แล้ว", "#c0392b");
            try {
                ClipboardManager cb = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                if (cb != null) cb.setPrimaryClip(ClipData.newPlainText("rooo-crash", crashAtStart));
                Toast.makeText(this, "คัดลอก stack trace แล้ว — วางมาให้ผมได้เลย", Toast.LENGTH_LONG).show();
            } catch (Exception ignored) {
            }
        }
    }

    private void inspectCurrentRobloxPage() {
        if (destroyed || !browserOpen || activeAccountIdx < 0 || robloxWebView == null) return;
        /* ระหว่างบอท WebView กำลังกดค้าง/สแกนหน้าเกม ไม่ต้องตรวจสถานะหรือเปลี่ยนหน้า
         * (การ navigate/ปิดแผงจะทำให้บอทหลุดโฟกัสและจับภาพไม่ได้) */
        if (botRunningInWebView()) return;

        final int idx = activeAccountIdx;
        final int token = openToken;
        final WebView wv = robloxWebView;
        wv.evaluateJavascript(JS_INSPECT_PAGE, value -> {
            if (destroyed || !browserOpen || activeAccountIdx != idx || token != openToken
                    || robloxWebView != wv || botRunningInWebView()) return;
            String url = wv.getUrl() != null ? wv.getUrl() : "";
            String pageText = "";
            boolean hasArkose = false;

            try {
                if (value != null && value.length() > 2 && !value.equals("null")) {
                    String rawJson = value;
                    if (rawJson.startsWith("\"") && rawJson.endsWith("\"")) {
                        rawJson = new org.json.JSONTokener(rawJson).nextValue().toString();
                    }
                    JSONObject obj = new JSONObject(rawJson);
                    url = obj.optString("url", url);
                    pageText = obj.optString("text", "");
                    hasArkose = obj.optBoolean("arkose", false);
                }
            } catch (Exception ignored) {
            }

            CookieManager cm = CookieManager.getInstance();
            String c1 = cm.getCookie("https://www.roblox.com");
            String c2 = cm.getCookie("https://roblox.com");
            final String finalUrl = url;
            final String finalText = pageText;
            final boolean finalArkose = hasArkose;
            final String finalCookies = (c1 != null ? c1 : "") + "; " + (c2 != null ? c2 : "");

            /* C classifier + เขียน accounts.json อาจหนัก — เอาไปทำบน worker แล้วค่อยกลับมาแตะ UI */
            /* กัน task ค้างซ้อนกันจนเขียนสถานะเดิมซ้ำ/คิวโป่งพอง */
            if (!classifyInFlight.compareAndSet(false, true)) return;
            try {
                classifyExecutor.execute(() -> {
                    try {
                        /* อย่าให้ task ค้างไปเขียน accounts.json ของไอดี/เซสชันที่ปิดไปแล้ว */
                        if (destroyed || !browserOpen || activeAccountIdx != idx || token != openToken
                                || botRunningInWebView()) return;
                        final String resJson;
                        try {
                            /* ล็อกเดียวกับการเปลี่ยนไอดี/ปิดแผง — กัน session เปลี่ยนระหว่างเช็คกับเขียน DB */
                            synchronized (sessionStateLock) {
                                if (destroyed || !browserOpen || activeAccountIdx != idx
                                        || token != openToken || botRunningInWebView()) return;
                                resJson = NativeBridge.classifyPage(idx, finalUrl, finalText,
                                        finalArkose, finalCookies);
                            }
                        } catch (Throwable ignored) {
                            return;
                        }
                        runOnUiThread(() -> {
                            if (destroyed || !browserOpen || activeAccountIdx != idx || token != openToken
                                    || robloxWebView != wv || botRunningInWebView()) {
                                return;
                            }
                            handleInspectionResult(idx, finalUrl, finalText, resJson);
                        });
                    } finally {
                        classifyInFlight.set(false);
                    }
                });
            } catch (Exception ignored) {
                classifyInFlight.set(false);
            }
        });
    }

    /** ผลลัพธ์จาก C classifier — เรียกบน UI thread เท่านั้น */
    private void handleInspectionResult(int idx, String url, String pageText, String resJson) {
        try {
            JSONObject res = new JSONObject(resJson);
            String st = res.optString("status", "UNKNOWN");
            String note = res.optString("note", "");
            boolean hasCk = res.optBoolean("hasCookie", false);

            // หน้า Security Notification (ไอดีถูกล็อกชั่วคราว) — จับใน Java อีกชั้น
            // เผื่อ native classifier อ่านข้อความไม่ครบ แล้วเผลอบันทึกเป็น WORK
            boolean secLock = looksLikeSecurityLock(pageText);
            if (secLock) {
                st = "LOCKED";
                note = "ไอดีถูกล็อก (Security Notification) — กด 'Recover your account' ในหน้าต่าง";
                hasCk = false;
                if (idx >= 0) NativeBridge.updateStatus(idx, "LOCKED", note);
            }

            lastStatus = st;
            lastNote = note;

            // 1. ถ้าได้ Cookie แล้ว → บันทึกแล้วไปไอดีถัดไปทันที
            if (hasCk) {
                browserStatusBadge.setText("สถานะ: " + st + " — " + note);
                browserStatusBadge.setTextColor(Color.parseColor("#44ff77"));
                notifyDashboard(null);
                if (autoCheckMode || autoAdvanceMode || !accountQueue.isEmpty()) {
                    scheduleAdvance(400);
                }
                return;
            }

            // 2. ข้ามแต่ รีโคบเวอร์ลี กับ รหัสไม่ตรง (ไม่รีลองใหม่)
            if (isSkipStatus(st)) {
                String hex = "BADPASS".equals(st) ? "#ff6666" : "#ff8844";
                browserStatusBadge.setText("สถานะ: " + st + " — " + note);
                browserStatusBadge.setTextColor(Color.parseColor(hex));
                notifyDashboard(null);
                if (!noticedStatus.equals(st)) {
                    noticedStatus = st;
                    notifyDashboard("ติด " + st + " — ข้ามไอดีนี้ ไปตัวถัดไป");
                }
                if (!skipScheduled) {
                    skipScheduled = true;
                    mainHandler.postDelayed(this::skipCurrentAccount, 1000);
                }
                return;
            }

            // 3. ขึ้น VERIFY/CAPTCHA → ค้างหน้าต่างไว้รอผู้ใช้กดยืนยันเอง
            if ("VERIFY".equals(st) || "CAPTCHA".equals(st)) {
                browserStatusBadge.setText("สถานะ: " + st
                        + " — กดยืนยันในหน้าต่าง ระบบจะดึง cookie ให้เอง");
                browserStatusBadge.setTextColor(Color.parseColor("#ffaa00"));
                notifyDashboard(null);
                return;
            }

            // 4. เฉพาะ RETRY → รีลองใหม่
            if ("RETRY".equals(st)) {
                browserStatusBadge.setText("สถานะ: " + st + " — " + note);
                browserStatusBadge.setTextColor(Color.parseColor("#ffcc44"));
                notifyDashboard(null);
                if (autoRetryCount < 3) {
                    maybeAutoRetry(st);
                } else if (!skipScheduled) {
                    skipScheduled = true;
                    notifyDashboard("ลองใหม่ครบ 3 ครั้งแล้วยังติด " + st + " — ข้ามไอดีนี้");
                    mainHandler.postDelayed(this::skipCurrentAccount, 1200);
                }
                return;
            }

            // 4.5 สถานะล็อก/แบน/2FA — หยุดรอ ไม่รีลองใหม่
            if ("LOCKED".equals(st) || "BAN".equals(st) || "2FA".equals(st)) {
                browserStatusBadge.setText("สถานะ: " + st + " — " + note);
                browserStatusBadge.setTextColor(Color.parseColor("BAN".equals(st) ? "#ff5555" : "#ff8844"));
                boolean hasNext = autoAdvanceMode || !accountQueue.isEmpty();
                if (hasNext && (secLock || "BAN".equals(st))) {
                    if (!noticedStatus.equals(st)) {
                        noticedStatus = st;
                        notifyDashboard("ติด " + st + " — ตรวจไอดีที่เหลือให้อัตโนมัติ");
                    } else {
                        notifyDashboard(null);
                    }
                    if (!skipScheduled) {
                        skipScheduled = true;
                        skipCurrentAccount();
                    }
                } else {
                    notifyDashboard(null);
                }
                return;
            }

            // 5. อยู่หน้าล็อกอิน หรือสถานะอื่นๆ
            if (autoFillPending && url != null && url.contains("/login") && idx >= 0
                    && robloxWebView != null) {
                autoFillPending = false;
                String js = NativeBridge.buildLoginJs(idx);
                if (js != null && !js.isEmpty()) robloxWebView.evaluateJavascript(js, null);
            }
            browserStatusBadge.setText(autoFillPending
                    ? "กำลังเตรียมเซสชันและกรอกรหัส..."
                    : "กำลังล็อกอิน / ตรวจสอบสถานะ...");
            browserStatusBadge.setTextColor(Color.parseColor("#99ccff"));
        } catch (Exception ignored) {
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_FILE_CHOOSER) {
            if (fileUploadCallback != null) {
                Uri[] results = null;
                if (resultCode == Activity.RESULT_OK && data != null && data.getData() != null) {
                    results = new Uri[]{data.getData()};
                }
                fileUploadCallback.onReceiveValue(results);
                fileUploadCallback = null;
            }
        } else if (requestCode == REQ_SAVE_CSV) {
            if (resultCode == Activity.RESULT_OK && data != null && data.getData() != null) {
                Uri uri = data.getData();
                try (OutputStream out = getContentResolver().openOutputStream(uri)) {
                    if (out != null && pendingCsvExport != null) {
                        out.write(pendingCsvExport.getBytes(StandardCharsets.UTF_8));
                        out.flush();
                        notifyDashboard("บันทึกไฟล์ Sheet (.csv) เรียบร้อยแล้ว!");
                    }
                } catch (Exception e) {
                    notifyDashboard("บันทึกไฟล์ไม่สำเร็จ: " + e.getMessage());
                }
            }
        } else if (requestCode == REQ_BOT_TEMPLATE) {
            handleBotTemplateResult(resultCode, data);
        }
    }

    private Button makeBarButton(String text, String hexColor) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextColor(Color.WHITE);
        b.setTextSize(11.5f);
        b.setBackgroundColor(Color.parseColor(hexColor));
        int hp = dp(8);
        int vp = dp(4);
        b.setPadding(hp, vp, hp, vp);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = dp(5);
        b.setLayoutParams(lp);
        return b;
    }

    private int dp(int v) {
        float d = getResources().getDisplayMetrics().density;
        return (int) (v * d + 0.5f);
    }

    private void copyAssetToFile(String assetName, File outFile) {
        try (InputStream in = getAssets().open(assetName);
             FileOutputStream out = new FileOutputStream(outFile)) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
        } catch (Exception ignored) {
        }
    }

    private void clearBrowserSession(Runnable afterClear) {
        CookieManager cm = CookieManager.getInstance();
        cm.removeAllCookies(value -> runOnUiThread(() -> {
            if (destroyed || robloxWebView == null) return;
            cm.flush();
            /* ลบ storage/cache ทุกครั้งที่สลับไอดีทำให้คิวกระตุกมาก —
             * cookie ถูกล้างแล้วพอสำหรับแยกเซสชัน (web storage ของ roblox เดินผ่าน cookie หลัก)
             * คง clearHistory ไว้ให้ปุ่ม back ไม่ย้อนกลับไปไอดีเก่า */
            robloxWebView.clearHistory();
            if (afterClear != null) afterClear.run();
        }));
    }

    private void startAccountQueue(int[] idxs, boolean cleanSession, boolean autoFill,
                                   boolean isCheckMode, boolean autoAdvance) {
        synchronized (accountQueue) {
            accountQueue.clear();
        }
        int total = NativeBridge.getAccountCount();
        if (idxs != null && idxs.length > 0) {
            for (int i : idxs) {
                if (i >= 0 && i < total) accountQueue.add(i);
            }
            if (idxs.length == 1 && idxs[0] >= 0) {
                for (int next = idxs[0] + 1; next < total; next++) {
                    accountQueue.add(next);
                }
            }
        }
        currentCleanSession = cleanSession;
        currentAutoFill = autoFill;
        autoCheckMode = isCheckMode;
        autoAdvanceMode = autoAdvance;
        cancelScheduledAdvance();

        int first = -1;
        synchronized (accountQueue) {
            if (!accountQueue.isEmpty()) first = accountQueue.remove(0);
        }
        if (first >= 0) {
            openAccountInWebView(first, cleanSession, autoFill);
        } else {
            openAccountInWebView(-1, cleanSession, false);
        }
    }

    private void openAccountInWebView(int idx, boolean cleanSession, boolean autoFill) {
        synchronized (sessionStateLock) {
            activeAccountIdx = idx;
            browserOpen = true;
            openToken++;
        }
        noticedStatus = "";
        lastStatus = "";
        lastNote = "";
        autoRetryCount = 0;
        skipScheduled = false;
        cancelScheduledAdvance();   // ยกเลิก delay เก่าของไอดีก่อนหน้า (กันข้ามไอดี/ค้าง)

        int total = NativeBridge.getAccountCount();
        String user = idx >= 0 ? NativeBridge.getAccountField(idx, "username") : "";
        String cookie = idx >= 0 ? NativeBridge.getAccountField(idx, "cookie") : "";

        String qInfo = !accountQueue.isEmpty() ? (" [เหลือคิวอีก " + accountQueue.size() + "]") : "";
        browserTitle.setText(idx >= 0
                ? ("#" + (idx + 1) + "/" + total + " " + user + qInfo)
                : "Roblox Login (โหมดเปิดเอง)");
        browserStatusBadge.setText("กำลังเตรียมเซสชันและกรอกรหัส...");
        browserStatusBadge.setTextColor(Color.parseColor("#99ccff"));
        browserContainer.setVisibility(View.VISIBLE);

        mainHandler.removeCallbacks(liveInspectorRunnable);
        final int token = openToken;

        Runnable launch = () -> {
            if (destroyed || !browserOpen || token != openToken || robloxWebView == null) return;
            /* ค้าง autoFill ไว้แม้มี cookie เดิม: ถ้า cookie หมดอายุแล้ว /home จะ redirect
             * ไป /login → onPageFinished/inspector จะฉีดรหัสให้แทน (ไม่ติดหน้าเตรียมเซสชัน) */
            autoFillPending = autoFill && (idx >= 0);
            resetBotTextCache();
            if (!autoCheckMode && cookie != null && cookie.length() > 100) {
                CookieManager cm = CookieManager.getInstance();
                cm.setCookie("https://www.roblox.com",
                        ".ROBLOSECURITY=" + cookie + "; Domain=.roblox.com; Path=/; Secure; HttpOnly");
                cm.flush();
                robloxWebView.loadUrl("https://www.roblox.com/home");
            } else {
                robloxWebView.loadUrl("https://www.roblox.com/login");
            }
            scheduleInspector(1500);
            /* เปิดเซสชันเสร็จ → ให้บอทเริ่มเองเร็วขึ้น (รอโหลดหน้า 0.5 วิ) */
            mainHandler.postDelayed(() -> {
                if (!destroyed && browserOpen && token == openToken) {
                    try {
                        startBotFromSession();
                    } catch (Throwable t) {
                        reportUiError("startBotFromSession", t);
                    }
                }
            }, 500);
        };

        if (cleanSession) {
            clearBrowserSession(launch);
        } else {
            launch.run();
        }
    }

    /* สถานะที่ห้ามทับด้วย WORK ตอนดึง cookie */
    private static boolean isBlockingStatus(String st) {
        return "LOCKED".equals(st) || "BAN".equals(st) || "VERIFY".equals(st)
                || "RECOVERY".equals(st) || "CAPTCHA".equals(st) || "2FA".equals(st);
    }

    /* สถานะที่ยังต้องรอจริง ๆ แม้กดดึง cookie แล้ว
     * VERIFY/CAPTCHA เป็นแค่ข้อความค้างใน DOM หลังกดยืนยันเสร็จ → เคลียร์ได้
     * แต่ LOCKED/BAN/RECOVERY/2FA ต้องคงไว้ (ยังใช้งานไม่ได้จริง) */
    private static boolean isHardBlock(String st) {
        return "LOCKED".equals(st) || "BAN".equals(st)
                || "RECOVERY".equals(st) || "2FA".equals(st);
    }

    private int grabCookieInternal() {
        return grabCookieInternal(false);
    }

    /** explicit=true มาจากปุ่ม "ดึง Cookie" โดยตรง — ถ้าได้ cookie จริงให้ขึ้น WORK ทันที
     *  (เดิมรักษา VERIFY ไว้ตลอด ทั้งที่ผู้ใช้กดยืนยันในหน้าต่างเสร็จแล้ว ) */
    private int grabCookieInternal(boolean explicit) {
        CookieManager cm = CookieManager.getInstance();
        cm.flush();
        String raw1 = cm.getCookie("https://www.roblox.com");
        String raw2 = cm.getCookie("https://roblox.com");
        String combined = (raw1 != null ? raw1 : "") + "; " + (raw2 != null ? raw2 : "");
        String user = activeAccountIdx >= 0
                ? NativeBridge.getAccountField(activeAccountIdx, "username") : "";
        // อ่านสถานะเดิมก่อนบันทึก (ตัวบันทึก cookie จะเขียนทับเป็น WORK ทันที)
        String dbSt = activeAccountIdx >= 0
                ? NativeBridge.getAccountField(activeAccountIdx, "status") : "";
        int savedIdx = NativeBridge.storeCookieFromHeader(
                activeAccountIdx, user, combined, "ดึงจากหน้าต่างในแอป");
        if (savedIdx >= 0) {
            String st = lastStatus != null ? lastStatus : "";
            String note = "ดึงจากหน้าต่างในแอป";
            if (isHardBlock(st) || isHardBlock(dbSt)) {
                // ไอดีล็อก/แบน/ติด 2FA จริง — ห้ามทับด้วย WORK เด็ดขาด
                st = isHardBlock(st) ? st : dbSt;
                note = "คงสถานะเดิม " + st + " — ยังไม่ยืนยันว่าใช้งานได้";
            } else if ("WORK".equals(dbSt) && isBlockingStatus(st)) {
                // DB เพิ่งเซฟเป็น WORK (จากปุ่มดึง) — ข้อความ VERIFY ค้างใน DOM ห้าม downgrade กลับ
                st = "WORK";
                note = "ดึงและบันทึก Cookie สำเร็จแล้ว";
            } else if (explicit && isBlockingStatus(st)) {
                // กดดึงเอง + ได้ cookie จริง = ยืนยันตัวตนสำเร็จแล้ว
                st = "WORK";
                note = "ยืนยันตัวตนเสร็จ — ดึงและบันทึก Cookie สำเร็จแล้ว";
            } else if (isBlockingStatus(st)) {
                if (lastNote != null && lastNote.length() > 0) note = lastNote;
            } else if (isBlockingStatus(dbSt)) {
                if (explicit) {
                    st = "WORK";
                    note = "ยืนยันตัวตนเสร็จ — ดึงและบันทึก Cookie สำเร็จแล้ว";
                } else {
                    st = dbSt;
                    note = "คงสถานะเดิม " + dbSt + " — ยังไม่ยืนยันว่าใช้งานได้";
                }
            } else {
                st = "WORK";
                note = "ดึงและบันทึก Cookie สำเร็จแล้ว";
            }
            NativeBridge.updateStatus(savedIdx, st, note);
            lastGrabStatus = st;
            lastNote = note;
        }
        return savedIdx >= 0 ? 1 : 0;
    }

    /*
     * ปุ่ม "ดึง Cookie": สแกนหน้าล่าสุด 1 ครั้งก่อน (กันจับสถานะไม่ทัน)
     * แล้วบันทึก cookie + พาไปไอดีถัดไปในคิวให้อัตโนมัติ
     */
    private void grabAndGoNext() {
        if (!browserOpen) {
            notifyDashboard("ยังไม่มีหน้าต่างที่เปิดอยู่ — เปิดไอดีก่อน");
            return;
        }
        final int idx = activeAccountIdx;
        final int token = openToken;
        browserStatusBadge.setText("กำลังสแกนหน้าเว็บก่อนดึง cookie...");
        browserStatusBadge.setTextColor(Color.parseColor("#99ccff"));
        inspectCurrentRobloxPage();
        mainHandler.postDelayed(() -> {
            if (!browserOpen || activeAccountIdx != idx || token != openToken) return;
            int got = grabCookieInternal(true);   // กดเอง = เชื่อ cookie ที่ได้ → เคลียร์ VERIFY/CAPTCHA
            boolean ok = got > 0 && "WORK".equals(lastGrabStatus);
            browserStatusBadge.setText(got > 0
                    ? ("สถานะ: " + lastGrabStatus + (ok ? " — บันทึก Cookie แล้ว" : " — " + lastNote))
                    : "ยังไม่มี cookie ในหน้าต่างนี้ — ดำเนินคิวต่อ");
            browserStatusBadge.setTextColor(Color.parseColor(got > 0 && !ok ? "#ff8844" : "#44ff77"));

            /* สำคัญ: ต่อให้หา cookie ไม่เจอ ก็ยังไปตัวถัดไปได้ (ถ้ามีคิว) —
             * เดิม return ทิ้งตรงนี้เลยทำให้คิวค้างอยู่ไอดีเดียว */
            boolean hasNext = !accountQueue.isEmpty() || autoAdvanceMode || autoCheckMode;
            if (hasNext) {
                notifyDashboard(got > 0
                        ? (ok ? "ดึง cookie สำเร็จ — ไปไอดีถัดไป"
                              : "บันทึก cookie แล้ว (สถานะ " + lastGrabStatus + ") — ไปไอดีถัดไป")
                        : "ยังไม่มี cookie — ข้ามไปไอดีถัดไปในคิว");
                scheduleAdvance(250);   // เร็วขึ้นจาก 1000ms + 500ms scan → ~250ms
            } else {
                notifyDashboard(got > 0
                        ? (ok ? "ดึง cookie สำเร็จ (ไอดีเดียว — กด 'ปิด / ถัดไป' เพื่อจบ)"
                              : "บันทึก cookie แล้ว (สถานะ " + lastGrabStatus + ")")
                        : "ยังไม่มี cookie — เช็คสถานะบนแถบด้านบน");
            }
        }, 180);   // สแกนเร็วขึ้นจาก 500ms → 180ms
    }

    /* หน่วงเวลาแล้วไปไอดีถัดไป (กันสั่งซ้ำ/ข้ามไอดี)
     * ฉลาดขึ้น: ทุกครั้งที่ schedule ใหม่ จะยกเลิก delay เก่าก่อน → ไม่มีกรณี
     * delay เก่าค้างแล้วปุ่มดึงใหม่ถูกเมิน (สาเหตุหลักของ "ดึงแล้วไม่ไปต่อ") */
    private void scheduleAdvance(int delayMs) {
        if (!browserOpen) return;
        final int token = openToken;
        if (advanceRunnable != null) mainHandler.removeCallbacks(advanceRunnable);
        advanceRunnable = () -> {
            advanceRunnable = null;
            if (token == openToken && browserOpen) closeAndOpenNextAccount();
        };
        mainHandler.postDelayed(advanceRunnable, delayMs);
    }

    /** ยกเลิกการเดินคิวที่หน่วงไว้ (ใช้ตอนเปิดไอดีใหม่/หยุดคิว/ลองใหม่) */
    private void cancelScheduledAdvance() {
        if (advanceRunnable != null) {
            mainHandler.removeCallbacks(advanceRunnable);
            advanceRunnable = null;
        }
    }

    /* ไปไอดีถัดไปในคิว โดยไม่ดึง cookie ซ้ำ */
    private void advanceToNext() {
        if (!browserOpen) return;
        int nextIdx = -1;
        synchronized (accountQueue) {
            if (!accountQueue.isEmpty()) nextIdx = accountQueue.remove(0);
        }
        if (nextIdx >= 0) {
            /* ไอดีต่อไปในคิวต้องพยายามกรอกรหัสเสมอ (แม้เปิดด้วยโหมดเปิดเองมาก่อน)
             * ไม่งั้นจะติดหน้า "กำลังเตรียมเซสชัน..." โดยไม่ไปรหัสต่อไป */
            openAccountInWebView(nextIdx, currentCleanSession, true);
        } else if (botRunningInWebView()) {
            /* บอท WebView ต้องใช้แผงนี้จับภาพ — ห้ามปิดแผงตอนคิวหมด ไม่งั้นบอทจะดึงภาพไม่ได้ */
            autoCheckMode = false;
            autoAdvanceMode = false;
            cancelScheduledAdvance();
            notifyDashboard("ครบทุกไอดีในคิวแล้ว — คงหน้าเว็บไว้ให้บอททำงานต่อ");
        } else {
            stopQueueAndCloseBrowser();
            notifyDashboard("ครบทุกไอดีในคิวแล้ว!");
        }
    }

    /* ข้อความหน้า "Security Notification" — จับซ้ำอีกชั้นในฝั่ง Java */
    private static final String[] SECURITY_LOCK_MARKERS = {
            "securitynotification",
            "detectedsuspiciousactivity",
            "temporarilylocked",
            "temporarilylock",
            "credentialsmayhavebeencompromised",
            "recoveryouraccounttoregainaccess",
            "accounthasbeenlocked",
            "accountislocked",
            "accountlocked",
            "บัญชีถูกล็อก",
            "ถูกล็อกชั่วคราว",
            "ล็อกบัญชีชั่วคราว",
            "กิจกรรมที่น่าสงสัย",
            "การแจ้งเตือนด้านความปลอดภัย",
            "การแจ้งเตือนความปลอดภัย"
    };

    private static boolean looksLikeSecurityLock(String text) {
        if (text == null || text.isEmpty()) return false;
        StringBuilder sb = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = Character.toLowerCase(text.charAt(i));
            if (Character.isWhitespace(c) || c == '\u00a0' || c == '\u200b'
                    || c == '\u200c' || c == '\u200d' || c == '\ufeff') {
                continue;
            }
            sb.append(c);
        }
        String flat = sb.toString();
        if (flat.isEmpty()) return false;
        boolean hasLocked = flat.contains("locked") || flat.contains("ล็อก");
        for (String marker : SECURITY_LOCK_MARKERS) {
            if (!flat.contains(marker)) continue;
            if ("securitynotification".equals(marker)) {
                if (hasLocked || flat.contains("suspicious") || flat.contains("น่าสงสัย")
                        || flat.contains("recover") || flat.contains("regainaccess")) {
                    return true;
                }
                continue;
            }
            return true;
        }
        return false;
    }

    /* ---------- เช็ค cookie ว่าตรงกับชื่อในชีตไหม ---------- */
    private void startCookieCheck(int[] idxs) {
        if (destroyed) return;
        final int total = NativeBridge.getAccountCount();
        final List<Integer> list = new ArrayList<>();
        if (idxs != null && idxs.length > 0) {
            for (int i : idxs) {
                if (i >= 0 && i < total) list.add(i);
            }
        } else {
            for (int i = 0; i < total; i++) list.add(i);
        }
        if (list.isEmpty()) {
            notifyDashboard("ไม่มีไอดีให้เช็ค");
            return;
        }
        notifyDashboard("กำลังเช็ค cookie " + list.size() + " ไอดี...");

        final ExecutorService pool;
        synchronized (cookieExecLock) {
            if (destroyed) return;
            ExecutorService old = cookieCheckExecutor;
            if (old != null && !old.isShutdown()) old.shutdownNow();
            pool = Executors.newFixedThreadPool(5);
            cookieCheckExecutor = pool;
        }
        final AtomicInteger left = new AtomicInteger(list.size());
        for (final int idx : list) {
            try {
                pool.submit(() -> {
                    try {
                        checkOneCookie(idx);
                    } catch (Throwable ignored) {
                    } finally {
                        if (left.decrementAndGet() == 0) {
                            pool.shutdown();
                            runOnUiThread(() -> {
                                /* ถ้ามีเช็คชุดใหม่แทนที่ไปแล้ว อย่าขึ้นข้อความของชุดเก่า */
                                if (!destroyed && cookieCheckExecutor == pool) {
                                    notifyDashboard("เช็ค cookie เสร็จแล้ว " + list.size() + " ไอดี");
                                }
                            });
                        }
                    }
                });
            } catch (java.util.concurrent.RejectedExecutionException ignored) {
                break;   /* onDestroy()/ชุดใหม่ปิด pool ไปแล้ว */
            }
        }
    }

    private void checkOneCookie(int idx) {
        String user = NativeBridge.getAccountField(idx, "username");
        String cookie = NativeBridge.getAccountField(idx, "cookie");
        if (cookie == null || cookie.length() < 100) {
            NativeBridge.updateStatus(idx, "NOCOOKIE",
                    "ยังไม่มี cookie — เปิดไอดีแล้วล็อกอิน/ดึง cookie ก่อน");
            return;
        }
        String name = null;
        int code = 0;
        HttpURLConnection conn = null;
        try {
            URL url = new URL("https://users.roblox.com/v1/users/authenticated");
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestProperty("Cookie", ".ROBLOSECURITY=" + cookie);
            conn.setRequestProperty("User-Agent",
                    "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 "
                            + "(KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36");
            conn.setConnectTimeout(12000);
            conn.setReadTimeout(15000);
            code = conn.getResponseCode();
            if (code == 200) {
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                try (InputStream in = conn.getInputStream()) {
                    byte[] buf = new byte[4096];
                    int n;
                    while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
                }
                JSONObject jo = new JSONObject(bo.toString("UTF-8"));
                name = jo.optString("name", "");
            }
        } catch (Throwable e) {
            code = -1;
        } finally {
            if (conn != null) {
                try {
                    conn.disconnect();
                } catch (Throwable ignored) {
                }
            }
        }
        String status;
        String note;
        if (name != null && name.length() > 0) {
            if (user == null || user.length() == 0) {
                NativeBridge.setUsername(idx, name);
                user = name;
            }
            if (user != null && user.length() > 0 && !name.equalsIgnoreCase(user)) {
                status = "MISMATCH";
                note = "cookie เป็นของบัญชี '" + name + "' ไม่ตรงกับชื่อในชีต '" + user + "'";
            } else {
                status = "WORK";
                note = "cookie ตรงกับชื่อผู้ใช้ '" + name + "' — ใช้ได้";
            }
        } else if (code == 401 || code == 403) {
            status = "BADPASS";
            note = "cookie หมดอายุ/ใช้ไม่ได้";
        } else {
            status = "ERROR";
            note = "ติดต่อ Roblox ไม่ได้ (code " + code + ")";
        }
        NativeBridge.updateStatus(idx, status, note);
    }

    /* ปุ่ม "ลองใหม่": เริ่มไอดีปัจจุบันใหม่ */
    private void retryCurrentAccount() {
        if (!browserOpen) {
            notifyDashboard("ยังไม่มีหน้าต่างที่เปิดอยู่ — กดเช็ก/ดึง cookie ก่อน");
            return;
        }
        int idx = activeAccountIdx;
        if (idx >= 0) {
            notifyDashboard("ลองใหม่ไอดี #" + (idx + 1) + "...");
            openAccountInWebView(idx, true, currentAutoFill);
        } else {
            notifyDashboard("ลองใหม่ (โหมดเปิดเอง)...");
            clearBrowserSession(() -> {
                if (robloxWebView != null && !destroyed) {
                    robloxWebView.loadUrl("https://www.roblox.com/login");
                }
                scheduleInspector(1500);
            });
        }
    }

    /* ข้ามเฉพาะ รีโคบเวอร์ลี กับ รหัสไม่ตรง เท่านั้น */
    private static boolean isSkipStatus(String st) {
        return "RECOVERY".equals(st) || "BADPASS".equals(st);
    }

    private void skipCurrentAccount() {
        if (!browserOpen) return;
        int idx = activeAccountIdx;
        String st = lastStatus == null ? "" : lastStatus;
        if (idx >= 0) {
            notifyDashboard("ข้ามไอดี #" + (idx + 1)
                    + (st.isEmpty() ? " (ยังไม่ผ่าน)" : " (ติด " + st + ")")
                    + " — ไปตัวถัดไป");
        }
        closeAndOpenNextAccount();
    }

    private void maybeAutoRetry(String reason) {
        if (!browserOpen || !currentAutoFill || activeAccountIdx < 0) return;
        if (autoRetryCount >= 3) return;
        retryLoginNow(reason);
    }

    /* รีเซ็ตหน้าเว็บและลองใหม่อัตโนมัติ (สูงสุด 3 ครั้ง) */
    private void retryLoginNow(String reason) {
        if (activeAccountIdx < 0) return;
        autoRetryCount++;
        final int token = openToken;
        lastStatus = "";
        noticedStatus = "";
        mainHandler.removeCallbacks(liveInspectorRunnable);
        String label = "RETRY".equals(reason) ? "เกิดข้อผิดพลาด" : reason;
        browserStatusBadge.setText("↻ รีทิ้งลองใหม่ (" + label + ") ครั้งที่ " + autoRetryCount + "/3");
        browserStatusBadge.setTextColor(Color.parseColor("#ffcc44"));
        notifyDashboard("↻ รีทิ้งลองใหม่ (" + label + ") ครั้งที่ " + autoRetryCount + "/3");
        clearBrowserSession(() -> {
            if (destroyed || !browserOpen || token != openToken || activeAccountIdx < 0
                    || robloxWebView == null) return;
            robloxWebView.loadUrl("about:blank");
            mainHandler.postDelayed(() -> {
                if (destroyed || !browserOpen || token != openToken || activeAccountIdx < 0
                        || robloxWebView == null) return;
                autoFillPending = true;
                robloxWebView.loadUrl("https://www.roblox.com/login");
                scheduleInspector(1200);
            }, 180);
        });
    }

    /* กด "ปิด / ถัดไป ⏭": เซฟ cookie ก่อนแล้วเปิดไอดีถัดไปในคิว */
    private void closeAndOpenNextAccount() {
        if (!browserOpen) return;
        grabCookieInternal();
        notifyDashboard(null);
        advanceToNext();
    }

    /* หยุดการทำงานทั้งหมดและกลับหน้าหลัก (หยุดกลางทาง) */
    private void stopQueueAndCloseBrowser() {
        /* แผงนี้คือแหล่งภาพของบอท WebView — ปิดแผงแล้วบอทจะดึงภาพไม่ได้ตลอด
         * จึงหยุดบอทให้ก่อน แทนที่จะปล่อยให้ฟ้อง error รัว ๆ */
        if (botRunningInWebView()) {
            autoHoldBot.stop();
            notifyBot("⏹ ปิดแผง browser — หยุดบอทให้อัตโนมัติ", "#7f8c8d", true);
        }
        if (autoHoldBot != null) autoHoldBot.stopWatchdog();
        grabCookieInternal();
        synchronized (accountQueue) {
            accountQueue.clear();
        }
        synchronized (sessionStateLock) {
            browserOpen = false;
            openToken++;
        }
        autoFillPending = false;
        autoCheckMode = false;
        autoAdvanceMode = false;
        cancelScheduledAdvance();
        mainHandler.removeCallbacks(liveInspectorRunnable);
        robloxWebView.loadUrl("about:blank");
        browserContainer.setVisibility(View.GONE);
        notifyDashboard(null);
    }

    /** ใช้ JSONObject.quote แทนการ escape เอง — กัน \n, \u2028, quote และอักขระควบคุมแตก JS */
    private static String jsLiteral(String s) {
        return JSONObject.quote(s == null ? "" : s)
                .replace("\u2028", "\\u2028")
                .replace("\u2029", "\\u2029");
    }

    private void notifyDashboard(String msg) {
        runOnUiThread(() -> {
            if (destroyed || dashWebView == null) return;
            String js = "if(window.onNativeCookieUpdate) window.onNativeCookieUpdate("
                    + jsLiteral(msg) + ");";
            dashWebView.evaluateJavascript(js, null);
        });
    }

    // ------------------------------------------------------------------
    // Auto-Hold Bot: โหมด WebView / เชื่อมต่อ ADB อัตโนมัติ / นำเข้าต้นแบบ
    // ------------------------------------------------------------------

    /** จับภาพ robloxWebView ที่กำลังมองเห็น → RGBA (เรียกจาก worker thread)
     *  ลำดับ: PixelCopy (ได้ surface จริงรวม WebGL) → WebView.draw() (สำรอง)
     *  ถ้าทั้งคู่ไม่ได้ จะเก็บเหตุผลไว้ใน lastWebCaptureError ให้ log บอกได้ว่าติดอะไร */
    private AutoHoldBot.Frame captureWebViewFrame() {
        if (robloxWebView == null || browserContainer == null) {
            lastWebCaptureError = "ยังไม่มี WebView";
            return null;
        }
        if (browserContainer.getVisibility() != View.VISIBLE) {
            lastWebCaptureError = "แผง browser ปิดอยู่";
            return null;
        }
        final int w = robloxWebView.getWidth(), h = robloxWebView.getHeight();
        if (w <= 4 || h <= 4) {
            lastWebCaptureError = "WebView ขนาด " + w + "x" + h;
            return null;
        }
        if ((long) w * h > 8_000_000L) {
            lastWebCaptureError = "WebView ใหญ่เกิน " + w + "x" + h;
            return null;
        }

        AutoHoldBot.Frame f = null;
        boolean skipPixelCopy = System.currentTimeMillis() < pixelCopySkipUntil;
        if (!skipPixelCopy) {
            f = capturePixelCopy(w, h);
            if (f != null) {
                pixelCopySkipUntil = 0L;
                lastWebCaptureError = "";
                return f;
            }
            String pcErr = lastWebCaptureError;
            /* ล้มครั้งเดียวก็ข้าม PixelCopy 30 วิเลย — อย่าให้ทุกรอบเสียเวลา 0.8 วิซ้ำ ๆ */
            pixelCopySkipUntil = System.currentTimeMillis() + 30000L;
            if (autoHoldBot != null) {
                autoHoldBot.note("⚠️ PixelCopy ใช้ไม่ได้ (" + pcErr + ") — ใช้ draw() แทน 30 วิ", "#e67e22");
            }
            f = captureWebViewDraw(w, h);
            if (f != null) {
                lastWebCaptureError = "";
                return f;
            }
            lastWebCaptureError = "PixelCopy " + (pcErr.isEmpty() ? "ล้มเหลว" : pcErr)
                    + " / draw " + (lastWebCaptureError.isEmpty() ? "ล้มเหลว" : lastWebCaptureError);
            return null;
        }

        f = captureWebViewDraw(w, h);
        if (f != null) {
            lastWebCaptureError = "";
            return f;
        }
        return null;
    }

    /** แคปจาก surface ของหน้าต่างจริง (ภาพตรงกับที่เห็น รวม canvas/WebGL) */
    private AutoHoldBot.Frame capturePixelCopy(final int w, final int h) {
        if (Build.VERSION.SDK_INT < 26) {
            lastWebCaptureError = "Android ต่ำกว่า 8";
            return null;
        }
        final Bitmap[] bmp = new Bitmap[1];
        final int[] err = new int[1];
        final boolean[] ok = new boolean[1];
        final boolean[] abandoned = new boolean[1];
        final CountDownLatch latch = new CountDownLatch(1);
        runOnUiThread(() -> {
            try {
                if (getWindow() == null || !robloxWebView.isAttachedToWindow()) {
                    err[0] = -1;
                } else {
                    bmp[0] = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                    int[] loc = new int[2];
                    robloxWebView.getLocationInWindow(loc);
                    final Rect rect = new Rect(loc[0], loc[1], loc[0] + w, loc[1] + h);
                    final Bitmap shot = bmp[0];
                    PixelCopy.request(getWindow(), rect, shot, result -> {
                        try {
                            if (result == PixelCopy.SUCCESS) {
                                ok[0] = true;
                            } else {
                                err[0] = result;
                            }
                        } catch (Exception ignored) {
                        } finally {
                            if (abandoned[0]) shot.recycle();
                            latch.countDown();
                        }
                    }, new Handler(Looper.getMainLooper()));
                    return;   // รอ callback เป็นคนนับ latch
                }
            } catch (Exception e) {
                err[0] = -2;
                lastWebCaptureError = "ข้อยกเว้น " + e.getClass().getSimpleName();
            }
            latch.countDown();
        });

        try {
            if (!latch.await(250, TimeUnit.MILLISECONDS)) {
                abandoned[0] = true;   // callback จะ recycle เองถ้ามาถึงทีหลัง
                lastWebCaptureError = "หมดเวลา";
                return null;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }

        Bitmap shot = bmp[0];
        if (!ok[0] || shot == null) {
            if (err[0] == -1) lastWebCaptureError = "WebView ยังไม่ถูกวาดบนจอ";
            else if (err[0] == -2) { /* เก็บข้อความไว้แล้ว */ }
            else lastWebCaptureError = "error " + err[0];
            if (shot != null) shot.recycle();
            return null;
        }
        try {
            return new AutoHoldBot.Frame(w, h, AutoHoldBot.bitmapToRgba(shot));
        } catch (Exception e) {
            lastWebCaptureError = "แปลงภาพไม่ได้";
            return null;
        } finally {
            shot.recycle();
        }
    }

    /** สำรอง: วาด WebView ลง bitmap ตรง ๆ (ไม่ต้องพึ่ง surface/สิทธิ์แคปจอ) */
    private AutoHoldBot.Frame captureWebViewDraw(final int w, final int h) {
        final AutoHoldBot.Frame[] out = new AutoHoldBot.Frame[1];
        final CountDownLatch latch = new CountDownLatch(1);
        runOnUiThread(() -> {
            Bitmap bm = null;
            try {
                bm = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                robloxWebView.draw(new Canvas(bm));
                out[0] = new AutoHoldBot.Frame(w, h, AutoHoldBot.bitmapToRgba(bm));
            } catch (Exception e) {
                lastWebCaptureError = "ข้อยกเว้น " + e.getClass().getSimpleName();
            } finally {
                if (bm != null) bm.recycle();
                latch.countDown();
            }
        });
        try {
            if (!latch.await(400, TimeUnit.MILLISECONDS)) {
                lastWebCaptureError = "หมดเวลา";
                return null;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
        return out[0];
    }

    /** ส่งทัชจริงเข้า WebView (trusted event — ใช้กับ canvas/WebGL ได้) */
    private void postWebTouch(final int action, final int x, final int y, final long downTime) {
        runOnUiThread(() -> {
            try {
                if (robloxWebView == null) return;
                robloxWebView.requestFocus();
                long now = SystemClock.uptimeMillis();
                long dt = downTime > 0 ? downTime : now;
                MotionEvent ev = MotionEvent.obtain(dt, now, action, x, y, 1.0f, 1.0f, 0,
                        1.0f, 1.0f, 0, 0);
                /* obtain(...) 12 พารามิเตอร์ ตัวสุดท้ายคือ edgeFlags ไม่ใช่ source
                 * ต้องตั้ง source เอง ไม่งั้น WebView เห็นเป็น SOURCE_UNKNOWN */
                ev.setSource(android.view.InputDevice.SOURCE_TOUCHSCREEN);
                try {
                    robloxWebView.dispatchTouchEvent(ev);
                } finally {
                    ev.recycle();
                }
            } catch (Exception ignored) {
            }
        });
    }

    private interface ConfigConsumer {
        void accept(JSONObject cfg);
    }

    /** ใช้ค่าล่าสุดจากหน้า dashboard แทน config เก่าใน storage (กันข้อความ/พิกัดไม่ตรงกัน) */
    private void withUiBotConfig(ConfigConsumer consumer) {
        try {
            dashWebView.evaluateJavascript(
                    "(function(){try{return (typeof botCfg==='function')?botCfg():{};}catch(e){return {};}})()",
                    value -> {
                        JSONObject cfg = null;
                        try {
                            cfg = new JSONObject(value);
                        } catch (Exception ignored) {
                        }
                        if (cfg == null || cfg.length() == 0) cfg = botStorage.loadConfig();
                        try {
                            consumer.accept(cfg);
                        } catch (Throwable t) {
                            reportUiError("botConfig", t);
                        }
                    });
        } catch (Exception e) {
            try {
                consumer.accept(botStorage.loadConfig());
            } catch (Throwable t) {
                reportUiError("botConfigFallback", t);
            }
        }
    }

    /** แตะบรรทัดบอทบนแถบ browser เพื่อเปิด/หยุดบอท (ใช้ค่าล่าสุดจากหน้า dashboard) */
    private void toggleBotFromBar() {
        if (autoHoldBot == null) return;
        if (autoHoldBot.isRunning()) {
            autoHoldBot.stop();
            withUiBotConfig(cfg -> autoHoldBot.startWatchdog(cfg));
            return;
        }
        withUiBotConfig(cfg -> {
            try {
                cfg.put("controlMode", "webview");
            } catch (Exception ignored) {
            }
            autoHoldBot.setControlMode("webview");
            new Thread(() -> autoHoldBot.start(cfg), "bot-start").start();
        });
    }

    /** เปิดเซสชันใหม่แล้วให้บอทเริ่มเอง (ใช้ค่าล่าสุดจากหน้า dashboard) */
    private void startBotFromSession() {
        if (autoHoldBot == null || autoHoldBot.isRunning()) return;
        if (autoCheckMode) return;   // โหมดเช็กสถานะ/ดึง cookie ไม่ใช่เซสชันเกม
        withUiBotConfig(cfg -> {
            autoHoldBot.startWatchdog(cfg);
            if (!cfg.optBoolean("autoStartOnSession", true)) return;
            try {
                cfg.put("controlMode", "webview");
            } catch (Exception ignored) {
            }
            autoHoldBot.setControlMode("webview");
            autoHoldBot.note("🚀 เปิดเซสชันใหม่ — เริ่มบอทอัตโนมัติ", "#27ae60");
            new Thread(() -> autoHoldBot.start(cfg), "bot-autostart").start();
        });
    }

    private boolean botRunningInWebView() {
        return autoHoldBot != null && autoHoldBot.isRunning()
                && "webview".equals(autoHoldBot.controlMode());
    }

    /** บันทึกพิกัดที่ผู้ใช้แตะบนหน้าเกม แล้วเปิดโหมด "กดตามพิกัด" ทันที */
    private void addTapPointFromBar(int x, int y) {
        withUiBotConfig(cfg -> {
            try {
                JSONArray arr = cfg.optJSONArray("tapPoints");
                if (arr == null) arr = new JSONArray();
                JSONArray p = new JSONArray();
                p.put(x);
                p.put(y);
                arr.put(p);
                cfg.put("tapPoints", arr);
                cfg.put("tapMode", "coords");
                botStorage.saveConfig(cfg);
                autoHoldBot.reloadPoints(cfg);
                autoHoldBot.note("📍 บันทึกพิกัดกด (" + x + ", " + y + ") — รวม " + arr.length() + " จุด", "#27ae60");
                syncBotPointsToDashboard();
            } catch (Exception e) {
                if (autoHoldBot != null) {
                    autoHoldBot.note("❌ บันทึกพิกัดไม่ได้: " + e.getMessage(), "#c0392b");
                }
            }
        });
    }

    private void clearTapPointsFromBar() {
        withUiBotConfig(cfg -> {
            try {
                cfg.put("tapPoints", new JSONArray());
                cfg.put("tapMode", "coords");
                botStorage.saveConfig(cfg);
                autoHoldBot.reloadPoints(cfg);
                autoHoldBot.note("🗑 ล้างพิกัดกดแล้ว — ต้องจับพิกัดใหม่ก่อนบอทจะกด", "#e67e22");
                syncBotPointsToDashboard();
            } catch (Exception e) {
                if (autoHoldBot != null) {
                    autoHoldBot.note("❌ ล้างพิกัดไม่ได้: " + e.getMessage(), "#c0392b");
                }
            }
        });
    }

    /** ปุ่ม 📋 คัดลอกบนแถบ browser — ดึงข้อความจาก WebView แล้วใส่คลิปบอร์ด */
    private void copyExtractedTextFromBar() {
        if (robloxWebView == null || browserContainer == null
                || browserContainer.getVisibility() != View.VISIBLE) {
            Toast.makeText(this, "เปิดแผง browser/game ก่อนครับ", Toast.LENGTH_SHORT).show();
            return;
        }
        new Thread(() -> {
            String t = readWebViewText();
            final String text = t == null ? "" : t.trim();
            runOnUiThread(() -> {
                try {
                    ClipboardManager cb = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cb == null) {
                        Toast.makeText(this, "ใช้คลิปบอร์ดไม่ได้", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    cb.setPrimaryClip(ClipData.newPlainText("rooo-webview-text", text));
                    String msg = text.isEmpty()
                            ? "ยังอ่านข้อความไม่ได้ — ดู diag ใน log บอท"
                            : "คัดลอกข้อความ " + text.length() + " ตัวอักษรแล้ว";
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
                    if (autoHoldBot != null) {
                        autoHoldBot.note("📋 " + msg + " | " + lastTextDiag, "#8ecbff");
                    }
                } catch (Exception e) {
                    Toast.makeText(this, "คัดลอกไม่ได้: " + e.getMessage(), Toast.LENGTH_SHORT).show();
                }
            });
        }, "bot-copy-text").start();
    }

    /** เก็บ stack trace ตอนแอป crash ไว้ในไฟล์ แล้วปล่อยให้ handler เดิมปิดแอปตามปกติ */
    private void installCrashLogger() {
        try {
            final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
            Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
                try {
                    StringWriter sw = new StringWriter();
                    PrintWriter pw = new PrintWriter(sw);
                    e.printStackTrace(pw);
                    pw.flush();
                    writeCrashText("💥 Crash " + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                            .format(new Date()) + "\n" + sw);
                } catch (Exception ignored) {
                }
                if (prev != null) prev.uncaughtException(t, e);
                else android.os.Process.killProcess(android.os.Process.myPid());
            });
        } catch (Exception ignored) {
        }
    }

    /** ดัก error บน UI thread (เช่นตอนเปิดไอดี) — โชว์ใน log แทนการปิดแอป */
    private void reportUiError(String where, Throwable t) {
        try {
            StringWriter sw = new StringWriter();
            PrintWriter pw = new PrintWriter(sw);
            t.printStackTrace(pw);
            pw.flush();
            writeCrashText("⚠️ Error [" + where + "] " + sw);
        } catch (Exception ignored) {
        }
        String msg = "⚠️ ข้อผิดพลาด [" + where + "]: " + t;
        if (autoHoldBot != null) autoHoldBot.note(msg + " — กด 📜 Log", "#c0392b");
    }

    /** รันงานบน UI thread แล้วดัก error ไม่ให้แอปปิด */
    private void runQueue(String where, Runnable r) {
        runOnUiThread(() -> {
            try {
                r.run();
            } catch (Throwable t) {
                reportUiError(where, t);
            }
        });
    }

    private void writeCrashText(String text) {
        try (OutputStream os = new FileOutputStream(new File(getFilesDir(), CRASH_FILE), false)) {
            os.write(text.getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
        }
    }

    private String readCrashText() {
        try {
            File f = new File(getFilesDir(), CRASH_FILE);
            if (!f.exists()) return "";
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            try (InputStream in = new FileInputStream(f)) {
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            }
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }

    /** กด 📜 Log / กดค้างแถวบอท — คัดลอก log ทั้งหมดใส่คลิปบอร์ด (ใช้ส่งดีบักได้เลย) */
    private void copyBotLogFromBar() {
        new Thread(() -> {
            String log = "";
            try {
                if (autoHoldBot != null) log = autoHoldBot.logTail();
            } catch (Exception ignored) {
            }
            String crash = readCrashText();
            final String text = (log == null ? "" : log)
                    + (crash.isEmpty() ? "" : "\n\n===== CRASH / ERROR =====\n" + crash);
            runOnUiThread(() -> {
                try {
                    ClipboardManager cb = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cb == null) {
                        Toast.makeText(this, "ใช้คลิปบอร์ดไม่ได้", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    cb.setPrimaryClip(ClipData.newPlainText("rooo-bot-log", text));
                    Toast.makeText(this, text.isEmpty() ? "ยังไม่มี log"
                            : "คัดลอก log " + text.length() + " ตัวอักษรแล้ว", Toast.LENGTH_SHORT).show();
                } catch (Exception e) {
                    Toast.makeText(this, "คัดลอก log ไม่ได้: " + e.getMessage(), Toast.LENGTH_SHORT).show();
                }
            });
        }, "bot-copy-log").start();
    }

    private void syncBotPointsToDashboard() {
        if (autoHoldBot == null) return;
        runOnUiThread(() -> dashWebView.evaluateJavascript(
                "if(window.onBotPointsUpdate) window.onBotPointsUpdate("
                        + autoHoldBot.tapPointsJson() + ");", null));
    }

    /** ทดสอบส่งทัชเข้า WebView (x,y < 0 = กึ่งกลาง) — ใช้ดีบักว่าบอทกดได้จริงไหม */
    private void testWebTap(int x, int y) {
        if (robloxWebView == null || browserContainer == null
                || browserContainer.getVisibility() != View.VISIBLE) {
            Toast.makeText(this, "เปิดแผง browser/game ก่อนครับ", Toast.LENGTH_SHORT).show();
            return;
        }
        int w = robloxWebView.getWidth(), h = robloxWebView.getHeight();
        if (x < 0 || y < 0) {
            x = w / 2;
            y = h / 2;
        }
        if (w <= 0 || h <= 0 || x < 0 || y < 0 || x >= w || y >= h) {
            Toast.makeText(this, "ขนาด WebView ไม่พร้อมครับ", Toast.LENGTH_SHORT).show();
            return;
        }
        final int fx = x, fy = y;
        webTouchProvider.down(fx, fy);
        mainHandler.postDelayed(() -> webTouchProvider.up(fx, fy), 90);
        Toast.makeText(this, "ส่งทัชทดสอบที่ (" + fx + ", " + fy + ")", Toast.LENGTH_SHORT).show();
        notifyBot("👆 ทดสอบแตะที่ (" + fx + ", " + fy + ")", "#8ecbff", true);
    }

    /** พยายามเชื่อมต่อ ADB อัตโนมัติตอนเปิดแอป (ไม่บล็อก UI thread) */
    private void autoConnectBot() {
        autoConnectBot(false);
    }

    private void autoConnectBot(boolean force) {
        if (autoHoldBot == null) return;
        if (force) autoHoldBot.setControlMode("adb");
        new Thread(() -> {
            String host = "127.0.0.1";
            int port = 16384;
            boolean enabled = true;
            String controlMode = "webview";
            try {
                JSONObject c = botStorage.loadConfig();
                enabled = !c.has("autoConnect") || c.optBoolean("autoConnect", true);
                host = c.optString("host", host);
                port = c.optInt("port", port);
                controlMode = c.optString("controlMode", controlMode);
            } catch (Exception ignored) {
            }

            if (!force && "webview".equals(controlMode)) {
                notifyBot("⏭ ข้าม ADB auto-connect (โหมด WebView — กดในหน้าเว็บในแอป)", "#7f8c8d", true);
                return;
            }
            if (!force && !enabled) {
                notifyBot("⏭ ข้าม ADB auto-connect (ปิดไว้ในตั้งค่า)", "#7f8c8d", true);
                return;
            }

            java.util.LinkedHashSet<String> seen = new java.util.LinkedHashSet<>();
            java.util.List<String[]> targets = new java.util.ArrayList<>();
            addBotTarget(targets, seen, host, port);          // ค่าที่บันทึกไว้ก่อนเสมอ
            /* พอร์ต ADB ของ MuMu: 12 = 16384 + 32×ลำดับจอ (จอ 1=16384, จอ 2=16416, จอ 3=16448)
             * 7555 = MuMu เวอร์ชันเก่า — ลองทั้งบน host ที่บันทึกไว้และบนเครื่องตัวเอง */
            int[] mumuPorts = {16384, 16416, 16448, 7555};
            for (int mp : mumuPorts) addBotTarget(targets, seen, host, mp);
            if (!"127.0.0.1".equals(host) && !"localhost".equals(host)) {
                for (int mp : mumuPorts) addBotTarget(targets, seen, "127.0.0.1", mp);
            }

            for (int attempt = 1; attempt <= 12 && !autoConnectStop.get(); attempt++) {
                if (autoHoldBot.isConnected()) break;
                for (String[] t : targets) {
                    if (autoConnectStop.get()) return;
                    if (autoHoldBot.connect(t[0], Integer.parseInt(t[1]), 2500)) {
                        final String h = t[0];
                        final String p = t[1];
                        runOnUiThread(() -> {
                            try {
                                JSONObject j = new JSONObject();
                                j.put("ok", true).put("host", h).put("port", Integer.parseInt(p));
                                dashWebView.evaluateJavascript(
                                        "if(window.onBotAutoConnected) window.onBotAutoConnected("
                                                + j.toString() + ");", null);
                            } catch (Exception ignored) {
                            }
                        });
                        notifyBot("🔌 เชื่อมต่อ ADB อัตโนมัติแล้ว: " + h + ":" + p, "#27ae60", true);
                        return;
                    }
                }
                try {
                    Thread.sleep(3000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
            if (!autoHoldBot.isConnected()) {
                notifyBot("⚠️ ADB auto-connect ไม่สำเร็จ — กด 🔌 เชื่อมต่อเองได้", "#e67e22", true);
            }
        }, "adb-autoconnect").start();
    }

    private static void addBotTarget(java.util.List<String[]> out,
                                     java.util.Set<String> seen, String host, int port) {
        if (host == null) return;
        String h = host.trim();
        if (h.isEmpty()) return;
        String key = h + ":" + port;
        if (seen.add(key)) out.add(new String[]{h, String.valueOf(port)});
    }

    /** ผลจาก file picker: เพิ่มทุกไฟล์ภาพที่เลือกเป็นต้นแบบกด/ปล่อย */
    private void handleBotTemplateResult(int resultCode, Intent data) {
        if (destroyed || resultCode != Activity.RESULT_OK || data == null) return;
        java.util.List<Uri> uris = new java.util.ArrayList<>();
        ClipData clip = data.getClipData();
        if (clip != null) {
            for (int i = 0; i < clip.getItemCount(); i++) uris.add(clip.getItemAt(i).getUri());
        } else if (data.getData() != null) {
            uris.add(data.getData());
        }
        final boolean release = pendingTemplateRelease;
        final int total = uris.size();
        /* decode bitmap + แปลง RGBA อาจหนักมาก — ทำบน worker อย่าให้ UI ค้าง */
        try {
            botDecodeExecutor.execute(() -> {
                int ok = 0;
                for (Uri u : uris) {
                    if (destroyed) return;
                    if (addTemplateFile(u, release)) ok++;
                }
                final int done = ok;
                runOnUiThread(() -> {
                    if (destroyed) return;
                    notifyBot("📂 นำเข้าต้นแบบ" + (release ? "ปล่อย" : "กด") + "จากไฟล์ "
                            + done + "/" + total + " ไฟล์", done > 0 ? "#27ae60" : "#c0392b", true);
                    try {
                        JSONObject j = new JSONObject();
                        j.put("ok", done).put("total", total).put("release", release);
                        if (dashWebView != null) {
                            dashWebView.evaluateJavascript(
                                    "if(window.onBotFilesAdded) window.onBotFilesAdded(" + j.toString() + ");",
                                    null);
                        }
                    } catch (Exception ignored) {
                    }
                });
            });
        } catch (Exception ignored) {
        }
    }

    private boolean addTemplateFile(Uri uri, boolean release) {
        if (destroyed || autoHoldBot == null) return false;
        Bitmap bm = null;
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            if (in == null) return false;
            bm = BitmapFactory.decodeStream(in);
            if (bm == null) return false;
            byte[] rgba = AutoHoldBot.bitmapToRgba(bm);
            return autoHoldBot.addRawTemplate(rgba, bm.getWidth(), bm.getHeight(), release);
        } catch (Exception ignored) {
            return false;
        } finally {
            if (bm != null) bm.recycle();
        }
    }

    /** ส่งสถานะบอทไปยังหน้า dashboard.html */
    private void notifyBot(String text, String color, boolean force) {
        runOnUiThread(() -> {
            if (destroyed) return;
            try {
                JSONObject j = new JSONObject();
                j.put("text", text == null ? "" : text);
                j.put("color", color == null ? "#3498db" : color);
                j.put("force", force);
                if (botBadge != null) {
                    String line = text == null ? "" : text;
                    if (!line.isEmpty()) {
                        badgeLogLines.addLast(line);
                        while (badgeLogLines.size() > 4) badgeLogLines.removeFirst();
                        StringBuilder sb = new StringBuilder("🤖 ");
                        boolean first = true;
                        for (String s : badgeLogLines) {
                            if (!first) sb.append('\n');
                            sb.append(s);
                            first = false;
                        }
                        botBadge.setText(sb.toString());
                    }
                    try {
                        botBadge.setTextColor(Color.parseColor(color));
                    } catch (Exception ignored) {
                    }
                    botBadge.post(() -> {
                        try {
                            if (botBadge.getLayout() != null) {
                                botBadge.scrollTo(0, botBadge.getLayout().getHeight());
                            }
                        } catch (Exception ignored) {
                        }
                    });
                }
                if (dashWebView != null) {
                    dashWebView.evaluateJavascript(
                            "if(window.onBotUpdate) window.onBotUpdate(" + j.toString() + ");", null);
                }
            } catch (Exception ignored) {
            }
        });
    }

    @Override
    protected void onPause() {
        /* หน้าจอ/offscreen อย่าให้ inspector ยิง evaluateJavascript ซ้ำ ๆ */
        mainHandler.removeCallbacks(liveInspectorRunnable);
        super.onPause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!destroyed && browserOpen) scheduleInspector(2200);
    }

    @Override
    protected void onDestroy() {
        synchronized (sessionStateLock) {
            destroyed = true;
            browserOpen = false;
            openToken++;   /* กัน classify/cookie task ที่ค้างอยู่เขียน DB ต่อ */
        }
        autoConnectStop.set(true);
        mainHandler.removeCallbacksAndMessages(null);
        synchronized (cookieExecLock) {
            if (cookieCheckExecutor != null) {
                cookieCheckExecutor.shutdownNow();
                cookieCheckExecutor = null;
            }
        }
        classifyExecutor.shutdownNow();
        botDecodeExecutor.shutdownNow();
        if (autoHoldBot != null) {
            autoHoldBot.shutdown();
            autoHoldBot.setCallback(null);   /* กันค้าง reference ของ Activity */
        }
        try {
            if (robloxWebView != null) {
                ViewGroup par = (ViewGroup) robloxWebView.getParent();
                if (par != null) par.removeView(robloxWebView);
                robloxWebView.destroy();
            }
        } catch (Throwable ignored) {
        }
        try {
            if (dashWebView != null) {
                ViewGroup par = (ViewGroup) dashWebView.getParent();
                if (par != null) par.removeView(dashWebView);
                dashWebView.destroy();
            }
        } catch (Throwable ignored) {
        }
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        if (browserContainer != null && browserContainer.getVisibility() == View.VISIBLE) {
            /* ถ้าบอทกำลังกดค้างอยู่ ห้าม goBack — จะหลุดเฟรมแล้วบอทกดผิดหน้า */
            if (autoHoldBot != null && autoHoldBot.isRunning()) {
                autoHoldBot.stop();
                notifyBot("⏹ หยุดบอทก่อนย้อนกลับ", "#7f8c8d", true);
                return;
            }
            if (robloxWebView == null) {
                super.onBackPressed();
                return;
            }
            if (robloxWebView.canGoBack()) {
                robloxWebView.goBack();
            } else {
                stopQueueAndCloseBrowser();
            }
            return;
        }
        super.onBackPressed();
    }

    /** bridge เฉพาะหน้าเกม — เปิดเผยแค่ข้อความที่อ่านได้ ไม่ exposure dashboard bridge */
    private class BotTextBridge {
        @JavascriptInterface
        public void onText(String json) {
            try {
                JSONObject j = new JSONObject(json);
                pushedBotText = j.optString("t", "");
                pushedBotTextDiag = j.optString("d", "");
                pushedBotTextUrl = j.optString("u", "");
                pushedBotTextAt = System.currentTimeMillis();
                lastTextDiag = pushedBotTextDiag;
                lastTextUrl = pushedBotTextUrl;
            } catch (Exception ignored) {
            }
        }
    }

    private class JsBridge {
        @JavascriptInterface
        public String getAccountsJson() {
            return NativeBridge.getAccountsJson();
        }

        @JavascriptInterface
        public String getLiveStatus() {
            if (browserOpen) {
                return "{\"open\":[" + Math.max(0, activeAccountIdx) + "],\"manual\":[],\"queue\":" + accountQueue.size() + "}";
            }
            return "{\"open\":[],\"manual\":[],\"queue\":0}";
        }

        @JavascriptInterface
        public int addAccount(String username, String password) {
            return NativeBridge.addAccount(username, password, "");
        }

        @JavascriptInterface
        public int importText(String text) {
            return NativeBridge.importText(text);
        }

        @JavascriptInterface
        public int importCsv(String csvText) {
            return NativeBridge.importCsv(csvText);
        }

        @JavascriptInterface
        public String exportCsv(String jsonIndices) {
            int[] idxs = parseIntArray(jsonIndices);
            String csv = NativeBridge.exportCsv(idxs);
            pendingCsvExport = csv != null ? csv : "";
            runOnUiThread(() -> {
                try {
                    String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
                    Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                    intent.addCategory(Intent.CATEGORY_OPENABLE);
                    intent.setType("text/csv");
                    intent.putExtra(Intent.EXTRA_TITLE, "roblox_accounts_" + stamp + ".csv");
                    startActivityForResult(intent, REQ_SAVE_CSV);
                } catch (Exception e) {
                    notifyDashboard("ไม่สามารถเปิดหน้าต่างบันทึกไฟล์ได้: " + e.getMessage());
                }
            });
            return pendingCsvExport;
        }

        @JavascriptInterface
        public int deleteIndices(String jsonIndices) {
            int[] idxs = parseIntArray(jsonIndices);
            return idxs != null ? NativeBridge.deleteIndices(idxs) : 0;
        }

        private int[] parseIntArray(String jsonIndices) {
            if (jsonIndices == null || jsonIndices.isEmpty()) return null;
            try {
                JSONArray arr = new JSONArray(jsonIndices);
                int[] idxs = new int[arr.length()];
                for (int i = 0; i < arr.length(); i++) {
                    idxs[i] = arr.getInt(i);
                }
                return idxs;
            } catch (Exception e) {
                return null;
            }
        }

        @JavascriptInterface
        public void openAccountsQueue(String jsonIndices, boolean incognito, int concurrency) {
            openAccountsQueue(jsonIndices, incognito);
        }

        @JavascriptInterface
        public void openAccountsQueue(String jsonIndices, boolean incognito) {
            int[] idxs = parseIntArray(jsonIndices);
            runQueue("openAccountsQueue", () -> startAccountQueue(idxs, incognito, true, false, false));
        }

        @JavascriptInterface
        public void checkAccountsQueue(String jsonIndices, int concurrency) {
            checkAccountsQueue(jsonIndices);
        }

        @JavascriptInterface
        public void checkAccountsQueue(String jsonIndices) {
            int[] idxs = parseIntArray(jsonIndices);
            runQueue("checkAccountsQueue", () -> startAccountQueue(idxs, true, true, true, false));
        }

        @JavascriptInterface
        public void checkCookies(String jsonIndices, int concurrency) {
            checkCookies(jsonIndices);
        }

        @JavascriptInterface
        public void checkCookies(String jsonIndices) {
            int[] idxs = parseIntArray(jsonIndices);
            runQueue("checkCookies", () -> startCookieCheck(idxs));
        }

        @JavascriptInterface
        public void manualOpen(int idx, boolean incognito) {
            int[] idxs = idx >= 0 ? new int[]{idx} : null;
            runQueue("manualOpen", () -> startAccountQueue(idxs, incognito, false, false, false));
        }

        @JavascriptInterface
        public void dumpCookiesQueue(String jsonIndices, int concurrency) {
            dumpCookiesQueue(jsonIndices);
        }

        @JavascriptInterface
        public void dumpCookiesQueue(String jsonIndices) {
            int[] idxs = parseIntArray(jsonIndices);
            runQueue("dumpCookiesQueue", () -> startAccountQueue(idxs, true, true, false, true));
        }

        @JavascriptInterface
        public int grabLiveCookie() {
            return grabCookieInternal(true);   // เรียกจากแดชบอร์ด = ผู้ใช้กดดึงเอง → เคลียร์ VERIFY เช่นกัน
        }

        @JavascriptInterface
        public void closeBrowser() {
            runOnUiThread(MainActivity.this::stopQueueAndCloseBrowser);
        }

        @JavascriptInterface
        public void copyText(String text) {
            ClipboardManager cb = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cb != null) {
                cb.setPrimaryClip(ClipData.newPlainText("roblox", text));
            }
        }

        // ---------------- Auto-Hold Bot (FFFFFF) ----------------
        @JavascriptInterface
        public String botConnect(String host, int port) {
            autoHoldBot.setControlMode("adb");
            boolean ok = autoHoldBot.connect(host, port);
            JSONObject j = new JSONObject();
            try {
                j.put("ok", ok);
                j.put("status", autoHoldBot.statusJson());
            } catch (Exception ignored) {
            }
            return j.toString();
        }

        @JavascriptInterface
        public String botStatus() {
            String s = autoHoldBot.statusJson();
            try {
                JSONObject j = new JSONObject(s);
                j.put("textDiag", lastTextDiag == null ? "" : lastTextDiag);
                j.put("textUrl", lastTextUrl == null ? "" : lastTextUrl);
                return j.toString();
            } catch (Exception e) {
                return s;
            }
        }

        @JavascriptInterface
        public String botTestTap(int x, int y) {
            testWebTap(x, y);
            return "{\"ok\":true}";
        }

        /** ทดสอบอ่านข้อความจาก WebView — ให้ผู้ใช้เห็นว่าบอทอ่านอะไรได้จริง */
        @JavascriptInterface
        public String botTestText() {
            String t = readWebViewText();
            String s = t == null ? "" : t.replace("\r", " ").replace("\n", " ");
            if (s.length() > 400) s = s.substring(0, 400) + "…";
            String d = lastTextDiag == null ? "" : lastTextDiag;
            if (d.length() > 300) d = d.substring(0, 300) + "…";
            autoHoldBot.note("🔤 อ่านได้: " + (s.isEmpty() ? "(ว่าง)" : s)
                    + " | " + d + " | " + (lastTextUrl == null ? "" : lastTextUrl), "#8ecbff");
            try {
                JSONObject j = new JSONObject();
                j.put("ok", true);
                j.put("text", t == null ? "" : t);
                j.put("diag", lastTextDiag == null ? "" : lastTextDiag);
                j.put("url", lastTextUrl == null ? "" : lastTextUrl);
                return j.toString();
            } catch (Exception e) {
                return "{\"ok\":false}";
            }
        }

        @JavascriptInterface
        public String botCapture() {
            return autoHoldBot.captureJson();
        }

        @JavascriptInterface
        public boolean botAddTemplate(String pngBase64, String boxJson, boolean release) {
            return autoHoldBot.addTemplate(pngBase64, boxJson, release);
        }

        @JavascriptInterface
        public void botClearTemplates(boolean release) {
            autoHoldBot.clearTemplates(release);
        }

        @JavascriptInterface
        public void botStart(String configJson) {
            try {
                autoHoldBot.start(new JSONObject(configJson));
            } catch (Exception e) {
                notifyBot("❌ ตั้งค่าบอทไม่ถูกต้อง: " + e.getMessage(), "#c0392b", true);
            }
        }

        @JavascriptInterface
        public void botStop() {
            autoHoldBot.stop();
        }

        /* ---- โฟลเดอร์เก็บต้นแบบ / ตั้งค่า / log ---- */
        @JavascriptInterface
        public String botFolder() {
            return autoHoldBot.folderPath();
        }

        @JavascriptInterface
        public String botTemplateFolder() {
            return autoHoldBot.templateFolderPath();
        }

        @JavascriptInterface
        public String botSavedList() {
            return autoHoldBot.savedListJson();
        }

        @JavascriptInterface
        public boolean botLoadSaved(String name) {
            return autoHoldBot.loadSaved(name);
        }

        @JavascriptInterface
        public boolean botDeleteSaved(String name) {
            return autoHoldBot.deleteSaved(name);
        }

        @JavascriptInterface
        public int botDeleteAllSaved() {
            return autoHoldBot.deleteAllSaved();
        }

        @JavascriptInterface
        public String botLoadConfig() {
            return autoHoldBot.loadConfigJson();
        }

        @JavascriptInterface
        public boolean botSaveConfig(String json) {
            return autoHoldBot.saveConfigJson(json);
        }

        @JavascriptInterface
        public String botLog() {
            return autoHoldBot.logTail();
        }

        @JavascriptInterface
        public String botCrashLog() {
            return readCrashText();
        }

        @JavascriptInterface
        public void botClearLog() {
            autoHoldBot.clearLog();
        }

        /** เปิด file picker เลือกไฟล์ต้นแบบ (กด/ปล่อย) ไม่ต้องแคปจอใหม่ */
        @JavascriptInterface
        public void botPickTemplate(boolean release) {
            pendingTemplateRelease = release;
            runOnUiThread(() -> {
                try {
                    Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                    intent.addCategory(Intent.CATEGORY_OPENABLE);
                    intent.setType("image/*");
                    intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                    intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    startActivityForResult(Intent.createChooser(intent, "เลือกไฟล์ต้นแบบ"),
                            REQ_BOT_TEMPLATE);
                } catch (Exception e) {
                    notifyBot("❌ เปิดตัวเลือกไฟล์ไม่ได้: " + e.getMessage(), "#c0392b", true);
                }
            });
        }

        /** สั่งลองเชื่อมต่อ ADB อัตโนมัติอีกครั้ง (จากปุ่มใน UI) */
        @JavascriptInterface
        public void botAutoConnectNow() {
            autoConnectBot(true);
        }
    }
}
