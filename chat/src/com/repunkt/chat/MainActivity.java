package com.repunkt.chat;

import android.Manifest;
import android.app.Activity;
import android.app.NotificationManager;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.media.MediaPlayer;
import android.media.MediaRecorder;
import android.os.Bundle;
import android.os.Handler;
import android.os.SystemClock;
import android.text.InputType;
import android.text.Layout;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import com.repunkt.ui.Input;
import com.repunkt.ui.Ui;
import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Chat: Signal, Telegram & Co. ueber die eigene Matrix-Gateway, im Stil der Nachrichten-App.
 *
 * Liste: Gespraeche, neueste oben, Zaehler fuer Ungelesenes. Punkt oeffnet.
 * Gespraech: hoch/runter von Nachricht zu Nachricht (oben: aeltere laden), unten raus oder # = schreiben,
 * * = Spraakbericht aufnehmen, Punkt = Aktionen (abspielen, Bild ansehen, antworten). Zurueck = Liste.
 * Schreiben: Punkt sendet, Zurueck behaelt den Entwurf.
 * Aufnahme: Punkt oder * sendet, Zurueck verwirft.
 */
public class MainActivity extends Activity {
    static final int LISTE = 0, FADEN = 1, SCHREIBEN = 2, MENUE = 3, AUFNAHME = 4, BILD = 5, LEER = 6;
    static final long MAX_AUFNAHME = 2 * 60 * 1000;

    final ExecutorService bg = Executors.newSingleThreadExecutor();
    final Handler h = new Handler();
    Gw gw;
    Zeilen zeilen;
    Faden fadenView;
    Ui.Rows liste;
    Input eingabe;
    TextView toast, hinweis, kopf;
    LinearLayout spalte, box;
    Anzeige anzeige;
    ImageView bild;
    int modus = LISTE;

    // Zustand
    JSONArray raeume = new JSONArray();
    long version;
    String raum, raumName = "", vorher; // offenes Gespraech, Name, Token fuer aeltere Nachrichten
    final List<Faden.B> nachrichten = new ArrayList<>();
    final Map<String, String> entwuerfe = new HashMap<>();
    boolean laedtAelter;
    volatile boolean sichtbar;
    Thread warter;
    List<Runnable> aktionen = new ArrayList<>();

    // Aufnahme / Wiedergabe
    MediaRecorder rec;
    MediaPlayer play;
    File aufnahme;
    long aufnahmeStart;
    String spieltEvent;

    TextView text(float px, int farbe) {
        TextView t = new TextView(this);
        t.setTypeface(Ui.FONT);
        t.setTextSize(TypedValue.COMPLEX_UNIT_PX, px * Ui.scale(this));
        t.setTextColor(farbe);
        return t;
    }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
        zeilen = new Zeilen(this);
        fadenView = new Faden(this);
        liste = new Ui.Rows(this);
        anzeige = new Anzeige();
        bild = new ImageView(this);
        bild.setScaleType(ImageView.ScaleType.FIT_CENTER);
        eingabe = new Input(this, getString(R.string.write_message));
        eingabe.setHintTextColor(Ui.FAINT);
        eingabe.setBackground(null);
        box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(Ui.ROW_X - 4, 0, 5, 12);
        box.addView(eingabe, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        // Vaste kop met de gespreksnaam (scrollt niet mee); scheidingslijntje eronder.
        float sk = Ui.scale(this);
        kopf = text(18, Ui.FG);
        kopf.setSingleLine(true);
        kopf.setEllipsize(TextUtils.TruncateAt.END);
        kopf.setPadding((int) (10 * sk), (int) (5 * sk), (int) (8 * sk), (int) (5 * sk));
        View streep = new View(this);
        streep.setBackgroundColor(Ui.FAINT);
        spalte = new LinearLayout(this);
        spalte.setOrientation(LinearLayout.VERTICAL);
        spalte.addView(kopf, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        spalte.addView(streep, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, (int) sk)));
        spalte.addView(fadenView, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        spalte.addView(box, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        hinweis = text(20, Ui.DIM);
        hinweis.setGravity(Gravity.CENTER);
        hinweis.setPadding(16, 16, 16, 16);
        toast = text(16, Ui.DIM);
        toast.setGravity(Gravity.CENTER);
        toast.setPadding(5, 4, 5, 4);
        toast.setSingleLine(true);
        FrameLayout root = new FrameLayout(this);
        root.addView(zeilen);
        root.addView(spalte);
        root.addView(liste);
        root.addView(anzeige);
        root.addView(bild);
        root.addView(hinweis, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        root.addView(toast, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));
        setContentView(root);
        toast.setVisibility(View.GONE);
        String[] rechte = {Manifest.permission.RECORD_AUDIO, Manifest.permission.WRITE_EXTERNAL_STORAGE};
        for (String r : rechte) if (checkSelfPermission(r) != PackageManager.PERMISSION_GRANTED) { requestPermissions(rechte, 1); break; }
        zeige(LISTE);
    }

    @Override public void onRequestPermissionsResult(int c, String[] p, int[] r) { verbinden(); }

    @Override protected void onResume() {
        super.onResume();
        Ui.window(this);
        toast.setBackgroundColor(Ui.BG);
        bild.setBackgroundColor(Ui.BG);
        hinweis.setBackgroundColor(Ui.BG);
        sichtbar = true;
        Melder.appOffen = true;
        ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).cancel(Melder.JOB);
        verbinden();
    }

