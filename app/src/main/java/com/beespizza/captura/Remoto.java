package com.beespizza.captura;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.hardware.HardwareBuffer;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.provider.Settings;
import android.util.Base64;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.Gravity;
import android.view.WindowManager;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.Executor;

/**
 * Control remoto desde el celular del administrador.
 * Sin sesión: pregunta cada 8 s si alguien la abrió (una consulta muy pequeña).
 * Con sesión: cada ~1 s toma una captura chica (no se guarda en la tableta: se comprime, se manda y se libera;
 * en la base cada captura reemplaza a la anterior) y ejecuta los toques que lleguen.
 * La sesión se apaga sola a los 2 minutos sin uso. Captura de pantalla: Android 11 o más nuevo.
 */
final class Remoto {
    private static final String RPC = "https://iwjhmdeffwhqxmcivfso.supabase.co/rest/v1/rpc/remoto_tableta";
    private static final long INACTIVO_MS = 8000, ACTIVO_MS = 900;
    private static final int ANCHO = 720;   // ancho de la imagen que se manda
    private static HandlerThread hilo;
    private static Handler fondo;
    private static final Handler ui = new Handler(Looper.getMainLooper());
    private static boolean activo = false, avisadoViejo = false;
    private static TextView banda;

    private Remoto() { }

    static void iniciar(CapturaService s) {
        if (hilo != null) return;
        hilo = new HandlerThread("remoto");
        hilo.start();
        fondo = new Handler(hilo.getLooper());
        fondo.postDelayed(Remoto::ciclo, 5000);
    }

    static void detener() {
        if (hilo == null) return;
        hilo.quitSafely(); hilo = null; fondo = null; activo = false;
        ui.post(Remoto::quitarBanda);
    }

    private static void ciclo() {
        CapturaService s = CapturaService.instancia;
        Handler f = fondo;
        if (f == null) return;
        if (s == null || Latido.esAdmin(s)) { f.postDelayed(Remoto::ciclo, INACTIVO_MS); return; }
        try {
            JSONObject d = new JSONObject();
            d.put("tableta", idTableta(s));
            if (activo) {
                if (Build.VERSION.SDK_INT >= 30) {
                    String img = captura(s);
                    if (img != null) { d.put("img", img); d.put("w", ultW); d.put("h", ultH); }
                } else if (!avisadoViejo) {
                    d.put("aviso", "Esta tableta tiene Android " + Build.VERSION.RELEASE + ": no permite ver la pantalla a distancia (se necesita Android 11 o más nuevo). Los botones sí funcionan.");
                    avisadoViejo = true;
                }
            }
            JSONObject r = post(s, d);
            boolean nuevo = r != null && r.optBoolean("activo", false);
            if (nuevo != activo) {
                activo = nuevo; avisadoViejo = false;
                ui.post(() -> { if (activo) ponerBanda(s); else quitarBanda(); });
            }
            if (r != null && activo) {
                JSONArray cmds = r.optJSONArray("cmds");
                if (cmds != null) for (int i = 0; i < cmds.length(); i++) {
                    final JSONObject c = cmds.optJSONObject(i);
                    if (c != null) ui.post(() -> ejecutar(s, c));
                }
            }
        } catch (Exception ignored) { }
        if (fondo != null) fondo.postDelayed(Remoto::ciclo, activo ? ACTIVO_MS : INACTIVO_MS);
    }

    private static int ultW, ultH;

