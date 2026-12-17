import android.app.SearchableInfo;
import android.content.AttributionSource;
import android.content.ComponentName;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Process;
import java.io.*;
import java.lang.reflect.Method;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;

/**
 * voiceBot app-search service. Runs as root via app_process on the Android side:
 *   CLASSPATH=/data/local/voicebot/vbsearch.dex app_process /system/bin VbSearch 8788
 * GET /health
 * GET /apps                      -> all searchable providers found on the box
 * GET /search?q=..&apps=k1,k2&limit=8&timeout=6000  -> JSON results with open intents
 * GET /control?action=media|seek|status|volume|subtitles|key  -> player control (media sessions / key events)
 * Search endpoints are read-only: only queries search-suggestion content providers (the same thing USearch does).
 */
public class VbSearch {
  static final Map<String, String[]> KNOWN = new LinkedHashMap<>(); // pkg -> {key, label}
  static {
    KNOWN.put("com.seena.app", new String[]{"seena", "Seena"});
    KNOWN.put("mobi.zona", new String[]{"zona", "Zona"});
    KNOWN.put("org.smarttube.stable", new String[]{"smarttube", "SmartTube"});
    KNOWN.put("ru.kinopoisk.tv", new String[]{"kinopoisk", "Кинопоиск"});
    KNOWN.put("ru.tiardev.kinotrend", new String[]{"kinotrend", "KinoTrend"});
    KNOWN.put("ru.yourok.num", new String[]{"num", "NUM"});
    KNOWN.put("top.rootu.lampa", new String[]{"lampa", "Lampa"});
    KNOWN.put("com.vk.tv", new String[]{"vk", "VK Видео"});
    KNOWN.put("com.lazycatsoftware.lmd", new String[]{"lmd", "LazyMedia"});
  }
  // searchables whose declared authority does not exist; real provider found during research
  static final Map<String, String> AUTH_OVERRIDE = new HashMap<>();
  static { AUTH_OVERRIDE.put("ru.zona.app.android.tv.search", "mobi.zona.TvSearchProvider"); }

  static class Prov {
    String key, label, pkg, auth, path, selection, action, data; ComponentName activity;
  }

  static Object am;
  static Method getExt, removeExt;
  static volatile List<Prov> provCache; static volatile long provTime;

