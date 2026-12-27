package org.nasonmobile.immich;

import android.Manifest;
import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.CheckBox;
import android.widget.CompoundButton;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.List;

/** Unica schermata: stato del server, avvio/arresto, indirizzo, log e diagnostica. */
public class MainActivity extends Activity {
    private static final int C_TEXT = Color.parseColor("#1F2430");
    private static final int C_MUTED = Color.parseColor("#5B6376");
    private static final int C_OK = Color.parseColor("#1B7F3B");
    private static final int C_WARN = Color.parseColor("#B26A00");
    private static final int C_ERR = Color.parseColor("#B3261E");
    // Accento, sfondo e superfici: non "final", vengono risolti una volta in resolveColors() (vedi onCreate()).
    // Su Android 12+ sono il vero colore dinamico "Material You" del telefono (stile Pixel, prende il colore dallo
    // sfondo dell'utente); prima di Android 12, o se la risorsa non c'è, restano questi valori fissi.
    private int C_ACCENT = Color.parseColor("#3B4BA8");
    private int C_BG = Color.parseColor("#EDF0F8");      // sfondo dietro le card
    private static final int C_CARD = Color.parseColor("#FFFFFF");    // sfondo delle card
    private int C_SURFACE = Color.parseColor("#F1F3F9"); // campi/spinner/log dentro una card
    private static final int REQ_STORAGE_DCIM = 101;

    /** in primo piano: la finestra di conferma di un aggiornamento si può aprire subito (vedi Updater.onStatus) */
    static volatile boolean resumed;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private Cfg cfg;