    /** Toma la pantalla, la achica y la regresa en JPEG base64. Todo en memoria y se libera al terminar. */
    private static String captura(CapturaService s) {
        if (Build.VERSION.SDK_INT < 30) return null;
        final Object lock = new Object();
        final String[] res = {null};
        final boolean[] listo = {false};
        Executor ex = Runnable::run;
        try {
            s.takeScreenshot(Display.DEFAULT_DISPLAY, ex, new AccessibilityService.TakeScreenshotCallback() {
                @Override public void onSuccess(AccessibilityService.ScreenshotResult sr) {
                    HardwareBuffer hb = sr.getHardwareBuffer();
                    Bitmap hw = null, sw = null, chica = null;
                    try {
                        hw = Bitmap.wrapHardwareBuffer(hb, sr.getColorSpace());
                        if (hw != null) {
                            sw = hw.copy(Bitmap.Config.ARGB_8888, false);
                            int w = sw.getWidth(), h = sw.getHeight();
                            int nw = Math.min(ANCHO, w), nh = Math.round(h * (nw / (float) w));
                            chica = Bitmap.createScaledBitmap(sw, nw, nh, true);
                            ByteArrayOutputStream out = new ByteArrayOutputStream();
                            chica.compress(Bitmap.CompressFormat.JPEG, 55, out);
                            res[0] = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP);
                            ultW = w; ultH = h;
                        }
                    } catch (Throwable ignored) {
                    } finally {
                        if (chica != null && chica != sw) chica.recycle();
                        if (sw != null) sw.recycle();
                        if (hw != null) hw.recycle();
                        hb.close();
                        synchronized (lock) { listo[0] = true; lock.notifyAll(); }
                    }
                }
                @Override public void onFailure(int code) { synchronized (lock) { listo[0] = true; lock.notifyAll(); } }
            });
            synchronized (lock) { long fin = System.currentTimeMillis() + 3000; while (!listo[0] && System.currentTimeMillis() < fin) lock.wait(500); }
        } catch (Throwable ignored) { }
        return res[0];
    }

    /** Toques y botones que llegan del celular. Las coordenadas vienen de 0 a 1 (proporción de la pantalla). */
    private static void ejecutar(CapturaService s, JSONObject c) {
        try {
            CapturaService.marcarAccionPropia();
            String t = c.optString("t");
            DisplayMetrics dm = new DisplayMetrics();
            ((WindowManager) s.getSystemService(Context.WINDOW_SERVICE)).getDefaultDisplay().getRealMetrics(dm);
            float W = dm.widthPixels, H = dm.heightPixels;
            switch (t) {
                case "tap": case "long": {
                    Path p = new Path(); p.moveTo(lim(c.optDouble("x") * W, W), lim(c.optDouble("y") * H, H));
                    gesto(s, p, "long".equals(t) ? 700 : 60);
                    break;
                }
                case "swipe": {
                    Path p = new Path();
                    p.moveTo(lim(c.optDouble("x") * W, W), lim(c.optDouble("y") * H, H));
                    p.lineTo(lim(c.optDouble("x2") * W, W), lim(c.optDouble("y2") * H, H));
                    gesto(s, p, Math.max(120, Math.min(1500, c.optInt("ms", 300))));
                    break;
                }
                case "back": s.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK); break;
                case "home": s.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME); break;
                case "recents": s.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS); break;
                case "notif": s.performGlobalAction(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS); break;
                case "app": {
                    String pkg = c.optString("pkg");
                    if ("plataforma".equals(pkg)) pkg = Latido.prefs(s).getString("app_pkg", "");
                    Intent i = pkg.isEmpty() ? null : s.getPackageManager().getLaunchIntentForPackage(pkg);
                    if (i == null && "bees".equals(pkg)) i = new Intent(s, MainActivity.class);
                    if (i != null) { i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); s.startActivity(i); }
                    break;
                }
            }
        } catch (Exception ignored) { }
    }

    private static float lim(double v, float max) { return (float) Math.max(1, Math.min(max - 1, v)); }

    private static void gesto(CapturaService s, Path p, long ms) {
        GestureDescription g = new GestureDescription.Builder().addStroke(new GestureDescription.StrokeDescription(p, 0, ms)).build();
        s.dispatchGesture(g, null, null);
    }

    /** Aviso fijo arriba de la pantalla mientras alguien la controla (no bloquea los toques). */
    private static void ponerBanda(Context c) {
        if (banda != null) return;
        try {
            banda = new TextView(c);
            banda.setText("🖥️ Control remoto activo · administrador");
            banda.setTextColor(Color.WHITE);
            banda.setTextSize(12);
            banda.setBackgroundColor(0xCC7F77DD);
            banda.setPadding(24, 6, 24, 6);
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
            ((WindowManager) c.getSystemService(Context.WINDOW_SERVICE)).addView(banda, lp);
        } catch (Exception e) { banda = null; }
    }

    private static void quitarBanda() {
        if (banda == null) return;
        try { ((WindowManager) banda.getContext().getSystemService(Context.WINDOW_SERVICE)).removeView(banda); } catch (Exception ignored) { }
        banda = null;
    }

    static String idTableta(Context c) {
        String id = Settings.Secure.getString(c.getContentResolver(), Settings.Secure.ANDROID_ID);
        return id == null ? Build.MODEL : id;
    }

    private static JSONObject post(Context c, JSONObject body) {
        String clave = Latido.prefs(c).getString("clave", "");
        if (clave.isEmpty()) return null;
        HttpURLConnection con = null;
        try {
            con = (HttpURLConnection) new URL(RPC).openConnection();
            con.setConnectTimeout(8000); con.setReadTimeout(8000);
            con.setRequestMethod("POST"); con.setDoOutput(true);
            con.setRequestProperty("apikey", AvisosService.SB_KEY);
            con.setRequestProperty("Authorization", "Bearer " + AvisosService.SB_KEY);
            con.setRequestProperty("x-bees-clave", clave);
            con.setRequestProperty("Content-Type", "application/json");
            try (OutputStream o = con.getOutputStream()) { o.write(new JSONObject().put("d", body).toString().getBytes("UTF-8")); }
            if (con.getResponseCode() != 200) return null;
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (InputStream in = con.getInputStream()) { byte[] b = new byte[4096]; int n; while ((n = in.read(b)) > 0) out.write(b, 0, n); }
            return new JSONObject(out.toString("UTF-8"));
        } catch (Exception e) { return null; }
        finally { if (con != null) con.disconnect(); }
    }
}
