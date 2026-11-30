package com.beespizza.captura;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Tableta madre: imprime en la Star BSC10 (red, puerto 9100) el ticket de cada pedido que se registra,
 * dos copias (COCINA y CORTE), con corte automático. Blanco y negro, sin precios.
 * Revisa cada 8 segundos qué falta imprimir; la impresora acepta una conexión a la vez, así que va uno por uno.
 */
final class Imprenta {
    static final String IP_FABRICA = "192.168.100.59";
    private static final int PUERTO = 9100, ANCHO = 576, CADA_MS = 8000;
    private static final String SB = "https://iwjhmdeffwhqxmcivfso.supabase.co/rest/v1/rpc/";
    private static final Handler h = new Handler(Looper.getMainLooper());
    private static Context app;
    private static boolean corriendo = false, ocupada = false;

    static boolean esMadre(Context c) { return Latido.prefs(c).getBoolean("imprenta_madre", false); }
    static String ip(Context c) { return Latido.prefs(c).getString("imprenta_ip", IP_FABRICA); }

    /** Enciende o apaga la impresión en esta tableta. Al encender, solo se imprimen los pedidos que entren desde ahora. */
    static void configurar(Context c, boolean madre, String ip) {
        Latido.prefs(c).edit().putBoolean("imprenta_madre", madre)
                .putString("imprenta_ip", ip == null || ip.trim().isEmpty() ? IP_FABRICA : ip.trim())
                .putLong("imprenta_desde", madre ? System.currentTimeMillis() : 0).apply();
        iniciar(c);
    }

    static synchronized void iniciar(Context c) {
        app = c.getApplicationContext();
        if (corriendo) return;
        corriendo = true;
        h.postDelayed(Imprenta::tick, 4000);
    }

    private static void tick() {
        try { if (app != null && esMadre(app) && !ocupada) revisar(); } catch (Exception ignored) { }
        h.postDelayed(Imprenta::tick, CADA_MS);
    }

    private static void revisar() {
        final Context c = app;
        final String clave = Latido.prefs(c).getString("clave", "");
        if (clave.isEmpty()) return;
        ocupada = true;
        new Thread(() -> {
            try {
                JSONObject d = new JSONObject();
                long desde = Latido.prefs(c).getLong("imprenta_desde", 0);
                SimpleDateFormat iso = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
                iso.setTimeZone(TimeZone.getTimeZone("UTC"));
                d.put("desde", iso.format(new Date(desde > 0 ? desde : System.currentTimeMillis())));
                String r = rpc(clave, "delivery_por_imprimir", d);
                if (r == null) return;
                JSONArray lista = new JSONArray(r);
                for (int i = 0; i < lista.length(); i++) {
                    JSONObject p = lista.getJSONObject(i);
                    String error = null;
                    try {
                        imprimir(ip(c), new Bitmap[]{dibujar(p, "COCINA"), dibujar(p, "CORTE")});
                    } catch (Exception e) {
                        error = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                    }
                    JSONObject res = new JSONObject().put("id", p.getString("id")).put("ok", error == null);
                    if (error != null) res.put("error", error);
                    rpc(clave, "delivery_impreso", res);
                    if (error != null) break;   // si la impresora no responde, se reintenta en la siguiente vuelta
                }
            } catch (Exception ignored) {
            } finally { ocupada = false; }
        }).start();
    }

    /** Ticket de prueba, para revisar desde Ajustes que la impresora responde. Devuelve null si salió bien, o el error. */
    static String prueba(Context c) {
        try {
            JSONObject p = new JSONObject().put("plat", "uber").put("code", "PRUEBA").put("cust", "Ticket de prueba")
                    .put("created_at", "").put("ticket", new JSONObject()
                            .put("prods", new JSONArray()
                                    .put(new JSONObject().put("q", 1).put("n", "Bee Meat Manía").put("tam", "40").put("ori", "Queso")
                                            .put("sub", new JSONArray()).put("nota", "Sin cebolla, bien dorada"))
                                    .put(new JSONObject().put("q", 2).put("n", "Coca 2L").put("sub", new JSONArray())))
                            .put("nota", "Si ves esto completo y cortado, la impresora está lista."));
            imprimir(ip(c), new Bitmap[]{dibujar(p, "PRUEBA")});
            return null;
        } catch (Exception e) {
            return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        }
    }

    // ---------- impresora (ESC/POS por red) ----------