    @Override protected void onPause() {
        super.onPause();
        sichtbar = false;
        Melder.appOffen = false;
        if (modus == SCHREIBEN && raum != null) entwuerfe.put(raum, eingabe.getText().toString());
        if (modus == AUFNAHME) aufnahmeVerwerfen();
        spielStop();
        if (warter != null) warter.interrupt();
        warter = null;
    }

    @Override protected void onDestroy() { bg.shutdown(); super.onDestroy(); }

    /** Zugangsdaten laden, Liste holen und solange sichtbar auf Neues warten. */
    void verbinden() {
        gw = Gw.laden(this);
        Melder.planen(this);
        if (gw == null) { zeige(LEER); hinweis.setText(getString(R.string.not_set_up, Gw.DATEI)); return; }
        if (modus == LEER) zeige(LISTE);
        ladeListe();
        if (modus == FADEN || modus == SCHREIBEN) ladeFaden(false);
        if (warter == null) {
            final Gw g = gw;
            warter = new Thread(() -> {
                long seit = version;
                while (sichtbar && !Thread.currentThread().isInterrupted()) {
                    try {
                        long v = g.warten(seit, 50);
                        if (v != seit) {
                            seit = v;
                            runOnUiThread(() -> { ladeListe(); if (modus == FADEN) ladeFaden(false); });
                        }
                    } catch (Exception e) {
                        try { Thread.sleep(15000); } catch (InterruptedException x) { return; }
                    }
                }
            });
            warter.start();
        }
    }