  public static void main(String[] args) throws Exception {
    int port = args.length > 0 ? Integer.parseInt(args[0]) : 8788;
    am = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null);
    for (Method m : am.getClass().getMethods()) {
      if (m.getName().equals("getContentProviderExternal")) getExt = m;
      if (m.getName().equals("removeContentProviderExternalAsUser")) removeExt = m;
    }
    try { context(); } catch (Throwable t) { System.out.println("control: context init " + t); }
    Thread oa = new Thread(VbSearch::openAssist, "open-assist"); oa.setDaemon(true); oa.start();
    ServerSocket ss = new ServerSocket();
    ss.setReuseAddress(true);
    ss.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port));
    System.out.println("VbSearch listening on 127.0.0.1:" + port);
    ExecutorService pool = Executors.newCachedThreadPool();
    while (true) {
      Socket s = ss.accept();
      pool.execute(() -> { try { handle(s); } catch (Throwable t) { t.printStackTrace(); } finally { try { s.close(); } catch (IOException e) {} } });
    }
  }

  static void handle(Socket s) throws Exception {
    s.setSoTimeout(15000);
    BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
    String line = in.readLine();
    if (line == null) return;
    String l; while ((l = in.readLine()) != null && !l.isEmpty()) {}
    String[] parts = line.split(" ");
    String target = parts.length > 1 ? parts[1] : "/";
    String path = target, qs = "";
    int qi = target.indexOf('?'); if (qi >= 0) { path = target.substring(0, qi); qs = target.substring(qi + 1); }
    Map<String, String> p = new HashMap<>();
    for (String kv : qs.split("&")) { if (kv.isEmpty()) continue; int e = kv.indexOf('=');
      String k = URLDecoder.decode(e < 0 ? kv : kv.substring(0, e), "UTF-8"); String v = e < 0 ? "" : URLDecoder.decode(kv.substring(e + 1), "UTF-8"); p.put(k, v); }
    String body; int code = 200;
    try {
      if (path.equals("/health")) body = "{\"ok\":true}";
      else if (path.equals("/apps")) body = appsJson();
      else if (path.equals("/search")) body = search(p.getOrDefault("q", ""), p.getOrDefault("apps", ""),
          Integer.parseInt(p.getOrDefault("limit", "8")), Long.parseLong(p.getOrDefault("timeout", "6000")));
      else if (path.equals("/control")) body = control(p);
      else { code = 404; body = "{\"error\":\"not found\"}"; }
    } catch (Throwable t) { code = 500; body = "{\"error\":" + js(String.valueOf(t)) + "}"; }
    byte[] b = body.getBytes(StandardCharsets.UTF_8);
    OutputStream out = s.getOutputStream();
    out.write(("HTTP/1.1 " + code + " OK\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: " + b.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
    out.write(b); out.flush();
  }

  @SuppressWarnings("unchecked")
  static synchronized List<Prov> providers() throws Exception {
    if (provCache != null && System.currentTimeMillis() - provTime < 600000) return provCache;
    IBinder b = (IBinder) Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, "search");
    Object sm = Class.forName("android.app.ISearchManager$Stub").getMethod("asInterface", IBinder.class).invoke(null, b);
    List<SearchableInfo> list = (List<SearchableInfo>) sm.getClass().getMethod("getSearchablesInGlobalSearch").invoke(sm);
    List<Prov> out = new ArrayList<>();
    for (SearchableInfo si : list) {
      if (si.getSuggestAuthority() == null) continue;
      Prov pr = new Prov();
      pr.activity = si.getSearchActivity();
      pr.pkg = si.getSuggestPackage() != null ? si.getSuggestPackage() : pr.activity.getPackageName();
      String[] kl = KNOWN.get(pr.activity.getPackageName());
      pr.key = kl != null ? kl[0] : pr.activity.getPackageName();
      pr.label = kl != null ? kl[1] : pr.activity.getPackageName();
      pr.auth = AUTH_OVERRIDE.getOrDefault(si.getSuggestAuthority(), si.getSuggestAuthority());
      pr.path = si.getSuggestPath();
      pr.selection = si.getSuggestSelection();
      pr.action = si.getSuggestIntentAction();
      pr.data = si.getSuggestIntentData();
      out.add(pr);
    }
    provCache = out; provTime = System.currentTimeMillis();
    return out;
  }

  static String appsJson() throws Exception {
    StringBuilder sb = new StringBuilder("{\"apps\":[");
    boolean first = true;
    for (Prov p : providers()) {
      if (!first) sb.append(','); first = false;
      sb.append("{\"key\":").append(js(p.key)).append(",\"label\":").append(js(p.label)).append(",\"package\":").append(js(p.activity.getPackageName()))
        .append(",\"authority\":").append(js(p.auth)).append(",\"selection\":").append(js(p.selection)).append(",\"activity\":").append(js(p.activity.flattenToShortString())).append('}');
    }
    return sb.append("]}").toString();
  }

  static String search(String q, String apps, int limit, long timeout) throws Exception {
    Set<String> want = new HashSet<>(Arrays.asList(apps.split(",")));
    List<Prov> sel = new ArrayList<>();
    for (Prov p : providers()) if (apps.isEmpty() || want.contains(p.key) || want.contains(p.activity.getPackageName())) sel.add(p);
    ExecutorService ex = Executors.newFixedThreadPool(Math.max(1, sel.size()));
    Map<Prov, Future<String>> fs = new LinkedHashMap<>();
    long t0 = System.currentTimeMillis();
    for (Prov p : sel) fs.put(p, ex.submit(() -> queryProv(p, q, limit, t0 + timeout)));
    StringBuilder sb = new StringBuilder("{\"query\":").append(js(q)).append(",\"apps\":[");
    boolean first = true;
    for (Map.Entry<Prov, Future<String>> e : fs.entrySet()) {
      Prov p = e.getKey(); String res; String err = null; long left = Math.max(1, t0 + timeout + 300 - System.currentTimeMillis());
      try { res = e.getValue().get(left, TimeUnit.MILLISECONDS); } catch (TimeoutException te) { res = "[]"; err = "timeout"; e.getValue().cancel(true); }
      catch (ExecutionException ee) { res = "[]"; err = String.valueOf(ee.getCause()); }
      if (!first) sb.append(','); first = false;
      sb.append("{\"key\":").append(js(p.key)).append(",\"label\":").append(js(p.label)).append(",\"error\":").append(js(err)).append(",\"results\":").append(res).append('}');
    }
    ex.shutdownNow();
    return sb.append("],\"ms\":").append(System.currentTimeMillis() - t0).append('}').toString();
  }

  static String queryProv(Prov p, String q, int limit, long deadline) throws Exception {
    String err = null;
    for (int attempt = 0; attempt < 3 && System.currentTimeMillis() < deadline; attempt++) {
      try {
        String r = queryOnce(p, q, limit);
        if (r != null && !r.equals("[]")) return r;
        if (r != null && attempt >= 1) return r;
      } catch (Throwable t) { err = String.valueOf(t.getCause() != null ? t.getCause() : t); }
      Thread.sleep(400);
    }
    if (err != null) throw new Exception(err);
    return "[]";
  }

  static String col(Cursor c, String name) {
    int i = c.getColumnIndex(name); if (i < 0) return null;
    int t = c.getType(i); if (t == 0 || t == 4) return null;
    String v = c.getString(i); return (v == null || v.trim().isEmpty()) ? null : v.trim();
  }

  static String queryOnce(Prov p, String q, int limit) throws Exception {
    Uri.Builder ub = new Uri.Builder().scheme("content").authority(p.auth);
    if (p.path != null) ub.appendEncodedPath(p.path);
    ub.appendPath("search_suggest_query");
    if (p.selection == null) ub.appendPath(q);
    ub.appendQueryParameter("limit", String.valueOf(limit));
    Uri uri = ub.build();
    IBinder token = new Binder();
    Object holder = getExt.getParameterTypes().length == 4 ? getExt.invoke(am, p.auth, 0, token, "*cmd*") : getExt.invoke(am, p.auth, 0, token);
    if (holder == null) throw new Exception("no provider " + p.auth);
    Object provider = holder.getClass().getField("provider").get(holder);
    Cursor cur = null;
    try {
      Bundle extras = new Bundle();
      if (p.selection != null) { extras.putString("android:query-arg-sql-selection", p.selection); extras.putStringArray("android:query-arg-sql-selection-args", new String[]{q}); }
      Method qm = null; for (Method m : provider.getClass().getMethods()) if (m.getName().equals("query")) { qm = m; break; }
      int uid = Process.myUid();
      cur = (Cursor) qm.invoke(provider, AttributionSource.class.getConstructor(int.class, String.class, String.class).newInstance(uid, uid == 0 ? "root" : "com.android.shell", null), uri, null, extras, null);
      if (cur == null) return "[]";
      StringBuilder sb = new StringBuilder("["); int n = 0;
      while (cur.moveToNext() && n < limit) {
        String title = col(cur, "suggest_text_1"); if (title == null) continue;
        String sub = col(cur, "suggest_text_2");
        String img = col(cur, "suggest_result_card_image"); if (img == null) img = col(cur, "suggest_icon_1");
        if (img != null && !img.startsWith("http")) img = null;
        String year = col(cur, "suggest_production_year");
        String action = col(cur, "suggest_intent_action"); if (action == null) action = p.action; if (action == null) action = Intent.ACTION_VIEW;
        String data = col(cur, "suggest_intent_data"); if (data == null) data = p.data;
        String dataId = col(cur, "suggest_intent_data_id");
        if (dataId != null) data = (data == null ? "content://" + p.auth : data) + "/" + Uri.encode(dataId);
        String extra = col(cur, "suggest_intent_extra_data");
        Intent it = new Intent(action);
        it.setComponent(p.activity);
        if (data != null) it.setData(Uri.parse(data));
        if (extra != null) it.putExtra("intent_extra_data_key", extra);
        it.putExtra("user_query", q); it.putExtra("query", q);
        it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        String intentUri = it.toUri(Intent.URI_INTENT_SCHEME);
        String viewUrl = null;
        if (Intent.ACTION_VIEW.equals(action) && data != null && !data.startsWith("content:")) viewUrl = data;
        if (n > 0) sb.append(',');
        sb.append("{\"title\":").append(js(title)).append(",\"subtitle\":").append(js(sub)).append(",\"image\":").append(js(img))
          .append(",\"year\":").append(js(year)).append(",\"action\":").append(js(action)).append(",\"data\":").append(js(data))
          .append(",\"viewUrl\":").append(js(viewUrl)).append(",\"intentUri\":").append(js(intentUri)).append('}');
        n++;
      }
      return sb.append(']').toString();
    } finally {
      if (cur != null) try { cur.close(); } catch (Throwable t) {}
      try { if (removeExt != null) removeExt.invoke(am, p.auth, token, 0); } catch (Throwable t) {}
    }
  }

  /**
   * Stopgap until the chat app can start intent: URIs itself. The app (1.1.1) only does ACTION_VIEW on openUrl,
   * so for cards whose openUrl is an intent: URI it logs "No activity for intent:..." (tag VoiceBot).
   * We pick that up and start the intent as root, but ONLY if it targets one of the system's searchable
   * activities (the same activities USearch opens), then hide the chat panel.
   */
  static void openAssist() {
    while (true) {
      try {
        long started = System.currentTimeMillis();
        java.lang.Process lc = Runtime.getRuntime().exec(new String[]{"logcat", "-v", "raw", "-s", "VoiceBot:W"});
        BufferedReader r = new BufferedReader(new InputStreamReader(lc.getInputStream(), StandardCharsets.UTF_8));
        String line; String last = null; long lastAt = 0;
        while ((line = r.readLine()) != null) {
          if (System.currentTimeMillis() - started < 2000) continue; // skip backlog
          int i = line.indexOf("No activity for intent:");
          if (i < 0) continue;
          String uri = line.substring(i + "No activity for ".length());
          int sp = uri.indexOf(" package="); if (sp > 0) uri = uri.substring(0, sp);
          uri = uri.trim();
          if (uri.equals(last) && System.currentTimeMillis() - lastAt < 3000) continue;
          last = uri; lastAt = System.currentTimeMillis();
          try {
            Intent it = Intent.parseUri(uri, Intent.URI_INTENT_SCHEME);
            boolean ok = false;
            if (it.getComponent() != null && it.getSelector() == null)
              for (Prov p : providers()) if (p.activity.equals(it.getComponent())) ok = true;
            if (!ok) { System.out.println("open-assist: refused " + uri); continue; }
            it.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            String clean = it.toUri(Intent.URI_INTENT_SCHEME);
            Runtime.getRuntime().exec(new String[]{"am", "start", "--user", "0", clean}).waitFor();
            Runtime.getRuntime().exec(new String[]{"am", "broadcast", "-a", "dev.voicebot.tv.action.HIDE", "-p", "dev.voicebot.tv"}).waitFor();
            System.out.println("open-assist: started " + clean);
          } catch (Throwable t) { System.out.println("open-assist: error " + t); }
        }
        lc.destroy();
      } catch (Throwable t) { System.out.println("open-assist loop: " + t); }
      try { Thread.sleep(5000); } catch (InterruptedException e) { return; }
    }
  }

  // ---------------------------------------------------------------------------------------------
  // GET /control : player control (added for voiceBot 1.1.8)
  //   action=media&cmd=play|pause|play-pause|stop|next|previous
  //   action=seek&delta_ms=<+-int> | &to_ms=<int>   [&step_ms=<int>]
  //   action=status
  //   action=volume&dir=up|down|mute|unmute&steps=<n>
  //   action=subtitles&on=1|0
  //   action=key&code=<keycode>&repeat=<n>
  // Always HTTP 200; errors are {"ok":false,"reason":"..."}.
  // ---------------------------------------------------------------------------------------------
  static final int SH_TIMEOUT_MS = 2500;
  static final Object CTRL_LOCK = new Object();
  static volatile Object sysCtx;            // android.content.Context (system context), or null
  static volatile boolean ctxTried;
  static volatile String ctxError;
  static volatile long lastSeekStepMs = 10000;

  static String err(String reason) { return "{\"ok\":false,\"reason\":" + js(reason) + "}"; }

  static long lng(Map<String, String> p, String k, long def) throws Exception {
    String v = p.get(k); if (v == null || v.trim().isEmpty()) return def;
    try { return Long.parseLong(v.trim()); } catch (NumberFormatException e) { throw new Exception("bad " + k + ": " + v); }
  }

  static String control(Map<String, String> p) {
    synchronized (CTRL_LOCK) { return controlLocked(p); }
  }

  static String controlLocked(Map<String, String> p) {
    String action = p.getOrDefault("action", "").trim();
    try {
      switch (action) {
        case "media": return ctlMedia(p.getOrDefault("cmd", "").trim());
        case "seek": return ctlSeek(p);
        case "status": return ctlStatus();
        case "volume": return ctlVolume(p);
        case "subtitles": return "{\"ok\":false,\"reason\":\"unsupported\"}";
        case "key": return ctlKey(p);
        default: return err("unknown action: " + action);
      }
    } catch (Throwable t) {
      Throwable c = t.getCause() != null ? t.getCause() : t;
      return err(action + " failed: " + c);
    }
  }

  // ---- system context / sessions -------------------------------------------------------------
  static Object context() {
    if (ctxTried) return sysCtx;
    synchronized (CTRL_LOCK) {
      if (ctxTried) return sysCtx;
      try {
        try { android.os.Looper.prepareMainLooper(); } catch (Throwable ignore) {}
        Class<?> at = Class.forName("android.app.ActivityThread");
        Object t = null;
        try { t = at.getMethod("currentActivityThread").invoke(null); } catch (Throwable ignore) {}
        if (t == null) t = at.getMethod("systemMain").invoke(null);
        Object c = at.getMethod("getSystemContext").invoke(t);
        if (c == null) throw new Exception("getSystemContext returned null");
        sysCtx = c;
      } catch (Throwable e) {
        ctxError = String.valueOf(e.getCause() != null ? e.getCause() : e);
        System.out.println("control: no system context: " + ctxError);
      }
      ctxTried = true;
      return sysCtx;
    }
  }

  static Object call(Object o, String m, Object... a) throws Exception {
    Throwable last = null;
    for (Method mm : o.getClass().getMethods()) {
      if (mm.getName().equals(m) && mm.getParameterTypes().length == a.length) {
        try { return mm.invoke(o, a); }
        catch (java.lang.reflect.InvocationTargetException ite) { throw new Exception(ite.getCause() != null ? ite.getCause() : ite); }
        catch (IllegalArgumentException iae) { last = iae; } // wrong overload, try next
      }
    }
    if (last != null) throw new Exception(last);
    throw new NoSuchMethodException(o.getClass().getName() + "." + m + "/" + a.length);
  }

  static class Sess {
    Object ctl; String pkg; int state = -1; long pos = -1, upd = 0; float speed = 1f; long actions = 0;
    long duration = -1; String title;
    boolean playing() { return state == 3 || state == 4 || state == 5 || state == 6; }
    long position() {
      if (pos < 0) return -1;
      long p = pos;
      if (playing() && upd > 0) {
        long now = android.os.SystemClock.elapsedRealtime();
        if (now > upd) p += (long) ((now - upd) * (speed == 0f ? 1f : speed));
      }
      if (duration > 0 && p > duration) p = duration;
      return Math.max(0, p);
    }
  }

  /**
   * Latched after the first failure. On Android 14 the MediaSessionManager taken
   * from app_process's system context has a null mService: the media_session
   * binder was never connected, so getActiveSessions(null) throws
   * NullPointerException on every poll. Status already falls through to dumpsys.
   */
  static volatile boolean sessionApiDown;

  /** Active sessions, best first: PLAYING first, then framework order (most recent first). Empty if unavailable. */
  @SuppressWarnings("unchecked")
  static List<Sess> sessions() {
    List<Sess> out = new ArrayList<>();
    if (sessionApiDown) return out;
    Object ctx = context();
    if (ctx == null) return out;
    try {
      Object msm = call(ctx, "getSystemService", "media_session");
      if (msm == null) return out;
      Object svc = null;
      try {
        java.lang.reflect.Field f = msm.getClass().getDeclaredField("mService");
        f.setAccessible(true);
        svc = f.get(msm);
      } catch (Throwable ignore) {}
      if (svc == null) {
        sessionApiDown = true;
        System.out.println("control: MediaSessionManager.mService is null; using dumpsys");
        return out;
      }
      List<Object> list = (List<Object>) call(msm, "getActiveSessions", new Object[]{null});
      if (list == null) return out;
      for (Object c : list) {
        Sess s = new Sess(); s.ctl = c;
        try { s.pkg = (String) call(c, "getPackageName"); } catch (Throwable ignore) {}
        try {
          Object ps = call(c, "getPlaybackState");
          if (ps != null) {
            s.state = (Integer) call(ps, "getState");
            s.pos = (Long) call(ps, "getPosition");
            s.upd = (Long) call(ps, "getLastPositionUpdateTime");
            s.speed = (Float) call(ps, "getPlaybackSpeed");
            s.actions = (Long) call(ps, "getActions");
          }
        } catch (Throwable ignore) {}
        try {
          Object md = call(c, "getMetadata");
          if (md != null) {
            try { s.duration = (Long) call(md, "getLong", "android.media.metadata.DURATION"); if (s.duration <= 0) s.duration = -1; } catch (Throwable ignore) {}
            try { CharSequence t = (CharSequence) call(md, "getText", "android.media.metadata.TITLE"); if (t == null || t.length() == 0) t = (CharSequence) call(md, "getText", "android.media.metadata.DISPLAY_TITLE"); if (t != null && t.length() > 0) s.title = t.toString(); } catch (Throwable ignore) {}
            if (s.title == null) try { Object d = call(md, "getDescription"); CharSequence t = (CharSequence) call(d, "getTitle"); if (t != null && t.length() > 0) s.title = t.toString(); } catch (Throwable ignore) {}
          }
        } catch (Throwable ignore) {}
        out.add(s);
      }
    } catch (Throwable e) {
      sessionApiDown = true;
      Throwable c = e.getCause() != null ? e.getCause() : e;
      System.out.println("control: getActiveSessions unavailable (" + c.getClass().getSimpleName()
          + "); using dumpsys");
    }
    List<Sess> sorted = new ArrayList<>();
    for (Sess s : out) if (s.playing()) sorted.add(s);
    for (Sess s : out) if (!s.playing()) sorted.add(s);
    return sorted;
  }

  static Sess best() { List<Sess> l = sessions(); return l.isEmpty() ? null : l.get(0); }

  static boolean transport(Sess s, String m, Object... a) {
    try { call(call(s.ctl, "getTransportControls"), m, a); return true; } catch (Throwable e) {
      System.out.println("control: transport " + m + " failed: " + e); return false; }
  }

  // ---- shell with timeout ----------------------------------------------------------------------
  static class Sh { int code = -1; String out = ""; boolean timeout; }

  static Sh sh(long timeoutMs, String... cmd) {
    Sh r = new Sh();
    java.lang.Process pr = null;
    try {
      pr = new ProcessBuilder(cmd).redirectErrorStream(true).start();
      final java.lang.Process fp = pr;
      final StringBuilder sb = new StringBuilder();
      Thread rd = new Thread(() -> { try (InputStream is = fp.getInputStream()) { byte[] b = new byte[8192]; int n; while ((n = is.read(b)) > 0) synchronized (sb) { if (sb.length() < 400000) sb.append(new String(b, 0, n, StandardCharsets.UTF_8)); } } catch (Throwable ignore) {} });
      rd.setDaemon(true); rd.start();
      if (!pr.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) { r.timeout = true; pr.destroyForcibly(); }
      else r.code = pr.exitValue();
      rd.join(500);
      synchronized (sb) { r.out = sb.toString(); }
    } catch (Throwable t) { r.out = String.valueOf(t); if (pr != null) try { pr.destroyForcibly(); } catch (Throwable ignore) {} }
    return r;
  }

  static boolean keyevents(int code, int repeat) {
    List<String> cmd = new ArrayList<>(); cmd.add("input"); cmd.add("keyevent");
    for (int i = 0; i < repeat; i++) cmd.add(String.valueOf(code));
    Sh r = sh(SH_TIMEOUT_MS + 100L * repeat, cmd.toArray(new String[0]));
    return !r.timeout && r.code == 0 && !r.out.toLowerCase(Locale.ROOT).contains("error");
  }

  static boolean dispatch(String cmd) {
    Sh r = sh(SH_TIMEOUT_MS, "cmd", "media_session", "dispatch", cmd);
    String o = r.out.toLowerCase(Locale.ROOT);
    return !r.timeout && r.code == 0 && !o.contains("error") && !o.contains("unknown") && !o.contains("usage");
  }

  // ---- dumpsys fallback ------------------------------------------------------------------------
  static class Dump { String pkg; int state = -1; long pos = -1, upd = -1; float speed = 1f; long actions = -1; long duration = -1; String title; boolean any; }

  static Dump dumpSessions() {
    Dump best = null, first = null, btn = null;
    String btnPkg = null;
    Sh r = sh(SH_TIMEOUT_MS, "dumpsys", "media_session");
    Dump cur = null;
    for (String raw : r.out.split("\n")) {
      String line = raw.trim();
      if (line.startsWith("Media button session is ")) {
        String b = line.substring("Media button session is ".length()).trim();
        int sl = b.indexOf('/'); if (sl > 0) btnPkg = b.substring(0, sl).trim();
        continue;
      }
      if (line.startsWith("package=")) {
        cur = new Dump(); cur.any = true; cur.pkg = line.substring(8).trim();
        if (first == null) first = cur;
        if (btn == null && btnPkg != null && btnPkg.equals(cur.pkg)) btn = cur;
        continue;
      }
      if (cur == null) continue;
      if (line.startsWith("state=PlaybackState")) {
        java.util.regex.Matcher m;
        { int i0 = line.indexOf("{state="); if (i0 >= 0) { int j = i0 + 7; while (j < line.length() && !Character.isDigit(line.charAt(j)) && line.charAt(j) != ',' && line.charAt(j) != '}') j++; int k = j; while (k < line.length() && Character.isDigit(line.charAt(k))) k++; if (k > j) cur.state = Integer.parseInt(line.substring(j, k)); } }
        m = java.util.regex.Pattern.compile("position=(-?\\d+)").matcher(line); if (m.find()) cur.pos = Long.parseLong(m.group(1));
        m = java.util.regex.Pattern.compile("updated=(\\d+)").matcher(line); if (m.find()) cur.upd = Long.parseLong(m.group(1));
        m = java.util.regex.Pattern.compile("speed=([\\d.-]+)").matcher(line); if (m.find()) try { cur.speed = Float.parseFloat(m.group(1)); } catch (Exception ignore) {}
        m = java.util.regex.Pattern.compile("actions=(\\d+)").matcher(line); if (m.find()) cur.actions = Long.parseLong(m.group(1));
        if (cur.state == 3 && best == null) best = cur;
      } else if (line.startsWith("metadata:")) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("description=(.*)$").matcher(line);
        if (m.find()) { String d = m.group(1).trim(); if (!d.equals("null")) { int c = d.indexOf(", "); cur.title = c > 0 ? d.substring(0, c) : d; } }
      }
    }
    if (best != null) return best;
    if (btn != null) return btn;
    return first;
  }

  static long dumpPosition(Dump d) {
    if (d == null || d.pos < 0) return -1;
    long p = d.pos;
    if (d.state == 3 && d.upd > 0) { long now = android.os.SystemClock.elapsedRealtime(); if (now > d.upd) p += (long) ((now - d.upd) * (d.speed == 0f ? 1f : d.speed)); }
    return Math.max(0, p);
  }

  // ---- actions ---------------------------------------------------------------------------------
  static String ctlMedia(String cmd) {
    int key;
    String tc;
    switch (cmd) {
      case "play": key = 126; tc = "play"; break;
      case "pause": key = 127; tc = "pause"; break;
      case "play-pause": key = 85; tc = null; break;
      case "stop": key = 86; tc = "stop"; break;
      case "next": key = 87; tc = "skipToNext"; break;
      case "previous": key = 88; tc = "skipToPrevious"; break;
      default: return err("bad cmd: " + cmd);
    }
    Sess s = best();
    String pkg = s != null ? s.pkg : null;
    if (s != null) {
      String m = tc;
      if (m == null) m = s.playing() ? "pause" : "play";
      if (transport(s, m)) return "{\"ok\":true,\"method\":\"session\",\"package\":" + js(pkg) + "}";
      // session exists but transport failed: media button to that controller
      try {
        long t = android.os.SystemClock.uptimeMillis();
        Object down = android.view.KeyEvent.class.getConstructor(long.class, long.class, int.class, int.class, int.class).newInstance(t, t, 0, key, 0);
        Object up = android.view.KeyEvent.class.getConstructor(long.class, long.class, int.class, int.class, int.class).newInstance(t, t, 1, key, 0);
        call(s.ctl, "dispatchMediaButtonEvent", down); call(s.ctl, "dispatchMediaButtonEvent", up);
        return "{\"ok\":true,\"method\":\"session-key\",\"package\":" + js(pkg) + "}";
      } catch (Throwable ignore) {}
    }
    if (pkg == null) { Dump d = dumpSessions(); if (d != null) pkg = d.pkg; }
    if (dispatch(cmd)) return "{\"ok\":true,\"method\":\"dispatch\",\"package\":" + js(pkg) + "}";
    if (keyevents(key, 1)) return "{\"ok\":true,\"method\":\"keys\",\"package\":" + js(pkg) + "}";
    return err("media " + cmd + " failed");
  }

  static long seekStep(Map<String, String> p) throws Exception {
    long st = lng(p, "step_ms", -1);
    if (st <= 0) {
      st = 10000;
      try {
        File f = new File("/data/local/voicebot/seek_step_ms");
        if (f.isFile()) { try (BufferedReader r = new BufferedReader(new FileReader(f))) { String l = r.readLine(); if (l != null) st = Long.parseLong(l.trim()); } }
      } catch (Throwable ignore) {}
    }
    if (st < 1000) st = 1000;
    lastSeekStepMs = st;
    return st;
  }

  static String seekResp(long pos, long dur, String method, String pkg) {
    return "{\"ok\":true,\"position_ms\":" + pos + ",\"duration_ms\":" + dur + ",\"method\":" + js(method) + ",\"package\":" + js(pkg) + "}";
  }

  static String ctlSeek(Map<String, String> p) throws Exception {
    boolean hasDelta = p.containsKey("delta_ms") && !p.get("delta_ms").trim().isEmpty();
    boolean hasTo = p.containsKey("to_ms") && !p.get("to_ms").trim().isEmpty();
    if (!hasDelta && !hasTo) return err("seek needs delta_ms or to_ms");
    long delta = hasDelta ? lng(p, "delta_ms", 0) : 0;
    long to = hasTo ? lng(p, "to_ms", 0) : -1;
    long step = seekStep(p);

    Sess s = best();
    if (s != null) {
      long cur = s.position();
      long target = hasTo ? to : (cur >= 0 ? cur + delta : -1);
      boolean canSeek = s.actions == 0 || (s.actions & 256L) != 0; // ACTION_SEEK_TO
      if (target >= 0 && canSeek) {
        if (s.duration > 0 && target > s.duration) target = s.duration;
        if (target < 0) target = 0;
        if (transport(s, "seekTo", target)) return seekResp(target, s.duration, "session", s.pkg);
      }
      if (hasTo && cur < 0) return err("position unknown");
      long d = hasTo ? to - cur : delta;
      return seekByKeys(d, step, cur, s.duration, s.pkg);
    }
    // no session API: dumpsys for position, keys for the seek
    Dump dd = dumpSessions();
    long cur = dumpPosition(dd);
    String pkg = dd != null ? dd.pkg : null;
    if (hasTo) {
      if (cur < 0) return err("no session and position unknown");
      delta = to - cur;
    }
    return seekByKeys(delta, step, cur, -1, pkg);
  }

  static String seekByKeys(long delta, long step, long cur, long dur, String pkg) {
    int n = (int) Math.round(Math.abs(delta) / (double) step);
    if (n == 0 && delta != 0) n = 1;
    if (n > 60) n = 60;
    if (n > 0) {
      int code = delta > 0 ? 22 : 21; // DPAD_RIGHT / DPAD_LEFT
      if (!keyevents(code, n)) return err("seek keyevents failed");
    }
    long pos = cur >= 0 ? Math.max(0, cur + (long) n * step * (delta > 0 ? 1 : -1)) : -1;
    if (dur > 0 && pos > dur) pos = dur;
    return "{\"ok\":true,\"position_ms\":" + pos + ",\"duration_ms\":" + dur + ",\"method\":\"keys\",\"presses\":" + n + ",\"step_ms\":" + step + ",\"package\":" + js(pkg) + "}";
  }

  static String statusResp(String pkg, String state, long pos, long dur, String title, String src) {
    return "{\"ok\":true,\"package\":" + js(pkg) + ",\"state\":" + js(state) + ",\"position_ms\":" + pos + ",\"duration_ms\":" + dur + ",\"title\":" + js(title) + ",\"source\":" + js(src) + "}";
  }

  static String stateName(int st) {
    if (st == 3 || st == 4 || st == 5 || st == 6) return "playing";
    if (st == 2) return "paused";
    return st < 0 ? "none" : "paused";
  }

  static String ctlStatus() {
    Sess s = best();
    if (s != null) {
      String st = s.state < 0 ? "none" : (s.playing() ? "playing" : (s.state == 2 ? "paused" : "paused"));
      if (s.state == 0 || s.state == 1 || s.state == 7) st = "none";
      return statusResp(s.pkg, st, s.position(), s.duration, s.title, "session");
    }
    Dump d = dumpSessions();
    if (d == null) return statusResp(null, "none", -1, -1, null, "none");
    String st = d.state == 3 ? "playing" : (d.state == 2 ? "paused" : (d.state < 0 ? "none" : "paused"));
    if (d.state == 0 || d.state == 1 || d.state == 7) st = "none";
    return statusResp(d.pkg, st, dumpPosition(d), d.duration, d.title, "dumpsys");
  }

  static Boolean streamMuted() {
    Object ctx = context(); if (ctx == null) return null;
    try {
      Object amgr = call(ctx, "getSystemService", "audio");
      return (Boolean) call(amgr, "isStreamMute", 3);
    } catch (Throwable e) { return null; }
  }

  static String ctlVolume(Map<String, String> p) throws Exception {
    String dir = p.getOrDefault("dir", "").trim();
    int steps = (int) lng(p, "steps", 1);
    if (steps < 1) steps = 1; if (steps > 30) steps = 30;
    int key;
    switch (dir) {
      case "up": key = 24; break;
      case "down": key = 25; break;
      case "mute": case "unmute": key = 164; steps = 1; break;
      default: return err("bad dir: " + dir);
    }
    Boolean muted = (key == 164) ? streamMuted() : null;
    if (muted != null && ((dir.equals("mute") && muted) || (dir.equals("unmute") && !muted)))
      return "{\"ok\":true,\"method\":\"noop\",\"muted\":" + muted + "}";
    if (!keyevents(key, steps)) {
      // fallback: AudioManager
      Object ctx = context();
      if (ctx == null) return err("volume keyevent failed");
      try {
        Object amgr = call(ctx, "getSystemService", "audio");
        int adj = dir.equals("up") ? 1 : dir.equals("down") ? -1 : dir.equals("mute") ? -100 : 100;
        for (int i = 0; i < steps; i++) call(amgr, "adjustStreamVolume", 3, adj, 0);
        return "{\"ok\":true,\"method\":\"audiomanager\"}";
      } catch (Throwable e) { return err("volume failed: " + e); }
    }
    if (key == 164 && muted == null) return "{\"ok\":true,\"method\":\"keys-toggle\"}";
    return "{\"ok\":true,\"method\":\"keys\"}";
  }

  static String ctlKey(Map<String, String> p) throws Exception {
    long code = lng(p, "code", -1);
    if (code < 0 || code > 1000) return err("bad code");
    int rep = (int) lng(p, "repeat", 1);
    if (rep < 1) rep = 1; if (rep > 50) rep = 50;
    if (!keyevents((int) code, rep)) return err("keyevent failed");
    return "{\"ok\":true,\"code\":" + code + ",\"repeat\":" + rep + "}";
  }

  static String js(String s) {
    if (s == null) return "null";
    StringBuilder sb = new StringBuilder("\"");
    for (char c : s.toCharArray()) {
      switch (c) { case '"': sb.append("\\\""); break; case '\\': sb.append("\\\\"); break; case '\n': sb.append("\\n"); break; case '\r': sb.append("\\r"); break; case '\t': sb.append("\\t"); break;
        default: if (c < 0x20) sb.append(String.format("\\u%04x", (int) c)); else sb.append(c); }
    }
    return sb.append('"').toString();
  }
}
