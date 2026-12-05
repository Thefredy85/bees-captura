package com.beespizza.captura;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.provider.Settings;
import android.util.Base64;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import android.webkit.JavascriptInterface;
import androidx.core.content.FileProvider;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONObject;

/**
 * Pantalla principal: el mismo Lector de Pedidos de la página, dentro de la tableta.
 * Aquí se confirma cada captura, se lleva el registro del día y el conteo para el Excel.
 */
public class MainActivity extends Activity {

    private WebView web;
    private boolean cargada = false;
    private String pendiente = null;
    private boolean usandoDescargada = false;
    private boolean recargaPendiente = false;
    private long ultimaRevision = 0;
    private String infoVersion = null;   // version.json publicado, para el aviso de APK nuevo

    /** La pantalla de Bee's mientras está abierta (para preguntar si registrar un pedido detectado). */
    static MainActivity activa;

    /** El servicio de accesibilidad detectó un pedido nuevo en la app de delivery. */
    void resumenDetectado(String texto, String plat, String img) {
        js("window.resumenDetectado && resumenDetectado(" + JSONObject.quote(texto) + "," + JSONObject.quote(plat) + "," + JSONObject.quote(img) + ")");
    }

    void pedidoDetectado(String texto, String plat) { pedidoDetectado(texto, plat, false); }

    void pedidoDetectado(String texto, String plat, boolean forzar) {
        runOnUiThread(() -> js("window.pedidoDetectado && pedidoDetectado(" + JSONObject.quote(texto) + "," + JSONObject.quote(plat) + ",false," + forzar + ")"));
    }

    @Override
    protected void onDestroy() {
        if (activa == this) activa = null;
        super.onDestroy();
    }

