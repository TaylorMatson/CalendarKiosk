package com.taylormatson.calendarkiosk;

import android.app.Activity;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.graphics.Color;
import android.media.MediaPlayer;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.HttpURLConnection;
import java.net.UnknownHostException;
import java.net.URL;

import javax.net.ssl.HttpsURLConnection;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Fullscreen KitKat kiosk (portrait): ICS agenda from today (scrollable far
 * ahead) + Open-Meteo weather strip. System WebView cannot run modern
 * Calendar embed JS.
 */
public class MainActivity extends Activity {

    /**
     * Public Google Calendar ICS URL. Must be set before building.
     * Format: https://calendar.google.com/calendar/ical/<CALENDAR_ID>%40group.calendar.google.com/public/basic.ics
     * Calendar sharing must be public; private calendars will not load.
     */
    public static final String ICS_URL = "YOUR_PUBLIC_CALENDAR_ICS_URL";

    /** Nashville, TN — default weather location for the kiosk. */
    private static final double DEFAULT_LAT = 36.1627;
    private static final double DEFAULT_LON = -86.7816;
    private static final String DEFAULT_LOCATION_LABEL = "Nashville, TN";

    private static final String PREFS_NAME = "calendarkiosk";
    private static final String PREF_WEATHER_ZIP = "weather_zip";
    private static final String PREF_WEATHER_LAT = "weather_lat";
    private static final String PREF_WEATHER_LON = "weather_lon";
    private static final String PREF_WEATHER_LABEL = "weather_label";

    /**
     * Agenda is today + future only (never past days). Today is always the
     * first row. Not a week pager.
     */
    private static final int AGENDA_MIN_DAYS = 90;
    /** Extra days past the last future ICS event end when that is beyond the minimum. */
    private static final int AGENDA_TAIL_PADDING_DAYS = 14;
    /** Hard cap so a multi-year ICS cannot explode the WebView HTML. */
    private static final int AGENDA_MAX_DAYS = 366;

    private static final String CHROME_UA =
            "Mozilla/5.0 (Linux; Android 4.4.2; DMTAB-NV24A-US) "
                    + "AppleWebKit/537.36 (KHTML, like Gecko) "
                    + "Chrome/40.0.2214.109 Safari/537.36";

    private static final long REFRESH_MS = 6L * 60L * 60L * 1000L;
    private static final long PAGE_WAIT_MS = 1500L;
    /** Fast retries after boot/DNS blips (healthy refresh stays at REFRESH_MS). */
    private static final long[] RETRY_BACKOFF_MS = {
            15L * 1000L,
            30L * 1000L,
            60L * 1000L,
            2L * 60L * 1000L
    };
    private static final String ICS_CACHE_FILE = "last-good.ics";

    private WebView webView;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean pageReady;
    private int retryAttempt;
    private MediaPlayer chimePlayer;
    private long lastChimeAtMs;
    private double weatherLat = DEFAULT_LAT;
    private double weatherLon = DEFAULT_LON;
    private String weatherLabel = DEFAULT_LOCATION_LABEL;
    private String weatherZip = "";
    private String weatherStatusMessage = "";
    private final Runnable refreshRunnable = new Runnable() {
        @Override
        public void run() {
            loadCalendar();
            handler.postDelayed(this, REFRESH_MS);
        }
    };
    private final Runnable retryRunnable = new Runnable() {
        @Override
        public void run() {
            loadCalendar();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Tls12SocketFactory.installDefault();
        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON);
        applyImmersive();
        loadWeatherPrefs();

        webView = new WebView(this);
        webView.setBackgroundColor(Color.parseColor("#1a2332"));
        // Tegra / KitKat WebView often hits "nativeOnDraw failed; clearing to background"
        // with hardware layers — software layer keeps the calendar visible.
        webView.setLayerType(View.LAYER_TYPE_SOFTWARE, null);

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setLoadWithOverviewMode(true);
        settings.setUseWideViewPort(true);
        settings.setBuiltInZoomControls(false);
        settings.setDisplayZoomControls(false);
        settings.setSupportZoom(false);
        settings.setCacheMode(WebSettings.LOAD_NO_CACHE);
        settings.setUserAgentString(CHROME_UA);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN) {
            settings.setAllowFileAccessFromFileURLs(true);
            settings.setAllowUniversalAccessFromFileURLs(true);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
            WebView.setWebContentsDebuggingEnabled(true);
        }

        webView.clearCache(true);
        webView.clearHistory();
        webView.clearFormData();

