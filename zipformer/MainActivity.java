package com.playandlearn.english;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.VideoView;

import org.json.JSONObject;

import com.k2fsa.sherpa.onnx.OnlineModelConfig;
import com.k2fsa.sherpa.onnx.OnlineRecognizer;
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig;
import com.k2fsa.sherpa.onnx.OnlineStream;
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig;

import java.util.Arrays;
import java.util.Locale;

public class MainActivity extends Activity {
    private static final int REQUEST_RECORD_AUDIO = 41;
    /** اگر true باشد با لمس صفحه می‌شود فیلم ابتدایی را رد کرد. */
    private static final boolean ALLOW_SKIP_INTRO = false;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private FrameLayout root;
    private WebView webView;
    private VideoView videoView;
    private boolean gameStarted = false, introRemoved = false, videoWasPlaying = false, pageReady = false;

    // موتور گفتار آفلاین: sherpa-onnx با مدل Zipformer انگلیسی (streaming)
    private static final int SAMPLE_RATE = 16000;
    private volatile OnlineRecognizer recognizer;
    private volatile double lastPeak = 0;
    private volatile int session = 0;   // با هر توقف زیاد می‌شود؛ حلقه‌ی قدیمی خودش متوقف می‌شود
    private String pendingWord = null, pendingGrammar = null, lastRecognizedText = "";
    private boolean modelReady = false, modelLoading = false, listening = false, partialSent = false;
    private String modelLoadError = null;

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN
                | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (Build.VERSION.SDK_INT >= 28) {
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            getWindow().setAttributes(lp);
        }
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        setContentView(root);
        applyImmersive();