    private static synchronized void imprimir(String ip, Bitmap[] tickets) throws Exception {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(ip, PUERTO), 4000);
            s.setSoTimeout(8000);
            OutputStream o = s.getOutputStream();
            for (Bitmap b : tickets) {
                o.write(new byte[]{0x1B, 0x40});            // ESC @ (reinicia)
                o.write(raster(b));                         // GS v 0 (imagen en blanco y negro)
                o.write(new byte[]{0x1B, 0x64, 4});         // avanza 4 renglones
                o.write(new byte[]{0x1D, 0x56, 66, 0});     // GS V 66: corte parcial
                o.flush();
            }
            Thread.sleep(400);
            for (Bitmap b : tickets) if (b != null && !b.isRecycled()) b.recycle();
        }
    }

    private static byte[] raster(Bitmap b) {
        int w = b.getWidth(), hh = b.getHeight(), bytes = (w + 7) / 8;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0x1D); out.write(0x76); out.write(0x30); out.write(0);
        out.write(bytes & 0xFF); out.write((bytes >> 8) & 0xFF);
        out.write(hh & 0xFF); out.write((hh >> 8) & 0xFF);
        int[] fila = new int[w];
        for (int y = 0; y < hh; y++) {
            b.getPixels(fila, 0, w, 0, y, w, 1);
            for (int x = 0; x < bytes; x++) {
                int v = 0;
                for (int k = 0; k < 8; k++) {
                    int px = x * 8 + k;
                    if (px < w) {
                        int c = fila[px];
                        int lum = (Color.red(c) * 30 + Color.green(c) * 59 + Color.blue(c) * 11) / 100;
                        if (lum < 140) v |= 0x80 >> k;
                    }
                }
                out.write(v);
            }
        }
        return out.toByteArray();
    }

    // ---------- diseño del ticket ----------

    private static final Typeface NEGRITA = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD);
    private static final Typeface MONO = Typeface.MONOSPACE;
    private static final int M = 10, MD = 54;   // márgenes izquierdo y derecho: la impresora no alcanza a imprimir el borde derecho

    private static Bitmap dibujar(JSONObject p, String copia) throws Exception {
        Bitmap b = Bitmap.createBitmap(ANCHO, 2400, Bitmap.Config.RGB_565);   // RGB_565: la mitad de memoria que ARGB
        Canvas c = new Canvas(b);
        c.drawColor(Color.WHITE);
        Paint f = new Paint(Paint.ANTI_ALIAS_FLAG);
        f.setColor(Color.BLACK);
        int y = 10, ancho = ANCHO - M - MD;

        // Plataforma en barra negra y la copia (COCINA / CORTE) a la derecha
        String plat = nombre(p.optString("plat"));
        f.setStyle(Paint.Style.FILL);
        c.drawRect(M, y, ANCHO - MD, y + 64, f);
        TextPaint t = texto(NEGRITA, 38, Color.WHITE);
        t.setLetterSpacing(0.12f);
        c.drawText(plat, M + 18, y + 46, t);
        TextPaint tc = texto(NEGRITA, 24, Color.WHITE);
        c.drawText(copia, ANCHO - MD - 18 - tc.measureText(copia), y + 42, tc);
        y += 64 + 16;

        // Número del pedido enorme. Si es muy largo (Rappi), el número completo chico y los últimos 4 dígitos en grande
        String code = txt(p, "code");
        String grande = "#" + code;
        if (code.length() > 7) {
            y = centrado(c, "Orden #" + code, texto(MONO, 26, Color.BLACK), y + 2);
            grande = "…" + code.substring(code.length() - 4);
        }
        TextPaint tn = texto(NEGRITA, 92, Color.BLACK);
        while (tn.measureText(grande) > ancho && tn.getTextSize() > 40) tn.setTextSize(tn.getTextSize() - 4);
        c.drawText(grande, M + (ancho - tn.measureText(grande)) / 2f, y + 82, tn);
        y += 100;

        // Cliente y hora
        TextPaint tm = texto(MONO, 24, Color.BLACK);
        String cli = txt(p, "cust").toUpperCase(Locale.ROOT);
        if (!cli.isEmpty()) { y = centrado(c, cli, tm, y); }
        y = centrado(c, "Entró " + hora(p.optString("created_at")), tm, y);
        y += 8;
        linea(c, f, y, 4, false); y += 18;

        // Productos
        JSONObject tk = p.optJSONObject("ticket");
        JSONArray prods = tk != null ? tk.optJSONArray("prods") : null;
        if (prods == null) prods = desdeItems(p.optJSONArray("items"));
        int nProd = 0, nPizza = 0, n40 = 0;
        for (int i = 0; i < prods.length(); i++) {
            JSONObject x = prods.getJSONObject(i);
            int q = Math.max(1, x.optInt("q", x.optInt("qty", 1)));
            nProd += q;
            String tam = txt(x, "tam");
            if (tam.equals("35") || tam.equals("40")) { nPizza += q; if (tam.equals("40")) n40 += q; }
            if (i > 0) { linea(c, f, y, 2, true); y += 16; }
            // cantidad grande y nombre en mayúsculas
            TextPaint tq = texto(NEGRITA, 40, Color.BLACK);
            String qs = q + "x";
            c.drawText(qs, M, y + 38, tq);
            int x0 = M + 84;
            TextPaint tp = texto(NEGRITA, 36, Color.BLACK);
            y = bloque(c, x.optString("n", x.optString("name")).toUpperCase(Locale.ROOT), tp, x0, ancho - 84, y);
            // tamaño y orilla como etiquetas
            String ori = txt(x, "ori"); if (ori.isEmpty() && x.optBoolean("orilla", false)) ori = "Queso";
            if (!tam.isEmpty() || !ori.isEmpty()) {
                int xe = x0;
                y += 6;
                if (!tam.isEmpty()) xe = etiqueta(c, tam + " CM", xe, y, tam.equals("40"));
                if (!ori.isEmpty()) etiqueta(c, "+ ORILLA " + ori.toUpperCase(Locale.ROOT), xe + 12, y, false);
                y += 50;
            }
            // lo que eligió el cliente (bebidas, dips, partes del combo)
            JSONArray sub = x.optJSONArray("sub");
            if (sub == null) sub = x.optJSONArray("parts");
            TextPaint ts = texto(MONO, 26, Color.BLACK);
            if (sub != null) for (int k = 0; k < sub.length(); k++) {
                Object o = sub.get(k);
                String s = o instanceof JSONObject ? ((JSONObject) o).optString("n") : String.valueOf(o);
                if (!s.isEmpty()) y = bloque(c, "· " + s, ts, x0, ancho - 84, y);
            }
            String nota = txt(x, "nota");
            if (!nota.isEmpty()) y = bloque(c, "» " + nota, texto(NEGRITA, 26, Color.BLACK), x0, ancho - 84, y);
            y += 10;
        }

        // Nota del cliente en recuadro
        String nota = tk != null ? txt(tk, "nota") : limpiar(txt(p, "nota"));
        if (!nota.isEmpty()) {
            y += 8;
            int y0 = y;
            y += 12;
            c.drawText("NOTA DEL CLIENTE", M + 16, y + 24, texto(NEGRITA, 22, Color.BLACK));
            y += 34;
            y = bloque(c, nota, texto(MONO, 28, Color.BLACK), M + 16, ancho - 32, y);
            y += 10;
            f.setStyle(Paint.Style.STROKE); f.setStrokeWidth(4);
            c.drawRect(M, y0, ANCHO - MD, y, f);
            f.setStyle(Paint.Style.FILL);
            y += 14;
        }

        // Pie: conteo y sucursal
        linea(c, f, y, 4, false); y += 16;
        String cuenta = nProd + (nProd == 1 ? " PRODUCTO" : " PRODUCTOS") + (nPizza > 0 ? " · " + nPizza + (nPizza == 1 ? " PIZZA" : " PIZZAS") : "");
        y = centrado(c, cuenta, texto(NEGRITA, 26, Color.BLACK), y);
        if (n40 > 0) y = centrado(c, "(" + n40 + " de 40 cm)", texto(NEGRITA, 26, Color.BLACK), y);
        y = centrado(c, "Bee's Pizza Sullivan", texto(MONO, 22, Color.BLACK), y + 4);
        y += 20;
        Bitmap fin = Bitmap.createBitmap(b, 0, 0, ANCHO, Math.min(y, b.getHeight()));
        if (fin != b) b.recycle();
        return fin;
    }

    /** Texto de un campo; vacío si no viene o viene como null (optString devolvería la palabra «null»). */
    private static String txt(JSONObject o, String k) {
        if (o == null || !o.has(k) || o.isNull(k)) return "";
        String v = o.optString(k, "").trim();
        return v.equalsIgnoreCase("null") ? "" : v;
    }

    private static TextPaint texto(Typeface tf, float size, int color) {
        TextPaint t = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        t.setTypeface(tf); t.setTextSize(size); t.setColor(color);
        return t;
    }

    /** Texto que se parte en renglones; devuelve la nueva altura. */
    private static int bloque(Canvas c, String s, TextPaint t, int x, int ancho, int y) {
        StaticLayout l = new StaticLayout(s, t, ancho, Layout.Alignment.ALIGN_NORMAL, 1.05f, 0, false);
        c.save(); c.translate(x, y); l.draw(c); c.restore();
        return y + l.getHeight() + 4;
    }

    private static int centrado(Canvas c, String s, TextPaint t, int y) {
        StaticLayout l = new StaticLayout(s, t, ANCHO - M - MD, Layout.Alignment.ALIGN_CENTER, 1.0f, 0, false);
        c.save(); c.translate(M, y); l.draw(c); c.restore();
        return y + l.getHeight() + 2;
    }

    private static int etiqueta(Canvas c, String s, int x, int y, boolean negra) {
        TextPaint t = texto(NEGRITA, 26, negra ? Color.WHITE : Color.BLACK);
        float w = t.measureText(s) + 24;
        Paint f = new Paint(Paint.ANTI_ALIAS_FLAG);
        f.setColor(Color.BLACK);
        RectF r = new RectF(x, y, x + w, y + 42);
        if (negra) { f.setStyle(Paint.Style.FILL); c.drawRect(r, f); }
        else { f.setStyle(Paint.Style.STROKE); f.setStrokeWidth(3); c.drawRect(r, f); }
        c.drawText(s, x + 12, y + 31, t);
        return (int) (x + w);
    }

    private static void linea(Canvas c, Paint f, int y, int grosor, boolean punteada) {
        Paint l = new Paint(f);
        l.setStyle(Paint.Style.STROKE);
        l.setStrokeWidth(grosor);
        if (punteada) l.setPathEffect(new DashPathEffect(new float[]{8, 6}, 0));
        c.drawLine(M, y, ANCHO - MD, y, l);
    }

    private static JSONArray desdeItems(JSONArray items) {
        JSONArray r = new JSONArray();
        if (items == null) return r;
        for (int i = 0; i < items.length(); i++) {
            JSONObject it = items.optJSONObject(i);
            if (it == null) continue;
            try {
                r.put(new JSONObject().put("q", it.optInt("qty", 1)).put("n", it.optString("n")).put("tam", it.optString("tam", ""))
                        .put("ori", it.optBoolean("orilla", false) ? "Queso" : "").put("sub", it.optJSONArray("parts")));
            } catch (Exception ignored) { }
        }
        return r;
    }

    private static String limpiar(String s) {
        return s.replaceAll("(?i)cancelar s[oó]lo los art[ií]culos agotados\\.?", "").replaceAll("^\\s*\\S{0,2}\\d?\\s*$", "").trim();
    }

    private static String nombre(String plat) {
        switch (plat) {
            case "uber": return "UBER EATS";
            case "didi": return "DIDI FOOD";
            case "rappi": return "RAPPI";
            case "resv": return "RESERVÁNDONOS";
            default: return plat.toUpperCase(Locale.ROOT);
        }
    }

    private static String hora(String iso) {
        try {
            if (iso == null || iso.isEmpty()) return new SimpleDateFormat("h:mm a · EEE dd/MM", new Locale("es", "MX")).format(new Date());
            String s = iso.replaceAll("(\\.\\d+)?(Z|[+-]\\d{2}:?\\d{2})$", "");
            SimpleDateFormat in = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US);
            in.setTimeZone(TimeZone.getTimeZone("UTC"));
            Date d = in.parse(s);
            SimpleDateFormat out = new SimpleDateFormat("h:mm a · EEE dd/MM", new Locale("es", "MX"));
            out.setTimeZone(TimeZone.getTimeZone("America/Mexico_City"));
            return out.format(d);
        } catch (Exception e) { return ""; }
    }

    // ---------- servidor ----------

    private static String rpc(String clave, String fn, JSONObject d) {
        HttpURLConnection con = null;
        try {
            con = (HttpURLConnection) new URL(SB + fn).openConnection();
            con.setRequestMethod("POST");
            con.setConnectTimeout(10000);
            con.setReadTimeout(10000);
            con.setDoOutput(true);
            con.setRequestProperty("apikey", AvisosService.SB_KEY);
            con.setRequestProperty("Authorization", "Bearer " + AvisosService.SB_KEY);
            con.setRequestProperty("x-bees-clave", clave);
            con.setRequestProperty("Content-Type", "application/json");
            try (OutputStream os = con.getOutputStream()) { os.write(new JSONObject().put("d", d).toString().getBytes("UTF-8")); }
            int code = con.getResponseCode();
            if (code < 200 || code >= 300) return null;
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (InputStream in = con.getInputStream()) {
                byte[] buf = new byte[2048]; int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
            return out.toString("UTF-8");
        } catch (Exception e) {
            return null;
        } finally { if (con != null) con.disconnect(); }
    }
}