    @Override
    protected void onCreate(Bundle b) {
        // Abierta por detrás (para registrar sin mostrarse): ventana transparente que se va al fondo de inmediato
        boolean fondo = getIntent() != null && getIntent().getBooleanExtra("fondo", false);
        if (fondo) setTheme(android.R.style.Theme_Translucent_NoTitleBar);
        super.onCreate(b);
        activa = this;
        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        // La pantalla vive en los archivos de la app y habla con la base en línea
        s.setAllowUniversalAccessFromFileURLs(true);
        web.addJavascriptInterface(new Puente(), "Android");
        web.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView v, String url) {
                cargada = true;
                if (usandoDescargada) {
                    // Si la pantalla descargada no arrancó bien, se vuelve a la que trae la app
                    web.evaluateJavascript("typeof window.cargarCaptura", r -> {
                        if (!"\"function\"".equals(r)) { Actualizador.descartarWeb(MainActivity.this); cargarPantalla(); }
                    });
                }
                if (pendiente != null) { web.evaluateJavascript(pendiente, null); pendiente = null; }
                actualizarEstado();
                avisarVersion();
            }
        });
        cargarPantalla();
        setContentView(web);
        if (fondo) { moveTaskToBack(true); overridePendingTransition(0, 0); }
        manejar(getIntent());
        revisarActualizacion();
        Latido.iniciar(this);
        Imprenta.iniciar(this);
        Latido.ahora(this);
    }

    @Override
    protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        setIntent(i);
        if (i != null && i.getBooleanExtra("fondo", false)) { moveTaskToBack(true); overridePendingTransition(0, 0); }
        manejar(i);
    }

    @Override
    protected void onResume() {
        super.onResume();
        actualizarEstado();
        js("window.alVolver && alVolver()");   // modo administrador: pide la clave al volver
        if (recargaPendiente) recargarSiPuede();
        if (System.currentTimeMillis() - ultimaRevision > 20 * 60 * 1000) revisarActualizacion();
    }

    @Override
    protected void onStop() {
        js("window.alSalir && alSalir()");     // modo administrador: se bloquea al salir de la app o apagar la pantalla
        super.onStop();
    }

    private void cargarPantalla() {
        String url = Actualizador.urlPantalla(this);
        usandoDescargada = !url.startsWith("file:///android_asset/");
        cargada = false;
        web.loadUrl(url);
    }

    private void revisarActualizacion() {
        ultimaRevision = System.currentTimeMillis();
        Actualizador.revisar(this, (v, webNueva) -> runOnUiThread(() -> {
            infoVersion = v.toString();
            if (webNueva) { recargaPendiente = true; recargarSiPuede(); }
            avisarVersion();
        }));
    }

    /** Aplica la pantalla nueva solo si no hay un pedido a medio confirmar. */
    private void recargarSiPuede() {
        if (!cargada) return;
        web.evaluateJavascript("window.puedeRecargar ? puedeRecargar() : true", r -> {
            if ("true".equals(r)) { recargaPendiente = false; cargarPantalla(); }
        });
    }

    private void avisarVersion() {
        if (cargada && infoVersion != null)
            web.evaluateJavascript("window.avisoVersion && avisoVersion(" + infoVersion + ")", null);
    }

    private void js(String codigo) { runOnUiThread(() -> { if (cargada) web.evaluateJavascript(codigo, null); }); }

    private void actualizarEstado() {
        if (cargada) web.evaluateJavascript("window.actualizarEstado && actualizarEstado()", null);
    }

    private void manejar(Intent i) {
        if (i == null) return;
        String texto = i.getStringExtra("texto");
        if (texto == null) return;
        String plat = i.getStringExtra("plataforma");
        String metodo = i.getStringExtra("metodo");
        boolean detectado = i.getBooleanExtra("detectado", false);
        boolean fondo = i.getBooleanExtra("fondo", false), forzar = i.getBooleanExtra("forzar", false);
        i.removeExtra("texto");
        i.removeExtra("detectado");
        String js = detectado
                // Registro automático: registra por detrás (abierta al fondo, no hace falta regresar a la app de pedidos)
                ? "window.pedidoDetectado && pedidoDetectado(" + JSONObject.quote(texto) + "," + JSONObject.quote(plat == null ? "" : plat) + "," + (!fondo) + "," + forzar + ")"
                : "window.cargarCaptura && cargarCaptura(" + JSONObject.quote(texto) + ","
                + JSONObject.quote(plat == null ? "" : plat) + ","
                + JSONObject.quote(metodo == null ? "" : metodo) + ")";
        if (cargada) web.evaluateJavascript(js, null); else pendiente = js;
    }

    /** Funciones que la página puede llamar como Android.xxx() */
    class Puente {
        @JavascriptInterface
        public String estado() {
            try {
                JSONObject o = new JSONObject();
                o.put("lectura", CapturaService.instancia != null);
                o.put("android", Build.VERSION.SDK_INT);
                o.put("version", BuildConfigInfo.VERSION);
                o.put("code", BuildConfigInfo.CODE);
                o.put("avisos", AvisosService.activo(MainActivity.this));
                o.put("web", Actualizador.webActiva(MainActivity.this));
                o.put("captura", Latido.capturaGlobal(MainActivity.this));
                o.put("modo", AvisosService.prefs(MainActivity.this).getString("modo", ""));
                o.put("rol", AvisosService.prefs(MainActivity.this).getString("rol", "tableta"));
                o.put("plat", AvisosService.prefs(MainActivity.this).getString("plat_tableta", ""));
                o.put("modelo", Build.MANUFACTURER + " " + Build.MODEL);
                o.put("id", Settings.Secure.getString(getContentResolver(), Settings.Secure.ANDROID_ID));
                return o.toString();
            } catch (Exception e) {
                return "{}";
            }
        }

        @JavascriptInterface
        public void abrirAccesibilidad() {
            Intent i = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        }

        /** La pantalla le pasa la clave de la sucursal para que los avisos puedan escribir en la base. */
        @JavascriptInterface
        public void guardarClave(String c) {
            AvisosService.prefs(MainActivity.this).edit().putString("clave", c == null ? "" : c.trim()).apply();
        }

        /** Un supervisor cambió el interruptor de captura: se aplica ya en esta tableta. */
        @JavascriptInterface
        public void ponerCaptura(boolean activa) {
            Latido.aplicarCaptura(MainActivity.this, activa);
        }

        /** Modo de este equipo: «registro» (tableta que lee pedidos) o «admin» (solo ver y administrar). */
        @JavascriptInterface
        public void ponerModo(String m) {
            String modo = "admin".equals(m) ? "admin" : "registro";
            AvisosService.prefs(MainActivity.this).edit().putString("modo", modo)
                    .putString("rol", "admin".equals(modo) ? "celular" : "tableta").apply();
            runOnUiThread(() -> { if (CapturaService.instancia != null) CapturaService.instancia.aplicarCaptura(Latido.capturaGlobal(MainActivity.this)); });
            Latido.ahora(MainActivity.this);
        }

        /** Números de pedido ya registrados hoy: la detección no vuelve a leerlos. */
        @JavascriptInterface
        public void ponerRegistrados(String json) {
            try {
                org.json.JSONArray a = new org.json.JSONArray(json);
                java.util.Set<String> s = new java.util.HashSet<>();
                for (int k = 0; k < a.length(); k++) s.add(a.optString(k));
                CapturaService.registrados.addAll(s);   // se suma a los del servidor (no se borran)
            } catch (Exception ignored) { }
        }

        /** Hasta cuándo está prendido el registro automático (milisegundos; 0 = apagado). */
        @JavascriptInterface
        public void ponerAuto(double hasta) {
            AvisosService.prefs(MainActivity.this).edit().putLong("auto_hasta", (long) hasta).apply();
        }

        /** El registro automático no pudo registrar un pedido: avisa por Telegram para registrarlo a mano. */
        @JavascriptInterface
        public void avisoFallo(String plat, String numero, String motivo) {
            CapturaService.avisarFallo(MainActivity.this, plat, numero, motivo);
        }

        /** De qué plataforma es esta tableta (para los avisos de conexión). */
        @JavascriptInterface
        public void ponerPlataforma(String p) {
            AvisosService.prefs(MainActivity.this).edit().putString("plat_tableta", p == null ? "" : p).apply();
            Latido.ahora(MainActivity.this);
        }

        @JavascriptInterface
        public void abrirAvisos() {
            Intent i = new Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS");
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        }

        @JavascriptInterface
        public void abrirInfoApp() {
            Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName()));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        }

        @JavascriptInterface
        public void registrado(String mensaje) {
            if (CapturaService.instancia != null) CapturaService.instancia.marcarRegistrado(mensaje);
        }

        /** Descarga el APK nuevo y abre el instalador de Android. */
        @JavascriptInterface
        public void actualizarApk() {
            if (Build.VERSION.SDK_INT >= 26 && !getPackageManager().canRequestPackageInstalls()) {
                js("window.progresoVersion && progresoVersion('permiso')");
                Intent i = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + getPackageName()));
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
                return;
            }
            new Thread(() -> {
                try {
                    java.io.File f = Actualizador.bajarApk(MainActivity.this, pct -> js("window.progresoVersion && progresoVersion(" + pct + ")"));
                    js("window.progresoVersion && progresoVersion('instalar')");
                    Uri uri = FileProvider.getUriForFile(MainActivity.this, getPackageName() + ".archivos", f);
                    Intent i = new Intent(Intent.ACTION_VIEW);
                    i.setDataAndType(uri, "application/vnd.android.package-archive");
                    i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(i);
                } catch (Exception e) {
                    js("window.progresoVersion && progresoVersion('error')");
                }
            }).start();
        }

        @JavascriptInterface
        public void modoRegistro(boolean activo, double hasta) {
            Latido.prefs(MainActivity.this).edit().putLong("modo_hasta", activo ? (long) hasta : 0).apply();
            CapturaService.modoRegistro(activo);
        }

        @JavascriptInterface
        public void preguntarRevision(String texto, String plat) { CapturaService.preguntarRevision(texto, plat); }

        @JavascriptInterface
        public void yaRegistrado(String plat, String cod) { CapturaService.avisoYaRegistrado(plat, cod); }

        @JavascriptInterface
        public String imprentaEstado() {
            try {
                return new JSONObject().put("madre", Imprenta.esMadre(MainActivity.this)).put("ip", Imprenta.ip(MainActivity.this)).toString();
            } catch (Exception e) { return "{}"; }
        }

        @JavascriptInterface
        public void imprentaConfig(boolean madre, String ip) { Imprenta.configurar(MainActivity.this, madre, ip); }

        /** Ticket de prueba; contesta en window.imprentaResultado(error) (null si salió bien). */
        @JavascriptInterface
        public void imprentaPrueba() {
            new Thread(() -> {
                String err = Imprenta.prueba(MainActivity.this);
                runOnUiThread(() -> js("window.imprentaResultado && imprentaResultado(" + (err == null ? "null" : JSONObject.quote(err)) + ")"));
            }).start();
        }

        @JavascriptInterface
        public void volver() {
            runOnUiThread(() -> moveTaskToBack(true));
        }

        @JavascriptInterface
        public void copiar(String t) {
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("Bee's Captura", t));
        }

        /** Guarda el Excel en Descargas/Bees y abre el menú para compartirlo. Devuelve el mensaje para la pantalla. */
        @JavascriptInterface
        public String guardarExcel(String nombre, String base64) {
            try {
                byte[] datos = Base64.decode(base64, Base64.DEFAULT);
                String tipo = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
                if (Build.VERSION.SDK_INT >= 29) {
                    ContentResolver cr = getContentResolver();
                    ContentValues v = new ContentValues();
                    v.put(MediaStore.MediaColumns.DISPLAY_NAME, nombre);
                    v.put(MediaStore.MediaColumns.MIME_TYPE, tipo);
                    v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Bees");
                    Uri uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                    if (uri == null) return "No se pudo crear el archivo en Descargas.";
                    try (OutputStream os = cr.openOutputStream(uri)) { os.write(datos); }
                    Intent i = new Intent(Intent.ACTION_SEND);
                    i.setType(tipo);
                    i.putExtra(Intent.EXTRA_STREAM, uri);
                    i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    Intent elegir = Intent.createChooser(i, "Enviar Excel del día");
                    elegir.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(elegir);
                    return "Guardado en Descargas/Bees: " + nombre;
                } else {
                    if (checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                        runOnUiThread(() -> requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, 9));
                        return "Acepta el permiso de almacenamiento y vuelve a tocar «Descargar Excel del día».";
                    }
                    File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Bees");
                    if (!dir.exists()) dir.mkdirs();
                    File f = new File(dir, nombre);
                    try (FileOutputStream os = new FileOutputStream(f)) { os.write(datos); }
                    return "Guardado en Descargas/Bees: " + nombre;
                }
            } catch (Exception e) {
                return "No se pudo guardar el Excel: " + e.getMessage();
            }
        }

        /** Abre la app de pedidos de esta tableta (Uber, Rappi, DiDi o Reservándonos). Devuelve un mensaje si no la encuentra. */
        @JavascriptInterface
        public String abrirApp() {
            SharedPreferences pr = AvisosService.prefs(MainActivity.this);
            String plat = pr.getString("plat_tableta", "");
            android.content.pm.PackageManager pm = getPackageManager();
            String pkg = pr.getString("app_pkg", "");
            Intent i = pkg.isEmpty() ? null : pm.getLaunchIntentForPackage(pkg);
            if (i == null && !plat.isEmpty()) {
                String clave = plat.toLowerCase().startsWith("reserv") ? "reserv" : plat.toLowerCase();
                Intent q = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
                String mejor = null;
                for (android.content.pm.ResolveInfo r : pm.queryIntentActivities(q, 0)) {
                    String p = r.activityInfo.packageName;
                    if (!p.toLowerCase().contains(clave)) continue;
                    if (mejor == null || p.toLowerCase().matches(".*(restaurant|merchant|partner|aliado|store|tienda|orders|shop).*")) mejor = p;
                }
                if (mejor != null) i = pm.getLaunchIntentForPackage(mejor);
            }
            if (i == null) return "No encontré la app de " + (plat.isEmpty() ? "pedidos" : plat) + " en esta tableta. Ábrela una vez y vuelve a intentar.";
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
            return "";
        }

        /** Resúmenes de ventas que se detectaron con la app cerrada (se entregan una vez y se borran). */
        @JavascriptInterface
        public String resumenesPendientes() {
            org.json.JSONArray a = new org.json.JSONArray();
            File dir = new File(getFilesDir(), "resumenes");
            File[] fs = dir.listFiles();
            if (fs == null) return "[]";
            for (File f : fs) {
                try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
                    byte[] b = new byte[(int) f.length()];
                    int n = 0; while (n < b.length) { int k = in.read(b, n, b.length - n); if (k < 0) break; n += k; }
                    a.put(new JSONObject(new String(b, 0, n, "UTF-8")));
                } catch (Exception ignored) { }
                f.delete();
            }
            return a.toString();
        }

        /** Guarda varias imágenes en Imágenes/Bees y abre el menú para compartirlas juntas. */
        @JavascriptInterface
        public String guardarImagenes(String json) {
            try {
                org.json.JSONArray a = new org.json.JSONArray(json);
                java.util.ArrayList<Uri> uris = new java.util.ArrayList<>();
                for (int k = 0; k < a.length(); k++) {
                    JSONObject o = a.getJSONObject(k);
                    byte[] datos = Base64.decode(o.getString("b64"), Base64.DEFAULT);
                    if (Build.VERSION.SDK_INT >= 29) {
                        ContentValues v = new ContentValues();
                        v.put(MediaStore.MediaColumns.DISPLAY_NAME, o.getString("nombre"));
                        v.put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg");
                        v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/Bees");
                        Uri uri = getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v);
                        if (uri == null) continue;
                        try (OutputStream os = getContentResolver().openOutputStream(uri)) { os.write(datos); }
                        uris.add(uri);
                    } else {
                        if (checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                            runOnUiThread(() -> requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, 9));
                            return "Acepta el permiso de almacenamiento y vuelve a tocar «Descargar».";
                        }
                        File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "Bees");
                        if (!dir.exists()) dir.mkdirs();
                        try (FileOutputStream os = new FileOutputStream(new File(dir, o.getString("nombre")))) { os.write(datos); }
                    }
                }
                if (!uris.isEmpty()) {
                    Intent i = new Intent(Intent.ACTION_SEND_MULTIPLE);
                    i.setType("image/jpeg");
                    i.putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris);
                    i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    Intent elegir = Intent.createChooser(i, "Enviar resúmenes de ventas");
                    elegir.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(elegir);
                }
                return a.length() + " imagen(es) guardadas en Imágenes/Bees";
            } catch (Exception e) {
                return "No se pudieron guardar las imágenes: " + e.getMessage();
            }
        }

        /** La imagen de la pantalla de la última captura con el hexágono (JPEG en base64), si es reciente. */
        @JavascriptInterface
        public String pantallaCapturada() {
            if (System.currentTimeMillis() - CapturaService.ultimaPantallaAt > 10 * 60 * 1000) return "";
            return CapturaService.ultimaPantalla == null ? "" : CapturaService.ultimaPantalla;
        }

        /** Guarda la imagen del resumen en Imágenes/Bees y abre el menú para compartirla. */
        @JavascriptInterface
        public String guardarImagen(String nombre, String base64) {
            try {
                byte[] datos = Base64.decode(base64, Base64.DEFAULT);
                if (Build.VERSION.SDK_INT >= 29) {
                    ContentResolver cr = getContentResolver();
                    ContentValues v = new ContentValues();
                    v.put(MediaStore.MediaColumns.DISPLAY_NAME, nombre);
                    v.put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg");
                    v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/Bees");
                    Uri uri = cr.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v);
                    if (uri == null) return "No se pudo guardar la imagen.";
                    try (OutputStream os = cr.openOutputStream(uri)) { os.write(datos); }
                    Intent i = new Intent(Intent.ACTION_SEND);
                    i.setType("image/jpeg");
                    i.putExtra(Intent.EXTRA_STREAM, uri);
                    i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    Intent elegir = Intent.createChooser(i, "Enviar resumen de ventas");
                    elegir.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(elegir);
                    return "Guardada en Imágenes/Bees: " + nombre;
                } else {
                    if (checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                        runOnUiThread(() -> requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, 9));
                        return "Acepta el permiso de almacenamiento y vuelve a tocar «Descargar».";
                    }
                    File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "Bees");
                    if (!dir.exists()) dir.mkdirs();
                    File f = new File(dir, nombre);
                    try (FileOutputStream os = new FileOutputStream(f)) { os.write(datos); }
                    return "Guardada en Imágenes/Bees: " + nombre;
                }
            } catch (Exception e) {
                return "No se pudo guardar la imagen: " + e.getMessage();
            }
        }

        @JavascriptInterface
        public void compartir(String t) {
            Intent i = new Intent(Intent.ACTION_SEND);
            i.setType("text/plain");
            i.putExtra(Intent.EXTRA_TEXT, t);
            Intent elegir = Intent.createChooser(i, "Compartir conteo");
            elegir.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(elegir);
        }
    }
}