        setupWebView();
        loadOfflineModel();   // هم‌زمان با فیلم ابتدایی آماده می‌شود
        startIntro();
    }

    // ---------------- تمام‌صفحه ----------------
    private void applyImmersive() {
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) applyImmersive();
    }

    // ---------------- فیلم ابتدایی ----------------
    private void startIntro() {
        int resId = getResources().getIdentifier("intro", "raw", getPackageName());
        if (resId == 0) { startGame(); return; }
        videoView = new VideoView(this);
        root.addView(videoView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER));
        videoView.setOnPreparedListener(mp -> {
            mp.setLooping(false);
            try { fitCover(mp.getVideoWidth(), mp.getVideoHeight()); } catch (Exception ignored) { }
            videoView.start();
        });
        videoView.setOnCompletionListener(mp -> startGame());
        videoView.setOnErrorListener((mp, what, extra) -> { startGame(); return true; });
        if (ALLOW_SKIP_INTRO) videoView.setOnClickListener(v -> startGame());
        videoView.setVideoURI(Uri.parse("android.resource://" + getPackageName() + "/" + resId));
    }

    /** فیلم کل صفحه را پر می‌کند (بدون نوار سیاه؛ لبه‌ها کمی بریده می‌شود). */
    private void fitCover(int vw, int vh) {
        int pw = root.getWidth(), ph = root.getHeight();
        if (pw == 0 || ph == 0 || vw == 0 || vh == 0 || videoView == null) return;
        float s = Math.max(pw / (float) vw, ph / (float) vh);
        videoView.setLayoutParams(new FrameLayout.LayoutParams(
                Math.round(vw * s), Math.round(vh * s), Gravity.CENTER));
    }

    private void startGame() {
        if (gameStarted || webView == null) return;
        gameStarted = true;
        if (pageReady) {
            removeIntro();
        } else {
            // The page is already loading behind the intro; reveal it as soon as it finishes.
            handler.postDelayed(() -> {
                if (!pageReady) sendStatus("در حال آماده‌سازی بازی...");
            }, 1500);
        }
    }

    private void removeIntro() {
        if (introRemoved) return;
        introRemoved = true;
        if (videoView != null) {
            try { videoView.stopPlayback(); } catch (Exception ignored) { }
            root.removeView(videoView);
            videoView = null;
        }
        // Start the game's background music immediately after the intro is gone.
        if (webView != null) {
            webView.evaluateJavascript(
                    "if (window.__finishIntroAndStartMusic) window.__finishIntroAndStartMusic();", null);
        }
    }

    // ---------------- وب‌ویو ----------------
    private void setupWebView() {
        webView = new WebView(this);
        webView.setBackgroundColor(Color.BLACK);
        webView.setOverScrollMode(View.OVER_SCROLL_NEVER);
        webView.setVerticalScrollBarEnabled(false);
        webView.setHorizontalScrollBarEnabled(false);
        webView.setLongClickable(false);
        webView.setOnLongClickListener(v -> true);
        webView.setHapticFeedbackEnabled(false);
        webView.getSettings().setJavaScriptEnabled(true);
        webView.getSettings().setDomStorageEnabled(true);
        webView.getSettings().setAllowFileAccess(true);
        webView.getSettings().setAllowContentAccess(true);
        webView.getSettings().setMediaPlaybackRequiresUserGesture(false);   // پخش صدا بدون ضربه
        webView.setWebChromeClient(new WebChromeClient());
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                pageReady = true;
                // Keep the intro visible until it finishes; if it already finished, reveal the game now.
                if (gameStarted) removeIntro();
                if (modelReady) sendStatus("موتور تشخیص گفتار آفلاین آماده است.");
                else if (modelLoadError != null) sendError(modelLoadError);
                else sendStatus("در حال آماده‌سازی مدل گفتار آفلاین؛ بار اول ممکن است کمی طول بکشد...");
            }
        });
        webView.addJavascriptInterface(new VoskBridge(), "AndroidVoskBridge");
        root.addView(webView, 0, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        // Load the game behind the intro video so HTML/JS initialization overlaps video playback.
        webView.loadUrl("file:///android_asset/index.html");
    }

    // ---------------- دکمه‌ی برگشت (مثلث) ----------------
    @Override
    public void onBackPressed() {
        // Keep the exit confirmation inside the game's WebView so it follows
        // the currently selected light/dark mode and accent color.
        if (webView != null && pageReady) {
            runJs("if(window.closeAppExitDialog && window.isAppExitDialogOpen && window.isAppExitDialogOpen()){window.closeAppExitDialog();}else if(window.showAppExitDialog){window.showAppExitDialog();}");
        } else {
            super.onBackPressed();
        }
    }

    // ---------------- تشخیص گفتار آفلاین (Zipformer / sherpa-onnx) ----------------
    private void loadOfflineModel() {
        if (modelReady || modelLoading) return;
        modelLoading = true;
        modelLoadError = null;
        sendStatus("در حال بارگذاری مدل گفتار آفلاین...");
        new Thread(() -> {
            try {
                OnlineTransducerModelConfig t = new OnlineTransducerModelConfig();
                t.setEncoder("zipformer/encoder.onnx");
                t.setDecoder("zipformer/decoder.onnx");
                t.setJoiner("zipformer/joiner.onnx");
                OnlineModelConfig m = new OnlineModelConfig();
                m.setTransducer(t);
                m.setTokens("zipformer/tokens.txt");
                m.setNumThreads(2);
                m.setDebug(false);
                m.setModelType("zipformer");   // مدل‌های Zipformer نسخه‌ی ۱ بدون این مقدار خروجی نادرست می‌دهند
                OnlineRecognizerConfig c = new OnlineRecognizerConfig();
                c.setModelConfig(m);
                c.setEnableEndpoint(true);
                c.setDecodingMethod("greedy_search");
                final OnlineRecognizer r = new OnlineRecognizer(getAssets(), c);
                runOnUiThread(() -> {
                    recognizer = r;
                    modelLoading = false;
                    modelReady = true;
                    modelLoadError = null;
                    sendStatus("موتور تشخیص گفتار آفلاین آماده است.");
                    if (pendingWord != null) startWhenReady();
                });
            } catch (Throwable e) {
                runOnUiThread(() -> {
                    modelLoading = false;
                    modelReady = false;
                    modelLoadError = "بارگذاری مدل گفتار ناموفق بود: " + e.getClass().getSimpleName() + " - " + e.getMessage();
                    sendError(modelLoadError);
                });
            }
        }, "zipformer-load").start();
    }

    private class VoskBridge {
        @JavascriptInterface
        public void startListening(String word) { begin(word, null); }

        @JavascriptInterface
        public void startListeningWithGrammar(String word, String grammarJson) { begin(word, grammarJson); }

        @JavascriptInterface
        public void stopListening() {
            runOnUiThread(() -> { pendingWord = null; listening = false; stopRecognition(); });
        }

        @JavascriptInterface
        public void requestExit() {
            runOnUiThread(() -> {
                if (webView != null) {
                    webView.evaluateJavascript(
                            "if(window.showAppExitDialog)window.showAppExitDialog();", null);
                }
            });
        }

        @JavascriptInterface
        public void confirmExit() {
            runOnUiThread(() -> finish());
        }

        @JavascriptInterface
        public void retryModel() {
            runOnUiThread(() -> {
                stopRecognition();
                if (recognizer != null) { try { recognizer.release(); } catch (Throwable ignored) { } recognizer = null; }
                modelReady = false;
                modelLoading = false;
                modelLoadError = null;
                loadOfflineModel();
            });
        }

        private void begin(String word, String grammar) {
            pendingWord = word == null ? "" : word.trim();
            pendingGrammar = null;   // تشخیص آزاد است: به واژه‌های همان درس محدود نمی‌شود
            runOnUiThread(() -> {
                if (pendingWord.isEmpty()) { sendError("واژه‌ای برای تشخیص دریافت نشد."); return; }
                if (Build.VERSION.SDK_INT >= 23
                        && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQUEST_RECORD_AUDIO);
                    sendStatus("برای استفاده از میکروفون، اجازه ضبط صدا را تأیید کن.");
                    return;
                }
                startWhenReady();
            });
        }
    }

    private void startWhenReady() {
        if (pendingWord == null) return;
        if (modelLoadError != null) {
            sendError(modelLoadError + " برنامه را یک‌بار ببند و دوباره باز کن؛ اگر تکرار شد، متن خطا را بفرست.");
            return;
        }
        if (!modelReady || recognizer == null) {
            sendStatus(modelLoading
                    ? "مدل گفتار هنوز در حال بارگذاری است؛ بار اول ممکن است کمی طول بکشد..."
                    : "بارگذاری مدل شروع نشده؛ در حال تلاش دوباره...");
            if (!modelLoading) loadOfflineModel();
            return;
        }
        stopRecognition();
        lastRecognizedText = "";
        partialSent = false;
        listening = true;
        sendStatus("در حال گوش دادن؛ حالا واژه را تلفظ کن...");
        final OnlineRecognizer r = recognizer;
        final int my = session;
        new Thread(() -> listenLoop(r, my), "zipformer-listen").start();
    }

    private void listenLoop(OnlineRecognizer r, int my) {
        AudioRecord rec = null;
        OnlineStream stream = null;
        String last = "";
        try {
            int minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            int bufBytes = Math.max(minBuf, SAMPLE_RATE) * 2;
            rec = new AudioRecord(MediaRecorder.AudioSource.MIC, SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufBytes);
            if (rec.getState() != AudioRecord.STATE_INITIALIZED) throw new IllegalStateException("میکروفون آماده نشد");
            stream = r.createStream("");
            rec.startRecording();
            short[] buf = new short[1600];          // ۱۰۰ میلی‌ثانیه
            float[] fl = new float[1600];
            long start = System.currentTimeMillis(), lastVoice = start;
            boolean voiced = false;
            double noise = -1, peak = 0;
            while (session == my) {
                int n = rec.read(buf, 0, buf.length);
                if (n < 0) break;
                if (n == 0) continue;
                double sum = 0;
                for (int i = 0; i < n; i++) { fl[i] = buf[i] / 32768f; sum += fl[i] * fl[i]; }
                double rms = Math.sqrt(sum / n);
                if (rms > peak) peak = rms;
                stream.acceptWaveform(n == fl.length ? fl : Arrays.copyOf(fl, n), SAMPLE_RATE);
                while (r.isReady(stream)) r.decode(stream);
                long now = System.currentTimeMillis();
                // سطح نویز محیط از ۳ قطعه‌ی اول (حدود ۳۰۰ میلی‌ثانیه) برآورد می‌شود
                if (now - start < 300) { noise = noise < 0 ? rms : Math.min(noise, rms); continue; }
                double thr = Math.max(0.015, (noise < 0 ? 0 : noise) * 3.0);
                if (rms > thr) { voiced = true; lastVoice = now; }
                String txt = r.getResult(stream).getText().trim().toLowerCase(Locale.US);
                if (voiced && !txt.isEmpty()) {
                    last = txt;
                    if (!partialSent) {
                        partialSent = true;
                        sendStatus("صدایت دریافت شد؛ کمی صبر کن...");
                    }
                }
                // پایان فقط وقتی که واقعاً صدایی شنیده شده و بعدش سکوت شده است (نه به‌خاطر متن‌های اشتباهیِ نویز)
                if (voiced && now - lastVoice > 900) break;
                if (!voiced && now - start > 7000) break;
                if (now - start > 10000) break;
            }
            final double fpeak = peak;
            lastPeak = fpeak;
            if (session == my) {
                stream.acceptWaveform(new float[SAMPLE_RATE * 4 / 10], SAMPLE_RATE);
                stream.inputFinished();
                while (r.isReady(stream)) r.decode(stream);
                String fin = r.getResult(stream).getText().trim().toLowerCase(Locale.US);
                if (!fin.isEmpty()) last = fin;
            }
        } catch (Throwable e) {
            final String msg = "خطا در تشخیص صدا: " + e.getClass().getSimpleName() + " - " + e.getMessage();
            runOnUiThread(() -> { if (!listening) return; listening = false; stopRecognition(); sendError(msg); });
            return;
        } finally {
            if (rec != null) { try { rec.stop(); } catch (Throwable ignored) { } try { rec.release(); } catch (Throwable ignored) { } }
            if (stream != null) { try { stream.release(); } catch (Throwable ignored) { } }
        }
        if (session == my) {
            final String result = last;
            runOnUiThread(() -> finishWithResult(result));
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_RECORD_AUDIO) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                startWhenReady();
            } else {
                sendError("اجازه میکروفون داده نشد. برای بازی تلفظ باید اجازه ضبط صدا را فعال کنی.");
            }
        }
    }

    private String extractText(String json) {
        try { return new JSONObject(json).optString("text", "").trim(); }
        catch (Exception e) { return ""; }
    }

    private void finishWithResult(String text) {
        if (!listening) return;   // هر نشست فقط یک بار نتیجه می‌دهد
        listening = false;
        stopRecognition();
        pendingWord = null;
        if (text == null || text.trim().isEmpty()) {
            sendError("صدایی تشخیص داده نشد (سطح صدای میکروفون: " + String.format(Locale.US, "%.3f", lastPeak) + "). دوباره تلاش کن.");
        } else {
            sendResult(text.trim());
        }
    }

    private void stopRecognition() {
        session++;   // حلقه‌ی ضبط خودش میکروفون و stream را آزاد می‌کند
    }

    private void runJs(String js) {
        runOnUiThread(() -> { if (webView != null && pageReady) webView.evaluateJavascript(js, null); });
    }
    private void sendStatus(String m) { runJs("if(window.VoskBridge&&window.VoskBridge._dispatchStatus)window.VoskBridge._dispatchStatus(" + JSONObject.quote(m) + ");"); }
    private void sendError(String m)  { runJs("if(window.VoskBridge&&window.VoskBridge._dispatchError)window.VoskBridge._dispatchError(" + JSONObject.quote(m) + ");"); }
    private void sendResult(String t) { runJs("if(window.VoskBridge&&window.VoskBridge._dispatchResult)window.VoskBridge._dispatchResult(" + JSONObject.quote(t) + ");"); }

    // ---------------- چرخه‌ی عمر ----------------
    @Override
    protected void onPause() {
        if (videoView != null && videoView.isPlaying()) { videoView.pause(); videoWasPlaying = true; }
        if (webView != null) webView.onPause();
        listening = false;
        stopRecognition();
        super.onPause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (webView != null) webView.onResume();
        if (videoWasPlaying && videoView != null) { videoView.start(); videoWasPlaying = false; }
        applyImmersive();
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        listening = false;
        stopRecognition();
        if (recognizer != null) { try { recognizer.release(); } catch (Throwable ignored) { } recognizer = null; }
        if (videoView != null) { try { videoView.stopPlayback(); } catch (Exception ignored) { } }
        if (webView != null) {
            webView.removeJavascriptInterface("AndroidVoskBridge");
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }
}