    private TextView status;
    private TextView detail;
    private TextView urls;
    private TextView health;
    private TextView storage;
    private TextView batteryStatus;
    private TextView dnsStatus;
    private TextView bridgeStatus;
    private TextView checklist;
    private LinearLayout migrationCard;
    private TextView migrationText;
    private Button migrationBtn;
    private TextView updateStatus;
    private TextView remoteStatus;
    /** Remote.rev quando la schermata è stata costruita: se la pagina web cambia qualcosa, si ricostruisce */
    private long remoteRevSeen;
    private Button updateBtn;
    private String installedVersion = "";
    private TextView logView;
    private ProgressBar bar;
    private Button mainBtn;
    private Button openBtn;
    private Spinner source;
    private String diagText = "";
    private String lastLog = "";
    // per sfumare il colore dello stato invece di farlo scattare (vedi refresh() e animateColor())
    private boolean statusColorShown;
    private int shownStatusColor;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            refresh();
            handler.postDelayed(this, 1000);
        }
    };

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        cfg = new Cfg(this);
        resolveColors();
        maybeAskStorage();
        remoteRevSeen = Remote.rev;
        setContentView(buildUi());
        Remote.sync(this);
        // ricreata (rotazione, ritorno dopo che Android l'ha chiusa): i comandi dell'intent sono già stati eseguiti
        if (b == null) handleIntent(getIntent());
    }

    /** L'attività è singleTask: se è già aperta, "adb shell am start ..." arriva qui invece che in onCreate. */
    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIntent(intent);
    }

    /**
     * Comandi da adb (comodi anche a telefono bloccato): "--ez start true" avvia il server; "--ez restart true"
     * lo riavvia; "--ez export_test true" crea l'immagine di prova in DCIM/Immich/admin; "--ez dcim_originals true"
     * conferma lo spostamento degli originali in DCIM per un'installazione esistente (serve il permesso Memoria);
     * "--ez update_check true" controlla subito gli aggiornamenti; "--es update_pretend_installed v3.3.0" finge
     * installata una versione più vecchia, per provare il flusso dell'aggiornamento.
     */
    private void handleIntent(final Intent in) {
        if (in == null) return;
        if (in.hasExtra("update_pretend_installed")) {
            String p = in.getStringExtra("update_pretend_installed");
            Updater.pretendInstalled = p == null ? "" : p.trim();
        }
        if (in.getBooleanExtra("update_check", false)) {
            new Thread(new Runnable() {
                @Override
                public void run() {
                    android.util.Log.i(Cfg.TAG, "update check from adb: " + Updater.checkNow(cfg, true));
                }
            }, "immich-update").start();
        }
        if (in.getBooleanExtra("update_install", false)) checkThenOffer();
        if (in.getBooleanExtra("dcim_originals", false)) {
            DcimMode.activate(cfg);
            android.util.Log.i(Cfg.TAG, "originals in DCIM from adb: activated");
        }
        if (in.getBooleanExtra("restart", false)) restartServer();
        if (in.getBooleanExtra("start", false)) {
            startForegroundService(new Intent(this, ServerService.class).setAction(ServerService.ACTION_START));
        }
        if (in.getBooleanExtra("export_test", false)) {
            new Thread(new Runnable() {
                @Override
                public void run() {
                    String msg;
                    try {
                        msg = "ok: " + MediaScan.testImage(cfg);
                    } catch (Exception e) {
                        msg = "error: " + e;
                    }
                    android.util.Log.i(Cfg.TAG, "test image " + msg);
                    try {
                        Util.write(new File(cfg.logs, "export-test.txt"), msg + "\n");
                    } catch (java.io.IOException ignored) {
                        // solo comodità
                    }
                }
            }).start();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        // impostazioni cambiate dalla pagina web mentre l'app era aperta: interruttori e menu vanno rimessi a posto
        if (remoteRevSeen != Remote.rev) {
            recreate();
            return;
        }
        installedVersion = Updater.current(cfg);
        handler.post(tick);
        // nessun controllo ancora in questo processo (app appena aperta o aggiornata): uno subito, senza notifica
        if (Updater.status().isEmpty() && cfg.prefs.getBoolean("update_check", true)) {
            new Thread(new Runnable() {
                @Override
                public void run() {
                    Updater.checkNow(cfg, false);
                }
            }, "immich-update").start();
        }
    }

    @Override
    protected void onPause() {
        resumed = false;
        handler.removeCallbacks(tick);
        super.onPause();
    }

    private void checkThenOffer() {
        new Thread(new Runnable() {
            @Override
            public void run() {
                final String r = Updater.checkNow(cfg, false);
                handler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (Updater.available() != null) {
                            offerUpdate();
                        } else {
                            Toast.makeText(MainActivity.this, r, Toast.LENGTH_LONG).show();
                        }
                    }
                });
            }
        }, "immich-update").start();
    }

    /** prima il permesso di installare app (una volta sola), poi la conferma, poi il download (vedi Updater) */
    private void offerUpdate() {
        final Updater.Release r = Updater.available();
        if (r == null || Updater.busy() || isFinishing() || isDestroyed()) return;
        if (!getPackageManager().canRequestPackageInstalls()) {
            Toast.makeText(this, "Allow Immich Server to install apps, then come back and press Update again", Toast.LENGTH_LONG).show();
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + getPackageName())));
            } catch (Exception e) {
                Toast.makeText(this, "Settings → Apps → Immich Server → Install unknown apps → Allow", Toast.LENGTH_LONG).show();
            }
            return;
        }
        new AlertDialog.Builder(this)
            .setTitle(r.title())
            .setMessage("Downloads the new app (" + (r.size > 0 ? (r.size >> 20) + " MB" : "about 300 MB") + ") and asks "
                + "Android to install it over this one. Photos, database and settings stay. During the update the server "
                + "stops for a few minutes, then it starts again by itself.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Download and install", new DialogInterface.OnClickListener() {
                @Override
                public void onClick(DialogInterface d, int w) {
                    new Thread(new Runnable() {
                        @Override
                        public void run() {
                            Updater.downloadAndInstall(cfg.ctx, r);
                        }
                    }, "immich-update").start();
                }
            })
            .show();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_STORAGE_DCIM
            && !(grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED)) {
            Toast.makeText(this, "The Storage permission is needed: the originals live in DCIM/Immich so Google "
                + "Photos can see them", Toast.LENGTH_LONG).show();
        }
        refresh();
    }

    /** prima apertura di un'installazione nuova: chiede subito il permesso Memoria, così è pronto allo Start */
    private void maybeAskStorage() {
        if (cfg.dcimWanted()
            && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE,
                Manifest.permission.READ_EXTERNAL_STORAGE}, REQ_STORAGE_DCIM);
        }
    }

    /** conferma una-tantum di chi aggiorna da un'installazione privata: permesso, spostamento, riavvio */
    private void confirmMigration() {
        new AlertDialog.Builder(this)
            .setTitle("Move the originals to DCIM/Immich")
            .setMessage("This app does one thing: Immich keeps the originals in DCIM/Immich on this phone, in the "
                + "open, so Google Photos sees them and uploads them (free and unlimited on Pixel 1–5). Your "
                + "originals are still in the app's private storage, where Google Photos can't see them.\n\n"
                + "Moving them restarts the server and takes a few minutes. Photos and database stay. From then on "
                + "any other app can see them too, so don't delete them from the gallery or with Google Photos' "
                + "\"Free up space\".")
            .setNegativeButton("Not now", null)
            .setPositiveButton("Move them", new DialogInterface.OnClickListener() {
                @Override
                public void onClick(DialogInterface d, int w) {
                    if (checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                        != PackageManager.PERMISSION_GRANTED) {
                        requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE,
                            Manifest.permission.READ_EXTERNAL_STORAGE}, REQ_STORAGE_DCIM);
                        Toast.makeText(MainActivity.this, "Grant the Storage permission, then press the button again",
                            Toast.LENGTH_LONG).show();
                        return;
                    }
                    DcimMode.activate(cfg);
                    Stack.State st = Stack.I.state();
                    if (st == Stack.State.IDLE || st == Stack.State.ERROR) {
                        Toast.makeText(MainActivity.this, "It applies at the next server start", Toast.LENGTH_LONG).show();
                    } else {
                        Toast.makeText(MainActivity.this, "Restarting the server and moving the originals to DCIM",
                            Toast.LENGTH_LONG).show();
                        restartServer();
                    }
                    refresh();
                }
            })
            .show();
    }

    /** ferma il server e lo riavvia appena è fermo del tutto (gli interruttori che toccano i file si applicano all'avvio) */
    private void restartServer() {
        Stack.State s0 = Stack.I.state();
        if (s0 == Stack.State.IDLE || s0 == Stack.State.ERROR) {
            startForegroundService(new Intent(this, ServerService.class).setAction(ServerService.ACTION_START));
            return;
        }
        startService(new Intent(this, ServerService.class).setAction(ServerService.ACTION_STOP));
        handler.postDelayed(new Runnable() {
            int tries;

            @Override
            public void run() {
                Stack.State s = Stack.I.state();
                if (s == Stack.State.IDLE || s == Stack.State.ERROR) {
                    startForegroundService(new Intent(MainActivity.this, ServerService.class).setAction(ServerService.ACTION_START));
                } else if (++tries < 180) {
                    handler.postDelayed(this, 1000);
                }
            }
        }, 1000);
    }

    // ------------------------------------------------------------------ interfaccia
    //
    // Niente Gradle in questo progetto (apk/build.sh è aapt2+javac+d8+apksigner), quindi niente
    // Compose/Material Components/AppCompat: ogni forma, colore e animazione qui sotto è framework puro,
    // pensata per restare compilabile da quella catena senza aggiungere dipendenze.
    // Vedi .claude/skills/android-view-polish/SKILL.md.

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private TextView text(String s, int sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private LinearLayout.LayoutParams lp(int top) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        p.topMargin = dp(top);
        return p;
    }

    /** il secondo elemento di una riga di due bottoni/campi, con un piccolo distacco dal primo */
    private LinearLayout.LayoutParams rowItem(boolean first) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        if (!first) p.leftMargin = dp(10);
        return p;
    }

    private GradientDrawable shape(int fill, int radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(dp(radiusDp));
        return d;
    }

    private Drawable ripple(int fill, int radiusDp, int rippleColorArgb) {
        return new RippleDrawable(ColorStateList.valueOf(rippleColorArgb), shape(fill, radiusDp), null);
    }

    /** una card bianca, leggermente sollevata sullo sfondo: il raggruppamento visivo di ogni sezione */
    private LinearLayout card() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(dp(16), dp(16), dp(16), dp(16));
        c.setBackground(shape(C_CARD, 20));
        c.setElevation(dp(2));
        return c;
    }

    /**
     * Colore di testo e sfondo di un bottone: tenue ("tonale", l'azione normale dentro una card) o pieno
     * ("primario", la singola azione più importante di una card).
     */
    private void setButtonLook(Button b, boolean primary) {
        if (primary) {
            b.setTextColor(Color.WHITE);
            b.setBackground(ripple(C_ACCENT, 24, Color.argb(90, 255, 255, 255)));
        } else {
            b.setTextColor(C_ACCENT);
            int tint = Color.argb(28, Color.red(C_ACCENT), Color.green(C_ACCENT), Color.blue(C_ACCENT));
            b.setBackground(ripple(tint, 24, Color.argb(45, 0, 0, 0)));
        }
    }

    /** bottone "tonale" (sfondo tenue, testo colorato): l'azione normale dentro una card */
    private Button button(String label, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setPadding(dp(16), dp(11), dp(16), dp(11));
        b.setMinimumWidth(0);
        b.setMinimumHeight(0);
        b.setStateListAnimator(null);
        b.setElevation(0);
        setButtonLook(b, false);
        b.setOnClickListener(l);
        return b;
    }

    /** bottone "pieno": la singola azione più importante di una card (avvia il server, installa l'aggiornamento) */
    private Button primaryButton(String label, View.OnClickListener l) {
        Button b = button(label, l);
        setButtonLook(b, true);
        return b;
    }

    /** sfondo tenue per spinner e campi di testo dentro una card: altrimenti sembrano incollati sul bianco */
    private void surface(View v) {
        v.setBackground(shape(C_SURFACE, 18));
        v.setPadding(dp(12), dp(10), dp(12), dp(10));
    }

    /** menu a tendina legato a un'impostazione intera */
    private Spinner prefSpinner(final String key, String[] labels, final int[] values, int def) {
        Spinner sp = new Spinner(this);
        sp.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, labels));
        int cur = cfg.prefs.getInt(key, def);
        for (int i = 0; i < values.length; i++) {
            if (values[i] == cur) sp.setSelection(i);
        }
        sp.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                cfg.prefs.edit().putInt(key, values[pos]).apply();
            }

            @Override
            public void onNothingSelected(AdapterView<?> p) {
            }
        });
        surface(sp);
        return sp;
    }

    /**
     * I bottoni qui sopra hanno un colore di testo e uno sfondo fissi (non una ColorStateList), quindi
     * setEnabled(false) da solo non li farebbe più sembrare spenti: l'opacità è il segnale al suo posto.
     */
    private void setEnabledLook(Button b, boolean enabled) {
        b.setEnabled(enabled);
        b.setAlpha(enabled ? 1f : 0.45f);
    }

    /** sfuma il colore del testo invece di farlo scattare, quando lo stato cambia (vedi refresh()) */
    private void animateColor(final TextView tv, int from, int to) {
        ValueAnimator va = ValueAnimator.ofArgb(from, to);
        va.setDuration(250);
        va.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator a) {
                tv.setTextColor((Integer) a.getAnimatedValue());
            }
        });
        va.start();
    }

    /**
     * Colore dinamico "Material You" (il telefono lo calcola dallo sfondo scelto dalla persona, Android 12+): qui
     * niente AndroidX/Compose, quindi si legge direttamente la risorsa di sistema invece del solito
     * DynamicColors.wrapContext(). _600 è un tono pieno adatto a testo/sfondo pieno su superficie chiara; _50/_100
     * sono le tinte quasi bianche usate per lo sfondo della pagina e le superfici (spinner, campi, log). Prima di
     * Android 12, o se per qualche motivo la risorsa non c'è, restano i valori fissi già assegnati sopra.
     */
    private void resolveColors() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return;
        try {
            C_ACCENT = getColor(android.R.color.system_accent1_600);
            C_BG = getColor(android.R.color.system_accent1_50);
            C_SURFACE = getColor(android.R.color.system_accent1_100);
        } catch (Exception ignored) {
            // telefono/ROM senza queste risorse: restano i colori fissi
        }
    }

    private View buildUi() {
        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(C_BG);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(16), dp(16), dp(28));
        sv.addView(root);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        int logoId = getResources().getIdentifier("ic_immich_logo", "drawable", getPackageName());
        if (logoId != 0) {
            ImageView logo = new ImageView(this);
            logo.setImageResource(logoId);
            LinearLayout.LayoutParams logoLp = new LinearLayout.LayoutParams(dp(32), dp(32));
            logoLp.rightMargin = dp(10);
            header.addView(logo, logoLp);
        }
        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        titles.addView(text("Immich Server", 24, C_TEXT, true));
        titles.addView(text("Immich on this Pixel, originals in DCIM for Google Photos", 14, C_MUTED, false), lp(2));
        header.addView(titles);
        root.addView(header);

        // ---- migrazione una-tantum per chi aggiorna da un'installazione privata ----
        migrationCard = card();
        migrationCard.addView(text("One thing to confirm", 16, C_WARN, true));
        migrationText = text("", 13, C_TEXT, false);
        migrationCard.addView(migrationText, lp(6));
        migrationBtn = primaryButton("Move the originals to DCIM/Immich", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (cfg.dcimMigrationPending()) {
                    confirmMigration();
                } else {
                    DcimMode.migrationDone(cfg);
                    refresh();
                }
            }
        });
        migrationCard.addView(migrationBtn, lp(10));
        root.addView(migrationCard, lp(14));

        // ---- card principale: stato, avanzamento, indirizzo, avvio/arresto ----
        LinearLayout hero = card();
        status = text("", 20, C_TEXT, true);
        hero.addView(status);
        detail = text("", 14, C_MUTED, false);
        hero.addView(detail, lp(2));
        bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100);
        hero.addView(bar, lp(10));
        urls = text("", 15, C_ACCENT, false);
        urls.setTextIsSelectable(true);
        hero.addView(urls, lp(12));
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        mainBtn = primaryButton("Install and start", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                toggle();
            }
        });
        openBtn = button("Open Immich", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("http://127.0.0.1:" + cfg.port())));
            }
        });
        row.addView(mainBtn, rowItem(true));
        row.addView(openBtn, rowItem(false));
        hero.addView(row, lp(14));
        root.addView(hero, lp(18));

        // ---- i 4 passi, niente altro da configurare ----
        LinearLayout stepsCard = card();
        stepsCard.addView(text("Setup: four steps, nothing else", 16, C_TEXT, true));
        checklist = text("", 13, C_TEXT, false);
        stepsCard.addView(checklist, lp(8));
        stepsCard.addView(text("Tip: reserve this phone's IP address in the router, so the address above never changes. "
            + "Away from home use a VPN (Tailscale, WireGuard); never open the port to the Internet. And never "
            + "uninstall this app: that deletes the photos and the database. Updates install over it.", 12, C_MUTED, false), lp(8));
        root.addView(stepsCard, lp(14));

        // ---- ponte Google Foto ----
        LinearLayout bridgeCard = card();
        bridgeCard.addView(text("Google Photos bridge", 16, C_TEXT, true));
        bridgeCard.addView(text("You upload to Immich, Immich keeps the originals in DCIM/Immich/<user> (\"admin\" for the "
            + "administrator), Google Photos sees them there and uploads them: free and unlimited on Pixel 1–5 "
            + "(Storage saver on Pixel 2–5). No copies, nothing to set. Careful: don't delete them from the gallery "
            + "or with Google Photos' \"Free up space\" — those are the originals.", 12, C_MUTED, false), lp(6));
        bridgeStatus = text("", 12, C_MUTED, false);
        bridgeCard.addView(bridgeStatus, lp(8));
        bridgeCard.addView(button("Test image in DCIM/Immich/admin", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        String msg;
                        try {
                            msg = "Created in DCIM/Immich/admin: " + MediaScan.testImage(cfg);
                        } catch (Exception e) {
                            msg = "Failed: " + e.getMessage();
                        }
                        final String m = msg;
                        handler.post(new Runnable() {
                            @Override
                            public void run() {
                                Toast.makeText(MainActivity.this, m, Toast.LENGTH_LONG).show();
                            }
                        });
                    }
                }).start();
            }
        }), lp(8));
        root.addView(bridgeCard, lp(14));

        // ---- mantenere il server vivo ----
        LinearLayout aliveCard = card();
        aliveCard.addView(text("Keeping the server alive", 16, C_TEXT, true));
        health = text("", 13, C_MUTED, false);
        aliveCard.addView(health, lp(8));
        storage = text("", 13, C_MUTED, false);
        aliveCard.addView(storage, lp(2));
        aliveCard.addView(button("Exclude from battery optimization", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                batterySettings();
            }
        }), lp(10));
        aliveCard.addView(button("Child process restrictions (Android 12+)", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                phantomDialog();
            }
        }), lp(8));
        CheckBox auto = new CheckBox(this);
        auto.setText("Start the server when the phone boots");
        auto.setButtonTintList(ColorStateList.valueOf(C_ACCENT));
        auto.setChecked(cfg.autostart());
        auto.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton b, boolean checked) {
                cfg.setAutostart(checked);
            }
        });
        aliveCard.addView(auto, lp(10));
        root.addView(aliveCard, lp(14));

        // ---- aggiornamenti ----
        LinearLayout updatesCard = card();
        updatesCard.addView(text("Updates", 16, C_TEXT, true));
        updatesCard.addView(text("Every new Immich version is built and published on GitHub automatically, usually within a day. "
            + "The app checks once a day and sends you a notification. Updating takes one tap: the app downloads the new "
            + "version (about 300 MB) and Android asks you to confirm; the first time it also asks you to allow Immich "
            + "Server to install apps. Photos, database and settings stay; the server stops for a few minutes and starts "
            + "again by itself.", 12, C_MUTED, false), lp(6));
        CheckBox upd = new CheckBox(this);
        upd.setText("Check for updates every day");
        upd.setButtonTintList(ColorStateList.valueOf(C_ACCENT));
        upd.setChecked(cfg.prefs.getBoolean("update_check", true));
        upd.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton b, boolean checked) {
                cfg.prefs.edit().putBoolean("update_check", checked).apply();
            }
        });
        updatesCard.addView(upd, lp(10));
        updateStatus = text("", 12, C_MUTED, false);
        updatesCard.addView(updateStatus, lp(4));
        LinearLayout updRow = new LinearLayout(this);
        updRow.setOrientation(LinearLayout.HORIZONTAL);
        updRow.addView(button("Check now", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        final String r = Updater.checkNow(cfg, false);
                        handler.post(new Runnable() {
                            @Override
                            public void run() {
                                Toast.makeText(MainActivity.this, r, Toast.LENGTH_LONG).show();
                            }
                        });
                    }
                }, "immich-update").start();
            }
        }), rowItem(true));
        updateBtn = primaryButton("Update", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                offerUpdate();
            }
        });
        updRow.addView(updateBtn, rowItem(false));
        updatesCard.addView(updRow, lp(10));
        root.addView(updatesCard, lp(14));

        // ---- configurazione da remoto (vedi Remote) ----
        LinearLayout remoteCard = card();
        remoteCard.addView(text("Remote configuration", 16, C_TEXT, true));
        remoteCard.addView(text("A web page to see and change these settings, start, stop and update the server from a computer "
            + "or another phone on the same network (or your VPN). Protected by a password; plain HTTP like Immich itself, "
            + "so don't expose its port to the Internet.", 12, C_MUTED, false), lp(6));
        CheckBox remoteBox = new CheckBox(this);
        remoteBox.setText("Turn on the configuration web page");
        remoteBox.setButtonTintList(ColorStateList.valueOf(C_ACCENT));
        remoteBox.setChecked(Remote.enabled(cfg));
        remoteBox.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton b, boolean checked) {
                cfg.prefs.edit().putBoolean("remote_enabled", checked).commit();
                Remote.sync(MainActivity.this);
            }
        });
        remoteCard.addView(remoteBox, lp(10));
        remoteStatus = text("", 13, C_ACCENT, false);
        remoteStatus.setTextIsSelectable(true);
        remoteCard.addView(remoteStatus, lp(4));
        remoteCard.addView(button("New password (signs everyone out)", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Remote.regeneratePassword(cfg);
                Toast.makeText(MainActivity.this, "New password set", Toast.LENGTH_SHORT).show();
            }
        }), lp(10));
        root.addView(remoteCard, lp(14));

        // ---- batteria ----
        LinearLayout batteryCard = card();
        batteryCard.addView(text("Battery", 16, C_TEXT, true));
        batteryCard.addView(text("A phone that is always plugged in sits at 100%, which over the years wears the battery more than "
            + "cycling between two thresholds. Android doesn't give a normal app (without root, and this one isn't) "
            + "control over charging: no app can switch the charger on or off by itself. What it can do is remind "
            + "you, so you unplug and plug back in by hand.", 12, C_MUTED, false), lp(6));
        CheckBox battGuard = new CheckBox(this);
        battGuard.setText("Remind me not to keep it charging at 100%");
        battGuard.setButtonTintList(ColorStateList.valueOf(C_ACCENT));
        battGuard.setChecked(cfg.prefs.getBoolean("battery_guard_enabled", false));
        battGuard.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton b, boolean checked) {
                cfg.prefs.edit().putBoolean("battery_guard_enabled", checked).apply();
            }
        });
        batteryCard.addView(battGuard, lp(10));
        batteryCard.addView(text("Remind me to unplug above", 13, C_TEXT, false), lp(10));
        batteryCard.addView(prefSpinner("battery_guard_high", new String[]{"60%", "70%", "80%", "90%"},
            new int[]{60, 70, 80, 90}, 80), lp(4));
        batteryCard.addView(text("Remind me to plug back in below", 13, C_TEXT, false), lp(10));
        batteryCard.addView(prefSpinner("battery_guard_low", new String[]{"20%", "30%", "40%", "50%"},
            new int[]{20, 30, 40, 50}, 30), lp(4));
        batteryStatus = text("", 12, C_MUTED, false);
        batteryCard.addView(batteryStatus, lp(10));
        root.addView(batteryCard, lp(14));

        // ---- avanzate ----
        LinearLayout advCard = card();
        advCard.addView(text("Advanced", 16, C_TEXT, true));
        CheckBox noSec = new CheckBox(this);
        noSec.setText("proot without seccomp (only if the server hangs on start)");
        noSec.setButtonTintList(ColorStateList.valueOf(C_ACCENT));
        noSec.setChecked(cfg.noSeccomp());
        noSec.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton b, boolean checked) {
                cfg.setNoSeccomp(checked);
            }
        });
        advCard.addView(noSec, lp(10));
        advCard.addView(button("Repair: reinstall the Debian system (data and photos stay)", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                confirmRepair();
            }
        }), lp(10));

        advCard.addView(text("Network", 14, C_TEXT, true), lp(20));
        advCard.addView(text("Some Wi-Fi routers (parental-control / access-profile filters) answer requests for "
            + "external domain names with a wrong address instead of blocking them outright: the server still works "
            + "on the local network, but things like checking for updates fail. If that happens here, this asks a "
            + "public server (Google) for domain names instead of the router.", 12, C_MUTED, false), lp(4));
        dnsStatus = text("", 12, C_MUTED, false);
        advCard.addView(dnsStatus, lp(8));
        advCard.addView(button("Fix it", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dnsDialog();
            }
        }), lp(6));
        root.addView(advCard, lp(14));

        // ---- log e diagnostica ----
        LinearLayout logsCard = card();
        logsCard.addView(text("Logs and diagnostics", 16, C_TEXT, true));
        LinearLayout row2 = new LinearLayout(this);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        row2.setGravity(Gravity.CENTER_VERTICAL);
        source = new Spinner(this);
        source.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item,
            new String[]{"Setup", "PostgreSQL", "Valkey", "Immich", "Diagnostics"}));
        source.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                lastLog = "";
                refresh();
            }

            @Override
            public void onNothingSelected(AdapterView<?> p) {
            }
        });
        surface(source);
        row2.addView(source, rowItem(true));
        LinearLayout.LayoutParams diagBtnLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        diagBtnLp.leftMargin = dp(10);
        row2.addView(button("Run diagnostics", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                runDiagnosis();
            }
        }), diagBtnLp);
        logsCard.addView(row2, lp(12));

        logView = text("", 11, Color.parseColor("#222222"), false);
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setBackground(shape(C_SURFACE, 18));
        logView.setPadding(dp(10), dp(10), dp(10), dp(10));
        logView.setTextIsSelectable(true);
        logsCard.addView(logView, lp(10));
        root.addView(logsCard, lp(14));

        root.addView(text("Machine learning is turned off automatically: it is too heavy for this phone, so there is "
            + "no smart search or face recognition.", 12, C_MUTED, false), lp(18));
        return sv;
    }

    // ------------------------------------------------------------------ aggiornamento

    private void refresh() {
        // la pagina web ha cambiato un'impostazione mentre la schermata è aperta: la si ricostruisce (se non si sta
        // scrivendo in un campo), così interruttori e menu non mostrano valori vecchi
        if (remoteRevSeen != Remote.rev && !(getCurrentFocus() instanceof EditText)) {
            recreate();
            return;
        }
        Stack.State s = Stack.I.state();
        boolean installed = Stack.installed(cfg);
        String label;
        int color;
        switch (s) {
            case INSTALLING:
                label = "Installing";
                color = C_WARN;
                break;
            case STARTING:
                label = "Starting";
                color = C_WARN;
                break;
            case RUNNING:
                label = "Running";
                color = C_OK;
                break;
            case STOPPING:
                label = "Stopping";
                color = C_WARN;
                break;
            case ERROR:
                label = "Error";
                color = C_ERR;
                break;
            default:
                label = installed ? "Stopped" : "Not installed";
                color = C_MUTED;
                break;
        }
        status.setText(label);
        if (!statusColorShown || color != shownStatusColor) {
            if (statusColorShown) animateColor(status, shownStatusColor, color); else status.setTextColor(color);
            shownStatusColor = color;
            statusColorShown = true;
        }
        detail.setText(s == Stack.State.IDLE && !installed ? "Press the button to install (needs Internet)." : Stack.I.detail());

        int pct = Stack.I.progress();
        bar.setVisibility(pct >= 0 ? View.VISIBLE : View.GONE);
        int shownPct = Math.max(0, pct);
        if (shownPct != bar.getProgress()) {
            ObjectAnimator.ofInt(bar, "progress", bar.getProgress(), shownPct).setDuration(300).start();
        }

        boolean idle = s == Stack.State.IDLE || s == Stack.State.ERROR;
        mainBtn.setText(idle ? (installed ? "Start the server" : "Install and start") : "Stop the server");
        setEnabledLook(mainBtn, s != Stack.State.STOPPING);
        setEnabledLook(openBtn, s == Stack.State.RUNNING);

        StringBuilder u = new StringBuilder();
        List<String> ips = Util.ipv4();
        if (ips.isEmpty()) u.append("No Wi-Fi network: reachable only from this phone.\n");
        for (String ip : ips) u.append("http://").append(ip.substring(ip.indexOf(' ') + 1)).append(':').append(cfg.port()).append("   (").append(ip.substring(0, ip.indexOf(' '))).append(")\n");
        u.append("http://127.0.0.1:").append(cfg.port()).append("   (this phone)");
        urls.setText(u.toString());

        health.setText("Battery optimization: " + (Health.ignoringBattery(this) ? "excluded (ok)" : "active (Android may stop the server)")
            + "\nChild process restrictions: " + Health.phantomText(this));
        int spaceLvl = Health.spaceLevel(cfg.files);
        storage.setText("Storage: " + Health.spaceText(cfg.files));
        storage.setTextColor(spaceLvl == 1 ? C_ERR : spaceLvl == 0 ? C_WARN : C_MUTED);

        bridgeStatus.setText(DcimMode.status(cfg) + "\n" + MediaScan.status());
        boolean pending = cfg.dcimMigrationPending();
        boolean jobPending = DcimMode.migrationJobPending(cfg);
        migrationCard.setVisibility(pending || jobPending ? View.VISIBLE : View.GONE);
        if (pending) {
            migrationText.setText("Your originals are still in the app's private storage, where Google Photos can't "
                + "see them. Move them to DCIM/Immich: photos and database stay, the server restarts.");
            migrationBtn.setText("Move the originals to DCIM/Immich");
        } else if (jobPending) {
            migrationText.setText(DcimMode.status(cfg));
            migrationBtn.setText("Done");
        }
        boolean storageOk = checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            == PackageManager.PERMISSION_GRANTED;
        checklist.setText(
            "1. " + (installed ? "✓" : "○") + " Install and start the server (button above; first time 10–15 minutes, keep it plugged in)\n"
            + "2. " + (storageOk && Health.ignoringBattery(this) ? "✓" : "○") + " Permissions: Storage "
            + (storageOk ? "granted" : "NOT granted") + ", battery optimization "
            + (Health.ignoringBattery(this) ? "excluded" : "still active") + " (buttons below; Android 14+: also "
            + "Developer options → Disable child process restrictions)\n"
            + "3. ○ Google Photos on this Pixel: backup on, Storage saver quality (Pixel 2–5), and back up the "
            + "\"admin\" folder (Settings → Backup → Back up device folders)\n"
            + "4. ○ Create the Immich admin account at the address above, then connect the family phones to it "
            + "and turn on backup there");

        String us = Updater.status();
        if (us.isEmpty() && !cfg.prefs.getBoolean("update_check", true)) us = "Automatic checks are off.";
        if (us.startsWith("Could not check for updates")) us += " If this keeps happening, see Network under Advanced.";
        updateStatus.setText("Installed: Immich " + (installedVersion.isEmpty() ? "(not yet)" : installedVersion)
            + (us.isEmpty() ? "" : "\n" + us));
        Updater.Release up = Updater.available();
        setEnabledLook(updateBtn, up != null && !Updater.busy());
        updateBtn.setText(Updater.busy() ? "Downloading…" : up == null ? "Update" : up.rebuild ? "Install the new build"
            : "Update to " + up.tag);
        Intent confirm = Updater.takeConfirm();
        if (confirm != null) {
            try {
                startActivity(confirm);
            } catch (Exception e) {
                Toast.makeText(this, "Android's install window didn't open: " + e.getMessage(), Toast.LENGTH_LONG).show();
            }
        }

        String rs = Remote.describe(cfg);
        if (!rs.contentEquals(remoteStatus.getText())) remoteStatus.setText(rs); // selezionabile: non ad ogni secondo

        batteryStatus.setText("Battery now: " + BatteryGuard.statusText(this));
        dnsStatus.setText("Private DNS: " + Health.privateDnsText(this));

        String txt = currentLog();
        if (!txt.equals(lastLog)) {
            lastLog = txt;
            logView.setText(txt.isEmpty() ? "(empty)" : txt);
        }
    }

    private String currentLog() {
        int i = source.getSelectedItemPosition();
        if (i == 4) return diagText;
        String[] files = {"setup.log", "postgres.log", "valkey.log", "immich.log"};
        return Util.tail(new File(cfg.logs, files[Math.max(0, i)]), 6000);
    }

    // ------------------------------------------------------------------ azioni

    private void toggle() {
        Stack.State s = Stack.I.state();
        if (s == Stack.State.IDLE || s == Stack.State.ERROR) {
            startForegroundService(new Intent(this, ServerService.class).setAction(ServerService.ACTION_START));
        } else {
            startService(new Intent(this, ServerService.class).setAction(ServerService.ACTION_STOP));
        }
    }

    private void runDiagnosis() {
        source.setSelection(4);
        diagText = "Running diagnostics…";
        refresh();
        new Thread(new Runnable() {
            @Override
            public void run() {
                final String r = Stack.I.diagnose(cfg);
                handler.post(new Runnable() {
                    @Override
                    public void run() {
                        diagText = r;
                        refresh();
                    }
                });
            }
        }).start();
    }

    private void confirmRepair() {
        new AlertDialog.Builder(this)
            .setTitle("Repair")
            .setMessage("Stops the server and deletes the Debian system and the Immich package, then reinstalls them at the "
                + "next start (needs Internet and 10-30 minutes). The database and the photos are NOT touched.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Repair", new DialogInterface.OnClickListener() {
                @Override
                public void onClick(DialogInterface d, int w) {
                    startService(new Intent(MainActivity.this, ServerService.class).setAction(ServerService.ACTION_STOP));
                    Stack.I.repair(cfg, new Runnable() {
                        @Override
                        public void run() {
                            handler.post(new Runnable() {
                                @Override
                                public void run() {
                                    Toast.makeText(MainActivity.this, "Done: press Install and start", Toast.LENGTH_LONG).show();
                                }
                            });
                        }
                    });
                }
            })
            .show();
    }

    private void batterySettings() {
        try {
            if (!Health.ignoringBattery(this)) {
                startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + getPackageName())));
            } else {
                startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            }
        } catch (Exception e) {
            Toast.makeText(this, "Open Settings → Apps → Immich Server → Battery → Unrestricted", Toast.LENGTH_LONG).show();
        }
    }

    private void phantomDialog() {
        final boolean canWrite = Health.canWriteSecure(this);
        String msg = "Since Android 12 the system kills an app's \"child\" processes when there are more than 32: PostgreSQL, "
            + "Valkey, Node.js and ffmpeg start many, so without this setting the server stops at random.\n\n"
            + "Now: " + Health.phantomText(this) + "\n\n"
            + "Easiest way (Android 14+): Settings → System → Developer options → \"Disable child process restrictions\".\n\n"
            + "Or, from a PC with the phone connected:\n" + Health.adbCommands(this);
        AlertDialog.Builder b = new AlertDialog.Builder(this)
            .setTitle("Child process restrictions")
            .setMessage(msg)
            .setNeutralButton("Copy adb commands", new DialogInterface.OnClickListener() {
                @Override
                public void onClick(DialogInterface d, int w) {
                    ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                    cm.setPrimaryClip(ClipData.newPlainText("adb", Health.adbCommands(MainActivity.this)));
                    Toast.makeText(MainActivity.this, "Copied", Toast.LENGTH_SHORT).show();
                }
            })
            .setNegativeButton("Close", null);
        if (canWrite) {
            b.setPositiveButton("Turn off now", new DialogInterface.OnClickListener() {
                @Override
                public void onClick(DialogInterface d, int w) {
                    boolean ok = Health.setPhantomRestrictions(MainActivity.this, false);
                    Toast.makeText(MainActivity.this, ok ? "Done" : "Failed", Toast.LENGTH_SHORT).show();
                }
            });
        }
        b.show();
    }

    private void dnsDialog() {
        final boolean canWrite = Health.canWriteSecure(this);
        final boolean onPublic = Health.usingPublicDns(this);
        String msg = "Some routers block or mis-answer requests for external domain names (github.com, google.com, "
            + "...) for specific devices, as a parental-control or access-profile filter, while still letting the "
            + "phone reach the internet directly by IP address: checking for Immich updates (and possibly Google "
            + "Photos backup from this phone) can fail even though the server itself works fine. Asking a public "
            + "server for domain names instead of the router usually gets around it.\n\n"
            + "Now: Private DNS " + Health.privateDnsText(this) + ".\n\n"
            + "Easiest way: Settings → Network & internet → Private DNS → Private DNS provider hostname → \""
            + Health.PUBLIC_DNS_HOST + "\".\n\n"
            + "Or, from a PC with the phone connected:\n" + Health.dnsAdbCommands(this);
        AlertDialog.Builder b = new AlertDialog.Builder(this)
            .setTitle("Network")
            .setMessage(msg)
            .setNeutralButton("Copy adb commands", new DialogInterface.OnClickListener() {
                @Override
                public void onClick(DialogInterface d, int w) {
                    ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                    cm.setPrimaryClip(ClipData.newPlainText("adb", Health.dnsAdbCommands(MainActivity.this)));
                    Toast.makeText(MainActivity.this, "Copied", Toast.LENGTH_SHORT).show();
                }
            })
            .setNegativeButton("Close", null);
        if (canWrite) {
            if (onPublic) {
                b.setPositiveButton("Use the Wi-Fi network's own DNS", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        boolean ok = Health.clearPrivateDns(MainActivity.this);
                        Toast.makeText(MainActivity.this, ok ? "Done" : "Failed", Toast.LENGTH_SHORT).show();
                    }
                });
            } else {
                b.setPositiveButton("Use public DNS now", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        boolean ok = Health.setPublicDns(MainActivity.this, Health.PUBLIC_DNS_HOST);
                        Toast.makeText(MainActivity.this, ok ? "Done: press Check now in Updates in a moment" : "Failed",
                            Toast.LENGTH_LONG).show();
                    }
                });
            }
        }
        b.show();
    }
}
