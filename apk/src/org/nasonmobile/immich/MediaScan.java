package org.nasonmobile.immich;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Shader;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * L'unico lavoro periodico del ponte: gli originali stanno già in DCIM/Immich (DcimMode), ma arrivano lì per
 * rinomina da una cartella nascosta e Android da solo non li indicizza (verificato sul Pixel 5: 0 file in Galleria
 * finché non li si fa scansionare). Ogni giro chiede al database quali originali sono in DCIM/Immich e fa
 * scansionare quelli nuovi, così Galleria e Google Foto li vedono e Google Foto li carica.
 *
 * cleanupStagedCopies() è solo per chi aggiorna dalle versioni con le copie temporanee in galleria: le elimina
 * una volta (gli originali restano in Immich) e dimentica l'elenco.
 */
final class MediaScan {
    private static volatile String status = "";
    private static volatile boolean running;

    private MediaScan() {
    }

    static String status() {
        return status.isEmpty() ? "No check made so far." : status;
    }

    /** Un giro di indicizzazione. Non lancia eccezioni. */
    static synchronized void runOnce(Stack stack, Cfg c) {
        if (running || !c.dcimActive()) return;
        running = true;
        try {
            File dir = new File(c.home, "export");
            Util.mkdirs(dir);
            File scannedFile = new File(dir, "scanned.txt");
            Set<String> scanned = readSet(scannedFile);
            String out = stack.query(c, "SELECT a.id || ' ' || a.\"originalPath\" FROM asset a WHERE a.\"deletedAt\" IS NULL "
                + "AND a.\"originalPath\" LIKE '/data/library/%'");
            int inDcim = 0;
            List<String> toScan = new ArrayList<>();
            List<String> toScanIds = new ArrayList<>();
            for (String line : out.split("\n")) {
                line = line.trim();
                int sp = line.indexOf(' ');
                if (sp != 36) continue;
                String id = line.substring(0, sp);
                if (!id.matches("[0-9a-f-]{36}")) continue;
                inDcim++;
                if (!scanned.contains(id)) {
                    toScan.add(c.hostPath(line.substring(sp + 1)).getPath());
                    toScanIds.add(id);
                }
            }
            if (!toScan.isEmpty()) {
                MediaScannerConnection.scanFile(c.ctx, toScan.toArray(new String[0]), null, null);
                StringBuilder sb = new StringBuilder();
                for (String id : toScanIds) sb.append(id).append('\n');
                try (java.io.FileWriter w = new java.io.FileWriter(scannedFile, true)) {
                    w.write(sb.toString());
                }
            }
            String when = new SimpleDateFormat("HH:mm", Locale.US).format(new Date());
            status = "Originals in DCIM/Immich: Google Photos sees them directly. Last check at " + when
                + ": " + inDcim + " photos in DCIM"
                + (toScan.isEmpty() ? "." : " (" + toScan.size() + " just indexed).");
        } catch (Throwable t) {
            Log.w(Cfg.TAG, "media scan: " + t);
            status = "Indexing for Google Photos: error — " + t.getMessage();
        } finally {
            running = false;
        }
    }

    private static Set<String> readSet(File f) throws IOException {
        Set<String> s = new HashSet<>();
        if (f.isFile()) {
            for (String l : Util.read(f).split("\n")) {
                if (!l.isEmpty()) s.add(l);
            }
        }
        return s;
    }

    /**
     * Versioni vecchie: elimina le copie temporanee in galleria rimaste (staged.tsv) e dimentica l'elenco.
     * Non tocca mai gli originali in Immich. Restituisce quante ne ha eliminate.
     */
    static int cleanupStagedCopies(Cfg c) {
        File staged = new File(new File(c.home, "export"), "staged.tsv");
        if (!staged.isFile()) return 0;
        ContentResolver cr = c.ctx.getContentResolver();
        int removed = 0;
        try {
            for (String line : Util.read(staged).split("\n")) {
                String[] p = line.split("\t");
                if (p.length != 3) continue;
                try {
                    removed += cr.delete(Uri.parse(p[0]), null, null);
                } catch (Exception e) {
                    Log.w(Cfg.TAG, "old gallery copy not deleted (" + p[0] + "): " + e);
                }
            }
        } catch (IOException e) {
            Log.w(Cfg.TAG, "staged.tsv not readable: " + e);
        }
        staged.delete();
        new File(staged.getParentFile(), "done.txt").delete();
        new File(staged.getParentFile(), "watermark.txt").delete();
        if (removed > 0) Log.i(Cfg.TAG, "old temporary gallery copies deleted: " + removed);
        return removed;
    }

    /** Immagine di prova in DCIM/Immich/admin: serve a vedere la cartella in Galleria e in Google Foto. */
    static String testImage(Cfg c) throws IOException {
        if (Build.VERSION.SDK_INT < 29) throw new IOException("needs Android 10 or later");
        Context ctx = c.ctx;
        Bitmap bmp = Bitmap.createBitmap(1600, 1000, Bitmap.Config.ARGB_8888);
        Canvas cv = new Canvas(bmp);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setShader(new LinearGradient(0, 0, 1600, 1000, Color.parseColor("#3B4BA8"), Color.parseColor("#E0A030"), Shader.TileMode.CLAMP));
        cv.drawRect(0, 0, 1600, 1000, p);
        p.setShader(null);
        p.setColor(Color.WHITE);
        p.setTextSize(110);
        p.setTextAlign(Paint.Align.CENTER);
        cv.drawText("Immich Server", 800, 470, p);
        p.setTextSize(56);
        String stamp = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date());
        cv.drawText("test image — " + stamp, 800, 570, p);
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        bmp.compress(Bitmap.CompressFormat.JPEG, 90, bo);
        String name = "Immich-test-" + new SimpleDateFormat("HHmmss", Locale.US).format(new Date()) + ".jpg";
        ContentValues v = new ContentValues();
        v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        v.put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg");
        v.put(MediaStore.MediaColumns.RELATIVE_PATH, "DCIM/Immich/admin");
        v.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri uri = ctx.getContentResolver().insert(
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), v);
        if (uri == null) throw new IOException("MediaStore refused " + name);
        try (OutputStream out = ctx.getContentResolver().openOutputStream(uri)) {
            if (out == null) throw new IOException("cannot write " + name);
            out.write(bo.toByteArray());
        }
        ContentValues fin = new ContentValues();
        fin.put(MediaStore.MediaColumns.IS_PENDING, 0);
        ctx.getContentResolver().update(uri, fin, null, null);
        return name;
    }
}
