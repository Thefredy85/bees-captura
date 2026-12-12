package com.beespizza.captura;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.view.View;
import android.widget.RemoteViews;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Widget de la pantalla principal: batería, si cargan y si están conectadas las tabletas de delivery.
 * Se actualiza cada minuto junto con el latido de la app (y cada 30 min por Android aunque la app esté cerrada).
 * Al tocarlo abre Bee's Captura.
 */
public class BateriaWidget extends AppWidgetProvider {
    private static final String SB = "https://iwjhmdeffwhqxmcivfso.supabase.co/rest/v1/delivery_tabletas?select=*&rol=neq.celular&order=plat.asc";
    private static final int[] FILAS = {R.id.wb1, R.id.wb2, R.id.wb3, R.id.wb4, R.id.wb5};
    private static volatile boolean ocupado = false;

    @Override
    public void onUpdate(Context c, AppWidgetManager m, int[] ids) { actualizar(c); }

    /** ¿Hay algún widget puesto? (para no consultar de más) */
    static boolean hayWidgets(Context c) {
        try {
            return AppWidgetManager.getInstance(c).getAppWidgetIds(new ComponentName(c, BateriaWidget.class)).length > 0;
        } catch (Exception e) { return false; }
    }

    static void actualizar(Context ctx) {
        final Context c = ctx.getApplicationContext();
        if (ocupado || !hayWidgets(c)) return;
        ocupado = true;
        new Thread(() -> {
            try {
                String clave = Latido.prefs(c).getString("clave", "");
                JSONArray lista = clave.isEmpty() ? null : leer(clave);
                pintar(c, lista, clave.isEmpty());
            } catch (Exception ignored) {
            } finally { ocupado = false; }
        }).start();
    }

    private static void pintar(Context c, JSONArray lista, boolean sinClave) throws Exception {
        RemoteViews v = new RemoteViews(c.getPackageName(), R.layout.widget_bateria);
        SimpleDateFormat hh = new SimpleDateFormat("h:mm a", new Locale("es", "MX"));
        v.setTextViewText(R.id.wbHora, lista == null ? (sinClave ? "falta la clave" : "sin conexión") : hh.format(new Date()));
        for (int i = 0; i < FILAS.length; i++) {
            if (lista == null || i >= lista.length()) {
                if (i == 0 && lista == null) {
                    v.setViewVisibility(FILAS[0], View.VISIBLE);
                    v.setTextViewText(FILAS[0], sinClave ? "Abre Bee's Captura y pon la clave de la sucursal" : "No se pudo consultar; se reintenta en 1 min");
                    v.setTextColor(FILAS[0], 0xFF6C6556);
                } else v.setViewVisibility(FILAS[i], View.GONE);
                continue;
            }
            JSONObject t = lista.getJSONObject(i);
            String plat = t.optString("plat", "");
            if (plat.isEmpty() || plat.equals("null")) plat = t.optString("modelo", "Tableta");
            boolean bat = t.has("bateria") && !t.isNull("bateria");
            int b = t.optInt("bateria", -1);
            boolean carga = t.optBoolean("cargando", false);
            boolean fuera = minutosDesde(t.optString("ultimo")) > 10;
            boolean lect = t.isNull("lectura") || t.optBoolean("lectura", true);
            String estado = fuera ? "⚠ sin conexión" : !lect ? "⚠ accesibilidad apagada" : "en línea";
            String texto = punto(plat) + " " + plat + "   " + (bat ? b + "%" : "—") + (carga ? " ⚡" : "") + "   · " + estado;
            int color = fuera ? 0xFFB3261E : (bat && b <= 15 && !carga) ? 0xFFB3261E : (bat && b <= 35 && !carga) || !lect ? 0xFFA14A07 : 0xFF1F1C16;
            v.setViewVisibility(FILAS[i], View.VISIBLE);
            v.setTextViewText(FILAS[i], texto);
            v.setTextColor(FILAS[i], color);
        }
        Intent abrir = new Intent(c, MainActivity.class);
        abrir.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        v.setOnClickPendingIntent(R.id.wbRaiz, PendingIntent.getActivity(c, 41, abrir, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE));
        AppWidgetManager.getInstance(c).updateAppWidget(new ComponentName(c, BateriaWidget.class), v);
    }

    private static String punto(String plat) {
        String p = plat.toLowerCase(Locale.ROOT);
        if (p.contains("uber")) return "🟩";
        if (p.contains("didi")) return "🟧";
        if (p.contains("rappi")) return "🟥";
        if (p.contains("reserv")) return "🟪";
        return "⬜";
    }

    private static long minutosDesde(String iso) {
        try {
            String s = iso.replaceAll("(\\.\\d+)?(Z|[+-]\\d{2}:?\\d{2})$", "");
            SimpleDateFormat in = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US);
            in.setTimeZone(TimeZone.getTimeZone("UTC"));
            return (System.currentTimeMillis() - in.parse(s).getTime()) / 60000;
        } catch (Exception e) { return 0; }
    }

    private static JSONArray leer(String clave) {
        HttpURLConnection con = null;
        try {
            con = (HttpURLConnection) new URL(SB).openConnection();
            con.setConnectTimeout(10000);
            con.setReadTimeout(10000);
            con.setRequestProperty("apikey", AvisosService.SB_KEY);
            con.setRequestProperty("Authorization", "Bearer " + AvisosService.SB_KEY);
            con.setRequestProperty("x-bees-clave", clave);
            if (con.getResponseCode() != 200) return null;
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (InputStream in = con.getInputStream()) {
                byte[] buf = new byte[4096]; int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
            return new JSONArray(out.toString("UTF-8"));
        } catch (Exception e) {
            return null;
        } finally { if (con != null) con.disconnect(); }
    }
}
