package com.beespizza.captura;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.view.WindowManager;

import java.nio.ByteBuffer;
import java.util.function.Consumer;

/**
 * Mantiene el permiso de captura de pantalla mientras la app está abierta
 * (solo se usa en tabletas con Android 10 o anterior, como la Huawei de DiDi).
 */
public class ProyeccionService extends Service {

    static MediaProjection proyeccion;
    private static final Handler h = new Handler(Looper.getMainLooper());

    @Override
    public IBinder onBind(Intent i) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        nm.createNotificationChannel(new NotificationChannel("captura", getString(R.string.canal), NotificationManager.IMPORTANCE_LOW));
        Notification n = new Notification.Builder(this, "captura")
                .setContentTitle("Bee's Captura")
                .setContentText("Lista para leer pedidos de la pantalla")
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .build();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        } else {
            startForeground(1, n);
        }

        if (intent != null && intent.hasExtra("datos")) {
            MediaProjectionManager m = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
            Intent datos = intent.getParcelableExtra("datos");
            proyeccion = m.getMediaProjection(intent.getIntExtra("codigo", 0), datos);
            if (proyeccion != null) {
                proyeccion.registerCallback(new MediaProjection.Callback() {
                    @Override
                    public void onStop() {
                        proyeccion = null;
                        stopSelf();
                    }
                }, h);
                if (CapturaService.instancia != null) CapturaService.instancia.proyeccionLista();
            } else if (CapturaService.instancia != null) {
                CapturaService.instancia.proyeccionNegada();
            }
        }
        return START_NOT_STICKY;
    }

    /**
     * Toma una sola imagen de la pantalla. divisor 2 = a la mitad de tamaño (la cuarta parte de memoria).
     * Libera siempre la pantalla virtual, el lector y el bitmap intermedio, también si la imagen no llega (3 s).
     */
    static void capturar(Context c, int divisor, Consumer<Bitmap> listo) {
        if (proyeccion == null) { listo.accept(null); return; }
        WindowManager wm = (WindowManager) c.getSystemService(WINDOW_SERVICE);
        DisplayMetrics dm = new DisplayMetrics();
        wm.getDefaultDisplay().getRealMetrics(dm);
        final int d = Math.max(1, divisor);
        final int w = dm.widthPixels / d, alto = dm.heightPixels / d;
        final ImageReader lector = ImageReader.newInstance(w, alto, PixelFormat.RGBA_8888, 2);
        final VirtualDisplay[] vd = new VirtualDisplay[1];
        final boolean[] listoYa = {false};
        final Runnable soltar = () -> {
            try { if (vd[0] != null) vd[0].release(); } catch (Exception ignored) { }
            vd[0] = null;
            try { lector.close(); } catch (Exception ignored) { }
        };
        lector.setOnImageAvailableListener(r -> {
            if (listoYa[0]) return;
            Image img = null;
            try { img = r.acquireLatestImage(); } catch (Exception ignored) { }
            if (img == null) return;
            listoYa[0] = true;
            Bitmap bmp = null, crudo = null;
            try {
                Image.Plane p = img.getPlanes()[0];
                ByteBuffer buf = p.getBuffer();
                int ps = p.getPixelStride(), rs = p.getRowStride();
                int anchoConRelleno = w + (rs - ps * w) / ps;
                crudo = Bitmap.createBitmap(anchoConRelleno, alto, Bitmap.Config.ARGB_8888);
                crudo.copyPixelsFromBuffer(buf);
                bmp = anchoConRelleno == w ? crudo : Bitmap.createBitmap(crudo, 0, 0, w, alto);
            } catch (Throwable ignored) {
                bmp = null;
            } finally {
                if (crudo != null && crudo != bmp) crudo.recycle();   // antes no se liberaba: ~9 MB por captura
                img.close();
                soltar.run();
            }
            listo.accept(bmp);
        }, h);
        try {
            vd[0] = proyeccion.createVirtualDisplay("bees-captura", w, alto, Math.max(1, dm.densityDpi / d),
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, lector.getSurface(), null, h);
        } catch (Exception e) {
            soltar.run(); listo.accept(null); return;
        }
        h.postDelayed(() -> { if (!listoYa[0]) { listoYa[0] = true; soltar.run(); listo.accept(null); } }, 3000);
    }
}