    void zeige(int m) {
        modus = m;
        boolean schreibt = m == SCHREIBEN;
        zeilen.setVisibility(m == LISTE ? View.VISIBLE : View.GONE);
        spalte.setVisibility(m == FADEN || schreibt ? View.VISIBLE : View.GONE);
        box.setVisibility(schreibt ? View.VISIBLE : View.GONE);
        liste.setVisibility(m == MENUE ? View.VISIBLE : View.GONE);
        anzeige.setVisibility(m == AUFNAHME ? View.VISIBLE : View.GONE);
        bild.setVisibility(m == BILD ? View.VISIBLE : View.GONE);
        hinweis.setVisibility(m == LEER ? View.VISIBLE : View.GONE);
        // Ausserhalb des Antwortfelds darf die Tastatur keine Verbindung zum (versteckten) Feld behalten: sonst faengt
        // die Punkt-Tastatur * (Sonderzeichen) ab, bevor die App die Taste sieht.
        android.view.inputmethod.InputMethodManager imm =
            (android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        eingabe.setFocusable(schreibt);
        eingabe.setFocusableInTouchMode(schreibt);
        if (schreibt) {
            eingabe.requestFocus(); eingabe.setSelection(eingabe.getText().length());
            imm.restartInput(eingabe);
        } else {
            eingabe.hideKeyboard();
            View f = m == LISTE ? zeilen : m == FADEN ? fadenView : m == MENUE ? liste : m == AUFNAHME ? anzeige : m == BILD ? bild : hinweis;
            f.setFocusable(true);
            f.requestFocus();
            imm.restartInput(f);
        }
    }

    final Runnable toastWeg = () -> toast.setVisibility(View.GONE);

    void melde(String s) {
        toast.setText(s);
        toast.setVisibility(View.VISIBLE);
        h.removeCallbacks(toastWeg);
        h.postDelayed(toastWeg, 3000);
    }

    void fehler(Exception e) {
        if (e instanceof Gw.Fehler && ((Gw.Fehler) e).code == 401) melde(getString(R.string.no_access));
        else if (e instanceof Gw.Fehler && ((Gw.Fehler) e).code == 403) melde(getString(R.string.blocked_by_access));
        else melde(getString(R.string.no_connection));
    }

    // ---------------------------------------------------------------- Liste

    static String dienst(String s) {
        switch (s) {
            case "signal": return "Signal";
            case "telegram": return "Telegram";
            case "whatsapp": return "WhatsApp";
            case "": return "Matrix";
            default: return s;
        }
    }

    static String wann(long ts) {
        Calendar c = Calendar.getInstance(), heute = Calendar.getInstance();
        c.setTimeInMillis(ts);
        boolean gleich = c.get(Calendar.YEAR) == heute.get(Calendar.YEAR) && c.get(Calendar.DAY_OF_YEAR) == heute.get(Calendar.DAY_OF_YEAR);
        return new SimpleDateFormat(gleich ? "HH:mm" : "d MMM HH:mm", Locale.getDefault()).format(new Date(ts));
    }

    void ladeListe() {
        final Gw g = gw;
        if (g == null) return;
        bg.execute(() -> {
            try {
                JSONObject o = g.raeume();
                runOnUiThread(() -> {
                    raeume = o.optJSONArray("rooms");
                    if (raeume == null) raeume = new JSONArray();
                    version = Math.max(version, o.optLong("version"));
                    zeigeListe();
                });
            } catch (Exception e) { runOnUiThread(() -> fehler(e)); }
        });
    }

    void zeigeListe() {
        Zeilen.Z alt = zeilen.current();
        Object altTag = alt == null ? null : alt.tag;
        List<Zeilen.Z> l = new ArrayList<>();
        int sel = 0, ungelesen = 0;
        for (int i = 0; i < raeume.length(); i++) { JSONObject r = raeume.optJSONObject(i); if (r != null) ungelesen += Math.max(0, r.optInt("unread")); }
        Melder.zaehler(this, ungelesen);
        for (int i = 0; i < raeume.length(); i++) {
            JSONObject r = raeume.optJSONObject(i);
            if (r == null) continue;
            String id = r.optString("id");
            dienste.put(id, r.optString("service"));
            String sub = dienst(r.optString("service")) + (r.optLong("ts") > 0 ? " · " + wann(r.optLong("ts")) : "") + " · " + vorschau(r.optString("preview"));
            boolean entwurf = entwuerfe.get(id) != null && !entwuerfe.get(id).trim().isEmpty();
            if (id.equals(altTag)) sel = l.size();
            l.add(new Zeilen.Z(r.optString("name"), sub, r.optInt("unread"), entwurf, id));
        }
        if (l.isEmpty()) l.add(new Zeilen.Z(getString(R.string.no_chats), null, 0, false, null));
        zeilen.set(l, sel, -1);
    }

    String vorschau(String p) {
        if (p.startsWith("🎤")) return getString(R.string.voice_message);
        if (p.startsWith("🖼")) return getString(R.string.photo);
        if (p.startsWith("🎞")) return getString(R.string.video);
        if (p.startsWith("🔒")) return getString(R.string.locked);
        return p;
    }

    // ---------------------------------------------------------------- Gespraech

    void oeffnen(String id, String name) {
        raum = id; raumName = name; vorher = null;
        kopf.setText(name);
        nachrichten.clear();
        fadenView.set(name, new ArrayList<>(), -1);
        zeige(FADEN);
        ladeFaden(true);
    }

    void schliessen() {
        raum = null;
        spielStop();
        zeige(LISTE);
        ladeListe();
    }

    /** Neueste Nachrichten holen (ersetzt den Faden; aeltere bleiben ueber 'vorher' erreichbar). */
    void ladeFaden(final boolean erstesMal) {
        final String r = raum;
        final Gw g = gw;
        if (r == null || g == null) return;
        bg.execute(() -> {
            try {
                JSONObject o = g.nachrichten(r, null);
                final List<Faden.B> l = bloecke(o.optJSONArray("messages"));
                final String weiter = o.optString("before", "");
                // gelesen vermerken (letzte Nachricht)
                if (!l.isEmpty()) try { g.gelesen(r, l.get(l.size() - 1).eid); } catch (Exception ignored) { }
                runOnUiThread(() -> {
                    if (!r.equals(raum)) return;
                    String alteWahl = fadenView.gewaehlt() == null ? null : fadenView.gewaehlt().eid;
                    boolean amEnde = fadenView.fokus < 0 || fadenView.fokus >= nachrichten.size() - 1;
                    nachrichten.clear();
                    nachrichten.addAll(l);
                    vorher = weiter;
                    int start = -1;
                    if (!erstesMal && !amEnde && alteWahl != null)
                        for (int i = 0; i < l.size(); i++) if (l.get(i).eid.equals(alteWahl)) start = i;
                    fadenView.set(raumName, new ArrayList<>(nachrichten), start);
                });
            } catch (Exception e) { runOnUiThread(() -> fehler(e)); }
        });
    }

    /** Aeltere Nachrichten vorn anfuegen (oben aus dem Faden heraus). */
    void ladeAelter() {
        final String r = raum, v = vorher;
        final Gw g = gw;
        if (r == null || g == null || v == null || v.isEmpty() || laedtAelter) { if (v != null && v.isEmpty()) melde(getString(R.string.start_of_chat)); return; }
        laedtAelter = true;
        melde(getString(R.string.loading));
        bg.execute(() -> {
            try {
                JSONObject o = g.nachrichten(r, v);
                final List<Faden.B> l = bloecke(o.optJSONArray("messages"));
                final String weiter = o.optString("before", "");
                runOnUiThread(() -> {
                    laedtAelter = false;
                    if (!r.equals(raum)) return;
                    nachrichten.addAll(0, l);
                    vorher = weiter;
                    fadenView.set(raumName, new ArrayList<>(nachrichten), Math.max(0, l.size() - 1));
                    if (l.isEmpty()) melde(getString(R.string.start_of_chat));
                });
            } catch (Exception e) { runOnUiThread(() -> { laedtAelter = false; fehler(e); }); }
        });
    }

    List<Faden.B> bloecke(JSONArray a) {
        List<Faden.B> l = new ArrayList<>();
        if (a == null) return l;
        Set<String> andere = new HashSet<>();
        for (int i = 0; i < a.length(); i++) { JSONObject m = a.optJSONObject(i); if (m != null && !m.optBoolean("own")) andere.add(m.optString("from")); }
        boolean gruppe = andere.size() > 1; // Absender nur zeigen, wenn mehrere schreiben
        for (int i = 0; i < a.length(); i++) {
            JSONObject m = a.optJSONObject(i);
            if (m == null) continue;
            String art = m.optString("kind", "text"), body = m.optString("body");
            String t;
            switch (art) {
                case "voice": t = "🎤 " + getString(R.string.voice_message) + dauer(m.optInt("length_ms")); break;
                case "audio": t = "🎵 " + body + dauer(m.optInt("length_ms")); break;
                case "image": t = "🖼 " + getString(R.string.photo) + groesse(m.optInt("size")); break;
                case "video": t = "🎞 " + getString(R.string.video) + groesse(m.optInt("size")); break;
                case "file": t = "📎 " + body + groesse(m.optInt("size")); break;
                case "locked": t = "🔒 " + getString(R.string.locked); break;
                case "emote": t = "* " + m.optString("from") + " " + body; break;
                default: t = body;
            }
            boolean ich = m.optBoolean("own");
            String kopf = (gruppe && !ich ? m.optString("from") + " · " : "") + wann(m.optLong("ts"));
            Faden.B b = new Faden.B(i, t, kopf, ich, 0);
            b.eid = m.optString("id"); b.art = art; b.medium = !m.optString("media").isEmpty();
            l.add(b);
        }
        return l;
    }

    static String dauer(int ms) { if (ms <= 0) return ""; int s = (ms + 500) / 1000; return String.format(Locale.ROOT, " %d:%02d", s / 60, s % 60); }

    static String groesse(int b) { return b <= 0 ? "" : b < 1024 * 1024 ? " (" + (b + 1023) / 1024 + " kB)" : String.format(Locale.ROOT, " (%.1f MB)", b / 1048576f); }

    /** Punkt auf einer Nachricht: was man damit tun kann. */
    void nachrichtMenue() {
        final Faden.B b = fadenView.gewaehlt();
        List<Ui.Item> it = new ArrayList<>();
        aktionen = new ArrayList<>();
        if (b != null && b.medium && ("voice".equals(b.art) || "audio".equals(b.art))) {
            it.add(new Ui.Item(getString(R.string.play))); aktionen.add(() -> abspielen(b));
        }
        if (b != null && b.medium && "image".equals(b.art)) {
            it.add(new Ui.Item(getString(R.string.view_photo))); aktionen.add(() -> bildZeigen(b));
        }
        it.add(new Ui.Item(getString(R.string.reply))); aktionen.add(this::schreiben);
        it.add(new Ui.Item(getString(R.string.dictate))); aktionen.add(this::diktatStart);
        it.add(new Ui.Item(getString(R.string.record_voice))); aktionen.add(this::aufnahmeStart);
        it.add(new Ui.Item(getString(R.string.refresh))); aktionen.add(() -> { zeige(FADEN); ladeFaden(false); });
        liste.set(it, 0);
        liste.hint = "";
        zeige(MENUE);
    }

    // ---------------------------------------------------------------- Schreiben

    void schreiben() {
        eingabe.setSingleLine(false);
        eingabe.setMaxLines(4);
        eingabe.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        String e = entwuerfe.get(raum);
        eingabe.setText(e == null ? "" : e);
        zeige(SCHREIBEN);
    }

    int zeile(boolean letzte) {
        Layout l = eingabe.getLayout();
        if (l == null) return 0;
        return letzte ? l.getLineCount() - 1 : l.getLineForOffset(eingabe.getSelectionStart());
    }

    void senden() {
        final String t = eingabe.getText().toString().trim();
        if (t.isEmpty()) { melde(getString(R.string.please_enter_message)); return; }
        final String r = raum, txn = UUID.randomUUID().toString();
        final Gw g = gw;
        entwuerfe.remove(r);
        eingabe.setText("");
        zeige(FADEN);
        melde(getString(R.string.sending));
        bg.execute(() -> {
            try {
                g.senden(r, t, txn);
                runOnUiThread(() -> ladeFaden(false));
            } catch (Exception e) {
                runOnUiThread(() -> { entwuerfe.put(r, t); melde(getString(R.string.not_sent)); });
            }
        });
    }

    // ---------------------------------------------------------------- Spraakbericht

    final java.util.HashMap<String, String> dienste = new java.util.HashMap<>();
    String aufnahmeMime = "audio/mp4";
    boolean diktat; // true: Aufnahme wird transkribiert (Text), nicht als Sprachnachricht gesendet

    void aufnahmeStart() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 2);
            zeige(FADEN);
            return;
        }
        spielStop();
        diktat = false;
        // Signal nimmt Sprachnachrichten nur als AAC (ADTS) an, Telegram u. a. als MP4/M4A
        boolean adts = "signal".equals(dienste.get(raum));
        aufnahmeMime = adts ? "audio/aac" : "audio/mp4";
        aufnahme = new File(getCacheDir(), adts ? "aufnahme.aac" : "aufnahme.m4a");
        try {
            rec = new MediaRecorder();
            rec.setAudioSource(MediaRecorder.AudioSource.MIC);
            rec.setOutputFormat(adts ? MediaRecorder.OutputFormat.AAC_ADTS : MediaRecorder.OutputFormat.MPEG_4);
            rec.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            rec.setAudioSamplingRate(16000);
            rec.setAudioChannels(1);
            rec.setAudioEncodingBitRate(32000);
            rec.setMaxDuration((int) MAX_AUFNAHME);
            rec.setOnInfoListener((r, what, extra) -> { if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED) aufnahmeSenden(); });
            rec.setOutputFile(aufnahme.getPath());
            rec.prepare();
            rec.start();
        } catch (Exception e) {
            if (rec != null) rec.release();
            rec = null;
            zeige(FADEN);
            melde(getString(R.string.mic_unavailable));
            return;
        }
        aufnahmeStart = SystemClock.elapsedRealtime();
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        zeige(AUFNAHME);
        h.post(tick);
    }

    final Runnable tick = new Runnable() {
        @Override public void run() {
            if (modus != AUFNAHME) return;
            anzeige.invalidate();
            h.postDelayed(this, 250);
        }
    };

    boolean aufnahmeStop() {
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (rec == null) return false;
        boolean ok = true;
        try { rec.stop(); } catch (Exception e) { ok = false; } // zu kurz
        rec.release();
        rec = null;
        return ok;
    }

    void aufnahmeVerwerfen() {
        aufnahmeStop();
        diktat = false;
        if (aufnahme != null && !aufnahme.delete()) aufnahme.deleteOnExit();
        zeige(FADEN);
    }

    // ---------------------------------------------------------------- Diktat (Sprache zu Text)

    /** Wie die Aufnahme, aber das Ergebnis wird transkribiert; immer M4A (geht nicht als Audio in den Raum). */
    void diktatStart() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 2);
            zeige(FADEN);
            return;
        }
        spielStop();
        diktat = true;
        aufnahmeMime = "audio/mp4";
        aufnahme = new File(getCacheDir(), "diktat.m4a");
        try {
            rec = new MediaRecorder();
            rec.setAudioSource(MediaRecorder.AudioSource.MIC);
            rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            rec.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            rec.setAudioSamplingRate(16000);
            rec.setAudioChannels(1);
            rec.setAudioEncodingBitRate(32000);
            rec.setMaxDuration((int) MAX_AUFNAHME);
            rec.setOnInfoListener((r, what, extra) -> { if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED) diktatFertig(); });
            rec.setOutputFile(aufnahme.getPath());
            rec.prepare();
            rec.start();
        } catch (Exception e) {
            if (rec != null) rec.release();
            rec = null;
            diktat = false;
            zeige(FADEN);
            melde(getString(R.string.mic_unavailable));
            return;
        }
        aufnahmeStart = SystemClock.elapsedRealtime();
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        zeige(AUFNAHME);
        h.post(tick);
    }

    /** Aufnahme beenden, zur Gateway schicken, erkannten Text zum Bearbeiten ins Schreibfeld legen. */
    void diktatFertig() {
        final long ms = SystemClock.elapsedRealtime() - aufnahmeStart;
        boolean ok = aufnahmeStop();
        diktat = false;
        zeige(FADEN);
        if (!ok || ms < 700) {
            if (aufnahme != null && !aufnahme.delete()) aufnahme.deleteOnExit();
            melde(getString(R.string.too_short));
            return;
        }
        final File f = aufnahme;
        final String r = raum, mime = aufnahmeMime;
        final Gw g = gw;
        melde(getString(R.string.transcribing));
        bg.execute(() -> {
            String text = null;
            try { text = g.transkript(f, mime); } catch (Exception e) { }
            if (!f.delete()) f.deleteOnExit();
            final String t = text;
            runOnUiThread(() -> {
                if (t == null) { melde(getString(R.string.transcribe_failed)); return; }
                if (t.trim().isEmpty()) { melde(getString(R.string.transcribe_empty)); return; }
                if (r == null || !r.equals(raum)) return; // Raum inzwischen gewechselt
                String prev = entwuerfe.get(r);
                entwuerfe.put(r, (prev == null || prev.trim().isEmpty()) ? t : prev + " " + t);
                schreiben();
            });
        });
    }

    void aufnahmeSenden() {
        final long ms = SystemClock.elapsedRealtime() - aufnahmeStart;
        boolean ok = aufnahmeStop();
        zeige(FADEN);
        if (!ok || ms < 700) { melde(getString(R.string.too_short)); return; }
        final File f = aufnahme;
        final String r = raum, mime = aufnahmeMime;
        final Gw g = gw;
        melde(getString(R.string.sending));
        bg.execute(() -> {
            try {
                g.sprache(r, f, ms, mime);
                if (!f.delete()) f.deleteOnExit();
                runOnUiThread(() -> ladeFaden(false));
            } catch (Exception e) { runOnUiThread(() -> melde(getString(R.string.not_sent))); }
        });
    }

    void abspielen(final Faden.B b) {
        zeige(FADEN);
        spielStop();
        final String r = raum;
        final Gw g = gw;
        final File f = new File(getCacheDir(), "spiel.m4a");
        melde(getString(R.string.loading));
        bg.execute(() -> {
            try {
                g.medium(r, b.eid, f);
                runOnUiThread(() -> {
                    try {
                        play = new MediaPlayer();
                        play.setDataSource(f.getPath());
                        play.setOnCompletionListener(m -> spielStop());
                        play.prepare();
                        play.start();
                        spieltEvent = b.eid;
                        melde(getString(R.string.playing));
                    } catch (Exception e) { spielStop(); melde(getString(R.string.not_playable)); }
                });
            } catch (Exception e) { runOnUiThread(() -> fehler(e)); }
        });
    }

    void spielStop() {
        if (play != null) { try { play.release(); } catch (Exception ignored) { } play = null; }
        spieltEvent = null;
        File f = new File(getCacheDir(), "spiel.m4a");
        if (f.exists() && !f.delete()) f.deleteOnExit(); // keine leserlichen Bijlagen liegen lassen
    }

    // ---------------------------------------------------------------- Foto

    void bildZeigen(final Faden.B b) {
        zeige(FADEN);
        final String r = raum;
        final Gw g = gw;
        final File f = new File(getCacheDir(), "bild");
        melde(getString(R.string.loading));
        bg.execute(() -> {
            try {
                g.medium(r, b.eid, f);
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inJustDecodeBounds = true;
                BitmapFactory.decodeFile(f.getPath(), o);
                int s = 1;
                while (o.outWidth / (s * 2) >= 320 && o.outHeight / (s * 2) >= 240) s *= 2;
                o = new BitmapFactory.Options();
                o.inSampleSize = s;
                final Bitmap bm = BitmapFactory.decodeFile(f.getPath(), o);
                if (!f.delete()) f.deleteOnExit();
                runOnUiThread(() -> {
                    if (bm == null) { melde(getString(R.string.not_viewable)); return; }
                    bild.setImageBitmap(bm);
                    zeige(BILD);
                });
            } catch (Exception e) { runOnUiThread(() -> fehler(e)); }
        });
    }

    // ---------------------------------------------------------------- Tasten

    @Override public boolean dispatchKeyEvent(KeyEvent e) {
        if (modus == SCHREIBEN && e.getAction() == KeyEvent.ACTION_DOWN) {
            int c = e.getKeyCode();
            if (c == KeyEvent.KEYCODE_DPAD_CENTER || c == KeyEvent.KEYCODE_ENTER) { senden(); return true; }
            if (c == KeyEvent.KEYCODE_BACK && eingabe.getText().length() == 0) { entwuerfe.remove(raum); zeige(FADEN); return true; }
            if (c == KeyEvent.KEYCODE_DPAD_UP && zeile(false) == 0) { entwuerfe.put(raum, eingabe.getText().toString()); zeige(FADEN); return true; }
        }
        return super.dispatchKeyEvent(e);
    }

    int schreibenBeimLoslassen = -1;

    @Override public boolean onKeyLongPress(int c, KeyEvent e) {
        // 1 gedrueckt halten = diktieren (push-to-talk); Audio gibt es nur noch im Menue
        if (c == KeyEvent.KEYCODE_1 && modus == FADEN) { diktatStart(); return true; }
        return super.onKeyLongPress(c, e);
    }

    @Override public boolean onKeyUp(int c, KeyEvent e) {
        // 1 loslassen beendet das Diktat (push-to-talk). Ein kurzer Tipp (ohne Long-Press) macht nichts.
        if (c == KeyEvent.KEYCODE_1) {
            if (modus == AUFNAHME && diktat) diktatFertig();
            return true;
        }
        if (c == schreibenBeimLoslassen) {
            schreibenBeimLoslassen = -1;
            if (modus == FADEN) schreiben();
            return true;
        }
        return super.onKeyUp(c, e);
    }

    @Override public boolean onKeyDown(int c, KeyEvent e) {
        switch (modus) {
            case LISTE:
                switch (c) {
                    case KeyEvent.KEYCODE_DPAD_UP: zeilen.move(-1); return true;
                    case KeyEvent.KEYCODE_DPAD_DOWN: zeilen.move(1); return true;
                    case KeyEvent.KEYCODE_STAR: ladeListe(); melde(getString(R.string.refreshing)); return true;
                    case KeyEvent.KEYCODE_DPAD_CENTER: case KeyEvent.KEYCODE_ENTER: {
                        Zeilen.Z z = zeilen.current();
                        if (z != null && z.tag != null) oeffnen((String) z.tag, z.text);
                        return true;
                    }
                }
                break;
            case FADEN:
                switch (c) {
                    case KeyEvent.KEYCODE_DPAD_UP: if (!fadenView.bewegen(-1)) ladeAelter(); return true;
                    // Antwortfeld erst beim Loslassen oeffnen: sonst bekommt die Tastatur das Loslassen (# oeffnet dort ein Menue)
                    case KeyEvent.KEYCODE_DPAD_DOWN: if (!fadenView.bewegen(1)) { e.startTracking(); schreibenBeimLoslassen = c; } return true;
                    case KeyEvent.KEYCODE_DPAD_CENTER: case KeyEvent.KEYCODE_ENTER: nachrichtMenue(); return true;
                    case KeyEvent.KEYCODE_POUND: e.startTracking(); schreibenBeimLoslassen = c; return true;
                    case KeyEvent.KEYCODE_1: e.startTracking(); return true; // halten: diktieren (Mikrofon auf der 1)
                    case KeyEvent.KEYCODE_BACK: if (play != null) { spielStop(); melde(getString(R.string.stopped)); } else schliessen(); return true;
                }
                break;
            case MENUE:
                switch (c) {
                    case KeyEvent.KEYCODE_DPAD_UP: liste.move(-1); return true;
                    case KeyEvent.KEYCODE_DPAD_DOWN: liste.move(1); return true;
                    case KeyEvent.KEYCODE_BACK: zeige(FADEN); return true;
                    case KeyEvent.KEYCODE_DPAD_CENTER: case KeyEvent.KEYCODE_ENTER: {
                        int i = liste.selected();
                        if (i >= 0 && i < aktionen.size()) aktionen.get(i).run();
                        return true;
                    }
                }
                break;
            case AUFNAHME:
                switch (c) {
                    case KeyEvent.KEYCODE_DPAD_CENTER: case KeyEvent.KEYCODE_ENTER: if (diktat) diktatFertig(); else aufnahmeSenden(); return true;
                    case KeyEvent.KEYCODE_BACK: aufnahmeVerwerfen(); melde(getString(R.string.discarded)); return true;
                }
                return true;
            case BILD:
                if (c == KeyEvent.KEYCODE_BACK || c == KeyEvent.KEYCODE_DPAD_CENTER) { bild.setImageBitmap(null); zeige(FADEN); return true; }
                return true;
        }
        return super.onKeyDown(c, e);
    }

    /** Aufnahmeanzeige: roter Punkt, Laufzeit, Tastenhinweis. */
    final class Anzeige extends View {
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        final float k = Ui.scale(MainActivity.this);

        Anzeige() { super(MainActivity.this); setFocusable(true); setDefaultFocusHighlightEnabled(false); p.setTypeface(Ui.FONT); }

        @Override protected void onDraw(Canvas c) {
            c.drawColor(Ui.BG);
            float w = getWidth(), hh = getHeight();
            long ms = SystemClock.elapsedRealtime() - aufnahmeStart;
            p.setColor(0xffff3b30);
            if ((ms / 500) % 2 == 0) c.drawCircle(w / 2, hh * 0.3f, 14 * k, p);
            p.setColor(Ui.FG);
            p.setTextSize(48 * k);
            String t = dauer((int) ms).trim();
            if (t.isEmpty()) t = "0:00";
            c.drawText(t, (w - p.measureText(t)) / 2, hh * 0.3f + 70 * k, p);
            p.setTextSize(18 * k);
            p.setColor(Ui.DIM);
            String a = raumName;
            c.drawText(Ui.fit(p, a, w - 20), (w - Math.min(w - 20, p.measureText(a))) / 2, hh * 0.3f + 105 * k, p);
            String hint = getString(diktat ? R.string.dictate_hint : R.string.record_hint);
            p.setTextSize(15 * k);
            c.drawText(Ui.fit(p, hint, w - 10), Math.max(5, (w - p.measureText(hint)) / 2), hh - 10 * k, p);
        }
    }
}