        webView.setWebChromeClient(new WebChromeClient());
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                pageReady = true;
                applyImmersive();
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                return true;
            }
        });
        webView.addJavascriptInterface(new WeatherBridge(), "Kiosk");

        setContentView(webView);
        showStatusHtml("Family Calendar", "Loading calendar…", false);
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                loadCalendar();
            }
        }, PAGE_WAIT_MS);
        handler.postDelayed(refreshRunnable, REFRESH_MS);
    }

    private void loadCalendar() {
        pageReady = false;
        new Thread(new Runnable() {
            @Override
            public void run() {
                Weather weather = null;
                Exception calendarError = null;
                String html = null;
                boolean usedCache = false;
                long nextRetryMs = 0L;
                try {
                    String ics;
                    try {
                        ics = unfoldIcs(fetchText(ICS_URL, "text/calendar, text/plain, */*"));
                        saveIcsCache(ics);
                    } catch (Exception fetchErr) {
                        String cached = readIcsCache();
                        if (cached == null || cached.length() == 0) {
                            throw fetchErr;
                        }
                        ics = cached;
                        usedCache = true;
                        calendarError = fetchErr;
                    }
                    List<CalEvent> events = parseIcs(ics);
                    try {
                        // Wall kiosk: Nashville default or persisted ZIP → lat/lon (not device GPS).
                        weather = fetchWeather(weatherLat, weatherLon, weatherLabel);
                    } catch (Exception weatherErr) {
                        weather = Weather.unavailable(weatherErr, weatherLabel);
                    }
                    String banner = null;
                    if (usedCache) {
                        nextRetryMs = peekRetryDelayMs();
                        banner = "Offline: using last saved calendar. "
                                + friendlyNetworkHint(calendarError)
                                + " Retrying in " + (nextRetryMs / 1000L) + "s…";
                    }
                    html = renderWeekHtml(events, weather, banner);
                    if (!usedCache) {
                        calendarError = null;
                    }
                } catch (Exception e) {
                    calendarError = e;
                    nextRetryMs = peekRetryDelayMs();
                }

                final Exception err = calendarError;
                final String outHtml = html;
                final boolean fromCache = usedCache;
                final long retryInMs = nextRetryMs;
                handler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (outHtml == null) {
                            showStatusHtml(
                                    "Calendar offline",
                                    escape(friendlyNetworkHint(err))
                                            + "<br/><br/>Will retry in "
                                            + (retryInMs / 1000L)
                                            + "s. Check Wi‑Fi / DNS if this keeps happening.",
                                    true);
                            scheduleRetry();
                            return;
                        }
                        try {
                            File out = writeHtmlFile(outHtml);
                            webView.clearCache(true);
                            // Cache-bust so KitKat WebView remounts CSS animations after ZIP/refresh.
                            String bust = "file://" + out.getAbsolutePath()
                                    + "?t=" + System.currentTimeMillis();
                            webView.loadUrl(bust);
                            handler.postDelayed(new Runnable() {
                                @Override
                                public void run() {
                                    if (!pageReady && webView != null) {
                                        webView.reload();
                                    }
                                    applyImmersive();
                                }
                            }, PAGE_WAIT_MS);
                            if (fromCache) {
                                scheduleRetry();
                            } else {
                                clearRetry();
                                // Live ICS refresh succeeded (incl. recovery after offline retry).
                                playKioskChime();
                            }
                        } catch (Exception writeErr) {
                            showStatusHtml(
                                    "Calendar load failed",
                                    escape(String.valueOf(writeErr)),
                                    true);
                            scheduleRetry();
                        }
                    }
                });
            }
        }).start();
    }

    private long peekRetryDelayMs() {
        int idx = retryAttempt;
        if (idx >= RETRY_BACKOFF_MS.length) {
            idx = RETRY_BACKOFF_MS.length - 1;
        }
        return RETRY_BACKOFF_MS[idx];
    }

    private void scheduleRetry() {
        handler.removeCallbacks(retryRunnable);
        long delay = peekRetryDelayMs();
        if (retryAttempt < RETRY_BACKOFF_MS.length - 1) {
            retryAttempt++;
        }
        handler.postDelayed(retryRunnable, delay);
    }

    private void clearRetry() {
        handler.removeCallbacks(retryRunnable);
        retryAttempt = 0;
    }

    /** Quiet soft chime for ZIP set / successful calendar refresh (KitKat MediaPlayer). */
    private void playKioskChime() {
        long now = System.currentTimeMillis();
        if (now - lastChimeAtMs < 900L) {
            return;
        }
        lastChimeAtMs = now;
        try {
            if (chimePlayer != null) {
                try {
                    chimePlayer.release();
                } catch (Exception ignored) {
                    // best-effort
                }
                chimePlayer = null;
            }
            MediaPlayer player = MediaPlayer.create(this, R.raw.kiosk_chime);
            if (player == null) {
                return;
            }
            chimePlayer = player;
            player.setVolume(0.28f, 0.28f);
            player.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                @Override
                public void onCompletion(MediaPlayer mp) {
                    try {
                        mp.release();
                    } catch (Exception ignored) {
                        // best-effort
                    }
                    if (chimePlayer == mp) {
                        chimePlayer = null;
                    }
                }
            });
            player.start();
        } catch (Exception ignored) {
            // Audio is optional; never fail the kiosk UI for a chime.
        }
    }

    private File icsCacheFile() {
        return new File(getFilesDir(), ICS_CACHE_FILE);
    }

    private void saveIcsCache(String ics) {
        try {
            OutputStreamWriter writer = new OutputStreamWriter(
                    new FileOutputStream(icsCacheFile()), "UTF-8");
            writer.write(ics);
            writer.close();
        } catch (Exception ignored) {
            // Cache is best-effort; live fetch already succeeded.
        }
    }

    private String readIcsCache() {
        File file = icsCacheFile();
        if (!file.exists() || file.length() == 0) {
            return null;
        }
        try {
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(new FileInputStream(file), "UTF-8"));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                sb.append(line).append('\n');
            }
            reader.close();
            return sb.toString();
        } catch (Exception e) {
            return null;
        }
    }

    private static String friendlyNetworkHint(Exception err) {
        if (err == null) {
            return "Network unavailable.";
        }
        Throwable t = err;
        while (t.getCause() != null && t.getCause() != t) {
            t = t.getCause();
        }
        if (t instanceof UnknownHostException
                || String.valueOf(err).contains("UnknownHostException")
                || String.valueOf(err).contains("Unable to resolve host")) {
            return "DNS failed (could not resolve calendar.google.com). "
                    + "Guest Wi‑Fi often needs working router DNS or public DNS.";
        }
        String msg = err.getMessage();
        if (msg != null && msg.length() > 0) {
            return msg;
        }
        return String.valueOf(err);
    }

    private void loadWeatherPrefs() {
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        weatherZip = prefs.getString(PREF_WEATHER_ZIP, "");
        if (weatherZip == null) {
            weatherZip = "";
        }
        if (weatherZip.length() == 5 && prefs.contains(PREF_WEATHER_LAT)) {
            weatherLat = Double.longBitsToDouble(
                    prefs.getLong(PREF_WEATHER_LAT, Double.doubleToLongBits(DEFAULT_LAT)));
            weatherLon = Double.longBitsToDouble(
                    prefs.getLong(PREF_WEATHER_LON, Double.doubleToLongBits(DEFAULT_LON)));
            String label = prefs.getString(PREF_WEATHER_LABEL, DEFAULT_LOCATION_LABEL);
            weatherLabel = label != null && label.length() > 0 ? label : DEFAULT_LOCATION_LABEL;
        } else {
            weatherLat = DEFAULT_LAT;
            weatherLon = DEFAULT_LON;
            weatherLabel = DEFAULT_LOCATION_LABEL;
            weatherZip = "";
        }
    }

    private void saveWeatherPrefs(String zip, double lat, double lon, String label) {
        weatherZip = zip != null ? zip : "";
        weatherLat = lat;
        weatherLon = lon;
        weatherLabel = label != null && label.length() > 0 ? label : DEFAULT_LOCATION_LABEL;
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .edit()
                .putString(PREF_WEATHER_ZIP, weatherZip)
                .putLong(PREF_WEATHER_LAT, Double.doubleToLongBits(weatherLat))
                .putLong(PREF_WEATHER_LON, Double.doubleToLongBits(weatherLon))
                .putString(PREF_WEATHER_LABEL, weatherLabel)
                .commit();
    }

    /**
     * US ZIP → lat/lon via zippopotam.us over HTTP (KitKat-safe; no TLS).
     * Open-Meteo geocoding HTTP is a fallback.
     */
    private GeoResult geocodeUsZip(String zip) throws Exception {
        if (zip == null) {
            throw new Exception("ZIP required");
        }
        String digits = zip.replaceAll("[^0-9]", "");
        if (digits.length() != 5) {
            throw new Exception("Enter a 5-digit US ZIP");
        }
        try {
            String json = fetchText(
                    "http://api.zippopotam.us/us/" + digits,
                    "application/json");
            String place = extractJsonString(json, "place name");
            String state = extractJsonString(json, "state abbreviation");
            double lat = extractDouble(json, "\"latitude\":\\s*\"([0-9.+-]+)\"");
            double lon = extractDouble(json, "\"longitude\":\\s*\"([0-9.+-]+)\"");
            String label = place;
            if (state != null && state.length() > 0) {
                label = place + ", " + state;
            }
            return new GeoResult(digits, lat, lon, label);
        } catch (Exception zippoErr) {
            // Fallback: Open-Meteo geocoding accepts ZIP-like names over HTTP.
            String json = fetchText(
                    "http://geocoding-api.open-meteo.com/v1/search?name="
                            + digits
                            + "&count=1&countryCode=US&format=json",
                    "application/json");
            if (json.indexOf("\"results\"") < 0 || json.indexOf("\"latitude\"") < 0) {
                throw new Exception("ZIP not found (" + digits + ")");
            }
            double lat = extractDouble(json, "\"latitude\":([0-9.+-]+)");
            double lon = extractDouble(json, "\"longitude\":([0-9.+-]+)");
            String name = extractJsonString(json, "name");
            String admin = null;
            try {
                admin = extractJsonString(json, "admin1");
            } catch (Exception ignored) {
                // optional
            }
            String label = name != null ? name : ("ZIP " + digits);
            if (admin != null && admin.length() > 0) {
                // Prefer short state if present as "Tennessee" → still fine for kiosk.
                label = name + ", " + abbreviateUsState(admin);
            }
            return new GeoResult(digits, lat, lon, label);
        }
    }

    private static String abbreviateUsState(String admin1) {
        if ("Tennessee".equalsIgnoreCase(admin1)) {
            return "TN";
        }
        return admin1;
    }

    private static String extractJsonString(String json, String key) throws Exception {
        Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\"([^\"]+)\"").matcher(json);
        if (!m.find()) {
            throw new Exception("Missing string " + key);
        }
        return m.group(1);
    }

    private Weather fetchWeather(double lat, double lon, String locationLabel) throws Exception {
        // KitKat stock SSL cannot handshake with modern HTTPS CDNs.
        // Open-Meteo still serves the forecast API over cleartext HTTP.
        String url = "http://api.open-meteo.com/v1/forecast"
                + "?latitude=" + lat
                + "&longitude=" + lon
                + "&current=temperature_2m,weather_code,wind_speed_10m"
                + "&daily=weather_code,temperature_2m_max,temperature_2m_min,wind_speed_10m_max"
                + "&temperature_unit=fahrenheit"
                + "&wind_speed_unit=mph"
                + "&timezone=America%2FChicago"
                + "&forecast_days=7";
        String json = fetchText(url, "application/json");
        Weather w = new Weather();
        w.lat = lat;
        w.lon = lon;
        w.locationLabel = locationLabel != null ? locationLabel : DEFAULT_LOCATION_LABEL;
        w.tempF = extractDouble(json, "\"temperature_2m\":([0-9.+-]+)");
        // First weather_code / wind_speed_10m in the payload are under "current".
        w.weatherCode = (int) extractDouble(json, "\"weather_code\":([0-9]+)");
        w.condition = weatherCodeLabel(w.weatherCode);
        try {
            w.windMph = extractDouble(json, "\"wind_speed_10m\":([0-9.+-]+)");
            w.hasWind = true;
        } catch (Exception ignored) {
            w.hasWind = false;
        }
        w.daily = parseDailyForecast(json);
        if (w.daily.length > 0) {
            w.highF = w.daily[0].highF;
            w.lowF = w.daily[0].lowF;
            if (!w.hasWind && w.daily[0].hasWind) {
                w.windMph = w.daily[0].windMph;
                w.hasWind = true;
            }
        } else {
            w.highF = extractDouble(json, "\"temperature_2m_max\":\\[([0-9.+-]+)");
            w.lowF = extractDouble(json, "\"temperature_2m_min\":\\[([0-9.+-]+)");
        }
        w.ok = true;
        return w;
    }

    private static DayForecast[] parseDailyForecast(String json) throws Exception {
        int dailyIdx = json.indexOf("\"daily\"");
        if (dailyIdx < 0) {
            return new DayForecast[0];
        }
        String daily = json.substring(dailyIdx);
        String[] dates = extractStringArray(daily, "time");
        double[] codes = extractNumberArray(daily, "weather_code");
        double[] highs = extractNumberArray(daily, "temperature_2m_max");
        double[] lows = extractNumberArray(daily, "temperature_2m_min");
        double[] winds = new double[0];
        boolean hasWinds = false;
        try {
            winds = extractNumberArray(daily, "wind_speed_10m_max");
            hasWinds = true;
        } catch (Exception ignored) {
            // older cached payloads / API without wind
        }
        int n = Math.min(dates.length, Math.min(codes.length, Math.min(highs.length, lows.length)));
        if (hasWinds) {
            n = Math.min(n, winds.length);
        }
        DayForecast[] out = new DayForecast[n];
        for (int i = 0; i < n; i++) {
            DayForecast d = new DayForecast();
            d.dateKey = dates[i];
            d.weatherCode = (int) codes[i];
            d.highF = highs[i];
            d.lowF = lows[i];
            if (hasWinds) {
                d.windMph = winds[i];
                d.hasWind = true;
            }
            d.condition = weatherCodeLabel(d.weatherCode);
            d.icon = weatherCodeIcon(d.weatherCode);
            out[i] = d;
        }
        return out;
    }

    private static String[] extractStringArray(String json, String key) throws Exception {
        Matcher m = Pattern.compile("\"" + key + "\":\\[([^\\]]*)]").matcher(json);
        if (!m.find()) {
            throw new Exception("Missing string array " + key);
        }
        String raw = m.group(1).trim();
        if (raw.length() == 0) {
            return new String[0];
        }
        String[] parts = raw.split(",");
        String[] out = new String[parts.length];
        for (int i = 0; i < parts.length; i++) {
            out[i] = parts[i].trim().replace("\"", "");
        }
        return out;
    }

    private static double[] extractNumberArray(String json, String key) throws Exception {
        Matcher m = Pattern.compile("\"" + key + "\":\\[([^\\]]*)]").matcher(json);
        if (!m.find()) {
            throw new Exception("Missing number array " + key);
        }
        String raw = m.group(1).trim();
        if (raw.length() == 0) {
            return new double[0];
        }
        String[] parts = raw.split(",");
        double[] out = new double[parts.length];
        for (int i = 0; i < parts.length; i++) {
            out[i] = Double.parseDouble(parts[i].trim());
        }
        return out;
    }

    private static double extractDouble(String json, String regex) throws Exception {
        Matcher m = Pattern.compile(regex).matcher(json);
        if (!m.find()) {
            throw new Exception("Missing field matching " + regex);
        }
        return Double.parseDouble(m.group(1));
    }

    private static String weatherCodeLabel(int code) {
        if (code == 0) {
            return "Clear";
        }
        if (code == 1) {
            return "Mostly clear";
        }
        if (code == 2) {
            return "Partly cloudy";
        }
        if (code == 3) {
            return "Overcast";
        }
        if (code == 45 || code == 48) {
            return "Fog";
        }
        if (code >= 51 && code <= 57) {
            return "Drizzle";
        }
        if (code >= 61 && code <= 67) {
            return "Rain";
        }
        if (code >= 71 && code <= 77) {
            return "Snow";
        }
        if (code >= 80 && code <= 82) {
            return "Showers";
        }
        if (code == 85 || code == 86) {
            return "Snow showers";
        }
        if (code >= 95 && code <= 99) {
            return "Thunderstorm";
        }
        return "Weather";
    }

    /** Compact BMP glyphs that render on KitKat WebView (avoid color emoji). */
    private static String weatherCodeIcon(int code) {
        if (code == 0 || code == 1) {
            return "&#9728;"; // ☀
        }
        if (code == 2) {
            return "&#9925;"; // ⛅
        }
        if (code == 3) {
            return "&#9729;"; // ☁
        }
        if (code == 45 || code == 48) {
            return "&#9776;"; // ☰ fog-ish
        }
        if (code >= 51 && code <= 67) {
            return "&#9748;"; // ☂
        }
        if (code >= 71 && code <= 77) {
            return "&#10052;"; // ❄
        }
        if (code >= 80 && code <= 82) {
            return "&#9748;"; // ☂
        }
        if (code == 85 || code == 86) {
            return "&#10052;"; // ❄
        }
        if (code >= 95 && code <= 99) {
            return "&#9889;"; // ⚡
        }
        return "&#9729;";
    }

    /**
     * Open-Meteo WMO weather codes → a few overlay states for CSS motion.
     * Kept coarse so the kiosk stays readable on KitKat WebView.
     */
    private static String weatherStateClass(int code) {
        if (code == 0 || code == 1) {
            return "wx-clear";
        }
        if (code == 2 || code == 3) {
            return "wx-cloudy";
        }
        if (code == 45 || code == 48) {
            return "wx-fog";
        }
        if (code >= 51 && code <= 57) {
            return "wx-drizzle";
        }
        if ((code >= 61 && code <= 67) || (code >= 80 && code <= 82)) {
            return "wx-rain";
        }
        if ((code >= 71 && code <= 77) || code == 85 || code == 86) {
            return "wx-snow";
        }
        if (code >= 95 && code <= 99) {
            return "wx-thunder";
        }
        return "wx-cloudy";
    }

    /** Lightweight CSS overlays for Today/Tomorrow panes (KitKat-safe). */
    private static String weatherOverlayMarkup(String state) {
        if ("wx-clear".equals(state)) {
            return "<div class='wx-ov' aria-hidden='true'><span class='sun'></span>"
                    + "<span class='ray r1'></span><span class='ray r2'></span>"
                    + "<span class='ray r3'></span></div>";
        }
        if ("wx-cloudy".equals(state)) {
            // Paired clouds (c1/c1b, c2/c2b) staggered by half-period for a seamless drift loop.
            return "<div class='wx-ov' aria-hidden='true'><span class='cloud c1'></span>"
                    + "<span class='cloud c1b'></span><span class='cloud c2'></span>"
                    + "<span class='cloud c2b'></span></div>";
        }
        if ("wx-fog".equals(state)) {
            return "<div class='wx-ov' aria-hidden='true'><span class='fog f1'></span>"
                    + "<span class='fog f2'></span><span class='fog f3'></span></div>";
        }
        if ("wx-drizzle".equals(state)) {
            return "<div class='wx-ov' aria-hidden='true'><span class='drop d1'></span>"
                    + "<span class='drop d2'></span><span class='drop d3'></span></div>";
        }
        if ("wx-rain".equals(state)) {
            // Four drops (not six): fewer timelines = stabler on KitKat software WebView.
            return "<div class='wx-ov' aria-hidden='true'><span class='drop d1'></span>"
                    + "<span class='drop d2'></span><span class='drop d3'></span>"
                    + "<span class='drop d4'></span></div>";
        }
        if ("wx-snow".equals(state)) {
            return "<div class='wx-ov' aria-hidden='true'><span class='flake f1'></span>"
                    + "<span class='flake f2'></span><span class='flake f3'></span>"
                    + "<span class='flake f4'></span></div>";
        }
        if ("wx-thunder".equals(state)) {
            return "<div class='wx-ov' aria-hidden='true'><span class='flash'></span>"
                    + "<span class='drop d1'></span><span class='drop d2'></span>"
                    + "<span class='drop d3'></span></div>";
        }
        return "<div class='wx-ov' aria-hidden='true'></div>";
    }

    private static DayForecast findDaily(Weather weather, Calendar day, TimeZone tz) {
        if (weather == null || weather.daily == null) {
            return null;
        }
        SimpleDateFormat keyFmt = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
        keyFmt.setTimeZone(tz);
        String key = keyFmt.format(day.getTime());
        for (int i = 0; i < weather.daily.length; i++) {
            if (key.equals(weather.daily[i].dateKey)) {
                return weather.daily[i];
            }
        }
        return null;
    }

    private File writeHtmlFile(String html) throws Exception {
        File dir = getCacheDir();
        File out = new File(dir, "week.html");
        OutputStreamWriter writer = new OutputStreamWriter(
                new FileOutputStream(out), "UTF-8");
        writer.write(html);
        writer.close();
        return out;
    }

    private void showStatusHtml(String title, String body, boolean error) {
        String color = error ? "#ff8a80" : "#e8eef5";
        String html = "<!DOCTYPE html><html><head><meta charset='utf-8'/>"
                + "<meta name='viewport' content='width=device-width, initial-scale=1'/>"
                + "<style>html,body{margin:0;padding:32px;background:#1a2332;color:"
                + color + ";font-family:sans-serif;}h1{font-size:28px;}"
                + "p,pre{font-size:18px;line-height:1.4;white-space:pre-wrap;}</style>"
                + "</head><body><h1>" + escape(title) + "</h1><p>"
                + body + "</p></body></html>";
        try {
            File out = writeHtmlFile(html);
            webView.loadUrl("file://" + out.getAbsolutePath());
        } catch (Exception e) {
            webView.loadDataWithBaseURL(
                    "file:///android_asset/",
                    html,
                    "text/html",
                    "UTF-8",
                    null);
        }
    }

    private static String fetchText(String urlStr, String accept) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        if (conn instanceof HttpsURLConnection) {
            // Ensure this connection uses the TLS 1.2-enabled factory (KitKat).
            ((HttpsURLConnection) conn).setSSLSocketFactory(
                    HttpsURLConnection.getDefaultSSLSocketFactory());
        }
        conn.setConnectTimeout(20000);
        conn.setReadTimeout(30000);
        conn.setInstanceFollowRedirects(true);
        conn.setRequestProperty("User-Agent", CHROME_UA);
        conn.setRequestProperty("Accept", accept);
        int code = conn.getResponseCode();
        if (code >= 400) {
            throw new Exception("HTTP " + code + " for " + urlStr);
        }
        BufferedReader reader = new BufferedReader(
                new InputStreamReader(conn.getInputStream(), "UTF-8"));
        StringBuilder sb = new StringBuilder();
        String line;
        while ((line = reader.readLine()) != null) {
            sb.append(line).append('\n');
        }
        reader.close();
        conn.disconnect();
        return sb.toString();
    }

    /** RFC 5545 line unfolding. */
    private static String unfoldIcs(String raw) {
        return raw.replaceAll("\r\n[ \t]", "").replaceAll("\n[ \t]", "");
    }

    private static List<CalEvent> parseIcs(String ics) {
        List<CalEvent> out = new ArrayList<CalEvent>();
        String[] blocks = ics.split("BEGIN:VEVENT");
        for (int i = 1; i < blocks.length; i++) {
            String block = blocks[i];
            int end = block.indexOf("END:VEVENT");
            if (end >= 0) {
                block = block.substring(0, end);
            }
            String summary = findField(block, "SUMMARY");
            String dtStart = findField(block, "DTSTART");
            String dtEnd = findField(block, "DTEND");
            if (dtStart == null) {
                continue;
            }
            CalEvent ev = new CalEvent();
            ev.title = summary != null ? unescapeIcs(summary) : "(no title)";
            ev.start = parseIcsDate(dtStart);
            ev.end = dtEnd != null ? parseIcsDate(dtEnd) : null;
            ev.allDay = dtStart.length() == 8 || dtStart.contains("VALUE=DATE");
            if (ev.start != null) {
                out.add(ev);
            }
        }
        Collections.sort(out, new Comparator<CalEvent>() {
            @Override
            public int compare(CalEvent a, CalEvent b) {
                return a.start.compareTo(b.start);
            }
        });
        return out;
    }

    private static String findField(String block, String name) {
        Pattern p = Pattern.compile("(?m)^" + name + "(?:;[^:]*)?:(.*)$");
        Matcher m = p.matcher(block);
        if (m.find()) {
            return m.group(1).trim();
        }
        return null;
    }

    private static String unescapeIcs(String s) {
        return s.replace("\\n", " ")
                .replace("\\,", ",")
                .replace("\\;", ";")
                .replace("\\\\", "\\");
    }

    private static Date parseIcsDate(String raw) {
        try {
            String value = raw;
            TimeZone tz = TimeZone.getTimeZone("America/Chicago");
            int colon = value.lastIndexOf(':');
            if (colon >= 0) {
                String params = value.substring(0, colon);
                value = value.substring(colon + 1);
                Matcher tzid = Pattern.compile("TZID=([^;:]+)").matcher(params);
                if (tzid.find()) {
                    tz = TimeZone.getTimeZone(tzid.group(1));
                }
            }
            boolean utc = raw.endsWith("Z") || value.endsWith("Z");
            value = value.replace("Z", "");
            SimpleDateFormat fmt;
            if (value.length() == 8) {
                fmt = new SimpleDateFormat("yyyyMMdd", Locale.US);
            } else {
                fmt = new SimpleDateFormat("yyyyMMdd'T'HHmmss", Locale.US);
            }
            if (utc) {
                fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
            } else {
                fmt.setTimeZone(tz);
            }
            int len = Math.min(value.length(), value.length() >= 15 ? 15 : value.length());
            return fmt.parse(value.substring(0, len));
        } catch (Exception e) {
            return null;
        }
    }

    private String renderWeekHtml(List<CalEvent> events, Weather weather) {
        return renderWeekHtml(events, weather, null);
    }

    private String renderWeekHtml(List<CalEvent> events, Weather weather, String offlineBanner) {
        TimeZone chicago = TimeZone.getTimeZone("America/Chicago");
        Calendar now = Calendar.getInstance(chicago);

        Calendar rangeStart = (Calendar) now.clone();
        rangeStart.set(Calendar.HOUR_OF_DAY, 0);
        rangeStart.set(Calendar.MINUTE, 0);
        rangeStart.set(Calendar.SECOND, 0);
        rangeStart.set(Calendar.MILLISECOND, 0);

        SimpleDateFormat dayFmt = new SimpleDateFormat("EEEE M/d", Locale.US);
        dayFmt.setTimeZone(chicago);
        SimpleDateFormat timeFmt = new SimpleDateFormat("h:mm a", Locale.US);
        timeFmt.setTimeZone(chicago);
        SimpleDateFormat stampFmt = new SimpleDateFormat("MMM d, yyyy h:mm a z", Locale.US);
        stampFmt.setTimeZone(chicago);

        int dayCount = agendaDayCount(events, rangeStart);
        Calendar rangeEnd = (Calendar) rangeStart.clone();
        rangeEnd.add(Calendar.DAY_OF_MONTH, dayCount - 1);

        StringBuilder sb = new StringBuilder();
        sb.append("<!DOCTYPE html><html><head><meta charset='utf-8'/>");
        sb.append("<meta name='viewport' content='width=device-width, initial-scale=1'/>");
        sb.append("<style>");
        // Calendar scrolls; weather stays pinned at bottom (KitKat table + overflow).
        sb.append("html,body{margin:0;padding:0;height:100%;overflow:hidden;background:#1a2332;");
        sb.append("color:#e8eef5;font-family:sans-serif;}");
        sb.append(".wrap{display:table;width:100%;height:100%;table-layout:fixed;}");
        sb.append(".main{display:table-row;height:100%;}");
        sb.append(".main-inner{display:table-cell;vertical-align:top;height:100%;}");
        sb.append(".cal-scroll{height:100%;overflow-y:auto;overflow-x:hidden;");
        sb.append("-webkit-overflow-scrolling:touch;}");
        sb.append(".weather{display:table-row;}");
        // Extra bottom pad (~one day-row) lifts ZIP/Today/Tomorrow so the soft
        // keyboard does not cover the ZIP field on Nabi.
        sb.append(".weather-inner{display:table-cell;vertical-align:top;");
        sb.append("border-top:1px solid #2a3540;background:#152032;padding:28px 28px 112px;}");
        sb.append("h1{font-size:32px;margin:20px 20px 6px;font-weight:600;}");
        sb.append(".offline-banner{margin:0 20px 12px;padding:10px 12px;border-radius:6px;");
        sb.append("background:#3a2a1a;color:#ffcc80;font-size:15px;line-height:1.35;}");
        sb.append(".meta{margin:0 20px 16px;opacity:.7;font-size:15px;}");
        sb.append(".days{padding-bottom:4px;}");
        sb.append(".day{padding:12px 20px;border-top:1px solid #2a3540;}");
        sb.append(".day.today{background:#243552;}");
        sb.append(".day-head{display:table;width:100%;margin:0 0 8px;}");
        sb.append(".day-head h3{display:table-cell;vertical-align:middle;margin:0;");
        sb.append("font-size:18px;color:#8ab4f8;}");
        sb.append(".day-wx{display:table-cell;vertical-align:middle;text-align:right;");
        sb.append("white-space:nowrap;padding-left:12px;}");
        sb.append(".day-wx .ico-wrap{position:relative;display:inline-block;");
        sb.append("width:28px;height:28px;margin-right:8px;vertical-align:middle;");
        sb.append("overflow:hidden;}");
        sb.append(".day-wx .ico{position:relative;z-index:1;font-size:22px;color:#e8eef5;");
        sb.append("line-height:28px;}");
        sb.append(".day-wx .hl{font-size:14px;opacity:.75;vertical-align:middle;}");
        sb.append(".day-wx .wx-ov{position:absolute;left:0;top:0;right:0;bottom:0;");
        sb.append("z-index:0;overflow:hidden;opacity:.55;");
        sb.append("-webkit-transform:translateZ(0);transform:translateZ(0);}");
        sb.append(".ev{background:#2c3e55;border-radius:10px;padding:10px 12px;margin:0 0 8px;}");
        sb.append(".ev .t{font-size:13px;color:#9aa0a6;margin-bottom:4px;}");
        sb.append(".ev .s{font-size:16px;line-height:1.3;}");
        sb.append(".empty{opacity:.45;font-size:14px;}");
        // Match Family Calendar h1: same size/weight/typeface (not the small uppercase label).
        sb.append(".weather .head{display:table;width:100%;table-layout:fixed;margin:0 0 10px;}");
        sb.append(".weather .label{display:table-cell;vertical-align:middle;font-size:32px;");
        sb.append("margin:0;font-weight:600;color:#e8eef5;letter-spacing:normal;text-transform:none;}");
        sb.append(".weather .zip-form{display:table-cell;vertical-align:middle;text-align:right;");
        sb.append("white-space:nowrap;padding-left:16px;}");
        sb.append(".weather .zip-form input{width:78px;font-size:16px;padding:8px 10px;");
        sb.append("border:1px solid #3a4a5c;border-radius:8px;background:#1a2332;color:#e8eef5;}");
        sb.append(".weather .zip-form button{font-size:16px;padding:8px 14px;margin-left:6px;");
        sb.append("border:0;border-radius:8px;background:#2c3e55;color:#e8eef5;}");
        sb.append(".weather .loc{font-size:15px;opacity:.55;margin:0 0 14px;}");
        sb.append(".weather .zip-msg{font-size:14px;color:#ff8a80;margin:0 0 12px;}");
        sb.append(".weather .split{display:table;width:100%;table-layout:fixed;}");
        sb.append(".weather .pane{display:table-cell;vertical-align:middle;width:50%;");
        sb.append("padding:8px 16px;position:relative;overflow:hidden;}");
        sb.append(".weather .pane + .pane{border-left:1px solid #2a3540;}");
        sb.append(".weather .pane .when{position:relative;z-index:3;font-size:16px;");
        sb.append("letter-spacing:.04em;text-transform:uppercase;color:#8ab4f8;");
        sb.append("margin:0 0 10px;padding:2px 0;background:#152032;}");
        sb.append(".weather .pane .ico{font-size:36px;margin-right:10px;vertical-align:middle;}");
        sb.append(".weather .pane .temp{font-size:84px;font-weight:600;line-height:1;");
        sb.append("vertical-align:middle;}");
        sb.append(".weather .pane .cond{font-size:26px;margin:12px 0 8px;}");
        sb.append(".weather .pane .hl{font-size:20px;opacity:.85;}");
        sb.append(".weather .pane .wind{font-size:18px;opacity:.75;margin-top:6px;}");
        // Weather-state overlays: KitKat-safe.
        // Rain overlays start below TODAY so a stalled frame cannot park on the label.
        sb.append(".weather .pane .wx-ov{position:absolute;left:0;top:0;right:0;bottom:0;");
        sb.append("z-index:0;overflow:hidden;pointer-events:none;}");
        sb.append(".weather .pane.wx-rain .wx-ov,.weather .pane.wx-drizzle .wx-ov,");
        sb.append(".weather .pane.wx-thunder .wx-ov,.weather .pane.wx-snow .wx-ov{top:38px;}");
        sb.append(".weather .pane .pane-body{position:relative;z-index:2;}");
        sb.append(".wx-ov .sun,.wx-ov .ray,.wx-ov .cloud,.wx-ov .fog,.wx-ov .drop,");
        sb.append(".wx-ov .flake,.wx-ov .flash{position:absolute;display:block;");
        sb.append("-webkit-animation-fill-mode:none;animation-fill-mode:none;");
        sb.append("-webkit-backface-visibility:hidden;backface-visibility:hidden;}");
        // Clear / sun — scale only (fixed opacity)
        sb.append(".wx-clear .wx-ov .sun{left:62%;top:12%;width:42px;height:42px;");
        sb.append("margin-left:-21px;border-radius:50%;background:#f0d080;opacity:.28;");
        sb.append("-webkit-animation:wxSun 5s ease-in-out infinite;");
        sb.append("animation:wxSun 5s ease-in-out infinite;}");
        sb.append(".wx-clear .wx-ov .ray{left:62%;top:12%;width:4px;height:18px;");
        sb.append("margin-left:-2px;background:#f0d080;opacity:.18;");
        sb.append("-webkit-transform-origin:50% 39px;transform-origin:50% 39px;");
        sb.append("-webkit-animation:wxRay 5s ease-in-out infinite;");
        sb.append("animation:wxRay 5s ease-in-out infinite;}");
        sb.append(".wx-clear .wx-ov .r1{-webkit-transform:rotate(0deg);transform:rotate(0deg);}");
        sb.append(".wx-clear .wx-ov .r2{-webkit-transform:rotate(60deg);transform:rotate(60deg);}");
        sb.append(".wx-clear .wx-ov .r3{-webkit-transform:rotate(120deg);transform:rotate(120deg);}");
        // Cloudy — travel far enough to exit, pair staggered by half period (no seam).
        sb.append(".wx-cloudy .wx-ov .cloud{border-radius:40px;background:#9eb4c8;opacity:.16;}");
        sb.append(".wx-cloudy .wx-ov .c1,.wx-cloudy .wx-ov .c1b{left:-50%;top:18%;");
        sb.append("width:52%;height:28px;");
        sb.append("-webkit-animation:wxDrift 16s linear infinite;");
        sb.append("animation:wxDrift 16s linear infinite;}");
        sb.append(".wx-cloudy .wx-ov .c1b{-webkit-animation-delay:-8s;animation-delay:-8s;}");
        sb.append(".wx-cloudy .wx-ov .c2,.wx-cloudy .wx-ov .c2b{left:-40%;top:48%;");
        sb.append("width:62%;height:34px;");
        sb.append("-webkit-animation:wxDrift 22s linear infinite;");
        sb.append("animation:wxDrift 22s linear infinite;}");
        sb.append(".wx-cloudy .wx-ov .c2b{-webkit-animation-delay:-11s;animation-delay:-11s;}");
        // Fog — translate only (fixed opacity)
        sb.append(".wx-fog .wx-ov .fog{left:-15%;height:18px;background:#c5d0dc;");
        sb.append("border-radius:10px;opacity:.14;}");
        sb.append(".wx-fog .wx-ov .f1{top:22%;width:80%;");
        sb.append("-webkit-animation:wxFog 9s ease-in-out infinite;");
        sb.append("animation:wxFog 9s ease-in-out infinite;}");
        sb.append(".wx-fog .wx-ov .f2{top:46%;width:90%;");
        sb.append("-webkit-animation:wxFog 11s ease-in-out infinite;");
        sb.append("animation:wxFog 11s ease-in-out infinite;");
        sb.append("-webkit-animation-delay:-3.5s;animation-delay:-3.5s;}");
        sb.append(".wx-fog .wx-ov .f3{top:68%;width:70%;");
        sb.append("-webkit-animation:wxFog 10s ease-in-out infinite;");
        sb.append("animation:wxFog 10s ease-in-out infinite;");
        sb.append("-webkit-animation-delay:-2s;animation-delay:-2s;}");
        // Rain / drizzle / thunder / snow — discrete falling particles.
        // KitKat rules: (1) duration baked into animation shorthand (not a later rule),
        // (2) transform-only keyframes (never opacity+transform), (3) px travel not %,
        // (4) start above clip rect, (5) fewer particles, (6) remount on load.
        sb.append(".wx-rain .wx-ov .drop,.wx-drizzle .wx-ov .drop,.wx-thunder .wx-ov .drop{");
        sb.append("top:-28px;width:2px;height:18px;background:#8ec7ff;border-radius:1px;");
        sb.append("opacity:.42;}");
        sb.append(".wx-drizzle .wx-ov .drop{width:1px;height:12px;opacity:.32;}");
        sb.append(".wx-thunder .wx-ov .drop{height:16px;opacity:.36;}");
        sb.append(".wx-rain .wx-ov .d1,.wx-drizzle .wx-ov .d1,.wx-thunder .wx-ov .d1{left:18%;");
        sb.append("-webkit-animation:wxFall 2.4s linear infinite;");
        sb.append("animation:wxFall 2.4s linear infinite;}");
        sb.append(".wx-rain .wx-ov .d2,.wx-drizzle .wx-ov .d2,.wx-thunder .wx-ov .d2{left:38%;");
        sb.append("-webkit-animation:wxFall 2.9s linear infinite;");
        sb.append("animation:wxFall 2.9s linear infinite;");
        sb.append("-webkit-animation-delay:-0.7s;animation-delay:-0.7s;}");
        sb.append(".wx-rain .wx-ov .d3,.wx-drizzle .wx-ov .d3,.wx-thunder .wx-ov .d3{left:58%;");
        sb.append("-webkit-animation:wxFall 2.55s linear infinite;");
        sb.append("animation:wxFall 2.55s linear infinite;");
        sb.append("-webkit-animation-delay:-1.3s;animation-delay:-1.3s;}");
        sb.append(".wx-rain .wx-ov .d4{left:78%;");
        sb.append("-webkit-animation:wxFall 3.1s linear infinite;");
        sb.append("animation:wxFall 3.1s linear infinite;");
        sb.append("-webkit-animation-delay:-0.35s;animation-delay:-0.35s;}");
        sb.append(".wx-drizzle .wx-ov .d1{-webkit-animation:wxFall 3.4s linear infinite;");
        sb.append("animation:wxFall 3.4s linear infinite;}");
        sb.append(".wx-drizzle .wx-ov .d2{-webkit-animation:wxFall 3.9s linear infinite;");
        sb.append("animation:wxFall 3.9s linear infinite;");
        sb.append("-webkit-animation-delay:-1s;animation-delay:-1s;}");
        sb.append(".wx-drizzle .wx-ov .d3{-webkit-animation:wxFall 3.6s linear infinite;");
        sb.append("animation:wxFall 3.6s linear infinite;");
        sb.append("-webkit-animation-delay:-1.8s;animation-delay:-1.8s;}");
        sb.append(".wx-snow .wx-ov .flake{top:-20px;width:6px;height:6px;border-radius:50%;");
        sb.append("background:#e8eef5;opacity:.4;}");
        sb.append(".wx-snow .wx-ov .f1{left:16%;");
        sb.append("-webkit-animation:wxSnow 4.2s linear infinite;");
        sb.append("animation:wxSnow 4.2s linear infinite;}");
        sb.append(".wx-snow .wx-ov .f2{left:36%;width:5px;height:5px;");
        sb.append("-webkit-animation:wxSnow 4.8s linear infinite;");
        sb.append("animation:wxSnow 4.8s linear infinite;");
        sb.append("-webkit-animation-delay:-1.1s;animation-delay:-1.1s;}");
        sb.append(".wx-snow .wx-ov .f3{left:56%;width:7px;height:7px;");
        sb.append("-webkit-animation:wxSnow 4.5s linear infinite;");
        sb.append("animation:wxSnow 4.5s linear infinite;");
        sb.append("-webkit-animation-delay:-2s;animation-delay:-2s;}");
        sb.append(".wx-snow .wx-ov .f4{left:76%;");
        sb.append("-webkit-animation:wxSnow 5s linear infinite;");
        sb.append("animation:wxSnow 5s linear infinite;");
        sb.append("-webkit-animation-delay:-0.6s;animation-delay:-0.6s;}");
        // Thunder flash — opacity only (single property); drops are separate.
        sb.append(".wx-thunder .wx-ov .flash{left:0;top:0;right:0;bottom:0;");
        sb.append("background:#dce9ff;opacity:0;");
        sb.append("-webkit-animation:wxFlash 4.5s ease-in-out infinite;");
        sb.append("animation:wxFlash 4.5s ease-in-out infinite;}");
        // Day-row icons: quieter + smaller particles
        sb.append(".day-wx.wx-clear .wx-ov .sun{left:50%;top:50%;width:14px;height:14px;");
        sb.append("margin:-7px 0 0 -7px;border-radius:50%;background:#f0d080;opacity:.35;");
        sb.append("-webkit-animation:wxSun 5s ease-in-out infinite;");
        sb.append("animation:wxSun 5s ease-in-out infinite;}");
        sb.append(".day-wx.wx-clear .wx-ov .ray{display:none;}");
        sb.append(".day-wx.wx-cloudy .wx-ov .cloud{border-radius:10px;background:#9eb4c8;");
        sb.append("opacity:.22;height:8px;}");
        sb.append(".day-wx.wx-cloudy .wx-ov .c1,.day-wx.wx-cloudy .wx-ov .c1b{");
        sb.append("left:-55%;top:30%;width:60%;");
        sb.append("-webkit-animation:wxDrift 14s linear infinite;");
        sb.append("animation:wxDrift 14s linear infinite;}");
        sb.append(".day-wx.wx-cloudy .wx-ov .c1b{-webkit-animation-delay:-7s;animation-delay:-7s;}");
        sb.append(".day-wx.wx-cloudy .wx-ov .c2,.day-wx.wx-cloudy .wx-ov .c2b{");
        sb.append("left:-45%;top:55%;width:70%;");
        sb.append("-webkit-animation:wxDrift 18s linear infinite;");
        sb.append("animation:wxDrift 18s linear infinite;}");
        sb.append(".day-wx.wx-cloudy .wx-ov .c2b{-webkit-animation-delay:-9s;animation-delay:-9s;}");
        sb.append(".day-wx .wx-ov .drop{top:-10px;width:1px;height:7px;background:#8ec7ff;");
        sb.append("opacity:.45;}");
        sb.append(".day-wx .wx-ov .d1{left:30%;");
        sb.append("-webkit-animation:wxFallDay 2.2s linear infinite;");
        sb.append("animation:wxFallDay 2.2s linear infinite;}");
        sb.append(".day-wx .wx-ov .d2{left:55%;");
        sb.append("-webkit-animation:wxFallDay 2.6s linear infinite;");
        sb.append("animation:wxFallDay 2.6s linear infinite;");
        sb.append("-webkit-animation-delay:-0.8s;animation-delay:-0.8s;}");
        sb.append(".day-wx .wx-ov .d3,.day-wx .wx-ov .d4{display:none;}");
        sb.append(".day-wx.wx-snow .wx-ov .flake{top:-8px;width:3px;height:3px;border-radius:50%;");
        sb.append("background:#e8eef5;opacity:.45;}");
        sb.append(".day-wx.wx-snow .wx-ov .f1{left:28%;");
        sb.append("-webkit-animation:wxSnowDay 3.2s linear infinite;");
        sb.append("animation:wxSnowDay 3.2s linear infinite;}");
        sb.append(".day-wx.wx-snow .wx-ov .f2{left:62%;");
        sb.append("-webkit-animation:wxSnowDay 3.6s linear infinite;");
        sb.append("animation:wxSnowDay 3.6s linear infinite;");
        sb.append("-webkit-animation-delay:-1s;animation-delay:-1s;}");
        sb.append(".day-wx.wx-snow .wx-ov .f3,.day-wx.wx-snow .wx-ov .f4{display:none;}");
        sb.append(".day-wx.wx-fog .wx-ov .fog{left:-20%;height:4px;background:#c5d0dc;");
        sb.append("opacity:.25;border-radius:4px;}");
        sb.append(".day-wx.wx-fog .wx-ov .f1{top:30%;width:70%;");
        sb.append("-webkit-animation:wxFog 8s ease-in-out infinite;");
        sb.append("animation:wxFog 8s ease-in-out infinite;}");
        sb.append(".day-wx.wx-fog .wx-ov .f2{top:55%;width:80%;");
        sb.append("-webkit-animation:wxFog 10s ease-in-out infinite;");
        sb.append("animation:wxFog 10s ease-in-out infinite;");
        sb.append("-webkit-animation-delay:-3s;animation-delay:-3s;}");
        sb.append(".day-wx.wx-fog .wx-ov .f3{display:none;}");
        sb.append(".day-wx.wx-thunder .wx-ov .flash{left:0;top:0;right:0;bottom:0;");
        sb.append("background:#dce9ff;opacity:0;");
        sb.append("-webkit-animation:wxFlash 4.5s ease-in-out infinite;");
        sb.append("animation:wxFlash 4.5s ease-in-out infinite;}");
        // Keyframes: one property each (KitKat software WebView).
        sb.append("@-webkit-keyframes wxSun{0%,100%{-webkit-transform:scale(1);}");
        sb.append("50%{-webkit-transform:scale(1.1);}}");
        sb.append("@keyframes wxSun{0%,100%{transform:scale(1);}50%{transform:scale(1.1);}}");
        sb.append("@-webkit-keyframes wxRay{0%,100%{opacity:.12;}50%{opacity:.26;}}");
        sb.append("@keyframes wxRay{0%,100%{opacity:.12;}50%{opacity:.26;}}");
        // Drift ~3.2× element width so a ~50%-parent cloud fully exits before reset.
        sb.append("@-webkit-keyframes wxDrift{0%{-webkit-transform:translateX(0);}");
        sb.append("100%{-webkit-transform:translateX(320%);}}");
        sb.append("@keyframes wxDrift{0%{transform:translateX(0);}100%{transform:translateX(320%);}}");
        sb.append("@-webkit-keyframes wxFog{0%,100%{-webkit-transform:translateX(0);}");
        sb.append("50%{-webkit-transform:translateX(14%);}}");
        sb.append("@keyframes wxFog{0%,100%{transform:translateX(0);}");
        sb.append("50%{transform:translateX(14%);}}");
        // px travel — % translateY is relative to the drop height on WebKit.
        sb.append("@-webkit-keyframes wxFall{0%{-webkit-transform:translate3d(0,0,0);}");
        sb.append("100%{-webkit-transform:translate3d(0,260px,0);}}");
        sb.append("@keyframes wxFall{0%{transform:translate3d(0,0,0);}");
        sb.append("100%{transform:translate3d(0,260px,0);}}");
        sb.append("@-webkit-keyframes wxFallDay{0%{-webkit-transform:translate3d(0,0,0);}");
        sb.append("100%{-webkit-transform:translate3d(0,40px,0);}}");
        sb.append("@keyframes wxFallDay{0%{transform:translate3d(0,0,0);}");
        sb.append("100%{transform:translate3d(0,40px,0);}}");
        sb.append("@-webkit-keyframes wxSnow{0%{-webkit-transform:translate3d(0,0,0);}");
        sb.append("100%{-webkit-transform:translate3d(10px,260px,0);}}");
        sb.append("@keyframes wxSnow{0%{transform:translate3d(0,0,0);}");
        sb.append("100%{transform:translate3d(10px,260px,0);}}");
        sb.append("@-webkit-keyframes wxSnowDay{0%{-webkit-transform:translate3d(0,0,0);}");
        sb.append("100%{-webkit-transform:translate3d(4px,40px,0);}}");
        sb.append("@keyframes wxSnowDay{0%{transform:translate3d(0,0,0);}");
        sb.append("100%{transform:translate3d(4px,40px,0);}}");
        sb.append("@-webkit-keyframes wxFlash{0%,86%,100%{opacity:0;}88%{opacity:.22;}");
        sb.append("90%{opacity:0;}92%{opacity:.16;}94%{opacity:0;}}");
        sb.append("@keyframes wxFlash{0%,86%,100%{opacity:0;}88%{opacity:.22;}");
        sb.append("90%{opacity:0;}92%{opacity:.16;}94%{opacity:0;}}");
        sb.append("</style>");
        sb.append("<script>");
        sb.append("function applyZip(){");
        sb.append("var el=document.getElementById('zip');");
        sb.append("if(!el||!window.Kiosk){return false;}");
        sb.append("var z=(el.value||'').replace(/\\D/g,'');");
        sb.append("if(z.length!==5){alert('Enter a 5-digit US ZIP');return false;}");
        sb.append("Kiosk.setWeatherZip(z);return false;}");
        sb.append("function pinToday(){var s=document.getElementById('calScroll');");
        sb.append("if(s){s.scrollTop=0;}}");
        sb.append("function kickWxAnim(el){");
        sb.append("if(!el||!el.style){return;}");
        sb.append("el.style.webkitAnimation='none';");
        sb.append("el.style.animation='none';");
        sb.append("el.offsetWidth;");
        sb.append("el.style.webkitAnimation='';");
        sb.append("el.style.animation='';");
        sb.append("}");
        sb.append("function restartWxOverlays(){");
        sb.append("var ovs=document.querySelectorAll('.wx-ov');");
        sb.append("for(var i=0;i<ovs.length;i++){");
        sb.append("var ov=ovs[i],p=ov.parentNode;if(!p){continue;}");
        sb.append("var n=document.createElement('div');");
        sb.append("n.className=ov.className;");
        sb.append("n.setAttribute('aria-hidden','true');");
        sb.append("n.innerHTML=ov.innerHTML;");
        sb.append("p.replaceChild(n,ov);");
        sb.append("kickWxAnim(n);");
        sb.append("var kids=n.querySelectorAll('.drop,.flake,.cloud,.fog,.sun,.ray,.flash');");
        sb.append("for(var k=0;k<kids.length;k++){kickWxAnim(kids[k]);}");
        sb.append("}}");
        sb.append("function onKioskReady(){pinToday();restartWxOverlays();");
        sb.append("if(window.__wxRainKick){clearInterval(window.__wxRainKick);}");
        sb.append("window.__wxRainKick=setInterval(function(){");
        sb.append("var ovs=document.querySelectorAll('.wx-rain .wx-ov,.wx-drizzle .wx-ov,");
        sb.append(".wx-thunder .wx-ov,.wx-snow .wx-ov,.day-wx.wx-rain .wx-ov,");
        sb.append(".day-wx.wx-drizzle .wx-ov,.day-wx.wx-thunder .wx-ov,.day-wx.wx-snow .wx-ov');");
        sb.append("for(var i=0;i<ovs.length;i++){");
        sb.append("var ov=ovs[i],p=ov.parentNode;if(!p){continue;}");
        sb.append("var n=document.createElement('div');");
        sb.append("n.className=ov.className;n.setAttribute('aria-hidden','true');");
        sb.append("n.innerHTML=ov.innerHTML;p.replaceChild(n,ov);");
        sb.append("var kids=n.querySelectorAll('.drop,.flake,.flash');");
        sb.append("for(var k=0;k<kids.length;k++){kickWxAnim(kids[k]);}");
        sb.append("}},10000);}");
        sb.append("</script>");
        sb.append("</head><body onload='onKioskReady()'><div class='wrap'><div class='main'><div class='main-inner'>");
        sb.append("<div class='cal-scroll' id='calScroll'>");
        sb.append("<h1>Family Calendar</h1>");
        if (offlineBanner != null && offlineBanner.length() > 0) {
            sb.append("<div class='offline-banner'>")
                    .append(escape(offlineBanner))
                    .append("</div>");
        }
        sb.append("<div class='meta'>Today + future · ")
                .append(escape(dayFmt.format(rangeStart.getTime())))
                .append(" → ")
                .append(escape(dayFmt.format(rangeEnd.getTime())));
        sb.append(" · America/Chicago · updated ")
                .append(escape(stampFmt.format(new Date())));
        if (offlineBanner != null && offlineBanner.length() > 0) {
            sb.append(" · cached");
        }
        sb.append("</div><div class='days'>");

        // d=0 is always today; never emit rows for days before rangeStart.
        for (int d = 0; d < dayCount; d++) {
            Calendar day = (Calendar) rangeStart.clone();
            day.add(Calendar.DAY_OF_MONTH, d);
            Calendar next = (Calendar) day.clone();
            next.add(Calendar.DAY_OF_MONTH, 1);
            boolean today = sameDay(day, now);
            sb.append("<div class='day").append(today ? " today" : "").append("'");
            if (today) {
                sb.append(" id='today'");
            }
            sb.append(">");
            sb.append("<div class='day-head'><h3>")
                    .append(escape(dayFmt.format(day.getTime())))
                    .append("</h3>");
            DayForecast dayWx = findDaily(weather, day, chicago);
            if (dayWx != null) {
                String dayState = weatherStateClass(dayWx.weatherCode);
                sb.append("<div class='day-wx ").append(dayState).append("'>");
                sb.append("<span class='ico-wrap'>");
                sb.append(weatherOverlayMarkup(dayState));
                sb.append("<span class='ico'>").append(dayWx.icon).append("</span>");
                sb.append("</span><span class='hl'>H ")
                        .append(Math.round(dayWx.highF))
                        .append("° · L ")
                        .append(Math.round(dayWx.lowF))
                        .append("°</span></div>");
            }
            sb.append("</div>");
            boolean any = false;
            for (CalEvent ev : events) {
                if (ev.start == null) {
                    continue;
                }
                Date end = ev.end != null
                        ? ev.end
                        : new Date(ev.start.getTime() + 60L * 60L * 1000L);
                if (ev.start.before(next.getTime()) && end.after(day.getTime())) {
                    any = true;
                    sb.append("<div class='ev'><div class='t'>");
                    if (ev.allDay || isMidnightSpan(ev)) {
                        sb.append("All day");
                    } else {
                        sb.append(escape(timeFmt.format(ev.start)));
                        if (ev.end != null) {
                            sb.append(" – ").append(escape(timeFmt.format(ev.end)));
                        }
                    }
                    sb.append("</div><div class='s'>")
                            .append(escape(ev.title))
                            .append("</div></div>");
                }
            }
            if (!any) {
                sb.append("<div class='empty'>No events</div>");
            }
            sb.append("</div>");
        }
        sb.append("</div></div></div></div>");
        sb.append(renderWeatherHtml(weather));
        sb.append("</div></body></html>");
        return sb.toString();
    }

    /**
     * Day rows from today (inclusive) forward only. Past ICS ends are ignored
     * for length; we never count or render days before {@code rangeStart}.
     */
    private static int agendaDayCount(List<CalEvent> events, Calendar rangeStart) {
        long startMs = rangeStart.getTimeInMillis();
        long lastMs = startMs;
        if (events != null) {
            for (CalEvent ev : events) {
                if (ev == null) {
                    continue;
                }
                Date end = ev.end != null ? ev.end : ev.start;
                if (end == null) {
                    continue;
                }
                long endMs = end.getTime();
                // Skip events that ended before today — they must not pull the
                // window backward or invent pre-today rows.
                if (endMs < startMs) {
                    continue;
                }
                if (endMs > lastMs) {
                    lastMs = endMs;
                }
            }
        }
        long dayMs = 24L * 60L * 60L * 1000L;
        int untilLast = (int) ((lastMs - startMs) / dayMs) + 1 + AGENDA_TAIL_PADDING_DAYS;
        int days = Math.max(AGENDA_MIN_DAYS, untilLast);
        if (days > AGENDA_MAX_DAYS) {
            return AGENDA_MAX_DAYS;
        }
        return days;
    }

    private String renderWeatherHtml(Weather weather) {
        StringBuilder sb = new StringBuilder();
        sb.append("<div class='weather'><div class='weather-inner'>");
        String label = weather != null && weather.locationLabel != null
                ? weather.locationLabel
                : weatherLabel;
        // ZIP sits beside the Local Weather title (not buried under Today/Tomorrow).
        sb.append(renderWeatherHead());
        sb.append("<div class='loc'>")
                .append(escape(label))
                .append(" · Open-Meteo</div>");
        if (weatherStatusMessage != null && weatherStatusMessage.length() > 0) {
            sb.append("<div class='zip-msg'>")
                    .append(escape(weatherStatusMessage))
                    .append("</div>");
        }
        if (weather == null || !weather.ok) {
            String msg = "Unavailable";
            if (weather != null && weather.error != null && weather.error.length() > 0) {
                msg = weather.error.length() > 80
                        ? weather.error.substring(0, 80) + "…"
                        : weather.error;
            }
            sb.append("<div class='pane'><div class='cond'>")
                    .append(escape(msg))
                    .append("</div></div>");
            sb.append("</div></div>");
            return sb.toString();
        }

        DayForecast today = weather.daily != null && weather.daily.length > 0
                ? weather.daily[0] : null;
        DayForecast tomorrow = weather.daily != null && weather.daily.length > 1
                ? weather.daily[1] : null;

        int todayCode = today != null ? today.weatherCode : weather.weatherCode;
        String todayState = weatherStateClass(todayCode);
        String tomorrowState = tomorrow != null
                ? weatherStateClass(tomorrow.weatherCode)
                : "wx-cloudy";

        sb.append("<div class='split'>");
        // Today — current temp + today's condition / H·L + state overlay
        sb.append("<div class='pane ").append(todayState).append("'>");
        sb.append(weatherOverlayMarkup(todayState));
        sb.append("<div class='pane-body'>");
        sb.append("<div class='when'>Today</div>");
        sb.append("<div>");
        if (today != null) {
            sb.append("<span class='ico'>").append(today.icon).append("</span>");
        } else {
            sb.append("<span class='ico'>").append(weatherCodeIcon(weather.weatherCode))
                    .append("</span>");
        }
        sb.append("<span class='temp'>").append(Math.round(weather.tempF)).append("°</span>");
        sb.append("</div>");
        sb.append("<div class='cond'>").append(escape(weather.condition)).append("</div>");
        double todayHigh = today != null ? today.highF : weather.highF;
        double todayLow = today != null ? today.lowF : weather.lowF;
        sb.append("<div class='hl'>H ").append(Math.round(todayHigh))
                .append("° · L ").append(Math.round(todayLow)).append("°</div>");
        // Today: current 10m wind (mph). Fall back to today's daily max if needed.
        boolean todayWindOk = weather.hasWind;
        double todayWind = weather.windMph;
        if (!todayWindOk && today != null && today.hasWind) {
            todayWindOk = true;
            todayWind = today.windMph;
        }
        if (todayWindOk) {
            sb.append("<div class='wind'>Wind ")
                    .append(Math.round(todayWind))
                    .append(" mph</div>");
        }
        sb.append("</div></div>");

        // Tomorrow — use daily high as headline temp (no “current” for future day)
        sb.append("<div class='pane ").append(tomorrowState).append("'>");
        if (tomorrow != null) {
            sb.append(weatherOverlayMarkup(tomorrowState));
            sb.append("<div class='pane-body'>");
            sb.append("<div class='when'>Tomorrow</div>");
            sb.append("<div>");
            sb.append("<span class='ico'>").append(tomorrow.icon).append("</span>");
            sb.append("<span class='temp'>").append(Math.round(tomorrow.highF)).append("°</span>");
            sb.append("</div>");
            sb.append("<div class='cond'>").append(escape(tomorrow.condition)).append("</div>");
            sb.append("<div class='hl'>H ").append(Math.round(tomorrow.highF))
                    .append("° · L ").append(Math.round(tomorrow.lowF)).append("°</div>");
            if (tomorrow.hasWind) {
                sb.append("<div class='wind'>Wind ")
                        .append(Math.round(tomorrow.windMph))
                        .append(" mph</div>");
            }
            sb.append("</div>");
        } else {
            sb.append("<div class='pane-body'>");
            sb.append("<div class='when'>Tomorrow</div>");
            sb.append("<div class='cond'>Forecast unavailable</div>");
            sb.append("</div>");
        }
        sb.append("</div>");

        sb.append("</div>");
        sb.append("</div></div>");
        return sb.toString();
    }

    private String renderWeatherHead() {
        StringBuilder sb = new StringBuilder();
        sb.append("<div class='head'><div class='label'>Local Weather</div>");
        sb.append("<form class='zip-form' onsubmit='return applyZip()'>");
        sb.append("<input id='zip' type='tel' maxlength='5' inputmode='numeric' pattern='[0-9]*'");
        sb.append(" placeholder='ZIP' value='")
                .append(escape(weatherZip))
                .append("'/>");
        sb.append("<button type='submit'>Set</button>");
        sb.append("</form></div>");
        return sb.toString();
    }

    @SuppressWarnings("deprecation")
    private static boolean isMidnightSpan(CalEvent ev) {
        if (ev.start == null) {
            return false;
        }
        boolean startMid = ev.start.getHours() == 0 && ev.start.getMinutes() == 0;
        if (!startMid) {
            return false;
        }
        if (ev.end == null) {
            return true;
        }
        return ev.end.getHours() == 0 && ev.end.getMinutes() == 0;
    }

    private static boolean sameDay(Calendar a, Calendar b) {
        return a.get(Calendar.YEAR) == b.get(Calendar.YEAR)
                && a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR);
    }

    private static String escape(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;");
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            applyImmersive();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
        applyImmersive();
        if (webView != null) {
            webView.onResume();
        }
    }

    @Override
    protected void onPause() {
        if (webView != null) {
            webView.onPause();
        }
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        if (chimePlayer != null) {
            try {
                chimePlayer.release();
            } catch (Exception ignored) {
                // best-effort
            }
            chimePlayer = null;
        }
        if (webView != null) {
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        // Stay in kiosk
    }

    private void applyImmersive() {
        View decor = getWindow().getDecorView();
        int flags = View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_FULLSCREEN;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
            flags |= View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY;
        }
        decor.setSystemUiVisibility(flags);
    }

    private static class CalEvent {
        String title;
        Date start;
        Date end;
        boolean allDay;
    }

    private static class DayForecast {
        String dateKey;
        int weatherCode;
        double highF;
        double lowF;
        /** Daily max 10m wind (mph) from Open-Meteo. */
        double windMph;
        boolean hasWind;
        String condition;
        String icon;
    }

    private static class Weather {
        boolean ok;
        double lat;
        double lon;
        String locationLabel;
        double tempF;
        double highF;
        double lowF;
        /** Current 10m wind (mph). */
        double windMph;
        boolean hasWind;
        int weatherCode;
        String condition;
        String error;
        DayForecast[] daily = new DayForecast[0];

        static Weather unavailable(Exception e, String locationLabel) {
            Weather w = new Weather();
            w.ok = false;
            w.locationLabel = locationLabel != null ? locationLabel : DEFAULT_LOCATION_LABEL;
            w.error = e != null ? String.valueOf(e.getMessage()) : "Unavailable";
            w.daily = new DayForecast[0];
            return w;
        }
    }

    private static class GeoResult {
        final String zip;
        final double lat;
        final double lon;
        final String label;

        GeoResult(String zip, double lat, double lon, String label) {
            this.zip = zip;
            this.lat = lat;
            this.lon = lon;
            this.label = label;
        }
    }

    private class WeatherBridge {
        @JavascriptInterface
        public void setWeatherZip(String zip) {
            final String requested = zip;
            new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        GeoResult geo = geocodeUsZip(requested);
                        saveWeatherPrefs(geo.zip, geo.lat, geo.lon, geo.label);
                        weatherStatusMessage = "";
                        handler.post(new Runnable() {
                            @Override
                            public void run() {
                                // Tear down the previous page so CSS animations do not
                                // linger frozen under the next forecast render.
                                if (webView != null) {
                                    webView.stopLoading();
                                    webView.clearCache(true);
                                }
                                playKioskChime();
                                showStatusHtml(
                                        "Updating weather",
                                        "Loading forecast for " + geo.label + "…",
                                        false);
                                loadCalendar();
                            }
                        });
                    } catch (Exception e) {
                        final String msg = e.getMessage() != null
                                ? e.getMessage()
                                : String.valueOf(e);
                        weatherStatusMessage = msg;
                        handler.post(new Runnable() {
                            @Override
                            public void run() {
                                loadCalendar();
                            }
                        });
                    }
                }
            }).start();
        }

    }
}
